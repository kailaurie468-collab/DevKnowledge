import type { DemoSourceItem } from './api'

export type RetrievalSource = 'auto' | 'rag' | 'wiki' | 'none'

/** 持久化的工具调用/推理轨迹条目（兼容 SSE 事件结构与结构化记录） */
export interface ToolTrajectoryEntry {
  event?: string
  type?: string
  data?: string
  content?: string
  toolCallId?: string
  name?: string
  arguments?: unknown
  result?: unknown
  isError?: boolean
  durationMs?: number
}

export interface DemoSession {
  id: string
  userId?: string
  title: string
  status?: 'active' | 'waiting_approval' | 'archived' | string
  language?: string | null
  frameworkId?: string | null
  kbId?: string | null
  skillId?: string | null
  topK?: number
  retrievalSource?: RetrievalSource
  cagMode?: boolean
  aiConfigId?: string | null
  aiModel?: string | null
  messageCount: number
  createdAt: string
  updatedAt: string
}

export interface DemoMessageMetadata {
  tokensUsed?: number
  promptTokens?: number
  completionTokens?: number
  cachedTokens?: number
  usageEstimated?: boolean
  kvCacheHitRate?: number
  embeddingCacheHit?: boolean
  semanticCacheHit?: boolean
  model?: string
  reactRounds?: number
  repairRound?: number
  demoId?: string
  durationMs?: number
  /** 仅本地中止未落库的临时标记 */
  stopped?: boolean
  /** 流式中断报错信息（保留已输出的半成品内容并提示重试） */
  interruptedError?: string
  [key: string]: unknown
}

export interface DemoMessage {
  id: string
  sessionId: string
  role: 'user' | 'assistant' | 'system'
  content: string
  rewrittenQuery?: string | null
  contentType?: string
  sources?: DemoSourceItem[]
  toolTrajectory?: ToolTrajectoryEntry[]
  routeInfo?: Record<string, unknown> | null
  metadata?: DemoMessageMetadata | null
  createdAt: string
}

export interface ContextUsageSummary {
  usedTokens: number
  inputBudget: number
  contextWindow: number
  usageRatio: number
  warningThreshold: number
  modelName?: string | null
  folded?: boolean
  foldedToolCount?: number
  compacted?: boolean
  compactedGroupCount?: number
}

export interface CacheEfficiencySummary {
  totalPromptTokens: number
  totalCachedTokens: number
  kvCacheHitRate: number
  warmPromptTokens: number
  warmCachedTokens: number
  warmKvCacheHitRate: number
  measuredTurns: number
  warmTurns: number
  embeddingCalls: number
  embeddingCacheHits: number
  embeddingCacheHitRate: number
  semanticRetrievalCalls: number
  semanticCacheHits: number
  semanticCacheHitRate: number
}

export interface DemoSessionDetail {
  session: DemoSession
  messages: DemoMessage[]
  contextUsage?: ContextUsageSummary | null
  cacheEfficiency?: CacheEfficiencySummary | null
}

export interface DemoSessionPageResponse {
  records: DemoSession[]
  total: number
  pages: number
  size: number
  current: number
}

export interface CreateDemoSessionRequest {
  title?: string
  language?: string
  frameworkId?: string
  kbId?: string
  skillId?: string
  topK?: number
  retrievalSource?: RetrievalSource
  cagMode?: boolean
  aiConfigId?: string
  aiModel?: string
}

export interface UpdateDemoSessionRequest {
  title?: string
  language?: string | null
  frameworkId?: string | null
  kbId?: string | null
  skillId?: string | null
  topK?: number
  retrievalSource?: RetrievalSource
  cagMode?: boolean
  aiConfigId?: string | null
  aiModel?: string | null
}

export interface SendSessionMessageRequest {
  prompt: string
  language?: string
  frameworkId?: string
  kbId?: string
  topK?: number
  retrievalSource?: RetrievalSource
  skillId?: string
  cagMode?: boolean
  aiConfigId?: string
  aiModel?: string
  repairRound?: number
}

export interface SessionListParams {
  page?: number
  size?: number
  keyword?: string
}

export interface ConversationStreamMetadata {
  sessionId?: string
  messageId?: string
  userMessageId?: string
  demoId?: string
  rewrittenQuery?: string
  model?: string
  tokensUsed?: number
  promptTokens?: number
  completionTokens?: number
  cachedTokens?: number
  usageEstimated?: boolean
  kvCacheHitRate?: number
  embeddingCacheHit?: boolean
  semanticCacheHit?: boolean
  reactRounds?: number
  repairRound?: number
  durationMs?: number
  contextUsage?: ContextUsageSummary | null
  cacheEfficiency?: CacheEfficiencySummary | null
}
