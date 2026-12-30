import { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { FiArchive, FiRotateCcw, FiX } from 'react-icons/fi'
import { adminApi, type AdminError, type AdminTraceDetail } from '@/api/admin'
import { Badge, Button } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { formatDate, notifyAdminError } from './shared'

function formatMs(ms: number): string {
  if (ms >= 1000) return `${(ms / 1000).toFixed(ms >= 10000 ? 1 : 2)} s`
  return `${ms} ms`
}

function spanBarTone(status: string): string {
  const s = status.toUpperCase()
  if (s.includes('ERR') || s.includes('FAIL')) return 'bg-[var(--accent-danger)]'
  if (s.includes('CANCEL') || s.includes('TIMEOUT')) return 'bg-[var(--accent-amber)]'
  return 'bg-[var(--accent-primary)]'
}

/** 错误详情抽屉：完整堆栈 + 归档/恢复操作 + 关联请求链路 + 环境信息 */
export function ErrorDetailDrawer({
  error,
  onClose,
  onUpdated,
}: {
  error: AdminError
  onClose: () => void
  onUpdated?: (updated: AdminError) => void
}) {
  const { notify } = useNotify()
  const [detail, setDetail] = useState<AdminError | null>(null)
  const [traceState, setTraceState] = useState<{
    requestId: string
    detail: AdminTraceDetail | null
  } | null>(null)
  const [draftNote, setDraftNote] = useState<{ errorId: string; value: string } | null>(null)
  const [archiving, setArchiving] = useState(false)

  useEffect(() => {
    let active = true
    // 详情以 id 精确拉取（列表项不含 errorDetail，避免列表响应过大）
    adminApi
      .errorDetail(error.id)
      .then(fetched => {
        if (!active) return
        setDetail(fetched)
      })
      .catch(() => {
        if (active) setDetail(error)
      })
    if (error.requestId) {
      const reqId = error.requestId
      adminApi
        .traceDetail(reqId)
        .then(trace => {
          if (active) setTraceState({ requestId: reqId, detail: trace })
        })
        .catch(() => {
          if (active) setTraceState({ requestId: reqId, detail: null })
        })
    }
    return () => {
      active = false
    }
  }, [error])

  useEffect(() => {
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', handleKey)
    return () => window.removeEventListener('keydown', handleKey)
  }, [onClose])

  const merged = detail?.id === error.id ? detail : error
  const traceDetail =
    merged.requestId && traceState?.requestId === merged.requestId ? traceState.detail : null
  const archiveNoteInput =
    draftNote?.errorId === merged.id ? draftNote.value : (merged.archiveNote ?? '')
  const isArchived = Boolean(merged.archived)

  const handleArchiveToggle = async (nextArchived: boolean) => {
    if (archiving) return
    setArchiving(true)
    try {
      const notePayload = nextArchived ? archiveNoteInput.trim() || undefined : undefined
      const updated = await adminApi.archiveError(merged.id, nextArchived, notePayload)
      const nextDetail: AdminError = {
        ...merged,
        ...updated,
        errorDetail: updated?.errorDetail ?? merged.errorDetail,
      }
      setDetail(nextDetail)
      setDraftNote(null)
      notify(nextArchived ? '已归档该错误记录' : '已恢复为待处理', 'success')
      onUpdated?.(nextDetail)
    } catch (err) {
      notifyAdminError(err, nextArchived ? '归档错误失败' : '恢复错误失败', notify)
    } finally {
      setArchiving(false)
    }
  }

  return createPortal(
    <div
      className="fixed inset-0 z-[220] flex justify-end bg-black/35 dark:bg-black/55 backdrop-blur-[2px] animate-editorial-in"
      role="presentation"
      onMouseDown={onClose}
    >
      <div
        role="dialog"
        aria-modal="true"
        className="h-full w-full max-w-2xl overflow-y-auto bg-[var(--surface-elevated)] border-l border-[var(--border-default)] shadow-[var(--shadow-popover)] p-6 text-[var(--text-primary)] space-y-6"
        onMouseDown={e => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-4 pb-4 border-b border-[var(--border-subtle)]">
          <div className="min-w-0">
            <h2 className="text-lg font-semibold text-[var(--text-primary)] break-words">
              {merged.errorType || 'UnknownError'}
            </h2>
            <div className="mt-2 flex flex-wrap items-center gap-2 text-xs">
              <Badge variant={isArchived ? 'sage' : 'danger'} size="sm" pill>
                {isArchived ? '已归档' : '待处理'}
              </Badge>
              <Badge variant="neutral" size="sm">
                {merged.source}
              </Badge>
              {merged.stage && (
                <Badge variant="slate" size="sm">
                  {merged.stage}
                </Badge>
              )}
              <span className="text-[var(--text-muted)] tabular-nums">
                {formatDate(merged.createdAt)}
              </span>
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭抽屉"
            className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer shrink-0"
          >
            <FiX className="w-4 h-4" />
          </button>
        </div>

        {/* 归档状态与快捷处置区 */}
        <section className="rounded-xl bg-[var(--surface-card)] border border-[var(--border-default)] p-4 space-y-3">
          {isArchived ? (
            <div className="flex flex-wrap items-start justify-between gap-3">
              <div className="space-y-1 text-xs min-w-0">
                <p className="font-medium text-[var(--text-primary)]">
                  该错误已归档
                  {merged.archivedAt && (
                    <span className="ml-2 font-normal text-[var(--text-muted)] tabular-nums">
                      {formatDate(merged.archivedAt)}
                    </span>
                  )}
                </p>
                {merged.archiveNote && (
                  <p className="text-[var(--text-secondary)] break-words">
                    归档备注：{merged.archiveNote}
                  </p>
                )}
              </div>
              <Button
                variant="secondary"
                size="sm"
                disabled={archiving}
                onClick={() => handleArchiveToggle(false)}
              >
                <FiRotateCcw className="w-3.5 h-3.5 mr-1.5" />
                {archiving ? '处理中…' : '恢复为待处理'}
              </Button>
            </div>
          ) : (
            <div className="flex flex-col sm:flex-row sm:items-center gap-2.5">
              <input
                type="text"
                value={archiveNoteInput}
                onChange={e => setDraftNote({ errorId: merged.id, value: e.target.value })}
                maxLength={500}
                placeholder="可选：填写归档备注（如已修复 / 已知忽略）"
                aria-label="归档备注"
                className="flex-1 min-w-0 px-3 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
              />
              <Button
                variant="secondary"
                size="sm"
                disabled={archiving}
                onClick={() => handleArchiveToggle(true)}
              >
                <FiArchive className="w-3.5 h-3.5 mr-1.5" />
                {archiving ? '归档中…' : '归档此错误'}
              </Button>
            </div>
          )}
        </section>

        <p className="rounded-xl bg-[var(--accent-danger-soft)] border border-[var(--accent-danger-border)] p-3.5 text-sm text-[var(--accent-danger)] leading-relaxed break-words">
          {merged.errorSummary}
        </p>

        {/* 关联请求链路 */}
        <section className="space-y-2">
          <h3 className="text-xs font-semibold uppercase tracking-wide text-[var(--text-secondary)]">
            关联请求链路
          </h3>
          {!merged.requestId ? (
            <p className="text-xs text-[var(--text-muted)]">无关联请求</p>
          ) : !traceDetail || !traceDetail.trace ? (
            <p className="text-xs text-[var(--text-muted)]">
              无关联请求记录（trace 可能已被保留策略清理）
            </p>
          ) : (
            <div className="rounded-xl bg-[var(--surface-card)] border border-[var(--border-default)] p-4 text-xs space-y-3">
              <p className="font-mono text-[var(--text-primary)] tabular-nums">
                <span className="font-semibold text-[var(--accent-slate)] mr-1.5">
                  {traceDetail.trace.method}
                </span>
                {traceDetail.trace.path} · {traceDetail.trace.outcome}
                {traceDetail.trace.statusCode ? ` (${traceDetail.trace.statusCode})` : ''} ·{' '}
                {traceDetail.trace.totalMs} ms
              </p>
              {traceDetail.spans.length > 0 && (() => {
                const baseMs = Math.max(
                  1,
                  traceDetail.trace?.totalMs || 0,
                  traceDetail.spans.reduce((acc, s) => Math.max(acc, s.durationMs), 0)
                )
                return (
                  <ul className="space-y-2 pt-2 border-t border-[var(--border-subtle)]">
                    {traceDetail.spans.map((span, i) => {
                      const pct = Math.max(3, Math.min(100, Math.round((span.durationMs / baseMs) * 100)))
                      return (
                        <li key={`${span.stage}-${i}`} className="flex items-center gap-3">
                          <div className="w-32 h-2 rounded-full bg-[var(--surface-subtle)] overflow-hidden shrink-0">
                            <div
                              className={`h-full rounded-full ${spanBarTone(span.status)}`}
                              style={{ width: `${pct}%` }}
                            />
                          </div>
                          <span className="text-[var(--text-secondary)] font-mono tabular-nums">
                            {span.stage} · {span.status} · {formatMs(span.durationMs)}
                          </span>
                        </li>
                      )
                    })}
                  </ul>
                )
              })()}
            </div>
          )}
        </section>

        {/* 环境信息 */}
        <section className="space-y-2">
          <h3 className="text-xs font-semibold uppercase tracking-wide text-[var(--text-secondary)]">
            环境信息
          </h3>
          <dl className="grid grid-cols-2 gap-3 p-4 rounded-xl bg-[var(--surface-card)] border border-[var(--border-default)] text-xs">
            <div>
              <dt className="text-[var(--text-muted)] mb-0.5">页面</dt>
              <dd className="text-[var(--text-primary)] break-all">{merged.page || '—'}</dd>
            </div>
            <div>
              <dt className="text-[var(--text-muted)] mb-0.5">版本</dt>
              <dd className="font-mono text-[var(--text-primary)]">{merged.appVersion || '—'}</dd>
            </div>
            <div>
              <dt className="text-[var(--text-muted)] mb-0.5">请求接口</dt>
              <dd className="font-mono text-[var(--text-primary)] break-all">
                {merged.method || merged.path
                  ? `${merged.method || ''} ${merged.path || ''}`.trim()
                  : '—'}
              </dd>
            </div>
            <div>
              <dt className="text-[var(--text-muted)] mb-0.5">运行环境</dt>
              <dd className="font-mono text-[var(--text-primary)] break-all">
                {merged.environment || '—'}
              </dd>
            </div>
            <div className="col-span-2">
              <dt className="text-[var(--text-muted)] mb-0.5">UserAgent</dt>
              <dd className="text-[var(--text-secondary)] break-all leading-relaxed">
                {merged.userAgent || '—'}
              </dd>
            </div>
            <div>
              <dt className="text-[var(--text-muted)] mb-0.5">耗时</dt>
              <dd className="font-mono tabular-nums text-[var(--text-primary)]">
                {merged.durationMs != null ? formatMs(merged.durationMs) : '—'}
              </dd>
            </div>
            <div>
              <dt className="text-[var(--text-muted)] mb-0.5">requestId</dt>
              <dd className="font-mono text-[var(--text-primary)] break-all">
                {merged.requestId || '—'}
              </dd>
            </div>
          </dl>
        </section>

        {/* 完整堆栈 */}
        <section className="space-y-2">
          <h3 className="text-xs font-semibold uppercase tracking-wide text-[var(--text-secondary)]">
            堆栈详情
          </h3>
          {merged.errorDetail ? (
            <pre className="max-h-96 overflow-auto rounded-xl bg-[var(--surface-code)] border border-[var(--border-default)] p-4 text-xs font-mono leading-relaxed text-[var(--text-primary)]">
              {merged.errorDetail}
            </pre>
          ) : (
            <p className="text-xs text-[var(--text-muted)]">无堆栈信息</p>
          )}
        </section>
      </div>
    </div>,
    document.body
  )
}
