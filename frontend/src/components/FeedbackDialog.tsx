import { useState, useEffect } from 'react'
import type { FormEvent } from 'react'
import { createPortal } from 'react-dom'
import { FiMessageSquare, FiX } from 'react-icons/fi'
import { telemetryApi } from '@/api/telemetry'
import { useNotify } from '@/stores/notify'
import { Button } from '@/components/ui/Button'

const FEEDBACK_TYPES = [
  { value: 'FEATURE', label: '功能建议' },
  { value: 'EXPERIENCE', label: '体验问题' },
  { value: 'INACCURATE', label: '结果不准确' },
  { value: 'OTHER', label: '其他' },
]

/**
 * 全局用户反馈入口（温暖纸感弹窗）
 */
export function FeedbackDialog() {
  const { notify } = useNotify()
  const [open, setOpen] = useState(false)
  const [feedbackType, setFeedbackType] = useState(FEEDBACK_TYPES[0].value)
  const [content, setContent] = useState('')
  const [contact, setContact] = useState('')
  const [submitting, setSubmitting] = useState(false)

  useEffect(() => {
    if (!open) return
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !submitting) setOpen(false)
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [open, submitting])

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    if (!content.trim()) {
      notify('请填写反馈内容', 'warning')
      return
    }

    setSubmitting(true)
    try {
      await telemetryApi.submitFeedback({
        feedbackType,
        content: content.trim(),
        contact: contact.trim() || undefined,
        page: window.location.pathname,
      })
      notify('感谢反馈，我们会认真查看', 'success')
      setContent('')
      setContact('')
      setOpen(false)
    } catch (error) {
      notify(error instanceof Error ? error.message : '反馈提交失败，请稍后重试', 'error')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <>
      <button
        type="button"
        onClick={() => setOpen(true)}
        title="提交意见反馈"
        className="inline-flex items-center gap-1.5 px-2 py-1.5 rounded-lg text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
      >
        <FiMessageSquare className="w-[15px] h-[15px]" strokeWidth={1.75} />
        <span className="hidden sm:inline">反馈</span>
      </button>

      {open &&
        createPortal(
          <div
            className="fixed inset-0 z-[200] overflow-y-auto bg-black/35 dark:bg-black/55 backdrop-blur-[2px] animate-editorial-in"
            role="presentation"
            onMouseDown={() => {
              if (!submitting) setOpen(false)
            }}
          >
            <div className="flex min-h-full items-center justify-center p-4 sm:p-6">
              <form
                className="w-full max-w-md max-h-[calc(100vh-2rem)] overflow-y-auto rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] p-6 shadow-[var(--shadow-popover)] text-[var(--text-primary)]"
                onSubmit={submit}
                onMouseDown={(event) => event.stopPropagation()}
                role="dialog"
                aria-modal="true"
                aria-labelledby="feedback-title"
              >
                <div className="flex items-center justify-between mb-4">
                  <h2
                    id="feedback-title"
                    className="text-base font-semibold text-[var(--text-primary)]"
                  >
                    提交反馈
                  </h2>
                  <button
                    type="button"
                    onClick={() => setOpen(false)}
                    className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
                    aria-label="关闭反馈窗口"
                  >
                    <FiX className="w-4 h-4" />
                  </button>
                </div>

                <label
                  className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5"
                  htmlFor="feedback-type"
                >
                  反馈类型
                </label>
                <select
                  id="feedback-type"
                  value={feedbackType}
                  onChange={(event) => setFeedbackType(event.target.value)}
                  className="w-full mb-4 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20"
                >
                  {FEEDBACK_TYPES.map((item) => (
                    <option key={item.value} value={item.value}>
                      {item.label}
                    </option>
                  ))}
                </select>

                <label
                  className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5"
                  htmlFor="feedback-content"
                >
                  反馈内容
                </label>
                <textarea
                  id="feedback-content"
                  value={content}
                  onChange={(event) => setContent(event.target.value)}
                  maxLength={5000}
                  rows={5}
                  placeholder="告诉我们你的想法或遇到的问题..."
                  className="w-full resize-none rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20"
                  required
                />

                <label
                  className="block text-xs font-medium text-[var(--text-secondary)] mt-4 mb-1.5"
                  htmlFor="feedback-contact"
                >
                  联系方式（选填）
                </label>
                <input
                  id="feedback-contact"
                  value={contact}
                  onChange={(event) => setContact(event.target.value)}
                  maxLength={255}
                  placeholder="邮箱或其他联系方式"
                  className="w-full rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20"
                />

                <div className="flex justify-end gap-2.5 mt-6">
                  <Button
                    type="button"
                    variant="secondary"
                    disabled={submitting}
                    onClick={() => setOpen(false)}
                  >
                    取消
                  </Button>
                  <Button type="submit" variant="primary" loading={submitting}>
                    {submitting ? '提交中…' : '提交反馈'}
                  </Button>
                </div>
              </form>
            </div>
          </div>,
          document.body
        )}
    </>
  )
}
