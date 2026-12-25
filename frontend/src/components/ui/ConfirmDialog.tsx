import { useEffect, useId, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { FiAlertTriangle, FiX } from 'react-icons/fi'
import { Button } from './Button'

export interface ConfirmDialogProps {
  open: boolean
  title: string
  description?: ReactNode
  confirmText?: string
  cancelText?: string
  variant?: 'danger' | 'primary'
  loading?: boolean
  onConfirm: () => void | Promise<void>
  onCancel: () => void
}

/**
 * 统一模态确认弹窗，替代浏览器原生 confirm()
 */
export function ConfirmDialog({
  open,
  title,
  description,
  confirmText = '确认',
  cancelText = '取消',
  variant = 'danger',
  loading = false,
  onConfirm,
  onCancel,
}: ConfirmDialogProps) {
  const titleId = useId()
  const descId = useId()

  useEffect(() => {
    if (!open) return
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !loading) {
        onCancel()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [open, loading, onCancel])

  if (!open) return null

  return createPortal(
    <div
      className="fixed inset-0 z-[220] flex items-center justify-center p-4 bg-black/35 dark:bg-black/55 backdrop-blur-[2px] animate-editorial-in"
      role="presentation"
      onMouseDown={() => {
        if (!loading) onCancel()
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={description ? descId : undefined}
        onMouseDown={(e) => e.stopPropagation()}
        className="w-full max-w-[420px] rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] p-6 text-[var(--text-primary)]"
      >
        <div className="flex items-start gap-3.5">
          {variant === 'danger' && (
            <div className="w-9 h-9 rounded-lg bg-[var(--accent-danger-soft)] border border-[var(--accent-danger-border)] text-[var(--accent-danger)] flex items-center justify-center shrink-0 mt-0.5">
              <FiAlertTriangle className="w-[18px] h-[18px]" />
            </div>
          )}

          <div className="flex-1 min-w-0">
            <div className="flex items-start justify-between gap-2">
              <h2
                id={titleId}
                className="text-base font-semibold text-[var(--text-primary)] leading-snug"
              >
                {title}
              </h2>
              <button
                type="button"
                disabled={loading}
                onClick={onCancel}
                aria-label="关闭弹窗"
                className="p-1 -mr-1 -mt-1 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 disabled:opacity-50 cursor-pointer"
              >
                <FiX className="w-4 h-4" />
              </button>
            </div>

            {description && (
              <div
                id={descId}
                className="mt-2 text-sm text-[var(--text-secondary)] leading-relaxed"
              >
                {description}
              </div>
            )}
          </div>
        </div>

        <div className="mt-6 flex items-center justify-end gap-2.5">
          <Button variant="secondary" size="md" disabled={loading} onClick={onCancel}>
            {cancelText}
          </Button>
          <Button variant={variant} size="md" loading={loading} onClick={onConfirm}>
            {confirmText}
          </Button>
        </div>
      </div>
    </div>,
    document.body
  )
}
