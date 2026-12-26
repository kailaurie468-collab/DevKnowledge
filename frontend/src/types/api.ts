export interface ApiResponse<T> {
  data: T
  message?: string
}

export interface PageResponse<T> {
  content: T[]
  totalElements: number
  totalPages: number
  size: number
  number: number
}

// Auth
export interface LoginRequest {
  email: string
  password: string
}

export interface RegisterRequest {
  email: string
  password: string
  displayName?: string
}

export interface AuthResponse {
  accessToken: string
  refreshToken: string
  expiresIn: number
}

// User
export interface User {
  id: string
  email: string
  displayName?: string
  /** 邮箱白名单判定，前端据此渲染后台入口 */
  isAdmin?: boolean
}

// Framework
export interface Framework {
  id: string
  name: string
  slug: string
  baseUrl: string
  iconUrl?: string
  description?: string
  category: 'frontend' | 'backend' | 'mobile'
}

// Knowledge Link
export interface KnowledgeLink {
  id: string
  frameworkId: string
  title: string
  url: string
  anchor?: string
  description?: string
  tags: string[]
  popularityScore: number
}

export interface LinkSearchResult {
  link: KnowledgeLink
  frameworkName: string
  relevanceScore: number
}

// Demo
export interface GenerateDemoRequest {
  prompt: string
  frameworkId?: string
  language?: string
  maxIterations?: number
  kbId?: string
  topK?: number
  retrievalSource?: 'none' | 'rag' | 'wiki' | 'auto'
  skillId?: string
}

/** Demo 生成过程中的检索溯源条目（RAG 分块或 Wiki 页面） */
export interface DemoSourceItem {
  sourceType: 'rag' | 'wiki'
  title: string
  snippet: string
  score?: number
  /** Wiki 页面路径（用于跳转 /wiki?path=...） */
  pagePath?: string
  /** Wiki 实体/概念/来源分类 */
  category?: string
  /** RAG 文档文件名 */
  filename?: string
  /** 兼容后端可能返回的 type 字段 */
  type?: 'rag' | 'wiki'
}

export interface Demo {
  id: string
  title: string
  prompt: string
  codeContent: string
  explanation: string
  language: string
  tags: string[]
  tokensUsed?: number
  modelVersion?: string
  createdAt: string
}

// Skill
export interface ExtractSkillRequest {
  description: string
  frameworkId?: string
  category?: string
}

/** Skill 步骤输入项（创建或更新用，有 id 为更新，无 id 为新增） */
export interface SkillStepUpdate {
  id?: string
  stepOrder: number
  title: string
  description: string
  stepType: 'action' | 'decision' | 'validation' | 'reference'
  codeTemplate?: string
  expectedOutput?: string
  notes?: string
}

/** 手工创建 Skill 请求体（POST /api/skills） */
export interface CreateSkillRequest {
  name: string
  description?: string
  category?: string
  frameworkId?: string
  triggerDescription?: string
  steps?: SkillStepUpdate[]
}

export interface SkillStep {
  id: string
  stepOrder: number
  title: string
  description: string
  stepType: 'action' | 'decision' | 'validation' | 'reference'
  codeTemplate?: string
  expectedOutput?: string
  notes?: string
}

export interface Skill {
  id: string
  name: string
  description: string
  category?: string
  frameworkId?: string
  triggerDescription: string
  exportedContent?: string
  version: number
  isPublic: boolean
  steps: SkillStep[]
  createdAt: string
  updatedAt: string
}

// Skill Suggestion (智能推荐)
export interface SkillSuggestion {
  id: string
  name: string
  description: string
  triggerDescription: string
  category?: string
  suggestedSteps: Omit<SkillStep, 'id'>[]
  sourceSummary: string
  status: 'pending' | 'accepted' | 'dismissed'
  createdAt: string
  updatedAt: string
}

// Knowledge Base
export interface KnowledgeBase {
  id: string
  name: string
  description?: string
  documentCount?: number
  embeddingModel?: string
  sortOrder?: number
  createdAt: string
  updatedAt: string
}

export interface KbDocument {
  id: string
  kbId: string
  filename: string
  fileType: string
  fileSize: number
  content?: string
  status: 'processing' | 'ready' | 'error' | 'embedding'
  errorMessage?: string
  warningMessage?: string
  chunkCount?: number
  createdAt: string
}

export interface KbChunk {
  id: string
  content: string
  similarity: number
}

/** BM25 切片检索结果（对齐后端 KbChunkSearchResult） */
export interface KbChunkSearchResult {
  id: string
  docId: string
  filename: string
  chunkIndex: number
  content: string
  score: number
}

// AI Config
export interface AiConfig {
  id?: string
  name?: string
  provider: 'openai' | 'anthropic' | 'deepseek' | 'custom'
  apiKeyMasked: string
  baseUrl: string
  model: string
  maxTokens: number
  isActive?: boolean
}

export interface AiConfigRequest {
  configId?: string
  name?: string
  provider: string
  apiKey: string
  baseUrl: string
  model: string
  maxTokens?: number
}

export interface ProviderInfo {
  name: string
  defaultBaseUrl: string
  models: string[]
}

export interface TokenUsage {
  date: string
  tokens: number
}

// SSE — 支持 ReAct 推理过程与溯源可视化
export type SSEEventType =
  | 'route'        // 智能分流路由结果
  | 'thought'      // AI 推理过程
  | 'tool_call'    // 工具调用请求
  | 'tool_result'  // 工具返回结果
  | 'sources'      // RAG / Wiki 检索溯源列表
  | 'text'         // 正文文本增量
  | 'code'         // 代码块
  | 'explanation'  // 解释文本
  | 'metadata'     // 元数据
  | 'saved'        // Skill 提取保存完成
  | 'warning'      // 非致命提示
  | 'done'         // 完成
  | 'error'        // 错误

export interface SSEEvent {
  type: SSEEventType
  content: string
  functionName?: string  // tool_call 时的函数名
}

// Embedding Config
export interface EmbeddingConfig {
  id?: string
  name?: string
  apiKeyMasked: string
  baseUrl: string
  modelName?: string
  isActive?: boolean
}

export interface EmbeddingConfigRequest {
  configId?: string
  name?: string
  apiKey: string
  baseUrl: string
  modelName?: string
}

// Reranker Config
export interface RerankerConfig {
  id?: string
  name?: string
  apiKeyMasked: string
  baseUrl: string
  model: string
  isActive?: boolean
}

export interface RerankerConfigRequest {
  configId?: string
  name?: string
  apiKey: string
  baseUrl: string
  model: string
}

// RAG Metrics
export interface RagMetric {
  demoId: string
  demoTitle: string
  kbId: string
  ragUsed: boolean
  topK: number
  chunkCount: number
  avgSimilarity: number
  maxSimilarity: number
  minSimilarity: number
  /** BM25 通道召回条数（V22 起记录；旧数据为空） */
  bm25Count?: number
  /** 向量通道召回条数（V22 起记录；旧数据为空） */
  vectorCount?: number
  /** RRF 融合后返回条数（V22 起记录；旧数据为空） */
  mergedCount?: number
  /** 是否经过 Reranker 精排（V22 起记录） */
  rerankUsed?: boolean
  retrievalMs: number
  toolCallCount: number
  createdAt: string
}
