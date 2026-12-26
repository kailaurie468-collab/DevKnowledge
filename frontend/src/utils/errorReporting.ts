export interface ClientErrorPayload {
  requestId?: string
  errorSummary: string
  /** 完整堆栈（error.stack），后端存 error_detail 列 */
  errorDetail?: string
  errorType?: string
  stage?: string
  method?: string
  path?: string
  page?: string
  appVersion?: string
  userAgent?: string
  environment?: string
  durationMs?: number
}

const APP_VERSION = import.meta.env.VITE_APP_VERSION || 'dev'

function buildEnvironmentTag(explicit?: string): string {
  const mode = (explicit || import.meta.env.MODE || 'web').trim()
  if (typeof window === 'undefined') return mode.slice(0, 64)
  const vp = `${window.innerWidth}x${window.innerHeight}`
  const lang = navigator.language || ''
  const net = navigator.onLine ? 'online' : 'offline'
  return [mode, vp, lang, net].filter(Boolean).join(' · ').slice(0, 64)
}

function buildFallbackStack(payload: ClientErrorPayload): string | undefined {
  const parts: string[] = []
  if (payload.method || payload.path) {
    parts.push(`Request: ${payload.method || 'GET'} ${payload.path || ''}`.trim())
  }
  if (payload.stage) {
    parts.push(`Stage: ${payload.stage}`)
  }
  if (payload.durationMs != null) {
    parts.push(`Duration: ${payload.durationMs}ms`)
  }
  const capturedStack = new Error(payload.errorSummary || 'ClientError').stack
  if (capturedStack) {
    parts.push(capturedStack)
  }
  return parts.length > 0 ? parts.join('\n') : undefined
}

/**
 * 发送前端错误摘要。使用独立 fetch 避免依赖 ApiClient，防止上报失败形成递归。
 */
export function reportClientError(payload: ClientErrorPayload) {
  const rawDetail = payload.errorDetail?.trim()
    ? payload.errorDetail
    : buildFallbackStack(payload)

  const body = {
    ...payload,
    errorSummary: sanitize(payload.errorSummary),
    // 堆栈独立脱敏：保留换行（逐行可读），截断上限比摘要宽松
    errorDetail: rawDetail
      ? rawDetail
          .replace(/Bearer\s+[^\s]+/gi, 'Bearer [REDACTED]')
          .replace(/\b(api[-_ ]?key|password|secret)\s*[:=]\s*[^\s,;]+/gi, '$1=[REDACTED]')
          .slice(0, 16000)
      : undefined,
    method: payload.method ? payload.method.toUpperCase().slice(0, 16) : undefined,
    path: payload.path ? payload.path.slice(0, 512) : undefined,
    page: payload.page || window.location.pathname,
    appVersion: payload.appVersion || APP_VERSION,
    userAgent: payload.userAgent || navigator.userAgent,
    environment: buildEnvironmentTag(payload.environment),
  }

  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    'X-Client-Version': body.appVersion,
    // 上报请求使用新 ID，body 中的 requestId 保留原始失败请求的关联 ID
    'X-Request-Id': crypto.randomUUID(),
  }
  const token = localStorage.getItem('accessToken') || sessionStorage.getItem('accessToken')
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }

  void fetch('/api/telemetry/errors', {
    method: 'POST',
    headers,
    body: JSON.stringify(body),
    keepalive: true,
  }).catch(() => {
    // 上报失败不能影响当前用户操作
  })
}

function sanitize(value: string) {
  return (value || '未知前端错误')
    .replace(/Bearer\s+[^\s]+/gi, 'Bearer [REDACTED]')
    .replace(/\b(api[-_ ]?key|password|secret)\s*[:=]\s*[^\s,;]+/gi, '$1=[REDACTED]')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 2000)
}
