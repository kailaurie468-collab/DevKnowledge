import { useEffect, useState } from 'react'
import {
  adminApi,
  type AdminFeedback,
  type AdminPageResponse,
  type FeedbackStatus,
} from '@/api/admin'
import { Badge, Button, Card } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import {
  Pager,
  feedbackStatusLabel,
  feedbackStatusVariant,
  formatDate,
  notifyAdminError,
} from './shared'

const FEEDBACK_STATUS_TABS = [undefined, 'NEW', 'IN_PROGRESS', 'RESOLVED'] as const

/** 后台-反馈：状态筛选 + 流转 + 分页 */
export function AdminFeedbackSection() {
  const { notify } = useNotify()
  const [feedbackPage, setFeedbackPage] = useState<AdminPageResponse<AdminFeedback> | null>(null)
  const [loading, setLoading] = useState(true)
  const [status, setStatus] = useState<FeedbackStatus | undefined>(undefined)
  const [pageNum, setPageNum] = useState(1)
  const [updatingId, setUpdatingId] = useState<string | null>(null)

  useEffect(() => {
    setLoading(true)
    adminApi
      .feedback(pageNum, 20, status)
      .then(setFeedbackPage)
      .catch(error => notifyAdminError(error, '反馈加载失败', notify))
      .finally(() => setLoading(false))
  }, [status, pageNum, notify])

  const handleStatus = (id: string, next: FeedbackStatus) => {
    setUpdatingId(id)
    adminApi
      .updateFeedbackStatus(id, next)
      .then(() => {
        notify('状态已更新', 'success')
        return adminApi.feedback(pageNum, 20, status)
      })
      .then(setFeedbackPage)
      .catch(err => notifyAdminError(err, '状态更新失败', notify))
      .finally(() => setUpdatingId(null))
  }

  const items = feedbackPage?.items || []

  return (
    <Card padding="none" className="overflow-hidden">
      <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
        <div className="flex items-center gap-2">
          <h2 className="text-sm font-semibold text-[var(--text-primary)]">用户反馈</h2>
          {feedbackPage && (
            <Badge variant="neutral" size="sm">
              {feedbackPage.total} 条
            </Badge>
          )}
        </div>

        {/* 克制分段筛选控件 */}
        <div className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
          {FEEDBACK_STATUS_TABS.map(tab => {
            const active = status === tab
            return (
              <button
                key={tab ?? 'all'}
                type="button"
                onClick={() => {
                  setStatus(tab)
                  setPageNum(1)
                }}
                className={[
                  'px-3 py-1 rounded-md text-xs transition-all duration-150 cursor-pointer whitespace-nowrap',
                  active
                    ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                ].join(' ')}
              >
                {tab === undefined ? '全部' : feedbackStatusLabel(tab)}
              </button>
            )
          })}
        </div>
      </div>

      {items.length === 0 && !loading ? (
        <p className="py-10 text-center text-sm text-[var(--text-muted)]">暂无反馈记录</p>
      ) : (
        <div className="divide-y divide-[var(--border-subtle)]">
          {items.map(item => {
            const isUpdating = updatingId === item.id
            return (
              <article key={item.id} className="px-5 py-4 space-y-2.5 text-sm">
                <div className="flex flex-wrap items-center gap-2 text-xs">
                  <Badge variant="neutral" size="sm">
                    {item.feedbackType}
                  </Badge>
                  <Badge variant={feedbackStatusVariant(item.status)} size="sm" dot pill>
                    {feedbackStatusLabel(item.status)}
                  </Badge>
                  <span className="text-[var(--text-muted)] tabular-nums ml-auto">
                    {formatDate(item.createdAt)}
                  </span>
                </div>

                <p className="whitespace-pre-wrap text-[var(--text-primary)] leading-relaxed">
                  {item.content}
                </p>

                {item.contact && (
                  <p className="text-xs text-[var(--text-secondary)]">
                    联系方式：<span className="font-mono">{item.contact}</span>
                  </p>
                )}

                <div className="pt-1 flex flex-wrap items-center gap-2">
                  {item.status === 'NEW' && (
                    <Button
                      variant="secondary"
                      size="sm"
                      disabled={isUpdating}
                      onClick={() => handleStatus(item.id, 'IN_PROGRESS')}
                    >
                      标记处理中
                    </Button>
                  )}
                  {item.status !== 'RESOLVED' && (
                    <Button
                      variant="secondary"
                      size="sm"
                      disabled={isUpdating}
                      className="text-[var(--accent-sage)] border-[var(--accent-sage-border)] hover:bg-[var(--accent-sage-soft)]"
                      onClick={() => handleStatus(item.id, 'RESOLVED')}
                    >
                      标记已解决
                    </Button>
                  )}
                  {item.status !== 'NEW' && (
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={isUpdating}
                      onClick={() => handleStatus(item.id, 'NEW')}
                    >
                      重新打开
                    </Button>
                  )}
                </div>
              </article>
            )
          })}
        </div>
      )}

      {feedbackPage && feedbackPage.totalPages > 0 && (
        <Pager pageInfo={feedbackPage} loading={loading} onPage={setPageNum} />
      )}
    </Card>
  )
}
