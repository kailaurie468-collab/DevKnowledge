import { api } from './client'

export interface AdminOverview {
  totalUsers: number
  /** 向后兼容字段：等于 llmTokens（纯 llm_usage 统计，不含 embeddingTokens） */
  totalTokens: number
  totalRequests: number
  successfulRequests: number
  successRate: number
  averageLatencyMs: number
  p95LatencyMs: number
  errorCount: number
  feedbackCount: number
  /** 独立 LLM Token 账单细分字段 */
  llmTokens?: number
  llmPromptTokens?: number
  llmCompletionTokens?: number
  llmCachedTokens?: number
  llmActualTokens?: number
  llmEstimatedTokens?: number
  /** 独立 Embedding Token 统计（绝不混入 LLM Token） */
  embeddingTokens?: number
}

export interface AdminError {
  id: string
  requestId?: string
  userId?: string
  source: string
  stage?: string
  errorType?: string
  errorSummary: string
  errorDetail?: string
  method?: string
  path?: string
  page?: string
  appVersion?: string
  userAgent?: string
  environment?: string
  durationMs?: number
  createdAt: string
  archived?: boolean
  archivedAt?: string
  archivedBy?: string
  archiveNote?: string
}

export interface AdminFeedback {
  id: string
  requestId?: string
  userId?: string
  feedbackType: string
  content: string
  contact?: string
  page?: string
  status: string
  createdAt: string
}

export interface AdminRequestTrace {
  requestId: string
  method: string
  path: string
  statusCode?: number
  outcome: string
  totalMs: number
  firstEventMs?: number
  firstTextMs?: number
  createdAt: string
}

export interface AdminSpan {
  stage: string
  status: string
  durationMs: number
  createdAt: string
}

export interface AdminTraceDetail {
  trace: AdminRequestTrace | null
  spans: AdminSpan[]
}

export interface AdminUser {
  id: string
  email: string
  displayName?: string
  createdAt: string
  lastActiveAt?: string
  totalTokens: number
  demoCount: number
  feedbackCount: number
  registerIp?: string
  lastLoginIp?: string
  lastLoginAt?: string
}

export type FeedbackStatus = 'NEW' | 'IN_PROGRESS' | 'RESOLVED'
export type TraceFilter = 'issues' | 'error' | 'slow' | 'ai' | 'all'
export type ErrorArchivedStatus = 'active' | 'archived' | 'all'
export type ErrorSourceFilter = '' | 'FRONTEND' | 'BACKEND'

export interface AdminErrorsPageParams {
  archived?: ErrorArchivedStatus
  source?: ErrorSourceFilter
  errorType?: string
  keyword?: string
  requestId?: string
  page?: number
  size?: number
}

export interface BatchArchiveErrorsPayload {
  ids?: string[]
  before?: string
  source?: 'FRONTEND' | 'BACKEND'
  note?: string
}

export interface BatchArchiveErrorsResponse {
  archivedCount: number
}

export interface AdminPageResponse<T> {
  items: T[]
  page: number
  size: number
  total: number
  totalPages: number
  hasNext: boolean
  hasPrevious: boolean
}

export interface AdminModuleTokenUsage {
  module: string
  callCount: number
  promptTokens: number
  completionTokens: number
  totalTokens: number
  cachedTokens: number
  actualTokens: number
  estimatedTokens: number
}

export interface AdminTokenUsageSummary {
  totalTokens: number
  llmTokens: number
  promptTokens: number
  completionTokens: number
  cachedTokens: number
  actualTokens: number
  estimatedTokens: number
  callCount: number
  actualCalls: number
  estimatedCalls: number
  embeddingTokens: number
  byModule: AdminModuleTokenUsage[]
}

export const adminApi = {
  overview: () => api.get<AdminOverview>('/admin/overview'),
  tokenUsage: () => api.get<AdminTokenUsageSummary>('/admin/token-usage'),
  traces: (page = 1, size = 20, options?: { filter?: TraceFilter; keyword?: string; slowMs?: number }) =>
    api.get<AdminPageResponse<AdminRequestTrace>>('/admin/traces', {
      page: String(page),
      size: String(size),
      ...(options?.filter && options.filter !== 'all' ? { filter: options.filter } : {}),
      ...(options?.keyword?.trim() ? { keyword: options.keyword.trim() } : {}),
      ...(options?.slowMs ? { slowMs: String(options.slowMs) } : {}),
    }),
  errors: (limit = 50, archived?: ErrorArchivedStatus) =>
    api.get<AdminError[]>('/admin/errors', {
      limit: String(limit),
      ...(archived ? { archived } : {}),
    }),
  errorsPage: (params?: AdminErrorsPageParams) =>
    api.get<AdminPageResponse<AdminError>>('/admin/errors/page', {
      archived: params?.archived ?? 'active',
      page: String(params?.page ?? 1),
      size: String(params?.size ?? 20),
      ...(params?.source ? { source: params.source } : {}),
      ...(params?.errorType?.trim() ? { errorType: params.errorType.trim() } : {}),
      ...(params?.keyword?.trim() ? { keyword: params.keyword.trim() } : {}),
      ...(params?.requestId?.trim() ? { requestId: params.requestId.trim() } : {}),
    }),
  archiveError: (id: string, archived: boolean, note?: string) =>
    api.patch<AdminError>(`/admin/errors/${id}/archive`, {
      archived,
      ...(note !== undefined ? { note } : {}),
    }),
  batchArchiveErrors: (payload: BatchArchiveErrorsPayload) =>
    api.post<BatchArchiveErrorsResponse>('/admin/errors/archive-batch', payload),
  errorDetail: (id: string) => api.get<AdminError>(`/admin/errors/${id}`),
  traceDetail: (requestId: string) =>
    api.get<AdminTraceDetail>('/admin/traces/detail', { requestId }),
  users: (page = 1, size = 20, keyword?: string) =>
    api.get<AdminPageResponse<AdminUser>>('/admin/users', {
      page: String(page),
      size: String(size),
      ...(keyword?.trim() ? { keyword: keyword.trim() } : {}),
    }),
  feedback: (page = 1, size = 20, status?: FeedbackStatus) =>
    api.get<AdminPageResponse<AdminFeedback>>('/admin/feedback', {
      page: String(page),
      size: String(size),
      ...(status ? { status } : {}),
    }),
  updateFeedbackStatus: (id: string, status: FeedbackStatus) =>
    api.patch(`/admin/feedback/${id}/status`, { status }),
}
