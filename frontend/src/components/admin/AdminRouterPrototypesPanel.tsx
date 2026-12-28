import { useCallback, useEffect, useState } from 'react'
import { FiPlus, FiRefreshCw, FiTrash2 } from 'react-icons/fi'
import {
  routerPrototypeApi,
  type RouterIntentTarget,
  type RouterPrototypeItem,
  type RouterPrototypeOverviewResponse,
} from '@/api/evalFeedback'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { Badge, Button, ConfirmDialog } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { formatDate, notifyAdminError } from './shared'

export const ROUTER_TARGET_OPTIONS: Array<{ value: RouterIntentTarget; label: string }> = [
  { value: 'direct_llm', label: '通用直答 (direct_llm)' },
  { value: 'kb_rag', label: '私有知识库检索 (kb_rag)' },
  { value: 'wiki_graph', label: 'Wiki 图谱脉络 (wiki_graph)' },
  { value: 'exact_search', label: '精确符号/文档搜索 (exact_search)' },
  { value: 'agent_demo_tool', label: 'Agent 工具与 Demo (agent_demo_tool)' },
  { value: 'clarify_or_refuse', label: '澄清或拒答 (clarify_or_refuse)' },
]

export const ROUTER_TARGET_LABELS: Record<string, string> = {
  direct_llm: '通用直答',
  kb_rag: '知识库检索',
  wiki_graph: 'Wiki 图谱',
  exact_search: '精确搜索',
  agent_demo_tool: 'Agent / Demo',
  clarify_or_refuse: '澄清或拒答',
}

const TARGET_FILTER_OPTIONS = [
  { value: '', label: '全部路由目标' },
  ...ROUTER_TARGET_OPTIONS,
]

const FIELD_CLS =
  'w-full px-3 py-2 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 transition-colors'

interface Props {
  refreshSignal?: number
  onChanged?: (dynamicCount: number) => void
}

/** 后台-动态路由原型库面板：查看 6 路内置+动态统计、手工增补、启停与删除（均热生效无需重启） */
export function AdminRouterPrototypesPanel({ refreshSignal = 0, onChanged }: Props) {
  const { notify } = useNotify()

  const [overview, setOverview] = useState<RouterPrototypeOverviewResponse | null>(null)
  const [loading, setLoading] = useState(true)
  const [targetFilter, setTargetFilter] = useState<RouterIntentTarget | ''>('')

  const [newTarget, setNewTarget] = useState<RouterIntentTarget>('direct_llm')
  const [newUtterance, setNewUtterance] = useState('')
  const [newNote, setNewNote] = useState('')
  const [creating, setCreating] = useState(false)

  const [togglingId, setTogglingId] = useState<string | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<RouterPrototypeItem | null>(null)
  const [deleting, setDeleting] = useState(false)

  const fetchOverview = useCallback(async () => {
    setLoading(true)
    try {
      const data = await routerPrototypeApi.getOverview(targetFilter || undefined)
      setOverview(data)
      if (!targetFilter) {
        onChanged?.(data.dynamicPrototypes.length)
      }
    } catch (error) {
      notifyAdminError(error, '加载动态路由原型失败', notify)
    } finally {
      setLoading(false)
    }
  }, [notify, onChanged, targetFilter])

  useEffect(() => {
    let active = true
    const run = async () => {
      try {
        const data = await routerPrototypeApi.getOverview(targetFilter || undefined)
        if (!active) return
        setOverview(data)
        if (!targetFilter) {
          onChanged?.(data.dynamicPrototypes.length)
        }
      } catch (error) {
        if (active) notifyAdminError(error, '加载动态路由原型失败', notify)
      } finally {
        if (active) setLoading(false)
      }
    }
    void run()
    return () => {
      active = false
    }
  }, [notify, onChanged, refreshSignal, targetFilter])

  const handleCreate = async () => {
    const trimmed = newUtterance.trim()
    if (trimmed.length < 4) {
      notify('原型语料至少需要 4 个字符', 'warning')
      return
    }
    setCreating(true)
    try {
      await routerPrototypeApi.create({
        target: newTarget,
        utterance: trimmed,
        ...(newNote.trim() ? { note: newNote.trim() } : {}),
      })
      setNewUtterance('')
      setNewNote('')
      notify('动态路由原型已保存并热生效（无需重启后端）', 'success')
      await fetchOverview()
    } catch (error) {
      notifyAdminError(error, '新增动态原型失败', notify)
    } finally {
      setCreating(false)
    }
  }

  const handleToggle = async (item: RouterPrototypeItem) => {
    setTogglingId(item.id)
    try {
      const nextEnabled = !item.enabled
      await routerPrototypeApi.toggle(item.id, nextEnabled)
      notify(nextEnabled ? '已启用该原型并热刷新路由' : '已停用该原型并热刷新路由', 'success')
      await fetchOverview()
    } catch (error) {
      notifyAdminError(error, '切换原型状态失败', notify)
    } finally {
      setTogglingId(null)
    }
  }

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    setDeleting(true)
    try {
      await routerPrototypeApi.remove(deleteTarget.id)
      setDeleteTarget(null)
      notify('已删除动态原型并热刷新路由', 'success')
      await fetchOverview()
    } catch (error) {
      notifyAdminError(error, '删除原型失败', notify)
    } finally {
      setDeleting(false)
    }
  }

  const dynamicItems = overview?.dynamicPrototypes || []

  return (
    <div className="divide-y divide-[var(--border-subtle)]">
      {/* 6 路意图内置 + 动态生效计数总览 */}
      <div className="px-5 py-4 bg-[var(--surface-subtle)]/30 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
          <span className="text-[var(--text-secondary)]">
            每次增删启停都会立即重建本地 TF-IDF 词法索引，并异步刷新 L1 Embedding 向量缓存，无需重启后端。
          </span>
          <div className="flex items-center gap-2">
            {overview && (
              <Badge variant="neutral" size="sm">
                已预热 Embedding 模型：{overview.cachedEmbeddingModels}
              </Badge>
            )}
            <Button
              variant="ghost"
              size="sm"
              loading={loading}
              icon={<FiRefreshCw className="w-3.5 h-3.5" />}
              onClick={() => void fetchOverview()}
            >
              刷新
            </Button>
          </div>
        </div>

        {overview && (
          <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-2">
            {ROUTER_TARGET_OPTIONS.map(opt => {
              const builtIn = overview.builtInCounts[opt.value] ?? 0
              const active = overview.activeCounts[opt.value] ?? builtIn
              const dynamicDelta = Math.max(0, active - builtIn)
              return (
                <div
                  key={opt.value}
                  className="px-3 py-2 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] space-y-0.5"
                >
                  <div className="text-[11px] text-[var(--text-muted)] truncate">
                    {ROUTER_TARGET_LABELS[opt.value]}
                  </div>
                  <div className="text-xs font-mono tabular-nums text-[var(--text-primary)] font-medium">
                    {active} 条
                    {dynamicDelta > 0 && (
                      <span className="ml-1 text-[10.5px] text-[var(--accent-primary)]">
                        (+{dynamicDelta})
                      </span>
                    )}
                  </div>
                </div>
              )
            })}
          </div>
        )}
      </div>

      {/* 手工新增动态原型表单 */}
      <div className="px-5 py-4 space-y-2.5">
        <div className="text-xs font-medium text-[var(--text-primary)]">手工补充原型语料</div>
        <div className="grid grid-cols-1 md:grid-cols-[210px_1fr_180px_auto] gap-2 items-center">
          <CustomSelect
            value={newTarget}
            onChange={val => setNewTarget(val as RouterIntentTarget)}
            options={ROUTER_TARGET_OPTIONS}
          />
          <input
            type="text"
            value={newUtterance}
            onChange={e => setNewUtterance(e.target.value)}
            maxLength={240}
            placeholder="输入典型提问句式（4~240 字，例如：解释一下前缀提示词如何复用 KV Cache）"
            className={FIELD_CLS}
          />
          <input
            type="text"
            value={newNote}
            onChange={e => setNewNote(e.target.value)}
            maxLength={500}
            placeholder="备注（可选）"
            className={FIELD_CLS}
          />
          <Button
            variant="primary"
            size="sm"
            loading={creating}
            icon={<FiPlus className="w-3.5 h-3.5" />}
            onClick={() => void handleCreate()}
          >
            添加并热生效
          </Button>
        </div>
        {newTarget === 'clarify_or_refuse' && (
          <p className="text-[11px] text-[var(--accent-warning)]">
            防污染护栏提示：clarify_or_refuse 禁止包含 system、prompt、提示词、缓存、权限、密钥等研发词，仅用于无上下文抱怨或纯娱乐闲聊。
          </p>
        )}
      </div>

      {/* 动态原型筛选与列表 */}
      <div className="px-5 py-3 flex items-center justify-between gap-3 bg-[var(--surface-elevated)]/60">
        <span className="text-xs font-medium text-[var(--text-secondary)]">
          已落库动态原型（{dynamicItems.length} 条）
        </span>
        <div className="w-48">
          <CustomSelect
            value={targetFilter}
            onChange={val => setTargetFilter(val as RouterIntentTarget | '')}
            options={TARGET_FILTER_OPTIONS}
          />
        </div>
      </div>

      {dynamicItems.length === 0 && !loading ? (
        <div className="py-10 px-6 text-center space-y-1.5">
          <p className="text-sm font-medium text-[var(--text-primary)]">暂无动态路由原型</p>
          <p className="text-xs text-[var(--text-muted)]">
            可在「评测收件箱」筛选「路由澄清/拒答」后一键采纳误杀样本，或在上方手工补充。
          </p>
        </div>
      ) : (
        <div className="divide-y divide-[var(--border-subtle)]">
          {dynamicItems.map(item => (
            <div key={item.id} className="px-5 py-3.5 flex items-start justify-between gap-3 text-xs">
              <div className="min-w-0 flex-1 space-y-1.5">
                <div className="flex flex-wrap items-center gap-2">
                  <Badge variant="slate" size="sm">
                    {ROUTER_TARGET_LABELS[item.target] || item.target}
                  </Badge>
                  <Badge variant={item.enabled ? 'sage' : 'neutral'} size="sm" dot pill>
                    {item.enabled ? '已生效' : '已停用'}
                  </Badge>
                  {item.sourceInboxId && (
                    <Badge variant="amber" size="sm">
                      来自收件箱
                    </Badge>
                  )}
                  <span className="text-[var(--text-muted)] tabular-nums ml-auto">
                    {formatDate(item.createdAt)}
                  </span>
                </div>
                <p className="text-sm text-[var(--text-primary)] break-words">{item.utterance}</p>
                {item.note && (
                  <p className="text-[11.5px] text-[var(--text-secondary)]">备注：{item.note}</p>
                )}
              </div>

              <div className="flex items-center gap-1.5 shrink-0 pt-0.5">
                <Button
                  variant="secondary"
                  size="sm"
                  loading={togglingId === item.id}
                  onClick={() => void handleToggle(item)}
                >
                  {item.enabled ? '停用' : '启用'}
                </Button>
                <button
                  type="button"
                  onClick={() => setDeleteTarget(item)}
                  aria-label="删除原型"
                  className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors cursor-pointer"
                >
                  <FiTrash2 className="w-3.5 h-3.5" />
                </button>
              </div>
            </div>
          ))}
        </div>
      )}

      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="确认删除动态路由原型"
        description="删除后该语料将立即从 L1 路由索引中移除并异步刷新向量缓存，确认继续吗？"
        confirmText="确认删除"
        variant="danger"
        loading={deleting}
        onConfirm={() => void handleConfirmDelete()}
        onCancel={() => {
          if (!deleting) setDeleteTarget(null)
        }}
      />
    </div>
  )
}
