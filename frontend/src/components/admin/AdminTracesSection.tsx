import { Fragment, useEffect, useState, useCallback } from 'react'
import { FiChevronDown, FiChevronRight, FiSearch } from 'react-icons/fi'
import {
  adminApi,
  type AdminError,
  type AdminPageResponse,
  type AdminRequestTrace,
  type AdminTraceDetail,
  type TraceFilter,
} from '@/api/admin'
import { Badge, Button, Card, type BadgeVariant } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { ErrorDetailDrawer } from './ErrorDetailDrawer'
import { Pager, formatDate, notifyAdminError } from './shared'

const TRACE_FILTER_TABS: Array<{ value: TraceFilter; label: string }> = [
  { value: 'issues', label: '异常与慢请求' },
  { value: 'error', label: '仅异常' },
  { value: 'slow', label: '慢请求 ≥1s' },
  { value: 'ai', label: 'AI 核心接口' },
  { value: 'all', label: '全部' },
]

function getOutcomeVariant(outcome: string, statusCode?: number): BadgeVariant {
  const normalized = outcome.toLowerCase()
  if (normalized.includes('err') || normalized.includes('fail') || (statusCode != null && statusCode >= 500)) {
    return 'danger'
  }
  if (normalized.includes('cancel') || normalized.includes('timeout') || (statusCode != null && statusCode >= 400)) {
    return 'amber'
  }
  if (normalized.includes('ok') || normalized.includes('success')) return 'sage'
  return 'slate'
}

function getSpanTone(status: string): { bar: string; badge: BadgeVariant } {
  const s = status.toUpperCase()
  if (s.includes('ERR') || s.includes('FAIL')) {
    return { bar: 'bg-[var(--accent-danger)]', badge: 'danger' }
  }
  if (s.includes('CANCEL') || s.includes('TIMEOUT')) {
    return { bar: 'bg-[var(--accent-amber)]', badge: 'amber' }
  }
  return { bar: 'bg-[var(--accent-primary)]', badge: 'sage' }
}

function formatDuration(ms: number): string {
  if (ms >= 1000) return `${(ms / 1000).toFixed(ms >= 10000 ? 1 : 2)} s`
  return `${ms} ms`
}

/** 后台-请求与错误：聚焦异常/慢请求与 AI 接口，支持点击行展开 Span 耗时瀑布条 */
export function AdminTracesSection() {
  const { notify } = useNotify()
  const [traceFilter, setTraceFilter] = useState<TraceFilter>('issues')
  const [keywordInput, setKeywordInput] = useState('')
  const [appliedKeyword, setAppliedKeyword] = useState('')
  const [tracePage, setTracePage] = useState<AdminPageResponse<AdminRequestTrace> | null>(null)
  const [traceLoading, setTraceLoading] = useState(true)

  // 点击某条请求行展开关联 Span 瀑布条（按 requestId 缓存，避免重复请求）
  const [expandedTraceId, setExpandedTraceId] = useState<string | null>(null)
  const [spanDetailCache, setSpanDetailCache] = useState<Record<string, AdminTraceDetail>>({})
  const [loadingSpanId, setLoadingSpanId] = useState<string | null>(null)

  const [errors, setErrors] = useState<AdminError[]>([])
  const [selectedError, setSelectedError] = useState<AdminError | null>(null)

  const loadTracePage = useCallback(
    (page: number, filter: TraceFilter = traceFilter, keyword: string = appliedKeyword) => {
      setTraceLoading(true)
      adminApi
        .traces(page, 20, { filter, keyword })
        .then(setTracePage)
        .catch(error => notifyAdminError(error, '请求记录加载失败', notify))
        .finally(() => setTraceLoading(false))
    },
    [appliedKeyword, notify, traceFilter]
  )

  useEffect(() => {
    loadTracePage(1, traceFilter, appliedKeyword)
  }, [appliedKeyword, loadTracePage, traceFilter])

  useEffect(() => {
    adminApi
      .errors()
      .then(setErrors)
      .catch(error => notifyAdminError(error, '错误记录加载失败', notify))
  }, [notify])

  const handleToggleTraceRow = (requestId: string) => {
    if (expandedTraceId === requestId) {
      setExpandedTraceId(null)
      return
    }
    setExpandedTraceId(requestId)
    if (spanDetailCache[requestId]) return

    setLoadingSpanId(requestId)
    adminApi
      .traceDetail(requestId)
      .then(detail => {
        setSpanDetailCache(prev => ({ ...prev, [requestId]: detail }))
      })
      .catch(error => notifyAdminError(error, '加载链路阶段耗时失败', notify))
      .finally(() => {
        setLoadingSpanId(prev => (prev === requestId ? null : prev))
      })
  }

  const handleSearch = () => {
    setAppliedKeyword(keywordInput.trim())
  }

  const traces = tracePage?.items || []

  return (
    <div className="space-y-5">
      {/* 关键请求诊断（默认聚焦异常/慢请求，支持点击展开 Span 瀑布条） */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div className="flex flex-wrap items-center gap-3">
            <div>
              <div className="flex items-center gap-2">
                <h2 className="text-sm font-semibold text-[var(--text-primary)]">请求链路诊断</h2>
                {tracePage && (
                  <Badge variant="neutral" size="sm">
                    {tracePage.total} 条
                  </Badge>
                )}
              </div>
              <p className="text-[11px] text-[var(--text-muted)] mt-0.5">
                默认过滤掉正常快请求；点击任意一行展开分阶段耗时瀑布条（Spans）
              </p>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <div className="inline-flex flex-wrap items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
              {TRACE_FILTER_TABS.map(tab => {
                const active = traceFilter === tab.value
                return (
                  <button
                    key={tab.value}
                    type="button"
                    onClick={() => {
                      setTraceFilter(tab.value)
                      setExpandedTraceId(null)
                    }}
                    className={[
                      'px-2.5 py-1 rounded-md text-xs transition-all duration-150 cursor-pointer whitespace-nowrap',
                      active
                        ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                        : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                    ].join(' ')}
                  >
                    {tab.label}
                  </button>
                )
              })}
            </div>

            <div className="flex items-center gap-1.5">
              <div className="relative">
                <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
                <input
                  type="text"
                  value={keywordInput}
                  onChange={e => setKeywordInput(e.target.value)}
                  onKeyDown={e => {
                    if (e.key === 'Enter') handleSearch()
                  }}
                  placeholder="按路径或 requestId 筛选…"
                  className="pl-7 pr-2.5 py-1 w-44 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
                />
              </div>
              <Button variant="ghost" size="sm" onClick={handleSearch}>
                筛选
              </Button>
            </div>
          </div>
        </div>

        {traces.length === 0 && !traceLoading ? (
          <div className="py-10 px-6 text-center space-y-2">
            <p className="text-sm text-[var(--text-secondary)]">
              {traceFilter === 'issues' && !appliedKeyword
                ? '当前没有异常或超过 1 秒的慢请求'
                : '没有符合筛选条件的请求记录'}
            </p>
            {traceFilter !== 'all' && (
              <Button
                variant="ghost"
                size="sm"
                onClick={() => {
                  setTraceFilter('all')
                  setKeywordInput('')
                  setAppliedKeyword('')
                }}
              >
                查看全部请求
              </Button>
            )}
          </div>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-left text-sm">
              <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
                <tr>
                  <th className="py-2.5 pl-4 pr-2 w-8 font-medium" aria-label="展开" />
                  <th className="py-2.5 pr-4 font-medium">时间</th>
                  <th className="py-2.5 pr-4 font-medium">接口</th>
                  <th className="py-2.5 pr-4 font-medium">状态</th>
                  <th className="py-2.5 pr-4 font-medium">总耗时</th>
                  <th className="py-2.5 pr-5 font-medium">首字延迟</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[var(--border-subtle)] tabular-nums">
                {traces.map(item => {
                  const isExpanded = expandedTraceId === item.requestId
                  const detail = spanDetailCache[item.requestId]
                  const isLoadingSpans = loadingSpanId === item.requestId
                  const isSlow = item.totalMs >= 1000

                  return (
                    <Fragment key={item.requestId}>
                      <tr
                        role="button"
                        tabIndex={0}
                        onClick={() => handleToggleTraceRow(item.requestId)}
                        onKeyDown={e => {
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault()
                            handleToggleTraceRow(item.requestId)
                          }
                        }}
                        className={`cursor-pointer transition-colors duration-100 ${
                          isExpanded
                            ? 'bg-[var(--surface-subtle)]/55'
                            : 'hover:bg-[var(--surface-subtle)]/40'
                        }`}
                      >
                        <td className="py-2.5 pl-4 pr-2 text-[var(--text-muted)]">
                          {isExpanded ? (
                            <FiChevronDown className="w-3.5 h-3.5" />
                          ) : (
                            <FiChevronRight className="w-3.5 h-3.5" />
                          )}
                        </td>
                        <td className="whitespace-nowrap py-2.5 pr-4 text-xs text-[var(--text-secondary)]">
                          {formatDate(item.createdAt)}
                        </td>
                        <td className="py-2.5 pr-4 font-mono text-xs text-[var(--text-primary)]">
                          <span className="font-semibold text-[var(--accent-slate)] mr-1.5">
                            {item.method}
                          </span>
                          {item.path}
                        </td>
                        <td className="py-2.5 pr-4">
                          <Badge
                            variant={getOutcomeVariant(item.outcome, item.statusCode)}
                            size="sm"
                            pill
                          >
                            {item.outcome} ({item.statusCode || '—'})
                          </Badge>
                        </td>
                        <td
                          className={`py-2.5 pr-4 font-mono text-xs ${
                            isSlow
                              ? 'text-[var(--accent-amber)] font-semibold'
                              : 'text-[var(--text-primary)]'
                          }`}
                        >
                          {formatDuration(item.totalMs)}
                        </td>
                        <td className="py-2.5 pr-5 font-mono text-xs text-[var(--text-secondary)]">
                          {item.firstTextMs == null ? '—' : formatDuration(item.firstTextMs)}
                        </td>
                      </tr>

                      {isExpanded && (
                        <tr className="bg-[var(--surface-elevated)]/70">
                          <td colSpan={6} className="px-6 py-4">
                            <div className="space-y-3 text-xs">
                              <div className="flex flex-wrap items-center justify-between gap-2 text-[var(--text-secondary)]">
                                <span className="font-mono">
                                  requestId: <strong className="text-[var(--text-primary)]">{item.requestId}</strong>
                                </span>
                                <div className="flex flex-wrap items-center gap-3 font-mono">
                                  <span>总耗时 {formatDuration(item.totalMs)}</span>
                                  {item.firstEventMs != null && (
                                    <span>首事件 {formatDuration(item.firstEventMs)}</span>
                                  )}
                                  {item.firstTextMs != null && (
                                    <span>首文本 {formatDuration(item.firstTextMs)}</span>
                                  )}
                                </div>
                              </div>

                              {isLoadingSpans ? (
                                <p className="text-[var(--text-muted)] py-2">正在加载分阶段耗时…</p>
                              ) : detail && detail.spans.length > 0 ? (
                                (() => {
                                  const maxBase = Math.max(
                                    1,
                                    item.totalMs,
                                    detail.spans.reduce((m, s) => Math.max(m, s.durationMs), 0)
                                  )
                                  return (
                                    <div className="rounded-xl bg-[var(--surface-card)] border border-[var(--border-default)] p-3.5 space-y-2.5">
                                      <div className="text-[11px] font-medium text-[var(--text-muted)]">
                                        分阶段耗时瀑布条（Spans）
                                      </div>
                                      <ul className="space-y-2">
                                        {detail.spans.map((span, idx) => {
                                          const pct = Math.max(
                                            2,
                                            Math.min(100, Math.round((span.durationMs / maxBase) * 100))
                                          )
                                          const tone = getSpanTone(span.status)
                                          return (
                                            <li
                                              key={`${span.stage}-${idx}`}
                                              className="grid grid-cols-[120px_1fr_auto] sm:grid-cols-[150px_1fr_170px] items-center gap-3"
                                            >
                                              <span className="font-mono text-[var(--text-primary)] truncate">
                                                {span.stage}
                                              </span>
                                              <div className="h-2 rounded-full bg-[var(--surface-subtle)] overflow-hidden">
                                                <div
                                                  className={`h-full rounded-full ${tone.bar}`}
                                                  style={{ width: `${pct}%` }}
                                                />
                                              </div>
                                              <div className="flex items-center justify-end gap-2 font-mono">
                                                <Badge variant={tone.badge} size="sm">
                                                  {span.status}
                                                </Badge>
                                                <span className="text-[var(--text-secondary)] w-16 text-right">
                                                  {formatDuration(span.durationMs)}
                                                </span>
                                              </div>
                                            </li>
                                          )
                                        })}
                                      </ul>
                                    </div>
                                  )
                                })()
                              ) : (
                                <p className="text-[var(--text-muted)]">
                                  该请求无独立阶段 Span 记录（仅普通轻量接口或早期记录）。
                                </p>
                              )}
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}

        {tracePage && tracePage.totalPages > 0 && (
          <Pager
            pageInfo={tracePage}
            loading={traceLoading}
            onPage={p => loadTracePage(p, traceFilter, appliedKeyword)}
          />
        )}
      </Card>

      {/* 最近错误 */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex items-center justify-between px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div>
            <h2 className="text-sm font-semibold text-[var(--text-primary)]">最近错误</h2>
            <p className="text-[11px] text-[var(--text-muted)] mt-0.5">
              点击条目查看完整堆栈、运行环境与关联请求链路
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
                  {item.environment && (
                    <Badge variant="neutral" size="sm">
                      {item.environment}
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
                  {item.method || ''} {item.path || item.page || ''} · requestId:{' '}
                  {item.requestId || '—'}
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
