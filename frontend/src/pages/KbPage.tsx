import { Suspense, useState, useEffect, useCallback, useRef, useMemo } from 'react'
import { createPortal } from 'react-dom'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import {
  DndContext,
  closestCenter,
  PointerSensor,
  useSensor,
  useSensors,
  type DragEndEvent,
} from '@dnd-kit/core'
import {
  SortableContext,
  useSortable,
  verticalListSortingStrategy,
  arrayMove,
} from '@dnd-kit/sortable'
import { CSS } from '@dnd-kit/utilities'
import {
  FiAlertTriangle,
  FiArrowRight,
  FiCheck,
  FiChevronDown,
  FiChevronRight,
  FiCode,
  FiCopy,
  FiDatabase,
  FiEye,
  FiEyeOff,
  FiFileText,
  FiGitBranch,
  FiList,
  FiPlus,
  FiRotateCw,
  FiSearch,
  FiTrash2,
  FiUploadCloud,
  FiX,
} from 'react-icons/fi'
import { KB_BATCH_UPLOAD_LIMIT, kbApi } from '@/api/kb'
import { wikiApi } from '@/api/wiki'
import { embeddingApi } from '@/api/embedding'
import { useAuthStore } from '@/stores/authStore'
import { useNotify } from '@/stores/notify'
import { SearchBar } from '@/components/knowledge/SearchBar'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { CAG_MAX_TOKENS, formatTokenCount } from '@/components/conversation/SessionConfigBar'
import {
  Badge,
  Button,
  Card,
  ConfirmDialog,
  type BadgeVariant,
} from '@/components/ui'
import { lazyWithRetry } from '@/utils/lazyWithRetry'

/** 仅在打开章节精读抽屉时按需懒加载 MarkdownView（避免 KbPage 主 chunk 急切拉入 KaTeX） */
const LazyMarkdownView = lazyWithRetry(() =>
  import('@/components/ui/MarkdownView').then((m) => ({ default: m.MarkdownView }))
)
import type {
  KnowledgeBase,
  KbDocument,
  KbChunkSearchResult,
  KbTocNode,
  KbSectionDetail,
  EmbeddingConfig,
} from '@/types/api'

type DocFilter = 'all' | 'vectorized' | 'unvectorized' | 'pending' | 'error'

const INPUT_CLS =
  'w-full px-3 py-2 rounded-lg text-sm bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] transition-colors duration-150 focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20'

function getDocStatusMeta(doc: KbDocument): {
  label: string
  variant: BadgeVariant
  filterKey: Exclude<DocFilter, 'all'>
} {
  if (doc.status === 'ready' && doc.chunkCount != null && doc.chunkCount > 0) {
    return { label: '已向量化', variant: 'sage', filterKey: 'vectorized' }
  }
  if (doc.status === 'ready') {
    return { label: '未向量化', variant: 'amber', filterKey: 'unvectorized' }
  }
  if (doc.status === 'error') {
    return { label: '错误', variant: 'danger', filterKey: 'error' }
  }
  if (doc.status === 'embedding') {
    return { label: '向量化中', variant: 'slate', filterKey: 'pending' }
  }
  return { label: '解析中', variant: 'slate', filterKey: 'pending' }
}

function formatFileSize(bytes?: number): string {
  if (!bytes || bytes <= 0) return ''
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

function estimateCompileTokens(doc: KbDocument): { tokens: number; isEstimated: boolean } {
  if (typeof doc.totalTokens === 'number' && doc.totalTokens > 0) {
    return { tokens: doc.totalTokens, isEstimated: false }
  }
  const bytes = doc.fileSize || 0
  return { tokens: Math.max(200, Math.round(bytes / 3)), isEstimated: true }
}

/** 递归渲染 AST 目录树节点 */
function TocNodeList({
  nodes,
  depth = 0,
  activeNodeId,
  onSelectNode,
}: {
  nodes: KbTocNode[]
  depth?: number
  activeNodeId?: string | null
  onSelectNode: (node: KbTocNode) => void
}) {
  return (
    <ul className="space-y-0.5">
      {nodes.map((node) => {
        const level = node.headingLevel ?? depth + 1
        const isActive = activeNodeId === node.nodeId
        const indentPx = Math.min(depth * 14, 56)
        return (
          <li key={node.nodeId}>
            <button
              type="button"
              onClick={() => onSelectNode(node)}
              style={{ paddingLeft: `${8 + indentPx}px` }}
              className={`w-full flex items-center justify-between gap-2 pr-2.5 py-1.5 rounded-lg text-left text-xs transition-colors cursor-pointer ${
                isActive
                  ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] font-medium'
                  : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]'
              }`}
            >
              <span className="flex items-center gap-1.5 min-w-0">
                <span className="text-[10px] font-mono text-[var(--text-muted)] shrink-0">
                  H{level}
                </span>
                <span className="truncate">{node.title}</span>
                {node.hasCode && (
                  <FiCode
                    className="w-3 h-3 text-[var(--accent-slate)] shrink-0"
                    title="含代码块"
                  />
                )}
              </span>
              {typeof node.tokenCount === 'number' && node.tokenCount > 0 && (
                <span className="text-[10.5px] font-mono tabular-nums text-[var(--text-muted)] shrink-0">
                  {formatTokenCount(node.tokenCount)}
                </span>
              )}
            </button>
            {Array.isArray(node.children) && node.children.length > 0 && (
              <TocNodeList
                nodes={node.children}
                depth={depth + 1}
                activeNodeId={activeNodeId}
                onSelectNode={onSelectNode}
              />
            )}
          </li>
        )
      })}
    </ul>
  )
}

/** 右侧滑出父章节精读抽屉 */
function SectionPreviewDrawer({
  open,
  loading,
  docFilename,
  nodeTitle,
  headingPath,
  nodeId,
  detail,
  error,
  onClose,
}: {
  open: boolean
  loading: boolean
  docFilename: string
  nodeTitle: string
  headingPath?: string
  nodeId: string
  detail: KbSectionDetail | null
  error: string | null
  onClose: () => void
}) {
  const [copied, setCopied] = useState(false)

  useEffect(() => {
    if (!open) return
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', handleKey)
    return () => window.removeEventListener('keydown', handleKey)
  }, [open, onClose])

  if (!open) return null

  const displayPath = detail?.headingPath || headingPath || `${docFilename} > ${nodeTitle}`
  const displayTitle = detail?.title || nodeTitle

  const handleCopy = async () => {
    if (!detail?.content) return
    try {
      await navigator.clipboard.writeText(detail.content)
      setCopied(true)
      window.setTimeout(() => setCopied(false), 1600)
    } catch {
      // 忽略剪贴板权限受限
    }
  }

  return createPortal(
    <div
      className="fixed inset-0 z-[215] flex justify-end bg-black/35 dark:bg-black/55 backdrop-blur-[1px]"
      role="presentation"
      onMouseDown={onClose}
    >
      <aside
        role="dialog"
        aria-modal="true"
        aria-label={`章节精读：${displayTitle}`}
        onMouseDown={(e) => e.stopPropagation()}
        className="w-full max-w-[680px] h-full bg-[var(--surface-card)] border-l border-[var(--border-default)] shadow-[var(--shadow-popover)] flex flex-col overflow-hidden text-[var(--text-primary)] animate-editorial-in"
      >
        <header className="shrink-0 px-5 py-4 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] space-y-2">
          <div className="flex items-start justify-between gap-3">
            <div className="min-w-0 space-y-1">
              <p className="text-[11px] font-mono text-[var(--text-muted)] break-all">
                {displayPath}
              </p>
              <h2 className="font-editorial text-lg font-semibold text-[var(--text-primary)]">
                {displayTitle}
              </h2>
            </div>
            <div className="flex items-center gap-1.5 shrink-0">
              {detail?.content && (
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={() => void handleCopy()}
                  icon={
                    copied ? (
                      <FiCheck className="w-3.5 h-3.5 text-[var(--accent-sage)]" />
                    ) : (
                      <FiCopy className="w-3.5 h-3.5" />
                    )
                  }
                >
                  {copied ? '已复制' : '复制'}
                </Button>
              )}
              <button
                type="button"
                onClick={onClose}
                aria-label="关闭章节精读"
                className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
              >
                <FiX className="w-4 h-4" />
              </button>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2 text-[11px]">
            <Badge variant="neutral" size="sm" className="font-mono">
              {nodeId}
            </Badge>
            {typeof detail?.tokenCount === 'number' && detail.tokenCount > 0 && (
              <Badge variant="sage" size="sm" className="font-mono">
                {formatTokenCount(detail.tokenCount)}
              </Badge>
            )}
            {detail?.hasCode && (
              <Badge variant="slate" size="sm">
                含代码块
              </Badge>
            )}
          </div>
        </header>

        <div className="flex-1 min-h-0 overflow-y-auto px-6 py-5">
          {loading ? (
            <div className="py-12 space-y-3 animate-pulse">
              <div className="h-4 w-1/2 rounded bg-[var(--surface-subtle)]" />
              <div className="h-4 w-full rounded bg-[var(--surface-subtle)]" />
              <div className="h-4 w-5/6 rounded bg-[var(--surface-subtle)]" />
            </div>
          ) : error ? (
            <div className="p-4 rounded-xl bg-[var(--accent-danger-soft)] border border-[var(--accent-danger-border)] text-sm text-[var(--accent-danger)]">
              {error}
            </div>
          ) : detail?.content ? (
            <Suspense
              fallback={
                <div className="py-8 space-y-3 animate-pulse">
                  <div className="h-4 w-1/2 rounded bg-[var(--surface-subtle)]" />
                  <div className="h-4 w-full rounded bg-[var(--surface-subtle)]" />
                  <div className="h-4 w-5/6 rounded bg-[var(--surface-subtle)]" />
                </div>
              }
            >
              <LazyMarkdownView content={detail.content} />
            </Suspense>
          ) : (
            <p className="text-sm text-[var(--text-muted)]">该章节暂无正文内容</p>
          )}
        </div>
      </aside>
    </div>,
    document.body
  )
}

/** 轻量纸感弹窗容器（Esc / 点击遮罩关闭） */
function PaperModal({
  open,
  title,
  description,
  onClose,
  maxWidth = 'max-w-[460px]',
  children,
}: {
  open: boolean
  title: string
  description?: string
  onClose: () => void
  maxWidth?: string
  children: React.ReactNode
}) {
  useEffect(() => {
    if (!open) return
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', handleKey)
    return () => window.removeEventListener('keydown', handleKey)
  }, [open, onClose])

  if (!open) return null

  return createPortal(
    <div
      className="fixed inset-0 z-[210] flex items-center justify-center p-4 bg-black/35 dark:bg-black/55 backdrop-blur-[2px] animate-editorial-in"
      role="presentation"
      onMouseDown={onClose}
    >
      <div
        role="dialog"
        aria-modal="true"
        onMouseDown={e => e.stopPropagation()}
        className={`w-full ${maxWidth} rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] p-6 text-[var(--text-primary)]`}
      >
        <div className="flex items-start justify-between gap-3 mb-4">
          <div className="min-w-0">
            <h2 className="text-base font-semibold text-[var(--text-primary)]">{title}</h2>
            {description && (
              <p className="mt-1 text-xs leading-relaxed text-[var(--text-secondary)]">
                {description}
              </p>
            )}
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭弹窗"
            className="p-1 -mr-1 -mt-1 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
          >
            <FiX className="w-4 h-4" />
          </button>
        </div>
        {children}
      </div>
    </div>,
    document.body
  )
}

/** 可拖拽排序的知识库列表项 */
function SortableKbItem({
  kb,
  active,
  checked,
  dragDisabled,
  onSelect,
  onDelete,
  onToggleCheck,
}: {
  kb: KnowledgeBase
  active: boolean
  checked: boolean
  dragDisabled?: boolean
  onSelect: () => void
  onDelete: () => void
  onToggleCheck: () => void
}) {
  const { attributes, listeners, setNodeRef, transform, transition, isDragging } = useSortable({
    id: kb.id,
    disabled: dragDisabled,
  })
  const style = {
    transform: CSS.Transform.toString(transform),
    transition,
    opacity: isDragging ? 0.55 : 1,
  }

  return (
    <div
      ref={setNodeRef}
      style={style}
      className={[
        'group flex items-start gap-2 px-2.5 py-2.5 rounded-lg border transition-colors duration-150',
        active
          ? 'bg-[var(--surface-active)] border-[var(--border-strong)] border-l-2 border-l-[var(--accent-primary)]'
          : 'bg-transparent border-transparent hover:bg-[var(--surface-subtle)]',
      ].join(' ')}
    >
      <input
        type="checkbox"
        checked={checked}
        onChange={onToggleCheck}
        aria-label={`选择知识库 ${kb.name}`}
        className="mt-1 w-3.5 h-3.5 rounded border-[var(--border-strong)] accent-[var(--accent-primary)] cursor-pointer shrink-0"
      />
      {/* 拖拽手柄：独立于点击区域，避免捕获子按钮事件 */}
      <div
        {...attributes}
        {...listeners}
        title={dragDisabled ? '筛选模式下暂不支持排序' : '拖拽排序'}
        className={`mt-0.5 shrink-0 touch-none transition-opacity ${
          dragDisabled
            ? 'text-[var(--text-muted)] opacity-25 cursor-not-allowed'
            : 'cursor-grab active:cursor-grabbing text-[var(--text-muted)] hover:text-[var(--text-primary)] opacity-60 group-hover:opacity-100'
        }`}
      >
        <svg className="w-3.5 h-4" fill="currentColor" viewBox="0 0 16 20" aria-hidden="true">
          <circle cx="5" cy="4" r="1.4" />
          <circle cx="11" cy="4" r="1.4" />
          <circle cx="5" cy="10" r="1.4" />
          <circle cx="11" cy="10" r="1.4" />
          <circle cx="5" cy="16" r="1.4" />
          <circle cx="11" cy="16" r="1.4" />
        </svg>
      </div>
      <div onClick={onSelect} className="flex-1 min-w-0 cursor-pointer">
        <div className="flex items-center justify-between gap-1.5">
          <span
            className={`text-sm truncate ${
              active ? 'font-medium text-[var(--text-primary)]' : 'text-[var(--text-primary)]'
            }`}
          >
            {kb.name}
          </span>
          {kb.documentCount != null && (
            <span className="text-[11px] tabular-nums text-[var(--text-muted)] shrink-0">
              {kb.documentCount}
            </span>
          )}
        </div>
        {kb.description && (
          <p className="text-xs text-[var(--text-secondary)] truncate mt-0.5">{kb.description}</p>
        )}
        <div className="flex flex-wrap items-center gap-1.5 mt-1">
          {typeof kb.totalTokens === 'number' && (
            <span
              title={
                kb.totalTokens > CAG_MAX_TOKENS
                  ? '体量超过 48K Tokens 上限，请使用混合检索'
                  : kb.totalTokens > 0
                    ? '满足 ≤48K Tokens 全库精读条件'
                    : '暂无已就绪文本'
              }
              className={`text-[10.5px] font-mono tabular-nums ${
                kb.totalTokens > CAG_MAX_TOKENS
                  ? 'text-[var(--accent-amber)]'
                  : kb.totalTokens > 0
                    ? 'text-[var(--accent-sage)]'
                    : 'text-[var(--text-muted)]'
              }`}
            >
              {formatTokenCount(kb.totalTokens)}
            </span>
          )}
          {kb.versionHash && (
            <span
              title={`版本哈希：${kb.versionHash}`}
              className="text-[10px] font-mono text-[var(--text-muted)] truncate"
            >
              #{kb.versionHash.slice(0, 8)}
            </span>
          )}
        </div>
        {kb.embeddingModel && (
          <p className="text-[11px] font-mono text-[var(--text-muted)] truncate mt-0.5">
            {kb.embeddingModel}
          </p>
        )}
      </div>
      <button
        type="button"
        onClick={e => {
          e.stopPropagation()
          onDelete()
        }}
        title="删除此知识库"
        aria-label={`删除知识库 ${kb.name}`}
        className="mt-0.5 p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] opacity-0 group-hover:opacity-100 focus:opacity-100 transition-all duration-150 shrink-0 cursor-pointer"
      >
        <FiTrash2 className="w-3.5 h-3.5" />
      </button>
    </div>
  )
}

export function KbPage() {
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const { notify } = useNotify()
  const location = useLocation()
  const [searchParams, setSearchParams] = useSearchParams()

  const [kbs, setKbs] = useState<KnowledgeBase[]>([])
  const [kbLoading, setKbLoading] = useState(false)
  const [kbFilter, setKbFilter] = useState('')
  const [selectedKb, setSelectedKb] = useState<KnowledgeBase | null>(null)
  const [documents, setDocuments] = useState<KbDocument[]>([])
  const [docsLoading, setDocsLoading] = useState(false)
  const [docFilter, setDocFilter] = useState<DocFilter>('all')
  const [searchMode, setSearchMode] = useState<'bm25' | 'docs'>('bm25')
  const [searchQueryText, setSearchQueryText] = useState('')
  const [searchResults, setSearchResults] = useState<KbDocument[]>([])
  const [bm25Results, setBm25Results] = useState<KbChunkSearchResult[]>([])
  const [hasSearched, setHasSearched] = useState(false)
  const [searching, setSearching] = useState(false)
  const [reindexing, setReindexing] = useState(false)
  const [lastReindexCount, setLastReindexCount] = useState<number | null>(null)

  // 上传与拖拽状态
  const [uploading, setUploading] = useState(false)
  const [isDragOver, setIsDragOver] = useState(false)
  const fileInputRef = useRef<HTMLInputElement>(null)

  // 编译入 Wiki 状态（按文档 id 追踪 loading，并带 Token 预估确认弹窗）
  const [importingDocIds, setImportingDocIds] = useState<Set<string>>(new Set())
  const [lastImportedName, setLastImportedName] = useState<string | null>(null)
  const [compileDocTarget, setCompileDocTarget] = useState<KbDocument | null>(null)

  // AST 目录树与章节精读抽屉状态
  const [expandedTocDocIds, setExpandedTocDocIds] = useState<Set<string>>(new Set())
  const [tocByDocId, setTocByDocId] = useState<Record<string, KbTocNode[]>>({})
  const [tocLoadingDocIds, setTocLoadingDocIds] = useState<Set<string>>(new Set())
  const [tocErrors, setTocErrors] = useState<Record<string, string>>({})
  const [sectionDrawer, setSectionDrawer] = useState<{
    open: boolean
    loading: boolean
    docFilename: string
    nodeTitle: string
    headingPath?: string
    nodeId: string
    detail: KbSectionDetail | null
    error: string | null
  } | null>(null)

  // 新建知识库与 Embedding 配置弹窗
  const [showCreate, setShowCreate] = useState(false)
  const [newName, setNewName] = useState('')
  const [newDesc, setNewDesc] = useState('')
  const [newEmbeddingModel, setNewEmbeddingModel] = useState('')
  const [creating, setCreating] = useState(false)

  const [showEmbeddingConfig, setShowEmbeddingConfig] = useState(false)
  const [embeddingConfigs, setEmbeddingConfigs] = useState<EmbeddingConfig[]>([])
  const [hasEmbeddingConfig, setHasEmbeddingConfig] = useState(false)
  const [selectedEmbedId, setSelectedEmbedId] = useState<string>('')

  // 多选批量删除与单个删除确认弹窗
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [showBatchDeleteConfirm, setShowBatchDeleteConfirm] = useState(false)
  const [deleteTargetId, setDeleteTargetId] = useState<string | null>(null)
  const [deleteDocTarget, setDeleteDocTarget] = useState<KbDocument | null>(null)
  const [deleting, setDeleting] = useState(false)

  // Embedding 配置表单
  const [embedName, setEmbedName] = useState('')
  const [embedBaseUrl, setEmbedBaseUrl] = useState('https://api.openai.com/v1')
  const [embedApiKey, setEmbedApiKey] = useState('')
  const [showEmbedKey, setShowEmbedKey] = useState(false)
  const [embedModel, setEmbedModel] = useState('text-embedding-3-small')
  const [embedSaving, setEmbedSaving] = useState(false)

  const hasAutoSelectedRef = useRef(false)
  const consumedQueryKbIdRef = useRef('')
  const activeKbIdRef = useRef<string | null>(null)
  const docLoadSeqRef = useRef(0)

  const loadKbs = useCallback(async () => {
    setKbLoading(true)
    try {
      const list = await kbApi.getKbs()
      setKbs(list)
      const queryKbId = new URLSearchParams(window.location.search).get('kbId')?.trim() || ''
      const queryMatched = queryKbId ? list.find(item => item.id === queryKbId) : undefined
      if (queryMatched && consumedQueryKbIdRef.current !== queryKbId) {
        consumedQueryKbIdRef.current = queryKbId
        hasAutoSelectedRef.current = true
        setSelectedKb(queryMatched)
      } else if (!hasAutoSelectedRef.current && list.length > 0) {
        hasAutoSelectedRef.current = true
        setSelectedKb(list[0])
      } else {
        setSelectedKb(prev => {
          if (!prev) return null
          return list.find(item => item.id === prev.id) ?? null
        })
      }
    } catch (err) {
      console.error(err)
      notify('知识库列表加载失败', 'error')
    } finally {
      setKbLoading(false)
    }
  }, [notify])

  // 支持从工作台首页 /kb?kbId=... 直达指定知识库
  useEffect(() => {
    const queryKbId = searchParams.get('kbId')?.trim() || ''
    if (!queryKbId) {
      consumedQueryKbIdRef.current = ''
      return
    }
    if (kbs.length === 0 || consumedQueryKbIdRef.current === queryKbId) return
    const matched = kbs.find(item => item.id === queryKbId)
    if (matched) {
      consumedQueryKbIdRef.current = queryKbId
      hasAutoSelectedRef.current = true
      setSelectedKb(matched)
    }
  }, [kbs, searchParams])

  const loadEmbeddingConfigs = useCallback(() => {
    embeddingApi
      .getAllConfigs()
      .then(list => {
        setEmbeddingConfigs(list)
        setHasEmbeddingConfig(list.length > 0)
        setSelectedEmbedId(prev => {
          if (prev && list.some(c => c.id === prev)) return prev
          const active = list.find(c => c.isActive) || list[0]
          return active?.id || ''
        })
      })
      .catch(console.error)
  }, [])

  const loadDocuments = useCallback(
    async (kbId: string, silent = false) => {
      const reqSeq = ++docLoadSeqRef.current
      if (!silent) setDocsLoading(true)
      try {
        const list = await kbApi.getDocuments(kbId)
        if (activeKbIdRef.current !== kbId || reqSeq !== docLoadSeqRef.current) return
        setDocuments(list)
      } catch (err) {
        if (activeKbIdRef.current !== kbId || reqSeq !== docLoadSeqRef.current) return
        if (!silent) {
          console.error(err)
          notify('文档列表加载失败', 'error')
        }
      } finally {
        if (!silent && activeKbIdRef.current === kbId && reqSeq === docLoadSeqRef.current) {
          setDocsLoading(false)
        }
      }
    },
    [notify]
  )

  useEffect(() => {
    if (isAuthenticated) {
      loadKbs()
      loadEmbeddingConfigs()
    }
  }, [isAuthenticated, loadKbs, loadEmbeddingConfigs])

  const selectedKbId = selectedKb?.id ?? null

  useEffect(() => {
    activeKbIdRef.current = selectedKbId
    if (selectedKbId) {
      setDocFilter('all')
      setSearchQueryText('')
      setSearchResults([])
      setBm25Results([])
      setHasSearched(false)
      setLastImportedName(null)
      setLastReindexCount(null)
      setExpandedTocDocIds(new Set())
      setTocByDocId({})
      setTocLoadingDocIds(new Set())
      setTocErrors({})
      setSectionDrawer(null)
      setCompileDocTarget(null)
      void loadDocuments(selectedKbId)
    } else {
      docLoadSeqRef.current += 1
      setDocuments([])
      setDocsLoading(false)
    }
  }, [selectedKbId, loadDocuments])

  const hasPendingDocs = useMemo(
    () => documents.some(d => d.status === 'processing' || d.status === 'embedding'),
    [documents]
  )

  // 轮询：存在 processing / embedding 文档时采用递归 setTimeout（等上一请求 settle 后再排 3s，防并发堆积），
  // 并在标签页进入后台时暂停、切回前台时立即刷新一次，附带 cancelled 与 kbId 竞态守卫
  useEffect(() => {
    if (!selectedKbId || !hasPendingDocs) return
    let cancelled = false
    let inFlight = false
    let timerId: ReturnType<typeof setTimeout> | null = null
    const pollingKbId = selectedKbId

    const clearTimer = () => {
      if (timerId !== null) {
        clearTimeout(timerId)
        timerId = null
      }
    }

    const isPageHidden = () =>
      typeof document !== 'undefined' && document.visibilityState === 'hidden'

    const scheduleNext = () => {
      clearTimer()
      if (cancelled || isPageHidden()) return
      timerId = setTimeout(() => {
        timerId = null
        void pollOnce()
      }, 3000)
    }

    const pollOnce = async () => {
      if (cancelled || inFlight || isPageHidden()) return
      inFlight = true
      try {
        const latest = await kbApi.getDocuments(pollingKbId)
        if (cancelled || activeKbIdRef.current !== pollingKbId) return
        setDocuments(latest)
        const stillPending = latest.some(
          (d) => d.status === 'processing' || d.status === 'embedding'
        )
        if (stillPending) {
          scheduleNext()
        }
      } catch {
        clearTimer()
      } finally {
        inFlight = false
      }
    }

    const handleVisibilityChange = () => {
      if (cancelled) return
      if (isPageHidden()) {
        clearTimer()
      } else {
        clearTimer()
        void pollOnce()
      }
    }

    if (!isPageHidden()) {
      scheduleNext()
    }
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', handleVisibilityChange)
    }

    return () => {
      cancelled = true
      clearTimer()
      if (typeof document !== 'undefined') {
        document.removeEventListener('visibilitychange', handleVisibilityChange)
      }
    }
  }, [selectedKbId, hasPendingDocs])

  const filteredKbs = useMemo(() => {
    const q = kbFilter.trim().toLowerCase()
    if (!q) return kbs
    return kbs.filter(
      k =>
        k.name.toLowerCase().includes(q) ||
        (k.description && k.description.toLowerCase().includes(q))
    )
  }, [kbs, kbFilter])

  const docCounts = useMemo(() => {
    const counts: Record<DocFilter, number> = {
      all: documents.length,
      vectorized: 0,
      unvectorized: 0,
      pending: 0,
      error: 0,
    }
    documents.forEach(doc => {
      counts[getDocStatusMeta(doc).filterKey] += 1
    })
    return counts
  }, [documents])

  const filteredDocuments = useMemo(() => {
    if (docFilter === 'all') return documents
    return documents.filter(doc => getDocStatusMeta(doc).filterKey === docFilter)
  }, [documents, docFilter])

  const handleClickCreate = () => {
    const active = embeddingConfigs.find(c => c.isActive) || embeddingConfigs[0]
    if (active?.id) setSelectedEmbedId(active.id)
    setNewEmbeddingModel(active?.modelName || 'text-embedding-3-small')
    setShowCreate(true)
  }

  const handleEmbedSave = async () => {
    if (!embedName.trim()) {
      notify('请输入配置名称', 'error')
      return
    }
    if (!embedModel.trim()) {
      notify('请输入 Embedding 模型名', 'error')
      return
    }
    if (!embedBaseUrl.trim()) {
      notify('请输入 API Base URL', 'error')
      return
    }
    if (!embedApiKey.trim()) {
      notify('请输入 API Key', 'error')
      return
    }

    setEmbedSaving(true)
    try {
      const saved = await embeddingApi.updateConfig({
        name: embedName.trim(),
        apiKey: embedApiKey,
        baseUrl: embedBaseUrl.trim(),
        modelName: embedModel.trim(),
      })
      if (saved.id && !saved.isActive) {
        await embeddingApi.switchConfig(saved.id)
      }
      notify('Embedding 配置已保存并设为默认', 'success')
      setShowEmbeddingConfig(false)
      setEmbedApiKey('')
      if (saved.id) setSelectedEmbedId(saved.id)
      loadEmbeddingConfigs()
      setShowCreate(true)
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存失败', 'error')
    } finally {
      setEmbedSaving(false)
    }
  }

  const handleCreate = async () => {
    if (!newName.trim()) {
      notify('请输入知识库名称', 'warning')
      return
    }
    if (!selectedEmbedId) {
      notify('请先选择或配置 Embedding AI', 'warning')
      return
    }
    setCreating(true)
    try {
      const selectedConfig = embeddingConfigs.find(c => c.id === selectedEmbedId)
      // 若用户选中了非当前默认激活的 Embedding 配置，建库前先同步激活以保证后端使用所选凭证
      if (selectedConfig?.id && !selectedConfig.isActive) {
        await embeddingApi.switchConfig(selectedConfig.id)
        loadEmbeddingConfigs()
      }
      const resolvedModel =
        newEmbeddingModel.trim() || selectedConfig?.modelName?.trim() || undefined
      const created = await kbApi.createKb({
        name: newName.trim(),
        description: newDesc.trim() || undefined,
        ...(resolvedModel ? { embeddingModel: resolvedModel } : {}),
      })
      setNewName('')
      setNewDesc('')
      setNewEmbeddingModel('')
      setShowCreate(false)
      notify(`已创建知识库「${created.name}」`, 'success')
      hasAutoSelectedRef.current = true
      await loadKbs()
      setSelectedKb(created)
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建失败', 'error')
    } finally {
      setCreating(false)
    }
  }

  const uploadFiles = useCallback(
    async (fileList: File[]) => {
      if (!selectedKb || fileList.length === 0) return
      const files = fileList.slice(0, KB_BATCH_UPLOAD_LIMIT)
      if (fileList.length > KB_BATCH_UPLOAD_LIMIT) {
        notify(
          `每次最多上传 ${KB_BATCH_UPLOAD_LIMIT} 个文档，已自动选取前 ${KB_BATCH_UPLOAD_LIMIT} 个`,
          'warning'
        )
      }
      setUploading(true)
      try {
        if (files.length === 1) {
          await kbApi.uploadDocument(selectedKb.id, files[0])
        } else {
          await kbApi.batchUpload(selectedKb.id, files)
        }
        notify(`已上传 ${files.length} 个文档，正在后台解析`, 'success')
        await loadDocuments(selectedKb.id, true)
        loadKbs()
      } catch (err) {
        notify(err instanceof Error ? err.message : '上传失败', 'error')
      } finally {
        setUploading(false)
      }
    },
    [selectedKb, notify, loadDocuments, loadKbs]
  )

  const handleUploadInput = async (e: React.ChangeEvent<HTMLInputElement>) => {
    if (!e.target.files?.length) return
    await uploadFiles(Array.from(e.target.files))
    e.target.value = ''
  }

  const handleDropFiles = async (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    e.stopPropagation()
    setIsDragOver(false)
    if (uploading || !selectedKb) return
    const files = Array.from(e.dataTransfer.files)
    if (files.length > 0) {
      await uploadFiles(files)
    }
  }

  const runSearch = useCallback(
    async (query: string, mode: 'bm25' | 'docs') => {
      setSearchQueryText(query)
      if (!selectedKb || !query.trim()) {
        setSearchResults([])
        setBm25Results([])
        setHasSearched(false)
        setSearching(false)
        return
      }
      setHasSearched(true)
      setSearching(true)
      try {
        if (mode === 'bm25') {
          const chunks = await kbApi.searchKbBm25(selectedKb.id, query.trim(), 10)
          setBm25Results(chunks || [])
          setSearchResults([])
        } else {
          const results = await kbApi.searchKb(selectedKb.id, query.trim())
          setSearchResults(results || [])
          setBm25Results([])
        }
      } catch (err) {
        console.error(err)
        notify('检索失败，请稍后重试', 'error')
      } finally {
        setSearching(false)
      }
    },
    [selectedKb, notify]
  )

  const handleSearch = useCallback(
    (query: string) => {
      void runSearch(query, searchMode)
    },
    [runSearch, searchMode]
  )

  const handleReindexBm25 = async () => {
    if (!selectedKb || reindexing) return
    setReindexing(true)
    try {
      const res = await kbApi.reindexBm25(selectedKb.id)
      const count = res?.reindexed ?? 0
      setLastReindexCount(count)
      notify(`已完成 BM25 索引重建，共处理 ${count} 个分块`, 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '重建 BM25 索引失败', 'error')
    } finally {
      setReindexing(false)
    }
  }

  // 删除单个知识库
  const confirmDeleteKb = async () => {
    if (!deleteTargetId) return
    setDeleting(true)
    try {
      await kbApi.deleteKb(deleteTargetId)
      setSelectedIds(prev => {
        const next = new Set(prev)
        next.delete(deleteTargetId)
        return next
      })
      if (selectedKb?.id === deleteTargetId) {
        setSelectedKb(null)
      }
      setDeleteTargetId(null)
      notify('知识库已删除', 'success')
      loadKbs()
    } catch (err) {
      notify(err instanceof Error ? err.message : '删除失败', 'error')
    } finally {
      setDeleting(false)
    }
  }

  // 批量删除知识库
  const handleBatchDelete = async () => {
    const ids = Array.from(selectedIds)
    if (ids.length === 0) return
    setDeleting(true)
    try {
      await Promise.all(ids.map(id => kbApi.deleteKb(id)))
      if (selectedKb && ids.includes(selectedKb.id)) setSelectedKb(null)
      setSelectedIds(new Set())
      setShowBatchDeleteConfirm(false)
      notify(`已删除 ${ids.length} 个知识库`, 'success')
      loadKbs()
    } catch {
      notify('部分知识库删除失败，请刷新重试', 'error')
      loadKbs()
    } finally {
      setDeleting(false)
    }
  }

  // 删除单篇文档（走 ConfirmDialog）
  const confirmDeleteDoc = async () => {
    if (!deleteDocTarget || !selectedKb) return
    setDeleting(true)
    try {
      await kbApi.deleteDocument(deleteDocTarget.id)
      notify(`已删除「${deleteDocTarget.filename}」`, 'success')
      setDeleteDocTarget(null)
      await loadDocuments(selectedKb.id, true)
      loadKbs()
    } catch (err) {
      notify(err instanceof Error ? err.message : '文档删除失败', 'error')
    } finally {
      setDeleting(false)
    }
  }

  // 显式编译文档入 Wiki（调用 POST /api/wiki/compile/{kbDocId}，前置 Token 预估确认防 BYOK 静默扣费）
  const handleCompileToWiki = async (doc: KbDocument) => {
    setCompileDocTarget(null)
    setImportingDocIds(prev => {
      const next = new Set(prev)
      next.add(doc.id)
      return next
    })
    try {
      const res = await wikiApi.compileFromKb(doc.id)
      if (res.status === 'error') {
        notify(res.message || `「${doc.filename}」编译入 Wiki 失败`, 'error')
      } else {
        setLastImportedName(doc.filename)
        notify(res.message || `已将「${doc.filename}」编译入 Wiki`, 'success')
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '编译入 Wiki 失败', 'error')
    } finally {
      setImportingDocIds(prev => {
        const next = new Set(prev)
        next.delete(doc.id)
        return next
      })
    }
  }

  // 展开/收起文档 AST 目录树（优先复用文档自带 tocTree，否则按需请求 /toc）
  const handleToggleDocToc = async (doc: KbDocument) => {
    if (!selectedKb) return
    const isOpen = expandedTocDocIds.has(doc.id)
    if (isOpen) {
      setExpandedTocDocIds(prev => {
        const next = new Set(prev)
        next.delete(doc.id)
        return next
      })
      return
    }

    setExpandedTocDocIds(prev => {
      const next = new Set(prev)
      next.add(doc.id)
      return next
    })

    if (Array.isArray(doc.tocTree) && doc.tocTree.length > 0) {
      setTocByDocId(prev => ({ ...prev, [doc.id]: doc.tocTree! }))
      return
    }
    if (Object.prototype.hasOwnProperty.call(tocByDocId, doc.id)) {
      return
    }

    setTocLoadingDocIds(prev => {
      const next = new Set(prev)
      next.add(doc.id)
      return next
    })
    setTocErrors(prev => {
      const next = { ...prev }
      delete next[doc.id]
      return next
    })

    try {
      const nodes = await kbApi.getDocumentToc(selectedKb.id, doc.id)
      setTocByDocId(prev => ({ ...prev, [doc.id]: nodes }))
    } catch (err) {
      setTocErrors(prev => ({
        ...prev,
        [doc.id]: err instanceof Error ? err.message : '目录树加载失败',
      }))
    } finally {
      setTocLoadingDocIds(prev => {
        const next = new Set(prev)
        next.delete(doc.id)
        return next
      })
    }
  }

  // 点击章节节点，请求完整父章节正文并在侧边抽屉精读
  const handleOpenSection = async (doc: KbDocument, node: KbTocNode) => {
    if (!selectedKb) return
    setSectionDrawer({
      open: true,
      loading: true,
      docFilename: doc.filename,
      nodeTitle: node.title,
      headingPath: node.headingPath,
      nodeId: node.nodeId,
      detail: null,
      error: null,
    })

    try {
      const detail = await kbApi.getSection(selectedKb.id, doc.id, node.nodeId)
      setSectionDrawer(prev =>
        prev && prev.nodeId === node.nodeId
          ? { ...prev, loading: false, detail, error: null }
          : prev
      )
    } catch (err) {
      setSectionDrawer(prev =>
        prev && prev.nodeId === node.nodeId
          ? {
              ...prev,
              loading: false,
              error: err instanceof Error ? err.message : '章节内容加载失败',
            }
          : prev
      )
    }
  }

  const handleRetry = async (docId: string) => {
    try {
      await kbApi.retryDocument(docId)
      notify('正在重新解析文档…', 'success')
      if (selectedKb) {
        loadDocuments(selectedKb.id, true)
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '重试失败，请稍后再试', 'error')
    }
  }

  const toggleSelect = (id: string) => {
    setSelectedIds(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const toggleSelectAll = () => {
    if (selectedIds.size === kbs.length && kbs.length > 0) {
      setSelectedIds(new Set())
    } else {
      setSelectedIds(new Set(kbs.map(k => k.id)))
    }
  }

  // 拖拽排序传感器，8px 阈值防止误触
  const sensors = useSensors(useSensor(PointerSensor, { activationConstraint: { distance: 8 } }))

  const handleDragEnd = async (event: DragEndEvent) => {
    const { active, over } = event
    if (!over || active.id === over.id) return

    const oldIndex = kbs.findIndex(k => k.id === active.id)
    const newIndex = kbs.findIndex(k => k.id === over.id)
    if (oldIndex === -1 || newIndex === -1) return

    const reordered = arrayMove(kbs, oldIndex, newIndex)
    setKbs(reordered)

    try {
      await kbApi.reorderKbs(reordered.map(k => k.id))
    } catch (err) {
      console.error('排序保存失败:', err)
      notify('排序保存失败，已恢复原顺序', 'error')
      loadKbs()
    }
  }

  const activeEmbedConfig =
    embeddingConfigs.find(c => c.id === selectedEmbedId) || embeddingConfigs.find(c => c.isActive)

  if (!isAuthenticated) {
    return (
      <div className="max-w-[520px] mx-auto pt-12 animate-editorial-in">
        <Card padding="lg" className="text-center space-y-4">
          <div className="w-11 h-11 mx-auto rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-[var(--text-secondary)]">
            <FiDatabase className="w-5 h-5" />
          </div>
          <div>
            <h1 className="font-editorial text-xl font-semibold text-[var(--text-primary)]">
              知识库
            </h1>
            <p className="mt-1.5 text-sm text-[var(--text-secondary)]">
              请先登录后管理个人知识库文档、RAG 向量化与 Wiki 导入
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
    )
  }

  const filterOptions: { key: DocFilter; label: string }[] = [
    { key: 'all', label: '全部' },
    { key: 'vectorized', label: '已向量化' },
    { key: 'unvectorized', label: '未向量化' },
    { key: 'pending', label: '处理中' },
    { key: 'error', label: '异常' },
  ]

  return (
    <div className="max-w-[1200px] mx-auto space-y-5 animate-editorial-in">
      {/* 顶栏标题与新建按钮 */}
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <h1 className="font-editorial text-2xl font-semibold text-[var(--text-primary)]">
            知识库
          </h1>
          <p className="mt-1 text-sm text-[var(--text-secondary)]">
            管理文档切片与向量化状态，支持检索测试及一键导入 Wiki 知识图谱
          </p>
        </div>
        <Button
          data-tour="kb-create-btn"
          variant="primary"
          size="md"
          icon={<FiPlus className="w-4 h-4" />}
          onClick={handleClickCreate}
        >
          新建知识库
        </Button>
      </div>

      {/* 双栏工作台 */}
      <div className="grid grid-cols-1 lg:grid-cols-[288px_minmax(0,1fr)] gap-5 items-start">
        {/* 左栏：知识库列表 */}
        <Card
          padding="none"
          className="overflow-hidden bg-[var(--surface-sidebar)] border-[var(--border-default)] lg:sticky lg:top-0"
        >
          <div className="p-3 border-b border-[var(--border-subtle)] space-y-2.5">
            <div className="relative">
              <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
              <input
                type="text"
                value={kbFilter}
                onChange={e => setKbFilter(e.target.value)}
                placeholder="筛选知识库…"
                className="w-full h-8 pl-8 pr-2.5 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </div>

            {kbs.length > 0 && (
              <div className="flex items-center justify-between px-1 text-xs text-[var(--text-muted)]">
                <label className="flex items-center gap-2 cursor-pointer hover:text-[var(--text-secondary)]">
                  <input
                    type="checkbox"
                    checked={selectedIds.size === kbs.length && kbs.length > 0}
                    onChange={toggleSelectAll}
                    className="w-3.5 h-3.5 rounded border-[var(--border-strong)] accent-[var(--accent-primary)] cursor-pointer"
                  />
                  <span className="tabular-nums">
                    全选 {selectedIds.size > 0 ? `(${selectedIds.size})` : `· ${kbs.length}`}
                  </span>
                </label>
                <span>可拖拽排序</span>
              </div>
            )}
          </div>

          <div className="p-2 max-h-[520px] overflow-y-auto">
            {kbLoading && kbs.length === 0 ? (
              <p className="py-8 text-center text-xs text-[var(--text-muted)]">正在加载知识库…</p>
            ) : filteredKbs.length > 0 ? (
              <DndContext
                sensors={sensors}
                collisionDetection={closestCenter}
                onDragEnd={handleDragEnd}
              >
                <SortableContext
                  items={filteredKbs.map(k => k.id)}
                  strategy={verticalListSortingStrategy}
                >
                  <div className="space-y-1">
                    {filteredKbs.map(kb => (
                      <SortableKbItem
                        key={kb.id}
                        kb={kb}
                        active={selectedKb?.id === kb.id}
                        checked={selectedIds.has(kb.id)}
                        dragDisabled={Boolean(kbFilter.trim())}
                        onSelect={() => {
                          setSelectedKb(kb)
                          if (searchParams.has('kbId')) {
                            const next = new URLSearchParams(searchParams)
                            next.delete('kbId')
                            setSearchParams(next, { replace: true })
                          }
                        }}
                        onDelete={() => setDeleteTargetId(kb.id)}
                        onToggleCheck={() => toggleSelect(kb.id)}
                      />
                    ))}
                  </div>
                </SortableContext>
              </DndContext>
            ) : (
              <p className="py-8 text-center text-xs text-[var(--text-muted)]">
                {kbFilter.trim() ? '无匹配知识库' : '暂无知识库'}
              </p>
            )}
          </div>

          {/* 批量操作浮条（仅勾选 >=1 项时显示） */}
          {selectedIds.size > 0 && (
            <div className="flex items-center justify-between gap-2 px-3 py-2.5 border-t border-[var(--border-default)] bg-[var(--surface-elevated)]">
              <span className="text-xs font-medium text-[var(--text-secondary)] tabular-nums">
                已选 {selectedIds.size} 项
              </span>
              <div className="flex items-center gap-1.5">
                <Button variant="ghost" size="sm" onClick={() => setSelectedIds(new Set())}>
                  取消
                </Button>
                <Button
                  variant="danger"
                  size="sm"
                  icon={<FiTrash2 className="w-3.5 h-3.5" />}
                  onClick={() => setShowBatchDeleteConfirm(true)}
                >
                  删除
                </Button>
              </div>
            </div>
          )}
        </Card>

        {/* 右栏：选中知识库详情与文档工作区 */}
        <div className="min-w-0 space-y-4">
          {selectedKb ? (
            <>
              {/* 知识库标题信息卡 */}
              <Card padding="md" className="space-y-4">
                <div className="flex flex-wrap items-start justify-between gap-4">
                  <div className="min-w-0">
                    <div className="flex flex-wrap items-center gap-2">
                      <h2 className="text-lg font-semibold text-[var(--text-primary)] truncate">
                        {selectedKb.name}
                      </h2>
                      <Badge variant="neutral" size="sm">
                        {documents.length} 篇文档
                      </Badge>
                      {typeof selectedKb.totalTokens === 'number' && (
                        <>
                          <Badge variant="neutral" size="sm" className="font-mono">
                            {formatTokenCount(selectedKb.totalTokens)}
                          </Badge>
                          {selectedKb.totalTokens > 0 && selectedKb.totalTokens <= CAG_MAX_TOKENS && (
                            <Badge
                              variant="sage"
                              size="sm"
                              title="当前知识库满足 ≤48K Tokens 全库精读 CAG 条件"
                            >
                              可全库精读
                            </Badge>
                          )}
                          {selectedKb.totalTokens > CAG_MAX_TOKENS && (
                            <Badge
                              variant="amber"
                              size="sm"
                              title="当前知识库体量超过 48K Tokens 上限，请使用混合检索"
                            >
                              超 48K 上限
                            </Badge>
                          )}
                        </>
                      )}
                      {selectedKb.versionHash && (
                        <Badge
                          variant="neutral"
                          size="sm"
                          className="font-mono"
                          title={`知识库版本哈希：${selectedKb.versionHash}`}
                        >
                          #{selectedKb.versionHash.slice(0, 8)}
                        </Badge>
                      )}
                      {selectedKb.embeddingModel && (
                        <Badge variant="slate" size="sm" className="font-mono">
                          {selectedKb.embeddingModel}
                        </Badge>
                      )}
                    </div>
                    {selectedKb.description && (
                      <p className="mt-1 text-sm text-[var(--text-secondary)] leading-relaxed">
                        {selectedKb.description}
                      </p>
                    )}
                  </div>

                  <div className="flex flex-wrap items-center gap-2 shrink-0">
                    <Button
                      variant="secondary"
                      size="sm"
                      loading={reindexing}
                      icon={<FiRotateCw className="w-3.5 h-3.5" />}
                      onClick={() => void handleReindexBm25()}
                    >
                      {reindexing ? '重建中…' : '重建 BM25 索引'}
                    </Button>
                    <input
                      ref={fileInputRef}
                      type="file"
                      accept=".txt,.md,.markdown,.pdf,.docx"
                      multiple
                      onChange={handleUploadInput}
                      className="hidden"
                    />
                    <Button
                      variant="primary"
                      size="sm"
                      loading={uploading}
                      icon={<FiUploadCloud className="w-4 h-4" />}
                      onClick={() => fileInputRef.current?.click()}
                    >
                      {uploading ? '上传中…' : '上传文档'}
                    </Button>
                  </div>
                </div>

                {/* 虚线拖拽上传区 */}
                <div
                  role="button"
                  tabIndex={0}
                  onClick={() => !uploading && fileInputRef.current?.click()}
                  onKeyDown={e => {
                    if ((e.key === 'Enter' || e.key === ' ') && !uploading) {
                      e.preventDefault()
                      fileInputRef.current?.click()
                    }
                  }}
                  onDragOver={e => {
                    e.preventDefault()
                    setIsDragOver(true)
                  }}
                  onDragLeave={() => setIsDragOver(false)}
                  onDrop={handleDropFiles}
                  className={[
                    'rounded-xl border border-dashed px-4 py-5 text-center transition-colors duration-150 cursor-pointer',
                    isDragOver
                      ? 'bg-[var(--accent-primary-soft)] border-[var(--accent-primary)] text-[var(--accent-primary)]'
                      : 'bg-[var(--surface-elevated)] border-[var(--border-default)] hover:border-[var(--border-strong)] text-[var(--text-secondary)]',
                  ].join(' ')}
                >
                  <FiUploadCloud
                    className={`w-5 h-5 mx-auto mb-1.5 ${
                      isDragOver ? 'text-[var(--accent-primary)]' : 'text-[var(--text-muted)]'
                    }`}
                  />
                  <p className="text-sm font-medium">
                    {uploading
                      ? '正在上传文档…'
                      : isDragOver
                        ? '松开即可上传到当前知识库'
                        : '点击选择或拖拽文件到此处上传'}
                  </p>
                  <p className="mt-0.5 text-xs text-[var(--text-muted)]">
                    支持 TXT / MD / PDF / DOCX，单文件 ≤ 10MB，每次最多 {KB_BATCH_UPLOAD_LIMIT} 个，每库 ≤ 200 个文档
                  </p>
                </div>

                {/* 未向量化提示条 */}
                {!hasEmbeddingConfig &&
                  documents.some(
                    d => d.status === 'ready' && (!d.chunkCount || d.chunkCount === 0)
                  ) && (
                    <div className="flex items-start gap-2.5 p-3 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)]">
                      <FiAlertTriangle className="w-4 h-4 text-[var(--accent-amber)] shrink-0 mt-0.5" />
                      <div className="text-xs leading-relaxed">
                        <p className="font-medium text-[var(--accent-amber)]">部分文档尚未向量化</p>
                        <p className="mt-0.5 text-[var(--text-secondary)]">
                          当前未配置 Embedding AI，文档仅支持基础关键词检索。前往{' '}
                          <Link
                            to="/settings/embedding"
                            className="underline text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)]"
                          >
                            设置 → Embedding
                          </Link>{' '}
                          配置后可启用语义向量检索。
                        </p>
                      </div>
                    </div>
                  )}

                {/* BM25 索引重建结果提示条 */}
                {lastReindexCount !== null && (
                  <div className="flex items-center justify-between gap-2 px-3.5 py-2.5 rounded-xl bg-[var(--accent-slate-soft)] border border-[var(--accent-slate-border)] text-xs">
                    <span className="text-[var(--text-primary)]">
                      BM25 全文索引已重建完成，共更新{' '}
                      <strong className="font-semibold tabular-nums">{lastReindexCount}</strong>{' '}
                      个文本分块。
                    </span>
                    <button
                      type="button"
                      onClick={() => setLastReindexCount(null)}
                      aria-label="关闭重建提示"
                      className="text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
                    >
                      <FiX className="w-3.5 h-3.5" />
                    </button>
                  </div>
                )}

                {/* 成功编译入 Wiki 后的快捷跳转条 */}
                {lastImportedName && (
                  <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 rounded-xl bg-[var(--accent-sage-soft)] border border-[var(--accent-sage-border)] text-xs">
                    <span className="text-[var(--text-primary)]">
                      文档「<strong className="font-medium">{lastImportedName}</strong>」已提交编译入
                      Wiki 知识图谱
                    </span>
                    <div className="flex items-center gap-3">
                      <Link
                        to="/wiki"
                        className="inline-flex items-center gap-1 font-medium text-[var(--accent-sage)] hover:underline"
                      >
                        <span>前往 Wiki 查看</span>
                        <FiArrowRight className="w-3.5 h-3.5" />
                      </Link>
                      <button
                        type="button"
                        onClick={() => setLastImportedName(null)}
                        aria-label="关闭提示"
                        className="text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
                      >
                        <FiX className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  </div>
                )}
              </Card>

              {/* 混合检索入口（BM25 切片关键词 / 文档级检索） */}
              <div className="space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="text-xs font-medium text-[var(--text-secondary)]">
                    检索测试入口
                  </span>
                  <div className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
                    {(
                      [
                        { key: 'bm25' as const, label: 'BM25 切片检索' },
                        { key: 'docs' as const, label: '文档搜索' },
                      ] as const
                    ).map(tab => (
                      <button
                        key={tab.key}
                        type="button"
                        onClick={() => {
                          setSearchMode(tab.key)
                          if (searchQueryText.trim()) {
                            void runSearch(searchQueryText, tab.key)
                          }
                        }}
                        className={[
                          'px-2.5 py-1 rounded-md text-xs transition-colors cursor-pointer',
                          searchMode === tab.key
                            ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                            : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                        ].join(' ')}
                      >
                        {tab.label}
                      </button>
                    ))}
                  </div>
                </div>

                <SearchBar
                  key={selectedKb.id}
                  onSearch={handleSearch}
                  placeholder={
                    searchMode === 'bm25'
                      ? `在「${selectedKb.name}」中执行 BM25 分词切片检索…`
                      : `在「${selectedKb.name}」中按文档搜索…`
                  }
                />

                {hasSearched && (
                  <Card padding="sm" elevated className="space-y-2.5">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-medium text-[var(--text-secondary)]">
                        {searching
                          ? '正在检索…'
                          : searchMode === 'bm25'
                            ? 'BM25 切片命中结果'
                            : '文档检索结果'}
                      </span>
                      {!searching && (
                        <Badge variant="neutral" size="sm">
                          {searchMode === 'bm25' ? bm25Results.length : searchResults.length} 条
                        </Badge>
                      )}
                    </div>
                    {searchMode === 'bm25' ? (
                      bm25Results.length > 0 ? (
                        <div className="space-y-2">
                          {bm25Results.map(chunk => (
                            <div
                              key={chunk.id}
                              className="p-3 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)]"
                            >
                              <div className="flex flex-wrap items-center justify-between gap-2 mb-1.5">
                                <div className="flex flex-wrap items-center gap-2 min-w-0">
                                  <span className="text-xs font-medium text-[var(--text-primary)] truncate">
                                    {chunk.filename}
                                  </span>
                                  <Badge variant="neutral" size="sm">
                                    片段 #{chunk.chunkIndex + 1}
                                  </Badge>
                                </div>
                                <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                                  {typeof chunk.rerankScore === 'number' && (
                                    <span className="text-[11px] font-mono tabular-nums text-[var(--accent-primary)]">
                                      Rerank {chunk.rerankScore.toFixed(3)}
                                    </span>
                                  )}
                                  {typeof chunk.vectorScore === 'number' && (
                                    <span className="text-[11px] font-mono tabular-nums text-[var(--accent-sage)]">
                                      Vector {chunk.vectorScore.toFixed(3)}
                                    </span>
                                  )}
                                  {typeof chunk.bm25Score === 'number' && (
                                    <span className="text-[11px] font-mono tabular-nums text-[var(--accent-slate)]">
                                      BM25 {chunk.bm25Score.toFixed(3)}
                                    </span>
                                  )}
                                  {typeof chunk.rerankScore !== 'number' &&
                                    typeof chunk.vectorScore !== 'number' &&
                                    typeof chunk.bm25Score !== 'number' && (
                                      <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)]">
                                        {chunk.scoreChannel ? `${chunk.scoreChannel} ` : 'BM25 '}
                                        {Number.isFinite(chunk.score) ? chunk.score.toFixed(3) : '—'}
                                      </span>
                                    )}
                                </div>
                              </div>
                              {chunk.headingPath && (
                                <p className="text-[11px] font-mono text-[var(--text-muted)] mb-1 truncate">
                                  {chunk.headingPath}
                                </p>
                              )}
                              <p className="text-xs leading-relaxed text-[var(--text-secondary)] whitespace-pre-wrap line-clamp-5">
                                {chunk.content?.slice(0, 500) || '（无正文预览）'}
                              </p>
                            </div>
                          ))}
                        </div>
                      ) : (
                        !searching && (
                          <p className="text-xs text-[var(--text-muted)] py-2">
                            未找到匹配切片，可尝试点击「重建 BM25 索引」刷新分词索引
                          </p>
                        )
                      )
                    ) : searchResults.length > 0 ? (
                      <div className="space-y-2">
                        {searchResults.map(doc => (
                          <div
                            key={doc.id}
                            className="p-3 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)]"
                          >
                            <div className="flex items-center justify-between gap-2 mb-1.5">
                              <span className="text-xs font-medium text-[var(--text-primary)] truncate">
                                {doc.filename}
                              </span>
                              <Badge variant="neutral" size="sm">
                                {doc.fileType}
                              </Badge>
                            </div>
                            <p className="text-xs leading-relaxed text-[var(--text-secondary)] whitespace-pre-wrap line-clamp-5">
                              {doc.content?.slice(0, 500) || '（无正文预览）'}
                            </p>
                          </div>
                        ))}
                      </div>
                    ) : (
                      !searching && (
                        <p className="text-xs text-[var(--text-muted)] py-2">未找到匹配内容</p>
                      )
                    )}
                  </Card>
                )}
              </div>

              {/* 文档列表 */}
              <Card padding="none" className="overflow-hidden">
                <div className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
                  <div className="flex items-center gap-2">
                    <h3 className="text-sm font-medium text-[var(--text-primary)]">文档列表</h3>
                    <Badge variant="neutral" size="sm">
                      {documents.length}
                    </Badge>
                  </div>
                  <div className="flex flex-wrap items-center gap-1">
                    {filterOptions.map(opt => {
                      const active = docFilter === opt.key
                      return (
                        <button
                          key={opt.key}
                          type="button"
                          onClick={() => setDocFilter(opt.key)}
                          className={[
                            'px-2.5 py-1 rounded-full text-xs transition-colors duration-150 tabular-nums cursor-pointer',
                            active
                              ? 'bg-[var(--surface-active)] text-[var(--text-primary)] font-medium'
                              : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]',
                          ].join(' ')}
                        >
                          {opt.label}
                          {docCounts[opt.key] > 0 && (
                            <span className="ml-1 text-[var(--text-muted)]">
                              {docCounts[opt.key]}
                            </span>
                          )}
                        </button>
                      )
                    })}
                  </div>
                </div>

                {docsLoading ? (
                  <p className="py-10 text-center text-sm text-[var(--text-muted)]">
                    正在加载文档…
                  </p>
                ) : filteredDocuments.length > 0 ? (
                  <ul className="divide-y divide-[var(--border-subtle)]">
                    {filteredDocuments.map(doc => {
                      const meta = getDocStatusMeta(doc)
                      const isImporting = importingDocIds.has(doc.id)
                      const sizeLabel = formatFileSize(doc.fileSize)
                      const isTocOpen = expandedTocDocIds.has(doc.id)
                      const isTocLoading = tocLoadingDocIds.has(doc.id)
                      const tocNodes = tocByDocId[doc.id] || doc.tocTree || []
                      const tocError = tocErrors[doc.id]
                      return (
                        <li
                          key={doc.id}
                          className="px-4 py-3.5 hover:bg-[var(--surface-subtle)]/50 transition-colors duration-150 space-y-2.5"
                        >
                          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
                            <div className="flex items-start gap-3 min-w-0">
                              <div className="w-8 h-8 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-[var(--text-secondary)] shrink-0 mt-0.5">
                                <FiFileText className="w-4 h-4" />
                              </div>
                              <div className="min-w-0">
                                <div className="flex flex-wrap items-center gap-2">
                                  <span className="text-sm font-medium text-[var(--text-primary)] break-all">
                                    {doc.filename}
                                  </span>
                                  <Badge variant={meta.variant} size="sm" dot pill>
                                    {meta.label}
                                  </Badge>
                                  {doc.chunkCount != null && doc.chunkCount > 0 && (
                                    <span className="text-xs text-[var(--text-muted)] tabular-nums">
                                      {doc.chunkCount} 分块
                                    </span>
                                  )}
                                  {typeof doc.totalTokens === 'number' && doc.totalTokens > 0 && (
                                    <span className="text-xs font-mono text-[var(--text-muted)] tabular-nums">
                                      {formatTokenCount(doc.totalTokens)}
                                    </span>
                                  )}
                                  <Badge variant="neutral" size="sm">
                                    {doc.fileType}
                                  </Badge>
                                  {sizeLabel && (
                                    <span className="text-xs text-[var(--text-muted)] tabular-nums">
                                      {sizeLabel}
                                    </span>
                                  )}
                                </div>
                                {doc.status === 'error' && doc.errorMessage && (
                                  <p
                                    className="mt-1 text-xs text-[var(--accent-danger)] break-words"
                                    title={doc.errorMessage}
                                  >
                                    错误原因：{doc.errorMessage}
                                  </p>
                                )}
                                {doc.warningMessage && (
                                  <p className="mt-1 text-xs text-[var(--accent-amber)] break-words">
                                    提示：{doc.warningMessage}
                                  </p>
                                )}
                              </div>
                            </div>

                            <div className="flex flex-wrap items-center gap-2 shrink-0 sm:pl-2">
                              {doc.status === 'ready' && (
                                <>
                                  <Button
                                    variant="ghost"
                                    size="sm"
                                    onClick={() => void handleToggleDocToc(doc)}
                                    icon={
                                      isTocOpen ? (
                                        <FiChevronDown className="w-3.5 h-3.5" />
                                      ) : (
                                        <FiChevronRight className="w-3.5 h-3.5" />
                                      )
                                    }
                                  >
                                    目录树
                                  </Button>
                                  <Button
                                    variant="secondary"
                                    size="sm"
                                    loading={isImporting}
                                    icon={<FiGitBranch className="w-3.5 h-3.5" />}
                                    onClick={() => setCompileDocTarget(doc)}
                                  >
                                    {isImporting ? '编译中…' : '编译入 Wiki'}
                                  </Button>
                                </>
                              )}
                              {doc.status === 'error' && (
                                <Button
                                  variant="secondary"
                                  size="sm"
                                  icon={<FiRotateCw className="w-3.5 h-3.5" />}
                                  onClick={() => handleRetry(doc.id)}
                                >
                                  重试
                                </Button>
                              )}
                              <button
                                type="button"
                                onClick={() => setDeleteDocTarget(doc)}
                                title="删除文档"
                                aria-label={`删除文档 ${doc.filename}`}
                                className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors duration-150 cursor-pointer"
                              >
                                <FiTrash2 className="w-4 h-4" />
                              </button>
                            </div>
                          </div>

                          {/* 展开的 AST 目录树预览 */}
                          {isTocOpen && (
                            <div className="ml-0 sm:ml-11 rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-3 space-y-2">
                              <div className="flex items-center justify-between gap-2 text-xs text-[var(--text-secondary)]">
                                <span className="inline-flex items-center gap-1.5 font-medium">
                                  <FiList className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
                                  <span>AST 章节目录树</span>
                                </span>
                                <span className="text-[11px] text-[var(--text-muted)]">
                                  点击章节精读完整父块内容
                                </span>
                              </div>
                              {isTocLoading ? (
                                <p className="text-xs text-[var(--text-muted)] py-2">
                                  正在加载目录树…
                                </p>
                              ) : tocError ? (
                                <p className="text-xs text-[var(--accent-danger)] py-1">
                                  {tocError}
                                </p>
                              ) : tocNodes.length > 0 ? (
                                <TocNodeList
                                  nodes={tocNodes}
                                  activeNodeId={sectionDrawer?.open ? sectionDrawer.nodeId : null}
                                  onSelectNode={(node) => void handleOpenSection(doc, node)}
                                />
                              ) : (
                                <p className="text-xs text-[var(--text-muted)] py-1">
                                  暂无可用章节目录（存量文档重新解析后将自动生成 AST 目录树）
                                </p>
                              )}
                            </div>
                          )}
                        </li>
                      )
                    })}
                  </ul>
                ) : (
                  <div className="py-12 px-4 text-center">
                    <p className="text-sm text-[var(--text-muted)]">
                      {docFilter === 'all'
                        ? '当前知识库暂无文档，可通过上方区域上传'
                        : '该筛选条件下暂无文档'}
                    </p>
                  </div>
                )}
              </Card>
            </>
          ) : (
            <Card padding="lg" elevated className="text-center py-16 border-dashed space-y-3">
              <div className="w-11 h-11 mx-auto rounded-xl bg-[var(--surface-card)] border border-[var(--border-default)] flex items-center justify-center text-[var(--text-muted)]">
                <FiDatabase className="w-5 h-5" />
              </div>
              <p className="text-sm font-medium text-[var(--text-primary)]">
                {kbs.length === 0 ? '还没有创建知识库' : '请选择左侧知识库'}
              </p>
              <p className="text-xs text-[var(--text-secondary)]">
                {kbs.length === 0
                  ? '创建知识库后即可上传文档并启用 RAG 检索或导入 Wiki'
                  : '在左侧列表点击任一知识库以查看文档、上传文件或进行检索测试'}
              </p>
              {kbs.length === 0 && (
                <div className="pt-2">
                  <Button
                    variant="primary"
                    size="sm"
                    icon={<FiPlus className="w-4 h-4" />}
                    onClick={handleClickCreate}
                  >
                    创建第一个知识库
                  </Button>
                </div>
              )}
            </Card>
          )}
        </div>
      </div>

      {/* 新建知识库弹窗 */}
      <PaperModal
        open={showCreate}
        title="新建知识库"
        description="选择绑定的 Embedding AI 服务并填写知识库基本信息"
        onClose={() => setShowCreate(false)}
      >
        <div className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              Embedding 配置
            </label>
            {embeddingConfigs.length > 0 ? (
              <div className="space-y-2">
                <CustomSelect
                  value={selectedEmbedId}
                  onChange={val => {
                    setSelectedEmbedId(val)
                    const picked = embeddingConfigs.find(c => c.id === val)
                    if (picked?.modelName) {
                      setNewEmbeddingModel(picked.modelName)
                    }
                  }}
                  options={embeddingConfigs.map(c => ({
                    value: c.id || '',
                    label: `${c.name || 'Embedding AI'} · ${c.modelName || '未指定模型'}${
                      c.isActive ? '（使用中）' : ''
                    }`,
                  }))}
                  placeholder="请选择 Embedding 配置"
                />
                <button
                  type="button"
                  onClick={() => {
                    setShowCreate(false)
                    setShowEmbeddingConfig(true)
                  }}
                  className="text-xs text-[var(--accent-primary)] hover:underline cursor-pointer"
                >
                  + 新建 Embedding 配置
                </button>
              </div>
            ) : (
              <div className="p-3.5 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] space-y-2">
                <p className="text-xs text-[var(--accent-amber)] font-medium">
                  尚未配置 Embedding AI，请先完成配置
                </p>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    setShowCreate(false)
                    setShowEmbeddingConfig(true)
                  }}
                >
                  配置 Embedding AI
                </Button>
              </div>
            )}
          </div>

          {selectedEmbedId && activeEmbedConfig && (
            <div className="p-3 rounded-lg bg-[var(--accent-slate-soft)] border border-[var(--accent-slate-border)] text-xs space-y-0.5">
              <p className="font-medium text-[var(--accent-slate)]">
                使用配置：{activeEmbedConfig.name || 'Embedding AI'}
              </p>
              <p className="text-[var(--text-secondary)] font-mono truncate">
                {activeEmbedConfig.modelName || '未指定'} · {activeEmbedConfig.baseUrl}
              </p>
            </div>
          )}

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              Embedding 模型名
            </label>
            <input
              type="text"
              value={newEmbeddingModel}
              onChange={e => setNewEmbeddingModel(e.target.value)}
              placeholder="默认透传当前活跃配置模型名"
              className={`${INPUT_CLS} font-mono`}
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              知识库名称
            </label>
            <input
              type="text"
              value={newName}
              onChange={e => setNewName(e.target.value)}
              placeholder="例如：React 核心文档"
              className={INPUT_CLS}
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              描述（可选）
            </label>
            <input
              type="text"
              value={newDesc}
              onChange={e => setNewDesc(e.target.value)}
              placeholder="简短说明收录范围与用途"
              className={INPUT_CLS}
            />
          </div>

          <div className="pt-2 flex items-center justify-end gap-2.5">
            <Button variant="secondary" size="md" onClick={() => setShowCreate(false)}>
              取消
            </Button>
            <Button
              variant="primary"
              size="md"
              loading={creating}
              disabled={!selectedEmbedId || !newName.trim()}
              onClick={handleCreate}
            >
              创建
            </Button>
          </div>
        </div>
      </PaperModal>

      {/* 配置 Embedding AI 弹窗 */}
      <PaperModal
        open={showEmbeddingConfig}
        title="配置 Embedding AI"
        description="创建知识库前需先配置兼容 OpenAI 格式的 Embedding 服务，保存后可在设置页管理"
        onClose={() => setShowEmbeddingConfig(false)}
      >
        <div className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              配置名称
            </label>
            <input
              type="text"
              value={embedName}
              onChange={e => setEmbedName(e.target.value)}
              placeholder="My Embedding AI"
              className={INPUT_CLS}
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              Embedding 模型
            </label>
            <input
              type="text"
              value={embedModel}
              onChange={e => setEmbedModel(e.target.value)}
              placeholder="如：text-embedding-3-small"
              className={`${INPUT_CLS} font-mono`}
            />
            <p className="text-[11px] text-[var(--text-muted)] mt-1">
              常见模型：text-embedding-3-small、text-embedding-3-large、text-embedding-ada-002
            </p>
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              API Base URL
            </label>
            <input
              type="text"
              value={embedBaseUrl}
              onChange={e => setEmbedBaseUrl(e.target.value)}
              className={`${INPUT_CLS} font-mono`}
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              API Key
            </label>
            <div className="relative">
              <input
                type={showEmbedKey ? 'text' : 'password'}
                value={embedApiKey}
                onChange={e => setEmbedApiKey(e.target.value)}
                placeholder="sk-..."
                className={`${INPUT_CLS} pr-9 font-mono`}
              />
              <button
                type="button"
                onClick={() => setShowEmbedKey(prev => !prev)}
                aria-label={showEmbedKey ? '隐藏 API Key' : '显示 API Key'}
                className="absolute right-2.5 top-1/2 -translate-y-1/2 p-1 text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
              >
                {showEmbedKey ? <FiEyeOff className="w-4 h-4" /> : <FiEye className="w-4 h-4" />}
              </button>
            </div>
          </div>

          <p className="text-xs text-[var(--text-muted)]">
            请先保存并设为默认配置后再测试（保存后可在「设置 → Embedding」测试连接）
          </p>

          <div className="pt-1 flex flex-wrap items-center justify-end gap-2">
            <Button variant="ghost" size="md" onClick={() => setShowEmbeddingConfig(false)}>
              取消
            </Button>
            <Button
              variant="secondary"
              size="md"
              disabled
              title="请先保存并设为默认配置后再测试"
            >
              测试连接
            </Button>
            <Button
              variant="primary"
              size="md"
              loading={embedSaving}
              onClick={handleEmbedSave}
            >
              保存并继续
            </Button>
          </div>
        </div>
      </PaperModal>

      {/* 删除单个知识库确认 */}
      <ConfirmDialog
        open={Boolean(deleteTargetId)}
        title="确认删除知识库"
        description={
          <>
            确定要删除知识库「
            <span className="font-medium text-[var(--text-primary)]">
              {kbs.find(k => k.id === deleteTargetId)?.name}
            </span>
            」吗？此操作不可撤销，库内所有文档与向量数据将被永久清除。
          </>
        }
        confirmText="确认删除"
        variant="danger"
        loading={deleting}
        onConfirm={confirmDeleteKb}
        onCancel={() => setDeleteTargetId(null)}
      />

      {/* 批量删除知识库确认 */}
      <ConfirmDialog
        open={showBatchDeleteConfirm}
        title="确认批量删除"
        description={
          <>
            确定要删除选中的{' '}
            <span className="font-medium text-[var(--accent-danger)] tabular-nums">
              {selectedIds.size}
            </span>{' '}
            个知识库吗？此操作不可撤销，所有关联文档与向量数据将被永久清除。
          </>
        }
        confirmText="确认删除"
        variant="danger"
        loading={deleting}
        onConfirm={handleBatchDelete}
        onCancel={() => setShowBatchDeleteConfirm(false)}
      />

      {/* 编译入 Wiki（Token 预估确认弹窗，避免 BYOK 静默扣费） */}
      <ConfirmDialog
        open={Boolean(compileDocTarget)}
        title="确认编译入 Wiki 知识图谱？"
        description={
          compileDocTarget ? (
            (() => {
              const est = estimateCompileTokens(compileDocTarget)
              return (
                <div className="space-y-2">
                  <p>
                    将把文档「
                    <span className="font-medium text-[var(--text-primary)]">
                      {compileDocTarget.filename}
                    </span>
                    」编译并合并入 PG 单主 Wiki 实体与关系图谱。
                  </p>
                  <p className="text-xs px-3 py-2 rounded-lg bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-[var(--accent-amber)]">
                    预估源文档体量：
                    <strong className="font-mono font-semibold">
                      {est.isEstimated ? `约 ${formatTokenCount(est.tokens)}（估算）` : formatTokenCount(est.tokens)}
                    </strong>
                    。编译会调用你配置的 LLM 抽取并合并实体，请确认后继续以防静默计费。
                  </p>
                </div>
              )
            })()
          ) : undefined
        }
        confirmText="确认编译"
        cancelText="取消"
        variant="primary"
        onConfirm={() => {
          if (compileDocTarget) void handleCompileToWiki(compileDocTarget)
        }}
        onCancel={() => setCompileDocTarget(null)}
      />

      {/* 删除单篇文档确认 */}
      <ConfirmDialog
        open={Boolean(deleteDocTarget)}
        title="确认删除文档"
        description={
          <>
            确定要删除文档「
            <span className="font-medium text-[var(--text-primary)]">
              {deleteDocTarget?.filename}
            </span>
            」吗？对应的切片与向量索引也将一并移除，关联 Wiki 实体将标记为待重编。
          </>
        }
        confirmText="确认删除"
        variant="danger"
        loading={deleting}
        onConfirm={confirmDeleteDoc}
        onCancel={() => setDeleteDocTarget(null)}
      />

      {/* 父章节精读抽屉 */}
      <SectionPreviewDrawer
        open={Boolean(sectionDrawer?.open)}
        loading={Boolean(sectionDrawer?.loading)}
        docFilename={sectionDrawer?.docFilename || ''}
        nodeTitle={sectionDrawer?.nodeTitle || ''}
        headingPath={sectionDrawer?.headingPath}
        nodeId={sectionDrawer?.nodeId || ''}
        detail={sectionDrawer?.detail || null}
        error={sectionDrawer?.error || null}
        onClose={() => setSectionDrawer(null)}
      />
    </div>
  )
}
