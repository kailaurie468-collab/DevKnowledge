import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { useDemoStore } from '@/stores/demoStore'
import { reportClientError } from '@/utils/errorReporting'
import type { DemoSourceItem, DemoSourceType } from '@/types/api'

export interface SSEChunk {
  event: string
  data: string
}

export interface UseSSEStreamOptions {
  onChunk?: (chunk: SSEChunk) => void
  onDone?: () => void
  onError?: (error: Error) => void
}

export interface UseSSEConfig {
  /**
   * 状态作用域：
   * - 'demo'（默认）：使用全局 demoStore，切页不丢流且卸载不误杀进行中的 Demo 生成流
   * - 'local'：使用组件隔离本地状态（如 SkillsPage 提取），绝不污染 DemoPage，组件卸载自动中止
   */
  scope?: 'demo' | 'local'
}

type GeneratorFn = (signal: AbortSignal) => AsyncGenerator<SSEChunk>

const EMPTY_EVENTS: SSEChunk[] = []
const EMPTY_SOURCES: DemoSourceItem[] = []

/** 模块级保存跨页存活的 Demo 流 AbortController，避免 DemoPage 重挂载后 cancel 失效 */
let activeDemoController: AbortController | null = null
/** 模块级 Demo 流式文本按帧合批缓冲区（避免逐 Token 触发 Zustand 写入风暴） */
let demoTextBuffer = ''
let demoFlushRafId: number | null = null
let demoFlushTimerId: ReturnType<typeof setTimeout> | null = null

function cancelDemoScheduledFlush(): void {
  if (
    demoFlushRafId !== null &&
    typeof window !== 'undefined' &&
    typeof window.cancelAnimationFrame === 'function'
  ) {
    window.cancelAnimationFrame(demoFlushRafId)
    demoFlushRafId = null
  }
  if (demoFlushTimerId !== null) {
    clearTimeout(demoFlushTimerId)
    demoFlushTimerId = null
  }
}

function flushDemoTextBuffer(): void {
  cancelDemoScheduledFlush()
  if (!demoTextBuffer) return
  const buffered = demoTextBuffer
  demoTextBuffer = ''
  useDemoStore.getState().appendOutput(buffered)
}

function discardDemoTextBuffer(): void {
  cancelDemoScheduledFlush()
  demoTextBuffer = ''
}

function enqueueDemoTextDelta(delta: string): void {
  if (!delta) return
  demoTextBuffer += delta
  if (demoFlushRafId !== null || demoFlushTimerId !== null) return
  if (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
    demoFlushRafId = window.requestAnimationFrame(() => {
      flushDemoTextBuffer()
    })
  } else {
    demoFlushTimerId = setTimeout(() => {
      flushDemoTextBuffer()
    }, 16)
  }
}

/** 仅放行 http / https 外链协议，拦截 javascript: / data: 等伪协议 */
export function sanitizeHttpUrl(raw: unknown): string | undefined {
  if (typeof raw !== 'string') return undefined
  const trimmed = raw.trim()
  if (!trimmed) return undefined
  try {
    const parsed = new URL(trimmed)
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      return trimmed
    }
  } catch {
    return undefined
  }
  return undefined
}

/** 从 metadata 控制帧解析后端成功落库的 demoId */
export function extractMetadataDemoId(raw: string): string | null {
  try {
    const parsed: unknown = JSON.parse(raw)
    if (parsed && typeof parsed === 'object') {
      const demoId = (parsed as { demoId?: unknown }).demoId
      if (typeof demoId === 'string' && demoId.trim()) {
        return demoId.trim()
      }
    }
  } catch {
    // 非 JSON 控制帧（如 [DONE]），忽略即可
  }
  return null
}

/** 容错解析后端下发的 event: sources JSON 列表，保留 knowledge_link 类型与安全 http/https 外链 */
export function parseSourcesChunk(raw: string): DemoSourceItem[] | null {
  try {
    const parsed: unknown = JSON.parse(raw)
    if (!Array.isArray(parsed)) return null
    const items: DemoSourceItem[] = []
    for (const entry of parsed) {
      if (!entry || typeof entry !== 'object') continue
      const record = entry as Record<string, unknown>
      const rawType = record.sourceType ?? record.type
      const pagePath = typeof record.pagePath === 'string' ? record.pagePath : undefined
      const filename = typeof record.filename === 'string' ? record.filename : undefined
      const url = sanitizeHttpUrl(record.url)

      let sourceType: DemoSourceType
      if (rawType === 'wiki' || rawType === 'rag' || rawType === 'knowledge_link') {
        sourceType = rawType
      } else if (rawType === 'wiki_graph') {
        sourceType = 'wiki'
      } else if (rawType === 'kb_rag' || rawType === 'exact_kb_lexical') {
        sourceType = 'rag'
      } else if (pagePath) {
        sourceType = 'wiki'
      } else if (url) {
        sourceType = 'knowledge_link'
      } else {
        sourceType = 'rag'
      }

      const title =
        typeof record.title === 'string' && record.title.trim()
          ? record.title
          : filename || pagePath || url || '参考来源'
      const snippet =
        typeof record.snippet === 'string'
          ? record.snippet
          : typeof record.summary === 'string'
            ? record.summary
            : ''
      const score =
        typeof record.score === 'number' && Number.isFinite(record.score)
          ? record.score
          : undefined
      const bm25Score =
        typeof record.bm25Score === 'number' && Number.isFinite(record.bm25Score)
          ? record.bm25Score
          : undefined
      const vectorScore =
        typeof record.vectorScore === 'number' && Number.isFinite(record.vectorScore)
          ? record.vectorScore
          : undefined
      const rrfScore =
        typeof record.rrfScore === 'number' && Number.isFinite(record.rrfScore)
          ? record.rrfScore
          : undefined
      const rerankScore =
        typeof record.rerankScore === 'number' && Number.isFinite(record.rerankScore)
          ? record.rerankScore
          : undefined
      const scoreChannel =
        typeof record.scoreChannel === 'string' && record.scoreChannel.trim()
          ? record.scoreChannel
          : undefined
      const headingPath =
        typeof record.headingPath === 'string' && record.headingPath.trim()
          ? record.headingPath
          : undefined
      const sectionId =
        typeof record.sectionId === 'string' && record.sectionId.trim()
          ? record.sectionId
          : undefined
      const nodeId =
        typeof record.nodeId === 'string' && record.nodeId.trim()
          ? record.nodeId
          : undefined
      const category = typeof record.category === 'string' ? record.category : undefined
      items.push({
        sourceType,
        type: sourceType,
        title,
        snippet,
        score,
        ...(bm25Score !== undefined ? { bm25Score } : {}),
        ...(vectorScore !== undefined ? { vectorScore } : {}),
        ...(rrfScore !== undefined ? { rrfScore } : {}),
        ...(rerankScore !== undefined ? { rerankScore } : {}),
        ...(scoreChannel ? { scoreChannel } : {}),
        ...(headingPath ? { headingPath } : {}),
        ...(sectionId ? { sectionId } : {}),
        ...(nodeId ? { nodeId } : {}),
        pagePath,
        category,
        filename,
        ...(url ? { url } : {}),
      })
    }
    return items
  } catch {
    return null
  }
}

function isAbortError(err: unknown): boolean {
  return err instanceof DOMException && err.name === 'AbortError'
}

function isTextChunk(event: string): boolean {
  return event === 'text' || event === 'message'
}

/**
 * 合并连续相邻的 thought 增量事件，避免思考模型（如 deepseek-v4-flash / reasoner）
 * 数千次 token 级 thought 帧引发 O(N²) 数组浅拷贝与前端渲染卡顿。
 */
export function appendCoalescedEvent(events: SSEChunk[], chunk: SSEChunk): SSEChunk[] {
  if (chunk.event === 'thought' && events.length > 0) {
    const last = events[events.length - 1]
    if (last.event === 'thought') {
      const next = events.slice(0, -1)
      next.push({ event: 'thought', data: last.data + chunk.data })
      return next
    }
  }
  return [...events, chunk]
}

/**
 * 全局 Demo SSE Hook（使用 useDemoStore，跨页切走不中断且保留输出/事件/溯源/demoId）
 */
function useDemoScopedSSE(enabled: boolean) {
  const isStreaming = useDemoStore((s) => (enabled ? s.isStreaming : false))
  const output = useDemoStore((s) => (enabled ? s.output : ''))
  const events = useDemoStore((s) => (enabled ? s.events : EMPTY_EVENTS))
  const sources = useDemoStore((s) => (enabled ? s.sources : EMPTY_SOURCES))
  const lastEventIsText = useDemoStore((s) => (enabled ? s.lastEventIsText : false))

  // 记录当前组件挂载态：卸载时只停止触发页面回调（防泄漏），不误杀跨页 Demo 流
  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
    }
  }, [])

  const stream = useCallback(async (
    generatorFn: GeneratorFn,
    options: UseSSEStreamOptions = {}
  ) => {
    const { onChunk, onDone, onError } = options
    const store = useDemoStore.getState()

    // 若已有进行中的旧 Demo 流，先安全中止并丢弃旧帧缓冲
    if (activeDemoController) {
      activeDemoController.abort()
      activeDemoController = null
    }
    discardDemoTextBuffer()

    const controller = new AbortController()
    activeDemoController = controller
    const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()
    store.reset()
    store.setIsStreaming(true)

    try {
      for await (const chunk of generatorFn(controller.signal)) {
        if (controller.signal.aborted) break

        if (isTextChunk(chunk.event)) {
          // 文本增量按帧合批写入 output，不再全量浅拷贝 events 数组或逐 Token 触发重渲染
          enqueueDemoTextDelta(chunk.data)
        } else {
          flushDemoTextBuffer()
          if (chunk.event === 'sources') {
            const parsedSources = parseSourcesChunk(chunk.data)
            if (parsedSources) {
              useDemoStore.getState().setSources(parsedSources)
            }
          } else if (chunk.event === 'metadata' || chunk.event === 'done') {
            const demoId = extractMetadataDemoId(chunk.data)
            if (demoId) {
              useDemoStore.getState().setLatestGeneratedDemoId(demoId)
            }
          }
          useDemoStore.getState().addEvent(chunk)
        }

        if (mountedRef.current) {
          onChunk?.(chunk)
        }
      }

      if (!controller.signal.aborted) {
        flushDemoTextBuffer()
        if (mountedRef.current) {
          onDone?.()
        }
      }
    } catch (err) {
      if (controller.signal.aborted || isAbortError(err)) return
      flushDemoTextBuffer()
      const error = err instanceof Error ? err : new Error(String(err))
      const durationMs = Math.max(
        0,
        Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
      )
      const apiMeta = error instanceof ApiError ? error : null
      reportClientError({
        requestId: apiMeta?.requestId,
        errorSummary: error.message,
        errorDetail: error.stack || `SSETransportError: ${error.message}`,
        errorType: 'SSETransportError',
        stage: 'sse',
        method: apiMeta?.method || 'POST',
        path: apiMeta?.path || '/api/demos/generate',
        durationMs,
      })
      if (mountedRef.current) {
        onError?.(error)
      }
      throw error
    } finally {
      if (activeDemoController === controller) {
        flushDemoTextBuffer()
        activeDemoController = null
        useDemoStore.getState().setIsStreaming(false)
      }
    }
  }, [])

  const cancel = useCallback(() => {
    flushDemoTextBuffer()
    if (activeDemoController) {
      activeDemoController.abort()
      activeDemoController = null
    }
    useDemoStore.getState().setIsStreaming(false)
  }, [])

  const reset = useCallback(() => {
    discardDemoTextBuffer()
    if (activeDemoController) {
      activeDemoController.abort()
      activeDemoController = null
    }
    useDemoStore.getState().reset()
  }, [])

  return { isStreaming, output, events, sources, lastEventIsText, stream, cancel, reset }
}

/**
 * 组件隔离 SSE Hook（独立本地状态，适用于 Skills 提取等场景，绝不污染 DemoStore）
 */
export function useLocalSSE() {
  const [isStreaming, setIsStreaming] = useState(false)
  const [output, setOutput] = useState('')
  const [events, setEvents] = useState<SSEChunk[]>([])
  const [sources, setSources] = useState<DemoSourceItem[]>([])
  const [lastEventIsText, setLastEventIsText] = useState(false)

  const abortRef = useRef<AbortController | null>(null)
  const mountedRef = useRef(true)
  const lastEventIsTextRef = useRef(false)
  const pendingTextRef = useRef('')
  const flushRafRef = useRef<number | null>(null)
  const flushTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)

  const cancelScheduledFlush = useCallback(() => {
    if (
      flushRafRef.current !== null &&
      typeof window !== 'undefined' &&
      typeof window.cancelAnimationFrame === 'function'
    ) {
      window.cancelAnimationFrame(flushRafRef.current)
      flushRafRef.current = null
    }
    if (flushTimerRef.current !== null) {
      clearTimeout(flushTimerRef.current)
      flushTimerRef.current = null
    }
  }, [])

  const flushBufferedText = useCallback(() => {
    cancelScheduledFlush()
    const buffered = pendingTextRef.current
    if (!buffered) return
    pendingTextRef.current = ''
    if (!mountedRef.current) return
    setOutput((prev) => prev + buffered)
    if (!lastEventIsTextRef.current) {
      lastEventIsTextRef.current = true
      setLastEventIsText(true)
    }
  }, [cancelScheduledFlush])

  const discardBufferedText = useCallback(() => {
    cancelScheduledFlush()
    pendingTextRef.current = ''
  }, [cancelScheduledFlush])

  const enqueueTextDelta = useCallback(
    (delta: string) => {
      if (!delta) return
      pendingTextRef.current += delta
      if (flushRafRef.current !== null || flushTimerRef.current !== null) return
      if (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
        flushRafRef.current = window.requestAnimationFrame(() => {
          flushBufferedText()
        })
      } else {
        flushTimerRef.current = setTimeout(() => {
          flushBufferedText()
        }, 16)
      }
    },
    [flushBufferedText]
  )

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      // 隔离流随组件卸载一并中止并清理帧缓冲，避免连接与定时器泄漏
      discardBufferedText()
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [discardBufferedText])

  const stream = useCallback(async (
    generatorFn: GeneratorFn,
    options: UseSSEStreamOptions = {}
  ) => {
    const { onChunk, onDone, onError } = options

    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
    discardBufferedText()

    const controller = new AbortController()
    abortRef.current = controller
    const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()

    lastEventIsTextRef.current = false
    setLastEventIsText(false)
    setOutput('')
    setEvents([])
    setSources([])
    setIsStreaming(true)

    try {
      for await (const chunk of generatorFn(controller.signal)) {
        if (controller.signal.aborted || !mountedRef.current) break

        if (isTextChunk(chunk.event)) {
          enqueueTextDelta(chunk.data)
        } else {
          flushBufferedText()
          if (lastEventIsTextRef.current) {
            lastEventIsTextRef.current = false
            setLastEventIsText(false)
          }
          if (chunk.event === 'sources') {
            const parsedSources = parseSourcesChunk(chunk.data)
            if (parsedSources) {
              setSources(parsedSources)
            }
          }
          setEvents((prev) => appendCoalescedEvent(prev, chunk))
        }

        onChunk?.(chunk)
      }

      if (!controller.signal.aborted && mountedRef.current) {
        flushBufferedText()
        onDone?.()
      }
    } catch (err) {
      if (controller.signal.aborted || isAbortError(err)) {
        discardBufferedText()
        return
      }
      flushBufferedText()
      const error = err instanceof Error ? err : new Error(String(err))
      const durationMs = Math.max(
        0,
        Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
      )
      const apiMeta = error instanceof ApiError ? error : null
      reportClientError({
        requestId: apiMeta?.requestId,
        errorSummary: error.message,
        errorDetail: error.stack || `SSETransportError: ${error.message}`,
        errorType: 'SSETransportError',
        stage: 'sse',
        method: apiMeta?.method || 'POST',
        path: apiMeta?.path,
        durationMs,
      })
      if (mountedRef.current) {
        onError?.(error)
      }
      throw error
    } finally {
      if (abortRef.current === controller) {
        flushBufferedText()
        abortRef.current = null
        if (mountedRef.current) {
          setIsStreaming(false)
        }
      }
    }
  }, [discardBufferedText, enqueueTextDelta, flushBufferedText])

  const cancel = useCallback(() => {
    flushBufferedText()
    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
    if (mountedRef.current) {
      setIsStreaming(false)
    }
  }, [flushBufferedText])

  const reset = useCallback(() => {
    discardBufferedText()
    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
    if (mountedRef.current) {
      lastEventIsTextRef.current = false
      setLastEventIsText(false)
      setIsStreaming(false)
      setOutput('')
      setEvents([])
      setSources([])
    }
  }, [discardBufferedText])

  return { isStreaming, output, events, sources, lastEventIsText, stream, cancel, reset }
}

/**
 * 统一 SSE 流式 Hook：
 * - 默认（scope = 'demo'）绑定全局 demoStore，供 DemoPage 跨页续传；
 * - 传入 { scope: 'local' } 时隔离为组件本地状态（与 useLocalSSE 等价），供 SkillsPage 等复用。
 */
export function useSSE(config: UseSSEConfig = {}) {
  const scope = config.scope ?? 'demo'
  // 仅在 demo 模式下订阅全局 store，local 模式选择器返回稳定常量零重渲染开销
  const demoState = useDemoScopedSSE(scope === 'demo')
  const localState = useLocalSSE()
  return scope === 'local' ? localState : demoState
}
