import { Fragment, useEffect, useState, useCallback } from 'react'
import { FiArchive, FiChevronDown, FiChevronRight, FiClock, FiRotateCcw, FiSearch } from 'react-icons/fi'
import {
  adminApi,
  type AdminError,
  type AdminPageResponse,
  type AdminRequestTrace,
  type AdminTraceDetail,
  type ErrorArchivedStatus,
  type ErrorSourceFilter,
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

const ERROR_STATUS_TABS: Array<{ value: ErrorArchivedStatus; label: string }> = [
  { value: 'active', label: '待处理' },
  { value: 'archived', label: '已归档' },
  { value: 'all', label: '全部' },
]

const ERROR_SOURCE_FILTERS: Array<{ value: ErrorSourceFilter; label: string }> = [
  { value: '', label: '全部' },
  { value: 'FRONTEND', label: 'FRONTEND' },
  { value: 'BACKEND', label: 'BACKEND' },
]

const SEVEN_DAYS_MS = 7 * 24 * 60 * 60 * 1000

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

  const [errorStatus, setErrorStatus] = useState<ErrorArchivedStatus>('active')
  const [errorSource, setErrorSource] = useState<ErrorSourceFilter>('')
  const [errorKeywordInput, setErrorKeywordInput] = useState('')
  const [appliedErrorKeyword, setAppliedErrorKeyword] = useState('')
  const [errorPage, setErrorPage] = useState<AdminPageResponse<AdminError> | null>(null)
  const [errorLoading, setErrorLoading] = useState(true)
  const [selectedErrorIds, setSelectedErrorIds] = useState<string[]>([])
  const [archivingErrorId, setArchivingErrorId] = useState<string | null>(null)
  const [batchArchiving, setBatchArchiving] = useState(false)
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

  const loadErrorPage = useCallback(
    (
      page: number,
      archived: ErrorArchivedStatus = errorStatus,
      source: ErrorSourceFilter = errorSource,
      keyword: string = appliedErrorKeyword
    ) => {
      setErrorLoading(true)
      adminApi
        .errorsPage({
          archived,
          source: source || undefined,
          keyword: keyword || undefined,
          page,
          size: 20,
        })
        .then(res => {
          setErrorPage(res)
          setSelectedErrorIds([])
        })
        .catch(error => notifyAdminError(error, '错误记录加载失败', notify))
        .finally(() => setErrorLoading(false))
    },
    [appliedErrorKeyword, errorSource, errorStatus, notify]
  )

  useEffect(() => {
    loadTracePage(1, traceFilter, appliedKeyword)
  }, [appliedKeyword, loadTracePage, traceFilter])

  useEffect(() => {
    let active = true
    adminApi
      .errorsPage({
        archived: errorStatus,
        source: errorSource || undefined,
        keyword: appliedErrorKeyword || undefined,
        page: 1,
        size: 20,
      })
      .then(res => {
        if (!active) return
        setErrorPage(res)
        setSelectedErrorIds([])
      })
      .catch(error => {
        if (active) notifyAdminError(error, '错误记录加载失败', notify)
      })
      .finally(() => {
        if (active) setErrorLoading(false)
      })
    return () => {
      active = false
    }
  }, [appliedErrorKeyword, errorSource, errorStatus, notify])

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

  const handleErrorSearch = () => {
    setAppliedErrorKeyword(errorKeywordInput.trim())
  }

  const errors = errorPage?.items ?? []
  const selectableErrors = errors.filter(item => !item.archived)
  const allSelectableChecked =
    selectableErrors.length > 0 &&
    selectableErrors.every(item => selectedErrorIds.includes(item.id))

  const handleToggleSelectError = (id: string) => {
    setSelectedErrorIds(prev =>
      prev.includes(id) ? prev.filter(item => item !== id) : [...prev, id]
    )
  }

  const handleToggleSelectAllErrors = () => {
    if (allSelectableChecked) {
      setSelectedErrorIds([])
    } else {
      setSelectedErrorIds(selectableErrors.map(item => item.id))
    }
  }

  const handleQuickArchiveToggle = async (item: AdminError) => {
    if (archivingErrorId) return
    const nextArchived = !item.archived
    setArchivingErrorId(item.id)
    try {
      await adminApi.archiveError(item.id, nextArchived)
      notify(nextArchived ? '已归档该错误' : '已恢复为待处理', 'success')
      loadErrorPage(errorPage?.page ?? 1, errorStatus, errorSource, appliedErrorKeyword)
    } catch (error) {
      notifyAdminError(error, nextArchived ? '归档失败' : '恢复失败', notify)
    } finally {
      setArchivingErrorId(null)
    }
  }

  const handleBatchArchiveSelected = async () => {
    if (selectedErrorIds.length === 0 || batchArchiving) return
    setBatchArchiving(true)
    try {
      const res = await adminApi.batchArchiveErrors({ ids: selectedErrorIds })
      notify(
        res.archivedCount > 0 ? `已归档 ${res.archivedCount} 条错误` : '没有可归档的错误记录',
        'success'
      )
      loadErrorPage(errorPage?.page ?? 1, errorStatus, errorSource, appliedErrorKeyword)
    } catch (error) {
      notifyAdminError(error, '批量归档失败', notify)
    } finally {
      setBatchArchiving(false)
    }
  }

  const handleArchiveOlderThan7Days = async () => {
    if (batchArchiving) return
    setBatchArchiving(true)
    try {
      const before = new Date(Date.now() - SEVEN_DAYS_MS).toISOString()
      const res = await adminApi.batchArchiveErrors({
        before,
        ...(errorSource ? { source: errorSource } : {}),
        note: '一键归档 7 天前错误',
      })
      notify(
        res.archivedCount > 0
          ? `已归档 ${res.archivedCount} 条 7 天前的错误`
          : '没有需要归档的 7 天前错误',
        res.archivedCount > 0 ? 'success' : 'info'
      )
      loadErrorPage(1, errorStatus, errorSource, appliedErrorKeyword)
    } catch (error) {
      notifyAdminError(error, '一键归档失败', notify)
    } finally {
      setBatchArchiving(false)
    }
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

      {/* 最近错误（支持归档状态/来源/关键词筛选、勾选批量归档与分页） */}
      <Card padding="none" className="overflow-hidden">
        <div className="px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <div className="flex items-center gap-2">
                <h2 className="text-sm font-semibold text-[var(--text-primary)]">最近错误</h2>
                {errorPage && (
                  <Badge
                    variant={errorPage.total > 0 && errorStatus !== 'archived' ? 'danger' : 'neutral'}
                    size="sm"
                  >
                    {errorPage.total} 条
                  </Badge>
                )}
              </div>
              <p className="text-[11px] text-[var(--text-muted)] mt-0.5">
                点击条目查看完整堆栈与关联链路，已处理的异常可单条或批量归档
              </p>
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <div
                role="group"
                aria-label="错误状态筛选"
                className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]"
              >
                {ERROR_STATUS_TABS.map(tab => {
                  const active = errorStatus === tab.value
                  return (
                    <button
                      key={tab.value}
                      type="button"
                      onClick={() => setErrorStatus(tab.value)}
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

              <div
                role="group"
                aria-label="错误来源筛选"
                className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]"
              >
                {ERROR_SOURCE_FILTERS.map(src => {
                  const active = errorSource === src.value
                  return (
                    <button
                      key={src.value || 'ALL'}
                      type="button"
                      onClick={() => setErrorSource(src.value)}
                      className={[
                        'px-2 py-1 rounded-md text-xs transition-all duration-150 cursor-pointer whitespace-nowrap',
                        active
                          ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                          : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                      ].join(' ')}
                    >
                      {src.label}
                    </button>
                  )
                })}
              </div>

              <div className="flex items-center gap-1.5">
                <div className="relative">
                  <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
                  <input
                    type="text"
                    value={errorKeywordInput}
                    onChange={e => setErrorKeywordInput(e.target.value)}
                    onKeyDown={e => {
                      if (e.key === 'Enter') handleErrorSearch()
                    }}
                    placeholder="搜索错误摘要/类型/路径…"
                    aria-label="搜索错误记录"
                    className="pl-7 pr-2.5 py-1 w-48 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
                  />
                </div>
                <Button variant="ghost" size="sm" onClick={handleErrorSearch}>
                  搜索
                </Button>
              </div>
            </div>
          </div>

          {errorStatus !== 'archived' && (
            <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--border-subtle)] text-xs">
              <label className="inline-flex items-center gap-2 text-[var(--text-secondary)] select-none cursor-pointer">
                <input
                  type="checkbox"
                  checked={allSelectableChecked}
                  disabled={selectableErrors.length === 0 || batchArchiving}
                  onChange={handleToggleSelectAllErrors}
                  aria-label="全选当前页待处理错误"
                  className="rounded border-[var(--border-default)] accent-[var(--accent-primary)] cursor-pointer"
                />
                <span>
                  {selectedErrorIds.length > 0
                    ? `已选 ${selectedErrorIds.length} 条`
                    : '全选待处理项'}
                </span>
              </label>

              <div className="flex flex-wrap items-center gap-2">
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={selectedErrorIds.length === 0 || batchArchiving}
                  onClick={handleBatchArchiveSelected}
                >
                  <FiArchive className="w-3.5 h-3.5 mr-1.5" />
                  归档选中{selectedErrorIds.length > 0 ? ` (${selectedErrorIds.length})` : ''}
                </Button>
                <Button
                  variant="ghost"
                  size="sm"
                  disabled={batchArchiving}
                  onClick={handleArchiveOlderThan7Days}
                >
                  <FiClock className="w-3.5 h-3.5 mr-1.5" />
                  一键归档 7 天前
                </Button>
              </div>
            </div>
          )}
        </div>

        {errors.length === 0 && !errorLoading ? (
          <p className="py-10 text-center text-sm text-[var(--text-muted)]">
            {errorStatus === 'active'
              ? '当前没有待处理的错误记录'
              : errorStatus === 'archived'
                ? '暂无已归档的错误记录'
                : '没有符合筛选条件的错误记录'}
          </p>
        ) : (
          <div className="divide-y divide-[var(--border-subtle)]">
            {errors.map(item => {
              const isArchived = Boolean(item.archived)
              const isSelected = selectedErrorIds.includes(item.id)
              const isBusy = archivingErrorId === item.id

              return (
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
                  className={`px-5 py-3.5 text-sm cursor-pointer transition-colors duration-150 hover:bg-[var(--surface-subtle)]/60 focus-visible:outline-none focus-visible:bg-[var(--surface-subtle)] ${
                    isArchived ? 'opacity-80' : ''
                  }`}
                >
                  <div className="flex items-start gap-3">
                    {errorStatus !== 'archived' && (
                      <div
                        className="pt-0.5 shrink-0"
                        onClick={e => e.stopPropagation()}
                      >
                        {!isArchived ? (
                          <input
                            type="checkbox"
                            checked={isSelected}
                            disabled={batchArchiving}
                            onChange={() => handleToggleSelectError(item.id)}
                            aria-label={`选择错误 ${item.errorSummary}`}
                            className="rounded border-[var(--border-default)] accent-[var(--accent-primary)] cursor-pointer"
                          />
                        ) : (
                          <span className="inline-block w-3.5" aria-hidden="true" />
                        )}
                      </div>
                    )}

                    <div className="min-w-0 flex-1">
                      <div className="flex flex-wrap items-center gap-2 text-xs">
                        <Badge variant={isArchived ? 'neutral' : 'danger'} size="sm" pill>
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
                        {isArchived && (
                          <Badge variant="sage" size="sm">
                            已归档
                          </Badge>
                        )}
                        <span className="text-[var(--text-muted)] tabular-nums ml-auto">
                          {formatDate(item.createdAt)}
                        </span>
                        <Button
                          variant="ghost"
                          size="sm"
                          disabled={isBusy || batchArchiving}
                          onClick={e => {
                            e.stopPropagation()
                            void handleQuickArchiveToggle(item)
                          }}
                        >
                          {isArchived ? (
                            <>
                              <FiRotateCcw className="w-3 h-3 mr-1" />
                              {isBusy ? '恢复中…' : '恢复'}
                            </>
                          ) : (
                            <>
                              <FiArchive className="w-3 h-3 mr-1" />
                              {isBusy ? '归档中…' : '归档'}
                            </>
                          )}
                        </Button>
                      </div>
                      <p className="mt-2 text-[var(--text-primary)] leading-relaxed">
                        {item.errorSummary}
                      </p>
                      <p className="mt-1 text-xs font-mono text-[var(--text-muted)] truncate">
                        {item.method || ''} {item.path || item.page || ''} · requestId:{' '}
                        {item.requestId || '—'}
                      </p>
                      {isArchived && item.archiveNote && (
                        <p className="mt-1 text-xs text-[var(--text-secondary)] truncate">
                          归档备注：{item.archiveNote}
                        </p>
                      )}
                    </div>
                  </div>
                </article>
              )
            })}
          </div>
        )}

        {errorPage && errorPage.totalPages > 0 && (
          <Pager
            pageInfo={errorPage}
            loading={errorLoading}
            onPage={p => loadErrorPage(p, errorStatus, errorSource, appliedErrorKeyword)}
          />
        )}
      </Card>

      {selectedError && (
        <ErrorDetailDrawer
          error={selectedError}
          onClose={() => setSelectedError(null)}
          onUpdated={updated => {
            setSelectedError(updated)
            loadErrorPage(errorPage?.page ?? 1, errorStatus, errorSource, appliedErrorKeyword)
          }}
        />
      )}
    </div>
  )
}
