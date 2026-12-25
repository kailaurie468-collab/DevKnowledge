import type { HTMLAttributes } from 'react'

export type CardPadding = 'none' | 'sm' | 'md' | 'lg'

export interface CardProps extends HTMLAttributes<HTMLDivElement> {
  padding?: CardPadding
  /** 启用温和边框强化与微浮阴影（150ms 过渡，无夸张缩放） */
  hover?: boolean
  /** 使用 --surface-elevated 柔和底色 */
  elevated?: boolean
}

const PADDING_CLASSES: Record<CardPadding, string> = {
  none: '',
  sm: 'p-3.5',
  md: 'p-5',
  lg: 'p-6',
}

/**
 * 统一纸感卡片原语（1px 暖灰描边 + 克制微阴影）
 */
export function Card({
  padding = 'md',
  hover = false,
  elevated = false,
  className = '',
  children,
  ...rest
}: CardProps) {
  return (
    <div
      className={[
        'rounded-xl border border-[var(--border-default)] text-[var(--text-primary)] shadow-[var(--shadow-card)]',
        elevated ? 'bg-[var(--surface-elevated)]' : 'bg-[var(--surface-card)]',
        PADDING_CLASSES[padding],
        hover
          ? 'transition-[border-color,box-shadow,background-color] duration-150 ease-[var(--ease-editorial)] hover:border-[var(--border-strong)] hover:shadow-[var(--shadow-card-hover)]'
          : '',
        className,
      ]
        .filter(Boolean)
        .join(' ')}
      {...rest}
    >
      {children}
    </div>
  )
}
