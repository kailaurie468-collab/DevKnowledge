import { ApiError } from '@/api/client'
import type { AdminPageResponse } from '@/api/admin'
import { Button, type BadgeVariant } from '@/components/ui'

/** 后台区块共用：分页条 / 日期格式化 / 反馈状态展示 / 403 处理 */

export function isAdminForbiddenError(error: unknown): boolean {
  if (error instanceof ApiError && error.status === 403) {
    return true
  }
  const message = error instanceof Error ? error.message : ''
  return /\b403\b/i.test(message) || /forbidden/i.test(message) || message.includes('管理员权限')
}

/** 403 时通知 AdminPage 壳统一弹回首页并避免各子组件重复弹窗；非 403 正常提示错误 */
export function notifyAdminError(
  error: unknown,
  fallback: string,
  notify: (message: string, type?: 'success' | 'error' | 'info' | 'warning') => void
): void {
  if (isAdminForbiddenError(error)) {
    window.dispatchEvent(new CustomEvent('admin-access-denied'))
    return
  }
  const message = error instanceof Error ? error.message : fallback
  notify(message, 'error')
}

export function Pager({
  pageInfo,
  loading,
  onPage,
}: {
  pageInfo: AdminPageResponse<unknown>
  loading: boolean
  onPage: (page: number) => void
}) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)] text-xs">
      <span className="text-[var(--text-secondary)] tabular-nums">
        第 {pageInfo.page} / {pageInfo.totalPages} 页 · 共 {pageInfo.total} 条
      </span>
      <div className="flex items-center gap-2">
        <Button
          variant="secondary"
          size="sm"
          disabled={!pageInfo.hasPrevious || loading}
          onClick={() => onPage(pageInfo.page - 1)}
        >
          上一页
        </Button>
        <Button
          variant="secondary"
          size="sm"
          disabled={!pageInfo.hasNext || loading}
          onClick={() => onPage(pageInfo.page + 1)}
        >
          下一页
        </Button>
      </div>
    </div>
  )
}

export function formatDate(value: string) {
  return new Date(value).toLocaleString('zh-CN')
}

export function feedbackStatusLabel(status: string) {
  if (status === 'NEW') return '新反馈'
  if (status === 'IN_PROGRESS') return '处理中'
  if (status === 'RESOLVED') return '已解决'
  return status
}

export function feedbackStatusVariant(status: string): BadgeVariant {
  if (status === 'NEW') return 'slate'
  if (status === 'IN_PROGRESS') return 'amber'
  if (status === 'RESOLVED') return 'sage'
  return 'neutral'
}
