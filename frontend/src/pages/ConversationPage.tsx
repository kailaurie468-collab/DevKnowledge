import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import { FiArrowUpRight, FiMessageSquare } from 'react-icons/fi'
import { conversationsApi } from '@/api/conversations'
import { kbApi } from '@/api/kb'
import { settingsApi } from '@/api/settings'
import { Button, Card, ConfirmDialog } from '@/components/ui'
import {
  CONVERSATION_STARTER_PROMPTS,
  ChatInput,
  formatAiConfigLabel,
} from '@/components/conversation/ChatInput'
import { MessageBubble } from '@/components/conversation/MessageBubble'
import {
  SessionConfigBar,
  getCagAvailability,
} from '@/components/conversation/SessionConfigBar'
import { SessionList } from '@/components/conversation/SessionList'
import { useAuthStore } from '@/stores/authStore'
import { useConversationStore } from '@/stores/conversationStore'
import { useNotify } from '@/stores/notify'
import { MAX_AUTO_REPAIR_ROUNDS } from '@/utils/codeExtract'
import {
  abortAllSessionStreams,
  abortSessionStreamSilently,
  startRegenerateSessionStream,
  startSendSessionStream,
  stopSessionStream,
} from '@/utils/conversationStreamManager'
import type { AiConfig, KnowledgeBase } from '@/types/api'
import type {
  DemoMessage,
  DemoSession,
  RetrievalSource,
  UpdateDemoSessionRequest,
} from '@/types/conversation'

const SESSION_PAGE_SIZE = 20
const SESSION_LIST_COLLAPSED_KEY = 'devknowledge.conversations.sessionListCollapsed'

function buildSessionTitle(prompt: string): string {
  const cleaned = prompt.replace(/\s+/g, ' ').trim()
  if (!cleaned) return '新对话'
  return cleaned.length > 26 ? `${cleaned.slice(0, 26)}…` : cleaned
}

function isValidRetrievalSource(val?: string | null): val is RetrievalSource {
  return val === 'auto' || val === 'rag' || val === 'wiki' || val === 'none'
}

function pickModelFromConfig(cfg: AiConfig, preferred?: string | null): string {
  const trimmed = (preferred || '').trim()
  if (trimmed) {
    const models = (cfg.models || []).map((m) => m.trim()).filter(Boolean)
    if (models.includes(trimmed) || (cfg.model || '').trim() === trimmed) {
      return trimmed
    }
  }
  return (cfg.model || '').trim()
}

/**
 * 多轮对话双栏工作台（/conversations）：
 * - 支持每个会话独立选择 AI 配置与模型（不影响设置页全局默认与 /demos 生成模型）；
 * - 支持多会话后台并行流式生成，切换会话或离开页面不中断生成，并在会话列表实时展示生成中状态。
 */
export function ConversationPage() {
  const { isAuthenticated } = useAuthStore()
  const { notify } = useNotify()
  const location = useLocation()
  const [searchParams, setSearchParams] = useSearchParams()

  const sessions = useConversationStore((s) => s.sessions)
  const sessionsTotal = useConversationStore((s) => s.sessionsTotal)
  const sessionsPage = useConversationStore((s) => s.sessionsPage)
  const sessionsTotalPages = useConversationStore((s) => s.sessionsTotalPages)
  const sessionsKeyword = useConversationStore((s) => s.sessionsKeyword)
  const sessionsLoading = useConversationStore((s) => s.sessionsLoading)
  const activeSessionId = useConversationStore((s) => s.activeSessionId)
  const activeSession = useConversationStore((s) => s.activeSession)
  const messages = useConversationStore((s) => s.messages)
  const contextUsage = useConversationStore((s) => s.contextUsage)
  const cacheEfficiency = useConversationStore((s) => s.cacheEfficiency)
  const messagesLoading = useConversationStore((s) => s.messagesLoading)
  const streamsBySession = useConversationStore((s) => s.streamsBySession)
  const interruptedBySession = useConversationStore((s) => s.interruptedBySession)

  const [inputValue, setInputValue] = useState('')
  const [kbs, setKbs] = useState<KnowledgeBase[]>([])
  const [aiConfigs, setAiConfigs] = useState<AiConfig[]>([])
  const [aiConfigsLoaded, setAiConfigsLoaded] = useState(false)
  const [switchingAiConfig, setSwitchingAiConfig] = useState(false)
  const [draftAiSelection, setDraftAiSelection] = useState<{
    configId: string
    model: string
  } | null>(null)
  const [retrievalSource, setRetrievalSource] = useState<RetrievalSource>('auto')
  const [kbId, setKbId] = useState('')
  const [topK, setTopK] = useState(5)
  const [cagMode, setCagMode] = useState(false)
  const [mobileSessionsOpen, setMobileSessionsOpen] = useState(false)
  const [sessionListCollapsed, setSessionListCollapsed] = useState<boolean>(() => {
    try {
      return localStorage.getItem(SESSION_LIST_COLLAPSED_KEY) === 'true'
    } catch {
      return false
    }
  })
  const [deleteTarget, setDeleteTarget] = useState<DemoSession | null>(null)
  const [deleting, setDeleting] = useState(false)

  // 当前正在浏览的会话对应的流式状态与中断快照（其他会话在后台并行不受影响）
  const streamingSessionIds = useMemo(() => Object.keys(streamsBySession), [streamsBySession])
  const activeStream = activeSessionId ? streamsBySession[activeSessionId] ?? null : null
  const activeInterrupted = activeSessionId ? interruptedBySession[activeSessionId] ?? null : null
  const isStreaming = Boolean(activeStream)
  const regeneratingMessageId =
    activeStream?.mode === 'regenerate' ? activeStream.targetMessageId : null

  // 组合 DB 持久化消息 + 本地未落库的中断半成品 + 当前进行中 send 模式的乐观用户消息
  const displayedMessages = useMemo(() => {
    const result: DemoMessage[] = [...messages]
    const seenIds = new Set(result.map((m) => m.id))
    if (activeInterrupted?.userMessage && !seenIds.has(activeInterrupted.userMessage.id)) {
      result.push(activeInterrupted.userMessage)
      seenIds.add(activeInterrupted.userMessage.id)
    }
    if (
      activeInterrupted?.assistantMessage &&
      !seenIds.has(activeInterrupted.assistantMessage.id)
    ) {
      result.push(activeInterrupted.assistantMessage)
      seenIds.add(activeInterrupted.assistantMessage.id)
    }
    if (
      activeStream?.mode === 'send' &&
      activeStream.pendingUserMessage &&
      !seenIds.has(activeStream.pendingUserMessage.id)
    ) {
      result.push(activeStream.pendingUserMessage)
      seenIds.add(activeStream.pendingUserMessage.id)
    }
    return result
  }, [activeInterrupted, activeStream, messages])

  // 滚动容器、最新提问锚点与智能贴底
  const scrollContainerRef = useRef<HTMLDivElement>(null)
  const latestUserMessageRef = useRef<HTMLDivElement>(null)
  const stickToBottomRef = useRef(true)
  const pendingSessionLocateRef = useRef(false)
  const locateRafIdRef = useRef<number | null>(null)
  const [sessionScrollToken, setSessionScrollToken] = useState(0)
  const initializedRef = useRef(false)
  const loadDetailSeqRef = useRef(0)

  const latestUserMessageId = useMemo(() => {
    for (let i = displayedMessages.length - 1; i >= 0; i -= 1) {
      if (displayedMessages[i].role === 'user') return displayedMessages[i].id
    }
    return null
  }, [displayedMessages])

  const cancelPendingLocateRaf = useCallback(() => {
    if (locateRafIdRef.current !== null && typeof window !== 'undefined') {
      window.cancelAnimationFrame(locateRafIdRef.current)
      locateRafIdRef.current = null
    }
  }, [])

  const scrollToSessionLatest = useCallback(() => {
    const container = scrollContainerRef.current
    if (!container) return
    const latestUserEl = latestUserMessageRef.current
    if (latestUserEl && container.clientHeight > 0) {
      const containerRect = container.getBoundingClientRect()
      const msgRect = latestUserEl.getBoundingClientRect()
      if (containerRect.height > 0) {
        const msgTopInContainer = msgRect.top - containerRect.top + container.scrollTop
        const remainingHeightFromLatestUser = container.scrollHeight - msgTopInContainer
        if (remainingHeightFromLatestUser > container.clientHeight) {
          // 最新一轮回复超过一屏：对齐到最新用户 query 顶部（留 16px 上边距），方便从最新问题开始阅读
          container.scrollTop = Math.max(0, msgTopInContainer - 16)
          stickToBottomRef.current = false
          return
        }
      }
    }
    // 最新一轮在一屏内（或无用户消息）：直接贴底展示最新对话
    container.scrollTop = container.scrollHeight
    stickToBottomRef.current = true
  }, [])

  const applySessionConfigToLocal = useCallback((session: DemoSession) => {
    setRetrievalSource(
      isValidRetrievalSource(session.retrievalSource) ? session.retrievalSource : 'auto'
    )
    setKbId(session.kbId || '')
    setTopK(typeof session.topK === 'number' && session.topK >= 1 ? session.topK : 5)
    setCagMode(Boolean(session.cagMode))
  }, [])

  const loadSessions = useCallback(
    async (page = 1, keyword = useConversationStore.getState().sessionsKeyword) => {
      if (!isAuthenticated) return null
      const store = useConversationStore.getState()
      store.setSessionsLoading(true)
      try {
        const res = await conversationsApi.listSessions({
          page,
          size: SESSION_PAGE_SIZE,
          keyword: keyword || undefined,
        })
        useConversationStore.getState().setSessionsPage(res)
        return res
      } catch (err) {
        notify(err instanceof Error ? err.message : '加载会话列表失败', 'error')
        return null
      } finally {
        useConversationStore.getState().setSessionsLoading(false)
      }
    },
    [isAuthenticated, notify]
  )

  const refreshSessionsSilently = useCallback((page = 1) => {
    const keyword = useConversationStore.getState().sessionsKeyword
    conversationsApi
      .listSessions({
        page,
        size: SESSION_PAGE_SIZE,
        keyword: keyword || undefined,
      })
      .then((res) => {
        useConversationStore.getState().setSessionsPage(res)
      })
      .catch(() => {})
  }, [])

  const loadSessionDetail = useCallback(
    async (id: string, syncUrl = true) => {
      if (!isAuthenticated) return
      const seq = ++loadDetailSeqRef.current
      useConversationStore.getState().setMessagesLoading(true)
      try {
        const detail = await conversationsApi.getSession(id)
        if (seq !== loadDetailSeqRef.current) return
        useConversationStore
          .getState()
          .setActiveSession(
            detail.session,
            detail.messages,
            detail.contextUsage ?? null,
            detail.cacheEfficiency ?? null
          )
        applySessionConfigToLocal(detail.session)
        // 若该会话此刻正在后台生成中，切回来直接贴底实时查看最新吐字
        if (useConversationStore.getState().streamsBySession[detail.session.id]) {
          pendingSessionLocateRef.current = false
          stickToBottomRef.current = true
        } else {
          pendingSessionLocateRef.current = true
          setSessionScrollToken((prev) => prev + 1)
        }
        if (syncUrl) {
          const next = new URLSearchParams(searchParams)
          next.set('sessionId', detail.session.id)
          setSearchParams(next, { replace: true })
        }
      } catch (err) {
        if (seq !== loadDetailSeqRef.current) return
        notify(err instanceof Error ? err.message : '加载会话详情失败', 'error')
      } finally {
        if (seq === loadDetailSeqRef.current) {
          useConversationStore.getState().setMessagesLoading(false)
        }
      }
    },
    [applySessionConfigToLocal, isAuthenticated, notify, searchParams, setSearchParams]
  )

  // 未登录时清理所有后台流与残留状态，且绝不发任何 401 请求
  useEffect(() => {
    if (!isAuthenticated) {
      initializedRef.current = false
      abortAllSessionStreams()
      useConversationStore.getState().reset()
      setKbs([])
      setAiConfigs([])
      setAiConfigsLoaded(false)
      setDraftAiSelection(null)
      return
    }

    if (initializedRef.current) return
    initializedRef.current = true

    kbApi
      .getKbs()
      .then((list) => setKbs(list || []))
      .catch(() => {})

    settingsApi
      .getAllConfigs()
      .then((list) => {
        setAiConfigs((list || []).filter((item) => Boolean(item.id)))
        setAiConfigsLoaded(true)
      })
      .catch(() => {
        setAiConfigsLoaded(true)
      })

    const targetSessionId =
      searchParams.get('sessionId')?.trim() || useConversationStore.getState().activeSessionId
    void loadSessions(1, '').then((pageData) => {
      if (targetSessionId) {
        void loadSessionDetail(targetSessionId, false)
      } else if (pageData?.records && pageData.records.length > 0) {
        void loadSessionDetail(pageData.records[0].id, false)
      }
    })
  }, [isAuthenticated, loadSessionDetail, loadSessions, searchParams])

  // 进入/切换会话加载完成后，首帧绘制前即定位到最新一轮（长回复对齐最新 query 顶部，一屏内贴底）
  useLayoutEffect(() => {
    if (messagesLoading || !pendingSessionLocateRef.current) return
    pendingSessionLocateRef.current = false
    scrollToSessionLatest()
    cancelPendingLocateRaf()
    if (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
      locateRafIdRef.current = window.requestAnimationFrame(() => {
        locateRafIdRef.current = null
        scrollToSessionLatest()
      })
    }
    return () => {
      cancelPendingLocateRaf()
    }
  }, [
    activeSessionId,
    messagesLoading,
    sessionScrollToken,
    scrollToSessionLatest,
    cancelPendingLocateRaf,
  ])

  // 流式输出或发送新消息时自动贴底（尊重用户手动向上回看，不覆盖切会话后的最新 query 定位）
  const activeOutputLen = activeStream?.output.length ?? 0
  const activeEventsLen = activeStream?.events.length ?? 0
  useEffect(() => {
    if (messagesLoading || pendingSessionLocateRef.current) return
    const el = scrollContainerRef.current
    if (!el || !stickToBottomRef.current) return
    el.scrollTop = el.scrollHeight
  }, [displayedMessages.length, activeOutputLen, activeEventsLen, isStreaming, messagesLoading])

  const handleScroll = () => {
    if (messagesLoading) return
    const el = scrollContainerRef.current
    if (!el) return
    const distanceToBottom = el.scrollHeight - el.scrollTop - el.clientHeight
    stickToBottomRef.current = distanceToBottom < 120
  }

  const toggleSessionListCollapsed = useCallback(() => {
    setSessionListCollapsed((prev) => {
      const next = !prev
      try {
        localStorage.setItem(SESSION_LIST_COLLAPSED_KEY, String(next))
      } catch {
        // 忽略无痕模式存储限制
      }
      return next
    })
  }, [])

  // 左侧栏：切换会话（不打断任何正在后台流式生成的会话）
  const handleSelectSession = useCallback(
    (session: DemoSession) => {
      if (session.id === activeSessionId) return
      void loadSessionDetail(session.id, true)
    },
    [activeSessionId, loadSessionDetail]
  )

  const selectedKb = useMemo(() => kbs.find((item) => item.id === kbId) || null, [kbId, kbs])
  const cagAvailability = useMemo(() => getCagAvailability(selectedKb), [selectedKb])
  const effectiveCagMode =
    (retrievalSource === 'rag' || retrievalSource === 'auto') &&
    Boolean(kbId) &&
    cagAvailability.allowed &&
    cagMode

  // 全局默认 AI 配置（设置页激活项；Demo 生成默认使用该配置，多轮会话未单独指定时也回退到此项）
  const globalDefaultConfig = useMemo(
    () => aiConfigs.find((cfg) => cfg.isActive && cfg.id) || aiConfigs.find((cfg) => cfg.id) || null,
    [aiConfigs]
  )

  // 当前会话独立生效的 AI 配置与模型（不同会话互不干扰）
  const { effectiveAiConfigId, effectiveAiModel } = useMemo(() => {
    if (activeSession?.aiConfigId) {
      const bound = aiConfigs.find((cfg) => cfg.id === activeSession.aiConfigId)
      if (bound && bound.id) {
        return {
          effectiveAiConfigId: bound.id,
          effectiveAiModel: pickModelFromConfig(bound, activeSession.aiModel),
        }
      }
    }
    if (!activeSessionId && draftAiSelection) {
      const draftCfg = aiConfigs.find((cfg) => cfg.id === draftAiSelection.configId)
      if (draftCfg && draftCfg.id) {
        return {
          effectiveAiConfigId: draftCfg.id,
          effectiveAiModel: pickModelFromConfig(draftCfg, draftAiSelection.model),
        }
      }
    }
    return {
      effectiveAiConfigId: globalDefaultConfig?.id || '',
      effectiveAiModel: (globalDefaultConfig?.model || '').trim(),
    }
  }, [activeSession, activeSessionId, aiConfigs, draftAiSelection, globalDefaultConfig])

  // 新建会话（同样不打断旧会话后台生成，默认沿用设置页全局默认模型）
  const handleCreateSession = useCallback(async () => {
    if (!isAuthenticated) return
    try {
      const created = await conversationsApi.createSession({
        title: '新对话',
        retrievalSource,
        kbId:
          (retrievalSource === 'rag' || retrievalSource === 'auto') && kbId ? kbId : undefined,
        topK,
        ...(effectiveCagMode ? { cagMode: true } : {}),
        ...(!activeSessionId && draftAiSelection
          ? { aiConfigId: draftAiSelection.configId, aiModel: draftAiSelection.model }
          : {}),
      })
      setDraftAiSelection(null)
      useConversationStore.getState().upsertSession(created, true)
      useConversationStore.getState().setActiveSession(created, [], null, null)
      applySessionConfigToLocal(created)
      const next = new URLSearchParams(searchParams)
      next.set('sessionId', created.id)
      setSearchParams(next, { replace: true })
      stickToBottomRef.current = true
    } catch (err) {
      notify(err instanceof Error ? err.message : '新建会话失败', 'error')
    }
  }, [
    activeSessionId,
    applySessionConfigToLocal,
    draftAiSelection,
    effectiveCagMode,
    isAuthenticated,
    kbId,
    notify,
    retrievalSource,
    searchParams,
    setSearchParams,
    topK,
  ])

  const handleRenameSession = useCallback(
    async (id: string, title: string) => {
      try {
        const updated = await conversationsApi.updateSession(id, { title })
        useConversationStore.getState().upsertSession(updated, false)
        notify('会话标题已更新', 'success')
      } catch (err) {
        notify(err instanceof Error ? err.message : '重命名失败', 'error')
        throw err
      }
    },
    [notify]
  )

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    setDeleting(true)
    try {
      // 仅静默中止被删除会话自身的后台流，绝不误杀其他会话
      abortSessionStreamSilently(deleteTarget.id)
      await conversationsApi.deleteSession(deleteTarget.id)
      useConversationStore.getState().removeSession(deleteTarget.id)
      if (searchParams.get('sessionId') === deleteTarget.id) {
        const next = new URLSearchParams(searchParams)
        next.delete('sessionId')
        setSearchParams(next, { replace: true })
      }
      setDeleteTarget(null)
      notify('已删除该会话', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '删除会话失败', 'error')
    } finally {
      setDeleting(false)
    }
  }

  // 更新会话配置并同步 PATCH 后端（有活跃会话时）
  const persistSessionPatch = useCallback(
    async (patch: UpdateDemoSessionRequest) => {
      if (!activeSessionId) return
      try {
        const updated = await conversationsApi.updateSession(activeSessionId, patch)
        useConversationStore.getState().upsertSession(updated, false)
      } catch (err) {
        notify(err instanceof Error ? err.message : '保存会话配置失败', 'error')
      }
    },
    [activeSessionId, notify]
  )

  const handleChangeRetrievalSource = (nextSource: RetrievalSource) => {
    setRetrievalSource(nextSource)
    let nextKbId = kbId
    if (nextSource === 'auto') {
      // 切回智能分流时清空先前绑定的知识库与 CAG，回到纯粹智能分流（用户仍可在下拉框中手动指定默认知识库）
      nextKbId = ''
      if (kbId) setKbId('')
    } else if (nextSource === 'rag' && !nextKbId && kbs.length > 0) {
      nextKbId = kbs[0].id
      setKbId(nextKbId)
    }
    const nextKb = kbs.find((item) => item.id === nextKbId) || null
    const keepCag =
      nextSource === 'rag' &&
      Boolean(nextKbId) &&
      getCagAvailability(nextKb).allowed &&
      cagMode
    if (!keepCag && cagMode) setCagMode(false)
    void persistSessionPatch({
      retrievalSource: nextSource,
      ...(nextSource === 'rag' || nextSource === 'auto' ? { kbId: nextKbId || null } : {}),
      ...(!keepCag && cagMode ? { cagMode: false } : {}),
    })
  }

  const handleChangeKbId = (nextKbId: string) => {
    setKbId(nextKbId)
    const nextKb = kbs.find((item) => item.id === nextKbId) || null
    const keepCag = Boolean(nextKbId) && getCagAvailability(nextKb).allowed && cagMode
    if (!keepCag && cagMode) setCagMode(false)
    void persistSessionPatch({
      kbId: nextKbId || null,
      ...(!keepCag && cagMode ? { cagMode: false } : {}),
    })
  }

  const handleChangeTopK = (nextTopK: number) => {
    setTopK(nextTopK)
    void persistSessionPatch({ topK: nextTopK })
  }

  // 会话级模型切换：仅绑定当前会话（绝不改写设置页全局默认与 Demo 生成模型）
  const handleChangeAiConfig = useCallback(
    async (nextConfigId: string, nextModel?: string) => {
      const target = aiConfigs.find((cfg) => cfg.id === nextConfigId)
      const trimmedNextModel = (nextModel || '').trim()
      const resolvedModel = trimmedNextModel || (target?.model || '').trim()
      if (
        !nextConfigId ||
        (nextConfigId === effectiveAiConfigId && resolvedModel === effectiveAiModel) ||
        isStreaming ||
        switchingAiConfig
      ) {
        return
      }

      if (!activeSessionId) {
        setDraftAiSelection({ configId: nextConfigId, model: resolvedModel })
        notify(
          target
            ? `已为新会话选定模型「${formatAiConfigLabel(target, resolvedModel)}」`
            : '已为新会话选定 AI 模型',
          'success'
        )
        return
      }

      const targetSessionId = activeSessionId
      setSwitchingAiConfig(true)
      try {
        const updated = await conversationsApi.updateSession(targetSessionId, {
          aiConfigId: nextConfigId,
          aiModel: resolvedModel || null,
        })
        useConversationStore.getState().upsertSession(updated, false)
        notify(
          target
            ? `当前会话已切换为「${formatAiConfigLabel(target, resolvedModel)}」`
            : '当前会话已切换 AI 模型',
          'success'
        )
        // 切换模型后静默刷新当前会话的上下文窗口与输入预算（不触发 loading 闪烁或重置滚动条）
        conversationsApi
          .getSession(targetSessionId)
          .then((detail) => {
            if (useConversationStore.getState().activeSessionId === targetSessionId) {
              useConversationStore.getState().setContextUsage(detail.contextUsage ?? null)
            }
          })
          .catch(() => {})
      } catch (err) {
        notify(err instanceof Error ? err.message : '切换会话模型失败', 'error')
      } finally {
        setSwitchingAiConfig(false)
      }
    },
    [
      activeSessionId,
      aiConfigs,
      effectiveAiConfigId,
      effectiveAiModel,
      isStreaming,
      notify,
      switchingAiConfig,
    ]
  )

  const handleChangeCagMode = (nextCagMode: boolean) => {
    if (nextCagMode && !cagAvailability.allowed) return
    setCagMode(nextCagMode)
    void persistSessionPatch({ cagMode: nextCagMode })
  }

  const handleSend = useCallback(
    async (explicitPrompt?: string, options?: { repairRound?: number }) => {
      const prompt = (explicitPrompt ?? inputValue).trim()
      if (!prompt || isStreaming || !isAuthenticated) return
      const requestedRepairRound = options?.repairRound
      if (
        requestedRepairRound !== undefined &&
        requestedRepairRound > MAX_AUTO_REPAIR_ROUNDS
      ) {
        notify(`已达自动修复 ${MAX_AUTO_REPAIR_ROUNDS} 轮上限，请手动微调代码`, 'warning')
        return
      }
      if (retrievalSource === 'rag' && !kbId) {
        notify('请先选择一个知识库，或切换其他检索方式', 'warning')
        return
      }

      if (explicitPrompt === undefined) {
        setInputValue('')
      }

      let targetSessionId = activeSessionId
      let targetSessionTitle = activeSession?.title

      if (!targetSessionId) {
        try {
          const created = await conversationsApi.createSession({
            title: buildSessionTitle(prompt),
            retrievalSource,
            kbId:
              (retrievalSource === 'rag' || retrievalSource === 'auto') && kbId
                ? kbId
                : undefined,
            topK,
            ...(effectiveCagMode ? { cagMode: true } : {}),
            ...(draftAiSelection
              ? { aiConfigId: draftAiSelection.configId, aiModel: draftAiSelection.model }
              : {}),
          })
          setDraftAiSelection(null)
          targetSessionId = created.id
          targetSessionTitle = created.title
          useConversationStore.getState().upsertSession(created, true)
          useConversationStore.getState().setActiveSession(created, [], null, null)
          const next = new URLSearchParams(searchParams)
          next.set('sessionId', created.id)
          setSearchParams(next, { replace: true })
        } catch (err) {
          notify(err instanceof Error ? err.message : '创建会话失败', 'error')
          return
        }
      }

      const tempUserMessage: DemoMessage = {
        id: `temp-user-${Date.now()}`,
        sessionId: targetSessionId,
        role: 'user',
        content: prompt,
        createdAt: new Date().toISOString(),
      }

      cancelPendingLocateRaf()
      pendingSessionLocateRef.current = false
      stickToBottomRef.current = true

      const requestKbId =
        retrievalSource === 'rag' || retrievalSource === 'auto' ? kbId || undefined : undefined

      await startSendSessionStream({
        sessionId: targetSessionId,
        sessionTitle: targetSessionTitle,
        pendingUserMessage: tempUserMessage,
        repairRound: requestedRepairRound,
        generatorFn: conversationsApi.sendMessage(targetSessionId, {
          prompt,
          kbId: requestKbId,
          topK: requestKbId || retrievalSource === 'wiki' ? topK : undefined,
          retrievalSource,
          ...(effectiveCagMode ? { cagMode: true } : {}),
          ...(requestedRepairRound !== undefined ? { repairRound: requestedRepairRound } : {}),
        }),
        notify,
        onRefreshSessions: () => refreshSessionsSilently(1),
      })
    },
    [
      activeSession?.title,
      activeSessionId,
      cancelPendingLocateRaf,
      draftAiSelection,
      effectiveCagMode,
      inputValue,
      isAuthenticated,
      isStreaming,
      kbId,
      notify,
      refreshSessionsSilently,
      retrievalSource,
      searchParams,
      setSearchParams,
      topK,
    ]
  )

  const handleRegenerate = useCallback(
    async (targetMessage: DemoMessage) => {
      if (!activeSessionId || isStreaming || !isAuthenticated) return
      const msgIndex = messages.findIndex((m) => m.id === targetMessage.id)
      const prevUserMsg =
        msgIndex > 0 && messages[msgIndex - 1].role === 'user' ? messages[msgIndex - 1] : null

      await startRegenerateSessionStream({
        sessionId: activeSessionId,
        sessionTitle: activeSession?.title,
        targetMessage,
        triggerUserMessageId: prevUserMsg?.id ?? null,
        generatorFn: conversationsApi.regenerateMessage(activeSessionId, targetMessage.id),
        notify,
        onRefreshSessions: () => refreshSessionsSilently(sessionsPage),
      })
    },
    [
      activeSession?.title,
      activeSessionId,
      isAuthenticated,
      isStreaming,
      messages,
      notify,
      refreshSessionsSilently,
      sessionsPage,
    ]
  )

  const handleRetryInterrupted = useCallback(
    (interruptedMsg: DemoMessage) => {
      if (isStreaming || !isAuthenticated || !activeSessionId) return
      const store = useConversationStore.getState()
      const interruptedSnapshot = store.interruptedBySession[activeSessionId]

      // 优先检查跨会话切回后保存在 interruptedBySession 的未落库快照
      if (interruptedSnapshot?.assistantMessage?.id === interruptedMsg.id) {
        const retryPrompt = interruptedSnapshot.userMessage?.content
        store.setInterruptedTurn(activeSessionId, null)
        if (retryPrompt) {
          void handleSend(retryPrompt)
        }
        return
      }

      const currentMsgs = store.messages
      const idx = currentMsgs.findIndex((m) => m.id === interruptedMsg.id)
      const prevUserMsg =
        idx > 0 && currentMsgs[idx - 1].role === 'user' ? currentMsgs[idx - 1] : null
      if (!prevUserMsg) return
      // 清理本地未落库的中断助手消息（及对应的本地临时用户消息），避免重发时气泡重复
      const removeIds = new Set<string>([interruptedMsg.id])
      if (prevUserMsg.id.startsWith('temp-user-')) {
        removeIds.add(prevUserMsg.id)
      }
      store.setMessages(currentMsgs.filter((m) => !removeIds.has(m.id)))
      void handleSend(prevUserMsg.content)
    },
    [activeSessionId, handleSend, isAuthenticated, isStreaming]
  )

  const handleStopGeneration = useCallback(() => {
    if (!activeSessionId) return
    stopSessionStream(activeSessionId, notify)
  }, [activeSessionId, notify])

  const placeholderStreamingMessage = useMemo<DemoMessage>(
    () => ({
      id: '__live_streaming_assistant__',
      sessionId: activeSessionId || '',
      role: 'assistant',
      content: '',
      createdAt: new Date().toISOString(),
    }),
    [activeSessionId]
  )

  // 未登录温和引导卡（与 KbPage / WikiPage 风格一致，不裸发 401）
  if (!isAuthenticated) {
    return (
      <div className="flex-1 min-h-0 overflow-y-auto px-5 py-12 animate-editorial-in">
        <div className="max-w-[520px] mx-auto">
          <Card padding="lg" className="text-center space-y-4">
            <div className="w-11 h-11 mx-auto rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-[var(--text-secondary)]">
              <FiMessageSquare className="w-5 h-5" />
            </div>
            <div>
              <h1 className="font-editorial text-xl font-semibold text-[var(--text-primary)]">
                多轮对话
              </h1>
              <p className="mt-1.5 text-sm text-[var(--text-secondary)]">
                请先登录后开启多轮上下文对话、追问消解与推理轨迹追溯
              </p>
            </div>
            <Link
              to="/login"
              state={{ from: location.pathname + location.search }}
              className="inline-block"
            >
              <Button variant="primary" size="md">
                前往登录
              </Button>
            </Link>
          </Card>
        </div>
      </div>
    )
  }

  const isSendingNewMessage = Boolean(activeStream && activeStream.mode === 'send')
  const activeKbIdForFeedback =
    (retrievalSource === 'rag' || retrievalSource === 'auto') && kbId ? kbId : undefined

  return (
    <div className="flex-1 min-h-0 w-full bg-[var(--surface-card)] overflow-hidden flex animate-editorial-in">
      {/* 左侧栏：会话列表（桌面端支持左右折叠/展开，并实时展示各会话生成中状态） */}
      <SessionList
        sessions={sessions}
        activeSessionId={activeSessionId}
        streamingSessionIds={streamingSessionIds}
        loading={sessionsLoading}
        keyword={sessionsKeyword}
        page={sessionsPage}
        totalPages={sessionsTotalPages}
        total={sessionsTotal}
        mobileOpen={mobileSessionsOpen}
        collapsed={sessionListCollapsed}
        onToggleCollapse={toggleSessionListCollapsed}
        onCloseMobile={() => setMobileSessionsOpen(false)}
        onKeywordChange={(kw) => useConversationStore.getState().setSessionsKeyword(kw)}
        onSearch={(kw) => void loadSessions(1, kw)}
        onPageChange={(p) => void loadSessions(p)}
        onSelect={handleSelectSession}
        onCreate={() => void handleCreateSession()}
        onRename={handleRenameSession}
        onRequestDelete={(session) => setDeleteTarget(session)}
      />

      {/* 右侧主对话区 */}
      <section className="flex-1 min-w-0 flex flex-col h-full bg-[var(--surface-canvas)] overflow-hidden">
        {/* 顶部配置条 */}
        <SessionConfigBar
          sessionTitle={activeSession?.title || '新对话'}
          retrievalSource={retrievalSource}
          kbId={kbId}
          topK={topK}
          kbs={kbs}
          cagMode={effectiveCagMode}
          disabled={isStreaming}
          onOpenMobileSessions={() => setMobileSessionsOpen(true)}
          onChangeRetrievalSource={handleChangeRetrievalSource}
          onChangeKbId={handleChangeKbId}
          onChangeTopK={handleChangeTopK}
          onChangeCagMode={handleChangeCagMode}
        />

        {/* 中间滚动消息流 */}
        <div
          ref={scrollContainerRef}
          data-testid="conversation-scroll-container"
          onScroll={handleScroll}
          onWheel={cancelPendingLocateRaf}
          onTouchStart={cancelPendingLocateRaf}
          className="flex-1 min-h-0 overflow-y-auto px-4 sm:px-6 py-4"
        >
          <div className="max-w-[920px] mx-auto space-y-5">
            {messagesLoading ? (
              <div className="py-16 text-center text-sm text-[var(--text-muted)]">
                正在加载历史消息…
              </div>
            ) : displayedMessages.length === 0 && !isSendingNewMessage ? (
              <div className="py-12 sm:py-16 text-center space-y-6">
                <div className="w-12 h-12 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center mx-auto">
                  <FiMessageSquare className="w-5 h-5" />
                </div>
                <div className="space-y-1.5">
                  <h1 className="font-editorial text-2xl font-semibold tracking-[-0.02em] text-[var(--text-primary)]">
                    开始一段多轮技术对话
                  </h1>
                  <p className="text-sm text-[var(--text-secondary)] max-w-md mx-auto leading-relaxed">
                    支持指代消解与上下文追问，可随时切换知识库 RAG、Wiki 图谱并展开查看每一步 ReAct 推理轨迹。
                  </p>
                </div>
                <div className="flex flex-wrap justify-center gap-2 pt-1">
                  {CONVERSATION_STARTER_PROMPTS.map((item) => (
                    <button
                      key={item.label}
                      type="button"
                      onClick={() => void handleSend(item.prompt)}
                      className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-full text-xs text-[var(--text-secondary)] bg-[var(--surface-card)] border border-[var(--border-default)] hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)] transition-colors cursor-pointer"
                    >
                      <span>{item.label}</span>
                      <FiArrowUpRight className="w-3.5 h-3.5 shrink-0" />
                    </button>
                  ))}
                </div>
              </div>
            ) : (
              <>
                {displayedMessages.map((msg) => {
                  const isRegeneratingThis =
                    Boolean(activeStream) &&
                    activeStream?.mode === 'regenerate' &&
                    regeneratingMessageId === msg.id
                  return (
                    <div
                      key={msg.id}
                      ref={msg.id === latestUserMessageId ? latestUserMessageRef : undefined}
                      data-latest-user-message={msg.id === latestUserMessageId ? 'true' : undefined}
                    >
                      <MessageBubble
                        message={msg}
                        isStreaming={isRegeneratingThis}
                        liveContent={isRegeneratingThis ? activeStream?.output : undefined}
                        liveEvents={isRegeneratingThis ? activeStream?.events : undefined}
                        liveSources={isRegeneratingThis ? activeStream?.sources : undefined}
                        liveWarnings={isRegeneratingThis ? activeStream?.warnings : undefined}
                        lastEventIsText={
                          isRegeneratingThis ? Boolean(activeStream?.lastEventIsText) : false
                        }
                        disableRegenerate={isStreaming}
                        kbId={activeKbIdForFeedback}
                        onRegenerate={(m) => void handleRegenerate(m)}
                        onRetryInterrupted={handleRetryInterrupted}
                        onStop={handleStopGeneration}
                        onRequestRepair={({ prompt: repairPrompt, repairRound }) =>
                          void handleSend(repairPrompt, { repairRound })
                        }
                      />
                    </div>
                  )
                })}

                {isSendingNewMessage && activeStream && (
                  <MessageBubble
                    message={placeholderStreamingMessage}
                    isStreaming
                    liveContent={activeStream.output}
                    liveEvents={activeStream.events}
                    liveSources={activeStream.sources}
                    liveWarnings={activeStream.warnings}
                    lastEventIsText={activeStream.lastEventIsText}
                    onStop={handleStopGeneration}
                  />
                )}
              </>
            )}
          </div>
        </div>

        {/* 底部自适应输入框（极简底栏：当前会话模型切换 + 迷你环形上下文与会话总缓存效率） */}
        <ChatInput
          value={inputValue}
          isStreaming={isStreaming}
          aiConfigs={aiConfigs}
          aiConfigsLoaded={aiConfigsLoaded}
          activeAiConfigId={effectiveAiConfigId}
          activeAiModel={effectiveAiModel}
          switchingAiConfig={switchingAiConfig}
          contextUsage={contextUsage}
          cacheEfficiency={cacheEfficiency}
          onChangeAiConfig={(id, modelId) => void handleChangeAiConfig(id, modelId)}
          onChange={setInputValue}
          onSend={() => void handleSend()}
          onStop={handleStopGeneration}
        />
      </section>

      {/* 删除会话确认弹窗 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="删除这条对话会话？"
        description={
          deleteTarget
            ? `确定删除「${deleteTarget.title || '新对话'}」及其全部历史消息吗？删除后将无法恢复。`
            : undefined
        }
        confirmText="确认删除"
        cancelText="取消"
        variant="danger"
        loading={deleting}
        onConfirm={() => void handleConfirmDelete()}
        onCancel={() => {
          if (!deleting) setDeleteTarget(null)
        }}
      />
    </div>
  )
}
