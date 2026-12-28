import { api } from './client'
import type {
  CreateDemoSessionRequest,
  DemoMessage,
  DemoSession,
  DemoSessionDetail,
  DemoSessionPageResponse,
  SendSessionMessageRequest,
  SessionListParams,
  UpdateDemoSessionRequest,
} from '@/types/conversation'

type RawSessionDetail = DemoSessionDetail | (DemoSession & { messages?: DemoMessage[] })

function normalizeSessionDetail(raw: RawSessionDetail): DemoSessionDetail {
  if ('session' in raw && raw.session && typeof raw.session === 'object') {
    return {
      session: raw.session,
      messages: Array.isArray(raw.messages) ? raw.messages : [],
      contextUsage: raw.contextUsage ?? null,
      cacheEfficiency: raw.cacheEfficiency ?? null,
    }
  }
  const { messages, ...sessionFields } = raw as DemoSession & { messages?: DemoMessage[] }
  return {
    session: sessionFields as DemoSession,
    messages: Array.isArray(messages) ? messages : [],
    contextUsage: null,
    cacheEfficiency: null,
  }
}

export const conversationsApi = {
  /** 创建新多轮对话会话 */
  createSession: (request: CreateDemoSessionRequest = {}) =>
    api.post<DemoSession>('/demo-sessions', request),

  /** 分页查询会话列表（支持关键词搜索） */
  listSessions: (params: SessionListParams = {}) => {
    const query: Record<string, string> = {
      page: String(params.page ?? 1),
      size: String(params.size ?? 20),
    }
    if (params.keyword?.trim()) {
      query.keyword = params.keyword.trim()
    }
    return api.get<DemoSessionPageResponse>('/demo-sessions', query)
  },

  /** 获取会话详情及历史消息列表（兼容嵌套与扁平返回） */
  getSession: async (id: string): Promise<DemoSessionDetail> => {
    const raw = await api.get<RawSessionDetail>(`/demo-sessions/${encodeURIComponent(id)}`)
    return normalizeSessionDetail(raw)
  },

  /** 更新会话标题或检索/语言配置 */
  updateSession: (id: string, request: UpdateDemoSessionRequest) =>
    api.patch<DemoSession>(`/demo-sessions/${encodeURIComponent(id)}`, request),

  /** 删除指定会话及其历史消息 */
  deleteSession: (id: string) =>
    api.delete<void>(`/demo-sessions/${encodeURIComponent(id)}`),

  /** SSE 流式发送新消息 */
  sendMessage: (sessionId: string, request: SendSessionMessageRequest) => {
    const payload: SendSessionMessageRequest = {
      prompt: request.prompt,
      ...(request.language ? { language: request.language } : {}),
      ...(request.frameworkId ? { frameworkId: request.frameworkId } : {}),
      ...(request.kbId ? { kbId: request.kbId } : {}),
      ...(request.topK !== undefined ? { topK: request.topK } : {}),
      ...(request.retrievalSource ? { retrievalSource: request.retrievalSource } : {}),
      ...(request.skillId ? { skillId: request.skillId } : {}),
      ...(request.cagMode !== undefined ? { cagMode: request.cagMode } : {}),
      ...(request.aiConfigId ? { aiConfigId: request.aiConfigId } : {}),
      ...(request.aiModel ? { aiModel: request.aiModel } : {}),
      ...(request.repairRound !== undefined ? { repairRound: request.repairRound } : {}),
    }
    return (signal: AbortSignal) =>
      api.stream(`/demo-sessions/${encodeURIComponent(sessionId)}/messages`, payload, signal)
  },

  /** SSE 流式重新生成指定助手消息（服务端仅在完成时原子替换旧消息） */
  regenerateMessage: (sessionId: string, messageId: string) => {
    const endpoint = `/demo-sessions/${encodeURIComponent(sessionId)}/messages/${encodeURIComponent(messageId)}/regenerate`
    return (signal: AbortSignal) => api.stream(endpoint, {}, signal)
  },
}
