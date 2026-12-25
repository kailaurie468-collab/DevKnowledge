import { useEffect, useState, useCallback } from 'react'
import {
  adminApi,
  type AdminError,
  type AdminPageResponse,
  type AdminRequestTrace,
} from '@/api/admin'
import { Badge, Card, type BadgeVariant } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { ErrorDetailDrawer } from './ErrorDetailDrawer'
import { Pager, formatDate, notifyAdminError } from './shared'

function getOutcomeVariant(outcome: string): BadgeVariant {
  const normalized = outcome.toLowerCase()
  if (normalized.includes('ok') || normalized.includes('success')) return 'sage'
  if (normalized.includes('err') || normalized.includes('fail') || normalized.includes('timeout')) {
    return 'danger'
  }
  return 'slate'
}

/** 后台-请求与错误：traces 分页 + 错误列表（点击开详情抽屉） */
export function AdminTracesSection() {
  const { notify } = useNotify()
  const [tracePage, setTracePage] = useState<AdminPageResponse<AdminRequestTrace> | null>(null)
  const [traceLoading, setTraceLoading] = useState(true)
  const [errors, setErrors] = useState<AdminError[]>([])
  const [selectedError, setSelectedError] = useState<AdminError | null>(null)

  const loadTracePage = useCallback(
    (page: number) => {
      setTraceLoading(true)
      adminApi
        .traces(page, 20)
        .then(setTracePage)
        .catch(error => notifyAdminError(error, '请求记录加载失败', notify))
        .finally(() => setTraceLoading(false))
    },
    [notify]
  )

  useEffect(() => {
    loadTracePage(1)
    adminApi
      .errors()
      .then(setErrors)
      .catch(error => notifyAdminError(error, '错误记录加载失败', notify))
  }, [loadTracePage, notify])

  const traces = tracePage?.items || []

  return (
    <div className="space-y-5">
      {/* 最近请求 */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex items-center justify-between px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <h2 className="text-sm font-semibold text-[var(--text-primary)]">最近请求</h2>
          {tracePage && (
            <Badge variant="neutral" size="sm">
              共 {tracePage.total} 条
            </Badge>
          )}
        </div>

        {traces.length === 0 && !traceLoading ? (
          <p className="py-10 text-center text-sm text-[var(--text-muted)]">暂无请求记录</p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-left text-sm">
              <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
                <tr>
                  <th className="py-2.5 pl-5 pr-4 font-medium">时间</th>
                  <th className="py-2.5 pr-4 font-medium">接口</th>
                  <th className="py-2.5 pr-4 font-medium">状态</th>
                  <th className="py-2.5 pr-4 font-medium">总耗时</th>
                  <th className="py-2.5 pr-5 font-medium">首文本</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[var(--border-subtle)] tabular-nums">
                {traces.map(item => (
                  <tr
                    key={item.requestId}
                    className="hover:bg-[var(--surface-subtle)]/40 transition-colors duration-100"
                  >
                    <td className="whitespace-nowrap py-2.5 pl-5 pr-4 text-xs text-[var(--text-secondary)]">
                      {formatDate(item.createdAt)}
                    </td>
                    <td className="py-2.5 pr-4 font-mono text-xs text-[var(--text-primary)]">
                      <span className="font-semibold text-[var(--accent-slate)] mr-1.5">
                        {item.method}
                      </span>
                      {item.path}
                    </td>
                    <td className="py-2.5 pr-4">
                      <Badge variant={getOutcomeVariant(item.outcome)} size="sm" pill>
                        {item.outcome} ({item.statusCode || '—'})
                      </Badge>
                    </td>
                    <td className="py-2.5 pr-4 font-mono text-xs text-[var(--text-primary)]">
                      {item.totalMs} ms
                    </td>
                    <td className="py-2.5 pr-5 font-mono text-xs text-[var(--text-secondary)]">
                      {item.firstTextMs == null ? '—' : `${item.firstTextMs} ms`}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}

        {tracePage && tracePage.totalPages > 0 && (
          <Pager pageInfo={tracePage} loading={traceLoading} onPage={loadTracePage} />
        )}
      </Card>

      {/* 最近错误 */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex items-center justify-between px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div>
            <h2 className="text-sm font-semibold text-[var(--text-primary)]">最近错误</h2>
            <p className="text-[11px] text-[var(--text-muted)] mt-0.5">
              点击条目查看完整堆栈与关联请求链路
            </p>
          </div>
          <Badge variant={errors.length > 0 ? 'danger' : 'neutral'} size="sm">
            {errors.length} 条
          </Badge>
        </div>

        {errors.length === 0 ? (
          <p className="py-10 text-center text-sm text-[var(--text-muted)]">暂无错误记录</p>
        ) : (
          <div className="divide-y divide-[var(--border-subtle)]">
            {errors.map(item => (
              <article
                key={item.id}
                role="button"
                tabIndex={0}
                onClick={() => setSelectedError(item)}
                onKeyDown={e => {
                  if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault()
                    setSelectedError(item)
                  }
                }}
                className="px-5 py-3.5 text-sm cursor-pointer transition-colors duration-150 hover:bg-[var(--surface-subtle)]/60 focus-visible:outline-none focus-visible:bg-[var(--surface-subtle)]"
              >
                <div className="flex flex-wrap items-center gap-2 text-xs">
                  <Badge variant="danger" size="sm" pill>
                    {item.errorType || 'UnknownError'}
                  </Badge>
                  <Badge variant="neutral" size="sm">
                    {item.source}
                  </Badge>
                  {item.stage && (
                    <Badge variant="slate" size="sm">
                      {item.stage}
                    </Badge>
                  )}
                  <span className="text-[var(--text-muted)] tabular-nums ml-auto">
                    {formatDate(item.createdAt)}
                  </span>
                </div>
                <p className="mt-2 text-[var(--text-primary)] leading-relaxed">
                  {item.errorSummary}
                </p>
                <p className="mt-1 text-xs font-mono text-[var(--text-muted)] truncate">
                  {item.method || ''} {item.path || ''} · requestId: {item.requestId || '—'}
                </p>
              </article>
            ))}
          </div>
        )}
      </Card>

      {selectedError && (
        <ErrorDetailDrawer error={selectedError} onClose={() => setSelectedError(null)} />
      )}
    </div>
  )
}
