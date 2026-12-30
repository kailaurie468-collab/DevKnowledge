import { describe, it, expect, vi, beforeEach } from 'vitest'
import { ApiClient, ApiError, isPublicPathname } from '@/api/client'
import { useAuthStore } from '@/stores/authStore'

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  })
}

function getHeader(init: RequestInit | undefined, name: string): string | null {
  if (!init?.headers) return null
  if (init.headers instanceof Headers) return init.headers.get(name)
  if (Array.isArray(init.headers)) {
    const found = init.headers.find(([k]) => k.toLowerCase() === name.toLowerCase())
    return found ? found[1] : null
  }
  const map = init.headers as Record<string, string>
  const key = Object.keys(map).find(k => k.toLowerCase() === name.toLowerCase())
  return key ? map[key] : null
}

describe('ApiClient 401 自动 Refresh 队列与扩展方法', () => {
  beforeEach(() => {
    localStorage.clear()
    sessionStorage.clear()
  })

  it('并发多个请求同时收到 401 时，仅发起 1 次 /api/auth/refresh 并各自重放 1 次成功', async () => {
    localStorage.setItem('accessToken', 'expired-token')
    localStorage.setItem('refreshToken', 'valid-refresh')

    const client = new ApiClient()
    let refreshCalls = 0
    const replayedAuthHeaders: string[] = []

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()

      if (url === '/api/auth/refresh') {
        refreshCalls += 1
        // 模拟刷新存在异步延迟，确保 3 个请求充分并发挂起等待队列
        await new Promise(resolve => setTimeout(resolve, 25))
        return jsonResponse({
          accessToken: 'fresh-access-token',
          refreshToken: 'fresh-refresh-token',
          expiresIn: 3600,
        })
      }

      const auth = getHeader(init, 'Authorization')
      if (auth === 'Bearer expired-token') {
        return jsonResponse({ message: 'Token expired' }, 401)
      }

      replayedAuthHeaders.push(auth || '')
      return jsonResponse({ ok: true, url })
    })

    const results = await Promise.all([
      client.get<{ ok: boolean; url: string }>('/items/1'),
      client.get<{ ok: boolean; url: string }>('/items/2'),
      client.get<{ ok: boolean; url: string }>('/items/3'),
    ])

    expect(refreshCalls).toBe(1)
    expect(results).toEqual([
      { ok: true, url: '/api/items/1' },
      { ok: true, url: '/api/items/2' },
      { ok: true, url: '/api/items/3' },
    ])
    expect(replayedAuthHeaders).toEqual([
      'Bearer fresh-access-token',
      'Bearer fresh-access-token',
      'Bearer fresh-access-token',
    ])
    expect(localStorage.getItem('accessToken')).toBe('fresh-access-token')
    expect(localStorage.getItem('refreshToken')).toBe('fresh-refresh-token')
    expect(fetchMock).toHaveBeenCalledTimes(7)
  })

  it('登录、注册、刷新自身收到 401 时不触发自动刷新防死循环', async () => {
    localStorage.setItem('refreshToken', 'should-not-use')
    const client = new ApiClient()

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async () => {
      return jsonResponse({ message: '凭证无效' }, 401)
    })

    await expect(client.post('/auth/login', { email: 'a@b.com', password: 'bad' })).rejects.toBeInstanceOf(
      ApiError
    )
    await expect(client.post('/auth/register', { email: 'a@b.com', password: 'bad' })).rejects.toBeInstanceOf(
      ApiError
    )
    await expect(client.post('/auth/refresh', { refreshToken: 'bad' })).rejects.toBeInstanceOf(
      ApiError
    )

    expect(fetchMock).toHaveBeenCalledTimes(3)
    expect(localStorage.getItem('refreshToken')).toBe('should-not-use')
  })

  it('Refresh 失败时清空本地认证状态并抛错，且不会循环重试', async () => {
    sessionStorage.setItem('accessToken', 'old-access')
    sessionStorage.setItem('refreshToken', 'invalid-refresh')
    const client = new ApiClient()
    let refreshCalls = 0

    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === '/api/auth/refresh') {
        refreshCalls += 1
        return jsonResponse({ message: 'Refresh token invalid' }, 401)
      }
      return jsonResponse({ message: 'Unauthorized' }, 401)
    })

    await expect(client.get('/user/profile')).rejects.toMatchObject({ status: 401 })
    expect(refreshCalls).toBe(1)
    expect(sessionStorage.getItem('accessToken')).toBeNull()
    expect(sessionStorage.getItem('refreshToken')).toBeNull()
    expect(localStorage.getItem('accessToken')).toBeNull()
    expect(localStorage.getItem('refreshToken')).toBeNull()
  })

  it('uploadFormData 不覆盖 Content-Type，getText 正确带 Bearer 并支持 401 刷新', async () => {
    localStorage.setItem('accessToken', 'stale-token')
    localStorage.setItem('refreshToken', 'valid-refresh')
    const client = new ApiClient()

    let capturedUploadContentType: string | null = 'unset'
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === '/api/auth/refresh') {
        return jsonResponse({
          accessToken: 'new-token',
          refreshToken: 'new-refresh',
          expiresIn: 3600,
        })
      }
      if (url === '/api/kb/1/documents') {
        capturedUploadContentType = getHeader(init, 'Content-Type')
        return jsonResponse({ id: 'doc-1', filename: 'note.md' })
      }
      if (url.startsWith('/api/wiki/page')) {
        if (getHeader(init, 'Authorization') === 'Bearer stale-token') {
          return jsonResponse({ message: 'expired' }, 401)
        }
        return new Response('# Hello Wiki', { status: 200, headers: { 'Content-Type': 'text/plain' } })
      }
      return jsonResponse({}, 404)
    })

    const text = await client.getText('/wiki/page', { path: 'concepts/react.md' })
    expect(text).toBe('# Hello Wiki')

    const formData = new FormData()
    formData.append('file', new Blob(['hello'], { type: 'text/plain' }), 'note.md')
    const doc = await client.uploadFormData<{ id: string }>('/kb/1/documents', formData)
    expect(doc.id).toBe('doc-1')
    expect(capturedUploadContentType).toBeNull()
  })

  it('HTTP 500 错误上报自动附带 method、path、堆栈 errorDetail、耗时与环境信息', async () => {
    const client = new ApiClient()
    const captured: Array<Record<string, unknown>> = []

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === '/api/telemetry/errors') {
        captured.push(JSON.parse(String(init?.body || '{}')) as Record<string, unknown>)
        return new Response(null, { status: 202 })
      }
      return jsonResponse({ message: 'Internal boom' }, 500)
    })

    await expect(client.post('/demos/generate', { prompt: 'hi' })).rejects.toMatchObject({
      status: 500,
      method: 'POST',
      path: '/api/demos/generate',
    })

    expect(captured).toHaveLength(1)
    const telemetryBody = captured[0]
    expect(telemetryBody.method).toBe('POST')
    expect(telemetryBody.path).toBe('/api/demos/generate')
    expect(String(telemetryBody.errorDetail || '')).toContain('HTTP 500 POST /api/demos/generate')
    expect(typeof telemetryBody.environment).toBe('string')
    expect(String(telemetryBody.environment || '').length).toBeGreaterThan(0)
    expect(typeof telemetryBody.durationMs).toBe('number')
  })

  it('F13: HTTP 429 业务限流不上报到管理员错误收件箱，HTTP 408 仍正常上报', async () => {
    const client = new ApiClient()
    const captured: Array<Record<string, unknown>> = []

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === '/api/telemetry/errors') {
        captured.push(JSON.parse(String(init?.body || '{}')) as Record<string, unknown>)
        return new Response(null, { status: 202 })
      }
      if (url === '/api/demos/limited') {
        return jsonResponse({ message: '请求过于频繁，请稍后再试' }, 429)
      }
      return jsonResponse({ message: 'Request timeout' }, 408)
    })

    await expect(client.get('/demos/limited')).rejects.toMatchObject({ status: 429 })
    expect(captured).toHaveLength(0)

    await expect(client.get('/demos/slow')).rejects.toMatchObject({ status: 408 })
    expect(captured).toHaveLength(1)
    expect(captured[0].errorType).toBe('Http408')
  })

  it('公开页（/、/login、/knowledge）与受保护页路径识别准确，且会话过期同步清理 authStore', async () => {
    expect(isPublicPathname('/')).toBe(true)
    expect(isPublicPathname('/login')).toBe(true)
    expect(isPublicPathname('/knowledge')).toBe(true)
    expect(isPublicPathname('/knowledge/')).toBe(true)
    expect(isPublicPathname('/workspace')).toBe(false)
    expect(isPublicPathname('/kb')).toBe(false)
    expect(isPublicPathname('/wiki')).toBe(false)

    localStorage.setItem('accessToken', 'expired-access')
    localStorage.setItem('refreshToken', 'expired-refresh')
    useAuthStore.setState({
      user: { id: 'u-1', email: 'test@example.com', displayName: 'Tester' },
      isAuthenticated: true,
      isLoading: false,
    })

    let expiredEventCount = 0
    const onExpired = () => {
      expiredEventCount += 1
    }
    window.addEventListener('auth-session-expired', onExpired)

    const client = new ApiClient()
    vi.spyOn(globalThis, 'fetch').mockImplementation(async () => {
      return jsonResponse({ message: 'Token invalid' }, 401)
    })

    try {
      await expect(client.get('/user/profile')).rejects.toMatchObject({ status: 401 })
      expect(expiredEventCount).toBe(1)
      expect(useAuthStore.getState().isAuthenticated).toBe(false)
      expect(useAuthStore.getState().user).toBeNull()
    } finally {
      window.removeEventListener('auth-session-expired', onExpired)
    }
  })

  it('SSE 流中途静默超过 idleTimeoutMs 时主动中止并抛出超时错误，避免前端永久卡在生成中', async () => {
    const client = new ApiClient()
    const encoder = new TextEncoder()
    let aborted = false

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
      init?.signal?.addEventListener('abort', () => {
        aborted = true
      })
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(encoder.encode('event: text\ndata: partial\n\n'))
          // 之后永久静默不发新字节也不 close
        },
      })
      return new Response(body, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream; charset=utf-8' },
      })
    })

    const received: Array<{ event: string; data: string }> = []
    await expect(async () => {
      for await (const chunk of client.stream('/demo-sessions/1/messages', { prompt: 'flux' }, undefined, {
        idleTimeoutMs: 120,
      })) {
        received.push(chunk)
      }
    }).rejects.toThrow(/流式连接长时间无响应/)

    expect(received).toEqual([{ event: 'text', data: 'partial' }])
    expect(aborted).toBe(true)
  })

  it('SSE 周期性 : ping 心跳注释帧持续喂狗空闲看门狗，直至真实数据与 [DONE] 到达', async () => {
    const client = new ApiClient()
    const encoder = new TextEncoder()

    vi.spyOn(globalThis, 'fetch').mockImplementation(async () => {
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(encoder.encode('event: text\ndata: head-\n\n'))
          let count = 0
          const timer = setInterval(() => {
            count += 1
            if (count <= 4) {
              controller.enqueue(encoder.encode(': ping\n\n'))
            } else {
              clearInterval(timer)
              controller.enqueue(encoder.encode('event: text\ndata: tail\n\n'))
              controller.enqueue(encoder.encode('event: done\ndata: [DONE]\n\n'))
              controller.close()
            }
          }, 45)
        },
      })
      return new Response(body, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream; charset=utf-8' },
      })
    })

    const received: Array<{ event: string; data: string }> = []
    for await (const chunk of client.stream('/demo-sessions/1/messages', { prompt: 'flux' }, undefined, {
      idleTimeoutMs: 130,
    })) {
      received.push(chunk)
    }

    expect(received).toEqual([
      { event: 'text', data: 'head-' },
      { event: 'text', data: 'tail' },
    ])
  })
})
