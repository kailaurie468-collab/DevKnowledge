import { useState, type ReactNode } from 'react'
import {
  FiAlertCircle,
  FiCheckCircle,
  FiChevronRight,
  FiCpu,
  FiDatabase,
  FiTool,
} from 'react-icons/fi'

export type StepType = 'thought' | 'tool_call' | 'tool_result' | 'info'
export type StepStatus = 'running' | 'done' | 'error'

export interface CollapsibleStepProps {
  type?: StepType
  title: string
  /** 折叠态下展示的一行摘要 */
  summary?: string
  status?: StepStatus
  /** 可选耗时（毫秒） */
  durationMs?: number
  /** 非受控默认展开状态 */
  defaultOpen?: boolean
  /** 可选受控展开状态 */
  open?: boolean
  onOpenChange?: (open: boolean) => void
  children?: ReactNode
  className?: string
}

function formatDuration(ms: number): string {
  if (ms < 1000) return `${Math.round(ms)}ms`
  return `${(ms / 1000).toFixed(1)}s`
}

function StepIcon({ type, status }: { type: StepType; status: StepStatus }) {
  if (status === 'running') {
    return (
      <span className="relative flex h-2.5 w-2.5 shrink-0" aria-hidden="true">
        <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-[var(--accent-primary)] opacity-55" />
        <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-[var(--accent-primary)]" />
      </span>
    )
  }

  if (status === 'error') {
    return <FiAlertCircle className="w-3.5 h-3.5 text-[var(--accent-danger)] shrink-0" />
  }

  switch (type) {
    case 'tool_call':
      return <FiTool className="w-3.5 h-3.5 text-[var(--accent-slate)] shrink-0" />
    case 'tool_result':
      return <FiDatabase className="w-3.5 h-3.5 text-[var(--accent-sage)] shrink-0" />
    case 'thought':
      return <FiCpu className="w-3.5 h-3.5 text-[var(--text-muted)] shrink-0" />
    default:
      return <FiCheckCircle className="w-3.5 h-3.5 text-[var(--accent-sage)] shrink-0" />
  }
}

/**
 * 可折叠的 Agent 思考 / 工具调用胶囊卡片（供 DemoPage 推理轨迹使用）
 */
export function CollapsibleStep({
  type = 'thought',
  title,
  summary,
  status = 'done',
  durationMs,
  defaultOpen = false,
  open,
  onOpenChange,
  children,
  className = '',
}: CollapsibleStepProps) {
  const [internalOpen, setInternalOpen] = useState(defaultOpen)
  const isControlled = open !== undefined
  const isOpen = isControlled ? open : internalOpen
  const hasContent = Boolean(children)

  const toggle = () => {
    if (!hasContent) return
    const next = !isOpen
    if (!isControlled) setInternalOpen(next)
    onOpenChange?.(next)
  }

  return (
    <div
      className={[
        'rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-elevated)] overflow-hidden',
        'transition-colors duration-150 ease-[var(--ease-editorial)]',
        isOpen ? 'border-[var(--border-default)]' : 'hover:border-[var(--border-default)]',
        className,
      ]
        .filter(Boolean)
        .join(' ')}
    >
      <button
        type="button"
        onClick={toggle}
        disabled={!hasContent}
        aria-expanded={hasContent ? isOpen : undefined}
        className={[
          'w-full flex items-center gap-2.5 px-3.5 py-2.5 text-left',
          hasContent
            ? 'hover:bg-[var(--surface-subtle)]/60 cursor-pointer'
            : 'cursor-default',
          'transition-colors duration-150',
        ].join(' ')}
      >
        <StepIcon type={type} status={status} />

        <span className="text-[13px] font-medium text-[var(--text-primary)] shrink-0">
          {title}
        </span>

        {summary && !isOpen && (
          <span className="text-xs text-[var(--text-muted)] truncate flex-1 min-w-0">
            {summary}
          </span>
        )}

        {(!summary || isOpen) && <span className="flex-1" />}

        {durationMs !== undefined && (
          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)] shrink-0">
            {formatDuration(durationMs)}
          </span>
        )}

        {hasContent && (
          <FiChevronRight
            className={`w-3.5 h-3.5 text-[var(--text-muted)] shrink-0 transition-transform duration-150 ease-[var(--ease-editorial)] ${
              isOpen ? 'rotate-90' : ''
            }`}
          />
        )}
      </button>

      {hasContent && isOpen && (
        <div className="border-t border-[var(--border-subtle)] bg-[var(--surface-card)]/70 px-3.5 py-3 text-[13px] text-[var(--text-secondary)] leading-relaxed animate-editorial-in">
          {children}
        </div>
      )}
    </div>
  )
}
