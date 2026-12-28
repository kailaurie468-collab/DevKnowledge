import { api } from './client'

export type EvalFeedbackRating = 'thumbs_up' | 'thumbs_down'
export type EvalFeedbackReasonTag = 'missed_doc' | 'hallucination' | 'code_error' | 'other'
export type EvalAttributionTag =
  | 'chunking'
  | 'tokenization'
  | 'rerank'
  | 'routing'
  | 'prompt'
  | 'missing_doc'
  | 'other'
export type EvalInboxStatus = 'pending' | 'triaged' | 'exported' | 'dismissed'
export type EvalTriageStatus = 'pending' | 'triaged' | 'dismissed'
export type RouterIntentTarget =
  | 'kb_rag'
  | 'wiki_graph'
  | 'exact_search'
  | 'agent_demo_tool'
  | 'direct_llm'
  | 'clarify_or_refuse'

/** 动态路由原型实体（严格对齐 RouterPrototype.java） */
export interface RouterPrototypeItem {
  id: string
  target: RouterIntentTarget | string
  utterance: string
  normalizedUtterance?: string
  enabled: boolean
  sourceInboxId?: string | null
  note?: string | null
  createdBy?: string | null
  createdAt: string
  updatedAt?: string
}

/** GET /api/admin/router-prototypes 概览响应 */
export interface RouterPrototypeOverviewResponse {
  builtInCounts: Record<string, number>
  activeCounts: Record<string, number>
  dynamicPrototypes: RouterPrototypeItem[]
  cachedEmbeddingModels: number
}

/** POST /api/admin/router-prototypes 请求体 */
export interface CreateRouterPrototypeRequest {
  target: RouterIntentTarget
  utterance: string
  sourceInboxId?: string
  note?: string
}

/** POST /api/eval-feedback 请求体（严格对齐 EvalFeedbackRequest.java） */
export interface EvalFeedbackRequest {
  demoId: string
  rating: EvalFeedbackRating
  reasonTag?: EvalFeedbackReasonTag
  consentForEval?: boolean
  kbId?: string
  requestId?: string
  comment?: string
}

/** POST /api/eval-feedback 响应体 */
export interface EvalFeedbackResponse {
  id: string
  demoId: string
  sourceType: string
  status: EvalInboxStatus
  consentForEval: boolean
  createdAt: string
}

/** 期望证据来源项（导出对齐 eval-sample.schema.json） */
export interface EvalExpectedSource {
  filename: string
  heading?: string
  evidence_quote?: string
  relevance_grade?: number
}

/** 评测收件箱记录（严格对齐 EvalBadcaseInbox.java） */
export interface EvalInboxItem {
  id: string
  userId?: string
  kbId?: string
  demoId?: string
  requestId?: string
  sourceType: string
  anonymizedQuery: string
  anonymizedAnswer?: string
  kbScopeJson?: Record<string, unknown>
  retrievedChunksJson?: unknown[]
  toolTrajectoryJson?: unknown[]
  metricsJson?: Record<string, unknown>
  userReason?: EvalFeedbackReasonTag | string
  attributionTag?: EvalAttributionTag | string
  expectedSourcesJson?: EvalExpectedSource[]
  referenceAnswer?: string
  consentForEval?: boolean
  status: EvalInboxStatus
  createdAt: string
  updatedAt?: string
}

/** 评测收件箱分页响应（严格对齐 EvalInboxPageResponse.java） */
export interface EvalInboxPageResponse {
  items: EvalInboxItem[]
  page: number
  size: number
  total: number
  totalPages: number
  hasNext: boolean
  hasPrevious: boolean
}

/** PATCH /api/admin/eval-inbox/{id} 请求体（严格对齐 EvalInboxTriageRequest.java） */
export interface EvalInboxTriageRequest {
  attributionTag?: EvalAttributionTag | ''
  expectedSources?: EvalExpectedSource[]
  referenceAnswer?: string
  status?: EvalTriageStatus
}

export interface EvalInboxExportResult {
  jsonl: string
  exportedCount: number
  filename: string
}

export interface EvalInboxQueryParams {
  status?: EvalInboxStatus
  sourceType?: string
  excludePositive?: boolean
  page?: number
  size?: number
}

const MAX_COMMENT_LENGTH = 1000

/**
 * 组装符合后端契约的评测反馈提交载荷：
 * - 剔除空字符串 reasonTag / kbId / requestId
 * - 裁剪 comment 至 1000 字符上限
 * - 明确布尔化 consentForEval
 */
export function buildEvalFeedbackPayload(input: {
  demoId: string
  rating: EvalFeedbackRating
  reasonTag?: EvalFeedbackReasonTag | ''
  consentForEval?: boolean
  kbId?: string
  requestId?: string
  comment?: string
}): EvalFeedbackRequest {
  const payload: EvalFeedbackRequest = {
    demoId: input.demoId.trim(),
    rating: input.rating,
    consentForEval: Boolean(input.consentForEval),
  }

  if (input.rating === 'thumbs_down' && input.reasonTag) {
    payload.reasonTag = input.reasonTag
  }

  const trimmedComment = input.comment?.trim()
  if (trimmedComment) {
    payload.comment = trimmedComment.slice(0, MAX_COMMENT_LENGTH)
  }

  const trimmedKbId = input.kbId?.trim()
  if (trimmedKbId) {
    payload.kbId = trimmedKbId
  }

  const trimmedRequestId = input.requestId?.trim()
  if (trimmedRequestId) {
    payload.requestId = trimmedRequestId.slice(0, 64)
  }

  return payload
}

function parseFilenameFromDisposition(disposition: string | null): string | null {
  if (!disposition) return null
  const match = disposition.match(/filename\*?=(?:UTF-8'')?"?([^";]+)"?/i)
  return match?.[1]?.trim() || null
}

export const evalFeedbackApi = {
  /** 登录用户提交对本人 Demo 的点赞/点踩反馈 */
  submitFeedback: (payload: EvalFeedbackRequest) =>
    api.post<EvalFeedbackResponse>('/eval-feedback', payload),

  /** 管理员分页查询评测收件箱 */
  getAdminInbox: (params: EvalInboxQueryParams = {}) => {
    const query: Record<string, string> = {
      page: String(params.page ?? 1),
      size: String(params.size ?? 20),
    }
    if (params.status) query.status = params.status
    if (params.sourceType) query.sourceType = params.sourceType
    if (params.excludePositive) query.excludePositive = 'true'
    return api.get<EvalInboxPageResponse>('/admin/eval-inbox', query)
  },

  /** 管理员对单条记录归因打标与状态流转 */
  triageInboxItem: (id: string, payload: EvalInboxTriageRequest) =>
    api.patch<EvalInboxItem>(`/admin/eval-inbox/${encodeURIComponent(id)}`, payload),

  /** 管理员一键导出黄金回归 JSONL */
  exportInboxJsonl: async (ids?: string[]): Promise<EvalInboxExportResult> => {
    const body = ids && ids.length > 0 ? { ids } : undefined
    const response = await api.postRaw('/admin/eval-inbox/export', body)
    const jsonl = await response.text()
    const headerCount = Number(response.headers?.get('X-Exported-Count'))
    const exportedCount =
      Number.isFinite(headerCount) && headerCount >= 0
        ? headerCount
        : jsonl.trim()
          ? jsonl.trim().split('\n').length
          : 0
    const filename =
      parseFilenameFromDisposition(response.headers?.get('Content-Disposition') ?? null) ||
      'golden-regression-export.jsonl'
    return { jsonl, exportedCount, filename }
  },

  /** 管理员删除指定收件箱记录 */
  deleteInboxItem: (id: string) =>
    api.delete<void>(`/admin/eval-inbox/${encodeURIComponent(id)}`),
}

export const routerPrototypeApi = {
  /** 管理员查看内置原型统计与动态路由原型列表 */
  getOverview: (target?: RouterIntentTarget | '') => {
    const query: Record<string, string> = {}
    if (target) query.target = target
    return api.get<RouterPrototypeOverviewResponse>('/admin/router-prototypes', query)
  },

  /** 管理员新增或从评测收件箱采纳动态路由原型并热生效 */
  create: (payload: CreateRouterPrototypeRequest) =>
    api.post<RouterPrototypeItem>('/admin/router-prototypes', payload),

  /** 管理员启停指定动态原型并热刷新 L1 语义路由器 */
  toggle: (id: string, enabled: boolean) =>
    api.patch<RouterPrototypeItem>(`/admin/router-prototypes/${encodeURIComponent(id)}`, {
      enabled,
    }),

  /** 管理员删除指定动态原型并热刷新 L1 语义路由器 */
  remove: (id: string) =>
    api.delete<void>(`/admin/router-prototypes/${encodeURIComponent(id)}`),
}
