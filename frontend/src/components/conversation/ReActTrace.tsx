import { useState, useMemo } from 'react'
import { FiAlertCircle, FiChevronDown, FiChevronRight, FiCpu } from 'react-icons/fi'
import { Badge, CollapsibleStep } from '@/components/ui'
import type { ReasoningStepItem } from '@/utils/reasoningSteps'

export interface ReActTraceProps {
  steps: ReasoningStepItem[]
  isStreaming?: boolean
  lastEventIsText?: boolean
  /** 历史消息默认折叠；流式阶段自动展开以便实时观察推理进度 */
  defaultExpanded?: boolean
}

function formatTotalDuration(ms: number): string {
  if (ms < 1000) return `${Math.round(ms)}ms`
  return `${(ms / 1000).toFixed(1)}s`
}

/**
 * 多轮对话内嵌可折叠 ReAct 推理轨迹组件（路由决策 + 思考 + 工具调用/结果 + 耗时 + 错误标记）
 */
export function ReActTrace({
  steps,
  isStreaming = false,
  lastEventIsText = false,
  defaultExpanded = false,
}: ReActTraceProps) {
  const [groupOpen, setGroupOpen] = useState(defaultExpanded)
  const [openSteps, setOpenSteps] = useState<Record<string, boolean>>({})

  const hasError = useMemo(() => steps.some((s) => Boolean(s.isError)), [steps])
  const totalDurationMs = useMemo(() => {
    const sum = steps.reduce((acc, s) => acc + (s.durationMs ?? 0), 0)
    return sum > 0 ? sum : undefined
  }, [steps])

  if (steps.length === 0) return null

  const isExpanded = isStreaming ? true : groupOpen
  const allStepsOpen = steps.every((s) => Boolean(openSteps[s.id]))

  const handleToggleAll = () => {
    if (allStepsOpen) {
      setOpenSteps({})
    } else {
      const next: Record<string, boolean> = {}
      steps.forEach((s) => {
        next[s.id] = true
      })
      setOpenSteps(next)
    }
  }

  return (
    <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-elevated)]/80 overflow-hidden">
      <div className="flex items-center justify-between gap-2 px-3 py-2">
        <button
          type="button"
          onClick={() => setGroupOpen((prev) => !prev)}
          disabled={isStreaming}
          aria-expanded={isExpanded}
          className={`flex items-center gap-2 min-w-0 text-left text-xs ${
            isStreaming ? 'cursor-default' : 'cursor-pointer hover:text-[var(--text-primary)]'
          } text-[var(--text-secondary)] transition-colors`}
        >
          {isExpanded ? (
            <FiChevronDown className="w-3.5 h-3.5 shrink-0 text-[var(--text-muted)]" />
          ) : (
            <FiChevronRight className="w-3.5 h-3.5 shrink-0 text-[var(--text-muted)]" />
          )}
          <FiCpu className="w-3.5 h-3.5 shrink-0 text-[var(--accent-primary)]" />
          <span className="font-medium truncate">
            {isStreaming && !lastEventIsText
              ? `正在推理（${steps.length} 步）`
              : `推理轨迹（${steps.length} 步）`}
          </span>
          {hasError && (
            <Badge variant="danger" pill>
              <FiAlertCircle className="w-3 h-3" />
              <span>含异常</span>
            </Badge>
          )}
          {totalDurationMs !== undefined && (
            <span className="font-mono text-[11px] tabular-nums text-[var(--text-muted)] shrink-0">
              {formatTotalDuration(totalDurationMs)}
            </span>
          )}
        </button>

        {isExpanded && steps.length > 1 && (
          <button
            type="button"
            onClick={handleToggleAll}
            className="text-[11px] text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors cursor-pointer shrink-0"
          >
            {allStepsOpen ? '全部收起' : '全部展开'}
          </button>
        )}
      </div>

      {isExpanded && (
        <div className="px-2.5 pb-2.5 pt-0.5 space-y-1.5 border-t border-[var(--border-subtle)]/70">
          {steps.map((step, idx) => {
            const isRunning = isStreaming && !lastEventIsText && idx === steps.length - 1
            const stepStatus = step.isError ? 'error' : isRunning ? 'running' : 'done'

            return (
              <CollapsibleStep
                key={step.id}
                type={step.type}
                title={step.title}
                summary={step.summary}
                durationMs={step.durationMs}
                status={stepStatus}
                open={Boolean(openSteps[step.id])}
                onOpenChange={(nextOpen) =>
                  setOpenSteps((prev) => ({ ...prev, [step.id]: nextOpen }))
                }
              >
                <div className="space-y-2.5">
                  {step.toolCallId && (
                    <div className="text-[11px] font-mono text-[var(--text-muted)]">
                      call_id: {step.toolCallId}
                    </div>
                  )}

                  <div className="whitespace-pre-wrap break-words font-mono text-xs text-[var(--text-secondary)] bg-[var(--surface-code)] rounded-lg p-2.5 border border-[var(--border-subtle)]">
                    {step.detail}
                  </div>

                  {step.toolResult && (
                    <div className="space-y-1">
                      <div className="flex items-center gap-1.5">
                        <span
                          className={`text-[11px] font-medium ${
                            step.isError
                              ? 'text-[var(--accent-danger)]'
                              : 'text-[var(--text-muted)]'
                          }`}
                        >
                          {step.isError ? '工具执行异常' : '工具返回结果'}
                        </span>
                      </div>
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
      )}
    </div>
  )
}
