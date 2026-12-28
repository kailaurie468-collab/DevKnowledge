import { ApiError } from '@/api/client'
import { appendCoalescedEvent, parseSourcesChunk, type SSEChunk } from '@/hooks/useSSE'
import {
  useConversationStore,
  type SessionStreamState,
} from '@/stores/conversationStore'
import { reportClientError } from '@/utils/errorReporting'
import type {
  ConversationStreamMetadata,
  DemoMessage,
  ToolTrajectoryEntry,
} from '@/types/conversation'

type NotifyFn = (message: string, type?: 'success' | 'error' | 'warning' | 'info') => void
type StreamGeneratorFn = (signal: AbortSignal) => AsyncGenerator<SSEChunk>

/**
 * 模块级会话流 AbortController 注册表：
 * - 按 sessionId 独立维护，切会话或离开 /conversations 页面时绝不中止进行中的生成流；
 * - 支持多个会话同时并发流式生成，彼此状态完全隔离；
 * - 仅在手动点击「停止生成」、删除该会话或用户退出登录时中止对应流。
 */
const activeSessionControllers = new Map<string, AbortController>()

function isTextChunk(event: string): boolean {
  return event === 'text' || event === 'message'
}

function isAbortError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const name = (err as { name?: string }).name
  return name === 'AbortError'
}

export function parseMetadataEvent(raw: string): ConversationStreamMetadata | null {
  try {
    const parsed: unknown = JSON.parse(raw)
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as ConversationStreamMetadata
    }
  } catch {
    // 忽略非 JSON 控制帧
  }
  return null
}

export function extractLastRouteInfo(events: SSEChunk[]): Record<string, unknown> | null {
  for (let i = events.length - 1; i >= 0; i -= 1) {
    const evt = events[i]
    if (evt.event !== 'route' || !evt.data.trim()) continue
    try {
      const parsed: unknown = JSON.parse(evt.data)
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        return parsed as Record<string, unknown>
      }
    } catch {
      return { raw: evt.data.trim() }
    }
  }
  return null
}

export function eventsToTrajectory(events: SSEChunk[]): ToolTrajectoryEntry[] {
  return events
    .filter(
      (evt) => evt.event === 'thought' || evt.event === 'tool_call' || evt.event === 'tool_result'
    )
    .map((evt) => ({
      event: evt.event,
      data: evt.data,
    }))
}

function buildMessageMetadata(
  meta: ConversationStreamMetadata,
  base?: DemoMessage['metadata'],
  fallbackRepairRound?: number
) {
  return {
    ...(base ?? {}),
    ...(meta.demoId ? { demoId: meta.demoId } : {}),
    ...(meta.model ? { model: meta.model } : {}),
    ...(meta.tokensUsed !== undefined ? { tokensUsed: meta.tokensUsed } : {}),
    ...(meta.promptTokens !== undefined ? { promptTokens: meta.promptTokens } : {}),
    ...(meta.completionTokens !== undefined ? { completionTokens: meta.completionTokens } : {}),
    ...(meta.cachedTokens !== undefined ? { cachedTokens: meta.cachedTokens } : {}),
    ...(meta.usageEstimated !== undefined ? { usageEstimated: meta.usageEstimated } : {}),
    ...(meta.kvCacheHitRate !== undefined ? { kvCacheHitRate: meta.kvCacheHitRate } : {}),
    ...(meta.embeddingCacheHit !== undefined ? { embeddingCacheHit: meta.embeddingCacheHit } : {}),
    ...(meta.semanticCacheHit !== undefined ? { semanticCacheHit: meta.semanticCacheHit } : {}),
    ...(meta.reactRounds !== undefined ? { reactRounds: meta.reactRounds } : {}),
    ...(meta.repairRound !== undefined
      ? { repairRound: meta.repairRound }
      : fallbackRepairRound !== undefined
        ? { repairRound: fallbackRepairRound }
        : {}),
  }
}

export interface StartSendStreamParams {
  sessionId: string
  sessionTitle?: string
  pendingUserMessage: DemoMessage
  repairRound?: number
  generatorFn: StreamGeneratorFn
  notify?: NotifyFn
  onRefreshSessions?: () => void
}

export interface StartRegenerateStreamParams {
  sessionId: string
  sessionTitle?: string
  targetMessage: DemoMessage
  triggerUserMessageId: string | null
  generatorFn: StreamGeneratorFn
  notify?: NotifyFn
  onRefreshSessions?: () => void
}

function isStaleRun(sessionId: string, controller: AbortController, startEpoch: number): boolean {
  if (controller.signal.aborted) return true
  if (activeSessionControllers.get(sessionId) !== controller) return true
  return useConversationStore.getState().storeEpoch !== startEpoch
}

function applyChunkToSessionStream(
  sessionId: string,
  chunk: SSEChunk,
  notify?: NotifyFn
): void {
  const store = useConversationStore.getState()
  const isViewingSession = store.activeSessionId === sessionId

  if (isTextChunk(chunk.event)) {
    store.updateSessionStream(sessionId, (prev) => ({
      ...prev,
      output: prev.output + chunk.data,
      lastEventIsText: true,
    }))
    return
  }

  if (chunk.event === 'sources') {
    const parsedSources = parseSourcesChunk(chunk.data)
    store.updateSessionStream(sessionId, (prev) => ({
      ...prev,
      events: appendCoalescedEvent(prev.events, chunk),
      sources: parsedSources ?? prev.sources,
      lastEventIsText: false,
    }))
    return
  }

  if (chunk.event === 'warning') {
    const text = chunk.data.trim()
    store.updateSessionStream(sessionId, (prev) => ({
      ...prev,
      events: appendCoalescedEvent(prev.events, chunk),
      warnings: text && !prev.warnings.includes(text) ? [...prev.warnings, text] : prev.warnings,
      lastEventIsText: false,
    }))
    if (text && isViewingSession) {
      notify?.(text, 'warning')
    }
    return
  }

  if (chunk.event === 'error' || chunk.data.startsWith('[ERROR]')) {
    const cleanError = chunk.data.replace(/^\[ERROR\]/, '').trim() || '生成出错'
    store.updateSessionStream(sessionId, (prev) => ({
      ...prev,
      events: appendCoalescedEvent(prev.events, chunk),
      hadError: true,
      errorMsg: cleanError,
      lastEventIsText: false,
    }))
    if (isViewingSession) {
      notify?.(cleanError, 'error')
    }
    return
  }

  if (chunk.event === 'metadata' || chunk.event === 'done') {
    const parsedMeta = parseMetadataEvent(chunk.data)
    store.updateSessionStream(sessionId, (prev) => {
      const nextMeta = parsedMeta ? { ...prev.meta, ...parsedMeta } : prev.meta
      let nextPendingUser = prev.pendingUserMessage
      if (parsedMeta && nextPendingUser) {
        nextPendingUser = {
          ...nextPendingUser,
          ...(parsedMeta.userMessageId ? { id: parsedMeta.userMessageId } : {}),
          ...(parsedMeta.rewrittenQuery ? { rewrittenQuery: parsedMeta.rewrittenQuery } : {}),
        }
      }
      return {
        ...prev,
        events: appendCoalescedEvent(prev.events, chunk),
        meta: nextMeta,
        pendingUserMessage: nextPendingUser,
        lastEventIsText: false,
      }
    })
    if (parsedMeta && isViewingSession) {
      const latestStore = useConversationStore.getState()
      const currentStream = latestStore.streamsBySession[sessionId]
      if (
        parsedMeta.rewrittenQuery &&
        currentStream?.mode === 'regenerate' &&
        currentStream.triggerUserMessageId
      ) {
        latestStore.updateMessage(currentStream.triggerUserMessageId, {
          rewrittenQuery: parsedMeta.rewrittenQuery,
        })
      }
      if (parsedMeta.contextUsage) {
        latestStore.setContextUsage(parsedMeta.contextUsage)
      }
      if (parsedMeta.cacheEfficiency !== undefined) {
        latestStore.setCacheEfficiency(parsedMeta.cacheEfficiency ?? null)
      }
    }
    return
  }

  store.updateSessionStream(sessionId, (prev) => ({
    ...prev,
    events: appendCoalescedEvent(prev.events, chunk),
    lastEventIsText: false,
  }))
}

/** 启动指定会话的新消息后台流式生成 */
export async function startSendSessionStream(params: StartSendStreamParams): Promise<void> {
  const {
    sessionId,
    sessionTitle,
    pendingUserMessage,
    repairRound,
    generatorFn,
    notify,
    onRefreshSessions,
  } = params

  if (activeSessionControllers.has(sessionId)) {
    return
  }

  const controller = new AbortController()
  activeSessionControllers.set(sessionId, controller)
  const startEpoch = useConversationStore.getState().storeEpoch
  const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()

  const initialState: SessionStreamState = {
    sessionId,
    mode: 'send',
    targetMessageId: null,
    triggerUserMessageId: null,
    pendingUserMessage,
    output: '',
    events: [],
    sources: [],
    warnings: [],
    meta: {},
    lastEventIsText: false,
    hadError: false,
    errorMsg: null,
    repairRound,
  }
  const store = useConversationStore.getState()
  store.setInterruptedTurn(sessionId, null)
  store.setSessionStream(sessionId, initialState)

  try {
    for await (const chunk of generatorFn(controller.signal)) {
      if (isStaleRun(sessionId, controller, startEpoch)) {
        controller.abort()
        break
      }
      applyChunkToSessionStream(sessionId, chunk, notify)
    }

    if (isStaleRun(sessionId, controller, startEpoch)) return

    const latestStore = useConversationStore.getState()
    const finalStream = latestStore.streamsBySession[sessionId]
    if (!finalStream) return

    if (finalStream.hadError) {
      const errMsg = finalStream.errorMsg || '生成中断，请点击重试'
      const interruptedAssistant: DemoMessage = {
        id: `interrupted-${Date.now()}`,
        sessionId,
        role: 'assistant',
        content: finalStream.output,
        contentType: 'markdown',
        sources: finalStream.sources,
        toolTrajectory: eventsToTrajectory(finalStream.events),
        routeInfo: extractLastRouteInfo(finalStream.events),
        metadata: {
          stopped: true,
          interruptedError: errMsg,
        },
        createdAt: new Date().toISOString(),
      }
      latestStore.clearSessionStream(sessionId)
      if (latestStore.activeSessionId === sessionId) {
        const toAppend: DemoMessage[] = []
        if (finalStream.pendingUserMessage) toAppend.push(finalStream.pendingUserMessage)
        toAppend.push(interruptedAssistant)
        latestStore.appendMessages(toAppend)
      } else {
        latestStore.setInterruptedTurn(sessionId, {
          userMessage: finalStream.pendingUserMessage,
          assistantMessage: interruptedAssistant,
        })
        notify?.(`会话「${sessionTitle || '对话'}」生成中断：${errMsg}`, 'error')
      }
      return
    }

    const meta = finalStream.meta
    const finalAssistantMsg: DemoMessage = {
      id: meta.messageId || `assistant-${Date.now()}`,
      sessionId,
      role: 'assistant',
      content: finalStream.output,
      contentType: 'markdown',
      sources: finalStream.sources,
      toolTrajectory: eventsToTrajectory(finalStream.events),
      routeInfo: extractLastRouteInfo(finalStream.events),
      metadata: buildMessageMetadata(meta, undefined, finalStream.repairRound),
      createdAt: new Date().toISOString(),
    }

    latestStore.clearSessionStream(sessionId)
    if (latestStore.activeSessionId === sessionId) {
      const toAppend: DemoMessage[] = []
      if (finalStream.pendingUserMessage) toAppend.push(finalStream.pendingUserMessage)
      toAppend.push(finalAssistantMsg)
      latestStore.appendMessages(toAppend)
      if (meta.contextUsage) {
        latestStore.setContextUsage(meta.contextUsage)
      }
      if (meta.cacheEfficiency !== undefined) {
        latestStore.setCacheEfficiency(meta.cacheEfficiency ?? null)
      }
    }

    const existingSession = latestStore.sessions.find((s) => s.id === sessionId)
    if (existingSession) {
      latestStore.upsertSession(
        {
          ...existingSession,
          messageCount: (existingSession.messageCount ?? 0) + 2,
          updatedAt: new Date().toISOString(),
        },
        true
      )
    }
    onRefreshSessions?.()
  } catch (err) {
    if (isStaleRun(sessionId, controller, startEpoch) || isAbortError(err)) return

    const error = err instanceof Error ? err : new Error(String(err))
    const errMsg = error.message || '发送消息失败，请稍后重试'
    const durationMs = Math.max(
      0,
      Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
    )
    const apiMeta = error instanceof ApiError ? error : null
    reportClientError({
      requestId: apiMeta?.requestId,
      errorSummary: errMsg,
      errorDetail: error.stack || `SSETransportError: ${errMsg}`,
      errorType: 'SSETransportError',
      stage: 'sse',
      method: apiMeta?.method || 'POST',
      path: apiMeta?.path || `/api/demo-sessions/${sessionId}/messages`,
      durationMs,
    })

    const latestStore = useConversationStore.getState()
    const currentStream = latestStore.streamsBySession[sessionId]
    latestStore.clearSessionStream(sessionId)

    if (currentStream && !currentStream.hadError) {
      const interruptedAssistant: DemoMessage = {
        id: `interrupted-${Date.now()}`,
        sessionId,
        role: 'assistant',
        content: currentStream.output,
        contentType: 'markdown',
        sources: currentStream.sources,
        toolTrajectory: eventsToTrajectory(currentStream.events),
        routeInfo: extractLastRouteInfo(currentStream.events),
        metadata: {
          stopped: true,
          interruptedError: errMsg,
        },
        createdAt: new Date().toISOString(),
      }
      if (latestStore.activeSessionId === sessionId) {
        notify?.(errMsg, 'error')
        const toAppend: DemoMessage[] = []
        if (currentStream.pendingUserMessage) toAppend.push(currentStream.pendingUserMessage)
        toAppend.push(interruptedAssistant)
        latestStore.appendMessages(toAppend)
      } else {
        latestStore.setInterruptedTurn(sessionId, {
          userMessage: currentStream.pendingUserMessage,
          assistantMessage: interruptedAssistant,
        })
        notify?.(`会话「${sessionTitle || '对话'}」生成中断：${errMsg}`, 'error')
      }
    }
  } finally {
    if (activeSessionControllers.get(sessionId) === controller) {
      activeSessionControllers.delete(sessionId)
    }
    if (useConversationStore.getState().storeEpoch === startEpoch) {
      useConversationStore.getState().clearSessionStream(sessionId)
    }
  }
}

/** 启动指定会话的重新生成后台流式任务（仅在正常完成且无 error 帧时原子替换原回答） */
export async function startRegenerateSessionStream(
  params: StartRegenerateStreamParams
): Promise<void> {
  const {
    sessionId,
    sessionTitle,
    targetMessage,
    triggerUserMessageId,
    generatorFn,
    notify,
    onRefreshSessions,
  } = params

  if (activeSessionControllers.has(sessionId)) {
    return
  }

  const controller = new AbortController()
  activeSessionControllers.set(sessionId, controller)
  const startEpoch = useConversationStore.getState().storeEpoch
  const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()

  const initialState: SessionStreamState = {
    sessionId,
    mode: 'regenerate',
    targetMessageId: targetMessage.id,
    triggerUserMessageId,
    pendingUserMessage: null,
    output: '',
    events: [],
    sources: [],
    warnings: [],
    meta: {},
    lastEventIsText: false,
    hadError: false,
    errorMsg: null,
  }
  useConversationStore.getState().setSessionStream(sessionId, initialState)

  try {
    for await (const chunk of generatorFn(controller.signal)) {
      if (isStaleRun(sessionId, controller, startEpoch)) {
        controller.abort()
        break
      }
      applyChunkToSessionStream(sessionId, chunk, notify)
    }

    if (isStaleRun(sessionId, controller, startEpoch)) return

    const latestStore = useConversationStore.getState()
    const finalStream = latestStore.streamsBySession[sessionId]
    if (!finalStream) return

    latestStore.clearSessionStream(sessionId)

    // 仅正常完成且无 error 帧时替换原消息，防止中止或报错丢原回答
    if (finalStream.hadError) {
      if (latestStore.activeSessionId !== sessionId && finalStream.errorMsg) {
        notify?.(`会话「${sessionTitle || '对话'}」重新生成失败：${finalStream.errorMsg}`, 'error')
      }
      return
    }

    const meta = finalStream.meta
    if (latestStore.activeSessionId === sessionId) {
      const nextMsg: DemoMessage = {
        ...targetMessage,
        id: meta.messageId || targetMessage.id,
        content: finalStream.output || targetMessage.content,
        sources: finalStream.sources,
        toolTrajectory: eventsToTrajectory(finalStream.events),
        routeInfo: extractLastRouteInfo(finalStream.events),
        metadata: buildMessageMetadata(meta, targetMessage.metadata),
        createdAt: new Date().toISOString(),
      }
      latestStore.replaceMessage(targetMessage.id, nextMsg)
      if (meta.contextUsage) {
        latestStore.setContextUsage(meta.contextUsage)
      }
      if (meta.cacheEfficiency !== undefined) {
        latestStore.setCacheEfficiency(meta.cacheEfficiency ?? null)
      }
    }

    onRefreshSessions?.()
  } catch (err) {
    if (isStaleRun(sessionId, controller, startEpoch) || isAbortError(err)) return

    const error = err instanceof Error ? err : new Error(String(err))
    const errMsg = error.message || '重新生成失败，已保留原回答'
    const durationMs = Math.max(
      0,
      Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
    )
    const apiMeta = error instanceof ApiError ? error : null
    reportClientError({
      requestId: apiMeta?.requestId,
      errorSummary: errMsg,
      errorDetail: error.stack || `SSETransportError: ${errMsg}`,
      errorType: 'SSETransportError',
      stage: 'sse',
      method: apiMeta?.method || 'POST',
      path: apiMeta?.path || `/api/demo-sessions/${sessionId}/messages/${targetMessage.id}/regenerate`,
      durationMs,
    })

    const latestStore = useConversationStore.getState()
    if (latestStore.activeSessionId === sessionId) {
      notify?.(errMsg, 'error')
    } else {
      notify?.(`会话「${sessionTitle || '对话'}」重新生成失败，已保留原回答`, 'error')
    }
  } finally {
    if (activeSessionControllers.get(sessionId) === controller) {
      activeSessionControllers.delete(sessionId)
    }
    if (useConversationStore.getState().storeEpoch === startEpoch) {
      useConversationStore.getState().clearSessionStream(sessionId)
    }
  }
}

/** 用户手动点击「停止生成」：中止指定会话流，send 模式保留已输出的半成品，regenerate 保留原回答 */
export function stopSessionStream(sessionId: string, notify?: NotifyFn): void {
  const store = useConversationStore.getState()
  const stream = store.streamsBySession[sessionId]
  const controller = activeSessionControllers.get(sessionId)

  if (controller) {
    activeSessionControllers.delete(sessionId)
    controller.abort()
  }
  store.clearSessionStream(sessionId)

  if (!stream) return

  if (stream.mode === 'regenerate') {
    notify?.('已停止重新生成，已保留原回答', 'info')
    return
  }

  const toAppend: DemoMessage[] = []
  if (stream.pendingUserMessage) {
    toAppend.push(stream.pendingUserMessage)
  }
  if (stream.output.trim()) {
    toAppend.push({
      id: `stopped-${Date.now()}`,
      sessionId,
      role: 'assistant',
      content: stream.output,
      sources: stream.sources,
      toolTrajectory: eventsToTrajectory(stream.events),
      routeInfo: extractLastRouteInfo(stream.events),
      metadata: { stopped: true },
      createdAt: new Date().toISOString(),
    })
  }
  if (store.activeSessionId === sessionId && toAppend.length > 0) {
    store.appendMessages(toAppend)
  }
  notify?.('已停止生成', 'info')
}

/** 删除正在生成的会话时静默中止并清理 */
export function abortSessionStreamSilently(sessionId: string): void {
  const controller = activeSessionControllers.get(sessionId)
  if (controller) {
    activeSessionControllers.delete(sessionId)
    controller.abort()
  }
  const store = useConversationStore.getState()
  store.clearSessionStream(sessionId)
  store.setInterruptedTurn(sessionId, null)
}

/** 退出登录或全局重置时中止全部后台会话流 */
export function abortAllSessionStreams(): void {
  for (const controller of activeSessionControllers.values()) {
    controller.abort()
  }
  activeSessionControllers.clear()
}
