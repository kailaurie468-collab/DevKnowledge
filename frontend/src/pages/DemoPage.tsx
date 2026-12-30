import { Suspense, useState, useEffect, useMemo, useCallback, useRef, type KeyboardEvent } from 'react'
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import {
  FiAlertCircle,
  FiAlertTriangle,
  FiArrowUpRight,
  FiBookOpen,
  FiCheck,
  FiCheckCircle,
  FiChevronDown,
  FiChevronLeft,
  FiChevronRight,
  FiChevronUp,
  FiClock,
  FiCode,
  FiCopy,
  FiCpu,
  FiDatabase,
  FiExternalLink,
  FiFileText,
  FiGitBranch,
  FiLayers,
  FiMessageSquare,
  FiPlay,
  FiRotateCcw,
  FiSearch,
  FiSend,
  FiShield,
  FiSquare,
  FiThumbsDown,
  FiThumbsUp,
  FiTool,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import { demosApi, type CodeVerifyResponse } from '@/api/demos'
import {
  buildEvalFeedbackPayload,
  evalFeedbackApi,
  type EvalFeedbackReasonTag,
} from '@/api/evalFeedback'
import { kbApi } from '@/api/kb'
import { settingsApi } from '@/api/settings'
import { embeddingApi } from '@/api/embedding'
import { knowledgeApi } from '@/api/knowledge'
import { skillsApi } from '@/api/skills'
import { sanitizeHttpUrl, useSSE } from '@/hooks/useSSE'
import {
  MAX_AUTO_REPAIR_ROUNDS,
  buildAutoRepairPrompt,
  buildSandpackConfig,
  extractCodeBlocks,
  pickPrimaryVerifiableBlock,
  type RepairDiagnosticItem,
} from '@/utils/codeExtract'
import {
  buildReasoningSteps,
  extractRouteClarifyOptions,
  truncateText,
  type ReasoningStepItem,
} from '@/utils/reasoningSteps'
import { useAuthStore } from '@/stores/authStore'
import { useDemoStore } from '@/stores/demoStore'
import { useNotify } from '@/stores/notify'
import { CustomSelect } from '@/components/effects/CustomSelect'
import {
  CAG_COST_WARNING_TEXT,
  CAG_MAX_TOKENS,
  formatTokenCount,
  getCagAvailability,
} from '@/components/conversation/SessionConfigBar'
import {
  Badge,
  Button,
  Card,
  CollapsibleStep,
  ConfirmDialog,
} from '@/components/ui'
import { MarkdownView } from '@/components/ui/MarkdownView'
import {
  SlashCommandMenu,
  matchSlashCommands,
  type SlashCommandOption,
} from '@/components/ui/SlashCommandMenu'
import type { Demo, DemoSourceItem, Framework, KnowledgeBase, Skill } from '@/types/api'
import { lazyWithRetry } from '@/utils/lazyWithRetry'

const SandpackPreview = lazyWithRetry(() => import('@/components/demo/SandpackPreview'))

type RetrievalSource = 'none' | 'rag' | 'wiki' | 'auto'
type RightTab = 'result' | 'preview' | 'sources'
type MobilePane = 'composer' | 'reader'

interface DemoLocationState {
  initialPrompt?: string
  skillId?: string
  skillName?: string
  demoId?: string
}

export { buildReasoningSteps, extractRouteClarifyOptions }
export type { ReasoningStepItem }

const DEMO_STORAGE_SOURCE_KEY = 'devknowledge.demo.retrievalSource'
const DEMO_STORAGE_LANG_KEY = 'devknowledge.demo.language'
const DEMO_STORAGE_KB_KEY = 'devknowledge.demo.selectedKbId'
const DEMO_KB_EXPLICIT_NONE = '__none__'
const DEMO_DRAFT_PROMPT_KEY = 'devknowledge.demo.draftPrompt'

function safeGetStorage(storage: 'local' | 'session', key: string): string | null {
  try {
    return (storage === 'local' ? localStorage : sessionStorage).getItem(key)
  } catch {
    return null
  }
}

function safeSetStorage(storage: 'local' | 'session', key: string, value: string | null): void {
  try {
    const target = storage === 'local' ? localStorage : sessionStorage
    if (value === null) target.removeItem(key)
    else target.setItem(key, value)
  } catch {
    // 忽略无痕模式或配额限制
  }
}

function isValidRetrievalSource(val: string | null): val is RetrievalSource {
  return val === 'none' || val === 'rag' || val === 'wiki' || val === 'auto'
}

const FEEDBACK_REASON_OPTIONS: Array<{ value: EvalFeedbackReasonTag; label: string }> = [
  { value: 'missed_doc', label: '未命中文档' },
  { value: 'hallucination', label: '回答幻觉' },
  { value: 'code_error', label: '代码报错' },
  { value: 'other', label: '其他' },
]

const LANGUAGE_OPTIONS = [
  { value: 'typescript', label: 'TypeScript' },
  { value: 'javascript', label: 'JavaScript' },
  { value: 'java', label: 'Java' },
  { value: 'kotlin', label: 'Kotlin' },
  { value: 'python', label: 'Python' },
]

const QUICK_PROMPTS = [
  {
    label: 'React 防抖搜索 Hook',
    language: 'typescript',
    prompt: '用 React 19 + TypeScript 写一个带防抖、请求竞态取消与加载状态的 useDebouncedSearch Hook 及使用示例',
  },
  {
    label: 'WebFlux SSE 流式接口',
    language: 'java',
    prompt: '用 Spring Boot 3 WebFlux 写一个支持心跳保活、优雅取消和异常降级的 SSE 流式推送端点',
  },
  {
    label: 'Python 异步限流爬虫',
    language: 'python',
    prompt: '用 Python asyncio + httpx 实现一个带并发信号量限制、指数退避重试的异步批量抓取器',
  },
]

interface ScoreChip {
  label: string
  value: string
  variant: 'accent' | 'sage' | 'slate' | 'neutral'
}

/** 拆解独立检索分值（Rerank / Vector / BM25 / RRF），不再混称相似度 */
export function getSourceScoreChips(item: DemoSourceItem): ScoreChip[] {
  const chips: ScoreChip[] = []
  if (typeof item.rerankScore === 'number' && !Number.isNaN(item.rerankScore)) {
    chips.push({ label: 'Rerank', value: item.rerankScore.toFixed(3), variant: 'accent' })
  }
  if (typeof item.vectorScore === 'number' && !Number.isNaN(item.vectorScore)) {
    chips.push({ label: 'Vector', value: item.vectorScore.toFixed(3), variant: 'sage' })
  }
  if (typeof item.bm25Score === 'number' && !Number.isNaN(item.bm25Score)) {
    chips.push({ label: 'BM25', value: item.bm25Score.toFixed(3), variant: 'slate' })
  }
  if (
    chips.length === 0 &&
    typeof item.rrfScore === 'number' &&
    !Number.isNaN(item.rrfScore)
  ) {
    chips.push({ label: 'RRF', value: item.rrfScore.toFixed(3), variant: 'neutral' })
  }
  if (chips.length === 0 && typeof item.score === 'number' && !Number.isNaN(item.score)) {
    const channel = (item.scoreChannel || '').toUpperCase()
    if (channel === 'RERANK') {
      chips.push({ label: 'Rerank', value: item.score.toFixed(3), variant: 'accent' })
    } else if (channel === 'VECTOR') {
      chips.push({ label: 'Vector', value: item.score.toFixed(3), variant: 'sage' })
    } else if (channel === 'BM25') {
      chips.push({ label: 'BM25', value: item.score.toFixed(3), variant: 'slate' })
    } else if (channel === 'RRF') {
      chips.push({ label: 'RRF', value: item.score.toFixed(3), variant: 'neutral' })
    } else {
      chips.push({ label: '综合分', value: item.score.toFixed(3), variant: 'neutral' })
    }
  }
  return chips
}

function formatRelativeTime(iso?: string): string {
  if (!iso) return ''
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return ''
  const diffMin = Math.floor((Date.now() - date.getTime()) / 60000)
  if (diffMin < 1) return '刚刚'
  if (diffMin < 60) return `${diffMin} 分钟前`
  const diffHour = Math.floor(diffMin / 60)
  if (diffHour < 24) return `${diffHour} 小时前`
  const diffDay = Math.floor(diffHour / 24)
  if (diffDay < 30) return `${diffDay} 天前`
  return date.toLocaleDateString('zh-CN')
}

function buildHistoricalMarkdown(demo: Demo): string {
  const parts: string[] = []
  if (demo.explanation?.trim()) {
    parts.push(demo.explanation.trim())
  }
  if (demo.codeContent?.trim()) {
    const lang = demo.language || ''
    parts.push(`\`\`\`${lang}\n${demo.codeContent.trim()}\n\`\`\``)
  }
  return parts.join('\n\n---\n\n')
}

export function SourceCard({ item, index }: { item: DemoSourceItem; index: number }) {
  const [expanded, setExpanded] = useState(false)
  const isWiki = item.sourceType === 'wiki' || item.type === 'wiki'
  const isKnowledgeLink =
    item.sourceType === 'knowledge_link' || item.type === 'knowledge_link'
  const safeUrl = sanitizeHttpUrl(item.url)
  const scoreChips = getSourceScoreChips(item)
  const hasLongSnippet = (item.snippet?.length ?? 0) > 220
  const fallbackSubline = isWiki ? item.pagePath : item.filename || safeUrl
  const breadcrumb = item.headingPath?.trim() || fallbackSubline

  return (
    <Card padding="sm" className="space-y-2.5">
      <div className="flex items-start justify-between gap-2.5">
        <div className="flex items-center gap-2 min-w-0 flex-wrap">
          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)] shrink-0">
            #{index + 1}
          </span>
          <Badge variant={isWiki ? 'amber' : isKnowledgeLink ? 'slate' : 'sage'}>
            {isWiki ? 'Wiki 图谱' : isKnowledgeLink ? '知识链接' : '知识库 RAG'}
          </Badge>
          {(isWiki || isKnowledgeLink) && item.category && (
            <Badge variant="neutral">{item.category}</Badge>
          )}
          <h4 className="text-sm font-medium text-[var(--text-primary)] truncate">
            {item.title}
          </h4>
        </div>

        <div className="flex items-center gap-1.5 flex-wrap justify-end shrink-0">
          {scoreChips.map((chip) => (
            <Badge key={chip.label} variant={chip.variant} size="sm" className="font-mono">
              {chip.label} {chip.value}
            </Badge>
          ))}
          {isWiki && item.pagePath ? (
            <Link
              to={`/wiki?path=${encodeURIComponent(item.pagePath)}`}
              className="inline-flex items-center gap-1 text-xs font-medium text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] hover:underline ml-0.5"
            >
              <span>打开页面</span>
              <FiExternalLink className="w-3 h-3" />
            </Link>
          ) : safeUrl ? (
            <a
              href={safeUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex items-center gap-1 text-xs font-medium text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] hover:underline ml-0.5"
            >
              <span>打开链接</span>
              <FiExternalLink className="w-3 h-3" />
            </a>
          ) : null}
        </div>
      </div>

      {breadcrumb && (
        <div
          className="text-[11px] font-mono text-[var(--text-muted)] break-all"
          title={breadcrumb}
        >
          {breadcrumb}
        </div>
      )}

      {item.snippet && (
        <div className="space-y-1.5">
          <p
            className={`text-[13px] text-[var(--text-secondary)] leading-relaxed whitespace-pre-wrap break-words ${
              !expanded && hasLongSnippet ? 'line-clamp-4' : ''
            }`}
          >
            {item.snippet}
          </p>
          {hasLongSnippet && (
            <button
              type="button"
              onClick={() => setExpanded((prev) => !prev)}
              className="inline-flex items-center gap-1 text-xs text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors cursor-pointer"
            >
              {expanded ? (
                <>
                  <span>收起片段</span>
                  <FiChevronUp className="w-3.5 h-3.5" />
                </>
              ) : (
                <>
                  <span>展开全文片段</span>
                  <FiChevronDown className="w-3.5 h-3.5" />
                </>
              )}
            </button>
          )}
        </div>
      )}
    </Card>
  )
}

export function DemoPage() {
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const { notify } = useNotify()
  const navigate = useNavigate()
  const location = useLocation()
  const [searchParams, setSearchParams] = useSearchParams()

  // 表单状态（已登录用户默认启用 auto 智能分流，并在 localStorage 记忆检索源 / 语言 / 知识库）
  const [prompt, setPrompt] = useState<string>(
    () => safeGetStorage('session', DEMO_DRAFT_PROMPT_KEY) || ''
  )
  const [language, setLanguage] = useState<string>(() => {
    const saved = safeGetStorage('local', DEMO_STORAGE_LANG_KEY)
    return saved && LANGUAGE_OPTIONS.some((o) => o.value === saved) ? saved : 'typescript'
  })
  const [frameworkId, setFrameworkId] = useState('')
  const [retrievalSource, setRetrievalSource] = useState<RetrievalSource>(() => {
    if (!isAuthenticated) return 'none'
    const saved = safeGetStorage('local', DEMO_STORAGE_SOURCE_KEY)
    return isValidRetrievalSource(saved) ? saved : 'auto'
  })
  const [selectedKbId, setSelectedKbId] = useState<string>(() => {
    const saved = safeGetStorage('local', DEMO_STORAGE_KB_KEY)
    return saved && saved !== DEMO_KB_EXPLICIT_NONE ? saved : ''
  })
  const [topK, setTopK] = useState(4)
  const [cagMode, setCagMode] = useState(false)
  const [selectedSkillId, setSelectedSkillId] = useState('')
  const [mountedSkillDetail, setMountedSkillDetail] = useState<Skill | null>(null)
  const [fallbackSkillName, setFallbackSkillName] = useState<string | null>(null)

  // 元数据与历史记录
  const [frameworks, setFrameworks] = useState<Framework[]>([])
  const [kbs, setKbs] = useState<KnowledgeBase[]>([])
  const [skills, setSkills] = useState<Skill[]>([])
  const [hasEmbeddingConfig, setHasEmbeddingConfig] = useState(true)

  const [demos, setDemos] = useState<Demo[]>([])
  const [selectedDemo, setSelectedDemo] = useState<Demo | null>(null)
  const [demoPage, setDemoPage] = useState(1)
  const [demoTotalPages, setDemoTotalPages] = useState(1)
  const [demoTotal, setDemoTotal] = useState(0)
  const [demoKeyword, setDemoKeyword] = useState('')
  const [ragChunkCounts, setRagChunkCounts] = useState<Record<string, number>>({})

  // 右侧阅读区与交互状态
  const [rightTab, setRightTab] = useState<RightTab>('result')
  const [mobilePane, setMobilePane] = useState<MobilePane>('composer')
  const [openSteps, setOpenSteps] = useState<Record<string, boolean>>({})
  const [copiedOutput, setCopiedOutput] = useState(false)
  const [sourcesStripOpen, setSourcesStripOpen] = useState(false)

  // 最近一次流式生成成功落库的真实 demoId 托管在全局 demoStore，切页不丢失反馈栏
  const latestGeneratedDemoId = useDemoStore((s) => s.latestGeneratedDemoId)
  const [feedbackSubmitted, setFeedbackSubmitted] = useState<'up' | 'down' | null>(null)
  const [feedbackPopoverOpen, setFeedbackPopoverOpen] = useState(false)
  const [feedbackDrawerAnchor, setFeedbackDrawerAnchor] = useState<'header' | 'footer'>('header')
  const [feedbackReason, setFeedbackReason] = useState<EvalFeedbackReasonTag | ''>('')
  const [feedbackConsent, setFeedbackConsent] = useState(false)
  const [feedbackComment, setFeedbackComment] = useState('')
  const [feedbackSubmitting, setFeedbackSubmitting] = useState(false)

  // 删除确认弹窗状态
  const [deleteTarget, setDeleteTarget] = useState<Demo | null>(null)
  const [deleting, setDeleting] = useState(false)

  // Sandpack 预览、静态编译校验与自动修复状态（硬限 2 轮）
  const [repairRound, setRepairRound] = useState(0)
  const [verifyResult, setVerifyResult] = useState<CodeVerifyResponse | null>(null)
  const [verifyError, setVerifyError] = useState<string | null>(null)
  const [verifying, setVerifying] = useState(false)
  const lastUserPromptRef = useRef('')

  const consumedQueryRef = useRef<string>('')
  const consumedDemoIdRef = useRef<string>('')
  const { isStreaming, output, events, sources, lastEventIsText, stream, cancel, reset } =
    useSSE()

  const updateLanguage = useCallback((nextLang: string) => {
    setLanguage(nextLang)
    safeSetStorage('local', DEMO_STORAGE_LANG_KEY, nextLang)
  }, [])

  const updateRetrievalSource = useCallback(
    (nextSource: RetrievalSource) => {
      setRetrievalSource(nextSource)
      safeSetStorage('local', DEMO_STORAGE_SOURCE_KEY, nextSource)
      if (nextSource === 'auto') {
        // 切回智能分流时自动解绑知识库与 CAG，回到纯智能分流（用户仍可在下拉框中显式指定）
        setSelectedKbId('')
        setCagMode(false)
        safeSetStorage('local', DEMO_STORAGE_KB_KEY, DEMO_KB_EXPLICIT_NONE)
        return
      }
      if (nextSource !== 'rag') {
        setCagMode(false)
        return
      }
      setSelectedKbId((prev) => {
        if (prev && kbs.some((k) => k.id === prev)) return prev
        const saved = safeGetStorage('local', DEMO_STORAGE_KB_KEY)
        if (saved && saved !== DEMO_KB_EXPLICIT_NONE && kbs.some((k) => k.id === saved)) {
          return saved
        }
        const firstId = kbs[0]?.id || ''
        if (firstId) {
          safeSetStorage('local', DEMO_STORAGE_KB_KEY, firstId)
        }
        return firstId
      })
    },
    [kbs]
  )

  const updateSelectedKbId = useCallback(
    (nextKbId: string) => {
      setSelectedKbId(nextKbId)
      safeSetStorage('local', DEMO_STORAGE_KB_KEY, nextKbId || DEMO_KB_EXPLICIT_NONE)
      const nextKb = kbs.find((item) => item.id === nextKbId) || null
      if (!getCagAvailability(nextKb).allowed) {
        setCagMode(false)
      }
    },
    [kbs]
  )

  const selectedKb = useMemo(
    () => kbs.find((item) => item.id === selectedKbId) || null,
    [kbs, selectedKbId]
  )
  const cagStatus = useMemo(() => getCagAvailability(selectedKb), [selectedKb])
  const effectiveCagMode =
    (retrievalSource === 'rag' || retrievalSource === 'auto') &&
    Boolean(selectedKbId) &&
    cagStatus.allowed &&
    cagMode

  const renderCagTogglePanel = () => (
    <div className="space-y-2 pt-0.5">
      <div
        title={cagStatus.reason}
        className="flex items-center justify-between gap-2 px-3 py-2 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)]"
      >
        <div className="flex items-center gap-2 min-w-0">
          <button
            type="button"
            role="switch"
            aria-checked={effectiveCagMode}
            aria-label="全库精读 CAG"
            disabled={!cagStatus.allowed}
            title={cagStatus.reason}
            onClick={() => setCagMode((prev) => !prev)}
            className={`relative inline-flex h-5 w-9 shrink-0 rounded-full border transition-colors duration-150 ${
              effectiveCagMode
                ? 'bg-[var(--accent-amber)] border-[var(--accent-amber)]'
                : 'bg-[var(--surface-subtle)] border-[var(--border-default)]'
            } ${!cagStatus.allowed ? 'opacity-50 cursor-not-allowed' : 'cursor-pointer'}`}
          >
            <span
              className={`pointer-events-none inline-block h-4 w-4 rounded-full bg-white shadow-sm transform transition-transform duration-150 mt-[1px] ${
                effectiveCagMode ? 'translate-x-[17px]' : 'translate-x-[1px]'
              }`}
            />
          </button>
          <span
            className={`text-xs font-medium ${
              cagStatus.allowed ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'
            }`}
          >
            全库精读 CAG
          </span>
        </div>
        <Badge
          variant={
            cagStatus.allowed ? 'sage' : cagStatus.totalTokens > CAG_MAX_TOKENS ? 'amber' : 'neutral'
          }
          size="sm"
          className="font-mono shrink-0"
        >
          {formatTokenCount(selectedKb?.totalTokens)}
        </Badge>
      </div>

      {!cagStatus.allowed && (
        <p className="text-[11px] text-[var(--text-muted)] px-1">{cagStatus.reason}</p>
      )}

      {effectiveCagMode && (
        <div
          role="alert"
          className="flex items-start gap-2 px-3 py-2 rounded-lg bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)] leading-relaxed"
        >
          <FiAlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
          <span>{CAG_COST_WARNING_TEXT}</span>
        </div>
      )}
    </div>
  )

  // 拉取 RAG 检索指标映射（仅首次挂载与生成完成后刷新，翻页/搜索历史记录不再重复拉取）
  const fetchRagMetrics = useCallback(() => {
    if (!isAuthenticated) return
    settingsApi
      .getRagMetrics()
      .then((metrics) => {
        const map: Record<string, number> = {}
        metrics.forEach((m) => {
          if (m.ragUsed && m.chunkCount > 0) {
            map[m.demoId] = m.chunkCount
          }
        })
        setRagChunkCounts(map)
      })
      .catch(() => {})
  }, [isAuthenticated])

  // 加载历史 Demo 列表
  const fetchDemos = useCallback(
    (page = 1, keyword = demoKeyword) => {
      if (!isAuthenticated) return
      demosApi
        .getDemos({ page, size: 6, keyword: keyword || undefined })
        .then((res) => {
          setDemos(res.records || [])
          setDemoTotalPages(res.pages || 1)
          setDemoTotal(res.total || 0)
          setDemoPage(page)
        })
        .catch(console.error)
    },
    [demoKeyword, isAuthenticated]
  )

  // 初始化基础数据（框架、知识库、Embedding 状态、Skills、历史 Demo）
  useEffect(() => {
    knowledgeApi.getFrameworks().then(setFrameworks).catch(console.error)
    if (!isAuthenticated) {
      setKbs([])
      setSkills([])
      setDemos([])
      setDemoTotal(0)
      setRagChunkCounts({})
      return
    }
    if (!searchParams.get('retrievalSource')) {
      const savedSource = safeGetStorage('local', DEMO_STORAGE_SOURCE_KEY)
      setRetrievalSource(isValidRetrievalSource(savedSource) ? savedSource : 'auto')
    }
    fetchDemos(1, '')
    fetchRagMetrics()
    kbApi
      .getKbs()
      .then((rawList) => {
        const list = rawList || []
        setKbs(list)
        if (list.length === 0) {
          setSelectedKbId('')
          return
        }
        const savedKb = safeGetStorage('local', DEMO_STORAGE_KB_KEY)
        if (savedKb === DEMO_KB_EXPLICIT_NONE) {
          setSelectedKbId((prev) => (prev && list.some((k) => k.id === prev) ? prev : ''))
          return
        }
        if (savedKb && list.some((k) => k.id === savedKb)) {
          setSelectedKbId(savedKb)
        } else {
          setSelectedKbId((prev) =>
            prev && list.some((k) => k.id === prev) ? prev : list[0].id
          )
        }
      })
      .catch(console.error)
    skillsApi
      .getSkills({ page: 1, size: 50 })
      .then((list) => setSkills(list || []))
      .catch(() => {})
    embeddingApi
      .getAllConfigs()
      .then((list) => setHasEmbeddingConfig((list || []).length > 0))
      .catch(() => {})
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isAuthenticated])

  // 处理来自 HomePage / SkillsPage 的路由 state 预填
  useEffect(() => {
    const state = location.state as DemoLocationState | null
    if (!state) return
    let consumed = false
    if (state.initialPrompt) {
      setPrompt(state.initialPrompt)
      consumed = true
    }
    if (state.skillId) {
      setSelectedSkillId(state.skillId)
      if (state.skillName) setFallbackSkillName(state.skillName)
      consumed = true
    }
    if (state.demoId && isAuthenticated) {
      demosApi
        .getDemo(state.demoId)
        .then((detail) => {
          setSelectedDemo(detail)
          setRightTab('result')
          setMobilePane('reader')
        })
        .catch(() => {})
      consumed = true
    }
    if (consumed) {
      navigate(location.pathname + location.search, { replace: true, state: null })
    }
  }, [isAuthenticated, location.pathname, location.search, location.state, navigate])

  // 处理 URL 查询参数预填（?prompt=...&skillId=...&retrievalSource=...&demoId=...）
  useEffect(() => {
    const qs = searchParams.toString()
    if (!qs) {
      consumedQueryRef.current = ''
      consumedDemoIdRef.current = ''
      return
    }
    if (consumedQueryRef.current === qs) return
    consumedQueryRef.current = qs

    const qpPrompt = searchParams.get('prompt')
    const qpSkillId = searchParams.get('skillId')
    const qpSource = searchParams.get('retrievalSource')
    const qpLang = searchParams.get('language')

    if (qpPrompt) setPrompt(qpPrompt)
    if (qpSkillId) setSelectedSkillId(qpSkillId)
    if (isValidRetrievalSource(qpSource)) {
      setRetrievalSource(qpSource)
    }
    if (qpLang && LANGUAGE_OPTIONS.some((o) => o.value === qpLang)) {
      updateLanguage(qpLang)
    }
  }, [searchParams, updateLanguage])

  // 支持从 HomePage「最近 Demo」通过 /demos?demoId=... 直达打开指定历史记录
  useEffect(() => {
    const targetDemoId = searchParams.get('demoId')?.trim() || ''
    if (!targetDemoId) {
      consumedDemoIdRef.current = ''
      return
    }
    if (!isAuthenticated || consumedDemoIdRef.current === targetDemoId) return
    consumedDemoIdRef.current = targetDemoId

    const inList = demos.find((d) => d.id === targetDemoId)
    if (inList) {
      setSelectedDemo(inList)
      setRightTab('result')
      setMobilePane('reader')
      return
    }

    let cancelled = false
    demosApi
      .getDemo(targetDemoId)
      .then((detail) => {
        if (cancelled) return
        setSelectedDemo(detail)
        setRightTab('result')
        setMobilePane('reader')
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [demos, isAuthenticated, searchParams])

  // 若通过 ?skillId=... 挂载的 Skill 不在前 50 条列表中，补充拉取详情
  const mountedSkill = useMemo(() => {
    if (!selectedSkillId) return null
    return (
      skills.find((s) => s.id === selectedSkillId) ||
      (mountedSkillDetail?.id === selectedSkillId ? mountedSkillDetail : null)
    )
  }, [mountedSkillDetail, selectedSkillId, skills])

  useEffect(() => {
    if (!selectedSkillId || !isAuthenticated) {
      setMountedSkillDetail(null)
      return
    }
    if (skills.some((s) => s.id === selectedSkillId)) {
      return
    }
    let cancelled = false
    skillsApi
      .getSkill(selectedSkillId)
      .then((detail) => {
        if (!cancelled) setMountedSkillDetail(detail)
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [isAuthenticated, selectedSkillId, skills])

  // 将 SSE 路由与推理事件整理为 CollapsibleStep 胶囊列表（合并连续 thought，按序配对 tool_result）
  const reasoningSteps = useMemo<ReasoningStepItem[]>(
    () => buildReasoningSteps(events),
    [events]
  )
  const routeClarifyOptions = useMemo<string[]>(
    () => (selectedDemo ? [] : extractRouteClarifyOptions(events)),
    [events, selectedDemo]
  )

  const allStepsExpanded =
    reasoningSteps.length > 0 && reasoningSteps.every((s) => Boolean(openSteps[s.id]))

  const handleToggleAllSteps = () => {
    if (allStepsExpanded) {
      setOpenSteps({})
    } else {
      const next: Record<string, boolean> = {}
      reasoningSteps.forEach((s) => {
        next[s.id] = true
      })
      setOpenSteps(next)
    }
  }

  // 清除挂载 Skill（同步清理 URL 中的 ?skillId）
  const handleClearSkill = () => {
    setSelectedSkillId('')
    setFallbackSkillName(null)
    if (searchParams.has('skillId')) {
      const next = new URLSearchParams(searchParams)
      next.delete('skillId')
      setSearchParams(next, { replace: true })
    }
  }

  const clearDemoIdParam = useCallback(() => {
    if (searchParams.has('demoId')) {
      const next = new URLSearchParams(searchParams)
      next.delete('demoId')
      setSearchParams(next, { replace: true })
    }
  }, [searchParams, setSearchParams])

  // 发起流式生成（支持正常生成 repairRound=0 与自动修复 repairRound=1..2）
  const runGenerateStream = async (submittedPrompt: string, nextRepairRound: number) => {
    if (!submittedPrompt.trim() || isStreaming) return
    if (nextRepairRound > MAX_AUTO_REPAIR_ROUNDS) {
      notify(`已达自动修复 ${MAX_AUTO_REPAIR_ROUNDS} 轮上限，请手动微调代码`, 'warning')
      return
    }
    if (!isAuthenticated) {
      safeSetStorage('session', DEMO_DRAFT_PROMPT_KEY, submittedPrompt)
      notify('请先登录后再生成 Demo，已为你保留当前输入需求', 'info')
      return
    }
    if (retrievalSource === 'rag' && !selectedKbId) {
      notify('请先选择一个知识库，或切换其他检索方式', 'warning')
      return
    }

    safeSetStorage('session', DEMO_DRAFT_PROMPT_KEY, null)
    clearDemoIdParam()
    reset()
    setSelectedDemo(null)
    setVerifyResult(null)
    setVerifyError(null)
    setRepairRound(nextRepairRound)
    setFeedbackSubmitted(null)
    setFeedbackPopoverOpen(false)
    setFeedbackReason('')
    setFeedbackConsent(false)
    setFeedbackComment('')
    setOpenSteps({})
    setSourcesStripOpen(false)
    setRightTab('result')
    setMobilePane('reader')

    const requestKbId =
      retrievalSource === 'rag' || retrievalSource === 'auto'
        ? selectedKbId || undefined
        : undefined

    try {
      await stream(
        (signal) =>
          demosApi.generate({
            prompt: submittedPrompt.trim(),
            language: language || 'typescript',
            frameworkId: frameworkId || undefined,
            kbId: requestKbId,
            topK: requestKbId ? topK : undefined,
            retrievalSource,
            skillId: selectedSkillId || undefined,
            ...(effectiveCagMode ? { cagMode: true } : {}),
            ...(nextRepairRound > 0 ? { repairRound: nextRepairRound } : {}),
          })(signal),
        {
          onChunk: (chunk) => {
            if (chunk.event === 'error' || chunk.data.startsWith('[ERROR]')) {
              notify(chunk.data.replace(/^\[ERROR\]/, '').trim() || '生成出错', 'error')
            } else if (chunk.event === 'warning') {
              notify(chunk.data, 'warning')
            }
          },
          onDone: () => {
            // 仅刷新历史列表与 RAG 指标；真实落库 demoId 仅信赖后端下发的 metadata 事件（已在 useDemoScopedSSE 写入 demoStore）
            if (isAuthenticated) {
              fetchDemos(1, demoKeyword)
              fetchRagMetrics()
            }
          },
        }
      )
    } catch (err) {
      notify(err instanceof Error ? err.message : '生成失败，请检查网络或 AI 配置', 'error')
    }
  }

  const handleGenerate = async () => {
    const trimmed = prompt.trim()
    if (!trimmed) return
    lastUserPromptRef.current = trimmed
    await runGenerateStream(trimmed, 0)
  }

  // 真正中止 SSE 流并恢复可操作态（后端取消不保存半成品，无需额外拉取历史）
  const handleStopGeneration = () => {
    cancel()
    notify('已停止生成', 'info')
  }

  const promptTextareaRef = useRef<HTMLTextAreaElement>(null)
  const pendingAppliedSlashRef = useRef<string | null>(null)
  const [slashDismissedForValue, setSlashDismissedForValue] = useState<string | null>(null)
  const [activeSlashIndex, setActiveSlashIndex] = useState(0)

  const slashItems = useMemo(() => {
    if (isStreaming) return null
    if (slashDismissedForValue === prompt) return null
    return matchSlashCommands(prompt)
  }, [isStreaming, prompt, slashDismissedForValue])

  const slashMenuOpen = Boolean(slashItems && slashItems.length > 0)
  const safeSlashIndex = slashMenuOpen && slashItems ? activeSlashIndex % slashItems.length : 0

  const applySlashCommand = (option: SlashCommandOption) => {
    const nextValue = `${option.command} `
    pendingAppliedSlashRef.current = nextValue
    setSlashDismissedForValue(null)
    setActiveSlashIndex(0)
    setPrompt(nextValue)
    window.requestAnimationFrame(() => {
      pendingAppliedSlashRef.current = null
      const el = promptTextareaRef.current
      if (el) {
        el.focus()
        el.setSelectionRange(nextValue.length, nextValue.length)
      }
    })
  }

  const handlePromptKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (slashMenuOpen && slashItems && !e.nativeEvent.isComposing) {
      if (e.key === 'ArrowDown') {
        e.preventDefault()
        setActiveSlashIndex((prev) => (prev + 1) % slashItems.length)
        return
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault()
        setActiveSlashIndex((prev) => (prev - 1 + slashItems.length) % slashItems.length)
        return
      }
      if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey && !e.metaKey && !e.ctrlKey)) {
        e.preventDefault()
        applySlashCommand(slashItems[safeSlashIndex])
        return
      }
      if (e.key === 'Escape') {
        e.preventDefault()
        setSlashDismissedForValue(prompt)
        return
      }
    }

    if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
      e.preventDefault()
      handleGenerate()
    }
  }

  // 删除历史记录（走 ConfirmDialog）
  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    setDeleting(true)
    try {
      await demosApi.deleteDemo(deleteTarget.id)
      setDemos((prev) => prev.filter((d) => d.id !== deleteTarget.id))
      setDemoTotal((prev) => Math.max(0, prev - 1))
      if (selectedDemo?.id === deleteTarget.id) {
        setSelectedDemo(null)
      }
      setDeleteTarget(null)
      notify('已删除该条 Demo 记录', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '删除失败', 'error')
    } finally {
      setDeleting(false)
    }
  }

  const displayedMarkdown = useMemo(() => {
    if (selectedDemo) return buildHistoricalMarkdown(selectedDemo)
    return output
  }, [output, selectedDemo])

  // 流式输出期间跳过逐 Token 全量代码围栏正则解析与 Sandpack 模板推断，待流结束后一次性解析
  const extractedBlocks = useMemo(
    () => (!isStreaming && displayedMarkdown ? extractCodeBlocks(displayedMarkdown) : []),
    [displayedMarkdown, isStreaming]
  )
  const sandpackConfig = useMemo(
    () => (!isStreaming && extractedBlocks.length > 0 ? buildSandpackConfig(extractedBlocks) : null),
    [extractedBlocks, isStreaming]
  )
  const verifiableBlock = useMemo(
    () =>
      !isStreaming && extractedBlocks.length > 0
        ? pickPrimaryVerifiableBlock(extractedBlocks)
        : null,
    [extractedBlocks, isStreaming]
  )

  // 当代码不再包含可预览前端块时，自动回落至文档视图
  useEffect(() => {
    if (rightTab === 'preview' && !sandpackConfig) {
      setRightTab('result')
    }
  }, [rightTab, sandpackConfig])

  // 切换历史快照或清空输出时重置校验诊断
  useEffect(() => {
    setVerifyResult(null)
    setVerifyError(null)
  }, [selectedDemo?.id])

  const handleVerifyCode = async () => {
    if (!verifiableBlock || verifying || isStreaming) return
    if (!isAuthenticated) {
      notify('请先登录后再使用后端编译校验', 'info')
      return
    }
    setVerifying(true)
    setVerifyError(null)
    try {
      const res = await demosApi.verifyCode({
        code: verifiableBlock.code,
        language: verifiableBlock.verifyLanguage || verifiableBlock.language || language,
        ...(verifiableBlock.filename ? { filename: verifiableBlock.filename } : {}),
      })
      setVerifyResult(res)
      if (res.skipped) {
        notify(`已跳过静态校验：${res.skipReason || '编译器暂不可用'}`, 'info')
      } else if (res.verified) {
        notify('编译校验通过', 'success')
      } else {
        notify(`编译校验发现 ${res.diagnostics?.length || 0} 条诊断错误`, 'warning')
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : '编译校验请求失败'
      setVerifyError(msg)
      notify(msg, 'error')
    } finally {
      setVerifying(false)
    }
  }

  const handleAutoRepair = async (payload: {
    diagnostics: RepairDiagnosticItem[]
    code: string
    language: string
    nextRound: number
  }) => {
    if (repairRound >= MAX_AUTO_REPAIR_ROUNDS || payload.nextRound > MAX_AUTO_REPAIR_ROUNDS) {
      notify(`已达自动修复 ${MAX_AUTO_REPAIR_ROUNDS} 轮上限，请手动微调代码`, 'warning')
      return
    }
    if (!isAuthenticated) {
      notify('请先登录后再发起自动修复', 'info')
      return
    }
    const repairPrompt = buildAutoRepairPrompt({
      language: payload.language || language,
      diagnostics: payload.diagnostics,
      code: payload.code,
      nextRound: payload.nextRound,
      originalPrompt: lastUserPromptRef.current || selectedDemo?.prompt || prompt,
    })
    await runGenerateStream(repairPrompt, payload.nextRound)
  }

  const handleCopyMarkdown = async () => {
    if (!displayedMarkdown) return
    try {
      await navigator.clipboard.writeText(displayedMarkdown)
      setCopiedOutput(true)
      window.setTimeout(() => setCopiedOutput(false), 1600)
    } catch {
      notify('无法访问剪贴板', 'warning')
    }
  }

  const skillOptions = useMemo(() => {
    const base = [{ value: '', label: '不挂载 Skill' }]
    const list = skills.map((s) => ({
      value: s.id,
      label: s.category ? `${s.name} · ${s.category}` : s.name,
    }))
    if (
      selectedSkillId &&
      !skills.some((s) => s.id === selectedSkillId) &&
      (mountedSkill || fallbackSkillName)
    ) {
      list.unshift({
        value: selectedSkillId,
        label: mountedSkill?.name || fallbackSkillName || '已选 Skill',
      })
    }
    return [...base, ...list]
  }, [fallbackSkillName, mountedSkill, selectedSkillId, skills])

  const activeDemoId = selectedDemo?.id || (!isStreaming ? latestGeneratedDemoId : null)

  // 切换查看的历史/当前 Demo 时重置反馈栏状态
  useEffect(() => {
    setFeedbackSubmitted(null)
    setFeedbackPopoverOpen(false)
    setFeedbackReason('')
    setFeedbackConsent(false)
    setFeedbackComment('')
  }, [activeDemoId])

  const handleSubmitThumbsUp = async () => {
    if (!activeDemoId || feedbackSubmitting || feedbackSubmitted) return
    setFeedbackSubmitting(true)
    try {
      const payload = buildEvalFeedbackPayload({
        demoId: activeDemoId,
        rating: 'thumbs_up',
        consentForEval: false,
        kbId:
          !selectedDemo && (retrievalSource === 'rag' || retrievalSource === 'auto')
            ? selectedKbId || undefined
            : undefined,
      })
      await evalFeedbackApi.submitFeedback(payload)
      setFeedbackSubmitted('up')
      setFeedbackPopoverOpen(false)
      notify('感谢你的认可，反馈已记录', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '提交反馈失败，请稍后重试', 'error')
    } finally {
      setFeedbackSubmitting(false)
    }
  }

  const handleSubmitThumbsDown = async () => {
    if (!activeDemoId || feedbackSubmitting || feedbackSubmitted) return
    setFeedbackSubmitting(true)
    try {
      const payload = buildEvalFeedbackPayload({
        demoId: activeDemoId,
        rating: 'thumbs_down',
        reasonTag: feedbackReason,
        consentForEval: feedbackConsent,
        comment: feedbackComment,
        kbId:
          !selectedDemo && (retrievalSource === 'rag' || retrievalSource === 'auto')
            ? selectedKbId || undefined
            : undefined,
      })
      await evalFeedbackApi.submitFeedback(payload)
      setFeedbackSubmitted('down')
      setFeedbackPopoverOpen(false)
      notify(
        feedbackConsent
          ? '反馈已提交，感谢授权匿名脱敏样本用于改进评测集'
          : '反馈已提交，我们会持续改进回答质量',
        'success'
      )
    } catch (err) {
      notify(err instanceof Error ? err.message : '提交反馈失败，请稍后重试', 'error')
    } finally {
      setFeedbackSubmitting(false)
    }
  }

  const activeSources = useMemo(
    () => (selectedDemo ? [] : sources),
    [selectedDemo, sources]
  )
  const streamWarnings = useMemo(() => {
    if (selectedDemo) return []
    const seen = new Set<string>()
    const list: string[] = []
    for (const evt of events) {
      if (evt.event === 'warning') {
        const text = evt.data.trim()
        if (text && !seen.has(text)) {
          seen.add(text)
          list.push(text)
        }
      }
    }
    return list
  }, [events, selectedDemo])
  const lengthTruncationWarning = useMemo(
    () =>
      streamWarnings.find(
        (w) => w.includes('finish_reason=length') || w.includes('长度上限')
      ) || null,
    [streamWarnings]
  )
  const canShowFeedback = Boolean(
    isAuthenticated && !isStreaming && activeDemoId && displayedMarkdown
  )
  const canGenerate =
    Boolean(prompt.trim()) &&
    !isStreaming &&
    (retrievalSource !== 'rag' || Boolean(selectedKbId))

  const toggleFeedbackPopover = (anchor: 'header' | 'footer') => {
    if (feedbackPopoverOpen && feedbackDrawerAnchor === anchor) {
      setFeedbackPopoverOpen(false)
    } else {
      setFeedbackDrawerAnchor(anchor)
      setFeedbackPopoverOpen(true)
    }
  }

  const renderFeedbackForm = () => (
    <div className="p-3.5 rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] space-y-3 animate-editorial-in">
      <div className="space-y-1.5">
        <span className="text-[11px] font-medium text-[var(--text-secondary)]">
          问题原因（可选）
        </span>
        <div className="flex flex-wrap gap-1.5">
          {FEEDBACK_REASON_OPTIONS.map((opt) => {
            const active = feedbackReason === opt.value
            return (
              <button
                key={opt.value}
                type="button"
                onClick={() =>
                  setFeedbackReason((prev) => (prev === opt.value ? '' : opt.value))
                }
                className={`px-2.5 py-1 rounded-full text-xs border transition-colors cursor-pointer ${
                  active
                    ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border-[var(--accent-primary-border)] font-medium'
                    : 'bg-[var(--surface-card)] text-[var(--text-secondary)] border-[var(--border-default)] hover:border-[var(--border-strong)]'
                }`}
              >
                {opt.label}
              </button>
            )
          })}
        </div>
      </div>

      <div>
        <textarea
          rows={2}
          maxLength={1000}
          value={feedbackComment}
          onChange={(e) => setFeedbackComment(e.target.value)}
          placeholder="补充说明哪里偏了（可选，系统提交前会自动脱敏）"
          className="w-full px-3 py-2 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] resize-y"
        />
      </div>

      <label className="flex items-start gap-2 text-xs text-[var(--text-secondary)] cursor-pointer select-none">
        <input
          type="checkbox"
          checked={feedbackConsent}
          onChange={(e) => setFeedbackConsent(e.target.checked)}
          className="mt-0.5 w-3.5 h-3.5 rounded border-[var(--border-strong)] accent-[var(--accent-primary)] cursor-pointer"
        />
        <span>匿名脱敏后用于改进系统评测集</span>
      </label>

      <div className="flex items-center justify-end gap-2">
        <Button variant="ghost" size="sm" onClick={() => setFeedbackPopoverOpen(false)}>
          取消
        </Button>
        <Button
          variant="primary"
          size="sm"
          loading={feedbackSubmitting}
          onClick={() => void handleSubmitThumbsDown()}
        >
          提交反馈
        </Button>
      </div>
    </div>
  )

  return (
    <div className="max-w-[1440px] mx-auto space-y-5 animate-editorial-in">
      {/* 顶部标题行与移动端切换条 */}
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="font-editorial text-2xl font-semibold tracking-[-0.02em] text-[var(--text-primary)]">
            Demo 工作台
          </h1>
          <p className="mt-0.5 text-sm text-[var(--text-secondary)]">
            结合知识库 RAG、Wiki 知识图谱与 Skills 工作流，流式生成结构化代码示例。
          </p>
        </div>

        <div className="flex items-center gap-2">
          <Link
            to="/conversations"
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-secondary)] hover:text-[var(--accent-primary)] hover:border-[var(--accent-primary-border)] transition-colors shadow-[var(--shadow-card)]"
          >
            <FiMessageSquare className="w-3.5 h-3.5" />
            <span>多轮对话</span>
          </Link>

          {/* 移动端双栏切换 Tab */}
        <div className="inline-flex lg:hidden items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
          <button
            type="button"
            onClick={() => setMobilePane('composer')}
            className={`px-3 py-1 rounded-[6px] text-xs font-medium transition-colors cursor-pointer ${
              mobilePane === 'composer'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)]'
            }`}
          >
            需求与历史
          </button>
          <button
            type="button"
            onClick={() => setMobilePane('reader')}
            className={`inline-flex items-center gap-1.5 px-3 py-1 rounded-[6px] text-xs font-medium transition-colors cursor-pointer ${
              mobilePane === 'reader'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)]'
            }`}
          >
            <span>生成结果</span>
            {isStreaming && (
              <span className="w-1.5 h-1.5 rounded-full bg-[var(--accent-primary)] animate-pulse" />
            )}
          </button>
        </div>
        </div>
      </div>

      {/* 主双栏工作台（桌面端 41% / 59% 并排） */}
      <div className="grid grid-cols-1 lg:grid-cols-[minmax(380px,41%)_minmax(0,1fr)] gap-6 items-start">
        {/* ================= 左栏：需求 Composer + 推理步骤 + 历史 Demo ================= */}
        <div
          className={`space-y-5 min-w-0 ${
            mobilePane === 'reader' ? 'hidden lg:block' : 'block'
          }`}
        >
          {/* 1. Claude 风格输入与配置卡片 */}
          <Card padding="none" className="overflow-visible">
            {/* 挂载 Skill 提示胶囊 */}
            {selectedSkillId && (
              <div className="flex items-center justify-between gap-2 px-4 py-2.5 bg-[var(--accent-primary-soft)]/70 border-b border-[var(--accent-primary-border)] rounded-t-xl">
                <div className="flex items-center gap-2 min-w-0 text-xs">
                  <FiLayers className="w-3.5 h-3.5 text-[var(--accent-primary)] shrink-0" />
                  <span className="text-[var(--text-secondary)] shrink-0">已挂载 Skill：</span>
                  <span className="font-medium text-[var(--accent-primary)] truncate">
                    {mountedSkill?.name || fallbackSkillName || '加载中…'}
                  </span>
                  {mountedSkill?.steps && mountedSkill.steps.length > 0 && (
                    <Badge variant="accent" pill>
                      {mountedSkill.steps.length} 步
                    </Badge>
                  )}
                </div>
                <button
                  type="button"
                  onClick={handleClearSkill}
                  aria-label="取消挂载 Skill"
                  className="p-1 rounded-md text-[var(--accent-primary)] hover:bg-[var(--accent-primary)]/10 transition-colors cursor-pointer shrink-0"
                >
                  <FiX className="w-3.5 h-3.5" />
                </button>
              </div>
            )}

            {/* 未登录温和引导条（不打断构思，跳转登录并回跳后保留当前输入草稿） */}
            {!isAuthenticated && (
              <div className="mx-4 mt-4 flex flex-wrap items-center justify-between gap-2.5 px-3.5 py-2.5 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)]">
                <span>
                  生成代码需登录个人账号；你在此编写的需求会自动暂存，登录后返回即可继续。
                </span>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    if (prompt.trim()) {
                      safeSetStorage('session', DEMO_DRAFT_PROMPT_KEY, prompt)
                    }
                    navigate('/login', {
                      state: { from: location.pathname + location.search },
                    })
                  }}
                >
                  前往登录
                </Button>
              </div>
            )}

            {/* 需求输入区 */}
            <div className="p-4 pb-3">
              <div className="flex items-center justify-between gap-2 mb-2">
                <label
                  htmlFor="demo-prompt-input"
                  className="block text-xs font-medium text-[var(--text-secondary)]"
                >
                  描述你的编码需求
                </label>
                <span className="text-[11px] text-[var(--text-muted)] font-mono">
                  输入 / 快捷路由
                </span>
              </div>
              <div className="relative">
                {slashMenuOpen && slashItems && (
                  <SlashCommandMenu
                    items={slashItems}
                    activeIndex={safeSlashIndex}
                    onSelect={applySlashCommand}
                    onHoverIndex={setActiveSlashIndex}
                    placement="bottom"
                  />
                )}
                <textarea
                  ref={promptTextareaRef}
                  id="demo-prompt-input"
                  data-tour="demo-prompt"
                  value={prompt}
                  onChange={(e) => {
                    const rawNext = e.target.value
                    if (
                      pendingAppliedSlashRef.current &&
                      rawNext === `${pendingAppliedSlashRef.current}\n`
                    ) {
                      return
                    }
                    pendingAppliedSlashRef.current = null
                    setSlashDismissedForValue(null)
                    setActiveSlashIndex(0)
                    setPrompt(rawNext)
                  }}
                  onKeyDown={handlePromptKeyDown}
                  placeholder="例如：用 React 19 + TypeScript 写一个带取消功能的搜索 Hook，或键入 /kb /wiki /direct 切换路由…"
                  rows={4}
                  aria-expanded={slashMenuOpen}
                  className="w-full px-3.5 py-2.5 rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] text-[14px] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 resize-y min-h-[104px] leading-relaxed transition-all duration-150"
                />
              </div>
            </div>

            {/* 语言、框架与 Skill 选择行 */}
            <div className="px-4 pb-4 space-y-3">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                <div>
                  <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                    编程语言
                  </label>
                  <CustomSelect
                    value={language}
                    onChange={updateLanguage}
                    placeholder="选择语言"
                    options={LANGUAGE_OPTIONS}
                  />
                </div>
                <div>
                  <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                    关联框架（可选）
                  </label>
                  <CustomSelect
                    value={frameworkId}
                    onChange={setFrameworkId}
                    placeholder="不限定框架"
                    options={[
                      { value: '', label: '不限定框架' },
                      ...frameworks.map((fw) => ({ value: fw.id, label: fw.name })),
                    ]}
                  />
                </div>
              </div>

              {/* 挂载 Skill 选择器 */}
              <div>
                <div className="flex items-center justify-between mb-1">
                  <label className="text-[11px] font-medium text-[var(--text-muted)]">
                    挂载 Skill 工作流（可选）
                  </label>
                  <Link
                    to="/skills"
                    className="text-[11px] text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors"
                  >
                    管理 Skills →
                  </Link>
                </div>
                <CustomSelect
                  value={selectedSkillId}
                  onChange={(val) => {
                    setSelectedSkillId(val)
                    if (!val) {
                      handleClearSkill()
                    }
                  }}
                  disabled={!isAuthenticated}
                  placeholder={
                    !isAuthenticated
                      ? '登录后可挂载个人 Skills'
                      : skills.length > 0
                        ? '不挂载 Skill'
                        : '暂无已保存的 Skill'
                  }
                  options={skillOptions}
                />
              </div>

              {/* 知识检索源分段控制 */}
              <div className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-3 space-y-3">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <span className="text-xs font-medium text-[var(--text-secondary)]">
                    知识检索增强
                  </span>
                  <div className="inline-flex flex-wrap items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
                    {(
                      [
                        { value: 'none' as const, label: '无' },
                        { value: 'auto' as const, label: '智能分流 (Auto)' },
                        { value: 'rag' as const, label: '知识库 RAG' },
                        { value: 'wiki' as const, label: 'Wiki 图谱' },
                      ] as const
                    ).map((source) => (
                      <button
                        key={source.value}
                        type="button"
                        onClick={() => updateRetrievalSource(source.value)}
                        className={`px-2.5 py-1 rounded-[6px] text-xs font-medium transition-colors duration-150 cursor-pointer ${
                          retrievalSource === source.value
                            ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                            : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                        }`}
                      >
                        {source.label}
                      </button>
                    ))}
                  </div>
                </div>

                {/* 智能分流 (Auto) 说明及可选知识库 */}
                {retrievalSource === 'auto' && (
                  <div className="space-y-2.5 pt-1">
                    <div className="flex items-start gap-2 px-3 py-2 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] text-xs text-[var(--text-secondary)] leading-relaxed">
                      <FiCpu className="w-3.5 h-3.5 text-[var(--accent-primary)] shrink-0 mt-0.5" />
                      <span>
                        自动根据提问意图判断是否检索知识库或 Wiki 图谱，路由命中层级与耗时将展示在下方轨迹中。
                      </span>
                    </div>
                    {kbs.length > 0 && (
                      <div className="space-y-2.5">
                        <div>
                          <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                            默认关联知识库（可选）
                          </label>
                          <CustomSelect
                            value={selectedKbId}
                            onChange={updateSelectedKbId}
                            placeholder="不指定默认知识库"
                            options={[
                              { value: '', label: '不指定默认知识库' },
                              ...kbs.map((kb) => ({
                                value: kb.id,
                                label:
                                  kb.documentCount !== undefined
                                    ? `${kb.name} (${kb.documentCount} 篇)`
                                    : kb.name,
                              })),
                            ]}
                          />
                        </div>
                        {selectedKbId && renderCagTogglePanel()}
                      </div>
                    )}
                  </div>
                )}

                {/* RAG 知识库与 Top-K 选项 */}
                {retrievalSource === 'rag' && (
                  <div className="space-y-2.5 pt-1">
                    {!hasEmbeddingConfig && (
                      <div className="flex items-start gap-2 px-3 py-2 rounded-lg bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)] leading-relaxed">
                        <FiAlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
                        <div className="min-w-0">
                          未配置 Embedding 服务，当前将退化为关键词检索。
                          <Link
                            to="/settings/embedding"
                            className="ml-1 underline font-medium hover:opacity-80"
                          >
                            前往配置
                          </Link>
                        </div>
                      </div>
                    )}

                    <div className="space-y-2">
                      <div className="flex items-center justify-between">
                        <label className="text-[11px] font-medium text-[var(--text-muted)]">
                          目标知识库
                        </label>
                        {kbs.length === 0 && (
                          <Link
                            to="/kb"
                            className="text-[11px] text-[var(--accent-primary)] hover:underline"
                          >
                            前往创建知识库 →
                          </Link>
                        )}
                      </div>
                      <CustomSelect
                        value={selectedKbId}
                        onChange={updateSelectedKbId}
                        placeholder={kbs.length > 0 ? '请选择知识库…' : '暂无可用知识库'}
                        disabled={kbs.length === 0}
                        options={kbs.map((kb) => ({
                          value: kb.id,
                          label:
                            kb.documentCount !== undefined
                              ? `${kb.name} (${kb.documentCount} 篇)`
                              : kb.name,
                        }))}
                      />
                    </div>

                    {selectedKbId && (
                      <div className="space-y-2.5">
                        <div className="flex items-center gap-3 pt-0.5">
                          <span className="text-xs text-[var(--text-secondary)] shrink-0">
                            Top-K 召回
                          </span>
                          <input
                            type="range"
                            min={1}
                            max={10}
                            value={topK}
                            disabled={effectiveCagMode}
                            onChange={(e) => setTopK(Number(e.target.value))}
                            className="flex-1 h-1.5 rounded-lg cursor-pointer accent-[var(--accent-primary)] disabled:opacity-45"
                          />
                          <Badge variant="neutral" className="min-w-[40px] justify-center">
                            {topK}
                          </Badge>
                        </div>
                        {renderCagTogglePanel()}
                      </div>
                    )}

                    {!selectedKbId && kbs.length > 0 && (
                      <p className="text-[11px] text-[var(--accent-amber)]">
                        请先选择一个知识库后开始生成
                      </p>
                    )}
                  </div>
                )}

                {/* Wiki 图谱说明 */}
                {retrievalSource === 'wiki' && (
                  <div className="flex items-start justify-between gap-2 px-3 py-2 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] text-xs text-[var(--text-secondary)] leading-relaxed">
                    <div className="flex items-start gap-2 min-w-0">
                      <FiGitBranch className="w-3.5 h-3.5 text-[var(--accent-slate)] shrink-0 mt-0.5" />
                      <span>
                        将自动检索你的 Wiki 实体与来源页面注入生成上下文，并在右侧展示引用溯源。
                      </span>
                    </div>
                    <Link
                      to="/wiki"
                      className="text-[var(--accent-primary)] hover:underline shrink-0"
                    >
                      查看 Wiki
                    </Link>
                  </div>
                )}
              </div>
            </div>

            {/* 底部操作栏：快捷键提示 + 生成 / 停止生成按钮 */}
            <div className="flex items-center justify-between gap-3 px-4 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)]/70 rounded-b-xl">
              <span className="text-[11px] text-[var(--text-muted)]">
                {isStreaming ? '正在流式生成中…' : '⌘/Ctrl + Enter 快捷生成'}
              </span>

              <div className="flex items-center gap-2">
                {isStreaming ? (
                  <Button
                    variant="secondary"
                    size="md"
                    onClick={handleStopGeneration}
                    icon={<FiSquare className="w-3.5 h-3.5 fill-current text-[var(--accent-danger)]" />}
                    className="border-[var(--accent-danger-border)] text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] hover:border-[var(--accent-danger)]"
                  >
                    停止生成
                  </Button>
                ) : (
                  <Button
                    variant="primary"
                    size="md"
                    disabled={!canGenerate}
                    onClick={handleGenerate}
                    icon={<FiSend className="w-3.5 h-3.5" />}
                  >
                    开始生成
                  </Button>
                )}
              </div>
            </div>
          </Card>

          {/* 2. ReAct 思考与工具调用折叠区 */}
          {reasoningSteps.length > 0 && (
            <div className="space-y-2">
              <div className="flex items-center justify-between px-1">
                <div className="flex items-center gap-2">
                  <FiCpu className="w-3.5 h-3.5 text-[var(--text-muted)]" />
                  <span className="text-xs font-medium text-[var(--text-secondary)]">
                    Agent 推理轨迹（{reasoningSteps.length} 步）
                  </span>
                </div>
                <button
                  type="button"
                  onClick={handleToggleAllSteps}
                  className="text-xs text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors cursor-pointer"
                >
                  {allStepsExpanded ? '全部收起' : '全部展开'}
                </button>
              </div>

              <div className="space-y-2">
                {reasoningSteps.map((step, idx) => {
                  const isRunning =
                    isStreaming && !lastEventIsText && idx === reasoningSteps.length - 1
                  return (
                    <CollapsibleStep
                      key={step.id}
                      type={step.type}
                      title={step.title}
                      summary={step.summary}
                      durationMs={step.durationMs}
                      status={step.isError ? 'error' : isRunning ? 'running' : 'done'}
                      open={Boolean(openSteps[step.id])}
                      onOpenChange={(nextOpen) =>
                        setOpenSteps((prev) => ({ ...prev, [step.id]: nextOpen }))
                      }
                    >
                      <div className="space-y-2.5">
                        <div className="whitespace-pre-wrap break-words font-mono text-xs text-[var(--text-secondary)] bg-[var(--surface-code)] rounded-lg p-2.5 border border-[var(--border-subtle)]">
                          {step.detail}
                        </div>
                        {step.toolResult && (
                          <div className="space-y-1">
                            <span
                              className={`text-[11px] font-medium ${
                                step.isError
                                  ? 'text-[var(--accent-danger)]'
                                  : 'text-[var(--text-muted)]'
                              }`}
                            >
                              {step.isError ? '工具执行异常' : '工具返回结果'}
                            </span>
                            <div
                              className={`whitespace-pre-wrap break-words text-xs rounded-lg p-2.5 border max-h-48 overflow-y-auto ${
                                step.isError
                                  ? 'text-[var(--accent-danger)] bg-[var(--accent-danger-soft)] border-[var(--accent-danger-border)]'
                                  : 'text-[var(--text-secondary)] bg-[var(--surface-elevated)] border-[var(--border-subtle)]'
                              }`}
                            >
                              {step.toolResult}
                            </div>
                          </div>
                        )}
                      </div>
                    </CollapsibleStep>
                  )
                })}
              </div>
            </div>
          )}

          {/* 3. 历史 Demo 记录 */}
          {isAuthenticated && (
            <Card padding="md" className="space-y-3.5">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <div className="flex items-center gap-2">
                  <FiClock className="w-4 h-4 text-[var(--text-muted)]" />
                  <h2 className="text-sm font-semibold text-[var(--text-primary)]">
                    历史记录
                  </h2>
                  {demoTotal > 0 && (
                    <Badge variant="neutral" pill>
                      {demoTotal}
                    </Badge>
                  )}
                </div>

                <div className="flex items-center gap-1.5">
                  <div className="relative">
                    <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
                    <input
                      type="text"
                      value={demoKeyword}
                      onChange={(e) => setDemoKeyword(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter') fetchDemos(1, demoKeyword)
                      }}
                      placeholder="搜索历史 Demo…"
                      className="pl-7 pr-2.5 py-1 w-40 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
                    />
                  </div>
                  <Button
                    variant="ghost"
                    size="sm"
                    onClick={() => fetchDemos(1, demoKeyword)}
                  >
                    搜索
                  </Button>
                </div>
              </div>

              {demos.length > 0 ? (
                <>
                  <div className="divide-y divide-[var(--border-subtle)] -mx-1">
                    {demos.map((demo) => {
                      const isActive = selectedDemo?.id === demo.id
                      const ragCount = ragChunkCounts[demo.id]
                      return (
                        <div
                          key={demo.id}
                          className={`group flex items-start gap-2 px-2.5 py-2.5 rounded-lg transition-colors duration-150 ${
                            isActive
                              ? 'bg-[var(--surface-active)]'
                              : 'hover:bg-[var(--surface-subtle)]/70'
                          }`}
                        >
                          <button
                            type="button"
                            onClick={() => {
                              setSelectedDemo(demo)
                              setRepairRound(0)
                              setVerifyResult(null)
                              setVerifyError(null)
                              clearDemoIdParam()
                              setRightTab('result')
                              setMobilePane('reader')
                            }}
                            className="flex-1 min-w-0 text-left cursor-pointer"
                          >
                            <div className="flex items-center gap-2">
                              <span className="text-[13.5px] font-medium text-[var(--text-primary)] truncate">
                                {demo.title || demo.prompt}
                              </span>
                            </div>
                            <p className="mt-0.5 text-xs text-[var(--text-muted)] line-clamp-1">
                              {demo.prompt}
                            </p>
                            <div className="mt-1.5 flex items-center gap-1.5 flex-wrap">
                              {demo.language && (
                                <Badge variant="neutral">{demo.language}</Badge>
                              )}
                              {ragCount !== undefined && ragCount > 0 && (
                                <Badge variant="sage">RAG · {ragCount} 片段</Badge>
                              )}
                              {demo.createdAt && (
                                <span className="text-[11px] text-[var(--text-muted)]">
                                  {formatRelativeTime(demo.createdAt)}
                                </span>
                              )}
                            </div>
                          </button>

                          <button
                            type="button"
                            onClick={() => setDeleteTarget(demo)}
                            title="删除此记录"
                            aria-label="删除此记录"
                            className="p-1.5 rounded-md text-[var(--text-muted)] opacity-65 group-hover:opacity-100 hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors cursor-pointer shrink-0"
                          >
                            <FiTrash2 className="w-3.5 h-3.5" />
                          </button>
                        </div>
                      )
                    })}
                  </div>

                  {demoTotalPages > 1 && (
                    <div className="flex items-center justify-between pt-2 border-t border-[var(--border-subtle)]">
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={demoPage <= 1}
                        onClick={() => fetchDemos(demoPage - 1)}
                        icon={<FiChevronLeft className="w-3.5 h-3.5" />}
                      >
                        上一页
                      </Button>
                      <span className="text-xs font-mono tabular-nums text-[var(--text-muted)]">
                        {demoPage} / {demoTotalPages}
                      </span>
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={demoPage >= demoTotalPages}
                        onClick={() => fetchDemos(demoPage + 1)}
                      >
                        <span>下一页</span>
                        <FiChevronRight className="w-3.5 h-3.5" />
                      </Button>
                    </div>
                  )}
                </>
              ) : (
                <div className="py-6 text-center text-xs text-[var(--text-muted)]">
                  暂无历史记录，在上方输入需求开始第一次生成。
                </div>
              )}
            </Card>
          )}
        </div>

        {/* ================= 右栏：Claude 风格结果阅读与引用溯源区（桌面端视口固定高度独立滚动） ================= */}
        <Card
          padding="none"
          className={`min-w-0 min-h-[540px] lg:h-[calc(100vh-8.5rem)] lg:max-h-[calc(100vh-8.5rem)] lg:sticky lg:top-0 flex flex-col overflow-hidden ${
            mobilePane === 'composer' ? 'hidden lg:flex' : 'flex'
          }`}
        >
          {/* 阅读区吸顶顶栏：Tab 切换 + 点赞/踩快捷入口 + 状态与快捷动作 */}
          <div className="shrink-0 flex flex-wrap items-center justify-between gap-2 px-5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]/90">
            <div className="flex items-center gap-1">
              <button
                type="button"
                onClick={() => setRightTab('result')}
                className={`relative px-3 py-3 text-sm font-medium transition-colors cursor-pointer ${
                  rightTab === 'result'
                    ? 'text-[var(--text-primary)]'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                }`}
              >
                <span className="inline-flex items-center gap-1.5">
                  <FiCode className="w-3.5 h-3.5" />
                  <span>{sandpackConfig ? '文档视图' : '生成结果'}</span>
                </span>
                {rightTab === 'result' && (
                  <span className="absolute inset-x-2 bottom-0 h-[2px] rounded-full bg-[var(--accent-primary)]" />
                )}
              </button>

              {sandpackConfig && (
                <button
                  type="button"
                  onClick={() => setRightTab('preview')}
                  className={`relative px-3 py-3 text-sm font-medium transition-colors cursor-pointer ${
                    rightTab === 'preview'
                      ? 'text-[var(--text-primary)]'
                      : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                  }`}
                >
                  <span className="inline-flex items-center gap-1.5">
                    <FiPlay className="w-3.5 h-3.5" />
                    <span>实时预览</span>
                  </span>
                  {rightTab === 'preview' && (
                    <span className="absolute inset-x-2 bottom-0 h-[2px] rounded-full bg-[var(--accent-primary)]" />
                  )}
                </button>
              )}

              <button
                type="button"
                onClick={() => setRightTab('sources')}
                className={`relative px-3 py-3 text-sm font-medium transition-colors cursor-pointer ${
                  rightTab === 'sources'
                    ? 'text-[var(--text-primary)]'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                }`}
              >
                <span className="inline-flex items-center gap-1.5">
                  <FiBookOpen className="w-3.5 h-3.5" />
                  <span>引用溯源</span>
                  {activeSources.length > 0 && (
                    <Badge variant="accent" pill>
                      {activeSources.length}
                    </Badge>
                  )}
                </span>
                {rightTab === 'sources' && (
                  <span className="absolute inset-x-2 bottom-0 h-[2px] rounded-full bg-[var(--accent-primary)]" />
                )}
              </button>
            </div>

            <div className="flex items-center gap-2 py-2">
              {isStreaming && !selectedDemo && (
                <>
                  <Badge variant="accent" dot pill>
                    生成中
                  </Badge>
                  <Button
                    variant="ghost"
                    size="sm"
                    onClick={handleStopGeneration}
                    className="text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] hover:text-[var(--accent-danger)]"
                    icon={<FiSquare className="w-3 h-3 fill-current" />}
                  >
                    停止
                  </Button>
                </>
              )}

              {!isStreaming && !selectedDemo && output && (
                <Badge variant="sage" dot pill>
                  已完成
                </Badge>
              )}

              {selectedDemo && (
                <>
                  <Badge variant="slate" pill>
                    历史快照
                  </Badge>
                  <Button
                    variant="ghost"
                    size="sm"
                    onClick={() => {
                      setPrompt(selectedDemo.prompt || '')
                      if (
                        selectedDemo.language &&
                        LANGUAGE_OPTIONS.some((o) => o.value === selectedDemo.language)
                      ) {
                        updateLanguage(selectedDemo.language)
                      }
                      setMobilePane('composer')
                      notify('已将历史需求填入输入框', 'info')
                    }}
                    icon={<FiRotateCcw className="w-3.5 h-3.5" />}
                  >
                    复用需求
                  </Button>
                </>
              )}

              {!isStreaming && verifiableBlock && isAuthenticated && (
                <Button
                  variant="secondary"
                  size="sm"
                  loading={verifying}
                  onClick={() => void handleVerifyCode()}
                  icon={<FiShield className="w-3.5 h-3.5" />}
                >
                  编译校验
                </Button>
              )}

              {displayedMarkdown && (
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={handleCopyMarkdown}
                  icon={
                    copiedOutput ? (
                      <FiCheck className="w-3.5 h-3.5 text-[var(--accent-sage)]" />
                    ) : (
                      <FiCopy className="w-3.5 h-3.5" />
                    )
                  }
                >
                  {copiedOutput ? '已复制' : '复制'}
                </Button>
              )}

              {/* 顶栏常驻点赞/踩快捷入口，长代码块场景无需滚到底部即可随时反馈 */}
              {canShowFeedback && (
                <div className="inline-flex items-center gap-1 pl-1.5 ml-0.5 border-l border-[var(--border-subtle)]">
                  {feedbackSubmitted ? (
                    <Badge variant={feedbackSubmitted === 'up' ? 'sage' : 'amber'} pill>
                      {feedbackSubmitted === 'up' ? '已赞' : '已反馈'}
                    </Badge>
                  ) : (
                    <>
                      <button
                        type="button"
                        disabled={feedbackSubmitting}
                        onClick={() => void handleSubmitThumbsUp()}
                        title="回答有帮助（点赞）"
                        aria-label="点赞这次回答"
                        className="inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--accent-sage)] hover:bg-[var(--accent-sage-soft)] transition-colors cursor-pointer disabled:opacity-50"
                      >
                        <FiThumbsUp className="w-3.5 h-3.5" />
                        <span className="hidden sm:inline">有帮助</span>
                      </button>
                      <button
                        type="button"
                        disabled={feedbackSubmitting}
                        onClick={() => toggleFeedbackPopover('header')}
                        title="回答有偏差（点踩并反馈原因）"
                        aria-label="踩这次回答"
                        className={`inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs font-medium transition-colors cursor-pointer disabled:opacity-50 ${
                          feedbackPopoverOpen && feedbackDrawerAnchor === 'header'
                            ? 'bg-[var(--accent-danger-soft)] text-[var(--accent-danger)]'
                            : 'text-[var(--text-secondary)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)]'
                        }`}
                      >
                        <FiThumbsDown className="w-3.5 h-3.5" />
                        <span className="hidden sm:inline">答偏了</span>
                      </button>
                    </>
                  )}
                </div>
              )}

              {(selectedDemo || (!isStreaming && output)) && (
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={() => {
                    if (selectedDemo) {
                      setSelectedDemo(null)
                      clearDemoIdParam()
                    } else {
                      reset()
                      setOpenSteps({})
                    }
                    setRepairRound(0)
                    setVerifyResult(null)
                    setVerifyError(null)
                    setRightTab('result')
                  }}
                  icon={<FiX className="w-3.5 h-3.5" />}
                >
                  清空
                </Button>
              )}
            </div>
          </div>

          {/* 顶栏触发的点踩反馈抽屉（就地展开，无需滚动） */}
          {canShowFeedback &&
            !feedbackSubmitted &&
            feedbackPopoverOpen &&
            feedbackDrawerAnchor === 'header' && (
              <div className="shrink-0 px-5 py-3 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]">
                {renderFeedbackForm()}
              </div>
            )}

          {/* 编译校验结果诊断条（文档视图与实时预览均可见） */}
          {(verifyError || verifyResult) && (
            <div className="shrink-0 px-5 py-3 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]">
              {verifyError ? (
                <div
                  role="alert"
                  className="flex items-start justify-between gap-3 px-3.5 py-2.5 rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] text-xs text-[var(--accent-danger)]"
                >
                  <div className="flex items-start gap-2 min-w-0">
                    <FiAlertCircle className="w-4 h-4 shrink-0 mt-0.5" />
                    <span className="break-words">编译校验失败：{verifyError}</span>
                  </div>
                  <button
                    type="button"
                    aria-label="关闭校验提示"
                    onClick={() => setVerifyError(null)}
                    className="p-0.5 hover:opacity-75 cursor-pointer shrink-0"
                  >
                    <FiX className="w-3.5 h-3.5" />
                  </button>
                </div>
              ) : verifyResult?.skipped ? (
                <div className="flex items-start justify-between gap-3 px-3.5 py-2.5 rounded-xl border border-[var(--accent-amber-border)] bg-[var(--accent-amber-soft)] text-xs text-[var(--accent-amber)]">
                  <div className="flex items-start gap-2 min-w-0">
                    <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                    <span>
                      已跳过静态校验（{verifyResult.skipReason || '当前环境缺少可用编译器'}）
                    </span>
                  </div>
                  <button
                    type="button"
                    aria-label="关闭校验提示"
                    onClick={() => setVerifyResult(null)}
                    className="p-0.5 hover:opacity-75 cursor-pointer shrink-0"
                  >
                    <FiX className="w-3.5 h-3.5" />
                  </button>
                </div>
              ) : verifyResult?.verified ? (
                <div className="space-y-2 px-3.5 py-2.5 rounded-xl border border-[var(--accent-sage-border)] bg-[var(--accent-sage-soft)] text-xs text-[var(--accent-sage)]">
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2 font-medium">
                      <FiCheckCircle className="w-4 h-4 shrink-0" />
                      <span>
                        编译校验通过
                        {verifyResult.checker ? ` · ${verifyResult.checker}` : ''}
                        {verifyResult.durationMs !== undefined ? ` · ${verifyResult.durationMs}ms` : ''}
                      </span>
                    </div>
                    <button
                      type="button"
                      aria-label="关闭校验提示"
                      onClick={() => setVerifyResult(null)}
                      className="p-0.5 hover:opacity-75 cursor-pointer shrink-0"
                    >
                      <FiX className="w-3.5 h-3.5" />
                    </button>
                  </div>
                  {((verifyResult.warnings?.length || 0) > 0 ||
                    (verifyResult.externalDependencyNotes?.length || 0) > 0) && (
                    <div className="text-[11px] text-[var(--text-secondary)] space-y-0.5">
                      {(verifyResult.externalDependencyNotes || verifyResult.warnings || [])
                        .slice(0, 3)
                        .map((note, idx) => (
                          <div key={idx}>• {note}</div>
                        ))}
                    </div>
                  )}
                </div>
              ) : verifyResult ? (
                <div
                  role="alert"
                  className="rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] p-3.5 space-y-2.5 text-xs"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-1.5 font-semibold text-[var(--accent-danger)]">
                      <FiAlertCircle className="w-4 h-4 shrink-0" />
                      <span>
                        编译校验未通过（{verifyResult.diagnostics?.length || 0} 条错误）
                      </span>
                    </div>
                    <div className="flex items-center gap-2">
                      {repairRound >= MAX_AUTO_REPAIR_ROUNDS ? (
                        <button
                          type="button"
                          disabled
                          className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] text-[var(--text-muted)] text-xs font-medium opacity-75 cursor-not-allowed"
                        >
                          <FiTool className="w-3.5 h-3.5" />
                          <span>已达自动修复 2 轮上限，请手动微调代码</span>
                        </button>
                      ) : (
                        <button
                          type="button"
                          disabled={isStreaming || !verifiableBlock}
                          onClick={() =>
                            void handleAutoRepair({
                              diagnostics: (verifyResult.diagnostics || []).map((d) => ({
                                source: 'verify' as const,
                                message: d.message,
                                file: d.file,
                                line: d.line,
                                column: d.column,
                                code: d.code,
                                severity: d.severity,
                              })),
                              code: verifiableBlock?.code || displayedMarkdown,
                              language:
                                verifiableBlock?.verifyLanguage ||
                                verifyResult.language ||
                                language,
                              nextRound: repairRound + 1,
                            })
                          }
                          className="inline-flex items-center gap-1.5 px-3 py-1 rounded-lg bg-[var(--accent-danger)] text-white text-xs font-medium hover:opacity-90 disabled:opacity-50 cursor-pointer"
                        >
                          <FiTool className="w-3.5 h-3.5" />
                          <span>
                            回传 Agent 自动修复（第 {repairRound + 1}/{MAX_AUTO_REPAIR_ROUNDS} 轮）
                          </span>
                        </button>
                      )}
                      <button
                        type="button"
                        aria-label="关闭校验提示"
                        onClick={() => setVerifyResult(null)}
                        className="p-0.5 text-[var(--accent-danger)] hover:opacity-75 cursor-pointer shrink-0"
                      >
                        <FiX className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  </div>
                  {(verifyResult.diagnostics || []).length > 0 && (
                    <ul className="space-y-1 max-h-32 overflow-y-auto">
                      {verifyResult.diagnostics.slice(0, 6).map((d, idx) => (
                        <li
                          key={`${d.file || ''}-${d.line ?? 0}-${idx}`}
                          className="font-mono text-[11.5px] bg-[var(--surface-card)]/85 border border-[var(--accent-danger-border)]/60 rounded-lg px-2.5 py-1.5 text-[var(--text-primary)] break-words"
                        >
                          {(d.file || d.line !== undefined || d.code) && (
                            <span className="text-[var(--accent-danger)] font-semibold mr-1.5">
                              {[
                                d.file,
                                d.line !== undefined ? `L${d.line}` : '',
                                d.column !== undefined ? `:${d.column}` : '',
                                d.code ? `[${d.code}]` : '',
                              ]
                                .filter(Boolean)
                                .join(' ')}
                            </span>
                          )}
                          <span>{d.message}</span>
                        </li>
                      ))}
                    </ul>
                  )}
                </div>
              ) : null}
            </div>
          )}

          {/* 阅读区正文（min-h-0 保证独立滚动区完整滚到底，底部保留充足留白） */}
          <div className="flex-1 min-h-0 px-6 sm:px-9 pt-6 pb-12 overflow-y-auto">
            {rightTab === 'preview' && sandpackConfig ? (
              <div className="space-y-4">
                {isStreaming ? (
                  <div className="py-16 text-center space-y-2.5">
                    <p className="text-sm font-medium text-[var(--text-primary)]">
                      正在流式生成代码中，完成后即可启动实时预览
                    </p>
                    <p className="text-xs text-[var(--text-muted)]">
                      可先切回「文档视图」查看实时输出进度。
                    </p>
                  </div>
                ) : (
                  <Suspense
                    fallback={
                      <div className="py-16 text-center text-xs text-[var(--text-muted)]">
                        正在按需加载 Sandpack 沙箱预览器…
                      </div>
                    }
                  >
                    <SandpackPreview
                      config={sandpackConfig}
                      repairRound={repairRound}
                      isRepairing={isStreaming}
                      height={480}
                      showEditor
                      onRequestRepair={(payload) => void handleAutoRepair(payload)}
                    />
                  </Suspense>
                )}
              </div>
            ) : rightTab === 'result' ? (
              <div className="max-w-[760px] mx-auto space-y-5">
                {/* 历史记录元信息条 */}
                {selectedDemo && (
                  <div className="pb-4 border-b border-[var(--border-subtle)] space-y-2">
                    <h2 className="font-editorial text-xl font-semibold text-[var(--text-primary)]">
                      {selectedDemo.title || '历史 Demo'}
                    </h2>
                    <div className="flex flex-wrap items-center gap-2 text-xs text-[var(--text-muted)]">
                      {selectedDemo.language && (
                        <Badge variant="neutral">{selectedDemo.language}</Badge>
                      )}
                      {selectedDemo.modelVersion && (
                        <Badge variant="slate">{selectedDemo.modelVersion}</Badge>
                      )}
                      {selectedDemo.tokensUsed !== undefined && selectedDemo.tokensUsed > 0 && (
                        <span className="font-mono tabular-nums">
                          {selectedDemo.tokensUsed} tokens
                        </span>
                      )}
                      {selectedDemo.createdAt && (
                        <span>{formatRelativeTime(selectedDemo.createdAt)}</span>
                      )}
                    </div>
                    {selectedDemo.prompt && (
                      <p className="text-xs text-[var(--text-secondary)] bg-[var(--surface-elevated)] border border-[var(--border-subtle)] rounded-lg px-3 py-2 leading-relaxed">
                        {selectedDemo.prompt}
                      </p>
                    )}
                  </div>
                )}

                {/* 实时命中来源的轻量折叠条（方便边读边核对） */}
                {!selectedDemo && activeSources.length > 0 && (
                  <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-elevated)] overflow-hidden">
                    <button
                      type="button"
                      onClick={() => setSourcesStripOpen((prev) => !prev)}
                      className="w-full flex items-center justify-between gap-2 px-3.5 py-2.5 text-xs hover:bg-[var(--surface-subtle)]/60 transition-colors cursor-pointer"
                    >
                      <span className="inline-flex items-center gap-2 text-[var(--text-secondary)]">
                        {activeSources.some(
                          (s) => s.sourceType === 'wiki' || s.type === 'wiki'
                        ) ? (
                          <FiGitBranch className="w-3.5 h-3.5 text-[var(--accent-amber)]" />
                        ) : (
                          <FiDatabase className="w-3.5 h-3.5 text-[var(--accent-sage)]" />
                        )}
                        <span>
                          已命中 <strong className="font-semibold text-[var(--text-primary)]">{activeSources.length}</strong> 条外部参考来源
                        </span>
                      </span>
                      <span className="inline-flex items-center gap-1 text-[var(--accent-primary)] font-medium">
                        <span>{sourcesStripOpen ? '收起' : '快速预览'}</span>
                        {sourcesStripOpen ? (
                          <FiChevronUp className="w-3.5 h-3.5" />
                        ) : (
                          <FiChevronDown className="w-3.5 h-3.5" />
                        )}
                      </span>
                    </button>

                    {sourcesStripOpen && (
                      <div className="px-3.5 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-card)]/70 space-y-2">
                        {activeSources.map((src, idx) => {
                          const isWiki = src.sourceType === 'wiki' || src.type === 'wiki'
                          const isKnowledgeLink =
                            src.sourceType === 'knowledge_link' || src.type === 'knowledge_link'
                          const safeUrl = sanitizeHttpUrl(src.url)
                          return (
                            <div
                              key={`${src.title}-${idx}`}
                              className="flex items-center justify-between gap-2 text-xs"
                            >
                              <div className="flex items-center gap-2 min-w-0">
                                <Badge
                                  variant={isWiki ? 'amber' : isKnowledgeLink ? 'slate' : 'sage'}
                                >
                                  {isWiki ? 'Wiki' : isKnowledgeLink ? '链接' : 'RAG'}
                                </Badge>
                                <span className="text-[var(--text-primary)] truncate">
                                  {src.title}
                                </span>
                              </div>
                              {isWiki && src.pagePath ? (
                                <Link
                                  to={`/wiki?path=${encodeURIComponent(src.pagePath)}`}
                                  className="text-[var(--accent-primary)] hover:underline shrink-0"
                                >
                                  跳转 →
                                </Link>
                              ) : safeUrl ? (
                                <a
                                  href={safeUrl}
                                  target="_blank"
                                  rel="noopener noreferrer"
                                  className="inline-flex items-center gap-1 text-[var(--accent-primary)] hover:underline shrink-0"
                                >
                                  <span>外链</span>
                                  <FiExternalLink className="w-3 h-3" />
                                </a>
                              ) : (
                                <button
                                  type="button"
                                  onClick={() => setRightTab('sources')}
                                  className="text-[var(--text-muted)] hover:text-[var(--accent-primary)] shrink-0 cursor-pointer"
                                >
                                  查看详情
                                </button>
                              )}
                            </div>
                          )
                        })}
                      </div>
                    )}
                  </div>
                )}

                {/* 本次流式生成的告警提示（含模型长度截断 finish_reason=length 告警） */}
                {!selectedDemo && streamWarnings.length > 0 && (
                  <div className="space-y-2">
                    {streamWarnings.map((warn, idx) => (
                      <div
                        key={`warn-${idx}`}
                        className="flex items-start gap-2.5 px-3.5 py-2.5 rounded-xl border border-[var(--accent-amber-border)] bg-[var(--accent-amber-soft)] text-xs text-[var(--accent-amber)] leading-relaxed"
                      >
                        <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                        <span>{warn}</span>
                      </div>
                    ))}
                  </div>
                )}

                {/* 正文渲染（严格走安全 MarkdownView，零手写正则 / 零 XSS） */}
                {displayedMarkdown ? (
                  <div className="space-y-6">
                    <MarkdownView content={displayedMarkdown} />

                    {/* 若模型因长度上限被截断，在正文末尾再给一次醒目提醒 */}
                    {lengthTruncationWarning && !isStreaming && (
                      <div className="flex items-start gap-2.5 px-4 py-3 rounded-xl border border-[var(--accent-amber-border)] bg-[var(--accent-amber-soft)] text-xs text-[var(--accent-amber)] leading-relaxed">
                        <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                        <div className="space-y-1">
                          <div className="font-semibold">末尾内容可能未输出完整</div>
                          <p className="opacity-90">{lengthTruncationWarning}</p>
                        </div>
                      </div>
                    )}

                    {/* 回答质量反馈条（仅登录且存在有效 demoId 时展示） */}
                    {canShowFeedback && (
                      <div className="pt-4 border-t border-[var(--border-subtle)] space-y-3">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="text-xs text-[var(--text-muted)]">
                            {feedbackSubmitted === 'up'
                              ? '已收到你的认可，感谢反馈。'
                              : feedbackSubmitted === 'down'
                                ? '已记录该条反馈，感谢帮助我们持续改进。'
                                : '这次回答对你有帮助吗？'}
                          </span>

                          {!feedbackSubmitted && (
                            <div className="inline-flex items-center gap-1.5">
                              <button
                                type="button"
                                disabled={feedbackSubmitting}
                                onClick={() => void handleSubmitThumbsUp()}
                                className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-lg text-xs font-medium border border-[var(--border-default)] bg-[var(--surface-elevated)] text-[var(--text-secondary)] hover:text-[var(--accent-sage)] hover:border-[var(--accent-sage-border)] hover:bg-[var(--accent-sage-soft)] transition-colors cursor-pointer disabled:opacity-50"
                              >
                                <FiThumbsUp className="w-3.5 h-3.5" />
                                <span>有帮助</span>
                              </button>
                              <button
                                type="button"
                                disabled={feedbackSubmitting}
                                onClick={() => toggleFeedbackPopover('footer')}
                                className={`inline-flex items-center gap-1.5 px-2.5 py-1 rounded-lg text-xs font-medium border transition-colors cursor-pointer disabled:opacity-50 ${
                                  feedbackPopoverOpen && feedbackDrawerAnchor === 'footer'
                                    ? 'border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] text-[var(--accent-danger)]'
                                    : 'border-[var(--border-default)] bg-[var(--surface-elevated)] text-[var(--text-secondary)] hover:text-[var(--accent-danger)] hover:border-[var(--accent-danger-border)] hover:bg-[var(--accent-danger-soft)]'
                                }`}
                              >
                                <FiThumbsDown className="w-3.5 h-3.5" />
                                <span>答偏了</span>
                              </button>
                            </div>
                          )}
                        </div>

                        {feedbackPopoverOpen &&
                          feedbackDrawerAnchor === 'footer' &&
                          !feedbackSubmitted &&
                          renderFeedbackForm()}
                      </div>
                    )}
                  </div>
                ) : isStreaming ? (
                  <div className="py-16 flex flex-col items-center justify-center text-center space-y-3">
                    <span className="relative flex h-3 w-3">
                      <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-[var(--accent-primary)] opacity-55" />
                      <span className="relative inline-flex rounded-full h-3 w-3 bg-[var(--accent-primary)]" />
                    </span>
                    <p className="text-sm font-medium text-[var(--text-primary)]">
                      {reasoningSteps.length > 0
                        ? reasoningSteps[reasoningSteps.length - 1].title
                        : '正在分析需求并准备上下文…'}
                    </p>
                    <p className="text-xs text-[var(--text-muted)] max-w-sm">
                      左侧可随时展开查看推理步骤，或点击「停止生成」中止本次流式输出。
                    </p>
                  </div>
                ) : (
                  <div className="py-12 sm:py-16 text-center space-y-6">
                    <div className="w-12 h-12 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center mx-auto">
                      <FiFileText className="w-5 h-5" />
                    </div>
                    <div className="space-y-1.5">
                      <h2 className="font-editorial text-xl font-medium text-[var(--text-primary)]">
                        在这里阅读生成的代码与讲解
                      </h2>
                      <p className="text-sm text-[var(--text-secondary)] max-w-md mx-auto">
                        在左侧输入需求，或直接选用下方示例快速体验 ReAct 推理与安全 Markdown 排版。
                      </p>
                    </div>
                    <div className="flex flex-wrap justify-center gap-2 pt-1">
                      {QUICK_PROMPTS.map((item) => (
                        <button
                          key={item.label}
                          type="button"
                          onClick={() => {
                            setPrompt(item.prompt)
                            updateLanguage(item.language)
                            setMobilePane('composer')
                          }}
                          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs text-[var(--text-secondary)] bg-[var(--surface-elevated)] border border-[var(--border-default)] hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)] transition-colors cursor-pointer"
                        >
                          <span>{item.label}</span>
                          <FiArrowUpRight className="w-3 h-3" />
                        </button>
                      ))}
                    </div>
                  </div>
                )}

                {/* 路由主动澄清快捷追问胶囊（当 route 事件携带 clarifyOptions 时渲染） */}
                {!selectedDemo && !isStreaming && routeClarifyOptions.length > 0 && (
                  <div className="p-3.5 rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-default)] space-y-2.5">
                    <span className="block text-xs font-medium text-[var(--text-secondary)]">
                      建议补充或追问方向（点击填入需求框）：
                    </span>
                    <div className="flex flex-wrap gap-2">
                      {routeClarifyOptions.map((option) => (
                        <button
                          key={option}
                          type="button"
                          onClick={() => {
                            setPrompt(option)
                            setMobilePane('composer')
                            window.requestAnimationFrame(() => {
                              document.getElementById('demo-prompt-input')?.focus()
                            })
                            notify('已填入追问建议，可补充细节后点击开始生成', 'info')
                          }}
                          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs text-left text-[var(--text-secondary)] bg-[var(--surface-card)] border border-[var(--border-default)] hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)] transition-colors cursor-pointer"
                        >
                          <span>{option}</span>
                          <FiArrowUpRight className="w-3 h-3 shrink-0" />
                        </button>
                      ))}
                    </div>
                  </div>
                )}
              </div>
            ) : (
              /* 引用溯源 Tab */
              <div className="max-w-[760px] mx-auto space-y-4">
                {selectedDemo ? (
                  <div className="py-12 text-center space-y-3">
                    <p className="text-sm text-[var(--text-secondary)]">
                      正在查看历史 Demo 快照，历史记录暂未持久化逐条引用片段。
                    </p>
                    {sources.length > 0 && (
                      <Button
                        variant="secondary"
                        size="sm"
                        onClick={() => setSelectedDemo(null)}
                      >
                        返回查看本次生成的 {sources.length} 条引用
                      </Button>
                    )}
                  </div>
                ) : activeSources.length > 0 ? (
                  <>
                    <div className="flex items-center justify-between gap-2">
                      <p className="text-xs text-[var(--text-secondary)]">
                        本次生成共召回 <strong className="font-semibold text-[var(--text-primary)]">{activeSources.length}</strong> 条上下文参考（按相关度排序）
                      </p>
                    </div>
                    <div className="space-y-3">
                      {activeSources.map((src, idx) => (
                        <SourceCard key={`${src.title}-${idx}`} item={src} index={idx} />
                      ))}
                    </div>
                  </>
                ) : (
                  <div className="py-16 text-center space-y-2.5">
                    <div className="w-11 h-11 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--text-muted)] inline-flex items-center justify-center mx-auto">
                      <FiBookOpen className="w-5 h-5" />
                    </div>
                    <p className="text-sm font-medium text-[var(--text-primary)]">
                      暂无引用溯源
                    </p>
                    <p className="text-xs text-[var(--text-muted)] max-w-sm mx-auto leading-relaxed">
                      在左侧开启「知识库 RAG」或「Wiki 图谱」检索并生成后，命中的知识片段与 Wiki 页面将集中呈现在这里。
                    </p>
                  </div>
                )}
              </div>
            )}
          </div>
        </Card>
      </div>

      {/* 删除历史 Demo 确认弹窗 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="删除这条 Demo 记录？"
        description={
          deleteTarget
            ? `确定删除「${deleteTarget.title || truncateText(deleteTarget.prompt, 40)}」吗？删除后将无法恢复。`
            : undefined
        }
        confirmText="确认删除"
        cancelText="取消"
        variant="danger"
        loading={deleting}
        onConfirm={handleConfirmDelete}
        onCancel={() => {
          if (!deleting) setDeleteTarget(null)
        }}
      />
    </div>
  )
}
