import { Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import {
  FiAlertCircle,
  FiAlertTriangle,
  FiArrowLeft,
  FiBookOpen,
  FiCheckCircle,
  FiCpu,
  FiDatabase,
  FiDownload,
  FiFileText,
  FiGitBranch,
  FiLink,
  FiMenu,
  FiRefreshCw,
  FiSearch,
  FiShield,
  FiTag,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import { wikiApi, type WikiPageEntry } from '@/api/wiki'
import { useAuthStore } from '@/stores/authStore'
import { useNotify } from '@/stores/notify'
import { WikiUpload } from '@/components/wiki/WikiUpload'
import { WikiGraphErrorBoundary } from '@/components/wiki/WikiGraphErrorBoundary'
import {
  Badge,
  Button,
  Card,
  ConfirmDialog,
} from '@/components/ui'
import { MarkdownView, parseFrontmatter } from '@/components/ui/MarkdownView'
import type { BadgeVariant } from '@/components/ui'
import type {
  WikiFailedDocument,
  WikiGraphData,
  WikiLintResult,
} from '@/types/wiki'

import { lazyWithRetry } from '@/utils/lazyWithRetry'

/** 按需懒加载 3D 图谱（避免将 Three.js 930KB 捆绑进 WikiPage 主 chunk） */
const WikiGraph3D = lazyWithRetry(() =>
  import('@/components/wiki/WikiGraph3D').then((m) => ({ default: m.WikiGraph3D }))
)

type WikiTab = 'content' | 'graph' | 'upload' | 'lint'
type CategoryFilter = 'all' | 'entity' | 'concept' | 'source'

interface DeleteConfirmState {
  type: 'document' | 'failed'
  docId: string
  label: string
}

const CATEGORY_META: Record<string, { label: string; badge: BadgeVariant }> = {
  entity: { label: '实体', badge: 'slate' },
  concept: { label: '概念', badge: 'sage' },
  source: { label: '来源', badge: 'amber' },
  summary: { label: '摘要', badge: 'neutral' },
}

const FRONTMATTER_KEY_LABELS: Record<string, string> = {
  type: '类型',
  category: '分类',
  tags: '标签',
  sources: '来源',
  source: '来源',
  created: '创建于',
  createdAt: '创建于',
  updated: '更新于',
  updatedAt: '更新于',
  author: '作者',
  aliases: '别名',
  related: '关联',
  status: '状态',
  versionTag: '版本',
  version_tag: '版本',
  stale: '源文档状态',
}

function getWikiStatusMeta(status?: string): {
  label: string
  variant: BadgeVariant
  dot?: boolean
} | null {
  if (!status) return null
  const normalized = status.trim().toLowerCase()
  if (normalized === 'active') {
    return { label: '正常', variant: 'sage', dot: true }
  }
  if (normalized === 'deprecated') {
    return { label: '已过时', variant: 'neutral' }
  }
  if (normalized === 'conflicting') {
    return { label: '存在冲突', variant: 'amber', dot: true }
  }
  return { label: status, variant: 'neutral' }
}

function resolvePageMeta(
  entry: WikiPageEntry | null,
  frontmatter?: Record<string, string | string[]>
): { versionTag?: string; status?: string; stale: boolean } {
  const fmVersion =
    typeof frontmatter?.versionTag === 'string'
      ? frontmatter.versionTag.trim()
      : typeof frontmatter?.version_tag === 'string'
        ? frontmatter.version_tag.trim()
        : undefined
  const fmStatus =
    typeof frontmatter?.status === 'string' ? frontmatter.status.trim() : undefined
  const fmStale =
    typeof frontmatter?.stale === 'string'
      ? frontmatter.stale.trim().toLowerCase() === 'true'
      : false

  return {
    versionTag: entry?.versionTag?.trim() || fmVersion || undefined,
    status: entry?.status?.trim() || fmStatus || undefined,
    stale: Boolean(entry?.stale) || fmStale,
  }
}

function normalizeWikiKey(raw: string): string {
  return raw
    .trim()
    .replace(/\\/g, '/')
    .replace(/^\/+/, '')
    .replace(/\.md$/i, '')
    .toLowerCase()
}

function getBaseName(path: string): string {
  const normalized = normalizeWikiKey(path)
  const idx = normalized.lastIndexOf('/')
  return idx === -1 ? normalized : normalized.slice(idx + 1)
}

/**
 * 解析 [[目标]] 对应的 Wiki 页面条目：
 * 优先级：pagePath 精确匹配 -> title 忽略大小写 -> 文件名去目录与 .md -> 空格/连字符归一匹配
 */
function findWikiPageByTarget(pages: WikiPageEntry[], target: string): WikiPageEntry | null {
  const trimmed = target.trim()
  if (!trimmed) return null
  const normalizedTarget = normalizeWikiKey(trimmed)
  const lowerTarget = trimmed.toLowerCase()

  // 1. pagePath 精确匹配（兼容带或不带 .md）
  const byPath = pages.find(
    (p) => p.pagePath === trimmed || normalizeWikiKey(p.pagePath) === normalizedTarget
  )
  if (byPath) return byPath

  // 2. title 忽略大小写匹配
  const byTitle = pages.find((p) => p.title.trim().toLowerCase() === lowerTarget)
  if (byTitle) return byTitle

  // 3. 文件名（去目录与 .md）匹配
  const targetBase = getBaseName(trimmed)
  const byBase = pages.find((p) => getBaseName(p.pagePath) === targetBase)
  if (byBase) return byBase

  // 4. 空格/连字符/下划线宽松归一匹配
  const compactTarget = targetBase.replace(/[\s_-]+/g, '')
  if (compactTarget) {
    const byCompact = pages.find(
      (p) =>
        p.title.trim().toLowerCase().replace(/[\s_-]+/g, '') === compactTarget ||
        getBaseName(p.pagePath).replace(/[\s_-]+/g, '') === compactTarget
    )
    if (byCompact) return byCompact
  }

  return null
}

function formatDateShort(raw?: string): string {
  if (!raw) return ''
  const date = new Date(raw)
  if (Number.isNaN(date.getTime())) return raw
  return date.toLocaleDateString('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  })
}

/** 将后端或网络返回的生硬英文错误映射为友好中文提示 */
function toFriendlyWikiError(err: unknown, fallback: string): string {
  const raw = err instanceof Error ? err.message.trim() : ''
  if (!raw) return fallback
  if (/internal server error|http\s*500/i.test(raw)) {
    return '服务暂时异常，请稍后重试'
  }
  if (/bad gateway|service unavailable|gateway timeout|http\s*50[234]/i.test(raw)) {
    return '后端服务暂不可用，请稍后再试'
  }
  if (/unauthorized|http\s*401/i.test(raw)) {
    return '登录已过期，请重新登录'
  }
  if (/forbidden|http\s*403/i.test(raw)) {
    return '无权访问该 Wiki 资源'
  }
  if (/not found|http\s*404/i.test(raw)) {
    return '未找到请求的 Wiki 页面或文档'
  }
  if (/failed to fetch|networkerror|load failed/i.test(raw)) {
    return '网络连接异常，请检查网络或确认服务已启动'
  }
  return raw
}

function GraphLoadingSkeleton() {
  return (
    <div className="flex-1 h-full flex flex-col items-center justify-center p-8 bg-[var(--surface-canvas)] text-center space-y-4">
      <div className="w-16 h-16 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] flex items-center justify-center">
        <FiGitBranch className="w-7 h-7 text-[var(--accent-primary)] animate-pulse" />
      </div>
      <div className="space-y-1">
        <p className="text-sm font-medium text-[var(--text-primary)]">
          正在加载 3D 知识图谱引擎…
        </p>
        <p className="text-xs text-[var(--text-muted)]">
          图谱模块按需懒加载，首次打开需要片刻准备 WebGL 场景
        </p>
      </div>
    </div>
  )
}

export function WikiPage() {
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const { notify } = useNotify()
  const location = useLocation()
  const [searchParams, setSearchParams] = useSearchParams()

  const [pages, setPages] = useState<WikiPageEntry[]>([])
  const [selectedPage, setSelectedPage] = useState<string | null>(null)
  const [pageContent, setPageContent] = useState<string>('')
  const [pageLoading, setPageLoading] = useState(false)
  const [historyStack, setHistoryStack] = useState<string[]>([])

  const [graphData, setGraphData] = useState<WikiGraphData | null>(null)
  const [graphLoading, setGraphLoading] = useState(false)

  const [loading, setLoading] = useState(true)
  const [activeTab, setActiveTab] = useState<WikiTab>('content')
  const [activeCategory, setActiveCategory] = useState<CategoryFilter>('all')
  const [searchQuery, setSearchQuery] = useState('')
  const [mobileSidebarOpen, setMobileSidebarOpen] = useState(false)

  const [analyzing, setAnalyzing] = useState(false)
  const [lintResult, setLintResult] = useState<WikiLintResult | null>(null)
  const [linting, setLinting] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [failedDocs, setFailedDocs] = useState<WikiFailedDocument[]>([])

  const [deleteConfirm, setDeleteConfirm] = useState<DeleteConfirmState | null>(null)
  const [deleting, setDeleting] = useState(false)

  const lastLoadedPathRef = useRef<string | null>(null)
  const graphRequestedRef = useRef(false)

  const loadPages = useCallback(async () => {
    try {
      setLoading(true)
      setError(null)
      const data = await wikiApi.getPages()
      setPages(data || [])
    } catch (err) {
      setError(toFriendlyWikiError(err, '加载页面列表失败，请稍后重试'))
    } finally {
      setLoading(false)
    }
  }, [])

  const loadGraph = useCallback(async () => {
    graphRequestedRef.current = true
    try {
      setGraphLoading(true)
      const data = await wikiApi.getGraph()
      setGraphData(data)
    } catch (err) {
      console.error('加载图谱数据失败:', err)
    } finally {
      setGraphLoading(false)
    }
  }, [])

  const loadFailedDocs = useCallback(async () => {
    try {
      const docs = await wikiApi.getFailedDocuments()
      setFailedDocs(docs || [])
    } catch (err) {
      console.error('加载失败文档列表失败:', err)
    }
  }, [])

  useEffect(() => {
    if (!isAuthenticated) {
      graphRequestedRef.current = false
      setLoading(false)
      setPages([])
      setGraphData(null)
      setFailedDocs([])
      return
    }
    loadPages()
    loadFailedDocs()
  }, [isAuthenticated, loadFailedDocs, loadPages])

  // 图谱数据延迟到用户切入 3D 图谱页签且尚未拉取时按需加载
  useEffect(() => {
    if (!isAuthenticated || activeTab !== 'graph') return
    if (graphData !== null || graphRequestedRef.current) return
    void loadGraph()
  }, [activeTab, graphData, isAuthenticated, loadGraph])

  // 加载指定路径页面内容并同步 URL ?path=
  const openPage = useCallback(
    async (
      path: string,
      options: { pushHistory?: boolean; syncUrl?: boolean; switchToContent?: boolean } = {}
    ) => {
      const { pushHistory = false, syncUrl = true, switchToContent = true } = options

      if (pushHistory && selectedPage && selectedPage !== path) {
        setHistoryStack((prev) => [...prev.slice(-19), selectedPage])
      }

      lastLoadedPathRef.current = path
      setSelectedPage(path)
      setPageLoading(true)
      setMobileSidebarOpen(false)
      if (switchToContent) setActiveTab('content')

      if (syncUrl && searchParams.get('path') !== path) {
        const next = new URLSearchParams(searchParams)
        next.set('path', path)
        setSearchParams(next, { replace: true })
      }

      try {
        const content = await wikiApi.getPage(path)
        if (lastLoadedPathRef.current !== path) return
        setPageContent(content || '（页面内容为空）')
      } catch (err) {
        if (lastLoadedPathRef.current !== path) return
        const msg = toFriendlyWikiError(err, '加载失败，请稍后重试')
        setPageContent('')
        notify(`加载页面失败：${msg}`, 'error')
      } finally {
        if (lastLoadedPathRef.current === path) {
          setPageLoading(false)
        }
      }
    },
    [notify, searchParams, selectedPage, setSearchParams]
  )

  // 监听 URL ?path=... 外部直达（如 DemoPage 引用溯源跳转）
  useEffect(() => {
    if (!isAuthenticated) return
    const queryPath = searchParams.get('path')
    if (!queryPath || queryPath === lastLoadedPathRef.current) return
    openPage(queryPath, { pushHistory: false, syncUrl: false, switchToContent: true })
  }, [isAuthenticated, openPage, searchParams])

  // 返回上一浏览页
  const handleGoBack = () => {
    if (historyStack.length === 0) return
    const prevPath = historyStack[historyStack.length - 1]
    setHistoryStack((prev) => prev.slice(0, -1))
    openPage(prevPath, { pushHistory: false, syncUrl: true, switchToContent: true })
  }

  // 解析 frontmatter 为 Notion 风格属性元数据
  const parsedDoc = useMemo(() => parseFrontmatter(pageContent), [pageContent])

  // [[页面名]] 双链存在性判断
  const resolveWikiLink = useCallback(
    (target: string) => Boolean(findWikiPageByTarget(pages, target)),
    [pages]
  )

  // [[页面名]] 双链点击跳转
  const handleWikiLinkClick = useCallback(
    (target: string) => {
      const matched = findWikiPageByTarget(pages, target)
      if (matched) {
        openPage(matched.pagePath, { pushHistory: true, syncUrl: true, switchToContent: true })
      } else {
        notify(`未找到对应 Wiki 页面「${target}」`, 'info')
      }
    },
    [notify, openPage, pages]
  )

  // 上传成功刷新（仅已打开过图谱时同步刷新，否则失效待切到图谱页签再按需拉取）
  const handleUploadSuccess = useCallback(() => {
    loadPages()
    loadFailedDocs()
    if (graphRequestedRef.current) {
      void loadGraph()
    } else {
      setGraphData(null)
    }
  }, [loadFailedDocs, loadGraph, loadPages])

  // 深度分析 / 失败文档重试
  const handleAnalyze = async (docId: string) => {
    try {
      setAnalyzing(true)
      const res = await wikiApi.analyzeDocument(docId)
      if (res.status === 'error') {
        notify(res.message || '深度分析失败', 'error')
      } else {
        notify(res.message || '深度分析完成', 'success')
      }
      const tasks: Promise<unknown>[] = [loadPages(), loadFailedDocs()]
      if (graphRequestedRef.current) {
        tasks.push(loadGraph())
      } else {
        setGraphData(null)
      }
      await Promise.all(tasks)
      if (selectedPage) {
        openPage(selectedPage, { pushHistory: false, syncUrl: false, switchToContent: false })
      }
    } catch (err) {
      notify(toFriendlyWikiError(err, '深度分析失败，请稍后重试'), 'error')
    } finally {
      setAnalyzing(false)
    }
  }

  // 确认删除（文档或失败文档）
  const handleConfirmDelete = async () => {
    if (!deleteConfirm) return
    setDeleting(true)
    try {
      await wikiApi.deleteDocument(deleteConfirm.docId)
      if (deleteConfirm.type === 'document') {
        setSelectedPage(null)
        setPageContent('')
        lastLoadedPathRef.current = null
        if (searchParams.has('path')) {
          const next = new URLSearchParams(searchParams)
          next.delete('path')
          setSearchParams(next, { replace: true })
        }
        const tasks: Promise<unknown>[] = [loadPages()]
        if (graphRequestedRef.current) {
          tasks.push(loadGraph())
        } else {
          setGraphData(null)
        }
        await Promise.all(tasks)
      } else {
        await loadFailedDocs()
      }
      setDeleteConfirm(null)
      notify('已删除相关 Wiki 文档', 'success')
    } catch (err) {
      notify(toFriendlyWikiError(err, '删除失败，请稍后重试'), 'error')
    } finally {
      setDeleting(false)
    }
  }

  // Lint 健康检查
  const handleLint = async () => {
    try {
      setLinting(true)
      setActiveTab('lint')
      const result = await wikiApi.lint()
      setLintResult(result)
      notify('健康检查已完成', 'success')
    } catch (err) {
      notify(toFriendlyWikiError(err, '健康检查失败，请稍后重试'), 'error')
    } finally {
      setLinting(false)
    }
  }

  // 分类计数与过滤
  const categoryCounts = useMemo(
    () => ({
      all: pages.length,
      entity: pages.filter((p) => p.category === 'entity').length,
      concept: pages.filter((p) => p.category === 'concept').length,
      source: pages.filter((p) => p.category === 'source').length,
    }),
    [pages]
  )

  const filteredPages = useMemo(() => {
    const kw = searchQuery.trim().toLowerCase()
    return pages.filter((p) => {
      if (activeCategory !== 'all' && p.category !== activeCategory) return false
      if (!kw) return true
      return (
        p.title.toLowerCase().includes(kw) ||
        (p.summary || '').toLowerCase().includes(kw) ||
        p.pagePath.toLowerCase().includes(kw)
      )
    })
  }, [activeCategory, pages, searchQuery])

  const selectedPageEntry = useMemo(
    () => pages.find((p) => p.pagePath === selectedPage) || null,
    [pages, selectedPage]
  )
  const selectedDocId = selectedPageEntry?.docIds?.[0]
  const selectedPageMeta = useMemo(
    () => resolvePageMeta(selectedPageEntry, parsedDoc.metadata),
    [parsedDoc.metadata, selectedPageEntry]
  )
  const selectedStatusMeta = getWikiStatusMeta(selectedPageMeta.status)

  // 导出当前概念页为 Markdown 文件
  const handleExportMarkdown = () => {
    if (!selectedPage || !pageContent) return
    const safeName =
      (displayPageTitle || selectedPage.split('/').pop() || 'wiki-page')
        .replace(/[\\/:*?"<>|]/g, '-')
        .replace(/\.md$/i, '')
        .trim() || 'wiki-page'
    const blob = new Blob([pageContent], { type: 'text/markdown;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `${safeName}.md`
    document.body.appendChild(link)
    link.click()
    link.remove()
    window.setTimeout(() => URL.revokeObjectURL(url), 0)
    notify(`已导出 ${safeName}.md`, 'success')
  }

  // 汇总顶部 Notion 属性条目（优先使用 YAML frontmatter，缺失时补齐索引表元信息）
  const propertyRows = useMemo(() => {
    const rows: Array<{ key: string; label: string; value: string | string[] }> = []
    const seenKeys = new Set<string>()

    Object.entries(parsedDoc.metadata).forEach(([key, value]) => {
      if (key.toLowerCase() === 'title') return
      if (Array.isArray(value) && value.length === 0) return
      if (typeof value === 'string' && !value.trim()) return
      seenKeys.add(key.toLowerCase())
      let displayValue: string | string[] = value
      if (key.toLowerCase() === 'status' && typeof value === 'string') {
        displayValue = getWikiStatusMeta(value)?.label || value
      } else if (key.toLowerCase() === 'stale' && typeof value === 'string') {
        displayValue =
          value.trim().toLowerCase() === 'true' ? '源文档已变更/删除，待重编' : '已同步'
      }
      rows.push({
        key,
        label: FRONTMATTER_KEY_LABELS[key] || key,
        value: displayValue,
      })
    })

    if (selectedPageEntry) {
      if (!seenKeys.has('category') && !seenKeys.has('type') && selectedPageEntry.category) {
        rows.unshift({
          key: 'category',
          label: '分类',
          value: CATEGORY_META[selectedPageEntry.category]?.label || selectedPageEntry.category,
        })
      }
      if (!seenKeys.has('tags') && selectedPageEntry.tags && selectedPageEntry.tags.length > 0) {
        rows.push({
          key: 'tags',
          label: '标签',
          value: selectedPageEntry.tags,
        })
      }
      if (!seenKeys.has('updated') && !seenKeys.has('updatedat') && selectedPageEntry.updatedAt) {
        rows.push({
          key: 'updatedAt',
          label: '更新于',
          value: formatDateShort(selectedPageEntry.updatedAt),
        })
      }
    }

    return rows
  }, [parsedDoc.metadata, selectedPageEntry])

  const frontmatterTitle =
    typeof parsedDoc.metadata.title === 'string' && parsedDoc.metadata.title.trim()
      ? parsedDoc.metadata.title.trim()
      : null
  const displayPageTitle = frontmatterTitle || selectedPageEntry?.title || selectedPage || ''
  // 若正文首行已经是与文档标题一致的 H1，避免标题重复出现
  const bodyHasLeadingH1 = /^\s*#\s+/.test(parsedDoc.body)

  const lintIssueCount = lintResult
    ? (lintResult.contradictions?.length || 0) +
      (lintResult.orphanPages?.length || 0) +
      (lintResult.missingLinks?.length || 0)
    : 0

  // 渲染左侧燕麦暖纸页面树内容（桌面与移动抽屉共用）
  const sidebarBody = (
    <div className="flex flex-col h-full overflow-hidden">
      {/* 标题与快捷上传 */}
      <div className="px-3.5 pt-3.5 pb-2.5 border-b border-[var(--border-subtle)] space-y-2.5 shrink-0">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2 min-w-0">
            <FiGitBranch className="w-4 h-4 text-[var(--accent-primary)] shrink-0" />
            <span className="text-sm font-semibold text-[var(--text-primary)] truncate">
              Wiki 知识库
            </span>
          </div>
          <Button
            variant="secondary"
            size="sm"
            onClick={() => {
              setActiveTab('upload')
              setMobileSidebarOpen(false)
            }}
            icon={<FiDatabase className="w-3.5 h-3.5" />}
          >
            构建
          </Button>
        </div>

        {/* 页面搜索 */}
        <div className="relative">
          <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
          <input
            type="text"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="筛选页面或摘要…"
            className="w-full pl-8 pr-7 py-1.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-default)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
          />
          {searchQuery && (
            <button
              type="button"
              onClick={() => setSearchQuery('')}
              aria-label="清空筛选"
              className="absolute right-2 top-1/2 -translate-y-1/2 text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
            >
              <FiX className="w-3.5 h-3.5" />
            </button>
          )}
        </div>

        {/* 分类筛选胶囊 */}
        <div className="flex flex-wrap gap-1">
          {(
            [
              { key: 'all' as const, label: '全部' },
              { key: 'entity' as const, label: '实体' },
              { key: 'concept' as const, label: '概念' },
              { key: 'source' as const, label: '来源' },
            ] as const
          ).map((cat) => {
            const active = activeCategory === cat.key
            return (
              <button
                key={cat.key}
                type="button"
                onClick={() => setActiveCategory(cat.key)}
                className={`px-2 py-1 rounded-md text-[11px] font-medium transition-colors cursor-pointer tabular-nums ${
                  active
                    ? 'bg-[var(--surface-active)] text-[var(--text-primary)]'
                    : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]'
                }`}
              >
                {cat.label}
                <span className="ml-1 text-[var(--text-muted)]">{categoryCounts[cat.key]}</span>
              </button>
            )
          })}
        </div>
      </div>

      {/* 摄取失败提示区 */}
      {failedDocs.length > 0 && (
        <div className="px-3 py-2.5 border-b border-[var(--border-subtle)] bg-[var(--accent-danger-soft)]/55 space-y-2 shrink-0 max-h-44 overflow-y-auto">
          <div className="flex items-center gap-1.5 text-xs font-medium text-[var(--accent-danger)]">
            <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
            <span>{failedDocs.length} 个文档摄取失败</span>
          </div>
          {failedDocs.map((doc) => (
            <div
              key={doc.docId}
              className="rounded-lg bg-[var(--surface-card)]/90 border border-[var(--accent-danger-border)] px-2.5 py-2 text-xs space-y-1"
            >
              <p className="font-medium text-[var(--text-primary)] truncate" title={doc.filename}>
                {doc.filename}
              </p>
              <p
                className="text-[11px] text-[var(--accent-danger)] line-clamp-2"
                title={doc.errorMsg}
              >
                {doc.errorMsg || '解析或抽取过程出错'}
              </p>
              <div className="flex items-center gap-3 pt-0.5">
                <button
                  type="button"
                  onClick={() => handleAnalyze(doc.docId)}
                  disabled={analyzing}
                  className="text-[11px] font-medium text-[var(--accent-primary)] hover:underline disabled:opacity-50 cursor-pointer"
                >
                  {analyzing ? '重试中…' : '重试分析'}
                </button>
                <button
                  type="button"
                  onClick={() =>
                    setDeleteConfirm({
                      type: 'failed',
                      docId: doc.docId,
                      label: doc.filename,
                    })
                  }
                  className="text-[11px] text-[var(--text-muted)] hover:text-[var(--accent-danger)] cursor-pointer"
                >
                  删除
                </button>
              </div>
            </div>
          ))}
        </div>
      )}

      {/* 页面树列表（独立滚动，无嵌套双滚动条） */}
      <div className="flex-1 min-h-0 overflow-y-auto p-2 space-y-0.5">
        {loading ? (
          <div className="py-8 text-center text-xs text-[var(--text-muted)]">
            正在加载页面目录…
          </div>
        ) : filteredPages.length === 0 ? (
          <div className="py-10 px-3 text-center space-y-2">
            <p className="text-xs font-medium text-[var(--text-secondary)]">
              {pages.length === 0 ? '尚未构建任何 Wiki 页面' : '没有匹配的页面'}
            </p>
            <p className="text-[11px] text-[var(--text-muted)]">
              {pages.length === 0
                ? '前往知识库上传文档并点击「编译入 Wiki」即可生成派生概念页'
                : '尝试切换分类或清空关键词'}
            </p>
          </div>
        ) : (
          filteredPages.map((page) => {
            const isSelected = selectedPage === page.pagePath && activeTab === 'content'
            const catMeta = CATEGORY_META[page.category] || {
              label: page.category,
              badge: 'neutral' as BadgeVariant,
            }
            const statusMeta = getWikiStatusMeta(page.status)
            const hasMetaRow = Boolean(page.versionTag || statusMeta || page.stale)
            return (
              <button
                key={page.id}
                type="button"
                onClick={() =>
                  openPage(page.pagePath, {
                    pushHistory: Boolean(selectedPage && selectedPage !== page.pagePath),
                    syncUrl: true,
                    switchToContent: true,
                  })
                }
                className={`w-full text-left px-2.5 py-2 rounded-lg transition-colors duration-150 cursor-pointer group ${
                  isSelected
                    ? 'bg-[var(--surface-active)] text-[var(--text-primary)]'
                    : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]'
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <span
                    className={`text-[13px] truncate ${
                      isSelected ? 'font-semibold text-[var(--text-primary)]' : 'font-medium'
                    }`}
                  >
                    {page.title}
                  </span>
                  <Badge variant={catMeta.badge} className="shrink-0">
                    {catMeta.label}
                  </Badge>
                </div>
                {hasMetaRow && (
                  <div className="mt-1 flex flex-wrap items-center gap-1">
                    {page.versionTag && (
                      <Badge variant="slate" size="sm" className="font-mono">
                        {page.versionTag}
                      </Badge>
                    )}
                    {statusMeta && (
                      <Badge variant={statusMeta.variant} size="sm" dot={statusMeta.dot}>
                        {statusMeta.label}
                      </Badge>
                    )}
                    {page.stale && (
                      <Badge
                        variant="amber"
                        size="sm"
                        title="源文档已变更/删除，待重编"
                      >
                        待重编
                      </Badge>
                    )}
                  </div>
                )}
                {page.summary && (
                  <p className="mt-0.5 text-[11.5px] text-[var(--text-muted)] line-clamp-1">
                    {page.summary}
                  </p>
                )}
              </button>
            )
          })
        )}
      </div>
    </div>
  )

  if (!isAuthenticated) {
    return (
      <div className="flex-1 overflow-y-auto px-5 py-12">
        <div className="max-w-[520px] mx-auto animate-editorial-in">
          <Card padding="lg" className="text-center space-y-4">
            <div className="w-11 h-11 mx-auto rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-[var(--text-secondary)]">
              <FiGitBranch className="w-5 h-5" />
            </div>
            <div>
              <h1 className="font-editorial text-xl font-semibold text-[var(--text-primary)]">
                Wiki 知识图谱
              </h1>
              <p className="mt-1.5 text-sm text-[var(--text-secondary)]">
                请先登录后浏览个人双链 Wiki 页面、3D 知识图谱及执行健康检查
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

  return (
    <div className="flex-1 min-h-0 flex overflow-hidden bg-[var(--surface-canvas)] relative">
      {/* 桌面端左侧燕麦暖纸页面树 */}
      <aside className="hidden md:flex w-[272px] shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--surface-sidebar)] overflow-hidden">
        {sidebarBody}
      </aside>

      {/* 移动端页面树抽屉 */}
      {mobileSidebarOpen && (
        <div
          className="fixed inset-0 z-50 flex md:hidden bg-black/35 dark:bg-black/55 backdrop-blur-[1px]"
          onClick={() => setMobileSidebarOpen(false)}
        >
          <aside
            className="w-[280px] max-w-[85vw] h-full bg-[var(--surface-sidebar)] border-r border-[var(--border-default)] shadow-[var(--shadow-popover)] flex flex-col overflow-hidden"
            onClick={(e) => e.stopPropagation()}
          >
            {sidebarBody}
          </aside>
        </div>
      )}

      {/* 右侧主内容区（顶部切换栏 + 唯一内容滚动视口） */}
      <section className="flex-1 min-w-0 min-h-0 flex flex-col overflow-hidden">
        {/* 顶部工具栏：文档 / 3D 图谱 / 上传 / Lint */}
        <header className="shrink-0 h-12 px-3 sm:px-6 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] flex items-center justify-between gap-2">
          <div className="flex items-center gap-1 min-w-0 overflow-x-auto">
            <button
              type="button"
              onClick={() => setMobileSidebarOpen(true)}
              aria-label="打开页面目录"
              className="md:hidden p-1.5 mr-1 rounded-lg text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] cursor-pointer shrink-0"
            >
              <FiMenu className="w-4 h-4" />
            </button>

            {(
              [
                { key: 'content' as const, label: '文档', icon: FiBookOpen },
                { key: 'graph' as const, label: '3D 图谱', icon: FiGitBranch },
                { key: 'upload' as const, label: '构建指南', icon: FiDatabase },
                { key: 'lint' as const, label: 'Lint', icon: FiShield },
              ] as const
            ).map((tab) => {
              const Icon = tab.icon
              const active = activeTab === tab.key
              return (
                <button
                  key={tab.key}
                  type="button"
                  onClick={() => setActiveTab(tab.key)}
                  className={`relative h-12 px-3 inline-flex items-center gap-1.5 text-[13.5px] font-medium whitespace-nowrap transition-colors cursor-pointer ${
                    active
                      ? 'text-[var(--text-primary)]'
                      : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                  }`}
                >
                  <Icon className="w-3.5 h-3.5 shrink-0" />
                  <span>{tab.label}</span>
                  {tab.key === 'graph' && graphData && graphData.entities.length > 0 && (
                    <Badge variant="neutral" pill>
                      {graphData.entities.length}
                    </Badge>
                  )}
                  {tab.key === 'lint' && lintResult && (
                    <Badge variant={lintIssueCount > 0 ? 'amber' : 'sage'} pill>
                      {lintIssueCount}
                    </Badge>
                  )}
                  {active && (
                    <span className="absolute inset-x-2 bottom-0 h-[2px] rounded-full bg-[var(--accent-primary)]" />
                  )}
                </button>
              )
            })}
          </div>

          {/* 右侧上下文操作 */}
          <div className="flex items-center gap-1.5 shrink-0">
            {activeTab === 'content' && selectedPage && (
              <>
                <Button
                  variant="ghost"
                  size="sm"
                  disabled={!pageContent || pageLoading}
                  onClick={handleExportMarkdown}
                  icon={<FiDownload className="w-3.5 h-3.5" />}
                >
                  <span className="hidden sm:inline">导出 MD</span>
                </Button>
                {selectedDocId && (
                  <>
                    <Button
                      variant="secondary"
                      size="sm"
                      loading={analyzing}
                      onClick={() => handleAnalyze(selectedDocId)}
                      icon={<FiCpu className="w-3.5 h-3.5" />}
                    >
                      深度分析
                    </Button>
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() =>
                        setDeleteConfirm({
                          type: 'document',
                          docId: selectedDocId,
                          label: displayPageTitle,
                        })
                      }
                      className="hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)]"
                      icon={<FiTrash2 className="w-3.5 h-3.5" />}
                    >
                      <span className="hidden sm:inline">删除</span>
                    </Button>
                  </>
                )}
              </>
            )}

            {activeTab === 'graph' && (
              <Button
                variant="ghost"
                size="sm"
                loading={graphLoading}
                onClick={loadGraph}
                icon={<FiRefreshCw className="w-3.5 h-3.5" />}
              >
                刷新图谱
              </Button>
            )}

            {activeTab === 'lint' && (
              <Button
                variant="primary"
                size="sm"
                loading={linting}
                disabled={pages.length === 0}
                onClick={handleLint}
                icon={<FiShield className="w-3.5 h-3.5" />}
              >
                {lintResult ? '重新检查' : '开始检查'}
              </Button>
            )}
          </div>
        </header>

        {/* 全局错误条 */}
        {error && (
          <div className="shrink-0 mx-6 mt-4 px-4 py-2.5 rounded-xl bg-[var(--accent-danger-soft)] border border-[var(--accent-danger-border)] flex items-center justify-between gap-2 text-xs text-[var(--accent-danger)]">
            <span>{error}</span>
            <button
              type="button"
              onClick={() => setError(null)}
              aria-label="关闭提示"
              className="p-0.5 hover:opacity-75 cursor-pointer"
            >
              <FiX className="w-3.5 h-3.5" />
            </button>
          </div>
        )}

        {/* ================= Tab 1: 文档阅读区 ================= */}
        {activeTab === 'content' && (
          <div className="flex-1 min-h-0 overflow-y-auto">
            {selectedPage ? (
              <article className="max-w-[760px] mx-auto px-6 sm:px-10 py-8 space-y-6 animate-editorial-in">
                {/* 返回栈 + 路径面包屑 */}
                <div className="flex items-center justify-between gap-3 text-xs text-[var(--text-muted)]">
                  <div className="flex items-center gap-2 min-w-0">
                    {historyStack.length > 0 && (
                      <button
                        type="button"
                        onClick={handleGoBack}
                        className="inline-flex items-center gap-1 px-2 py-1 rounded-md bg-[var(--surface-subtle)] text-[var(--text-secondary)] hover:text-[var(--text-primary)] transition-colors cursor-pointer shrink-0"
                      >
                        <FiArrowLeft className="w-3 h-3" />
                        <span>返回</span>
                      </button>
                    )}
                    <span className="font-mono truncate">{selectedPage}</span>
                  </div>
                </div>

                {/* 文档标题（正文未以 H1 开头时渲染） */}
                {displayPageTitle && !bodyHasLeadingH1 && (
                  <h1 className="font-editorial text-[28px] font-semibold tracking-[-0.025em] leading-tight text-[var(--text-primary)]">
                    {displayPageTitle}
                  </h1>
                )}

                {/* 版本、状态与 stale 徽标行（严格只显不藏） */}
                {(selectedPageMeta.versionTag || selectedStatusMeta || selectedPageMeta.stale) && (
                  <div className="flex flex-wrap items-center gap-2">
                    {selectedPageMeta.versionTag && (
                      <Badge variant="slate" size="md" className="font-mono">
                        {selectedPageMeta.versionTag}
                      </Badge>
                    )}
                    {selectedStatusMeta && (
                      <Badge
                        variant={selectedStatusMeta.variant}
                        size="md"
                        dot={selectedStatusMeta.dot}
                      >
                        {selectedStatusMeta.label}
                      </Badge>
                    )}
                    {selectedPageMeta.stale && (
                      <Badge variant="amber" size="md">
                        <FiAlertTriangle className="w-3.5 h-3.5" />
                        <span>源文档已变更/删除，待重编</span>
                      </Badge>
                    )}
                  </div>
                )}

                {/* 源文档变更/删除提醒条 */}
                {selectedPageMeta.stale && (
                  <div className="flex flex-wrap items-center justify-between gap-2.5 px-4 py-3 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)]">
                    <div className="flex items-start gap-2 min-w-0">
                      <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                      <span>
                        源文档已变更/删除，待重编。当前概念内容为历史编译快照，可在知识库重新编译最新文档后更新。
                      </span>
                    </div>
                    <Link
                      to="/kb"
                      className="font-medium underline hover:opacity-80 shrink-0"
                    >
                      前往知识库 →
                    </Link>
                  </div>
                )}

                {/* 冲突状态警示条（严格只显不藏） */}
                {selectedPageMeta.status?.toLowerCase() === 'conflicting' && (
                  <div className="flex items-start gap-2 px-4 py-3 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)]">
                    <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                    <span>
                      存在冲突：不同来源文档对该概念的表述存在分歧，系统严格保留供人工核对，请结合版本与来源文档确认。
                    </span>
                  </div>
                )}

                {/* Notion 风格 YAML Frontmatter 属性元数据条 */}
                {propertyRows.length > 0 && (
                  <div className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] px-4 py-3 space-y-2">
                    {propertyRows.map((row) => (
                      <div
                        key={row.key}
                        className="grid grid-cols-[88px_minmax(0,1fr)] items-start gap-3 text-xs"
                      >
                        <span className="text-[var(--text-muted)] font-medium py-0.5 inline-flex items-center gap-1.5">
                          <FiTag className="w-3 h-3 opacity-70 shrink-0" />
                          <span className="truncate">{row.label}</span>
                        </span>
                        <div className="min-w-0 flex flex-wrap items-center gap-1.5">
                          {Array.isArray(row.value) ? (
                            row.value.map((item, idx) => {
                              const wikiMatch = item.match(/^\[\[([^[\]|]+)(?:\|([^[\]]+))?\]\]$/)
                              if (wikiMatch) {
                                const target = wikiMatch[1].trim()
                                const label = (wikiMatch[2] || target).trim()
                                const exists = resolveWikiLink(target)
                                return (
                                  <button
                                    key={`${item}-${idx}`}
                                    type="button"
                                    onClick={() => handleWikiLinkClick(target)}
                                    className={`inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-[11px] font-medium border transition-colors cursor-pointer ${
                                      exists
                                        ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border-[var(--accent-primary-border)] hover:opacity-85'
                                        : 'bg-[var(--surface-subtle)] text-[var(--text-muted)] border-[var(--border-subtle)]'
                                    }`}
                                  >
                                    <FiLink className="w-2.5 h-2.5" />
                                    <span>{label}</span>
                                  </button>
                                )
                              }
                              return (
                                <Badge key={`${item}-${idx}`} variant="neutral">
                                  {item}
                                </Badge>
                              )
                            })
                          ) : (
                            <span className="text-[var(--text-primary)] py-0.5 break-words">
                              {row.value}
                            </span>
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                )}

                {/* 正文安全 Markdown 渲染（支持 [[双链]] 点击跳转） */}
                {pageLoading ? (
                  <div className="py-12 space-y-3 animate-pulse">
                    <div className="h-4 w-2/3 rounded bg-[var(--surface-subtle)]" />
                    <div className="h-4 w-full rounded bg-[var(--surface-subtle)]" />
                    <div className="h-4 w-5/6 rounded bg-[var(--surface-subtle)]" />
                  </div>
                ) : (
                  <MarkdownView
                    content={pageContent}
                    stripFrontmatter
                    onWikiLinkClick={handleWikiLinkClick}
                    resolveWikiLink={resolveWikiLink}
                  />
                )}
              </article>
            ) : (
              <div className="h-full flex items-center justify-center p-8">
                <div className="max-w-md text-center space-y-4">
                  <div className="w-12 h-12 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center mx-auto">
                    <FiFileText className="w-5 h-5" />
                  </div>
                  <div className="space-y-1.5">
                    <h2 className="font-editorial text-xl font-medium text-[var(--text-primary)]">
                      选择一篇 Wiki 页面开始阅读
                    </h2>
                    <p className="text-sm text-[var(--text-secondary)] leading-relaxed">
                      左侧按实体、概念与来源组织页面，正文支持安全 Markdown 渲染与{' '}
                      <span className="font-mono text-xs px-1.5 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--accent-primary)]">
                        [[双链]]
                      </span>{' '}
                      跳转。
                    </p>
                  </div>
                  <div className="flex items-center justify-center gap-2.5 pt-1">
                    <Link to="/kb">
                      <Button
                        variant="primary"
                        size="sm"
                        icon={<FiDatabase className="w-3.5 h-3.5" />}
                      >
                        前往知识库
                      </Button>
                    </Link>
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => setActiveTab('upload')}
                    >
                      构建指南
                    </Button>
                    {(graphData ? graphData.entities.length > 0 : pages.length > 0) && (
                      <Button
                        variant="secondary"
                        size="sm"
                        onClick={() => setActiveTab('graph')}
                        icon={<FiGitBranch className="w-3.5 h-3.5" />}
                      >
                        浏览 3D 图谱
                      </Button>
                    )}
                  </div>
                </div>
              </div>
            )}
          </div>
        )}

        {/* ================= Tab 2: 3D 图谱（懒加载 + 错误边界） ================= */}
        {activeTab === 'graph' && (
          <div className="flex-1 min-h-0 flex flex-col overflow-hidden">
            {graphLoading ? (
              <GraphLoadingSkeleton />
            ) : graphData && graphData.entities.length > 0 ? (
              <WikiGraphErrorBoundary onBackToContent={() => setActiveTab('content')}>
                <Suspense fallback={<GraphLoadingSkeleton />}>
                  <WikiGraph3D
                    data={graphData}
                    onNodeClick={(_entityId, pagePath) => {
                      if (pagePath) {
                        openPage(pagePath, {
                          pushHistory: Boolean(selectedPage && selectedPage !== pagePath),
                          syncUrl: true,
                          switchToContent: true,
                        })
                      } else {
                        notify('该实体暂未关联独立 Wiki 页面', 'info')
                      }
                    }}
                  />
                </Suspense>
              </WikiGraphErrorBoundary>
            ) : (
              <div className="flex-1 flex items-center justify-center p-8">
                <div className="max-w-sm text-center space-y-3">
                  <div className="w-12 h-12 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--text-muted)] inline-flex items-center justify-center mx-auto">
                    <FiGitBranch className="w-5 h-5" />
                  </div>
                  <p className="text-sm font-medium text-[var(--text-primary)]">
                    暂无 3D 知识图谱数据
                  </p>
                  <p className="text-xs text-[var(--text-secondary)] leading-relaxed">
                    请先在知识库上传文档并显式触发「编译入 Wiki」，系统会自动抽取实体与关系并呈现在这里。
                  </p>
                  <Link to="/kb" className="inline-block">
                    <Button
                      variant="secondary"
                      size="sm"
                      icon={<FiDatabase className="w-3.5 h-3.5" />}
                    >
                      前往知识库
                    </Button>
                  </Link>
                </div>
              </div>
            )}
          </div>
        )}

        {/* ================= Tab 3: 上传文档 / Vault ================= */}
        {activeTab === 'upload' && (
          <div className="flex-1 min-h-0 overflow-y-auto">
            <div className="max-w-[760px] mx-auto px-6 sm:px-10 py-8 space-y-6 animate-editorial-in">
              <div>
                <h2 className="font-editorial text-2xl font-semibold text-[var(--text-primary)]">
                  Wiki 派生视图构建指南
                </h2>
                <p className="mt-1 text-sm text-[var(--text-secondary)]">
                  Wiki 已收编为知识库的 PG 单主派生视图，所有内容均由知识库已就绪文档显式编译生成。
                </p>
              </div>

              <WikiUpload onUploadSuccess={handleUploadSuccess} />
            </div>
          </div>
        )}

        {/* ================= Tab 4: Lint 健康检查 ================= */}
        {activeTab === 'lint' && (
          <div className="flex-1 min-h-0 overflow-y-auto">
            <div className="max-w-[760px] mx-auto px-6 sm:px-10 py-8 space-y-6 animate-editorial-in">
              <div className="flex flex-wrap items-end justify-between gap-3">
                <div>
                  <h2 className="font-editorial text-2xl font-semibold text-[var(--text-primary)]">
                    Wiki 健康检查（Lint）
                  </h2>
                  <p className="mt-1 text-sm text-[var(--text-secondary)]">
                    检测知识库中的潜在概念矛盾、孤立页面、缺失双链以及结构优化建议。
                  </p>
                </div>
              </div>

              {!lintResult ? (
                <Card padding="lg" className="text-center space-y-4">
                  <div className="w-11 h-11 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--accent-slate)] inline-flex items-center justify-center mx-auto">
                    <FiShield className="w-5 h-5" />
                  </div>
                  <div className="space-y-1">
                    <p className="text-sm font-medium text-[var(--text-primary)]">
                      {pages.length > 0
                        ? `当前共有 ${pages.length} 篇 Wiki 页面待体检`
                        : '暂无可检查的 Wiki 页面'}
                    </p>
                    <p className="text-xs text-[var(--text-muted)]">
                      点击右上角或下方按钮调用 AI 检查图谱一致性与双链完整度。
                    </p>
                  </div>
                  <div>
                    <Button
                      variant="primary"
                      size="md"
                      loading={linting}
                      disabled={pages.length === 0}
                      onClick={handleLint}
                      icon={<FiShield className="w-4 h-4" />}
                    >
                      运行健康检查
                    </Button>
                  </div>
                </Card>
              ) : (
                <div className="space-y-4">
                  {lintIssueCount === 0 && (lintResult.suggestions?.length || 0) === 0 ? (
                    <Card padding="md" className="flex items-center gap-3">
                      <FiCheckCircle className="w-5 h-5 text-[var(--accent-sage)] shrink-0" />
                      <div>
                        <p className="text-sm font-medium text-[var(--text-primary)]">
                          知识库状态良好，未发现明显问题
                        </p>
                        <p className="text-xs text-[var(--text-secondary)]">
                          所有页面与实体关系均保持一致。
                        </p>
                      </div>
                    </Card>
                  ) : null}

                  {lintResult.contradictions && lintResult.contradictions.length > 0 && (
                    <Card padding="md" className="space-y-2.5">
                      <div className="flex items-center gap-2">
                        <Badge variant="danger">潜在矛盾</Badge>
                        <span className="text-xs font-mono text-[var(--text-muted)]">
                          {lintResult.contradictions.length} 项
                        </span>
                      </div>
                      <ul className="space-y-1.5 text-sm text-[var(--text-secondary)]">
                        {lintResult.contradictions.map((item, idx) => (
                          <li key={idx} className="flex items-start gap-2">
                            <FiAlertTriangle className="w-3.5 h-3.5 text-[var(--accent-danger)] shrink-0 mt-1" />
                            <span>{item}</span>
                          </li>
                        ))}
                      </ul>
                    </Card>
                  )}

                  {lintResult.orphanPages && lintResult.orphanPages.length > 0 && (
                    <Card padding="md" className="space-y-2.5">
                      <div className="flex items-center gap-2">
                        <Badge variant="amber">孤立页面</Badge>
                        <span className="text-xs font-mono text-[var(--text-muted)]">
                          {lintResult.orphanPages.length} 篇
                        </span>
                      </div>
                      <div className="flex flex-wrap gap-2">
                        {lintResult.orphanPages.map((pageRef, idx) => {
                          const exists = resolveWikiLink(pageRef)
                          return (
                            <button
                              key={idx}
                              type="button"
                              onClick={() => handleWikiLinkClick(pageRef)}
                              className={`inline-flex items-center gap-1.5 px-2.5 py-1 rounded-lg text-xs border transition-colors cursor-pointer ${
                                exists
                                  ? 'bg-[var(--surface-elevated)] border-[var(--border-default)] text-[var(--accent-primary)] hover:border-[var(--accent-primary-border)]'
                                  : 'bg-[var(--surface-subtle)] border-[var(--border-subtle)] text-[var(--text-secondary)]'
                              }`}
                            >
                              <FiFileText className="w-3 h-3" />
                              <span>{pageRef}</span>
                            </button>
                          )
                        })}
                      </div>
                    </Card>
                  )}

                  {lintResult.missingLinks && lintResult.missingLinks.length > 0 && (
                    <Card padding="md" className="space-y-2.5">
                      <div className="flex items-center gap-2">
                        <Badge variant="slate">建议补充双链</Badge>
                        <span className="text-xs font-mono text-[var(--text-muted)]">
                          {lintResult.missingLinks.length} 条
                        </span>
                      </div>
                      <div className="divide-y divide-[var(--border-subtle)]">
                        {lintResult.missingLinks.map((link, idx) => (
                          <div key={idx} className="py-2 first:pt-0 last:pb-0 text-sm space-y-0.5">
                            <div className="flex items-center gap-2 flex-wrap font-medium text-[var(--text-primary)]">
                              <button
                                type="button"
                                onClick={() => handleWikiLinkClick(link.from)}
                                className="hover:text-[var(--accent-primary)] hover:underline cursor-pointer"
                              >
                                {link.from}
                              </button>
                              <span className="text-[var(--text-muted)]">→</span>
                              <button
                                type="button"
                                onClick={() => handleWikiLinkClick(link.to)}
                                className="hover:text-[var(--accent-primary)] hover:underline cursor-pointer"
                              >
                                {link.to}
                              </button>
                            </div>
                            {link.reason && (
                              <p className="text-xs text-[var(--text-secondary)]">{link.reason}</p>
                            )}
                          </div>
                        ))}
                      </div>
                    </Card>
                  )}

                  {lintResult.suggestions && lintResult.suggestions.length > 0 && (
                    <Card padding="md" className="space-y-2.5">
                      <div className="flex items-center gap-2">
                        <Badge variant="sage">优化建议</Badge>
                        <span className="text-xs font-mono text-[var(--text-muted)]">
                          {lintResult.suggestions.length} 条
                        </span>
                      </div>
                      <ul className="space-y-1.5 text-sm text-[var(--text-secondary)] list-disc pl-5">
                        {lintResult.suggestions.map((suggestion, idx) => (
                          <li key={idx}>{suggestion}</li>
                        ))}
                      </ul>
                    </Card>
                  )}
                </div>
              )}
            </div>
          </div>
        )}
      </section>

      {/* 删除确认弹窗（替代原生 confirm，明确说明源文档级联影响） */}
      <ConfirmDialog
        open={Boolean(deleteConfirm)}
        title={deleteConfirm?.type === 'failed' ? '删除失败文档记录？' : '删除此 Wiki 源文档？'}
        description={
          deleteConfirm
            ? deleteConfirm.type === 'failed'
              ? `确定移除失败文档「${deleteConfirm.label}」吗？移除后可随时重新上传。`
              : `确定删除「${deleteConfirm.label}」吗？将删除关联源文档及其生成的全部实体与概念页，此操作无法撤销。`
            : undefined
        }
        confirmText="确认删除"
        cancelText="取消"
        variant="danger"
        loading={deleting}
        onConfirm={handleConfirmDelete}
        onCancel={() => {
          if (!deleting) setDeleteConfirm(null)
        }}
      />
    </div>
  )
}
