import { useState, useEffect, useMemo, useCallback, useRef, type KeyboardEvent } from 'react'
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import {
  FiAlertTriangle,
  FiArrowUpRight,
  FiBookOpen,
  FiCheck,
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
  FiRotateCcw,
  FiSearch,
  FiSend,
  FiSquare,
  FiThumbsDown,
  FiThumbsUp,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import { demosApi } from '@/api/demos'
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
import { useSSE } from '@/hooks/useSSE'
import { useAuthStore } from '@/stores/authStore'
import { useNotify } from '@/stores/notify'
import { CustomSelect } from '@/components/effects/CustomSelect'
import {
  Badge,
  Button,
  Card,
  CollapsibleStep,
  ConfirmDialog,
  MarkdownView,
} from '@/components/ui'
import type { Demo, DemoSourceItem, Framework, KnowledgeBase, Skill } from '@/types/api'

type RetrievalSource = 'none' | 'rag' | 'wiki' | 'auto'
type RightTab = 'result' | 'sources'
type MobilePane = 'composer' | 'reader'

interface DemoLocationState {
  initialPrompt?: string
  skillId?: string
  skillName?: string
}

interface ReasoningStepItem {
  id: string
  type: 'thought' | 'tool_call' | 'tool_result' | 'info'
  title: string
  summary: string
  detail: string
  toolResult?: string
  durationMs?: number
}

const FEEDBACK_REASON_OPTIONS: Array<{ value: EvalFeedbackReasonTag; label: string }> = [
  { value: 'missed_doc', label: '未命中文档' },
  { value: 'hallucination', label: '回答幻觉' },
  { value: 'code_error', label: '代码报错' },
  { value: 'other', label: '其他' },
]

const ROUTE_TIER_LABELS: Record<string, string> = {
  l0_rule: '快速规则层',
  l0: '快速规则层',
  rule: '快速规则层',
  rules: '快速规则层',
  l1_semantic: '语义判断层',
  l1: '语义判断层',
  l2: '语义判断层',
  semantic: '语义判断层',
  vector: '语义判断层',
  l3_llm: '模型判别层',
  l3: '模型判别层',
  llm: '模型判别层',
  fallback: '兜底规则层',
}

const ROUTE_TARGET_LABELS: Record<string, string> = {
  kb_rag: '知识库混合检索',
  wiki_graph: 'Wiki 知识图谱导航',
  exact_search: '精准符号与文档检索',
  agent_demo_tool: 'Agent 工具与 Demo 代码生成',
  direct_llm: '直接轻量回答',
  clarify_or_refuse: '主动澄清或安全拒答',
  // 兼容旧简写别名
  none: '直接轻量回答',
  direct: '直接轻量回答',
  rag: '知识库混合检索',
  kb: '知识库混合检索',
  wiki: 'Wiki 知识图谱导航',
  exact: '精准符号与文档检索',
  search: '精准符号与文档检索',
  demo: 'Agent 工具与 Demo 代码生成',
  hybrid: '知识库与图谱混合检索',
  both: '知识库与图谱混合检索',
  auto: '混合检索',
}

/** 将后端 SSE route 事件解析为友好中文摘要与明细（优先展示 targetLabel，兼容全量标准枚举） */
function parseRouteStep(raw: string, id: string): ReasoningStepItem {
  let tierLabel = ''
  let targetLabel = ''
  let durationMs: number | undefined
  let isGrayZone = false
  const detailLines: string[] = []

  try {
    const parsed: unknown = JSON.parse(raw)
    if (parsed && typeof parsed === 'object') {
      const rec = parsed as Record<string, unknown>
      const rawTier = String(rec.tier ?? rec.layer ?? rec.level ?? rec.stage ?? '')
        .trim()
        .toLowerCase()
      const rawTarget = String(
        rec.target ?? rec.route ?? rec.destination ?? rec.retrievalSource ?? rec.source ?? ''
      )
        .trim()
        .toLowerCase()
      const rawTargetLabel = typeof rec.targetLabel === 'string' ? rec.targetLabel.trim() : ''
      const rawLatency = rec.latencyMs ?? rec.durationMs ?? rec.elapsedMs ?? rec.costMs
      if (typeof rawLatency === 'number' && Number.isFinite(rawLatency) && rawLatency >= 0) {
        durationMs = rawLatency
      }

      isGrayZone = Boolean(rec.grayZone)
      if (rawTier) tierLabel = ROUTE_TIER_LABELS[rawTier] || '自动判断层'
      // 优先使用后端下发的中文 targetLabel，其次按标准枚举映射
      if (rawTargetLabel) {
        targetLabel = rawTargetLabel
      } else if (rawTarget) {
        targetLabel = ROUTE_TARGET_LABELS[rawTarget] || '混合检索'
      }

      if (tierLabel) {
        detailLines.push(`命中层级：${tierLabel}${isGrayZone ? '（灰区复核）' : ''}`)
      }
      if (targetLabel) detailLines.push(`分流目标：${targetLabel}`)
      if (durationMs !== undefined) detailLines.push(`判断耗时：${Math.round(durationMs)} 毫秒`)
      if (typeof rec.confidence === 'number' && Number.isFinite(rec.confidence)) {
        const pct =
          rec.confidence <= 1 ? Math.round(rec.confidence * 100) : Math.round(rec.confidence)
        detailLines.push(`判断把握：${pct}%`)
      }
      if (typeof rec.rewrittenQuery === 'string' && rec.rewrittenQuery.trim()) {
        detailLines.push(`改写查询：${rec.rewrittenQuery.trim()}`)
      }
      if (typeof rec.reason === 'string' && rec.reason.trim()) {
        detailLines.push(`判断说明：${rec.reason.trim()}`)
      }
      if (Array.isArray(rec.clarifyOptions) && rec.clarifyOptions.length > 0) {
        const optionsText = rec.clarifyOptions
          .filter((item): item is string => typeof item === 'string' && Boolean(item.trim()))
          .join(' / ')
        if (optionsText) detailLines.push(`建议澄清：${optionsText}`)
      }
    }
  } catch {
    const trimmed = raw.trim()
    const lower = trimmed.toLowerCase()
    for (const [k, label] of Object.entries(ROUTE_TARGET_LABELS)) {
      if (lower.includes(k)) {
        targetLabel = label
        break
      }
    }
    if (trimmed) detailLines.push(`分流说明：${trimmed}`)
  }

  const summaryParts = [
    tierLabel ? `层级：${tierLabel}${isGrayZone ? '（灰区）' : ''}` : '',
    targetLabel ? `目标：${targetLabel}` : '',
    durationMs !== undefined ? `耗时 ${Math.round(durationMs)}ms` : '',
  ].filter(Boolean)

  return {
    id,
    type: 'info',
    title: '智能分流路由',
    summary: summaryParts.length > 0 ? summaryParts.join(' · ') : '已自动选择检索策略',
    detail:
      detailLines.length > 0
        ? detailLines.join('\n')
        : '系统已完成问题意图判断并分流检索策略。',
    durationMs,
  }
}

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

function truncateText(text: string, maxLen = 84): string {
  const singleLine = text.replace(/\s+/g, ' ').trim()
  if (singleLine.length <= maxLen) return singleLine
  return `${singleLine.slice(0, maxLen)}…`
}

function formatScore(score?: number): string | null {
  if (typeof score !== 'number' || Number.isNaN(score)) return null
  if (score <= 1) return `${Math.round(score * 100)}%`
  return score.toFixed(2)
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

function SourceCard({ item, index }: { item: DemoSourceItem; index: number }) {
  const [expanded, setExpanded] = useState(false)
  const isWiki = item.sourceType === 'wiki' || item.type === 'wiki'
  const scoreText = formatScore(item.score)
  const hasLongSnippet = (item.snippet?.length ?? 0) > 220

  return (
    <Card padding="sm" className="space-y-2.5">
      <div className="flex items-start justify-between gap-2.5">
        <div className="flex items-center gap-2 min-w-0 flex-wrap">
          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)] shrink-0">
            #{index + 1}
          </span>
          <Badge variant={isWiki ? 'amber' : 'sage'}>
            {isWiki ? 'Wiki 图谱' : '知识库 RAG'}
          </Badge>
          {isWiki && item.category && (
            <Badge variant="neutral">{item.category}</Badge>
          )}
          <h4 className="text-sm font-medium text-[var(--text-primary)] truncate">
            {item.title}
          </h4>
        </div>

        <div className="flex items-center gap-2 shrink-0">
          {scoreText && (
            <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)] px-1.5 py-0.5 rounded bg-[var(--surface-subtle)]">
              相关度 {scoreText}
            </span>
          )}
          {isWiki && item.pagePath && (
            <Link
              to={`/wiki?path=${encodeURIComponent(item.pagePath)}`}
              className="inline-flex items-center gap-1 text-xs font-medium text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] hover:underline"
            >
              <span>打开页面</span>
              <FiExternalLink className="w-3 h-3" />
            </Link>
          )}
        </div>
      </div>

      {(item.filename || item.pagePath) && (
        <div className="text-[11px] font-mono text-[var(--text-muted)] truncate">
          {isWiki ? item.pagePath : item.filename}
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
  const { isAuthenticated } = useAuthStore()
  const { notify } = useNotify()
  const navigate = useNavigate()
  const location = useLocation()
  const [searchParams, setSearchParams] = useSearchParams()

  // 表单状态
  const [prompt, setPrompt] = useState('')
  const [language, setLanguage] = useState('typescript')
  const [frameworkId, setFrameworkId] = useState('')
  const [retrievalSource, setRetrievalSource] = useState<RetrievalSource>('none')
  const [selectedKbId, setSelectedKbId] = useState('')
  const [topK, setTopK] = useState(4)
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

  // 最近一次流式生成完成后关联的真实 demoId（供反馈条提交）
  const [latestGeneratedDemoId, setLatestGeneratedDemoId] = useState<string | null>(null)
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

  const consumedQueryRef = useRef<string>('')
  const { isStreaming, output, events, sources, stream, cancel, reset } = useSSE()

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
      return
    }
    fetchDemos(1, '')
    kbApi.getKbs().then((list) => setKbs(list || [])).catch(console.error)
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
    if (consumed) {
      navigate(location.pathname + location.search, { replace: true, state: null })
    }
  }, [location.pathname, location.search, location.state, navigate])

  // 处理 URL 查询参数预填（?prompt=...&skillId=...&retrievalSource=...）
  useEffect(() => {
    const qs = searchParams.toString()
    if (!qs) {
      consumedQueryRef.current = ''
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
    if (
      qpSource === 'none' ||
      qpSource === 'rag' ||
      qpSource === 'wiki' ||
      qpSource === 'auto'
    ) {
      setRetrievalSource(qpSource)
    }
    if (qpLang && LANGUAGE_OPTIONS.some((o) => o.value === qpLang)) {
      setLanguage(qpLang)
    }
  }, [searchParams])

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

  // 将 SSE 路由与推理事件整理为 CollapsibleStep 胶囊列表（自动配对 tool_call 与 tool_result）
  const reasoningSteps = useMemo<ReasoningStepItem[]>(() => {
    const steps: ReasoningStepItem[] = []
    events.forEach((evt, idx) => {
      if (evt.event === 'route' && evt.data.trim()) {
        steps.push(parseRouteStep(evt.data, `route-${idx}`))
      } else if (evt.event === 'thought' && evt.data.trim()) {
        steps.push({
          id: `thought-${idx}`,
          type: 'thought',
          title: '推理思考',
          summary: truncateText(evt.data, 76),
          detail: evt.data,
        })
      } else if (evt.event === 'tool_call') {
        const colonIdx = evt.data.indexOf(':')
        const fnName = colonIdx === -1 ? evt.data.trim() : evt.data.slice(0, colonIdx).trim()
        const rawArgs = colonIdx === -1 ? '' : evt.data.slice(colonIdx + 1).trim()
        steps.push({
          id: `tool-${idx}`,
          type: 'tool_call',
          title: fnName ? `调用工具 · ${fnName}` : '调用工具',
          summary: rawArgs ? truncateText(rawArgs, 72) : '执行检索查询',
          detail: rawArgs || '（无附加参数）',
        })
      } else if (evt.event === 'tool_result' && evt.data.trim()) {
        const prev = steps[steps.length - 1]
        if (prev && prev.type === 'tool_call' && !prev.toolResult) {
          prev.toolResult = evt.data
        } else {
          steps.push({
            id: `result-${idx}`,
            type: 'tool_result',
            title: '工具返回',
            summary: truncateText(evt.data, 76),
            detail: evt.data,
          })
        }
      }
    })
    return steps
  }, [events])

  const lastEventIsText =
    events.length > 0 &&
    (events[events.length - 1].event === 'text' || events[events.length - 1].event === 'message')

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

  // 发起流式生成
  const handleGenerate = async () => {
    if (!prompt.trim() || isStreaming) return
    if (retrievalSource === 'rag' && !selectedKbId) {
      notify('请先选择一个知识库，或切换其他检索方式', 'warning')
      return
    }

    reset()
    setSelectedDemo(null)
    setLatestGeneratedDemoId(null)
    setFeedbackSubmitted(null)
    setFeedbackPopoverOpen(false)
    setFeedbackReason('')
    setFeedbackConsent(false)
    setFeedbackComment('')
    setOpenSteps({})
    setSourcesStripOpen(false)
    setRightTab('result')
    setMobilePane('reader')

    const submittedPrompt = prompt.trim()
    const requestKbId =
      retrievalSource === 'rag' || retrievalSource === 'auto'
        ? selectedKbId || undefined
        : undefined

    try {
      await stream(
        (signal) =>
          demosApi.generate({
            prompt: submittedPrompt,
            language: language || 'typescript',
            frameworkId: frameworkId || undefined,
            kbId: requestKbId,
            topK: requestKbId ? topK : undefined,
            retrievalSource,
            skillId: selectedSkillId || undefined,
          })(signal),
        {
          onChunk: (chunk) => {
            if (chunk.event === 'error' || chunk.data.startsWith('[ERROR]')) {
              notify(chunk.data.replace(/^\[ERROR\]/, '').trim() || '生成出错', 'error')
            } else if (chunk.event === 'warning') {
              notify(chunk.data, 'warning')
            } else if (chunk.event === 'metadata' || chunk.event === 'done') {
              try {
                const parsed = JSON.parse(chunk.data) as { demoId?: string }
                if (typeof parsed?.demoId === 'string' && parsed.demoId.trim()) {
                  setLatestGeneratedDemoId(parsed.demoId.trim())
                }
              } catch {
                // 非 JSON 控制帧（如 [DONE]），忽略即可
              }
            }
          },
          onDone: () => {
            if (isAuthenticated) {
              fetchDemos(1, demoKeyword)
              demosApi
                .getDemos({ page: 1, size: 3 })
                .then((res) => {
                  const matched =
                    (res.records || []).find((d) => (d.prompt || '').trim() === submittedPrompt) ||
                    res.records?.[0]
                  if (matched?.id) {
                    setLatestGeneratedDemoId((prev) => prev || matched.id)
                  }
                })
                .catch(() => {})
            }
          },
        }
      )
    } catch (err) {
      notify(err instanceof Error ? err.message : '生成失败，请检查网络或 AI 配置', 'error')
    }
  }

  // 真正中止 SSE 流并恢复可操作态（后端取消不保存半成品，无需额外拉取历史）
  const handleStopGeneration = () => {
    cancel()
    notify('已停止生成', 'info')
  }

  const handlePromptKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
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

  const activeSources = selectedDemo ? [] : sources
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

            {/* 需求输入区 */}
            <div className="p-4 pb-3">
              <label
                htmlFor="demo-prompt-input"
                className="block text-xs font-medium text-[var(--text-secondary)] mb-2"
              >
                描述你的编码需求
              </label>
              <textarea
                id="demo-prompt-input"
                data-tour="demo-prompt"
                value={prompt}
                onChange={(e) => setPrompt(e.target.value)}
                onKeyDown={handlePromptKeyDown}
                placeholder="例如：用 React 19 + TypeScript 写一个带取消功能的搜索 Hook，包含错误处理与单元测试…"
                rows={4}
                className="w-full px-3.5 py-2.5 rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] text-[14px] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 resize-y min-h-[104px] leading-relaxed transition-all duration-150"
              />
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
                    onChange={setLanguage}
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
                        onClick={() => {
                          setRetrievalSource(source.value)
                          if (source.value !== 'rag' && source.value !== 'auto') {
                            setSelectedKbId('')
                          }
                        }}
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
                      <div>
                        <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                          默认关联知识库（可选）
                        </label>
                        <CustomSelect
                          value={selectedKbId}
                          onChange={setSelectedKbId}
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
                        onChange={setSelectedKbId}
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
                      <div className="flex items-center gap-3 pt-0.5">
                        <span className="text-xs text-[var(--text-secondary)] shrink-0">
                          Top-K 召回
                        </span>
                        <input
                          type="range"
                          min={1}
                          max={10}
                          value={topK}
                          onChange={(e) => setTopK(Number(e.target.value))}
                          className="flex-1 h-1.5 rounded-lg cursor-pointer accent-[var(--accent-primary)]"
                        />
                        <Badge variant="neutral" className="min-w-[40px] justify-center">
                          {topK}
                        </Badge>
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
                      status={isRunning ? 'running' : 'done'}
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
                            <span className="text-[11px] font-medium text-[var(--text-muted)]">
                              工具返回结果
                            </span>
                            <div className="whitespace-pre-wrap break-words text-xs text-[var(--text-secondary)] bg-[var(--surface-elevated)] rounded-lg p-2.5 border border-[var(--border-subtle)] max-h-48 overflow-y-auto">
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
                  <span>生成结果</span>
                </span>
                {rightTab === 'result' && (
                  <span className="absolute inset-x-2 bottom-0 h-[2px] rounded-full bg-[var(--accent-primary)]" />
                )}
              </button>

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
                        setLanguage(selectedDemo.language)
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
                    } else {
                      reset()
                      setOpenSteps({})
                    }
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

          {/* 阅读区正文（min-h-0 保证独立滚动区完整滚到底，底部保留充足留白） */}
          <div className="flex-1 min-h-0 px-6 sm:px-9 pt-6 pb-12 overflow-y-auto">
            {rightTab === 'result' ? (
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
                          return (
                            <div
                              key={`${src.title}-${idx}`}
                              className="flex items-center justify-between gap-2 text-xs"
                            >
                              <div className="flex items-center gap-2 min-w-0">
                                <Badge variant={isWiki ? 'amber' : 'sage'}>
                                  {isWiki ? 'Wiki' : 'RAG'}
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
                            setLanguage(item.language)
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
