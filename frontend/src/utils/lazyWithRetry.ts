import { lazy, type ComponentType, type LazyExoticComponent } from 'react'

const CHUNK_RELOAD_STORAGE_KEY = 'devknowledge.chunk_reload_guard'
const CHUNK_RELOAD_COOLDOWN_MS = 15_000
const DEFAULT_RETRY_DELAY_MS = 250

const DYNAMIC_IMPORT_ERROR_PATTERNS = [
  /failed to fetch dynamically imported module/i,
  /error loading dynamically imported module/i,
  /importing a module script failed/i,
  /unable to preload css/i,
  /chunkloaderror/i,
  /loading chunk [\w-]+ failed/i,
  /loading css chunk [\w-]+ failed/i,
]

export interface ChunkRetryOptions {
  /** 首次失败后重试前的短暂等待时间（ms），用于抗瞬时网络/隧道抖动 */
  retryDelayMs?: number
  /** 注入刷新行为（便于单元测试，默认 window.location.reload） */
  reload?: () => void
  /** 注入当前时间（便于单元测试，默认 Date.now） */
  now?: () => number
  /** 注入当前路径标识（便于单元测试，默认当前 pathname + search） */
  getLocationKey?: () => string
}

/** 判断异常是否属于 Vite / 浏览器动态模块（Chunk）拉取失败 */
export function isDynamicImportError(error: unknown): boolean {
  if (!error) return false
  const message =
    typeof error === 'string'
      ? error
      : error instanceof Error
        ? `${error.name}: ${error.message}`
        : typeof error === 'object' && 'message' in error
          ? String((error as { message?: unknown }).message ?? '')
          : ''
  return DYNAMIC_IMPORT_ERROR_PATTERNS.some((pattern) => pattern.test(message))
}

function defaultGetLocationKey(): string {
  if (typeof window === 'undefined') return '/'
  return `${window.location.pathname}${window.location.search}`
}

function defaultReload(): void {
  if (typeof window !== 'undefined') {
    window.location.reload()
  }
}

/**
 * 在发版后旧 chunk hash 失效时自动触发单次页面刷新拉取最新 index.html。
 * 使用 sessionStorage 做 15 秒冷却防死循环：若刚刷新过仍失败，则返回 false 交由错误边界承接。
 */
export function tryReloadOnceForChunkError(
  options?: Pick<ChunkRetryOptions, 'reload' | 'now' | 'getLocationKey'>
): boolean {
  const now = (options?.now ?? Date.now)()
  const locationKey = (options?.getLocationKey ?? defaultGetLocationKey)()
  const reload = options?.reload ?? defaultReload

  try {
    const raw = window.sessionStorage.getItem(CHUNK_RELOAD_STORAGE_KEY)
    if (raw) {
      const parsed = JSON.parse(raw) as { key?: string; at?: number }
      if (
        parsed.key === locationKey &&
        typeof parsed.at === 'number' &&
        now - parsed.at < CHUNK_RELOAD_COOLDOWN_MS
      ) {
        return false
      }
    }
    window.sessionStorage.setItem(
      CHUNK_RELOAD_STORAGE_KEY,
      JSON.stringify({ key: locationKey, at: now })
    )
  } catch {
    // 隐私模式禁用 sessionStorage 时直接放弃自动刷新，交由错误边界提示手动刷新，绝不冒死循环风险
    return false
  }

  reload()
  return true
}

function sleep(ms: number): Promise<void> {
  if (ms <= 0) return Promise.resolve()
  return new Promise((resolve) => window.setTimeout(resolve, ms))
}

/**
 * 动态导入容错执行器：
 * 1. 命中动态模块拉取失败时，先等待短延迟静默重试 1 次（化解 Cloudflare Tunnel / 穿透瞬时抖动）；
 * 2. 若仍失败（通常是重新 build 后旧 hash chunk 已被清空），触发单次冷却保护的页面刷新拉取新入口；
 * 3. 若冷却期内仍失败或非 chunk 错误，正常抛出交由外层 ErrorBoundary 展示恢复界面。
 */
export async function importWithRetry<T>(
  importer: () => Promise<T>,
  options?: ChunkRetryOptions
): Promise<T> {
  try {
    return await importer()
  } catch (firstError) {
    if (!isDynamicImportError(firstError)) {
      throw firstError
    }

    await sleep(options?.retryDelayMs ?? DEFAULT_RETRY_DELAY_MS)

    try {
      return await importer()
    } catch (secondError) {
      if (isDynamicImportError(secondError) && tryReloadOnceForChunkError(options)) {
        // 页面正在刷新，保持 pending 避免刷新瞬间闪出错误界面
        return new Promise<T>(() => {})
      }
      throw secondError
    }
  }
}

/** 带瞬时重试与发版自动刷新恢复的 React.lazy 封装 */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
export function lazyWithRetry<T extends ComponentType<any>>(
  importer: () => Promise<{ default: T }>,
  options?: ChunkRetryOptions
): LazyExoticComponent<T> {
  return lazy(() => importWithRetry(importer, options))
}

/**
 * 注册 Vite 官方 `vite:preloadError` 监听：
 * 当新版本发布清空旧产物导致懒加载关联 JS/CSS 预加载失败时，自动单次刷新拉取最新资源。
 */
export function installVitePreloadErrorHandler(
  options?: Pick<ChunkRetryOptions, 'reload' | 'now' | 'getLocationKey'>
): () => void {
  if (typeof window === 'undefined') return () => {}

  const handler = (event: Event) => {
    if (tryReloadOnceForChunkError(options)) {
      event.preventDefault()
    }
  }

  window.addEventListener('vite:preloadError', handler)
  return () => window.removeEventListener('vite:preloadError', handler)
}
