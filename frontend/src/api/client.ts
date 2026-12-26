import { reportClientError } from '@/utils/errorReporting'
import type { AuthResponse } from '@/types/api'

const API_BASE = '/api'
const CLIENT_VERSION = import.meta.env.VITE_APP_VERSION || 'dev'

/** 不触发 401 自动刷新的认证自身端点，避免无限递归与死循环 */
const AUTH_EXCLUDED_ENDPOINTS = ['/auth/login', '/auth/register', '/auth/refresh']

/** 带 HTTP 状态码与关联 requestId 的业务请求异常，便于上层按 403/404 分流与链路追溯 */
export class ApiError extends Error {
  status: number
  requestId?: string
  method?: string
  path?: string
  constructor(
    message: string,
    status: number,
    meta?: { requestId?: string; method?: string; path?: string }
  ) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.requestId = meta?.requestId
    this.method = meta?.method
    this.path = meta?.path
  }
}

interface RequestConfig extends RequestInit {
  params?: Record<string, string>
  /** 内部标记：是否已尝试过一次 token 刷新重放 */
  _retried?: boolean
}

function isAuthExcluded(endpoint: string): boolean {
  const path = endpoint.split('?')[0]
  return AUTH_EXCLUDED_ENDPOINTS.some((excluded) => path === excluded || path.endsWith(excluded))
}

function getStoredToken(key: 'accessToken' | 'refreshToken'): string | null {
  return localStorage.getItem(key) || sessionStorage.getItem(key)
}

function persistTokens(tokens: AuthResponse): void {
  // 保持与登录时「记住我」一致的存储位置
  const useLocal = localStorage.getItem('refreshToken') !== null
  if (useLocal) {
    localStorage.setItem('accessToken', tokens.accessToken)
    localStorage.setItem('refreshToken', tokens.refreshToken)
    sessionStorage.removeItem('accessToken')
    sessionStorage.removeItem('refreshToken')
  } else {
    sessionStorage.setItem('accessToken', tokens.accessToken)
    sessionStorage.setItem('refreshToken', tokens.refreshToken)
    localStorage.removeItem('accessToken')
    localStorage.removeItem('refreshToken')
  }
}

export function clearAuthTokens(): void {
  localStorage.removeItem('accessToken')
  localStorage.removeItem('refreshToken')
  sessionStorage.removeItem('accessToken')
  sessionStorage.removeItem('refreshToken')
}

function redirectToLoginSafely(): void {
  if (typeof window === 'undefined') return
  try {
    window.dispatchEvent(new CustomEvent('auth-session-expired'))
    if (window.location.pathname !== '/login') {
      window.location.href = '/login'
    }
  } catch {
    // 测试环境（如 jsdom）可能不支持页面跳转赋值，忽略导航异常
  }
}

function buildUrl(endpoint: string, params?: Record<string, string>): string {
  const base = `${API_BASE}${endpoint}`
  if (!params) return base
  const search = new URLSearchParams(params).toString()
  return search ? `${base}?${search}` : base
}

async function extractErrorMessage(response: Response): Promise<string> {
  const contentType = response.headers?.get('content-type') || ''
  if (contentType.includes('application/json')) {
    const error = (await response.json().catch(() => null)) as
      | { message?: string; error?: string }
      | null
    if (error?.message) return error.message
    if (error?.error) return error.error
  } else {
    const text = await response.text().catch(() => '')
    if (text) {
      try {
        const parsed = JSON.parse(text) as { message?: string; error?: string }
        if (parsed.message) return parsed.message
        if (parsed.error) return parsed.error
      } catch {
        return text
      }
    }
  }
  return response.statusText || `HTTP ${response.status}`
}

export class ApiClient {
  /** 单飞刷新队列：并发 401 时仅发起一次 /api/auth/refresh */
  private refreshPromise: Promise<string> | null = null

  private getToken(): string | null {
    return getStoredToken('accessToken')
  }

  private getRefreshToken(): string | null {
    return getStoredToken('refreshToken')
  }

  private buildHeaders(
    extraHeaders: Record<string, string> | undefined,
    includeJsonContentType: boolean,
    tokenOverride?: string | null
  ): { headers: Record<string, string>; requestId: string } {
    const requestId = extraHeaders?.['X-Request-Id'] || crypto.randomUUID()
    const headers: Record<string, string> = {
      ...(includeJsonContentType ? { 'Content-Type': 'application/json' } : {}),
      'X-Client-Version': CLIENT_VERSION,
      'X-Request-Id': requestId,
      ...extraHeaders,
    }
    const token = tokenOverride !== undefined ? tokenOverride : this.getToken()
    if (token) {
      headers['Authorization'] = `Bearer ${token}`
    }
    return { headers, requestId }
  }

  private async refreshAccessToken(): Promise<string> {
    if (this.refreshPromise) {
      return this.refreshPromise
    }

    const refreshToken = this.getRefreshToken()
    if (!refreshToken) {
      clearAuthTokens()
      redirectToLoginSafely()
      throw new ApiError('登录已过期，请重新登录', 401)
    }

    this.refreshPromise = (async () => {
      const response = await fetch(`${API_BASE}/auth/refresh`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Client-Version': CLIENT_VERSION,
          'X-Request-Id': crypto.randomUUID(),
        },
        body: JSON.stringify({ refreshToken }),
      })

      if (!response.ok) {
        const message = await extractErrorMessage(response).catch(() => '登录已过期，请重新登录')
        clearAuthTokens()
        redirectToLoginSafely()
        throw new ApiError(message || '登录已过期，请重新登录', 401)
      }

      const data = (await response.json()) as AuthResponse
      if (!data?.accessToken || !data?.refreshToken) {
        clearAuthTokens()
        redirectToLoginSafely()
        throw new ApiError('刷新登录态返回异常', 401)
      }

      persistTokens(data)
      return data.accessToken
    })()

    try {
      return await this.refreshPromise
    } finally {
      this.refreshPromise = null
    }
  }

  /**
   * 统一底层 fetch：携带认证头、网络异常上报、401 并发单次刷新与至多 1 次自动重放
   */
  private async send(
    endpoint: string,
    config: RequestConfig = {},
    options: { includeJsonContentType?: boolean; stage?: 'http' | 'sse' } = {}
  ): Promise<Response> {
    const { params, _retried = false, ...init } = config
    const { includeJsonContentType = true, stage = 'http' } = options
    const url = buildUrl(endpoint, params)

    const { headers, requestId } = this.buildHeaders(
      init.headers as Record<string, string> | undefined,
      includeJsonContentType
    )

    const method = (init.method || 'GET').toUpperCase()
    const pathOnly = url.split('?')[0]
    const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()
    const elapsedMs = () =>
      Math.max(
        0,
        Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
      )

    let response: Response
    try {
      response = await fetch(url, { ...init, headers })
    } catch (error) {
      if (!(error instanceof DOMException && error.name === 'AbortError')) {
        const errMsg = error instanceof Error ? error.message : '网络请求失败'
        const stack = error instanceof Error && error.stack ? error.stack : new Error(errMsg).stack
        reportClientError({
          requestId,
          errorSummary: errMsg,
          errorDetail: `Request: ${method} ${pathOnly}\n${stack || errMsg}`,
          errorType: stage === 'sse' ? 'SSENetworkError' : 'NetworkError',
          stage,
          method,
          path: pathOnly,
          durationMs: elapsedMs(),
        })
      }
      throw error
    }

    if (response.status === 401) {
      // 登录/注册/刷新自身收到 401 时绝不刷新，防死循环
      if (isAuthExcluded(endpoint)) {
        const message = await extractErrorMessage(response)
        throw new ApiError(message || '认证失败', 401, { requestId, method, path: pathOnly })
      }

      // 已经重放过一次仍 401：彻底清理并跳转登录
      if (_retried) {
        clearAuthTokens()
        redirectToLoginSafely()
        throw new ApiError('登录已过期，请重新登录', 401, { requestId, method, path: pathOnly })
      }

      // 并发请求在此处排队等待同一次 refresh 完成
      const newAccessToken = await this.refreshAccessToken()
      const retryHeaders = {
        ...(init.headers as Record<string, string> | undefined),
        Authorization: `Bearer ${newAccessToken}`,
      }
      return this.send(
        endpoint,
        { ...init, params, headers: retryHeaders, _retried: true },
        { includeJsonContentType, stage }
      )
    }

    if (!response.ok) {
      const message = await extractErrorMessage(response)
      const apiErr = new ApiError(message || `HTTP ${response.status}`, response.status, {
        requestId,
        method,
        path: pathOnly,
      })
      if (response.status >= 500 || response.status === 408 || response.status === 429) {
        reportClientError({
          requestId,
          errorSummary: message,
          errorDetail: `HTTP ${response.status} ${method} ${pathOnly}\nMessage: ${message}\n${apiErr.stack || ''}`,
          errorType: stage === 'sse' ? `SSEHttp${response.status}` : `Http${response.status}`,
          stage,
          method,
          path: pathOnly,
          durationMs: elapsedMs(),
        })
      }
      throw apiErr
    }

    return response
  }

  private async request<T>(endpoint: string, config: RequestConfig = {}): Promise<T> {
    const response = await this.send(endpoint, config, { includeJsonContentType: true })
    if (response.status === 204) {
      return undefined as T
    }
    const text = await response.text()
    if (!text) return undefined as T
    return JSON.parse(text) as T
  }

  get<T>(endpoint: string, params?: Record<string, string>) {
    return this.request<T>(endpoint, { method: 'GET', params })
  }

  post<T>(endpoint: string, body?: unknown) {
    return this.request<T>(endpoint, {
      method: 'POST',
      body: body !== undefined ? JSON.stringify(body) : undefined,
    })
  }

  put<T>(endpoint: string, body?: unknown) {
    return this.request<T>(endpoint, {
      method: 'PUT',
      body: body !== undefined ? JSON.stringify(body) : undefined,
    })
  }

  delete<T>(endpoint: string) {
    return this.request<T>(endpoint, { method: 'DELETE' })
  }

  patch<T>(endpoint: string, body?: unknown) {
    return this.request<T>(endpoint, {
      method: 'PATCH',
      body: body !== undefined ? JSON.stringify(body) : undefined,
    })
  }

  /**
   * 统一 Multipart/FormData 上传（自动保留 boundary，不覆盖 Content-Type，受 401 刷新队列保护）
   */
  async uploadFormData<T>(endpoint: string, formData: FormData, params?: Record<string, string>): Promise<T> {
    const response = await this.send(
      endpoint,
      { method: 'POST', body: formData, params },
      { includeJsonContentType: false }
    )
    if (response.status === 204) {
      return undefined as T
    }
    const text = await response.text()
    if (!text) return undefined as T
    return JSON.parse(text) as T
  }

  /**
   * 统一纯文本读取（带 Bearer Token 与 401 刷新队列保护）
   */
  async getText(endpoint: string, params?: Record<string, string>): Promise<string> {
    const response = await this.send(
      endpoint,
      { method: 'GET', params },
      { includeJsonContentType: false }
    )
    return response.text()
  }

  /**
   * 统一原始响应请求（适用于下载导出文件、读取响应 Header 等场景）
   */
  async postRaw(endpoint: string, body?: unknown): Promise<Response> {
    return this.send(
      endpoint,
      {
        method: 'POST',
        body: body !== undefined ? JSON.stringify(body) : undefined,
      },
      { includeJsonContentType: body !== undefined }
    )
  }

  async *stream(
    endpoint: string,
    body: unknown,
    signal?: AbortSignal
  ): AsyncGenerator<{ event: string; data: string }> {
    const response = await this.send(
      endpoint,
      {
        method: 'POST',
        body: JSON.stringify(body),
        signal,
      },
      { includeJsonContentType: true, stage: 'sse' }
    )

    if (!response.body) throw new Error('No response body')

    const { EventSourceParserStream } = await import('eventsource-parser/stream')
    const eventStream = response.body
      .pipeThrough(new TextDecoderStream())
      .pipeThrough(new EventSourceParserStream())

    const reader = eventStream.getReader()
    try {
      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        const data = value.data
        if (data === '[DONE]') return
        if (data) yield { event: value.event || 'message', data }
      }
    } finally {
      reader.releaseLock()
    }
  }
}

export const api = new ApiClient()
