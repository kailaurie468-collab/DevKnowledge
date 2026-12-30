import { useEffect, useId, useRef, type FormEvent, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { FiX } from 'react-icons/fi'

export type AdminModalSize = 'sm' | 'md' | 'lg'

export interface AdminModalProps {
  open: boolean
  title: string
  subtitle?: ReactNode
  icon?: ReactNode
  size?: AdminModalSize
  /** 提交中或关键态禁止关闭（禁用遮罩点击、ESC 与关闭按钮） */
  closeDisabled?: boolean
  closeAriaLabel?: string
  onClose: () => void
  /** 传入后自动以 form 包裹可滚动主体与固定底部，保留回车提交体验 */
  onSubmit?: (event: FormEvent<HTMLFormElement>) => void
  noValidate?: boolean
  /** 固定底部左侧说明或摘要（可选） */
  footerStart?: ReactNode
  /** 固定底部右侧操作按钮区 */
  footer?: ReactNode
  bodyClassName?: string
  children: ReactNode
}

const SIZE_CLASSES: Record<AdminModalSize, string> = {
  sm: 'max-w-[440px]',
  md: 'max-w-[520px]',
  lg: 'max-w-[560px]',
}

/** 后台弹窗表单统一控件样式（暖纸墨线风 + 暗色模式高对比焦点环） */
export const ADMIN_INPUT_CLASS =
  'w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] px-3 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 disabled:opacity-50 disabled:cursor-not-allowed transition-colors'

export const ADMIN_SELECT_CLASS =
  'w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] px-3 text-sm text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 disabled:opacity-50 disabled:cursor-not-allowed transition-colors'

export const ADMIN_TEXTAREA_CLASS =
  'w-full rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 disabled:opacity-50 transition-colors resize-y'

/** 引用计数维护 body 滚动锁，兼容嵌套弹窗或快速连续切换 */
let activeScrollLockCount = 0
let savedBodyOverflow = ''

function acquireBodyScrollLock() {
  if (typeof document === 'undefined') return
  if (activeScrollLockCount === 0) {
    savedBodyOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
  }
  activeScrollLockCount += 1
}

function releaseBodyScrollLock() {
  if (typeof document === 'undefined' || activeScrollLockCount === 0) return
  activeScrollLockCount -= 1
  if (activeScrollLockCount === 0) {
    document.body.style.overflow = savedBodyOverflow
  }
}

/**
 * 后台统一模态弹窗容器：
 * - 通过 createPortal 挂载至 document.body，彻底规避外层 CSS transform（如 animate-editorial-in）导致的 fixed 定位裁切；
 * - 固定 Header + max-h-[90vh] 中间独立滚动 Body + 固定 Footer；
 * - 内置 ESC 关闭、遮罩点击关闭与 body 背景滚动锁。
 */
export function AdminModal({
  open,
  title,
  subtitle,
  icon,
  size = 'md',
  closeDisabled = false,
  closeAriaLabel = '关闭弹窗',
  onClose,
  onSubmit,
  noValidate = false,
  footerStart,
  footer,
  bodyClassName = '',
  children,
}: AdminModalProps) {
  const titleId = useId()
  const subtitleId = useId()
  const onCloseRef = useRef(onClose)

  useEffect(() => {
    onCloseRef.current = onClose
  }, [onClose])

  useEffect(() => {
    if (!open) return
    acquireBodyScrollLock()
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !closeDisabled) {
        onCloseRef.current()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => {
      window.removeEventListener('keydown', handleKeyDown)
      releaseBodyScrollLock()
    }
  }, [open, closeDisabled])

  if (!open || typeof document === 'undefined') return null

  const bodyAndFooter = (
    <>
      <div className={['flex-1 min-h-0 overflow-y-auto px-6 py-5', bodyClassName].filter(Boolean).join(' ')}>
        {children}
      </div>
      {(footer || footerStart) && (
        <div
          className={[
            'shrink-0 flex flex-wrap items-center gap-3 px-6 py-3.5 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)]',
            footerStart ? 'justify-between' : 'justify-end',
          ].join(' ')}
        >
          {footerStart && (
            <div className="min-w-0 text-xs text-[var(--text-secondary)]">{footerStart}</div>
          )}
          {footer && <div className="flex items-center justify-end gap-2.5 ml-auto">{footer}</div>}
        </div>
      )}
    </>
  )

  return createPortal(
    <div
      className="fixed inset-0 z-[230] flex items-center justify-center p-4 sm:p-6 bg-black/45 dark:bg-black/65 backdrop-blur-[2px]"
      role="presentation"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget && !closeDisabled) {
          onClose()
        }
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={subtitle ? subtitleId : undefined}
        className={[
          'w-full max-h-[90vh] flex flex-col rounded-2xl',
          'bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-popover)]',
          'text-[var(--text-primary)] overflow-hidden animate-editorial-in',
          SIZE_CLASSES[size],
        ].join(' ')}
      >
        <div className="shrink-0 flex items-start justify-between gap-3 px-6 py-4 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div className="flex items-start gap-3 min-w-0">
            {icon && (
              <div className="w-8 h-8 rounded-lg bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] flex items-center justify-center shrink-0 mt-0.5">
                {icon}
              </div>
            )}
            <div className="min-w-0">
              <h3
                id={titleId}
                className="text-base font-semibold text-[var(--text-primary)] leading-snug"
              >
                {title}
              </h3>
              {subtitle && (
                <div
                  id={subtitleId}
                  className="mt-0.5 text-xs text-[var(--text-secondary)] leading-relaxed"
                >
                  {subtitle}
                </div>
              )}
            </div>
          </div>

          <button
            type="button"
            disabled={closeDisabled}
            onClick={onClose}
            aria-label={closeAriaLabel}
            className="p-1.5 -mr-1 -mt-0.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/30 transition-colors disabled:opacity-50 disabled:cursor-not-allowed cursor-pointer shrink-0"
          >
            <FiX className="w-4 h-4" />
          </button>
        </div>

        {onSubmit ? (
          <form
            onSubmit={onSubmit}
            noValidate={noValidate}
            className="flex flex-col flex-1 min-h-0 overflow-hidden"
          >
            {bodyAndFooter}
          </form>
        ) : (
          bodyAndFooter
        )}
      </div>
    </div>,
    document.body
  )
}
