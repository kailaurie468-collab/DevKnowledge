import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  FiCheck,
  FiEdit2,
  FiGift,
  FiKey,
  FiMail,
  FiPlus,
  FiRefreshCw,
  FiShield,
  FiTrash2,
  FiUpload,
} from 'react-icons/fi'
import {
  formatWheelTokens,
  luckyWheelApi,
  type AdminFulfillSpinRequest,
  type AdminLuckyWheelPrize,
  type AdminLuckyWheelPrizeRequest,
  type AdminLuckyWheelSpin,
  type AdminLuckyWheelSpinPage,
  type LuckyWheelPrizeType,
  type LuckyWheelSpinFilter,
} from '@/api/luckyWheel'
import { formatGrantTokens, tokenGrantsApi, type PlatformAiChannel } from '@/api/tokenGrants'
import { Badge, Button, Card, ConfirmDialog, type BadgeVariant } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import {
  ADMIN_INPUT_CLASS,
  ADMIN_SELECT_CLASS,
  ADMIN_TEXTAREA_CLASS,
  AdminModal,
} from './AdminModal'
import { AdminTokenGrantsPanel } from './AdminTokenGrantsPanel'
import { Pager, formatDate, notifyAdminError } from './shared'

type SubTab = 'spins' | 'prizes' | 'grants'

const SPIN_FILTER_OPTIONS: { value: LuckyWheelSpinFilter; label: string }[] = [
  { value: 'ALL', label: '全部' },
  { value: 'PENDING', label: '待发奖' },
  { value: 'FULFILLED', label: '已发奖' },
  { value: 'NONE', label: '谢谢参与' },
]

const PRIZE_TYPE_OPTIONS: { value: LuckyWheelPrizeType; label: string }[] = [
  { value: 'API_KEY', label: 'API Key 额度' },
  { value: 'TOKEN_PACK', label: 'Token 礼包' },
  { value: 'THANKS', label: '谢谢参与' },
]

const PROVIDER_PRESETS = [
  { label: 'DeepSeek', provider: 'deepseek', baseUrl: 'https://api.deepseek.com/v1', modelName: 'deepseek-chat' },
  { label: 'OpenAI', provider: 'openai', baseUrl: 'https://api.openai.com/v1', modelName: 'gpt-4o-mini' },
  { label: 'Anthropic', provider: 'anthropic', baseUrl: 'https://api.anthropic.com', modelName: 'claude-3-5-sonnet-latest' },
  { label: '自定义', provider: 'custom', baseUrl: '', modelName: '' },
]

interface PrizeFormState {
  name: string
  prizeType: LuckyWheelPrizeType
  description: string
  weight: string
  unlimitedStock: boolean
  totalStock: string
  remainingStock: string
  tokenAmount: string
  provider: string
  baseUrl: string
  modelName: string
  apiKey: string
  clearApiKey: boolean
  channelId: string
  enabled: boolean
  sortOrder: string
}

interface FulfillFormState {
  fulfillMode: 'MANAGED_GRANT' | 'API_KEY'
  channelId: string
  tokenAmount: string
  expiresInDays: string
  apiKey: string
  provider: string
  baseUrl: string
  modelName: string
  customMessage: string
}

function emptyPrizeForm(nextSortOrder: number): PrizeFormState {
  return {
    name: '',
    prizeType: 'API_KEY',
    description: '',
    weight: '10',
    unlimitedStock: true,
    totalStock: '50',
    remainingStock: '50',
    tokenAmount: '100000',
    provider: '',
    baseUrl: '',
    modelName: '',
    apiKey: '',
    clearApiKey: false,
    channelId: '',
    enabled: true,
    sortOrder: String(nextSortOrder),
  }
}

function prizeToForm(prize: AdminLuckyWheelPrize): PrizeFormState {
  return {
    name: prize.name,
    prizeType: prize.prizeType,
    description: prize.description || '',
    weight: String(prize.weight),
    unlimitedStock: prize.totalStock < 0,
    totalStock: prize.totalStock < 0 ? '50' : String(prize.totalStock),
    remainingStock: prize.remainingStock < 0 ? '50' : String(prize.remainingStock),
    tokenAmount: String(prize.tokenAmount),
    provider: prize.provider || '',
    baseUrl: prize.baseUrl || '',
    modelName: prize.modelName || '',
    apiKey: '',
    clearApiKey: false,
    channelId: prize.channelId || '',
    enabled: prize.enabled,
    sortOrder: String(prize.sortOrder),
  }
}

function fulfillmentLabel(status: string): string {
  if (status === 'PENDING') return '待发奖'
  if (status === 'FULFILLED') return '已发奖'
  if (status === 'NONE') return '无需发奖'
  return status
}

function fulfillmentVariant(status: string): BadgeVariant {
  if (status === 'PENDING') return 'amber'
  if (status === 'FULFILLED') return 'sage'
  return 'neutral'
}

function prizeTypeLabel(type: LuckyWheelPrizeType): string {
  if (type === 'API_KEY') return 'API Key'
  if (type === 'TOKEN_PACK') return 'Token 包'
  return '谢谢参与'
}

/**
 * 后台-新人幸运大转盘管理：
 * - 子页签 1「中奖记录与发奖」：筛选全部/待发奖/已发奖，一键通过信封向中奖用户派发 API Key
 * - 子页签 2「奖品与概率配置」：实时计算概率、编辑权重/库存/启停、批量导入 Key 池
 */
export function AdminLuckyWheelSection() {
  const { notify } = useNotify()
  const [subTab, setSubTab] = useState<SubTab>('spins')

  // 中奖记录状态
  const [spinFilter, setSpinFilter] = useState<LuckyWheelSpinFilter>('ALL')
  const [spinPage, setSpinPage] = useState<AdminLuckyWheelSpinPage | null>(null)
  const [spinsLoading, setSpinsLoading] = useState(true)

  // 奖项列表状态
  const [prizes, setPrizes] = useState<AdminLuckyWheelPrize[]>([])
  const [prizesLoading, setPrizesLoading] = useState(true)

  // 平台赞助 AI 通道列表（供发奖弹窗与奖项绑定下拉使用）
  const [channels, setChannels] = useState<PlatformAiChannel[]>([])

  // 管理员通过信封发奖弹窗
  const [fulfillTarget, setFulfillTarget] = useState<AdminLuckyWheelSpin | null>(null)
  const [fulfillForm, setFulfillForm] = useState<FulfillFormState>({
    fulfillMode: 'MANAGED_GRANT',
    channelId: '',
    tokenAmount: '',
    expiresInDays: '',
    apiKey: '',
    provider: '',
    baseUrl: '',
    modelName: '',
    customMessage: '',
  })
  const [fulfillSubmitting, setFulfillSubmitting] = useState(false)

  // 新增 / 编辑奖项弹窗
  const [prizeModalOpen, setPrizeModalOpen] = useState(false)
  const [editingPrize, setEditingPrize] = useState<AdminLuckyWheelPrize | null>(null)
  const [prizeForm, setPrizeForm] = useState<PrizeFormState>(() => emptyPrizeForm(1))
  const [prizeSaving, setPrizeSaving] = useState(false)

  // 批量导入 Key 池弹窗
  const [importTarget, setImportTarget] = useState<AdminLuckyWheelPrize | null>(null)
  const [importRawKeys, setImportRawKeys] = useState('')
  const [importingKeys, setImportingKeys] = useState(false)

  // 删除奖项确认弹窗
  const [deleteTarget, setDeleteTarget] = useState<AdminLuckyWheelPrize | null>(null)
  const [deletingPrize, setDeletingPrize] = useState(false)
  const [togglingPrizeIds, setTogglingPrizeIds] = useState<Record<string, boolean>>({})

  const spinsSeqRef = useRef(0)
  const fulfillSubmittingRef = useRef(false)
  const togglingPrizeIdsRef = useRef<Set<string>>(new Set())

  const loadSpins = useCallback(
    async (page: number, filter: LuckyWheelSpinFilter) => {
      const seq = ++spinsSeqRef.current
      setSpinsLoading(true)
      try {
        const data = await luckyWheelApi.adminListSpins({
          fulfillmentStatus: filter,
          page,
          size: 20,
        })
        if (spinsSeqRef.current !== seq) return
        setSpinPage(data)
      } catch (error) {
        if (spinsSeqRef.current === seq) {
          notifyAdminError(error, '中奖记录加载失败', notify)
        }
      } finally {
        if (spinsSeqRef.current === seq) {
          setSpinsLoading(false)
        }
      }
    },
    [notify]
  )

  const loadPrizes = useCallback(async () => {
    setPrizesLoading(true)
    try {
      const data = await luckyWheelApi.adminListPrizes()
      setPrizes(data)
    } catch (error) {
      notifyAdminError(error, '奖项配置加载失败', notify)
    } finally {
      setPrizesLoading(false)
    }
  }, [notify])

  useEffect(() => {
    const seq = ++spinsSeqRef.current
    luckyWheelApi
      .adminListSpins({ fulfillmentStatus: spinFilter, page: 1, size: 20 })
      .then((data) => {
        if (spinsSeqRef.current !== seq) return
        setSpinPage(data)
      })
      .catch((error) => {
        if (spinsSeqRef.current === seq) {
          notifyAdminError(error, '中奖记录加载失败', notify)
        }
      })
      .finally(() => {
        if (spinsSeqRef.current === seq) {
          setSpinsLoading(false)
        }
      })
    return () => {
      spinsSeqRef.current += 1
    }
  }, [notify, spinFilter])

  const handleSpinFilterChange = (nextFilter: LuckyWheelSpinFilter) => {
    if (nextFilter === spinFilter) return
    setSpinsLoading(true)
    setSpinFilter(nextFilter)
  }

  useEffect(() => {
    let cancelled = false
    luckyWheelApi
      .adminListPrizes()
      .then((data) => {
        if (!cancelled) setPrizes(data)
      })
      .catch((error) => {
        if (!cancelled) notifyAdminError(error, '奖项配置加载失败', notify)
      })
      .finally(() => {
        if (!cancelled) setPrizesLoading(false)
      })
    tokenGrantsApi.admin
      .listChannels()
      .then((list) => {
        if (!cancelled) setChannels(list)
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [notify])

  const enabledChannels = useMemo(() => channels.filter((c) => c.enabled), [channels])
  const channelNameById = useMemo(() => {
    const map = new Map<string, string>()
    for (const c of channels) map.set(c.id, c.name)
    return map
  }, [channels])

  const totalEnabledWeight = useMemo(
    () =>
      prizes.reduce((acc, p) => (p.enabled && p.weight > 0 ? acc + p.weight : acc), 0),
    [prizes]
  )

  /** 编辑奖项弹窗中的实时预估概率预览 */
  const previewProbability = useMemo(() => {
    if (!prizeForm.enabled) return 0
    const parsedWeight = Math.max(0, Number.parseInt(prizeForm.weight, 10) || 0)
    if (parsedWeight <= 0) return 0
    const otherWeight = prizes.reduce((acc, p) => {
      if (editingPrize && p.id === editingPrize.id) return acc
      return p.enabled && p.weight > 0 ? acc + p.weight : acc
    }, 0)
    const denom = otherWeight + parsedWeight
    return denom > 0 ? Math.round((parsedWeight * 10000) / denom) / 100 : 0
  }, [prizeForm.enabled, prizeForm.weight, prizes, editingPrize])

  // 打开信封发奖弹窗（默认走平台托管 Token 额度，不暴露主 Key）
  const openFulfillModal = (spin: AdminLuckyWheelSpin) => {
    const matchedPrize = prizes.find((p) => p.id === spin.prizeId)
    const defaultChannel =
      enabledChannels.find((c) => c.id === matchedPrize?.channelId) ||
      enabledChannels.find((c) => c.isDefault) ||
      enabledChannels[0]
    setFulfillTarget(spin)
    setFulfillForm({
      fulfillMode: 'MANAGED_GRANT',
      channelId: defaultChannel?.id || '',
      tokenAmount: String(spin.tokenAmount > 0 ? spin.tokenAmount : 100000),
      expiresInDays: '',
      apiKey: '',
      provider: matchedPrize?.provider || '',
      baseUrl: matchedPrize?.baseUrl || '',
      modelName: matchedPrize?.modelName || '',
      customMessage: '',
    })
  }

  const handleFulfillSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!fulfillTarget || fulfillSubmittingRef.current) return
    if (fulfillForm.fulfillMode === 'MANAGED_GRANT') {
      if (enabledChannels.length === 0) {
        notify('请先在「赞助通道与额度账本」中创建并启用平台赞助通道', 'warning')
        return
      }
      const parsedTokens = /^\d+$/.test(fulfillForm.tokenAmount.trim())
        ? Number.parseInt(fulfillForm.tokenAmount.trim(), 10)
        : Number.NaN
      if (Number.isNaN(parsedTokens) || parsedTokens <= 0) {
        notify('请输入大于 0 的整数发放 Token 额度', 'warning')
        return
      }
      const rawExpDays = fulfillForm.expiresInDays.trim()
      let expDays: number | undefined
      if (rawExpDays !== '') {
        if (!/^-?\d+$/.test(rawExpDays) || Number.parseInt(rawExpDays, 10) <= 0) {
          notify('有效天数必须为大于 0 的整数（留空表示长期有效）', 'warning')
          return
        }
        expDays = Number.parseInt(rawExpDays, 10)
      }
      fulfillSubmittingRef.current = true
      setFulfillSubmitting(true)
      try {
        const payload: AdminFulfillSpinRequest = {
          fulfillMode: 'MANAGED_GRANT',
          channelId: fulfillForm.channelId || undefined,
          tokenAmount: parsedTokens,
          expiresInDays: expDays,
          customMessage: fulfillForm.customMessage.trim() || undefined,
        }
        await luckyWheelApi.adminFulfillSpin(fulfillTarget.id, payload)
        notify('平台托管 Token 额度已签发，并通过信封实时通知用户', 'success')
        setFulfillTarget(null)
        await loadSpins(spinPage?.page ?? 1, spinFilter)
      } catch (error) {
        notifyAdminError(error, '发放托管额度失败', notify)
      } finally {
        fulfillSubmittingRef.current = false
        setFulfillSubmitting(false)
      }
      return
    }

    if (!fulfillForm.apiKey.trim()) {
      notify('请填写要发放的 API Key', 'warning')
      return
    }
    fulfillSubmittingRef.current = true
    setFulfillSubmitting(true)
    try {
      const payload: AdminFulfillSpinRequest = {
        fulfillMode: 'API_KEY',
        apiKey: fulfillForm.apiKey.trim(),
        provider: fulfillForm.provider.trim() || undefined,
        baseUrl: fulfillForm.baseUrl.trim() || undefined,
        modelName: fulfillForm.modelName.trim() || undefined,
        customMessage: fulfillForm.customMessage.trim() || undefined,
      }
      await luckyWheelApi.adminFulfillSpin(fulfillTarget.id, payload)
      notify('API Key 已加密投递至用户右上角信封，并推送实时通知', 'success')
      setFulfillTarget(null)
      await loadSpins(spinPage?.page ?? 1, spinFilter)
    } catch (error) {
      notifyAdminError(error, '信封发奖失败', notify)
    } finally {
      fulfillSubmittingRef.current = false
      setFulfillSubmitting(false)
    }
  }

  // 打开新增 / 编辑奖项弹窗
  const openCreatePrizeModal = () => {
    const nextOrder =
      prizes.length > 0 ? Math.max(...prizes.map((p) => p.sortOrder)) + 1 : 1
    setEditingPrize(null)
    setPrizeForm(emptyPrizeForm(nextOrder))
    setPrizeModalOpen(true)
  }

  const openEditPrizeModal = (prize: AdminLuckyWheelPrize) => {
    setEditingPrize(prize)
    setPrizeForm(prizeToForm(prize))
    setPrizeModalOpen(true)
  }

  const handleSavePrize = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!prizeForm.name.trim()) {
      notify('请填写奖项名称', 'warning')
      return
    }
    const weight = Math.max(0, Number.parseInt(prizeForm.weight, 10) || 0)
    const sortOrder = Number.parseInt(prizeForm.sortOrder, 10) || 0
    const tokenAmount =
      prizeForm.prizeType === 'THANKS'
        ? 0
        : Math.max(0, Number.parseInt(prizeForm.tokenAmount, 10) || 0)
    const totalStock = prizeForm.unlimitedStock
      ? -1
      : Math.max(0, Number.parseInt(prizeForm.totalStock, 10) || 0)
    const remainingStock = prizeForm.unlimitedStock
      ? -1
      : Math.max(0, Math.min(Number.parseInt(prizeForm.remainingStock, 10) || 0, totalStock))

    const payload: AdminLuckyWheelPrizeRequest = {
      name: prizeForm.name.trim(),
      prizeType: prizeForm.prizeType,
      description: prizeForm.description.trim() || undefined,
      weight,
      totalStock,
      remainingStock,
      tokenAmount,
      provider: prizeForm.prizeType === 'THANKS' ? undefined : prizeForm.provider.trim() || undefined,
      baseUrl: prizeForm.prizeType === 'THANKS' ? undefined : prizeForm.baseUrl.trim() || undefined,
      modelName: prizeForm.prizeType === 'THANKS' ? undefined : prizeForm.modelName.trim() || undefined,
      apiKey:
        prizeForm.prizeType !== 'THANKS' && prizeForm.apiKey.trim()
          ? prizeForm.apiKey.trim()
          : undefined,
      clearApiKey: prizeForm.clearApiKey || undefined,
      channelId: prizeForm.prizeType === 'THANKS' ? null : prizeForm.channelId || null,
      enabled: prizeForm.enabled,
      sortOrder,
    }

    setPrizeSaving(true)
    try {
      if (editingPrize) {
        await luckyWheelApi.adminUpdatePrize(editingPrize.id, payload)
        notify('奖项配置已更新', 'success')
      } else {
        await luckyWheelApi.adminCreatePrize(payload)
        notify('已新增奖项', 'success')
      }
      setPrizeModalOpen(false)
      await loadPrizes()
    } catch (error) {
      notifyAdminError(error, '保存奖项配置失败', notify)
    } finally {
      setPrizeSaving(false)
    }
  }

  const handleTogglePrizeEnabled = async (prize: AdminLuckyWheelPrize) => {
    if (togglingPrizeIdsRef.current.has(prize.id)) return
    togglingPrizeIdsRef.current.add(prize.id)
    setTogglingPrizeIds((prev) => ({ ...prev, [prize.id]: true }))
    try {
      await luckyWheelApi.adminUpdatePrize(prize.id, {
        name: prize.name,
        prizeType: prize.prizeType,
        description: prize.description || undefined,
        weight: prize.weight,
        totalStock: prize.totalStock,
        remainingStock: prize.remainingStock,
        provider: prize.provider || undefined,
        baseUrl: prize.baseUrl || undefined,
        modelName: prize.modelName || undefined,
        channelId: prize.channelId || null,
        tokenAmount: prize.tokenAmount,
        enabled: !prize.enabled,
        sortOrder: prize.sortOrder,
      })
      notify(prize.enabled ? `已停用「${prize.name}」` : `已启用「${prize.name}」`, 'success')
      await loadPrizes()
    } catch (error) {
      notifyAdminError(error, '切换启用状态失败', notify)
    } finally {
      togglingPrizeIdsRef.current.delete(prize.id)
      setTogglingPrizeIds((prev) => {
        const next = { ...prev }
        delete next[prize.id]
        return next
      })
    }
  }

  const handleDeletePrize = async () => {
    if (!deleteTarget) return
    setDeletingPrize(true)
    try {
      await luckyWheelApi.adminDeletePrize(deleteTarget.id)
      notify(`已删除奖项「${deleteTarget.name}」`, 'success')
      setDeleteTarget(null)
      await loadPrizes()
    } catch (error) {
      notifyAdminError(error, '删除奖项失败', notify)
    } finally {
      setDeletingPrize(false)
    }
  }

  const parsedImportKeys = useMemo(
    () =>
      importRawKeys
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter((line) => line.length > 0),
    [importRawKeys]
  )

  const handleImportKeysSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!importTarget) return
    if (parsedImportKeys.length === 0) {
      notify('请输入至少一个非空 API Key（每行一个）', 'warning')
      return
    }
    if (parsedImportKeys.length > 500) {
      notify('单次最多导入 500 个 API Key，请分批导入', 'warning')
      return
    }
    setImportingKeys(true)
    try {
      const res = await luckyWheelApi.adminImportKeys(importTarget.id, parsedImportKeys)
      notify(
        `导入完成：成功 ${res.importedCount} 个${res.skippedCount > 0 ? `，跳过 ${res.skippedCount} 个` : ''}，当前可用 ${res.availableCount} 个`,
        'success'
      )
      setImportTarget(null)
      setImportRawKeys('')
      await loadPrizes()
    } catch (error) {
      notifyAdminError(error, '批量导入 Key 池失败', notify)
    } finally {
      setImportingKeys(false)
    }
  }

  const spinItems = spinPage?.items ?? []
  const pendingCount = spinPage?.pendingCount ?? 0

  return (
    <div className="space-y-4">
      {/* 顶部子标签切换栏 */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="inline-flex items-center gap-1 p-1 rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
          <button
            type="button"
            onClick={() => setSubTab('spins')}
            className={[
              'inline-flex items-center gap-2 px-3.5 py-1.5 rounded-lg text-xs font-medium transition-colors cursor-pointer',
              subTab === 'spins'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            <FiMail className="w-3.5 h-3.5" />
            <span>中奖记录与发奖</span>
            {pendingCount > 0 && (
              <Badge variant="amber" size="sm" pill>
                {pendingCount} 待发
              </Badge>
            )}
          </button>
          <button
            type="button"
            onClick={() => setSubTab('prizes')}
            className={[
              'inline-flex items-center gap-2 px-3.5 py-1.5 rounded-lg text-xs font-medium transition-colors cursor-pointer',
              subTab === 'prizes'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            <FiGift className="w-3.5 h-3.5" />
            <span>奖品与概率配置</span>
            <Badge variant="neutral" size="sm" pill>
              {prizes.length}
            </Badge>
          </button>
          <button
            type="button"
            onClick={() => setSubTab('grants')}
            className={[
              'inline-flex items-center gap-2 px-3.5 py-1.5 rounded-lg text-xs font-medium transition-colors cursor-pointer',
              subTab === 'grants'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            <FiShield className="w-3.5 h-3.5" />
            <span>赞助通道与额度账本</span>
            {channels.length > 0 && (
              <Badge variant="sage" size="sm" pill>
                {channels.length}
              </Badge>
            )}
          </button>
        </div>

        <div className="flex items-center gap-2">
          {subTab === 'prizes' && (
            <Button variant="primary" size="sm" icon={<FiPlus />} onClick={openCreatePrizeModal}>
              新增奖项
            </Button>
          )}
          {subTab !== 'grants' && (
            <Button
              variant="secondary"
              size="sm"
              icon={<FiRefreshCw />}
              loading={subTab === 'spins' ? spinsLoading : prizesLoading}
              onClick={() => {
                if (subTab === 'spins') {
                  void loadSpins(spinPage?.page ?? 1, spinFilter)
                } else {
                  void loadPrizes()
                }
              }}
            >
              刷新
            </Button>
          )}
        </div>
      </div>

      {/* 子页签 1：中奖记录与发奖 */}
      {subTab === 'spins' && (
        <Card padding="none" className="overflow-hidden">
          <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
            <div className="flex flex-wrap items-center gap-2">
              <h2 className="text-sm font-semibold text-[var(--text-primary)]">中奖记录与信封发奖</h2>
              <div className="flex items-center gap-1.5 ml-1">
                {SPIN_FILTER_OPTIONS.map((opt) => (
                  <button
                    key={opt.value}
                    type="button"
                    onClick={() => handleSpinFilterChange(opt.value)}
                    className={[
                      'px-2.5 py-1 rounded-md text-xs font-medium transition-colors cursor-pointer',
                      spinFilter === opt.value
                        ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border border-[var(--accent-primary-border)]'
                        : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] border border-transparent',
                    ].join(' ')}
                  >
                    {opt.label}
                    {opt.value === 'PENDING' && pendingCount > 0 ? ` (${pendingCount})` : ''}
                  </button>
                ))}
              </div>
            </div>
            {spinPage && (
              <Badge variant="neutral" size="sm">
                共 {spinPage.total} 条
              </Badge>
            )}
          </div>

          {spinItems.length === 0 && !spinsLoading ? (
            <p className="py-12 text-center text-sm text-[var(--text-muted)]">
              {spinFilter === 'PENDING' ? '当前暂无待发奖记录' : '暂无抽奖记录'}
            </p>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-left text-sm">
                <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
                  <tr>
                    <th className="py-2.5 pl-5 pr-4 font-medium">用户</th>
                    <th className="py-2.5 pr-4 font-medium">中奖奖项</th>
                    <th className="py-2.5 pr-4 font-medium">额度</th>
                    <th className="py-2.5 pr-4 font-medium">抽奖时间</th>
                    <th className="py-2.5 pr-4 font-medium">客户端 IP</th>
                    <th className="py-2.5 pr-4 font-medium">发奖状态</th>
                    <th className="py-2.5 pr-5 font-medium text-right">操作</th>
                  </tr>
                </thead>
                <tbody
                  className={`divide-y divide-[var(--border-subtle)] tabular-nums transition-opacity ${
                    spinsLoading && spinItems.length > 0 ? 'opacity-60' : ''
                  }`}
                >
                  {spinsLoading && spinItems.length === 0 ? (
                    <tr>
                      <td
                        colSpan={7}
                        className="py-12 text-center text-sm text-[var(--text-muted)]"
                      >
                        加载中…
                      </td>
                    </tr>
                  ) : (
                    spinItems.map((row) => (
                      <tr
                        key={row.id}
                        className="hover:bg-[var(--surface-subtle)]/40 transition-colors duration-100"
                      >
                        <td className="py-3 pl-5 pr-4">
                          <div
                            className="font-medium text-[var(--text-primary)] truncate max-w-[220px]"
                            title={row.userEmail || row.userId}
                          >
                            {row.userEmail || row.userId}
                          </div>
                          {row.userDisplayName && (
                            <div
                              className="text-xs text-[var(--text-muted)] truncate max-w-[220px]"
                              title={row.userDisplayName}
                            >
                              {row.userDisplayName}
                            </div>
                          )}
                        </td>
                        <td className="py-3 pr-4">
                          <span
                            className="block font-medium text-[var(--text-primary)] truncate max-w-[180px]"
                            title={row.prizeName}
                          >
                            {row.prizeName}
                          </span>
                        </td>
                        <td className="py-3 pr-4 font-mono text-xs text-[var(--text-secondary)]">
                          {formatWheelTokens(row.tokenAmount)}
                        </td>
                        <td className="whitespace-nowrap py-3 pr-4 text-xs text-[var(--text-secondary)]">
                          {formatDate(row.createdAt)}
                        </td>
                        <td className="py-3 pr-4 font-mono text-xs text-[var(--text-secondary)]">
                          {row.clientIp || '—'}
                        </td>
                        <td className="py-3 pr-4">
                          <Badge variant={fulfillmentVariant(row.fulfillmentStatus)} size="sm" dot>
                            {fulfillmentLabel(row.fulfillmentStatus)}
                          </Badge>
                        </td>
                        <td className="py-3 pr-5 text-right whitespace-nowrap">
                          {row.fulfillmentStatus === 'PENDING' ? (
                            <Button
                              variant="primary"
                              size="sm"
                              icon={<FiMail className="w-3.5 h-3.5" />}
                              onClick={() => openFulfillModal(row)}
                            >
                              通过信封发奖
                            </Button>
                          ) : row.fulfillmentStatus === 'FULFILLED' ? (
                            <span className="inline-flex items-center gap-1.5 text-xs text-[var(--accent-sage)]">
                              <FiCheck className="w-3.5 h-3.5" />
                              {row.grantId && (
                                <Badge variant="sage" size="sm" pill>
                                  托管额度
                                </Badge>
                              )}
                              {row.fulfilledAt ? `已于 ${formatDate(row.fulfilledAt)} 发放` : '已信封送达'}
                            </span>
                          ) : (
                            <span className="text-xs text-[var(--text-muted)]">—</span>
                          )}
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          )}

          {spinPage && spinPage.totalPages > 0 && (
            <Pager
              pageInfo={spinPage}
              loading={spinsLoading}
              onPage={(next) => void loadSpins(next, spinFilter)}
            />
          )}
        </Card>
      )}

      {/* 子页签 2：奖品与概率配置 */}
      {subTab === 'prizes' && (
        <Card padding="none" className="overflow-hidden">
          <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
            <div className="flex flex-wrap items-center gap-2.5">
              <h2 className="text-sm font-semibold text-[var(--text-primary)]">奖品与权重概率配置</h2>
              <Badge variant={totalEnabledWeight > 0 ? 'sage' : 'danger'} size="sm">
                已启用总权重：{totalEnabledWeight}
              </Badge>
              <span className="text-xs text-[var(--text-muted)]">
                概率由启用奖项的权重占比自动换算；未配 Key 池与共享 Key 时默认进入「待发奖」队列
              </span>
            </div>
          </div>

          {prizes.length === 0 && !prizesLoading ? (
            <p className="py-12 text-center text-sm text-[var(--text-muted)]">暂无奖项配置</p>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-left text-sm">
                <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
                  <tr>
                    <th className="py-2.5 pl-5 pr-3 font-medium">排序</th>
                    <th className="py-2.5 pr-4 font-medium">奖项名称</th>
                    <th className="py-2.5 pr-4 font-medium">额度</th>
                    <th className="py-2.5 pr-4 font-medium">权重 / 实时概率</th>
                    <th className="py-2.5 pr-4 font-medium">库存</th>
                    <th className="py-2.5 pr-4 font-medium">自动发奖源</th>
                    <th className="py-2.5 pr-4 font-medium">状态</th>
                    <th className="py-2.5 pr-5 font-medium text-right">操作</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-[var(--border-subtle)] tabular-nums">
                  {prizesLoading && prizes.length === 0 ? (
                    <tr>
                      <td
                        colSpan={8}
                        className="py-12 text-center text-sm text-[var(--text-muted)]"
                      >
                        加载中…
                      </td>
                    </tr>
                  ) : (
                    prizes.map((p) => {
                      const liveProb =
                        p.enabled && totalEnabledWeight > 0
                          ? Math.round((p.weight * 10000) / totalEnabledWeight) / 100
                          : 0
                      const isToggling = Boolean(togglingPrizeIds[p.id])
                      return (
                        <tr
                          key={p.id}
                          className={[
                            'hover:bg-[var(--surface-subtle)]/40 transition-colors duration-100',
                            !p.enabled ? 'opacity-60' : '',
                          ].join(' ')}
                        >
                          <td className="py-3 pl-5 pr-3 font-mono text-xs text-[var(--text-muted)]">
                            #{p.sortOrder}
                          </td>
                          <td className="py-3 pr-4">
                            <div className="flex items-center gap-2">
                              <span
                                className="font-medium text-[var(--text-primary)] truncate max-w-[180px]"
                                title={p.name}
                              >
                                {p.name}
                              </span>
                              <Badge
                                variant={p.prizeType === 'THANKS' ? 'neutral' : 'slate'}
                                size="sm"
                              >
                                {prizeTypeLabel(p.prizeType)}
                              </Badge>
                            </div>
                            {p.description && (
                              <div className="mt-0.5 text-xs text-[var(--text-muted)] line-clamp-1 max-w-[260px]">
                                {p.description}
                              </div>
                            )}
                          </td>
                          <td className="py-3 pr-4 font-mono text-xs text-[var(--text-primary)]">
                            {formatWheelTokens(p.tokenAmount)}
                          </td>
                          <td className="py-3 pr-4">
                            <div className="flex items-center gap-2">
                              <span className="font-mono text-xs text-[var(--text-primary)]">
                                {p.weight}
                              </span>
                              <Badge variant={p.enabled ? 'accent' : 'neutral'} size="sm">
                                {liveProb}%
                              </Badge>
                            </div>
                          </td>
                          <td className="py-3 pr-4 text-xs text-[var(--text-secondary)]">
                            {p.totalStock < 0 ? '无限' : `${p.remainingStock} / ${p.totalStock}`}
                          </td>
                          <td className="py-3 pr-4 text-xs">
                            {p.prizeType === 'THANKS' ? (
                              <span className="text-[var(--text-muted)]">无需发奖</span>
                            ) : (
                              <div className="space-y-0.5">
                                {p.channelId && (
                                  <div className="flex items-center gap-1">
                                    <Badge variant="sage" size="sm" pill>
                                      托管通道 · {channelNameById.get(p.channelId) || '已绑定'}
                                    </Badge>
                                  </div>
                                )}
                                <div className="text-[var(--text-secondary)]">
                                  Key 池：
                                  <span className="font-mono font-medium text-[var(--text-primary)]">
                                    {p.poolAvailableCount}
                                  </span>
                                  <span className="text-[var(--text-muted)]">
                                    {' '}
                                    / {p.poolTotalCount}
                                  </span>
                                </div>
                                {p.hasSharedApiKey ? (
                                  <div className="text-[11px] font-mono text-[var(--accent-sage)]">
                                    兜底 Key：{p.sharedApiKeyMask}
                                  </div>
                                ) : !p.channelId && p.poolAvailableCount === 0 ? (
                                  <div className="text-[11px] text-[var(--text-muted)]">
                                    手动信封发奖
                                  </div>
                                ) : null}
                              </div>
                            )}
                          </td>
                          <td className="py-3 pr-4">
                            <button
                              type="button"
                              disabled={isToggling}
                              onClick={() => void handleTogglePrizeEnabled(p)}
                              className="cursor-pointer disabled:opacity-50 disabled:cursor-wait"
                              title={isToggling ? '更新中…' : p.enabled ? '点击停用' : '点击启用'}
                            >
                              <Badge variant={p.enabled ? 'sage' : 'neutral'} size="sm" dot>
                                {isToggling ? '切换中…' : p.enabled ? '启用中' : '已停用'}
                              </Badge>
                            </button>
                          </td>
                          <td className="py-3 pr-5 text-right whitespace-nowrap">
                            <div className="inline-flex items-center gap-1.5">
                              {p.prizeType !== 'THANKS' && (
                                <Button
                                  variant="secondary"
                                  size="sm"
                                  icon={<FiUpload className="w-3.5 h-3.5" />}
                                  onClick={() => {
                                    setImportTarget(p)
                                    setImportRawKeys('')
                                  }}
                                >
                                  导入 Key 池
                                </Button>
                              )}
                              <Button
                                variant="ghost"
                                size="sm"
                                icon={<FiEdit2 className="w-3.5 h-3.5" />}
                                onClick={() => openEditPrizeModal(p)}
                              >
                                编辑
                              </Button>
                              <Button
                                variant="ghost"
                                size="sm"
                                icon={<FiTrash2 className="w-3.5 h-3.5 text-[var(--accent-danger)]" />}
                                aria-label={`删除奖项 ${p.name}`}
                                onClick={() => setDeleteTarget(p)}
                              />
                            </div>
                          </td>
                        </tr>
                      )
                    })
                  )}
                </tbody>
              </table>
            </div>
          )}
        </Card>
      )}

      {/* 子页签 3：平台赞助通道与用户托管额度账本 */}
      {subTab === 'grants' && (
        <AdminTokenGrantsPanel onChannelsChanged={setChannels} />
      )}

      {/* 弹窗 1：通过信封发奖（默认平台托管 Token 额度，兼容手填外部独立子 Key） */}
      <AdminModal
        open={Boolean(fulfillTarget)}
        title="通过信封发奖"
        subtitle={
          fulfillTarget ? (
            <>
              收件人：{fulfillTarget.userEmail || fulfillTarget.userId} · 奖项：
              <strong className="text-[var(--text-primary)]">{fulfillTarget.prizeName}</strong>
            </>
          ) : undefined
        }
        icon={<FiMail className="w-4 h-4" />}
        size="md"
        closeDisabled={fulfillSubmitting}
        closeAriaLabel="关闭发奖弹窗"
        onClose={() => setFulfillTarget(null)}
        onSubmit={handleFulfillSubmit}
        noValidate
        bodyClassName="space-y-4"
        footer={
          <>
            <Button
              variant="secondary"
              size="md"
              disabled={fulfillSubmitting}
              onClick={() => setFulfillTarget(null)}
            >
              取消
            </Button>
            <Button
              type="submit"
              variant="primary"
              size="md"
              loading={fulfillSubmitting}
              disabled={fulfillForm.fulfillMode === 'MANAGED_GRANT' && enabledChannels.length === 0}
              icon={<FiMail className="w-4 h-4" />}
            >
              {fulfillForm.fulfillMode === 'MANAGED_GRANT'
                ? '签发托管额度并投递信封'
                : '确认发奖并投递信封'}
            </Button>
          </>
        }
      >
        {/* 发奖模式切换 */}
        <div className="grid grid-cols-2 gap-1.5 p-1 rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
          <button
            type="button"
            onClick={() => setFulfillForm((prev) => ({ ...prev, fulfillMode: 'MANAGED_GRANT' }))}
            className={[
              'px-3 py-1.5 rounded-lg text-xs font-medium transition-colors cursor-pointer',
              fulfillForm.fulfillMode === 'MANAGED_GRANT'
                ? 'bg-[var(--surface-card)] text-[var(--accent-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            托管 Token 额度（推荐）
          </button>
          <button
            type="button"
            onClick={() => setFulfillForm((prev) => ({ ...prev, fulfillMode: 'API_KEY' }))}
            className={[
              'px-3 py-1.5 rounded-lg text-xs font-medium transition-colors cursor-pointer',
              fulfillForm.fulfillMode === 'API_KEY'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            手填外部独立子 Key
          </button>
        </div>

        {fulfillForm.fulfillMode === 'MANAGED_GRANT' ? (
          <>
            {enabledChannels.length === 0 ? (
              <div className="rounded-xl p-3.5 bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)] space-y-2">
                <p className="font-medium">尚未配置可用的平台赞助通道</p>
                <p className="opacity-90">
                  托管额度由后端使用你的赞助主 Key 代发请求并按量自动扣减，需先在「赞助通道与额度账本」中录入至少一个上游通道。
                </p>
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={() => {
                    setFulfillTarget(null)
                    setSubTab('grants')
                  }}
                >
                  去配置赞助通道 →
                </Button>
              </div>
            ) : (
              <>
                <div>
                  <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                    绑定平台赞助通道 <span className="text-[var(--accent-danger)]">*</span>
                  </label>
                  <select
                    value={fulfillForm.channelId}
                    onChange={(e) =>
                      setFulfillForm((prev) => ({ ...prev, channelId: e.target.value }))
                    }
                    className={ADMIN_SELECT_CLASS}
                  >
                    {enabledChannels.map((c) => (
                      <option key={c.id} value={c.id}>
                        {c.name} · {c.defaultModel}
                        {c.isDefault ? '（默认）' : ''}
                      </option>
                    ))}
                  </select>
                  <p className="mt-1 text-[11px] text-[var(--text-muted)]">
                    主 API Key 仅存放在服务端加密通道池，用户领取后直接在工作台调用并按实际消耗自动扣减。
                  </p>
                </div>

                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
                  <div>
                    <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                      发放 Token 额度 <span className="text-[var(--accent-danger)]">*</span>
                    </label>
                    <div className="relative">
                      <input
                        type="number"
                        min={1}
                        required
                        value={fulfillForm.tokenAmount}
                        onChange={(e) =>
                          setFulfillForm((prev) => ({ ...prev, tokenAmount: e.target.value }))
                        }
                        className={`${ADMIN_INPUT_CLASS} pr-24 font-mono tabular-nums`}
                      />
                      {/^\d+$/.test(fulfillForm.tokenAmount.trim()) &&
                        Number.parseInt(fulfillForm.tokenAmount.trim(), 10) > 0 && (
                          <span className="pointer-events-none absolute right-2 top-1/2 -translate-y-1/2 px-1.5 py-0.5 rounded bg-[var(--surface-subtle)] text-[11px] font-mono text-[var(--text-secondary)] tabular-nums">
                            = {formatGrantTokens(Number.parseInt(fulfillForm.tokenAmount.trim(), 10))}
                          </span>
                        )}
                    </div>
                  </div>
                  <div>
                    <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                      有效天数（留空长期有效）
                    </label>
                    <input
                      type="number"
                      min={1}
                      placeholder="如 30"
                      value={fulfillForm.expiresInDays}
                      onChange={(e) =>
                        setFulfillForm((prev) => ({ ...prev, expiresInDays: e.target.value }))
                      }
                      className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
                    />
                  </div>
                </div>
              </>
            )}
          </>
        ) : (
          <>
            {/* 常用厂商预设一键填充 */}
            <div>
              <span className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                快捷厂商预设（可选）
              </span>
              <div className="flex flex-wrap gap-1.5">
                {PROVIDER_PRESETS.map((preset) => {
                  const active = fulfillForm.provider === preset.provider
                  return (
                    <button
                      key={preset.provider}
                      type="button"
                      aria-pressed={active}
                      onClick={() =>
                        setFulfillForm((prev) => ({
                          ...prev,
                          provider: preset.provider,
                          baseUrl: preset.baseUrl || prev.baseUrl,
                          modelName: preset.modelName || prev.modelName,
                        }))
                      }
                      className={[
                        'px-2.5 py-1 rounded-lg text-xs font-medium border transition-colors cursor-pointer',
                        active
                          ? 'bg-[var(--accent-primary)] text-[var(--text-inverse)] border-[var(--accent-primary)] shadow-[var(--shadow-card)]'
                          : 'border-[var(--border-default)] bg-[var(--surface-elevated)] hover:bg-[var(--surface-subtle)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                      ].join(' ')}
                    >
                      {preset.label}
                    </button>
                  )
                })}
              </div>
            </div>

            <div>
              <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                API Key <span className="text-[var(--accent-danger)]">*</span>
              </label>
              <input
                type="text"
                required
                autoFocus
                placeholder="sk-..."
                value={fulfillForm.apiKey}
                onChange={(e) => setFulfillForm((prev) => ({ ...prev, apiKey: e.target.value }))}
                className={`${ADMIN_INPUT_CLASS} font-mono`}
              />
              <p className="mt-1 text-[11px] text-[var(--text-muted)]">
                适合第三方网关（如 One API / New API）预先限额的独立子 Key，经 AES-256-GCM 加密写入信封。
              </p>
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
              <div>
                <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                  Provider
                </label>
                <input
                  type="text"
                  placeholder="如 deepseek / openai"
                  value={fulfillForm.provider}
                  onChange={(e) =>
                    setFulfillForm((prev) => ({ ...prev, provider: e.target.value }))
                  }
                  className={ADMIN_INPUT_CLASS}
                />
              </div>
              <div>
                <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                  推荐模型（Model）
                </label>
                <input
                  type="text"
                  placeholder="如 deepseek-chat"
                  value={fulfillForm.modelName}
                  onChange={(e) =>
                    setFulfillForm((prev) => ({ ...prev, modelName: e.target.value }))
                  }
                  className={ADMIN_INPUT_CLASS}
                />
              </div>
            </div>

            <div>
              <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
                Base URL（可选）
              </label>
              <input
                type="text"
                placeholder="https://api.deepseek.com/v1"
                value={fulfillForm.baseUrl}
                onChange={(e) => setFulfillForm((prev) => ({ ...prev, baseUrl: e.target.value }))}
                className={`${ADMIN_INPUT_CLASS} font-mono`}
              />
            </div>
          </>
        )}

        <div>
          <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
            自定义附言（可选）
          </label>
          <textarea
            rows={3}
            placeholder="例如：感谢体验 DevKnowledge，点击「一键领取并启用」即可在工作台直接使用~"
            value={fulfillForm.customMessage}
            onChange={(e) =>
              setFulfillForm((prev) => ({ ...prev, customMessage: e.target.value }))
            }
            className={ADMIN_TEXTAREA_CLASS}
          />
        </div>
      </AdminModal>

      {/* 弹窗 2：新增 / 编辑奖项 */}
      <AdminModal
        open={prizeModalOpen}
        title={editingPrize ? `编辑奖项：${editingPrize.name}` : '新增转盘奖项'}
        subtitle="调整权重将自动按已启用奖项总权重实时换算中奖概率"
        icon={<FiGift className="w-4 h-4" />}
        size="lg"
        closeDisabled={prizeSaving}
        closeAriaLabel="关闭奖项表单"
        onClose={() => setPrizeModalOpen(false)}
        onSubmit={handleSavePrize}
        bodyClassName="space-y-4"
        footer={
          <>
            <Button
              variant="secondary"
              size="md"
              disabled={prizeSaving}
              onClick={() => setPrizeModalOpen(false)}
            >
              取消
            </Button>
            <Button type="submit" variant="primary" size="md" loading={prizeSaving}>
              {editingPrize ? '保存修改' : '创建奖项'}
            </Button>
          </>
        }
      >
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              奖项名称 <span className="text-[var(--accent-danger)]">*</span>
            </label>
            <input
              type="text"
              required
              value={prizeForm.name}
              onChange={(e) => setPrizeForm((prev) => ({ ...prev, name: e.target.value }))}
              placeholder="如 1M 进阶额度"
              className={ADMIN_INPUT_CLASS}
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              奖项类型
            </label>
            <select
              value={prizeForm.prizeType}
              onChange={(e) =>
                setPrizeForm((prev) => ({
                  ...prev,
                  prizeType: e.target.value as LuckyWheelPrizeType,
                }))
              }
              className={ADMIN_SELECT_CLASS}
            >
              {PRIZE_TYPE_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </div>
        </div>

        <div>
          <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
            奖项说明
          </label>
          <input
            type="text"
            value={prizeForm.description}
            onChange={(e) => setPrizeForm((prev) => ({ ...prev, description: e.target.value }))}
            placeholder="简要展示给用户的奖项说明"
            className={ADMIN_INPUT_CLASS}
          />
        </div>

        <div className="grid grid-cols-1 sm:grid-cols-3 gap-3.5">
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              权重（预估 {previewProbability}%）
            </label>
            <input
              type="number"
              min={0}
              max={100000}
              required
              value={prizeForm.weight}
              onChange={(e) => setPrizeForm((prev) => ({ ...prev, weight: e.target.value }))}
              className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              Token 额度
            </label>
            <input
              type="number"
              min={0}
              disabled={prizeForm.prizeType === 'THANKS'}
              value={prizeForm.prizeType === 'THANKS' ? '0' : prizeForm.tokenAmount}
              onChange={(e) => setPrizeForm((prev) => ({ ...prev, tokenAmount: e.target.value }))}
              className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              转盘排序
            </label>
            <input
              type="number"
              value={prizeForm.sortOrder}
              onChange={(e) => setPrizeForm((prev) => ({ ...prev, sortOrder: e.target.value }))}
              className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
            />
          </div>
        </div>

        {/* 库存设置 */}
        <div className="rounded-xl p-3.5 bg-[var(--surface-elevated)] border border-[var(--border-subtle)] space-y-3">
          <div className="flex items-center justify-between">
            <span className="text-xs font-medium text-[var(--text-primary)]">库存控制</span>
            <label className="inline-flex items-center gap-2 text-xs text-[var(--text-secondary)] cursor-pointer">
              <input
                type="checkbox"
                checked={prizeForm.unlimitedStock}
                onChange={(e) =>
                  setPrizeForm((prev) => ({ ...prev, unlimitedStock: e.target.checked }))
                }
                className="accent-[var(--accent-primary)] cursor-pointer"
              />
              不限量库存（-1）
            </label>
          </div>
          {!prizeForm.unlimitedStock && (
            <div className="grid grid-cols-2 gap-3">
              <div>
                <label className="block text-xs text-[var(--text-secondary)] mb-1">总库存</label>
                <input
                  type="number"
                  min={0}
                  value={prizeForm.totalStock}
                  onChange={(e) => setPrizeForm((prev) => ({ ...prev, totalStock: e.target.value }))}
                  className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
                />
              </div>
              <div>
                <label className="block text-xs text-[var(--text-secondary)] mb-1">剩余库存</label>
                <input
                  type="number"
                  min={0}
                  value={prizeForm.remainingStock}
                  onChange={(e) =>
                    setPrizeForm((prev) => ({ ...prev, remainingStock: e.target.value }))
                  }
                  className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
                />
              </div>
            </div>
          )}
        </div>

        {/* 可选自动发奖配置：支持绑定平台赞助通道自动发托管额度，或兼容旧版兜底共享 Key */}
        {prizeForm.prizeType !== 'THANKS' && (
          <div className="rounded-xl p-3.5 bg-[var(--surface-elevated)] border border-[var(--border-subtle)] space-y-3">
            <div className="flex items-center gap-1.5 text-xs font-medium text-[var(--text-primary)]">
              <FiKey className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
              <span>可选自动发奖配置（留空则走人工信封发奖）</span>
            </div>
            <div>
              <label className="block text-[11px] font-medium text-[var(--text-secondary)] mb-1">
                绑定平台赞助通道（抽中后自动发放托管额度，不暴露主 Key）
              </label>
              <select
                value={prizeForm.channelId}
                onChange={(e) => setPrizeForm((prev) => ({ ...prev, channelId: e.target.value }))}
                className={`${ADMIN_SELECT_CLASS} text-xs`}
              >
                <option value="">不自动发放托管额度（走待审核人工发奖）</option>
                {enabledChannels.map((ch) => (
                  <option key={ch.id} value={ch.id}>
                    {ch.name} · {ch.defaultModel}
                  </option>
                ))}
              </select>
            </div>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <input
                type="text"
                placeholder="Provider（如 deepseek）"
                value={prizeForm.provider}
                onChange={(e) => setPrizeForm((prev) => ({ ...prev, provider: e.target.value }))}
                className={`${ADMIN_INPUT_CLASS} text-xs`}
              />
              <input
                type="text"
                placeholder="推荐模型（如 deepseek-chat）"
                value={prizeForm.modelName}
                onChange={(e) => setPrizeForm((prev) => ({ ...prev, modelName: e.target.value }))}
                className={`${ADMIN_INPUT_CLASS} text-xs`}
              />
            </div>
            <input
              type="text"
              placeholder="Base URL（如 https://api.deepseek.com/v1）"
              value={prizeForm.baseUrl}
              onChange={(e) => setPrizeForm((prev) => ({ ...prev, baseUrl: e.target.value }))}
              className={`${ADMIN_INPUT_CLASS} text-xs font-mono`}
            />
            <div>
              <input
                type="text"
                placeholder={
                  editingPrize?.hasSharedApiKey
                    ? `已配置共享 Key（${editingPrize.sharedApiKeyMask}），留空保持不变`
                    : '可选兜底共享 API Key（不填则优先用 Key 池或转人工发奖）'
                }
                disabled={prizeForm.clearApiKey}
                value={prizeForm.apiKey}
                onChange={(e) => setPrizeForm((prev) => ({ ...prev, apiKey: e.target.value }))}
                className={`${ADMIN_INPUT_CLASS} text-xs font-mono`}
              />
              {editingPrize?.hasSharedApiKey && (
                <label className="mt-1.5 inline-flex items-center gap-1.5 text-xs text-[var(--text-secondary)] cursor-pointer">
                  <input
                    type="checkbox"
                    checked={prizeForm.clearApiKey}
                    onChange={(e) =>
                      setPrizeForm((prev) => ({
                        ...prev,
                        clearApiKey: e.target.checked,
                        apiKey: e.target.checked ? '' : prev.apiKey,
                      }))
                    }
                    className="accent-[var(--accent-primary)] cursor-pointer"
                  />
                  清空现有兜底共享 API Key
                </label>
              )}
            </div>
          </div>
        )}

        <label className="inline-flex items-center gap-2 text-xs text-[var(--text-primary)] cursor-pointer">
          <input
            type="checkbox"
            checked={prizeForm.enabled}
            onChange={(e) => setPrizeForm((prev) => ({ ...prev, enabled: e.target.checked }))}
            className="accent-[var(--accent-primary)] cursor-pointer"
          />
          启用该奖项（展示于前端转盘并参与抽奖）
        </label>
      </AdminModal>

      {/* 弹窗 3：批量导入独立 API Key 池 */}
      <AdminModal
        open={Boolean(importTarget)}
        title={importTarget ? `批量导入 Key 池 · ${importTarget.name}` : '批量导入 Key 池'}
        subtitle="导入后中奖时将按 FIFO 自动锁取 1 个可用 Key 并通过信封立即发放"
        icon={<FiUpload className="w-4 h-4" />}
        size="md"
        closeDisabled={importingKeys}
        closeAriaLabel="关闭导入弹窗"
        onClose={() => setImportTarget(null)}
        onSubmit={handleImportKeysSubmit}
        bodyClassName="space-y-4"
        footer={
          <>
            <Button
              variant="secondary"
              size="md"
              disabled={importingKeys}
              onClick={() => setImportTarget(null)}
            >
              取消
            </Button>
            <Button
              type="submit"
              variant="primary"
              size="md"
              loading={importingKeys}
              icon={<FiUpload className="w-3.5 h-3.5" />}
            >
              开始加密导入
            </Button>
          </>
        }
      >
        <div>
          <div className="flex items-center justify-between mb-1.5">
            <label className="text-xs font-medium text-[var(--text-primary)]">
              API Key 列表（每行 1 个，单次最多 500 个）
            </label>
            <span
              className={[
                'text-xs tabular-nums',
                parsedImportKeys.length > 500
                  ? 'text-[var(--accent-danger)] font-medium'
                  : 'text-[var(--text-muted)]',
              ].join(' ')}
            >
              已识别 {parsedImportKeys.length} 行
            </span>
          </div>
          <textarea
            rows={7}
            autoFocus
            placeholder={'sk-xxxx1111\nsk-xxxx2222\nsk-xxxx3333'}
            value={importRawKeys}
            onChange={(e) => setImportRawKeys(e.target.value)}
            className={`${ADMIN_TEXTAREA_CLASS} text-xs font-mono`}
          />
          <p className="mt-1.5 text-[11px] text-[var(--text-muted)]">
            所有 Key 均经 AES-256-GCM 加密落库，空行与批次内重复项自动跳过。
          </p>
        </div>
      </AdminModal>

      {/* 删除奖项确认弹窗 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="确认删除该奖项？"
        description={
          deleteTarget
            ? `删除「${deleteTarget.name}」会同步清理其未发放的 Key 池记录，历史中奖记录快照将保留不受影响。`
            : undefined
        }
        confirmText="确认删除"
        variant="danger"
        loading={deletingPrize}
        onConfirm={() => void handleDeletePrize()}
        onCancel={() => setDeleteTarget(null)}
      />
    </div>
  )
}
