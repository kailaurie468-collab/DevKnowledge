import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  importWithRetry,
  installVitePreloadErrorHandler,
  isDynamicImportError,
  tryReloadOnceForChunkError,
} from '@/utils/lazyWithRetry'

describe('lazyWithRetry 动态模块加载容错与发版自愈', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    sessionStorage.clear()
  })

  it('准确识别常见浏览器的动态导入失败与 ChunkLoadError，放行普通业务错误', () => {
    expect(
      isDynamicImportError(
        new TypeError(
          'Failed to fetch dynamically imported module: https://example.trycloudflare.com/assets/DemoPage-D65lsVaL.js'
        )
      )
    ).toBe(true)
    expect(isDynamicImportError(new Error('Importing a module script failed.'))).toBe(true)
    expect(isDynamicImportError(new Error('error loading dynamically imported module'))).toBe(true)
    expect(isDynamicImportError(new Error('ChunkLoadError: Loading chunk 12 failed'))).toBe(true)

    expect(isDynamicImportError(new Error('Cannot read properties of undefined'))).toBe(false)
    expect(isDynamicImportError(null)).toBe(false)
  })

  it('首次网络抖动失败时自动无感重试 1 次并成功返回模块，不触发页面刷新', async () => {
    const reload = vi.fn()
    const importer = vi
      .fn<() => Promise<{ default: string }>>()
      .mockRejectedValueOnce(new TypeError('Failed to fetch dynamically imported module: /a.js'))
      .mockResolvedValueOnce({ default: 'DemoPage' })

    const mod = await importWithRetry(importer, { retryDelayMs: 0, reload })
    expect(mod).toEqual({ default: 'DemoPage' })
    expect(importer).toHaveBeenCalledTimes(2)
    expect(reload).not.toHaveBeenCalled()
  })

  it('发版旧 chunk 彻底 404 时：首次触发单次 reload，15 秒冷却内再次失败不再死循环刷新而是抛出错误', async () => {
    const reload = vi.fn()
    const chunkErr = new TypeError(
      'Failed to fetch dynamically imported module: https://demo.trycloudflare.com/assets/DemoPage-old.js'
    )
    const importer = vi.fn().mockRejectedValue(chunkErr)

    // 第 1 次遇到彻底 404：重试 1 次仍失败 → 触发 1 次 reload，返回 pending 避免闪红屏
    const firstAttempt = importWithRetry(importer, {
      retryDelayMs: 0,
      reload,
      now: () => 1_000,
      getLocationKey: () => '/demos',
    })
    let settled = false
    void firstAttempt.finally(() => {
      settled = true
    })

    await vi.waitFor(() => {
      expect(reload).toHaveBeenCalledTimes(1)
    })
    expect(importer).toHaveBeenCalledTimes(2)
    expect(settled).toBe(false)

    // 5 秒后（冷却期内）仍失败：不再 reload，抛出原始错误交由 ErrorBoundary 承接
    await expect(
      importWithRetry(importer, {
        retryDelayMs: 0,
        reload,
        now: () => 6_000,
        getLocationKey: () => '/demos',
      })
    ).rejects.toThrow(/Failed to fetch dynamically imported module/)
    expect(reload).toHaveBeenCalledTimes(1)

    // 超过 15 秒冷却窗口后再次遇到发版失效，可重新允许单次自愈刷新
    expect(
      tryReloadOnceForChunkError({
        reload,
        now: () => 20_000,
        getLocationKey: () => '/demos',
      })
    ).toBe(true)
    expect(reload).toHaveBeenCalledTimes(2)
  })

  it('普通业务错误不重试也不触发页面刷新', async () => {
    const reload = vi.fn()
    const importer = vi.fn().mockRejectedValue(new Error('Syntax bug inside module'))

    await expect(importWithRetry(importer, { retryDelayMs: 0, reload })).rejects.toThrow(
      'Syntax bug inside module'
    )
    expect(importer).toHaveBeenCalledTimes(1)
    expect(reload).not.toHaveBeenCalled()
  })

  it('installVitePreloadErrorHandler 捕获 vite:preloadError 并在首次失败时阻止默认报错并刷新', () => {
    const reload = vi.fn()
    const cleanup = installVitePreloadErrorHandler({
      reload,
      now: () => 50_000,
      getLocationKey: () => '/demos',
    })

    const firstEvent = new Event('vite:preloadError', { cancelable: true })
    window.dispatchEvent(firstEvent)
    expect(firstEvent.defaultPrevented).toBe(true)
    expect(reload).toHaveBeenCalledTimes(1)

    // 冷却期内第二次不再刷新也不吞掉事件
    const secondEvent = new Event('vite:preloadError', { cancelable: true })
    window.dispatchEvent(secondEvent)
    expect(secondEvent.defaultPrevented).toBe(false)
    expect(reload).toHaveBeenCalledTimes(1)

    cleanup()
  })
})
