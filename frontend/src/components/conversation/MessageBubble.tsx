import { Suspense, memo, useState, useMemo } from 'react'
import { Link } from 'react-router-dom'
import {
  FiAlertCircle,
  FiAlertTriangle,
  FiCheck,
  FiCheckCircle,
  FiCopy,
  FiCornerDownRight,
  FiCpu,
  FiExternalLink,
  FiPlay,
  FiRefreshCw,
  FiShield,
  FiSquare,
  FiThumbsDown,
  FiThumbsUp,
  FiTool,
  FiX,
} from 'react-icons/fi'
import { demosApi, type CodeVerifyResponse } from '@/api/demos'
import {
  buildEvalFeedbackPayload,
  evalFeedbackApi,
  type EvalFeedbackReasonTag,
} from '@/api/evalFeedback'
import { Badge, Button } from '@/components/ui'
import { MarkdownView } from '@/components/ui/MarkdownView'
import { sanitizeHttpUrl, type SSEChunk } from '@/hooks/useSSE'
import { useNotify } from '@/stores/notify'
import type { DemoSourceItem } from '@/types/api'
import type { DemoMessage } from '@/types/conversation'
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
  buildReasoningStepsFromTrajectory,
} from '@/utils/reasoningSteps'
import { ReActTrace } from './ReActTrace'
import { lazyWithRetry } from '@/utils/lazyWithRetry'

const SandpackPreview = lazyWithRetry(() => import('@/components/demo/SandpackPreview'))

const FEEDBACK_REASON_OPTIONS: Array<{ value: EvalFeedbackReasonTag; label: string }> = [
  { value: 'missed_doc', label: '未命中文档' },
  { value: 'hallucination', label: '回答幻觉' },
  { value: 'code_error', label: '代码报错' },
  { value: 'other', label: '其他' },
]

function formatShortTime(iso?: string): string {
  if (!iso) return ''
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return ''
  return date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
}

function SourcePills({ sources }: { sources: DemoSourceItem[] }) {
  const [expandedIdx, setExpandedIdx] = useState<number | null>(null)
  if (sources.length === 0) return null

  const activeSource = expandedIdx !== null ? sources[expandedIdx] : null

  return (
    <div className="space-y-2 pt-1">
      <div className="flex flex-wrap items-center gap-1.5">
        <span className="text-[11px] font-medium text-[var(--text-muted)] mr-0.5">引用来源</span>
        {sources.map((src, idx) => {
          const isWiki = src.sourceType === 'wiki' || src.type === 'wiki'
          const isLink = src.sourceType === 'knowledge_link' || src.type === 'knowledge_link'
          const safeUrl = sanitizeHttpUrl(src.url)

          if (isWiki && src.pagePath) {
            return (
              <Link
                key={`${src.title}-${idx}`}
                to={`/wiki?path=${encodeURIComponent(src.pagePath)}`}
                className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] bg-[var(--accent-amber-soft)] text-[var(--accent-amber)] border border-[var(--accent-amber-border)] hover:opacity-85 transition-opacity max-w-[220px]"
              >
                <span className="truncate">{src.title}</span>
                <FiExternalLink className="w-2.5 h-2.5 shrink-0" />
              </Link>
            )
          }

          if (isLink && safeUrl) {
            return (
              <a
                key={`${src.title}-${idx}`}
                href={safeUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] bg-[var(--accent-slate-soft)] text-[var(--accent-slate)] border border-[var(--accent-slate-border)] hover:opacity-85 transition-opacity max-w-[220px]"
              >
                <span className="truncate">{src.title}</span>
                <FiExternalLink className="w-2.5 h-2.5 shrink-0" />
              </a>
            )
          }

          const isSelected = expandedIdx === idx
          return (
            <button
              key={`${src.title}-${idx}`}
              type="button"
              onClick={() => setExpandedIdx((prev) => (prev === idx ? null : idx))}
              className={`inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] border transition-colors max-w-[220px] cursor-pointer ${
                isSelected
                  ? 'bg-[var(--accent-sage-soft)] text-[var(--accent-sage)] border-[var(--accent-sage)] font-medium'
                  : 'bg-[var(--accent-sage-soft)] text-[var(--accent-sage)] border-[var(--accent-sage-border)] hover:opacity-85'
              }`}
            >
              <span className="truncate">{src.title}</span>
            </button>
          )
        })}
      </div>

      {activeSource && (
        <div className="p-3 rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] text-xs space-y-1.5 animate-editorial-in">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="font-medium text-[var(--text-primary)] truncate">
              {activeSource.title}
            </span>
            <div className="flex flex-wrap items-center gap-1.5">
              {typeof activeSource.rerankScore === 'number' && Number.isFinite(activeSource.rerankScore) && (
                <span className="px-1.5 py-0.5 rounded bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] font-mono text-[10.5px] tabular-nums">
                  Rerank {activeSource.rerankScore.toFixed(2)}
                </span>
              )}
              {typeof activeSource.vectorScore === 'number' && Number.isFinite(activeSource.vectorScore) && (
                <span className="px-1.5 py-0.5 rounded bg-[var(--accent-sage-soft)] text-[var(--accent-sage)] font-mono text-[10.5px] tabular-nums">
                  Vector {activeSource.vectorScore.toFixed(2)}
                </span>
              )}
              {typeof activeSource.bm25Score === 'number' && Number.isFinite(activeSource.bm25Score) && (
                <span className="px-1.5 py-0.5 rounded bg-[var(--accent-slate-soft)] text-[var(--accent-slate)] font-mono text-[10.5px] tabular-nums">
                  BM25 {activeSource.bm25Score.toFixed(2)}
                </span>
              )}
              {typeof activeSource.rrfScore === 'number' &&
                Number.isFinite(activeSource.rrfScore) &&
                typeof activeSource.rerankScore !== 'number' && (
                  <span className="px-1.5 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-secondary)] font-mono text-[10.5px] tabular-nums">
                    RRF {activeSource.rrfScore.toFixed(2)}
                  </span>
                )}
              {activeSource.filename && (
                <span className="text-[11px] font-mono text-[var(--text-muted)] truncate">
                  {activeSource.filename}
                </span>
              )}
            </div>
          </div>
          {activeSource.headingPath && (
            <div className="text-[11px] font-mono text-[var(--text-muted)] truncate" title={activeSource.headingPath}>
              {activeSource.headingPath}
            </div>
          )}
          {activeSource.snippet && (
            <p className="text-[var(--text-secondary)] leading-relaxed whitespace-pre-wrap break-words max-h-36 overflow-y-auto">
              {activeSource.snippet}
            </p>
          )}
        </div>
      )}
    </div>
  )
}

export interface MessageBubbleProps {
  message: DemoMessage
  /** 实时流式生成中（新建助手消息或原地重生成目标消息） */
  isStreaming?: boolean
  /** 实时流式文本（覆盖历史 content 用于预览，停止重生成时会自动恢复原 content） */
  liveContent?: string
  liveEvents?: SSEChunk[]
  liveSources?: DemoSourceItem[]
  liveWarnings?: string[]
  lastEventIsText?: boolean
  /** 任意流正在执行时禁用其他消息的重新生成按钮 */
  disableRegenerate?: boolean
  /** 关联默认知识库 ID（提交 eval-feedback 时透传） */
  kbId?: string
  onRegenerate?: (message: DemoMessage) => void
  onRetryInterrupted?: (message: DemoMessage) => void
  onStop?: () => void
  /** 将预览或编译校验报错回传当前多轮会话（硬限 repairRound <= 2） */
  onRequestRepair?: (payload: {
    prompt: string
    repairRound: number
    language: string
  }) => void
}

/**
 * 多轮对话单条消息气泡：
 * - 用户气泡：原始问题 + 温和「已消解追问：...」小徽章
 * - 助手气泡：ReActTrace + MarkdownView + 引用来源胶囊 + 复制/重生成/点赞点踩
 */
export const MessageBubble = memo(function MessageBubble({
  message,
  isStreaming = false,
  liveContent,
  liveEvents,
  liveSources,
  liveWarnings,
  lastEventIsText = false,
  disableRegenerate = false,
  kbId,
  onRegenerate,
  onRetryInterrupted,
  onStop,
  onRequestRepair,
}: MessageBubbleProps) {
  const { notify } = useNotify()
  const [copied, setCopied] = useState(false)
  const [feedbackState, setFeedbackState] = useState<'up' | 'down' | null>(null)
  const [feedbackOpen, setFeedbackOpen] = useState(false)
  const [feedbackReason, setFeedbackReason] = useState<EvalFeedbackReasonTag | ''>('')
  const [feedbackComment, setFeedbackComment] = useState('')
  const [feedbackConsent, setFeedbackConsent] = useState(false)
  const [submittingFeedback, setSubmittingFeedback] = useState(false)
  const [previewOpen, setPreviewOpen] = useState(false)
  const [verifying, setVerifying] = useState(false)
  const [verifyResult, setVerifyResult] = useState<CodeVerifyResponse | null>(null)
  const [verifyError, setVerifyError] = useState<string | null>(null)

  const displayContent = isStreaming ? (liveContent ?? '') : message.content
  const displaySources = isStreaming
    ? (liveSources ?? [])
    : Array.isArray(message.sources)
      ? message.sources
      : []

  const extractedBlocks = useMemo(
    () =>
      message.role === 'assistant' && !isStreaming && displayContent
        ? extractCodeBlocks(displayContent)
        : [],
    [displayContent, isStreaming, message.role]
  )
  const sandpackConfig = useMemo(
    () => buildSandpackConfig(extractedBlocks),
    [extractedBlocks]
  )
  const verifiableBlock = useMemo(
    () => pickPrimaryVerifiableBlock(extractedBlocks),
    [extractedBlocks]
  )
  const currentRepairRound = Math.max(
    0,
    typeof message.metadata?.repairRound === 'number' &&
      Number.isFinite(message.metadata.repairRound)
      ? Math.floor(message.metadata.repairRound)
      : 0
  )

  const reasoningSteps = useMemo(() => {
    if (isStreaming && liveEvents) {
      return buildReasoningSteps(liveEvents)
    }
    return buildReasoningStepsFromTrajectory(message.toolTrajectory, message.routeInfo)
  }, [isStreaming, liveEvents, message.routeInfo, message.toolTrajectory])

  // 用户消息气泡
  if (message.role === 'user') {
    const rewritten = message.rewrittenQuery?.trim()
    const showRewrittenBadge = Boolean(rewritten && rewritten !== message.content.trim())

    return (
      <div className="flex justify-end">
        <div className="max-w-[85%] sm:max-w-[72%] space-y-1.5 items-end flex flex-col">
          <div className="px-4 py-2.5 rounded-2xl rounded-tr-sm bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[14px] text-[var(--text-primary)] leading-relaxed whitespace-pre-wrap break-words shadow-[var(--shadow-card)]">
            {message.content}
          </div>

          {showRewrittenBadge && (
            <div className="inline-flex items-start gap-1.5 px-2.5 py-1 rounded-lg bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[11px] text-[var(--accent-primary)] max-w-full">
              <FiCornerDownRight className="w-3 h-3 shrink-0 mt-0.5" />
              <span className="break-words">已消解追问：{rewritten}</span>
            </div>
          )}

          {message.createdAt && (
            <span className="text-[10.5px] text-[var(--text-muted)] px-1 tabular-nums">
              {formatShortTime(message.createdAt)}
            </span>
          )}
        </div>
      </div>
    )
  }

  // 助手消息气泡
  const demoId =
    typeof message.metadata?.demoId === 'string' && message.metadata.demoId.trim()
      ? message.metadata.demoId.trim()
      : null
  const interruptedError =
    typeof message.metadata?.interruptedError === 'string' &&
    message.metadata.interruptedError.trim()
      ? message.metadata.interruptedError.trim()
      : null
  const isStoppedTemp = Boolean(message.metadata?.stopped)

  const handleVerifyCode = async () => {
    if (!verifiableBlock || verifying || disableRegenerate) return
    setVerifying(true)
    setVerifyError(null)
    try {
      const res = await demosApi.verifyCode({
        code: verifiableBlock.code,
        language: verifiableBlock.verifyLanguage || verifiableBlock.language || 'typescript',
        ...(verifiableBlock.filename ? { filename: verifiableBlock.filename } : {}),
      })
      setVerifyResult(res)
      if (res.skipped) {
        notify(`已跳过静态校验：${res.skipReason || '编译器暂不可用'}`, 'info')
      } else if (res.verified) {
        notify('编译校验通过', 'success')
      } else {
        notify(`编译校验发现 ${res.diagnostics?.length || 0} 条错误`, 'warning')
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : '编译校验请求失败'
      setVerifyError(msg)
      notify(msg, 'error')
    } finally {
      setVerifying(false)
    }
  }

  const handleRequestRepair = (payload: {
    diagnostics: RepairDiagnosticItem[]
    code: string
    language: string
    nextRound: number
  }) => {
    if (currentRepairRound >= MAX_AUTO_REPAIR_ROUNDS || payload.nextRound > MAX_AUTO_REPAIR_ROUNDS) {
      notify(`已达自动修复 ${MAX_AUTO_REPAIR_ROUNDS} 轮上限，请手动微调代码`, 'warning')
      return
    }
    if (!onRequestRepair) return
    const repairPrompt = buildAutoRepairPrompt({
      language: payload.language,
      diagnostics: payload.diagnostics,
      code: payload.code,
      nextRound: payload.nextRound,
    })
    onRequestRepair({
      prompt: repairPrompt,
      repairRound: payload.nextRound,
      language: payload.language,
    })
  }

  const handleCopy = async () => {
    if (!displayContent) return
    try {
      await navigator.clipboard.writeText(displayContent)
      setCopied(true)
      window.setTimeout(() => setCopied(false), 1600)
    } catch {
      notify('无法访问剪贴板', 'warning')
    }
  }

  const handleThumbsUp = async () => {
    if (!demoId || submittingFeedback || feedbackState) return
    setSubmittingFeedback(true)
    try {
      const payload = buildEvalFeedbackPayload({
        demoId,
        rating: 'thumbs_up',
        consentForEval: false,
        kbId,
      })
      await evalFeedbackApi.submitFeedback(payload)
      setFeedbackState('up')
      setFeedbackOpen(false)
      notify('感谢你的认可，反馈已记录', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '提交反馈失败，请稍后重试', 'error')
    } finally {
      setSubmittingFeedback(false)
    }
  }

  const handleThumbsDown = async () => {
    if (!demoId || submittingFeedback || feedbackState) return
    setSubmittingFeedback(true)
    try {
      const payload = buildEvalFeedbackPayload({
        demoId,
        rating: 'thumbs_down',
        reasonTag: feedbackReason,
        comment: feedbackComment,
        consentForEval: feedbackConsent,
        kbId,
      })
      await evalFeedbackApi.submitFeedback(payload)
      setFeedbackState('down')
      setFeedbackOpen(false)
      notify('反馈已提交，我们会持续改进回答质量', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '提交反馈失败，请稍后重试', 'error')
    } finally {
      setSubmittingFeedback(false)
    }
  }

  return (
    <div className="flex items-start gap-3">
      {/* 助手徽标 */}
      <span
        className="w-7 h-7 rounded-lg bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] inline-flex items-center justify-center shrink-0 mt-0.5"
        aria-hidden="true"
      >
        <FiCpu className="w-3.5 h-3.5" />
      </span>

      <div className="flex-1 min-w-0 space-y-2.5">
        {/* 可折叠推理轨迹 */}
        {reasoningSteps.length > 0 && (
          <ReActTrace
            steps={reasoningSteps}
            isStreaming={isStreaming}
            lastEventIsText={lastEventIsText}
          />
        )}

        {/* 流式告警提示 */}
        {isStreaming && liveWarnings && liveWarnings.length > 0 && (
          <div className="space-y-1.5">
            {liveWarnings.map((warn, idx) => (
              <div
                key={`warn-${idx}`}
                className="flex items-start gap-2 px-3 py-2 rounded-lg bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)]"
              >
                <FiAlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
                <span>{warn}</span>
              </div>
            ))}
          </div>
        )}

        {/* 正文 Markdown */}
        {displayContent ? (
          <div className="rounded-2xl rounded-tl-sm bg-[var(--surface-card)] border border-[var(--border-default)] px-5 py-4 shadow-[var(--shadow-card)]">
            <MarkdownView content={displayContent} />
            {isStreaming && (
              <span
                className="inline-block w-2 h-4 ml-1 align-text-bottom rounded-[2px] bg-[var(--accent-primary)]/75 animate-pulse"
                aria-hidden="true"
              />
            )}
          </div>
        ) : isStreaming ? (
          <div className="inline-flex items-center gap-2.5 px-4 py-3 rounded-2xl rounded-tl-sm bg-[var(--surface-card)] border border-[var(--border-default)] text-xs text-[var(--text-secondary)]">
            <span className="w-2 h-2 rounded-full bg-[var(--accent-primary)] animate-pulse" />
            <span>
              {reasoningSteps.length > 0
                ? reasoningSteps[reasoningSteps.length - 1].title
                : '正在思考并准备上下文…'}
            </span>
          </div>
        ) : null}

        {/* 中途异常/超时中断提示条（保留已输出的半成品正文，避免无声丢失） */}
        {!isStreaming && interruptedError && (
          <div
            role="alert"
            className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] text-xs text-[var(--accent-danger)]"
          >
            <div className="flex items-start gap-2 min-w-0 flex-1">
              <FiAlertCircle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span className="break-words">生成中断（未落库）：{interruptedError}</span>
            </div>
            {onRetryInterrupted && (
              <button
                type="button"
                disabled={disableRegenerate}
                onClick={() => onRetryInterrupted(message)}
                className="inline-flex items-center gap-1 px-2.5 py-1 rounded-lg bg-[var(--accent-danger)] text-white text-[11px] font-medium hover:opacity-90 disabled:opacity-45 disabled:cursor-not-allowed transition-opacity cursor-pointer shrink-0"
              >
                <FiRefreshCw className="w-3 h-3" />
                <span>重试</span>
              </button>
            )}
          </div>
        )}

        {/* 引用来源胶囊卡 */}
        {displaySources.length > 0 && <SourcePills sources={displaySources} />}

        {/* 流式控制条或单条回答操作条 */}
        {isStreaming ? (
          <div className="flex items-center gap-2 pt-0.5">
            <Badge variant="accent" dot pill>
              生成中
            </Badge>
            {onStop && (
              <button
                type="button"
                onClick={onStop}
                className="inline-flex items-center gap-1 px-2.5 py-1 rounded-md text-xs font-medium text-[var(--accent-danger)] border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] hover:opacity-90 transition-opacity cursor-pointer"
              >
                <FiSquare className="w-3 h-3 fill-current" />
                <span>停止生成</span>
              </button>
            )}
          </div>
        ) : (
          <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
            <div className="flex flex-wrap items-center gap-1">
              {displayContent && (
                <button
                  type="button"
                  onClick={() => void handleCopy()}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
                >
                  {copied ? (
                    <>
                      <FiCheck className="w-3.5 h-3.5 text-[var(--accent-sage)]" />
                      <span className="text-[var(--accent-sage)]">已复制</span>
                    </>
                  ) : (
                    <>
                      <FiCopy className="w-3.5 h-3.5" />
                      <span>复制</span>
                    </>
                  )}
                </button>
              )}

              {sandpackConfig && (
                <button
                  type="button"
                  onClick={() => setPreviewOpen((prev) => !prev)}
                  className={`inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs transition-colors cursor-pointer ${
                    previewOpen
                      ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] font-medium'
                      : 'text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)]'
                  }`}
                >
                  <FiPlay className="w-3.5 h-3.5" />
                  <span>{previewOpen ? '收起预览' : '实时预览'}</span>
                </button>
              )}

              {verifiableBlock && (
                <button
                  type="button"
                  disabled={verifying || disableRegenerate}
                  onClick={() => void handleVerifyCode()}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] disabled:opacity-45 disabled:cursor-not-allowed transition-colors cursor-pointer"
                >
                  <FiShield className="w-3.5 h-3.5" />
                  <span>{verifying ? '校验中…' : '编译校验'}</span>
                </button>
              )}

              {onRegenerate && !isStoppedTemp && (
                <button
                  type="button"
                  disabled={disableRegenerate}
                  onClick={() => onRegenerate(message)}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] disabled:opacity-45 disabled:cursor-not-allowed transition-colors cursor-pointer"
                >
                  <FiRefreshCw className="w-3.5 h-3.5" />
                  <span>重新生成</span>
                </button>
              )}

              {demoId && !isStoppedTemp && (
                <>
                  {feedbackState ? (
                    <Badge variant={feedbackState === 'up' ? 'sage' : 'amber'} pill>
                      {feedbackState === 'up' ? '已赞' : '已反馈'}
                    </Badge>
                  ) : (
                    <>
                      <button
                        type="button"
                        disabled={submittingFeedback}
                        onClick={() => void handleThumbsUp()}
                        aria-label="点赞这条回答"
                        title="回答有帮助"
                        className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-sage)] hover:bg-[var(--accent-sage-soft)] disabled:opacity-50 transition-colors cursor-pointer"
                      >
                        <FiThumbsUp className="w-3.5 h-3.5" />
                      </button>
                      <button
                        type="button"
                        disabled={submittingFeedback}
                        onClick={() => setFeedbackOpen((prev) => !prev)}
                        aria-label="点踩这条回答"
                        title="回答有偏差"
                        className={`p-1.5 rounded-md transition-colors cursor-pointer disabled:opacity-50 ${
                          feedbackOpen
                            ? 'text-[var(--accent-danger)] bg-[var(--accent-danger-soft)]'
                            : 'text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)]'
                        }`}
                      >
                        <FiThumbsDown className="w-3.5 h-3.5" />
                      </button>
                    </>
                  )}
                </>
              )}

              {isStoppedTemp && !interruptedError && (
                <Badge variant="amber" pill>
                  已停止（未落库）
                </Badge>
              )}
            </div>

            {/* 模型元信息（逐轮 KV 缓存与检索缓存微标仅命中时克制呈现） */}
            <div className="flex flex-wrap items-center gap-2 text-[10.5px] text-[var(--text-muted)] font-mono tabular-nums">
              {message.metadata?.model && <span>{message.metadata.model}</span>}
              {typeof message.metadata?.tokensUsed === 'number' &&
                message.metadata.tokensUsed > 0 && (
                  <span
                    title={
                      typeof message.metadata.promptTokens === 'number' &&
                      message.metadata.promptTokens > 0
                        ? `输入 ${message.metadata.promptTokens.toLocaleString()} · 输出 ${(message.metadata.completionTokens ?? 0).toLocaleString()} · KV缓存 ${(message.metadata.cachedTokens ?? 0).toLocaleString()} tok`
                        : undefined
                    }
                  >
                    {message.metadata.tokensUsed} tok
                  </span>
                )}
              {(() => {
                const prompt =
                  typeof message.metadata?.promptTokens === 'number'
                    ? message.metadata.promptTokens
                    : 0
                const cached =
                  typeof message.metadata?.cachedTokens === 'number'
                    ? message.metadata.cachedTokens
                    : 0
                const estimated = message.metadata?.usageEstimated === true
                if (estimated || prompt <= 0 || cached <= 0) return null
                const pct = Math.min(100, Math.round((cached / prompt) * 100))
                return (
                  <span
                    data-testid="message-kv-cache-rate"
                    title={`本轮输入 ${prompt.toLocaleString()} tok，KV 缓存命中 ${cached.toLocaleString()} tok`}
                    className="text-[var(--accent-sage)]"
                  >
                    KV缓存 {pct}%
                  </span>
                )
              })()}
              {message.metadata?.semanticCacheHit === true ? (
                <span
                  data-testid="message-retrieval-cache-tag"
                  title="本轮知识库检索直接命中 PG 语义缓存"
                  className="text-[var(--accent-slate)]"
                >
                  语义缓存
                </span>
              ) : message.metadata?.embeddingCacheHit === true ? (
                <span
                  data-testid="message-retrieval-cache-tag"
                  title="本轮检索查询向量命中本地/Redis 缓存"
                  className="text-[var(--accent-slate)]"
                >
                  向量缓存
                </span>
              ) : null}
              {message.createdAt && <span>{formatShortTime(message.createdAt)}</span>}
            </div>
          </div>
        )}

        {/* 编译校验内联诊断面板 */}
        {!isStreaming && (verifyError || verifyResult) && (
          <div className="animate-editorial-in">
            {verifyError ? (
              <div
                role="alert"
                className="flex items-start justify-between gap-2 px-3 py-2 rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] text-xs text-[var(--accent-danger)]"
              >
                <div className="flex items-start gap-2 min-w-0">
                  <FiAlertCircle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
                  <span className="break-words">编译校验失败：{verifyError}</span>
                </div>
                <button
                  type="button"
                  aria-label="关闭校验结果"
                  onClick={() => setVerifyError(null)}
                  className="p-0.5 hover:opacity-75 cursor-pointer shrink-0"
                >
                  <FiX className="w-3.5 h-3.5" />
                </button>
              </div>
            ) : verifyResult?.skipped ? (
              <div className="flex items-start justify-between gap-2 px-3 py-2 rounded-xl border border-[var(--accent-amber-border)] bg-[var(--accent-amber-soft)] text-xs text-[var(--accent-amber)]">
                <div className="flex items-start gap-2 min-w-0">
                  <FiAlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
                  <span>已跳过静态校验（{verifyResult.skipReason || '编译器暂不可用'}）</span>
                </div>
                <button
                  type="button"
                  aria-label="关闭校验结果"
                  onClick={() => setVerifyResult(null)}
                  className="p-0.5 hover:opacity-75 cursor-pointer shrink-0"
                >
                  <FiX className="w-3.5 h-3.5" />
                </button>
              </div>
            ) : verifyResult?.verified ? (
              <div className="flex items-center justify-between gap-2 px-3 py-2 rounded-xl border border-[var(--accent-sage-border)] bg-[var(--accent-sage-soft)] text-xs text-[var(--accent-sage)]">
                <div className="flex items-center gap-2 font-medium">
                  <FiCheckCircle className="w-3.5 h-3.5 shrink-0" />
                  <span>
                    编译校验通过
                    {verifyResult.checker ? ` · ${verifyResult.checker}` : ''}
                    {verifyResult.durationMs !== undefined ? ` · ${verifyResult.durationMs}ms` : ''}
                  </span>
                </div>
                <button
                  type="button"
                  aria-label="关闭校验结果"
                  onClick={() => setVerifyResult(null)}
                  className="p-0.5 hover:opacity-75 cursor-pointer shrink-0"
                >
                  <FiX className="w-3.5 h-3.5" />
                </button>
              </div>
            ) : verifyResult ? (
              <div
                role="alert"
                className="rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] p-3 space-y-2 text-xs"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="inline-flex items-center gap-1.5 font-semibold text-[var(--accent-danger)]">
                    <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
                    <span>编译校验未通过（{verifyResult.diagnostics?.length || 0} 条错误）</span>
                  </span>
                  <div className="flex items-center gap-1.5">
                    {currentRepairRound >= MAX_AUTO_REPAIR_ROUNDS ? (
                      <button
                        type="button"
                        disabled
                        className="inline-flex items-center gap-1 px-2 py-1 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] text-[var(--text-muted)] text-[11px] opacity-75 cursor-not-allowed"
                      >
                        <FiTool className="w-3 h-3" />
                        <span>已达自动修复 2 轮上限，请手动微调代码</span>
                      </button>
                    ) : (
                      <button
                        type="button"
                        disabled={disableRegenerate || !onRequestRepair || !verifiableBlock}
                        onClick={() =>
                          handleRequestRepair({
                            diagnostics: (verifyResult.diagnostics || []).map((d) => ({
                              source: 'verify',
                              message: d.message,
                              file: d.file,
                              line: d.line,
                              column: d.column,
                              code: d.code,
                              severity: d.severity,
                            })),
                            code: verifiableBlock?.code || displayContent,
                            language:
                              verifiableBlock?.verifyLanguage ||
                              verifyResult.language ||
                              'typescript',
                            nextRound: currentRepairRound + 1,
                          })
                        }
                        className="inline-flex items-center gap-1 px-2.5 py-1 rounded-lg bg-[var(--accent-danger)] text-white text-[11px] font-medium hover:opacity-90 disabled:opacity-50 cursor-pointer"
                      >
                        <FiTool className="w-3 h-3" />
                        <span>
                          回传 Agent 自动修复（第 {currentRepairRound + 1}/{MAX_AUTO_REPAIR_ROUNDS} 轮）
                        </span>
                      </button>
                    )}
                    <button
                      type="button"
                      aria-label="关闭校验结果"
                      onClick={() => setVerifyResult(null)}
                      className="p-0.5 text-[var(--accent-danger)] hover:opacity-75 cursor-pointer shrink-0"
                    >
                      <FiX className="w-3.5 h-3.5" />
                    </button>
                  </div>
                </div>
                {(verifyResult.diagnostics || []).length > 0 && (
                  <ul className="space-y-1 max-h-28 overflow-y-auto">
                    {verifyResult.diagnostics.slice(0, 5).map((d, idx) => (
                      <li
                        key={`${d.file || ''}-${d.line ?? 0}-${idx}`}
                        className="font-mono text-[11px] bg-[var(--surface-card)]/85 rounded-md px-2 py-1 text-[var(--text-primary)] break-words"
                      >
                        {(d.file || d.line !== undefined) && (
                          <span className="text-[var(--accent-danger)] font-semibold mr-1">
                            {[d.file, d.line !== undefined ? `L${d.line}` : '']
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

        {/* 展开时按需懒加载 Sandpack 实时预览面板 */}
        {!isStreaming && previewOpen && sandpackConfig && (
          <div className="rounded-2xl border border-[var(--border-default)] bg-[var(--surface-elevated)] p-3 animate-editorial-in">
            <Suspense
              fallback={
                <div className="py-10 text-center text-xs text-[var(--text-muted)]">
                  正在按需加载 Sandpack 沙箱预览器…
                </div>
              }
            >
              <SandpackPreview
                config={sandpackConfig}
                repairRound={currentRepairRound}
                isRepairing={disableRegenerate}
                height={360}
                showEditor
                onRequestRepair={onRequestRepair ? handleRequestRepair : undefined}
              />
            </Suspense>
          </div>
        )}

        {/* 点踩展开反馈表单 */}
        {feedbackOpen && !feedbackState && demoId && (
          <div className="p-3 rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] space-y-2.5 animate-editorial-in">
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
            <textarea
              rows={2}
              maxLength={1000}
              value={feedbackComment}
              onChange={(e) => setFeedbackComment(e.target.value)}
              placeholder="补充说明问题（可选，系统提交前会自动脱敏）"
              className="w-full px-3 py-1.5 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] resize-y"
            />
            <label className="flex items-center gap-2 text-xs text-[var(--text-secondary)] cursor-pointer select-none">
              <input
                type="checkbox"
                checked={feedbackConsent}
                onChange={(e) => setFeedbackConsent(e.target.checked)}
                className="w-3.5 h-3.5 rounded border-[var(--border-strong)] accent-[var(--accent-primary)] cursor-pointer"
              />
              <span>匿名脱敏后用于改进系统评测集</span>
            </label>
            <div className="flex items-center justify-end gap-2">
              <Button variant="ghost" size="sm" onClick={() => setFeedbackOpen(false)}>
                取消
              </Button>
              <Button
                variant="primary"
                size="sm"
                loading={submittingFeedback}
                onClick={() => void handleThumbsDown()}
              >
                提交反馈
              </Button>
            </div>
          </div>
        )}
      </div>
    </div>
  )
})
