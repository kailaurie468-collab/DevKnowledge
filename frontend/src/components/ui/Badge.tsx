import type { HTMLAttributes } from 'react'

export type BadgeVariant =
  | 'neutral'
  | 'accent'
  | 'success'
  | 'warning'
  | 'danger'
  | 'info'
  | 'slate'
  | 'sage'
  | 'amber'

export type BadgeSize = 'sm' | 'md'

export interface BadgeProps extends HTMLAttributes<HTMLSpanElement> {
  variant?: BadgeVariant
  size?: BadgeSize
  /** true 为胶囊圆角 rounded-full，默认 6px 方圆角 */
  pill?: boolean
  /** 显示前置语义状态圆点 */
  dot?: boolean
}

const VARIANT_CLASSES: Record<BadgeVariant, string> = {
  neutral:
    'bg-[var(--surface-subtle)] text-[var(--text-secondary)] border-[var(--border-subtle)]',
  accent:
    'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border-[var(--accent-primary-border)]',
  success:
    'bg-[var(--accent-sage-soft)] text-[var(--accent-sage)] border-[var(--accent-sage-border)]',
  sage:
    'bg-[var(--accent-sage-soft)] text-[var(--accent-sage)] border-[var(--accent-sage-border)]',
  warning:
    'bg-[var(--accent-amber-soft)] text-[var(--accent-amber)] border-[var(--accent-amber-border)]',
  amber:
    'bg-[var(--accent-amber-soft)] text-[var(--accent-amber)] border-[var(--accent-amber-border)]',
  danger:
    'bg-[var(--accent-danger-soft)] text-[var(--accent-danger)] border-[var(--accent-danger-border)]',
  info:
    'bg-[var(--accent-slate-soft)] text-[var(--accent-slate)] border-[var(--accent-slate-border)]',
  slate:
    'bg-[var(--accent-slate-soft)] text-[var(--accent-slate)] border-[var(--accent-slate-border)]',
}

const DOT_CLASSES: Record<BadgeVariant, string> = {
  neutral: 'bg-[var(--text-muted)]',
  accent: 'bg-[var(--accent-primary)]',
  success: 'bg-[var(--accent-sage)]',
  sage: 'bg-[var(--accent-sage)]',
  warning: 'bg-[var(--accent-amber)]',
  amber: 'bg-[var(--accent-amber)]',
  danger: 'bg-[var(--accent-danger)]',
  info: 'bg-[var(--accent-slate)]',
  slate: 'bg-[var(--accent-slate)]',
}

const SIZE_CLASSES: Record<BadgeSize, string> = {
  sm: 'px-2 py-0.5 text-[11px] leading-[1.35]',
  md: 'px-2.5 py-0.5 text-xs leading-[1.4]',
}

/**
 * 低饱和语义徽章原语
 */
export function Badge({
  variant = 'neutral',
  size = 'sm',
  pill = false,
  dot = false,
  className = '',
  children,
  ...rest
}: BadgeProps) {
  return (
    <span
      className={[
        'inline-flex items-center gap-1.5 font-medium border tabular-nums whitespace-nowrap',
        pill ? 'rounded-full' : 'rounded-[6px]',
        VARIANT_CLASSES[variant],
        SIZE_CLASSES[size],
        className,
      ]
        .filter(Boolean)
        .join(' ')}
      {...rest}
    >
      {dot && (
        <span
          className={`w-1.5 h-1.5 rounded-full shrink-0 ${DOT_CLASSES[variant]}`}
          aria-hidden="true"
        />
      )}
      {children}
    </span>
  )
}
