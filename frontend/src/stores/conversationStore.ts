import { create } from 'zustand'
import type { SSEChunk } from '@/hooks/useSSE'
import type { DemoSourceItem } from '@/types/api'
import type {
  CacheEfficiencySummary,
  ContextUsageSummary,
  ConversationStreamMetadata,
  DemoMessage,
  DemoSession,
  DemoSessionPageResponse,
} from '@/types/conversation'

/** 单个会话正在进行中的 SSE 流式状态（支持多会话并行后台生成，切换会话绝不中断） */
export interface SessionStreamState {
  sessionId: string
  mode: 'send' | 'regenerate'
  /** regenerate 模式下的目标助手消息 ID */
  targetMessageId: string | null
  /** regenerate 模式下对应的前序用户消息 ID（用于回填 rewrittenQuery） */
  triggerUserMessageId: string | null
  /** send 模式尚未落库的乐观用户消息 */
  pendingUserMessage: DemoMessage | null
  /** 流式正文累积输出 */
  output: string
  /** 合并后的推理与工具轨迹事件 */
  events: SSEChunk[]
  /** 检索来源列表 */
  sources: DemoSourceItem[]
  /** 流式过程告警提示 */
  warnings: string[]
  /** metadata 控制帧累积信息 */
  meta: ConversationStreamMetadata
  /** 最新帧是否为正文文本（控制思考折叠态） */
  lastEventIsText: boolean
  /** 流中是否已收到 error 帧 */
  hadError: boolean
  /** 流中收到的错误文案 */
  errorMsg: string | null
  /** repairRound 标记（用于 send 完成后回写 metadata） */
  repairRound?: number
}

/** 仅本地未落库的中断/停止快照（按 sessionId 隔离，切换会话后切回仍可查看并重试） */
export interface InterruptedSessionTurn {
  userMessage?: DemoMessage | null
  assistantMessage?: DemoMessage | null
}

interface ConversationState {
  /** 单调递增重置纪元（reset/登出时自增，防止过期后台流回写脏状态） */
  storeEpoch: number
  sessions: DemoSession[]
  sessionsTotal: number
  sessionsPage: number
  sessionsTotalPages: number
  sessionsKeyword: string
  sessionsLoading: boolean
  activeSessionId: string | null
  activeSession: DemoSession | null
  messages: DemoMessage[]
  contextUsage: ContextUsageSummary | null
  cacheEfficiency: CacheEfficiencySummary | null
  messagesLoading: boolean
  /** 按 sessionId 索引的进行中流式状态（key 存在即代表该会话正在生成中） */
  streamsBySession: Record<string, SessionStreamState>
  /** 按 sessionId 索引的本地未落库中断/停止消息快照 */
  interruptedBySession: Record<string, InterruptedSessionTurn>

  setSessionsPage: (pageData: DemoSessionPageResponse) => void
  setSessionsKeyword: (keyword: string) => void
  setSessionsLoading: (loading: boolean) => void
  setMessagesLoading: (loading: boolean) => void
  setActiveSession: (
    session: DemoSession | null,
    messages?: DemoMessage[],
    contextUsage?: ContextUsageSummary | null,
    cacheEfficiency?: CacheEfficiencySummary | null
  ) => void
  setContextUsage: (usage: ContextUsageSummary | null) => void
  setCacheEfficiency: (cacheEfficiency: CacheEfficiencySummary | null) => void
  upsertSession: (session: DemoSession, moveToTop?: boolean) => void
  removeSession: (id: string) => void
  setMessages: (messages: DemoMessage[]) => void
  appendMessage: (message: DemoMessage) => void
  appendMessages: (nextMessages: DemoMessage[]) => void
  updateMessage: (id: string, patch: Partial<DemoMessage>) => void
  replaceMessage: (oldId: string, nextMessage: DemoMessage) => void
  removeMessage: (id: string) => void
  setSessionStream: (sessionId: string, stream: SessionStreamState) => void
  updateSessionStream: (
    sessionId: string,
    updater: (prev: SessionStreamState) => SessionStreamState
  ) => void
  clearSessionStream: (sessionId: string) => void
  setInterruptedTurn: (sessionId: string, turn: InterruptedSessionTurn | null) => void
  clearActive: () => void
  reset: () => void
}

const INITIAL_DATA = {
  sessions: [] as DemoSession[],
  sessionsTotal: 0,
  sessionsPage: 1,
  sessionsTotalPages: 1,
  sessionsKeyword: '',
  sessionsLoading: false,
  activeSessionId: null as string | null,
  activeSession: null as DemoSession | null,
  messages: [] as DemoMessage[],
  contextUsage: null as ContextUsageSummary | null,
  cacheEfficiency: null as CacheEfficiencySummary | null,
  messagesLoading: false,
  streamsBySession: {} as Record<string, SessionStreamState>,
  interruptedBySession: {} as Record<string, InterruptedSessionTurn>,
}

/**
 * 多轮对话隔离状态 Store（纯 Zustand 5 不可变更新，绝不引入 immer，绝不污染 demoStore）
 */
export const useConversationStore = create<ConversationState>((set) => ({
  storeEpoch: 0,
  ...INITIAL_DATA,

  setSessionsPage: (pageData) =>
    set({
      sessions: Array.isArray(pageData.records) ? pageData.records : [],
      sessionsTotal: pageData.total ?? 0,
      sessionsPage: pageData.current ?? 1,
      sessionsTotalPages: pageData.pages ?? 1,
    }),

  setSessionsKeyword: (sessionsKeyword) => set({ sessionsKeyword }),
  setSessionsLoading: (sessionsLoading) => set({ sessionsLoading }),
  setMessagesLoading: (messagesLoading) => set({ messagesLoading }),

  setActiveSession: (session, messages, contextUsage, cacheEfficiency) =>
    set((state) => ({
      activeSessionId: session ? session.id : null,
      activeSession: session,
      messages: messages !== undefined ? messages : session ? state.messages : [],
      contextUsage:
        contextUsage !== undefined ? contextUsage : session ? state.contextUsage : null,
      cacheEfficiency:
        cacheEfficiency !== undefined ? cacheEfficiency : session ? state.cacheEfficiency : null,
    })),

  setContextUsage: (contextUsage) => set({ contextUsage }),
  setCacheEfficiency: (cacheEfficiency) => set({ cacheEfficiency }),

  upsertSession: (session, moveToTop = false) =>
    set((state) => {
      const exists = state.sessions.some((item) => item.id === session.id)
      let nextSessions: DemoSession[]
      if (exists) {
        const updated = state.sessions.map((item) =>
          item.id === session.id ? { ...item, ...session } : item
        )
        if (moveToTop) {
          const target = updated.find((item) => item.id === session.id)
          nextSessions = target
            ? [target, ...updated.filter((item) => item.id !== session.id)]
            : updated
        } else {
          nextSessions = updated
        }
      } else {
        nextSessions = [session, ...state.sessions]
      }
      return {
        sessions: nextSessions,
        sessionsTotal: exists ? state.sessionsTotal : state.sessionsTotal + 1,
        activeSession:
          state.activeSessionId === session.id
            ? { ...(state.activeSession ?? session), ...session }
            : state.activeSession,
      }
    }),

  removeSession: (id) =>
    set((state) => {
      const existed = state.sessions.some((item) => item.id === id)
      const isActive = state.activeSessionId === id
      const nextStreams = { ...state.streamsBySession }
      delete nextStreams[id]
      const nextInterrupted = { ...state.interruptedBySession }
      delete nextInterrupted[id]
      return {
        sessions: state.sessions.filter((item) => item.id !== id),
        sessionsTotal: existed ? Math.max(0, state.sessionsTotal - 1) : state.sessionsTotal,
        streamsBySession: nextStreams,
        interruptedBySession: nextInterrupted,
        ...(isActive
          ? {
              activeSessionId: null,
              activeSession: null,
              messages: [],
              contextUsage: null,
              cacheEfficiency: null,
            }
          : {}),
      }
    }),

  setMessages: (messages) => set({ messages }),

  appendMessage: (message) =>
    set((state) => ({
      messages: [...state.messages, message],
    })),

  appendMessages: (nextMessages) =>
    set((state) => ({
      messages: nextMessages.length > 0 ? [...state.messages, ...nextMessages] : state.messages,
    })),

  updateMessage: (id, patch) =>
    set((state) => ({
      messages: state.messages.map((msg) =>
        msg.id === id
          ? {
              ...msg,
              ...patch,
              metadata:
                patch.metadata !== undefined
                  ? { ...(msg.metadata ?? {}), ...(patch.metadata ?? {}) }
                  : msg.metadata,
            }
          : msg
      ),
    })),

  replaceMessage: (oldId, nextMessage) =>
    set((state) => ({
      messages: state.messages.map((msg) => (msg.id === oldId ? nextMessage : msg)),
    })),

  removeMessage: (id) =>
    set((state) => ({
      messages: state.messages.filter((msg) => msg.id !== id),
    })),

  setSessionStream: (sessionId, stream) =>
    set((state) => ({
      streamsBySession: {
        ...state.streamsBySession,
        [sessionId]: stream,
      },
    })),

  updateSessionStream: (sessionId, updater) =>
    set((state) => {
      const prev = state.streamsBySession[sessionId]
      if (!prev) return state
      return {
        streamsBySession: {
          ...state.streamsBySession,
          [sessionId]: updater(prev),
        },
      }
    }),

  clearSessionStream: (sessionId) =>
    set((state) => {
      if (!(sessionId in state.streamsBySession)) return state
      const next = { ...state.streamsBySession }
      delete next[sessionId]
      return { streamsBySession: next }
    }),

  setInterruptedTurn: (sessionId, turn) =>
    set((state) => {
      const next = { ...state.interruptedBySession }
      if (!turn) {
        delete next[sessionId]
      } else {
        next[sessionId] = turn
      }
      return { interruptedBySession: next }
    }),

  clearActive: () =>
    set({
      activeSessionId: null,
      activeSession: null,
      messages: [],
      contextUsage: null,
      cacheEfficiency: null,
      messagesLoading: false,
    }),

  reset: () =>
    set((state) => ({
      ...INITIAL_DATA,
      storeEpoch: state.storeEpoch + 1,
    })),
}))
