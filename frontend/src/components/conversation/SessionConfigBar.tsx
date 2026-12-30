import { memo } from 'react'
import { Link } from 'react-router-dom'
import { FiAlertTriangle, FiGitBranch, FiMenu } from 'react-icons/fi'
import { Badge } from '@/components/ui'
import { CustomSelect } from '@/components/effects/CustomSelect'
import type { KnowledgeBase } from '@/types/api'
import type { RetrievalSource } from '@/types/conversation'

export const CAG_MAX_TOKENS = 48000

export const CAG_COST_WARNING_TEXT =
  '全库精读将把整库全文注入前缀，首次冷写消耗较多 Input Tokens，后续复用缓存降本'

const RETRIEVAL_SOURCE_OPTIONS: Array<{ value: RetrievalSource; label: string }> = [
  { value: 'auto', label: '智能分流' },
  { value: 'rag', label: '知识库' },
  { value: 'wiki', label: 'Wiki' },
  { value: 'none', label: '无' },
]

/** 格式化 Token 数量（例如 12400 -> 12.4K tokens） */
export function formatTokenCount(tokens?: number): string {
  if (typeof tokens !== 'number' || Number.isNaN(tokens) || tokens <= 0) {
    return '0 tokens'
  }
  if (tokens < 1000) {
    return `${Math.round(tokens)} tokens`
  }
  return `${(tokens / 1000).toFixed(1)}K tokens`
}

/** 紧凑格式化上下文 Token 数值（例如 4200 -> 4.2K，120000 -> 120K） */
export function formatCompactTokens(tokens?: number): string {
  if (typeof tokens !== 'number' || Number.isNaN(tokens) || tokens <= 0) {
    return '0'
  }
  if (tokens < 1000) {
    return String(Math.round(tokens))
  }
  const k = tokens / 1000
  return k >= 100 ? `${Math.round(k)}K` : `${k.toFixed(1)}K`
}

/** 判定指定知识库是否满足显式全库精读 CAG 条件（0 < totalTokens <= 48000） */
export function getCagAvailability(kb?: KnowledgeBase | null): {
  allowed: boolean
  reason: string
  totalTokens: number
} {
  const totalTokens =
    typeof kb?.totalTokens === 'number' && !Number.isNaN(kb.totalTokens) ? kb.totalTokens : 0
  if (!kb) {
    return {
      allowed: false,
      reason: '请先选择目标知识库',
      totalTokens: 0,
    }
  }
  if (totalTokens === 0) {
    return {
      allowed: false,
      reason: '当前知识库尚无已就绪内容（0 Tokens），暂不支持全库精读',
      totalTokens: 0,
    }
  }
  if (totalTokens > CAG_MAX_TOKENS) {
    return {
      allowed: false,
      reason: '当前知识库体量超过 48K Tokens 上限，请使用混合检索',
      totalTokens,
    }
  }
  return {
    allowed: true,
    reason: `满足 ≤48K Tokens 全库精读条件（当前 ${formatTokenCount(totalTokens)}）`,
    totalTokens,
  }
}

export interface SessionConfigBarProps {
  sessionTitle: string
  retrievalSource: RetrievalSource
  kbId: string
  topK: number
  kbs: KnowledgeBase[]
  cagMode?: boolean
  disabled?: boolean
  onOpenMobileSessions: () => void
  onChangeRetrievalSource: (source: RetrievalSource) => void
  onChangeKbId: (kbId: string) => void
  onChangeTopK: (topK: number) => void
  onChangeCagMode?: (cagMode: boolean) => void
}

/**
 * 右侧主对话区顶部配置条：移动端抽屉入口、会话标题、检索来源、知识库/Wiki、TopK 与显式 CAG 开关
 */
export const SessionConfigBar = memo(function SessionConfigBar({
  sessionTitle,
  retrievalSource,
  kbId,
  topK,
  kbs,
  cagMode = false,
  disabled = false,
  onOpenMobileSessions,
  onChangeRetrievalSource,
  onChangeKbId,
  onChangeTopK,
  onChangeCagMode,
}: SessionConfigBarProps) {
  const showKbSelector = retrievalSource === 'rag' || retrievalSource === 'auto'
  const showWikiInfo = retrievalSource === 'wiki'
  const showKbControls = showKbSelector && Boolean(kbId)
  const showTopK = showKbControls || showWikiInfo
  const showSecondRow = showKbSelector || showWikiInfo || showTopK
  const selectedKb = kbs.find((kb) => kb.id === kbId) || null
  const cagStatus = getCagAvailability(selectedKb)
  const effectiveCagMode = showKbControls && cagStatus.allowed && cagMode

  const kbOptions = [
    ...(retrievalSource === 'auto' ? [{ value: '', label: '不指定默认知识库' }] : []),
    ...kbs.map((kb) => ({
      value: kb.id,
      label: kb.documentCount !== undefined ? `${kb.name} (${kb.documentCount})` : kb.name,
    })),
  ]

  return (
    <div className="shrink-0 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]/95 px-3.5 sm:px-4 py-1.5 space-y-1.5">
      {/* 紧凑单行顶栏：标题 + 检索来源分段器 + 按需内联检索控件（宽屏单行呈现，释放垂直阅读区） */}
      <div className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1.5 min-h-[30px]">
        <div className="flex items-center gap-1.5 min-w-0">
          <button
            type="button"
            onClick={onOpenMobileSessions}
            aria-label="打开会话列表"
            className="lg:hidden p-1 rounded-md text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer shrink-0"
          >
            <FiMenu className="w-4 h-4" />
          </button>
          <h2
            title={sessionTitle || '新对话'}
            className="font-editorial text-[14.5px] font-semibold text-[var(--text-primary)] truncate max-w-[180px] sm:max-w-[240px] xl:max-w-[300px]"
          >
            {sessionTitle || '新对话'}
          </h2>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {/* 检索来源分段控制 */}
          <div
            className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]"
            role="group"
            aria-label="检索来源"
          >
            {RETRIEVAL_SOURCE_OPTIONS.map((opt) => {
              const active = retrievalSource === opt.value
              return (
                <button
                  key={opt.value}
                  type="button"
                  disabled={disabled}
                  onClick={() => onChangeRetrievalSource(opt.value)}
                  className={`px-2 py-0.5 rounded-[5px] text-[11.5px] font-medium transition-colors duration-150 cursor-pointer disabled:opacity-50 ${
                    active
                      ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                      : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                  }`}
                >
                  {opt.label}
                </button>
              )
            })}
          </div>

          {showSecondRow && (
            <span
              className="hidden md:block w-px h-4 bg-[var(--border-subtle)]"
              aria-hidden="true"
            />
          )}

          {showKbSelector && (
            <div className="flex items-center gap-1.5 min-w-0">
              <span className="text-[11px] font-medium text-[var(--text-muted)] shrink-0">
                {retrievalSource === 'auto' ? '默认知识库（可选）' : '知识库'}
              </span>
              <div className="w-[152px] sm:w-[178px]">
                <CustomSelect
                  size="sm"
                  value={kbId}
                  onChange={onChangeKbId}
                  disabled={disabled || kbs.length === 0}
                  placeholder={kbs.length > 0 ? '选择知识库…' : '暂无可用知识库'}
                  options={kbOptions}
                />
              </div>
            </div>
          )}

          {showWikiInfo && (
            <div className="inline-flex items-center gap-1.5 px-2 py-0.5 rounded-md bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[11.5px] text-[var(--text-secondary)]">
              <FiGitBranch className="w-3 h-3 text-[var(--accent-slate)] shrink-0" />
              <span>自动检索全局 Wiki 知识图谱</span>
              <Link
                to="/wiki"
                className="text-[var(--accent-primary)] hover:underline font-medium shrink-0"
              >
                查看 Wiki
              </Link>
            </div>
          )}

          {showTopK && (
            <div className="flex items-center gap-1.5">
              <span className="text-[11px] font-medium text-[var(--text-muted)] shrink-0">
                TopK
              </span>
              <input
                type="range"
                min={1}
                max={10}
                value={topK}
                disabled={disabled || effectiveCagMode}
                onChange={(e) => onChangeTopK(Number(e.target.value))}
                aria-label="TopK 召回数量"
                className="w-16 h-1 rounded-lg cursor-pointer accent-[var(--accent-primary)] disabled:opacity-45"
              />
              <Badge variant="neutral" size="sm" className="min-w-[22px] justify-center">
                {topK}
              </Badge>
            </div>
          )}

          {showKbControls && onChangeCagMode && (
            <div
              title={cagStatus.reason}
              className="inline-flex items-center gap-1.5 pl-2 border-l border-[var(--border-subtle)]"
            >
              <button
                type="button"
                role="switch"
                aria-checked={effectiveCagMode}
                aria-label="全库精读 CAG"
                disabled={disabled || !cagStatus.allowed}
                title={cagStatus.reason}
                onClick={() => onChangeCagMode(!effectiveCagMode)}
                className={`relative inline-flex h-[18px] w-8 shrink-0 rounded-full border transition-colors duration-150 ${
                  effectiveCagMode
                    ? 'bg-[var(--accent-amber)] border-[var(--accent-amber)]'
                    : 'bg-[var(--surface-subtle)] border-[var(--border-default)]'
                } ${
                  disabled || !cagStatus.allowed
                    ? 'opacity-50 cursor-not-allowed'
                    : 'cursor-pointer'
                }`}
              >
                <span
                  className={`pointer-events-none inline-block h-3.5 w-3.5 rounded-full bg-white shadow-sm transform transition-transform duration-150 mt-[1px] ${
                    effectiveCagMode ? 'translate-x-[15px]' : 'translate-x-[1px]'
                  }`}
                />
              </button>
              <span
                className={`text-[11.5px] font-medium whitespace-nowrap ${
                  cagStatus.allowed ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'
                }`}
              >
                全库精读 CAG
              </span>
              <Badge
                variant={
                  cagStatus.allowed
                    ? 'sage'
                    : cagStatus.totalTokens > CAG_MAX_TOKENS
                      ? 'amber'
                      : 'neutral'
                }
                size="sm"
                className="font-mono"
              >
                {formatTokenCount(selectedKb?.totalTokens)}
              </Badge>
            </div>
          )}
        </div>
      </div>

      {/* 显式开启 CAG 时的温暖琥珀色冷写成本预警条 */}
      {effectiveCagMode && (
        <div
          role="alert"
          className="flex items-start gap-2 px-2.5 py-1.5 rounded-lg bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-[11.5px] text-[var(--accent-amber)] leading-snug"
        >
          <FiAlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
          <span>{CAG_COST_WARNING_TEXT}</span>
        </div>
      )}
    </div>
  )
})
