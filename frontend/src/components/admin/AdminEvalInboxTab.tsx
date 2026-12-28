import { useCallback, useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import {
  FiCheck,
  FiChevronDown,
  FiChevronUp,
  FiCopy,
  FiDownload,
  FiPlus,
  FiTrash2,
  FiX,
  FiZap,
} from 'react-icons/fi'
import {
  evalFeedbackApi,
  routerPrototypeApi,
  type EvalAttributionTag,
  type EvalExpectedSource,
  type EvalInboxItem,
  type EvalInboxPageResponse,
  type EvalInboxStatus,
  type EvalTriageStatus,
  type RouterIntentTarget,
} from '@/api/evalFeedback'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { Badge, Button, Card, ConfirmDialog, type BadgeVariant } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import {
  AdminRouterPrototypesPanel,
  ROUTER_TARGET_LABELS,
  ROUTER_TARGET_OPTIONS,
} from './AdminRouterPrototypesPanel'
import { Pager, formatDate, notifyAdminError } from './shared'

const NEGATIVE_STATUS_TABS: Array<{ value: EvalInboxStatus | undefined; label: string }> = [
  { value: undefined, label: '全部' },
  { value: 'pending', label: '待处理' },
  { value: 'triaged', label: '已归因' },
  { value: 'exported', label: '已导出' },
  { value: 'dismissed', label: '已忽略' },
]

const POSITIVE_STATUS_TABS: Array<{ value: EvalInboxStatus | undefined; label: string }> = [
  { value: undefined, label: '全部' },
  { value: 'pending', label: '待收编' },
  { value: 'triaged', label: '已收编' },
  { value: 'exported', label: '已导出' },
  { value: 'dismissed', label: '已归档' },
]

const NEGATIVE_SOURCE_OPTIONS = [
  { value: '', label: '全部异常来源' },
  { value: 'route_clarify_refuse', label: '路由澄清/拒答' },
  { value: 'route_fallback', label: '路由灰区兜底' },
  { value: 'user_thumbs_down', label: '用户点踩' },
  { value: 'low_rerank', label: '精排低分' },
  { value: 'zero_bm25', label: '关键词零命中' },
  { value: 'tool_loop', label: '工具多轮循环' },
  { value: 'error_terminated', label: '异常终止' },
]

const ATTRIBUTION_OPTIONS: Array<{ value: EvalAttributionTag | ''; label: string }> = [
  { value: '', label: '未归因' },
  { value: 'chunking', label: '切分粒度问题' },
  { value: 'tokenization', label: '分词问题' },
  { value: 'rerank', label: '精排排序问题' },
  { value: 'routing', label: '路由分流问题' },
  { value: 'prompt', label: '提示词问题' },
  { value: 'missing_doc', label: '知识库缺文档' },
  { value: 'other', label: '其他原因' },
]

const TRIAGE_STATUS_OPTIONS: Array<{ value: EvalTriageStatus; label: string }> = [
  { value: 'pending', label: '待处理' },
  { value: 'triaged', label: '已归因' },
  { value: 'dismissed', label: '已忽略' },
]

const SOURCE_LABELS: Record<string, string> = {
  route_clarify_refuse: '路由澄清/拒答',
  route_fallback: '路由灰区兜底',
  user_thumbs_down: '用户点踩',
  user_thumbs_up: '用户点赞',
  low_rerank: '精排低分',
  zero_bm25: '关键词零命中',
  tool_loop: '工具多轮循环',
  error_terminated: '异常终止',
}

const REASON_LABELS: Record<string, string> = {
  missed_doc: '未命中文档',
  hallucination: '回答幻觉',
  code_error: '代码报错',
  other: '其他',
}

const ATTRIBUTION_LABELS: Record<string, string> = {
  chunking: '切分问题',
  tokenization: '分词问题',
  rerank: '精排问题',
  routing: '路由问题',
  prompt: '提示词问题',
  missing_doc: '缺文档',
  other: '其他',
}

const EXPORT_FILENAME = 'golden-regression-export.jsonl'

const FIELD_CLS =
  'w-full px-3 py-2 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 transition-colors'

function statusMeta(
  status: string,
  isPositive = false
): { label: string; variant: BadgeVariant } {
  if (isPositive) {
    switch (status) {
      case 'pending':
        return { label: '待收编', variant: 'slate' }
      case 'triaged':
        return { label: '已收编', variant: 'sage' }
      case 'exported':
        return { label: '已导出', variant: 'sage' }
      case 'dismissed':
        return { label: '已归档', variant: 'neutral' }
      default:
        return { label: status, variant: 'neutral' }
    }
  }
  switch (status) {
    case 'pending':
      return { label: '待处理', variant: 'amber' }
    case 'triaged':
      return { label: '已归因', variant: 'slate' }
    case 'exported':
      return { label: '已导出', variant: 'sage' }
    case 'dismissed':
      return { label: '已忽略', variant: 'neutral' }
    default:
      return { label: status, variant: 'neutral' }
  }
}

function sourceVariant(sourceType: string): BadgeVariant {
  if (sourceType === 'user_thumbs_down' || sourceType === 'error_terminated') return 'danger'
  if (sourceType === 'user_thumbs_up') return 'sage'
  if (
    sourceType === 'route_clarify_refuse' ||
    sourceType === 'low_rerank' ||
    sourceType === 'zero_bm25'
  ) {
    return 'amber'
  }
  return 'slate'
}

function normalizeInitialSources(raw?: unknown[]): EvalExpectedSource[] {
  if (!Array.isArray(raw)) return []
  return raw
    .filter((entry): entry is Record<string, unknown> => Boolean(entry && typeof entry === 'object'))
    .map(entry => ({
      filename: typeof entry.filename === 'string' ? entry.filename : '',
      heading: typeof entry.heading === 'string' ? entry.heading : '',
      evidence_quote:
        typeof entry.evidence_quote === 'string'
          ? entry.evidence_quote
          : typeof entry.evidenceQuote === 'string'
            ? entry.evidenceQuote
            : '',
      relevance_grade:
        typeof entry.relevance_grade === 'number' && entry.relevance_grade >= 1
          ? Math.min(3, Math.round(entry.relevance_grade))
          : 2,
    }))
}

function triggerJsonlDownload(content: string, filename = EXPORT_FILENAME): void {
  const blob = new Blob([content], { type: 'application/x-ndjson;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  link.remove()
  URL.revokeObjectURL(url)
}

interface TriageDraft {
  attributionTag: EvalAttributionTag | ''
  status: EvalTriageStatus
  referenceAnswer: string
  expectedSources: EvalExpectedSource[]
}

interface PromoteDraft {
  target: RouterIntentTarget
  utterance: string
  note: string
}

function createPromoteDraftFromItem(item: EvalInboxItem): PromoteDraft {
  const promotedTarget =
    typeof item.metricsJson?.promotedTarget === 'string'
      ? (item.metricsJson.promotedTarget as RouterIntentTarget)
      : undefined
  return {
    target: promotedTarget || 'direct_llm',
    utterance: (item.anonymizedQuery || '').trim().slice(0, 240),
    note: '',
  }
}

function isExportEligible(item: EvalInboxItem): boolean {
  if (item.status === 'dismissed') return false
  if (item.consentForEval) return true
  const readyStatus = item.status === 'triaged' || item.status === 'exported'
  if (!readyStatus) return false
  if (item.sourceType === 'user_thumbs_up') return true
  return Boolean(item.attributionTag?.trim())
}

function createDraftFromItem(item: EvalInboxItem): TriageDraft {
  const isPositive = item.sourceType === 'user_thumbs_up'
  const initialStatus: EvalTriageStatus =
    item.status === 'pending' || item.status === 'triaged' || item.status === 'dismissed'
      ? item.status
      : 'triaged'
  return {
    attributionTag: isPositive ? '' : (item.attributionTag as EvalAttributionTag | undefined) || '',
    status: initialStatus,
    referenceAnswer: item.referenceAnswer || (isPositive ? item.anonymizedAnswer || '' : ''),
    expectedSources: normalizeInitialSources(item.expectedSourcesJson),
  }
}

/** 后台-评测收件箱：拆分异常待归因队列、正向点赞样本库与动态路由原型库 */
export function AdminEvalInboxTab() {
  const { notify } = useNotify()

  const [subView, setSubView] = useState<'inbox' | 'positive' | 'prototypes'>('inbox')
  const [negativeTotalCount, setNegativeTotalCount] = useState<number | null>(null)
  const [positiveTotalCount, setPositiveTotalCount] = useState<number | null>(null)
  const [dynamicPrototypeCount, setDynamicPrototypeCount] = useState<number | null>(null)
  const [prototypeRefreshSeq, setPrototypeRefreshSeq] = useState(0)

  const [pageData, setPageData] = useState<EvalInboxPageResponse | null>(null)
  const [loading, setLoading] = useState(true)
  const [statusFilter, setStatusFilter] = useState<EvalInboxStatus | undefined>(undefined)
  const [sourceFilter, setSourceFilter] = useState('')
  const [pageNum, setPageNum] = useState(1)

  const [expandedId, setExpandedId] = useState<string | null>(null)
  const [drafts, setDrafts] = useState<Record<string, TriageDraft>>({})
  const [promoteDrafts, setPromoteDrafts] = useState<Record<string, PromoteDraft>>({})
  const [savingId, setSavingId] = useState<string | null>(null)
  const [promotingId, setPromotingId] = useState<string | null>(null)

  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [exporting, setExporting] = useState(false)
  const [exportPreview, setExportPreview] = useState<{ jsonl: string; count: number } | null>(null)
  const [copiedJsonl, setCopiedJsonl] = useState(false)

  const [deleteTarget, setDeleteTarget] = useState<EvalInboxItem | null>(null)
  const [deleting, setDeleting] = useState(false)

  const isPositiveView = subView === 'positive'

  const loadInbox = useCallback(async () => {
    if (subView === 'prototypes') return
    setLoading(true)
    try {
      const data = await evalFeedbackApi.getAdminInbox(
        subView === 'positive'
          ? {
              status: statusFilter,
              sourceType: 'user_thumbs_up',
              page: pageNum,
              size: 20,
            }
          : {
              status: statusFilter,
              sourceType: sourceFilter || undefined,
              excludePositive: true,
              page: pageNum,
              size: 20,
            }
      )
      setPageData(data)
      if (!statusFilter && !sourceFilter) {
        if (subView === 'positive') {
          setPositiveTotalCount(data.total)
        } else {
          setNegativeTotalCount(data.total)
        }
      }
    } catch (error) {
      notifyAdminError(error, '评测收件箱加载失败', notify)
    } finally {
      setLoading(false)
    }
  }, [notify, pageNum, sourceFilter, statusFilter, subView])

  useEffect(() => {
    void loadInbox()
  }, [loadInbox])

  useEffect(() => {
    let active = true
    evalFeedbackApi
      .getAdminInbox({ sourceType: 'user_thumbs_up', page: 1, size: 1 })
      .then(res => {
        if (active) setPositiveTotalCount(res.total)
      })
      .catch(() => {})
    return () => {
      active = false
    }
  }, [])

  const switchSubView = (nextView: 'inbox' | 'positive' | 'prototypes') => {
    if (nextView === subView) return
    setSubView(nextView)
    setStatusFilter(undefined)
    setSourceFilter('')
    setPageNum(1)
    setExpandedId(null)
    setSelectedIds(new Set())
  }

  useEffect(() => {
    let active = true
    routerPrototypeApi
      .getOverview()
      .then(res => {
        if (active) setDynamicPrototypeCount(res.dynamicPrototypes.length)
      })
      .catch(() => {
        // 静默忽略计数拉取失败，切到原型子视图时会展示完整错误提示
      })
    return () => {
      active = false
    }
  }, [prototypeRefreshSeq])

  // Esc 关闭导出预览弹窗
  useEffect(() => {
    if (!exportPreview) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setExportPreview(null)
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [exportPreview])

  const items = pageData?.items || []
  const exportableItemsOnPage = items.filter(isExportEligible)

  const handleSelectAllExportable = () => {
    if (exportableItemsOnPage.length === 0) {
      notify('当前页暂无可导出样本，请先展开记录完成归因标注并保存', 'warning')
      return
    }
    const allSelected = exportableItemsOnPage.every(item => selectedIds.has(item.id))
    if (allSelected) {
      setSelectedIds(new Set())
    } else {
      setSelectedIds(new Set(exportableItemsOnPage.map(item => item.id)))
    }
  }

  const toggleExpand = (item: EvalInboxItem) => {
    if (expandedId === item.id) {
      setExpandedId(null)
      return
    }
    setDrafts(prev => ({
      ...prev,
      [item.id]: prev[item.id] ?? createDraftFromItem(item),
    }))
    setPromoteDrafts(prev => ({
      ...prev,
      [item.id]: prev[item.id] ?? createPromoteDraftFromItem(item),
    }))
    setExpandedId(item.id)
  }

  const updatePromoteDraft = (id: string, patch: Partial<PromoteDraft>) => {
    setPromoteDrafts(prev => {
      const current = prev[id]
      if (!current) return prev
      return { ...prev, [id]: { ...current, ...patch } }
    })
  }

  const handlePromoteToPrototype = async (item: EvalInboxItem) => {
    const draft = promoteDrafts[item.id] ?? createPromoteDraftFromItem(item)
    const utterance = draft.utterance.trim()
    if (utterance.length < 4) {
      notify('原型语料至少需要 4 个字符', 'warning')
      return
    }
    setPromotingId(item.id)
    try {
      const created = await routerPrototypeApi.create({
        target: draft.target,
        utterance,
        sourceInboxId: item.id,
        ...(draft.note.trim() ? { note: draft.note.trim() } : {}),
      })
      setPageData(prev => {
        if (!prev) return prev
        return {
          ...prev,
          items: prev.items.map(row => {
            if (row.id !== item.id) return row
            const nextStatus: EvalInboxStatus = row.status === 'pending' ? 'triaged' : row.status
            return {
              ...row,
              attributionTag: row.attributionTag || 'routing',
              status: nextStatus,
              metricsJson: {
                ...(row.metricsJson || {}),
                promotedPrototypeId: created.id,
                promotedTarget: created.target,
                promotedUtterance: created.utterance,
              },
            }
          }),
        }
      })
      setDrafts(prev => {
        const cur = prev[item.id] ?? createDraftFromItem(item)
        return {
          ...prev,
          [item.id]: {
            ...cur,
            attributionTag: cur.attributionTag || 'routing',
            status: cur.status === 'pending' ? 'triaged' : cur.status,
          },
        }
      })
      setPrototypeRefreshSeq(seq => seq + 1)
      notify(
        `已采纳为「${ROUTER_TARGET_LABELS[created.target] || created.target}」动态原型并热生效`,
        'success'
      )
    } catch (error) {
      notifyAdminError(error, '采纳为路由原型失败', notify)
    } finally {
      setPromotingId(null)
    }
  }

  const updateDraft = (id: string, patch: Partial<TriageDraft>) => {
    setDrafts(prev => {
      const current = prev[id]
      if (!current) return prev
      return { ...prev, [id]: { ...current, ...patch } }
    })
  }

  const updateExpectedSource = (
    itemId: string,
    index: number,
    patch: Partial<EvalExpectedSource>
  ) => {
    setDrafts(prev => {
      const current = prev[itemId]
      if (!current) return prev
      const nextSources = current.expectedSources.map((src, idx) =>
        idx === index ? { ...src, ...patch } : src
      )
      return { ...prev, [itemId]: { ...current, expectedSources: nextSources } }
    })
  }

  const addExpectedSource = (itemId: string) => {
    setDrafts(prev => {
      const current = prev[itemId]
      if (!current) return prev
      return {
        ...prev,
        [itemId]: {
          ...current,
          expectedSources: [
            ...current.expectedSources,
            { filename: '', heading: '', evidence_quote: '', relevance_grade: 2 },
          ],
        },
      }
    })
  }

  const removeExpectedSource = (itemId: string, index: number) => {
    setDrafts(prev => {
      const current = prev[itemId]
      if (!current) return prev
      return {
        ...prev,
        [itemId]: {
          ...current,
          expectedSources: current.expectedSources.filter((_, idx) => idx !== index),
        },
      }
    })
  }

  const handleSaveTriage = async (item: EvalInboxItem, overrideStatus?: EvalTriageStatus) => {
    const isPositive = item.sourceType === 'user_thumbs_up'
    const draft = drafts[item.id] ?? createDraftFromItem(item)
    const nextStatus = overrideStatus ?? draft.status
    setSavingId(item.id)
    try {
      const cleanedSources = draft.expectedSources
        .map(src => ({
          filename: src.filename.trim(),
          ...(src.heading?.trim() ? { heading: src.heading.trim() } : {}),
          ...(src.evidence_quote?.trim() ? { evidence_quote: src.evidence_quote.trim() } : {}),
          relevance_grade: src.relevance_grade ?? 2,
        }))
        .filter(src => Boolean(src.filename))

      const updated = await evalFeedbackApi.triageInboxItem(item.id, {
        ...(isPositive ? {} : { attributionTag: draft.attributionTag }),
        status: nextStatus,
        referenceAnswer: draft.referenceAnswer.trim(),
        expectedSources: cleanedSources,
      })

      setPageData(prev => {
        if (!prev) return prev
        return {
          ...prev,
          items: prev.items.map(row => (row.id === item.id ? updated : row)),
        }
      })
      setDrafts(prev => ({ ...prev, [item.id]: createDraftFromItem(updated) }))
      notify(
        isPositive
          ? nextStatus === 'dismissed'
            ? '已归档该条点赞样本'
            : '已收编为回归正样本，可直接导出 JSONL'
          : '归因标注已保存',
        'success'
      )
    } catch (error) {
      notifyAdminError(error, isPositive ? '保存正样本失败' : '保存归因失败', notify)
    } finally {
      setSavingId(null)
    }
  }

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    setDeleting(true)
    try {
      await evalFeedbackApi.deleteInboxItem(deleteTarget.id)
      setSelectedIds(prev => {
        const next = new Set(prev)
        next.delete(deleteTarget.id)
        return next
      })
      if (expandedId === deleteTarget.id) setExpandedId(null)
      setDeleteTarget(null)
      notify('已删除该条评测样本', 'success')
      await loadInbox()
    } catch (error) {
      notifyAdminError(error, '删除记录失败', notify)
    } finally {
      setDeleting(false)
    }
  }

  const toggleSelect = (id: string) => {
    setSelectedIds(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const handleExport = async () => {
    setExporting(true)
    try {
      const ids = selectedIds.size > 0 ? Array.from(selectedIds) : undefined
      const result = await evalFeedbackApi.exportInboxJsonl(ids)
      if (!result.jsonl.trim() || result.exportedCount === 0) {
        notify('暂无可导出的样本，请先完成归因标注或确认用户已授权', 'warning')
        return
      }
      const exportFilename = result.filename || EXPORT_FILENAME
      triggerJsonlDownload(result.jsonl, exportFilename)
      setExportPreview({ jsonl: result.jsonl, count: result.exportedCount })
      setSelectedIds(new Set())
      notify(`已导出 ${result.exportedCount} 条样本至 ${exportFilename}`, 'success')
      await loadInbox()
    } catch (error) {
      notifyAdminError(error, '导出 JSONL 失败', notify)
    } finally {
      setExporting(false)
    }
  }

  const handleCopyJsonl = async () => {
    if (!exportPreview?.jsonl) return
    try {
      await navigator.clipboard.writeText(exportPreview.jsonl)
      setCopiedJsonl(true)
      window.setTimeout(() => setCopiedJsonl(false), 1600)
    } catch {
      notify('无法访问剪贴板', 'warning')
    }
  }

  return (
    <Card padding="none" className="overflow-hidden">
      {/* 顶部工具栏：子视图切换（异常待归因 / 正向点赞样本 / 动态路由原型库）+ 筛选与导出 */}
      <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
        <div className="flex flex-wrap items-center gap-3">
          <div className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
            <button
              type="button"
              onClick={() => switchSubView('inbox')}
              className={[
                'px-2.5 py-1 rounded-md text-xs transition-all duration-150 cursor-pointer whitespace-nowrap',
                subView === 'inbox'
                  ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
              ].join(' ')}
            >
              异常与点踩{negativeTotalCount !== null ? ` (${negativeTotalCount})` : ''}
            </button>
            <button
              type="button"
              onClick={() => switchSubView('positive')}
              className={[
                'px-2.5 py-1 rounded-md text-xs transition-all duration-150 cursor-pointer whitespace-nowrap',
                subView === 'positive'
                  ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
              ].join(' ')}
            >
              正向点赞样本{positiveTotalCount !== null ? ` (${positiveTotalCount})` : ''}
            </button>
            <button
              type="button"
              onClick={() => switchSubView('prototypes')}
              className={[
                'px-2.5 py-1 rounded-md text-xs transition-all duration-150 cursor-pointer whitespace-nowrap',
                subView === 'prototypes'
                  ? 'bg-[var(--surface-card)] text-[var(--text-primary)] font-medium shadow-[var(--shadow-card)]'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
              ].join(' ')}
            >
              动态路由原型库{dynamicPrototypeCount !== null ? ` (${dynamicPrototypeCount})` : ''}
            </button>
          </div>

          {subView !== 'prototypes' && (
            <div className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
              {(isPositiveView ? POSITIVE_STATUS_TABS : NEGATIVE_STATUS_TABS).map(tab => {
                const active = statusFilter === tab.value
                return (
                  <button
                    key={tab.value ?? 'all'}
                    type="button"
                    onClick={() => {
                      setStatusFilter(tab.value)
                      setPageNum(1)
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
          )}
        </div>

        {subView !== 'prototypes' && (
          <div className="flex flex-wrap items-center gap-2">
            {!isPositiveView && (
              <div className="w-40">
                <CustomSelect
                  value={sourceFilter}
                  onChange={val => {
                    setSourceFilter(val)
                    setPageNum(1)
                  }}
                  placeholder="全部异常来源"
                  options={NEGATIVE_SOURCE_OPTIONS}
                />
              </div>
            )}

            {exportableItemsOnPage.length > 0 && (
              <Button variant="ghost" size="sm" onClick={handleSelectAllExportable}>
                {exportableItemsOnPage.every(item => selectedIds.has(item.id))
                  ? '取消全选'
                  : `全选可导出 (${exportableItemsOnPage.length})`}
              </Button>
            )}

            <Button
              variant="primary"
              size="sm"
              loading={exporting}
              icon={<FiDownload className="w-3.5 h-3.5" />}
              onClick={handleExport}
            >
              {selectedIds.size > 0 ? `导出已选 (${selectedIds.size})` : '一键导出 JSONL'}
            </Button>
          </div>
        )}
      </div>

      {subView === 'prototypes' ? (
        <AdminRouterPrototypesPanel
          refreshSignal={prototypeRefreshSeq}
          onChanged={count => setDynamicPrototypeCount(count)}
        />
      ) : (
        <>
          {/* 导出合规规则极简说明条 */}
      <div className="px-5 py-2 border-b border-[var(--border-subtle)] bg-[var(--surface-subtle)]/35 text-[11.5px] text-[var(--text-secondary)] flex flex-wrap items-center justify-between gap-2">
        {isPositiveView ? (
          <span>
            正向样本说明：用户点赞无需故障归因；核对脱敏内容后点击<strong>「收编为回归正样本」</strong>即可纳入防退化 JSONL 导出。
          </span>
        ) : (
          <span>
            隐私导出护栏：仅<strong>用户已授权评测</strong>或<strong>管理员已归因（选择归因标签并将状态设为「已归因」）</strong>的脱敏记录可导出为 JSONL。
          </span>
        )}
        {items.length > 0 && (
          <span className="font-mono tabular-nums text-[var(--text-muted)]">
            本页可导出 {exportableItemsOnPage.length} / {items.length}
          </span>
        )}
      </div>

      {/* 列表主体 */}
      {items.length === 0 && !loading ? (
        <div className="py-12 px-6 text-center space-y-1.5">
          <p className="text-sm font-medium text-[var(--text-primary)]">
            {isPositiveView ? '暂无用户点赞样本' : '暂无符合条件的异常评测样本'}
          </p>
          <p className="text-xs text-[var(--text-muted)]">
            {isPositiveView
              ? '当用户在多轮对话或 Demo 页面为高质量回答点赞后，脱敏记录会汇集在这里供收编。'
              : '当用户提交点踩反馈或系统捕获路由/检索异常弱信号后，脱敏记录会出现在这里。'}
          </p>
        </div>
      ) : (
        <div className="divide-y divide-[var(--border-subtle)]">
          {items.map(item => {
            const isPositive = item.sourceType === 'user_thumbs_up'
            const st = statusMeta(item.status, isPositive)
            const exportable = isExportEligible(item)
            const isExpanded = expandedId === item.id
            const draft = drafts[item.id] ?? createDraftFromItem(item)
            const promoteDraft = promoteDrafts[item.id] ?? createPromoteDraftFromItem(item)
            const isSaving = savingId === item.id
            const isPromoting = promotingId === item.id
            const userComment =
              typeof item.metricsJson?.userComment === 'string'
                ? item.metricsJson.userComment
                : ''
            const routeTier =
              typeof item.metricsJson?.routeTier === 'string' ? item.metricsJson.routeTier : ''
            const l1Engine =
              typeof item.metricsJson?.l1Engine === 'string' ? item.metricsJson.l1Engine : ''
            const routeReason =
              typeof item.metricsJson?.routeReason === 'string' ? item.metricsJson.routeReason : ''
            const promotedTarget =
              typeof item.metricsJson?.promotedTarget === 'string'
                ? item.metricsJson.promotedTarget
                : ''

            return (
              <article key={item.id} className="px-5 py-4 space-y-3 text-sm">
                {/* 摘要行 */}
                <div className="flex items-start gap-3">
                  <input
                    type="checkbox"
                    checked={selectedIds.has(item.id)}
                    disabled={!exportable}
                    onChange={() => toggleSelect(item.id)}
                    title={
                      exportable
                        ? '勾选纳入本次 JSONL 导出'
                        : isPositive
                          ? '请先展开确认脱敏内容并点击「收编为回归正样本」后再导出'
                          : '该记录未获用户授权且未归因，请先展开选择归因标签并将状态设为「已归因」'
                    }
                    aria-label={`选择样本 ${item.id}`}
                    className="mt-1 w-3.5 h-3.5 rounded border-[var(--border-strong)] accent-[var(--accent-primary)] cursor-pointer disabled:opacity-35 disabled:cursor-not-allowed shrink-0"
                  />

                  <div className="flex-1 min-w-0 space-y-2">
                    <div className="flex flex-wrap items-center gap-2 text-xs">
                      <Badge variant={sourceVariant(item.sourceType)} size="sm">
                        {SOURCE_LABELS[item.sourceType] || item.sourceType}
                      </Badge>
                      <Badge variant={st.variant} size="sm" dot pill>
                        {st.label}
                      </Badge>
                      {item.status !== 'dismissed' && item.status !== 'exported' && (
                        <Badge variant={exportable ? 'sage' : isPositive ? 'neutral' : 'amber'} size="sm">
                          {exportable
                            ? '可导出'
                            : isPositive
                              ? '收编后可导出'
                              : '需先归因后导出'}
                        </Badge>
                      )}
                      {!isPositive && item.userReason && (
                        <Badge variant="neutral" size="sm">
                          用户反馈：{REASON_LABELS[item.userReason] || item.userReason}
                        </Badge>
                      )}
                      {!isPositive && item.attributionTag && (
                        <Badge variant="slate" size="sm">
                          归因：{ATTRIBUTION_LABELS[item.attributionTag] || item.attributionTag}
                        </Badge>
                      )}
                      {promotedTarget && (
                        <Badge variant="sage" size="sm">
                          已采纳原型：{ROUTER_TARGET_LABELS[promotedTarget] || promotedTarget}
                        </Badge>
                      )}
                      {item.consentForEval && (
                        <Badge variant="sage" size="sm">
                          已授权评测
                        </Badge>
                      )}
                      <span className="text-[var(--text-muted)] tabular-nums ml-auto">
                        {formatDate(item.createdAt)}
                      </span>
                    </div>

                    <p className="text-[var(--text-primary)] leading-relaxed line-clamp-2 break-words">
                      {item.anonymizedQuery}
                    </p>

                    {userComment && (
                      <p className="text-xs text-[var(--text-secondary)] bg-[var(--surface-elevated)] border border-[var(--border-subtle)] rounded-lg px-2.5 py-1.5">
                        补充说明：{userComment}
                      </p>
                    )}

                    <div className="flex flex-wrap items-center gap-2 pt-0.5">
                      <Button
                        variant="secondary"
                        size="sm"
                        onClick={() => toggleExpand(item)}
                        icon={
                          isExpanded ? (
                            <FiChevronUp className="w-3.5 h-3.5" />
                          ) : (
                            <FiChevronDown className="w-3.5 h-3.5" />
                          )
                        }
                      >
                        {isPositive
                          ? isExpanded
                            ? '收起详情'
                            : '查看 / 收编正样本'
                          : isExpanded
                            ? '收起归因面板'
                            : '归因打标 / 详情'}
                      </Button>

                      <button
                        type="button"
                        onClick={() => setDeleteTarget(item)}
                        aria-label="删除样本"
                        className="inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors cursor-pointer"
                      >
                        <FiTrash2 className="w-3.5 h-3.5" />
                        <span>删除</span>
                      </button>
                    </div>
                  </div>
                </div>

                {/* 展开态：归因标注编辑面板 */}
                {isExpanded && (
                  <div className="ml-6 p-4 rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-default)] space-y-4 animate-editorial-in">
                    {/* 脱敏快照预览 */}
                    <div className="grid grid-cols-1 lg:grid-cols-2 gap-3 text-xs">
                      <div className="space-y-1">
                        <span className="font-medium text-[var(--text-secondary)]">脱敏提问</span>
                        <div className="p-2.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[var(--text-primary)] whitespace-pre-wrap break-words max-h-36 overflow-y-auto">
                          {item.anonymizedQuery}
                        </div>
                      </div>
                      <div className="space-y-1">
                        <span className="font-medium text-[var(--text-secondary)]">脱敏回答</span>
                        <div className="p-2.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[var(--text-secondary)] whitespace-pre-wrap break-words max-h-36 overflow-y-auto">
                          {item.anonymizedAnswer || '（无回答正文）'}
                        </div>
                      </div>
                    </div>

                    {/* 路由诊断与一键采纳为动态原型（热生效） */}
                    {(routeTier ||
                      routeReason ||
                      item.sourceType === 'route_clarify_refuse' ||
                      item.sourceType === 'route_fallback' ||
                      draft.attributionTag === 'routing') && (
                      <div className="p-3 rounded-lg bg-[var(--surface-card)] border border-[var(--border-default)] space-y-2.5 text-xs">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="font-medium text-[var(--text-primary)]">
                            采纳为动态路由原型（保存后立即热生效，无需重启）
                          </span>
                          <div className="flex flex-wrap items-center gap-1.5 text-[11px] font-mono text-[var(--text-muted)]">
                            {routeTier && <span>{routeTier}</span>}
                            {l1Engine && <span>· {l1Engine}</span>}
                          </div>
                        </div>

                        {routeReason && (
                          <p className="text-[11.5px] text-[var(--text-secondary)] bg-[var(--surface-subtle)]/55 rounded-md px-2.5 py-1.5">
                            命中原因：{routeReason}
                          </p>
                        )}

                        <div className="grid grid-cols-1 md:grid-cols-[200px_1fr_auto] gap-2 items-center">
                          <CustomSelect
                            value={promoteDraft.target}
                            onChange={val =>
                              updatePromoteDraft(item.id, {
                                target: val as RouterIntentTarget,
                              })
                            }
                            options={ROUTER_TARGET_OPTIONS}
                          />
                          <input
                            type="text"
                            value={promoteDraft.utterance}
                            onChange={e =>
                              updatePromoteDraft(item.id, { utterance: e.target.value })
                            }
                            maxLength={240}
                            placeholder="可编辑/泛化后再采纳为该意图的原型语料…"
                            className={FIELD_CLS}
                          />
                          <Button
                            variant="secondary"
                            size="sm"
                            loading={isPromoting}
                            icon={<FiZap className="w-3.5 h-3.5" />}
                            onClick={() => void handlePromoteToPrototype(item)}
                          >
                            {promotedTarget ? '再增一条原型' : '采纳并热生效'}
                          </Button>
                        </div>
                      </div>
                    )}

                    {/* 归因标签与流转状态（正向点赞样本非故障，隐藏故障归因表单） */}
                    {!isPositive && (
                      <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                        <div>
                          <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                            归因标签
                          </label>
                          <CustomSelect
                            value={draft.attributionTag}
                            onChange={val => {
                              const nextTag = val as EvalAttributionTag | ''
                              updateDraft(item.id, {
                                attributionTag: nextTag,
                                // 选中归因标签时若仍为 pending，自动流转为 triaged 减少漏选导致导出失败
                                ...(nextTag && draft.status === 'pending'
                                  ? { status: 'triaged' as EvalTriageStatus }
                                  : {}),
                              })
                            }}
                            placeholder="选择归因分类"
                            options={ATTRIBUTION_OPTIONS}
                          />
                        </div>
                        <div>
                          <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                            流转状态
                          </label>
                          <CustomSelect
                            value={draft.status}
                            onChange={val =>
                              updateDraft(item.id, {
                                status: val as EvalTriageStatus,
                              })
                            }
                            options={TRIAGE_STATUS_OPTIONS}
                          />
                        </div>
                      </div>
                    )}

                    {/* 期望来源文档列表 */}
                    <div className="space-y-2">
                      <div className="flex items-center justify-between">
                        <label className="text-[11px] font-medium text-[var(--text-muted)]">
                          期望证据来源（用于黄金评测集导出）
                        </label>
                        <button
                          type="button"
                          onClick={() => addExpectedSource(item.id)}
                          className="inline-flex items-center gap-1 text-xs font-medium text-[var(--accent-primary)] hover:underline cursor-pointer"
                        >
                          <FiPlus className="w-3 h-3" />
                          <span>添加来源</span>
                        </button>
                      </div>

                      {draft.expectedSources.length === 0 ? (
                        <p className="text-[11px] text-[var(--text-muted)] py-2 px-3 rounded-lg bg-[var(--surface-card)] border border-dashed border-[var(--border-subtle)]">
                          未填写期望来源时，导出 JSONL 将自动标记为应拒答（缺文档）样本。
                        </p>
                      ) : (
                        <div className="space-y-2">
                          {draft.expectedSources.map((src, idx) => (
                            <div
                              key={idx}
                              className="p-2.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] space-y-2"
                            >
                              <div className="grid grid-cols-1 sm:grid-cols-[1fr_1fr_88px_auto] gap-2 items-center">
                                <input
                                  type="text"
                                  value={src.filename}
                                  onChange={e =>
                                    updateExpectedSource(item.id, idx, { filename: e.target.value })
                                  }
                                  placeholder="文档文件名（如 hooks.md）"
                                  className={FIELD_CLS}
                                />
                                <input
                                  type="text"
                                  value={src.heading || ''}
                                  onChange={e =>
                                    updateExpectedSource(item.id, idx, { heading: e.target.value })
                                  }
                                  placeholder="章节标题（可选）"
                                  className={FIELD_CLS}
                                />
                                <input
                                  type="number"
                                  min={1}
                                  max={3}
                                  value={src.relevance_grade ?? 2}
                                  onChange={e =>
                                    updateExpectedSource(item.id, idx, {
                                      relevance_grade: Math.max(
                                        1,
                                        Math.min(3, Number(e.target.value) || 2)
                                      ),
                                    })
                                  }
                                  title="相关度等级 1-3"
                                  className={`${FIELD_CLS} tabular-nums`}
                                />
                                <button
                                  type="button"
                                  onClick={() => removeExpectedSource(item.id, idx)}
                                  aria-label="移除该证据来源"
                                  className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] cursor-pointer justify-self-end"
                                >
                                  <FiX className="w-3.5 h-3.5" />
                                </button>
                              </div>
                              <textarea
                                rows={2}
                                value={src.evidence_quote || ''}
                                onChange={e =>
                                  updateExpectedSource(item.id, idx, {
                                    evidence_quote: e.target.value,
                                  })
                                }
                                placeholder="关键引文片段（可选，保存导出时自动脱敏）"
                                className={`${FIELD_CLS} resize-y`}
                              />
                            </div>
                          ))}
                        </div>
                      )}
                    </div>

                    {/* 参考答案 */}
                    <div>
                      <label className="block text-[11px] font-medium text-[var(--text-muted)] mb-1">
                        {isPositive
                          ? '参考答案（已默认预填高赞脱敏回答，可按需微调）'
                          : '参考答案（保存时自动脱敏）'}
                      </label>
                      <textarea
                        rows={3}
                        value={draft.referenceAnswer}
                        onChange={e =>
                          updateDraft(item.id, { referenceAnswer: e.target.value })
                        }
                        placeholder={
                          isPositive
                            ? '可微调高赞原回答作为防退化回归标准答案…'
                            : '填写标准参考答案，便于回归评测比对…'
                        }
                        className={`${FIELD_CLS} resize-y`}
                      />
                    </div>

                    <div className="flex items-center justify-end gap-2 pt-1">
                      <Button
                        variant="ghost"
                        size="sm"
                        onClick={() => setExpandedId(null)}
                      >
                        收起
                      </Button>
                      {isPositive ? (
                        <>
                          {item.status !== 'dismissed' && (
                            <Button
                              variant="secondary"
                              size="sm"
                              loading={isSaving}
                              onClick={() => void handleSaveTriage(item, 'dismissed')}
                            >
                              归档忽略
                            </Button>
                          )}
                          <Button
                            variant="primary"
                            size="sm"
                            loading={isSaving}
                            onClick={() => void handleSaveTriage(item, 'triaged')}
                          >
                            {item.status === 'triaged' || item.status === 'exported'
                              ? '更新正样本'
                              : '收编为回归正样本'}
                          </Button>
                        </>
                      ) : (
                        <Button
                          variant="primary"
                          size="sm"
                          loading={isSaving}
                          onClick={() => void handleSaveTriage(item)}
                        >
                          保存归因
                        </Button>
                      )}
                    </div>
                  </div>
                )}
              </article>
            )
          })}
        </div>
      )}

      {pageData && pageData.totalPages > 0 && (
        <Pager pageInfo={pageData} loading={loading} onPage={setPageNum} />
      )}
        </>
      )}

      {/* 导出 JSONL 预览/复制弹窗 */}
      {exportPreview &&
        createPortal(
          <div
            className="fixed inset-0 z-[220] flex items-center justify-center p-4 bg-black/35 dark:bg-black/55 backdrop-blur-[2px]"
            role="presentation"
            onMouseDown={() => setExportPreview(null)}
          >
            <div
              role="dialog"
              aria-modal="true"
              onMouseDown={e => e.stopPropagation()}
              className="w-full max-w-[760px] rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] p-6 space-y-4"
            >
              <div className="flex items-start justify-between gap-3">
                <div>
                  <h3 className="text-base font-semibold text-[var(--text-primary)]">
                    JSONL 导出完成
                  </h3>
                  <p className="mt-1 text-xs text-[var(--text-secondary)]">
                    已导出 {exportPreview.count} 条样本并触发下载 {EXPORT_FILENAME}，下方可直接预览或复制。
                  </p>
                </div>
                <button
                  type="button"
                  onClick={() => setExportPreview(null)}
                  aria-label="关闭预览弹窗"
                  className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] cursor-pointer"
                >
                  <FiX className="w-4 h-4" />
                </button>
              </div>

              <pre className="p-3.5 rounded-xl bg-[var(--surface-code)] border border-[var(--border-subtle)] text-[12px] font-mono text-[var(--text-primary)] max-h-[360px] overflow-auto whitespace-pre">
                {exportPreview.jsonl}
              </pre>

              <div className="flex items-center justify-end gap-2">
                <Button
                  variant="secondary"
                  size="sm"
                  icon={<FiDownload className="w-3.5 h-3.5" />}
                  onClick={() => triggerJsonlDownload(exportPreview.jsonl, EXPORT_FILENAME)}
                >
                  重新下载
                </Button>
                <Button
                  variant="primary"
                  size="sm"
                  icon={
                    copiedJsonl ? (
                      <FiCheck className="w-3.5 h-3.5" />
                    ) : (
                      <FiCopy className="w-3.5 h-3.5" />
                    )
                  }
                  onClick={() => void handleCopyJsonl()}
                >
                  {copiedJsonl ? '已复制' : '复制 JSONL'}
                </Button>
              </div>
            </div>
          </div>,
          document.body
        )}

      {/* 删除确认弹窗 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="确认删除评测样本"
        description="删除后该条脱敏评测记录将无法恢复，确认继续吗？"
        confirmText="确认删除"
        variant="danger"
        loading={deleting}
        onConfirm={() => void handleConfirmDelete()}
        onCancel={() => {
          if (!deleting) setDeleteTarget(null)
        }}
      />
    </Card>
  )
}
