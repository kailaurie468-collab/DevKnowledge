import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { useDemoStore } from '@/stores/demoStore'
import { reportClientError } from '@/utils/errorReporting'
import type { DemoSourceItem } from '@/types/api'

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

/** 容错解析后端下发的 event: sources JSON 列表，兼容 sourceType 与 type 字段 */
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
      const sourceType: 'rag' | 'wiki' =
        rawType === 'wiki' || rawType === 'rag'
          ? rawType
          : pagePath
            ? 'wiki'
            : 'rag'
      const title =
        typeof record.title === 'string' && record.title.trim()
          ? record.title
          : filename || pagePath || '参考来源'
      const snippet =
        typeof record.snippet === 'string'
          ? record.snippet
          : typeof record.summary === 'string'
            ? record.summary
            : ''
      const score = typeof record.score === 'number' ? record.score : undefined
      const category = typeof record.category === 'string' ? record.category : undefined
      items.push({
        sourceType,
        type: sourceType,
        title,
        snippet,
        score,
        pagePath,
        category,
        filename,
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

/**
 * 全局 Demo SSE Hook（使用 useDemoStore，跨页切走不中断且保留输出/事件/溯源）
 */
function useDemoScopedSSE(enabled: boolean) {
  const isStreaming = useDemoStore((s) => (enabled ? s.isStreaming : false))
  const output = useDemoStore((s) => (enabled ? s.output : ''))
  const events = useDemoStore((s) => (enabled ? s.events : EMPTY_EVENTS))
  const sources = useDemoStore((s) => (enabled ? s.sources : EMPTY_SOURCES))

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

    // 若已有进行中的旧 Demo 流，先安全中止
    if (activeDemoController) {
      activeDemoController.abort()
      activeDemoController = null
    }

    const controller = new AbortController()
    activeDemoController = controller
    const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()
    store.reset()
    store.setIsStreaming(true)

    try {
      for await (const chunk of generatorFn(controller.signal)) {
        if (controller.signal.aborted) break

        if (chunk.event === 'text' || chunk.event === 'message') {
          useDemoStore.getState().appendOutput(chunk.data)
        } else if (chunk.event === 'sources') {
          const parsedSources = parseSourcesChunk(chunk.data)
          if (parsedSources) {
            useDemoStore.getState().setSources(parsedSources)
          }
        }

        useDemoStore.getState().addEvent(chunk)
        if (mountedRef.current) {
          onChunk?.(chunk)
        }
      }

      if (!controller.signal.aborted && mountedRef.current) {
        onDone?.()
      }
    } catch (err) {
      if (controller.signal.aborted || isAbortError(err)) return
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
        activeDemoController = null
        useDemoStore.getState().setIsStreaming(false)
      }
    }
  }, [])

  const cancel = useCallback(() => {
    if (activeDemoController) {
      activeDemoController.abort()
      activeDemoController = null
    }
    useDemoStore.getState().setIsStreaming(false)
  }, [])

  const reset = useCallback(() => {
    if (activeDemoController) {
      activeDemoController.abort()
      activeDemoController = null
    }
    useDemoStore.getState().reset()
  }, [])

  return { isStreaming, output, events, sources, stream, cancel, reset }
}

/**
 * 组件隔离 SSE Hook（独立本地状态，适用于 Skills 提取等场景，绝不污染 DemoStore）
 */
export function useLocalSSE() {
  const [isStreaming, setIsStreaming] = useState(false)
  const [output, setOutput] = useState('')
  const [events, setEvents] = useState<SSEChunk[]>([])
  const [sources, setSources] = useState<DemoSourceItem[]>([])

  const abortRef = useRef<AbortController | null>(null)
  const mountedRef = useRef(true)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      // 隔离流随组件卸载一并中止，避免连接与状态泄漏
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  const stream = useCallback(async (
    generatorFn: GeneratorFn,
    options: UseSSEStreamOptions = {}
  ) => {
    const { onChunk, onDone, onError } = options

    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }

    const controller = new AbortController()
    abortRef.current = controller
    const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()

    setOutput('')
    setEvents([])
    setSources([])
    setIsStreaming(true)

    try {
      for await (const chunk of generatorFn(controller.signal)) {
        if (controller.signal.aborted || !mountedRef.current) break

        if (chunk.event === 'text' || chunk.event === 'message') {
          setOutput((prev) => prev + chunk.data)
        } else if (chunk.event === 'sources') {
          const parsedSources = parseSourcesChunk(chunk.data)
          if (parsedSources) {
            setSources(parsedSources)
          }
        }

        setEvents((prev) => [...prev, chunk])
        onChunk?.(chunk)
      }

      if (!controller.signal.aborted && mountedRef.current) {
        onDone?.()
      }
    } catch (err) {
      if (controller.signal.aborted || isAbortError(err)) return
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
        abortRef.current = null
        if (mountedRef.current) {
          setIsStreaming(false)
        }
      }
    }
  }, [])

  const cancel = useCallback(() => {
    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
    if (mountedRef.current) {
      setIsStreaming(false)
    }
  }, [])

  const reset = useCallback(() => {
    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
    if (mountedRef.current) {
      setIsStreaming(false)
      setOutput('')
      setEvents([])
      setSources([])
    }
  }, [])

  return { isStreaming, output, events, sources, stream, cancel, reset }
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
