import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  FiAlertCircle,
  FiCheckCircle,
  FiEdit2,
  FiGift,
  FiLayers,
  FiPauseCircle,
  FiPlayCircle,
  FiPlus,
  FiRefreshCw,
  FiSearch,
  FiShield,
  FiTrash2,
  FiUser,
  FiWifi,
  FiX,
} from 'react-icons/fi'
import { adminApi, type AdminPageResponse, type AdminUser } from '@/api/admin'
import {
  formatGrantTokens,
  grantStatusMeta,
  tokenGrantsApi,
  type AdminCreateGrantRequest,
  type AdminPlatformChannelRequest,
  type AdminTokenGrant,
  type PlatformAiChannel,
  type TokenGrantStatusFilter,
} from '@/api/tokenGrants'
import type { AiConfigTestResult } from '@/types/api'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { ADMIN_INPUT_CLASS, ADMIN_SELECT_CLASS, AdminModal } from './AdminModal'
import { Pager, formatDate, notifyAdminError } from './shared'

const GRANT_STATUS_FILTERS: { value: TokenGrantStatusFilter; label: string }[] = [
  { value: 'ALL', label: '全部' },
  { value: 'ACTIVE', label: '生效中' },
  { value: 'EXHAUSTED', label: '已用尽' },
  { value: 'REVOKED', label: '已停用' },
  { value: 'EXPIRED', label: '已过期' },
]

const TOKEN_PRESETS = [
  { label: '100K', value: 100_000 },
  { label: '200K', value: 200_000 },
  { label: '1M', value: 1_000_000 },
  { label: '5M', value: 5_000_000 },
  { label: '10M', value: 10_000_000 },
]

const CHANNEL_PRESETS = [
  { label: 'DeepSeek', provider: 'deepseek', baseUrl: 'https://api.deepseek.com/v1', defaultModel: 'deepseek-chat', models: 'deepseek-chat, deepseek-reasoner' },
  { label: 'OpenAI', provider: 'openai', baseUrl: 'https://api.openai.com/v1', defaultModel: 'gpt-4o-mini', models: 'gpt-4o-mini, gpt-4o' },
  { label: 'Anthropic', provider: 'anthropic', baseUrl: 'https://api.anthropic.com', defaultModel: 'claude-sonnet-4-20250514', models: 'claude-sonnet-4-20250514' },
  { label: '自定义兼容', provider: 'custom', baseUrl: '', defaultModel: '', models: '' },
]

interface ChannelFormState {
  name: string
  provider: string
  baseUrl: string
  apiKey: string
  defaultModel: string
  modelsText: string
  maxTokens: string
  enabled: boolean
  isDefault: boolean
}

function emptyChannelForm(): ChannelFormState {
  return {
    name: '',
    provider: 'deepseek',
    baseUrl: 'https://api.deepseek.com/v1',
    apiKey: '',
    defaultModel: 'deepseek-chat',
    modelsText: 'deepseek-chat',
    maxTokens: '8192',
    enabled: true,
    isDefault: false,
  }
}

function channelToForm(ch: PlatformAiChannel): ChannelFormState {
  return {
    name: ch.name,
    provider: ch.provider,
    baseUrl: ch.baseUrl,
    apiKey: '',
    defaultModel: ch.defaultModel,
    modelsText: (ch.models || [ch.defaultModel]).join(', '),
    maxTokens: String(ch.maxTokens || 8192),
    enabled: ch.enabled,
    isDefault: ch.isDefault,
  }
}

interface GrantFormErrors {
  user?: string
  channel?: string
  tokens?: string
  expiresInDays?: string
}

function parsePositiveInt(raw: string): number {
  const trimmed = raw.trim()
  if (!trimmed || !/^\d+$/.test(trimmed)) return Number.NaN
  const value = Number.parseInt(trimmed, 10)
  return value > 0 ? value : Number.NaN
}

function validateOptionalPositiveDays(raw: string): { valid: true; value?: number } | { valid: false; error: string } {
  const trimmed = raw.trim()
  if (!trimmed) return { valid: true, value: undefined }
  if (!/^-?\d+$/.test(trimmed)) {
    return { valid: false, error: '有效天数必须为正整数（留空表示长期有效）' }
  }
  const parsed = Number.parseInt(trimmed, 10)
  if (parsed <= 0) {
    return { valid: false, error: '有效天数必须大于 0（留空表示长期有效）' }
  }
  return { valid: true, value: parsed }
}

function getUserAvatarLabel(user: AdminUser): string {
  const source = (user.displayName || user.email || '?').trim()
  return source ? source.slice(0, 1).toUpperCase() : '?'
}

export interface AdminTokenGrantsPanelProps {
  /** 通道增删改后通知外层刷新下拉选项 */
  onChannelsChanged?: (channels: PlatformAiChannel[]) => void
}

/**
 * 后台 — 平台赞助 AI 通道池与用户托管 Token 额度账本面板。
 * 管理员在此录入自有上游主 API Key（AES-256-GCM 加密，永不暴露给普通用户），
 * 并对中奖/赠送用户的托管 Token 额度执行查看、手动发放、追加与启停风控。
 */
export function AdminTokenGrantsPanel({ onChannelsChanged }: AdminTokenGrantsPanelProps) {
  const { notify } = useNotify()

  // ==================== 平台赞助通道状态 ====================
  const [channels, setChannels] = useState<PlatformAiChannel[]>([])
  const [channelsLoading, setChannelsLoading] = useState(true)
  const [channelModalOpen, setChannelModalOpen] = useState(false)
  const [editingChannel, setEditingChannel] = useState<PlatformAiChannel | null>(null)
  const [channelForm, setChannelForm] = useState<ChannelFormState>(emptyChannelForm)
  const [channelSaving, setChannelSaving] = useState(false)
  const [testingChannelId, setTestingChannelId] = useState<string | null>(null)
  const [channelTestResults, setChannelTestResults] = useState<Record<string, AiConfigTestResult>>({})
  const [deleteChannelTarget, setDeleteChannelTarget] = useState<PlatformAiChannel | null>(null)
  const [deletingChannel, setDeletingChannel] = useState(false)

  // ==================== 用户额度账本状态 ====================
  const [grantFilter, setGrantFilter] = useState<TokenGrantStatusFilter>('ALL')
  const [keywordInput, setKeywordInput] = useState('')
  const [appliedKeyword, setAppliedKeyword] = useState('')
  const [grantPage, setGrantPage] = useState<AdminPageResponse<AdminTokenGrant> | null>(null)
  const [grantsLoading, setGrantsLoading] = useState(true)

  // 手动发放额度弹窗
  const [createGrantOpen, setCreateGrantOpen] = useState(false)
  const [userCandidates, setUserCandidates] = useState<AdminUser[]>([])
  const [userTotal, setUserTotal] = useState(0)
  const [userSearch, setUserSearch] = useState('')
  const [userSearchLoading, setUserSearchLoading] = useState(false)
  const [userSearchError, setUserSearchError] = useState<string | null>(null)
  const [selectedGrantUser, setSelectedGrantUser] = useState<AdminUser | null>(null)
  const [grantChannelId, setGrantChannelId] = useState('')
  const [grantName, setGrantName] = useState('')
  const [grantTotalTokens, setGrantTotalTokens] = useState('1000000')
  const [grantExpiresInDays, setGrantExpiresInDays] = useState('')
  const [grantNote, setGrantNote] = useState('')
  const [grantSendEnvelope, setGrantSendEnvelope] = useState(true)
  const [grantFormErrors, setGrantFormErrors] = useState<GrantFormErrors>({})
  const [grantSubmitting, setGrantSubmitting] = useState(false)
  const userSearchInputRef = useRef<HTMLInputElement | null>(null)
  const userSearchTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const userSearchSeqRef = useRef(0)

  // 追加额度弹窗
  const [topUpTarget, setTopUpTarget] = useState<AdminTokenGrant | null>(null)
  const [topUpAmount, setTopUpAmount] = useState('500000')
  const [topUpError, setTopUpError] = useState<string | null>(null)
  const [topUpSubmitting, setTopUpSubmitting] = useState(false)

  const [statusUpdatingId, setStatusUpdatingId] = useState<string | null>(null)
  const grantsSeqRef = useRef(0)
  const grantSubmittingRef = useRef(false)
  const topUpSubmittingRef = useRef(false)
  const statusUpdatingIdsRef = useRef<Set<string>>(new Set())

  // 使用 ref 持有外部回调，避免父组件传入非稳定引用时触发无限请求循环
  const onChannelsChangedRef = useRef(onChannelsChanged)
  useEffect(() => {
    onChannelsChangedRef.current = onChannelsChanged
  }, [onChannelsChanged])

  useEffect(() => {
    if (createGrantOpen) return
    if (userSearchTimerRef.current !== null) {
      clearTimeout(userSearchTimerRef.current)
      userSearchTimerRef.current = null
    }
    userSearchSeqRef.current += 1
  }, [createGrantOpen])

  useEffect(() => {
    return () => {
      if (userSearchTimerRef.current !== null) {
        clearTimeout(userSearchTimerRef.current)
        userSearchTimerRef.current = null
      }
      userSearchSeqRef.current += 1
    }
  }, [])

  const fetchGrantUserCandidates = useCallback((keyword: string) => {
    const seq = ++userSearchSeqRef.current
    setUserSearchLoading(true)
    setUserSearchError(null)
    adminApi
      .users(1, 50, keyword.trim() || undefined)
      .then((res) => {
        if (userSearchSeqRef.current !== seq) return
        const items = res.items || []
        setUserCandidates(items)
        setUserTotal(typeof res.total === 'number' ? res.total : items.length)
      })
      .catch((error) => {
        if (userSearchSeqRef.current !== seq) return
        setUserSearchError(error instanceof Error ? error.message : '加载用户列表失败')
      })
      .finally(() => {
        if (userSearchSeqRef.current === seq) {
          setUserSearchLoading(false)
        }
      })
  }, [])

  const scheduleGrantUserSearch = useCallback(
    (keyword: string, immediate = false) => {
      if (userSearchTimerRef.current !== null) {
        clearTimeout(userSearchTimerRef.current)
        userSearchTimerRef.current = null
      }
      if (immediate) {
        fetchGrantUserCandidates(keyword)
        return
      }
      userSearchTimerRef.current = setTimeout(() => {
        userSearchTimerRef.current = null
        fetchGrantUserCandidates(keyword)
      }, 250)
    },
    [fetchGrantUserCandidates]
  )

  const loadChannels = useCallback(async () => {
    setChannelsLoading(true)
    try {
      const list = await tokenGrantsApi.admin.listChannels()
      setChannels(list)
      onChannelsChangedRef.current?.(list)
    } catch (error) {
      notifyAdminError(error, '加载平台赞助通道失败', notify)
    } finally {
      setChannelsLoading(false)
    }
  }, [notify])

  const loadGrants = useCallback(
    async (page: number, status: TokenGrantStatusFilter, keyword: string) => {
      const seq = ++grantsSeqRef.current
      setGrantsLoading(true)
      try {
        const res = await tokenGrantsApi.admin.listGrants({
          status,
          keyword: keyword || undefined,
          page,
          size: 20,
        })
        if (grantsSeqRef.current !== seq) return
        setGrantPage(res)
      } catch (error) {
        if (grantsSeqRef.current === seq) {
          notifyAdminError(error, '加载用户额度账本失败', notify)
        }
      } finally {
        if (grantsSeqRef.current === seq) {
          setGrantsLoading(false)
        }
      }
    },
    [notify]
  )

  useEffect(() => {
    let cancelled = false
    tokenGrantsApi.admin
      .listChannels()
      .then((list) => {
        if (cancelled) return
        setChannels(list)
        onChannelsChangedRef.current?.(list)
      })
      .catch((error) => {
        if (!cancelled) notifyAdminError(error, '加载平台赞助通道失败', notify)
      })
      .finally(() => {
        if (!cancelled) setChannelsLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [notify])

  useEffect(() => {
    const seq = ++grantsSeqRef.current
    tokenGrantsApi.admin
      .listGrants({
        status: grantFilter,
        keyword: appliedKeyword || undefined,
        page: 1,
        size: 20,
      })
      .then((res) => {
        if (grantsSeqRef.current !== seq) return
        setGrantPage(res)
      })
      .catch((error) => {
        if (grantsSeqRef.current === seq) {
          notifyAdminError(error, '加载用户额度账本失败', notify)
        }
      })
      .finally(() => {
        if (grantsSeqRef.current === seq) {
          setGrantsLoading(false)
        }
      })
    return () => {
      grantsSeqRef.current += 1
    }
  }, [grantFilter, appliedKeyword, notify])

  const handleGrantFilterChange = (nextFilter: TokenGrantStatusFilter) => {
    if (nextFilter === grantFilter) return
    setGrantsLoading(true)
    setGrantFilter(nextFilter)
  }

  const handleGrantSearchSubmit = () => {
    const nextKw = keywordInput.trim()
    setGrantsLoading(true)
    if (nextKw === appliedKeyword) {
      void loadGrants(1, grantFilter, nextKw)
    } else {
      setAppliedKeyword(nextKw)
    }
  }

  const enabledChannels = useMemo(() => channels.filter((c) => c.enabled), [channels])

  const selectedGrantChannel = useMemo(
    () => enabledChannels.find((c) => c.id === grantChannelId) || enabledChannels[0] || null,
    [enabledChannels, grantChannelId]
  )

  const parsedGrantTokens = useMemo(() => parsePositiveInt(grantTotalTokens), [grantTotalTokens])
  const parsedTopUpTokens = useMemo(() => parsePositiveInt(topUpAmount), [topUpAmount])

  // ==================== 通道 CRUD 交互 ====================

  const openCreateChannel = () => {
    setEditingChannel(null)
    setChannelForm({
      ...emptyChannelForm(),
      isDefault: channels.length === 0,
    })
    setChannelModalOpen(true)
  }

  const openEditChannel = (ch: PlatformAiChannel) => {
    setEditingChannel(ch)
    setChannelForm(channelToForm(ch))
    setChannelModalOpen(true)
  }

  const handleSaveChannel = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!channelForm.name.trim() || !channelForm.baseUrl.trim() || !channelForm.defaultModel.trim()) {
      notify('请填写通道名称、Base URL 与默认模型', 'warning')
      return
    }
    if (!editingChannel && !channelForm.apiKey.trim()) {
      notify('新建平台赞助通道必须提供 API Key', 'warning')
      return
    }
    const models = channelForm.modelsText
      .split(/[,，;\n]+/)
      .map((s) => s.trim())
      .filter(Boolean)
    if (!models.includes(channelForm.defaultModel.trim())) {
      models.unshift(channelForm.defaultModel.trim())
    }
    const payload: AdminPlatformChannelRequest = {
      name: channelForm.name.trim(),
      provider: channelForm.provider.trim() || 'openai-compatible',
      baseUrl: channelForm.baseUrl.trim(),
      apiKey: channelForm.apiKey.trim() || undefined,
      defaultModel: channelForm.defaultModel.trim(),
      models,
      maxTokens: Math.max(256, Number.parseInt(channelForm.maxTokens, 10) || 8192),
      enabled: channelForm.enabled,
      isDefault: channelForm.isDefault,
    }
    setChannelSaving(true)
    try {
      if (editingChannel) {
        await tokenGrantsApi.admin.updateChannel(editingChannel.id, payload)
        notify('平台赞助通道已更新', 'success')
      } else {
        await tokenGrantsApi.admin.createChannel(payload)
        notify('平台赞助通道已创建', 'success')
      }
      setChannelModalOpen(false)
      await loadChannels()
    } catch (error) {
      notifyAdminError(error, '保存赞助通道失败', notify)
    } finally {
      setChannelSaving(false)
    }
  }

  const handleTestChannel = async (ch: PlatformAiChannel) => {
    setTestingChannelId(ch.id)
    try {
      const res = await tokenGrantsApi.admin.testChannel(ch.id, ch.defaultModel)
      setChannelTestResults((prev) => ({ ...prev, [ch.id]: res }))
      notify(res.message, res.success ? 'success' : 'error')
    } catch (error) {
      notifyAdminError(error, '通道连接测试失败', notify)
    } finally {
      setTestingChannelId(null)
    }
  }

  const handleDeleteChannel = async () => {
    if (!deleteChannelTarget) return
    setDeletingChannel(true)
    try {
      await tokenGrantsApi.admin.deleteChannel(deleteChannelTarget.id)
      notify(`已删除通道「${deleteChannelTarget.name}」`, 'success')
      setDeleteChannelTarget(null)
      await loadChannels()
    } catch (error) {
      notifyAdminError(error, '删除通道失败', notify)
    } finally {
      setDeletingChannel(false)
    }
  }

  // ==================== 账本操作交互 ====================

  const openCreateGrantModal = () => {
    const defaultCh = enabledChannels.find((c) => c.isDefault) || enabledChannels[0]
    setGrantChannelId(defaultCh?.id || '')
    setSelectedGrantUser(null)
    setUserSearch('')
    setGrantName('')
    setGrantTotalTokens('1000000')
    setGrantExpiresInDays('')
    setGrantNote('')
    setGrantSendEnvelope(true)
    setGrantFormErrors({})
    setCreateGrantOpen(true)
    scheduleGrantUserSearch('', true)
  }

  const handleClearSelectedUser = () => {
    setSelectedGrantUser(null)
    setGrantFormErrors((prev) => ({ ...prev, user: undefined }))
    if (userSearch.trim() || userCandidates.length === 0) {
      setUserSearch('')
      scheduleGrantUserSearch('', true)
    }
    requestAnimationFrame(() => {
      userSearchInputRef.current?.focus()
    })
  }

  const handleCreateGrant = async (e: React.FormEvent) => {
    e.preventDefault()
    if (grantSubmittingRef.current) return
    const nextErrors: GrantFormErrors = {}
    if (!selectedGrantUser) {
      nextErrors.user = '请从下方候选列表中选择目标用户'
    }
    if (enabledChannels.length === 0) {
      nextErrors.channel = '请先新增并启用至少一个平台赞助通道'
    }
    const tokens = parsePositiveInt(grantTotalTokens)
    if (Number.isNaN(tokens)) {
      nextErrors.tokens = '请输入大于 0 的整数 Token 额度'
    }
    const daysCheck = validateOptionalPositiveDays(grantExpiresInDays)
    if (!daysCheck.valid) {
      nextErrors.expiresInDays = daysCheck.error
    }

    setGrantFormErrors(nextErrors)
    const firstError =
      nextErrors.user || nextErrors.channel || nextErrors.tokens || nextErrors.expiresInDays
    if (firstError || !selectedGrantUser || !daysCheck.valid) {
      notify(firstError || '请检查表单输入', 'warning')
      return
    }

    const payload: AdminCreateGrantRequest = {
      userId: selectedGrantUser.id,
      channelId: grantChannelId || undefined,
      name: grantName.trim() || undefined,
      totalTokens: tokens,
      expiresInDays: daysCheck.value,
      note: grantNote.trim() || undefined,
      sendEnvelope: grantSendEnvelope,
    }
    grantSubmittingRef.current = true
    setGrantSubmitting(true)
    try {
      await tokenGrantsApi.admin.createGrant(payload)
      notify(
        grantSendEnvelope
          ? '托管额度已签发，并同步向用户信封推送通知'
          : '托管额度已签发',
        'success'
      )
      setCreateGrantOpen(false)
      await Promise.all([loadGrants(1, grantFilter, appliedKeyword), loadChannels()])
    } catch (error) {
      notifyAdminError(error, '签发托管额度失败', notify)
    } finally {
      grantSubmittingRef.current = false
      setGrantSubmitting(false)
    }
  }

  const handleTopUpSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!topUpTarget || topUpSubmittingRef.current) return
    const delta = parsePositiveInt(topUpAmount)
    if (Number.isNaN(delta)) {
      const msg = '追加的 Token 数量必须为大于 0 的整数'
      setTopUpError(msg)
      notify(msg, 'warning')
      return
    }
    setTopUpError(null)
    topUpSubmittingRef.current = true
    setTopUpSubmitting(true)
    try {
      await tokenGrantsApi.admin.topUpGrant(topUpTarget.id, delta)
      notify(`已追加 ${formatGrantTokens(delta)} Tokens 额度`, 'success')
      setTopUpTarget(null)
      await loadGrants(grantPage?.page ?? 1, grantFilter, appliedKeyword)
    } catch (error) {
      notifyAdminError(error, '追加额度失败', notify)
    } finally {
      topUpSubmittingRef.current = false
      setTopUpSubmitting(false)
    }
  }

  const handleToggleGrantStatus = async (grant: AdminTokenGrant) => {
    if (statusUpdatingIdsRef.current.has(grant.id)) return
    const nextStatus = grant.status === 'REVOKED' ? 'ACTIVE' : 'REVOKED'
    statusUpdatingIdsRef.current.add(grant.id)
    setStatusUpdatingId(grant.id)
    try {
      await tokenGrantsApi.admin.updateGrantStatus(grant.id, nextStatus)
      notify(nextStatus === 'REVOKED' ? '已停用该赠送额度' : '已恢复启用该赠送额度', 'success')
      await Promise.all([loadGrants(grantPage?.page ?? 1, grantFilter, appliedKeyword), loadChannels()])
    } catch (error) {
      notifyAdminError(error, '切换额度状态失败', notify)
    } finally {
      statusUpdatingIdsRef.current.delete(grant.id)
      setStatusUpdatingId(null)
    }
  }

  const grantItems = grantPage?.items ?? []

  return (
    <div className="space-y-5">
      {/* 1. 平台赞助 AI 通道池 */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div className="space-y-0.5">
            <div className="flex items-center gap-2">
              <FiShield className="w-4 h-4 text-[var(--accent-primary)]" />
              <h2 className="text-sm font-semibold text-[var(--text-primary)]">
                平台赞助 AI 通道池（托管主 Key）
              </h2>
              <Badge variant="neutral" size="sm">
                {channels.length} 个通道
              </Badge>
            </div>
            <p className="text-xs text-[var(--text-muted)]">
              用户领取托管额度后，所有请求由后端使用此处加密主 Key 代理转发并自动按实际消耗扣减，主 Key 绝不暴露给普通用户。
            </p>
          </div>
          <div className="flex items-center gap-2">
            <Button variant="primary" size="sm" icon={<FiPlus />} onClick={openCreateChannel}>
              新增赞助通道
            </Button>
            <Button
              variant="secondary"
              size="sm"
              icon={<FiRefreshCw />}
              loading={channelsLoading}
              onClick={() => void loadChannels()}
            >
              刷新
            </Button>
          </div>
        </div>

        {channels.length === 0 && channelsLoading ? (
          <p className="py-10 text-center text-sm text-[var(--text-muted)]">加载中…</p>
        ) : channels.length === 0 ? (
          <div className="py-10 px-6 text-center space-y-2">
            <p className="text-sm font-medium text-[var(--text-primary)]">
              尚未配置平台赞助通道
            </p>
            <p className="text-xs text-[var(--text-muted)]">
              请先录入一个上游 API Key（如 DeepSeek / OpenAI 兼容网关），随后即可在转盘发奖或信封中直接向用户发放可精确限额的托管 Token 额度。
            </p>
          </div>
        ) : (
          <div className="divide-y divide-[var(--border-subtle)]">
            {channels.map((ch) => {
              const testRes = channelTestResults[ch.id]
              return (
                <div
                  key={ch.id}
                  className="px-5 py-3.5 flex flex-col gap-2 hover:bg-[var(--surface-subtle)]/35 transition-colors"
                >
                  <div className="flex flex-wrap items-center justify-between gap-3">
                    <div className="min-w-0 space-y-1">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="text-sm font-semibold text-[var(--text-primary)]">
                          {ch.name}
                        </span>
                        <Badge variant="slate" size="sm">
                          {ch.provider}
                        </Badge>
                        {ch.isDefault && (
                          <Badge variant="accent" size="sm" pill>
                            默认发奖通道
                          </Badge>
                        )}
                        <Badge variant={ch.enabled ? 'sage' : 'neutral'} size="sm" dot>
                          {ch.enabled ? '启用中' : '已停用'}
                        </Badge>
                        <Badge variant="neutral" size="sm">
                          生效账本 {ch.activeGrantCount} 份
                        </Badge>
                      </div>
                      <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-[var(--text-secondary)] font-mono">
                        <span className="truncate max-w-[340px]">{ch.baseUrl}</span>
                        <span className="text-[var(--text-muted)]">Key: {ch.apiKeyMasked}</span>
                        <span>默认模型: {ch.defaultModel}</span>
                        {ch.models.length > 1 && (
                          <span className="text-[var(--text-muted)]">
                            共 {ch.models.length} 个授权模型
                          </span>
                        )}
                      </div>
                    </div>

                    <div className="flex items-center gap-1.5 shrink-0">
                      <Button
                        variant="secondary"
                        size="sm"
                        loading={testingChannelId === ch.id}
                        icon={<FiWifi className="w-3.5 h-3.5" />}
                        onClick={() => void handleTestChannel(ch)}
                      >
                        测连
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        icon={<FiEdit2 className="w-3.5 h-3.5" />}
                        onClick={() => openEditChannel(ch)}
                      >
                        编辑
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        icon={<FiTrash2 className="w-3.5 h-3.5 text-[var(--accent-danger)]" />}
                        aria-label={`删除通道 ${ch.name}`}
                        onClick={() => setDeleteChannelTarget(ch)}
                      />
                    </div>
                  </div>

                  {testRes && (
                    <div
                      className={`text-xs px-3 py-2 rounded-lg border ${
                        testRes.success
                          ? 'bg-[var(--accent-sage-soft)] border-[var(--accent-sage-border)] text-[var(--accent-sage)]'
                          : 'bg-[var(--accent-danger-soft)] border-[var(--accent-danger-border)] text-[var(--accent-danger)]'
                      }`}
                    >
                      <span className="font-medium">{testRes.message}</span>
                      {testRes.kvCacheHint && (
                        <span className="ml-2 opacity-90">{testRes.kvCacheHint}</span>
                      )}
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        )}
      </Card>

      {/* 2. 用户赠送 Token 额度账本 */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div className="flex flex-wrap items-center gap-2">
            <FiLayers className="w-4 h-4 text-[var(--accent-primary)]" />
            <h2 className="text-sm font-semibold text-[var(--text-primary)]">用户托管额度账本</h2>
            <div className="flex items-center gap-1 ml-1">
              {GRANT_STATUS_FILTERS.map((f) => (
                <button
                  key={f.value}
                  type="button"
                  onClick={() => handleGrantFilterChange(f.value)}
                  className={[
                    'px-2.5 py-1 rounded-md text-xs font-medium transition-colors cursor-pointer',
                    grantFilter === f.value
                      ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border border-[var(--accent-primary-border)]'
                      : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] border border-transparent',
                  ].join(' ')}
                >
                  {f.label}
                </button>
              ))}
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <div className="relative">
              <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
              <input
                type="text"
                value={keywordInput}
                onChange={(e) => setKeywordInput(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') handleGrantSearchSubmit()
                }}
                placeholder="搜邮箱 / 昵称 / 账本名..."
                className="pl-8 pr-2.5 py-1.5 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </div>
            <Button variant="secondary" size="sm" onClick={handleGrantSearchSubmit}>
              搜索
            </Button>
            <Button
              variant="primary"
              size="sm"
              icon={<FiGift className="w-3.5 h-3.5" />}
              disabled={enabledChannels.length === 0}
              title={enabledChannels.length === 0 ? '请先新增并启用至少一个赞助通道' : undefined}
              onClick={openCreateGrantModal}
            >
              手动赠送额度
            </Button>
          </div>
        </div>

        {grantItems.length === 0 && !grantsLoading ? (
          <p className="py-12 text-center text-sm text-[var(--text-muted)]">
            暂无用户托管额度记录
          </p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-left text-sm">
              <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
                <tr>
                  <th className="py-2.5 pl-5 pr-4 font-medium">用户</th>
                  <th className="py-2.5 pr-4 font-medium">额度名称 / 来源</th>
                  <th className="py-2.5 pr-4 font-medium">通道与模型</th>
                  <th className="py-2.5 pr-4 font-medium min-w-[200px]">消耗进度（实时）</th>
                  <th className="py-2.5 pr-4 font-medium">状态 / 有效期</th>
                  <th className="py-2.5 pr-5 font-medium text-right">风控操作</th>
                </tr>
              </thead>
              <tbody
                className={`divide-y divide-[var(--border-subtle)] tabular-nums transition-opacity ${
                  grantsLoading && grantItems.length > 0 ? 'opacity-60' : ''
                }`}
              >
                {grantsLoading && grantItems.length === 0 ? (
                  <tr>
                    <td
                      colSpan={6}
                      className="py-12 text-center text-sm text-[var(--text-muted)]"
                    >
                      加载中…
                    </td>
                  </tr>
                ) : (
                  grantItems.map((g) => {
                    const st = grantStatusMeta(g.status)
                    const usedPct =
                      g.totalTokens > 0
                        ? Math.min(100, Math.round((g.usedTokens / g.totalTokens) * 100))
                        : 100
                    return (
                      <tr
                        key={g.id}
                        className="hover:bg-[var(--surface-subtle)]/40 transition-colors"
                      >
                        <td className="py-3 pl-5 pr-4">
                          <div
                            className="font-medium text-[var(--text-primary)] truncate max-w-[220px]"
                            title={g.userEmail || g.userId}
                          >
                            {g.userEmail || g.userId}
                          </div>
                          {g.userDisplayName && (
                            <div
                              className="text-xs text-[var(--text-muted)] truncate max-w-[220px]"
                              title={g.userDisplayName}
                            >
                              {g.userDisplayName}
                            </div>
                          )}
                        </td>
                        <td className="py-3 pr-4">
                          <div
                            className="font-medium text-[var(--text-primary)] truncate max-w-[220px]"
                            title={g.name}
                          >
                            {g.name}
                          </div>
                          <div className="mt-0.5 flex items-center gap-1.5 text-[11px] text-[var(--text-muted)]">
                            <Badge variant="neutral" size="sm">
                              {g.source === 'LUCKY_WHEEL' ? '幸运转盘' : '管理员赠送'}
                            </Badge>
                            <span>{formatDate(g.createdAt)}</span>
                          </div>
                        </td>
                        <td className="py-3 pr-4 text-xs">
                          <div
                            className="font-medium text-[var(--text-primary)] truncate max-w-[180px]"
                            title={g.channelName || '—'}
                          >
                            {g.channelName || '—'}
                          </div>
                          <div
                            className="font-mono text-[11px] text-[var(--text-muted)] truncate max-w-[180px]"
                            title={g.channelDefaultModel || g.channelProvider || '—'}
                          >
                            {g.channelDefaultModel || g.channelProvider || '—'}
                          </div>
                        </td>
                        <td className="py-3 pr-4 text-xs">
                          <div className="flex items-center justify-between gap-2 mb-1 font-mono">
                            <span className="text-[var(--text-primary)] font-medium">
                              余 {formatGrantTokens(g.remainingTokens)}
                            </span>
                            <span className="text-[var(--text-muted)]">
                              {formatGrantTokens(g.usedTokens)} / {formatGrantTokens(g.totalTokens)}
                            </span>
                          </div>
                          <div className="h-1.5 w-full rounded-full bg-[var(--surface-subtle)] overflow-hidden">
                            <div
                              className={`h-full rounded-full transition-all ${
                                usedPct >= 90
                                  ? 'bg-[var(--accent-danger)]'
                                  : usedPct >= 70
                                    ? 'bg-[var(--accent-amber)]'
                                    : 'bg-[var(--accent-sage)]'
                              }`}
                              style={{ width: `${usedPct}%` }}
                            />
                          </div>
                        </td>
                        <td className="py-3 pr-4 text-xs">
                          <Badge variant={st.variant} size="sm" dot>
                            {st.label}
                          </Badge>
                          <div className="mt-1 text-[11px] text-[var(--text-muted)]">
                            {g.expiresAt ? `至 ${formatDate(g.expiresAt)}` : '长期有效'}
                          </div>
                        </td>
                        <td className="py-3 pr-5 text-right whitespace-nowrap">
                          <div className="inline-flex items-center gap-1.5">
                            <Button
                              variant="secondary"
                              size="sm"
                              icon={<FiPlus className="w-3.5 h-3.5" />}
                              onClick={() => {
                                setTopUpTarget(g)
                                setTopUpAmount('500000')
                                setTopUpError(null)
                              }}
                            >
                              追加
                            </Button>
                            {(g.status === 'ACTIVE' || g.status === 'REVOKED') && (
                              <Button
                                variant="ghost"
                                size="sm"
                                loading={statusUpdatingId === g.id}
                                icon={
                                  g.status === 'REVOKED' ? (
                                    <FiPlayCircle className="w-3.5 h-3.5 text-[var(--accent-sage)]" />
                                  ) : (
                                    <FiPauseCircle className="w-3.5 h-3.5 text-[var(--accent-amber)]" />
                                  )
                                }
                                onClick={() => void handleToggleGrantStatus(g)}
                              >
                                {g.status === 'REVOKED' ? '恢复' : '停用'}
                              </Button>
                            )}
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

        {grantPage && grantPage.totalPages > 0 && (
          <Pager
            pageInfo={grantPage}
            loading={grantsLoading}
            onPage={(next) => void loadGrants(next, grantFilter, appliedKeyword)}
          />
        )}
      </Card>

      {/* 弹窗 1：新增 / 编辑平台赞助通道 */}
      <AdminModal
        open={channelModalOpen}
        title={editingChannel ? `编辑赞助通道：${editingChannel.name}` : '新增平台赞助通道'}
        subtitle="主 API Key 仅经 AES-256-GCM 加密存放于服务端，绝不暴露给普通用户"
        icon={<FiShield className="w-4 h-4" />}
        size="lg"
        closeDisabled={channelSaving}
        closeAriaLabel="关闭通道表单"
        onClose={() => setChannelModalOpen(false)}
        onSubmit={handleSaveChannel}
        bodyClassName="space-y-4"
        footer={
          <>
            <Button
              variant="secondary"
              size="md"
              disabled={channelSaving}
              onClick={() => setChannelModalOpen(false)}
            >
              取消
            </Button>
            <Button type="submit" variant="primary" size="md" loading={channelSaving}>
              {editingChannel ? '保存修改' : '创建通道'}
            </Button>
          </>
        }
      >
        {!editingChannel && (
          <div>
            <span className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              快捷厂商预设
            </span>
            <div className="flex flex-wrap gap-1.5">
              {CHANNEL_PRESETS.map((preset) => {
                const active = channelForm.provider === preset.provider
                return (
                  <button
                    key={preset.provider}
                    type="button"
                    aria-pressed={active}
                    onClick={() =>
                      setChannelForm((prev) => ({
                        ...prev,
                        name: prev.name || `${preset.label} 平台赞助池`,
                        provider: preset.provider,
                        baseUrl: preset.baseUrl || prev.baseUrl,
                        defaultModel: preset.defaultModel || prev.defaultModel,
                        modelsText: preset.models || prev.modelsText,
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
        )}

        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              通道名称 <span className="text-[var(--accent-danger)]">*</span>
            </label>
            <input
              type="text"
              required
              placeholder="如 DeepSeek 官方体验池"
              value={channelForm.name}
              onChange={(e) => setChannelForm((p) => ({ ...p, name: e.target.value }))}
              className={ADMIN_INPUT_CLASS}
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              服务商协议
            </label>
            <input
              type="text"
              placeholder="deepseek / openai / custom"
              value={channelForm.provider}
              onChange={(e) => setChannelForm((p) => ({ ...p, provider: e.target.value }))}
              className={ADMIN_INPUT_CLASS}
            />
          </div>
        </div>

        <div>
          <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
            上游 Base URL <span className="text-[var(--accent-danger)]">*</span>
          </label>
          <input
            type="text"
            required
            placeholder="https://api.deepseek.com/v1"
            value={channelForm.baseUrl}
            onChange={(e) => setChannelForm((p) => ({ ...p, baseUrl: e.target.value }))}
            className={`${ADMIN_INPUT_CLASS} font-mono`}
          />
        </div>

        <div>
          <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
            平台主 API Key {!editingChannel && <span className="text-[var(--accent-danger)]">*</span>}
          </label>
          <input
            type="password"
            required={!editingChannel}
            autoComplete="off"
            placeholder={
              editingChannel
                ? `当前：${editingChannel.apiKeyMasked}，留空则保持不变`
                : 'sk-...（AES-256-GCM 加密存库，绝不暴露给普通用户）'
            }
            value={channelForm.apiKey}
            onChange={(e) => setChannelForm((p) => ({ ...p, apiKey: e.target.value }))}
            className={`${ADMIN_INPUT_CLASS} font-mono`}
          />
        </div>

        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              默认模型 ID <span className="text-[var(--accent-danger)]">*</span>
            </label>
            <input
              type="text"
              required
              placeholder="deepseek-chat"
              value={channelForm.defaultModel}
              onChange={(e) => setChannelForm((p) => ({ ...p, defaultModel: e.target.value }))}
              className={`${ADMIN_INPUT_CLASS} font-mono`}
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
              单次最大输出 Token
            </label>
            <input
              type="number"
              min={256}
              value={channelForm.maxTokens}
              onChange={(e) => setChannelForm((p) => ({ ...p, maxTokens: e.target.value }))}
              className={`${ADMIN_INPUT_CLASS} font-mono tabular-nums`}
            />
          </div>
        </div>

        <div>
          <label className="block text-xs font-medium text-[var(--text-primary)] mb-1.5">
            授权用户可选模型列表（逗号分隔）
          </label>
          <input
            type="text"
            placeholder="deepseek-chat, deepseek-reasoner"
            value={channelForm.modelsText}
            onChange={(e) => setChannelForm((p) => ({ ...p, modelsText: e.target.value }))}
            className={`${ADMIN_INPUT_CLASS} text-xs font-mono`}
          />
        </div>

        <div className="flex flex-wrap items-center gap-5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-elevated)] px-3.5 py-2.5 text-xs text-[var(--text-primary)]">
          <label className="inline-flex items-center gap-2 cursor-pointer">
            <input
              type="checkbox"
              checked={channelForm.enabled}
              onChange={(e) => setChannelForm((p) => ({ ...p, enabled: e.target.checked }))}
              className="accent-[var(--accent-primary)] cursor-pointer"
            />
            启用该通道
          </label>
          <label className="inline-flex items-center gap-2 cursor-pointer">
            <input
              type="checkbox"
              checked={channelForm.isDefault}
              onChange={(e) => setChannelForm((p) => ({ ...p, isDefault: e.target.checked }))}
              className="accent-[var(--accent-primary)] cursor-pointer"
            />
            设为默认发奖通道
          </label>
        </div>
      </AdminModal>

      {/* 弹窗 2：管理员手动直发托管额度 */}
      <AdminModal
        open={createGrantOpen}
        title="手动赠送平台托管额度"
        subtitle="向指定用户签发平台托管 Token 账本，由赞助通道代理请求并实时扣减"
        icon={<FiGift className="w-4 h-4" />}
        size="lg"
        closeDisabled={grantSubmitting}
        closeAriaLabel="关闭赠送弹窗"
        onClose={() => setCreateGrantOpen(false)}
        onSubmit={handleCreateGrant}
        noValidate
        bodyClassName="space-y-5"
        footerStart={
          selectedGrantUser && !Number.isNaN(parsedGrantTokens) ? (
            <span className="inline-flex items-center gap-1.5 max-w-[260px] truncate">
              <span className="w-1.5 h-1.5 rounded-full bg-[var(--accent-sage)] shrink-0" />
              <span className="truncate">
                将向 <strong className="font-medium text-[var(--text-primary)]">{selectedGrantUser.displayName || selectedGrantUser.email}</strong> 发放{' '}
                <strong className="font-mono text-[var(--accent-primary)]">
                  {formatGrantTokens(parsedGrantTokens)} Tokens
                </strong>
              </span>
            </span>
          ) : (
            <span className="text-[var(--text-muted)]">请选择目标用户并确认赠送额度</span>
          )
        }
        footer={
          <>
            <Button
              variant="secondary"
              size="md"
              disabled={grantSubmitting}
              onClick={() => setCreateGrantOpen(false)}
            >
              取消
            </Button>
            <Button
              type="submit"
              variant="primary"
              size="md"
              loading={grantSubmitting}
              disabled={enabledChannels.length === 0}
              icon={<FiCheckCircle className="w-4 h-4" />}
            >
              确认签发额度
            </Button>
          </>
        }
      >
        {/* 分区 1：目标用户选择（后端关键词搜索 + 已选卡片） */}
        <div className="space-y-2">
          <div className="flex items-center justify-between gap-2">
            <label className="text-xs font-medium text-[var(--text-primary)]">
              目标用户 <span className="text-[var(--accent-danger)]">*</span>
            </label>
            {!selectedGrantUser && !userSearchLoading && userTotal > 0 && (
              <span className="text-[11px] text-[var(--text-muted)] tabular-nums">
                匹配 {userTotal} 位用户
              </span>
            )}
          </div>

          {selectedGrantUser ? (
            <div className="flex items-center justify-between gap-3 rounded-xl border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/55 px-3.5 py-2.5">
              <div className="flex items-center gap-3 min-w-0">
                <div className="w-8 h-8 rounded-full bg-[var(--accent-primary)] text-[var(--text-inverse)] text-xs font-semibold flex items-center justify-center shrink-0">
                  {getUserAvatarLabel(selectedGrantUser)}
                </div>
                <div className="min-w-0">
                  <div className="flex items-center gap-2 min-w-0">
                    <span className="text-sm font-medium text-[var(--text-primary)] truncate">
                      {selectedGrantUser.displayName || selectedGrantUser.email}
                    </span>
                    <Badge variant="accent" size="sm" pill>
                      已选定
                    </Badge>
                  </div>
                  <div className="text-xs font-mono text-[var(--text-secondary)] truncate">
                    {selectedGrantUser.email}
                  </div>
                </div>
              </div>
              <button
                type="button"
                disabled={grantSubmitting}
                onClick={handleClearSelectedUser}
                aria-label="清除已选用户"
                className="inline-flex items-center gap-1 px-2.5 py-1 rounded-lg text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] bg-[var(--surface-card)] border border-[var(--border-default)] hover:border-[var(--border-strong)] transition-colors cursor-pointer shrink-0 disabled:opacity-50"
              >
                <FiX className="w-3.5 h-3.5" />
                <span>重选</span>
              </button>
            </div>
          ) : (
            <div className="space-y-2">
              <div className="relative">
                <FiSearch className="w-4 h-4 text-[var(--text-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
                <input
                  ref={userSearchInputRef}
                  type="text"
                  aria-label="搜索目标用户"
                  placeholder="输入邮箱、昵称或用户 ID 实时搜索..."
                  value={userSearch}
                  onChange={(e) => {
                    const next = e.target.value
                    setUserSearch(next)
                    scheduleGrantUserSearch(next, next.trim() === '')
                  }}
                  className={[
                    ADMIN_INPUT_CLASS,
                    'pl-9 pr-8',
                    grantFormErrors.user ? 'border-[var(--accent-danger)] focus:border-[var(--accent-danger)] focus:ring-[var(--accent-danger)]/15' : '',
                  ]
                    .filter(Boolean)
                    .join(' ')}
                />
                {userSearch && (
                  <button
                    type="button"
                    aria-label="清空用户搜索"
                    onClick={() => {
                      setUserSearch('')
                      scheduleGrantUserSearch('', true)
                      userSearchInputRef.current?.focus()
                    }}
                    className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] absolute right-2 top-1/2 -translate-y-1/2 cursor-pointer"
                  >
                    <FiX className="w-3.5 h-3.5" />
                  </button>
                )}
              </div>

              <div
                role="listbox"
                aria-label="候选用户列表"
                className="rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] overflow-hidden"
              >
                {userSearchLoading ? (
                  <div className="py-6 px-4 text-center text-xs text-[var(--text-muted)]">
                    正在检索用户…
                  </div>
                ) : userSearchError ? (
                  <div className="py-5 px-4 flex flex-col items-center gap-2 text-center">
                    <span className="text-xs text-[var(--accent-danger)]">{userSearchError}</span>
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => scheduleGrantUserSearch(userSearch, true)}
                    >
                      重试加载
                    </Button>
                  </div>
                ) : userCandidates.length === 0 ? (
                  <div className="py-6 px-4 text-center text-xs text-[var(--text-muted)]">
                    {userSearch.trim()
                      ? `未找到匹配「${userSearch.trim()}」的用户`
                      : '暂无可选注册用户'}
                  </div>
                ) : (
                  <>
                    <div className="max-h-[168px] overflow-y-auto divide-y divide-[var(--border-subtle)]">
                      {userCandidates.map((u) => (
                        <button
                          key={u.id}
                          type="button"
                          role="option"
                          aria-selected={false}
                          onClick={() => {
                            setSelectedGrantUser(u)
                            setGrantFormErrors((prev) => ({ ...prev, user: undefined }))
                          }}
                          className="w-full px-3.5 py-2 flex items-center justify-between gap-3 text-left hover:bg-[var(--surface-subtle)]/80 focus-visible:outline-none focus-visible:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
                        >
                          <div className="flex items-center gap-2.5 min-w-0">
                            <span className="w-6 h-6 rounded-full bg-[var(--surface-subtle)] border border-[var(--border-default)] text-[var(--text-secondary)] text-[11px] font-medium flex items-center justify-center shrink-0">
                              {u.displayName || u.email ? getUserAvatarLabel(u) : <FiUser className="w-3 h-3" />}
                            </span>
                            <div className="min-w-0">
                              <div className="text-xs font-medium text-[var(--text-primary)] truncate">
                                {u.displayName || u.email}
                              </div>
                              <div className="text-[11px] font-mono text-[var(--text-muted)] truncate">
                                {u.email}
                              </div>
                            </div>
                          </div>
                          <span className="text-[11px] text-[var(--accent-primary)] font-medium shrink-0">
                            选择
                          </span>
                        </button>
                      ))}
                    </div>
                    {userTotal > userCandidates.length && (
                      <div className="px-3.5 py-1.5 border-t border-[var(--border-subtle)] bg-[var(--surface-subtle)]/50 text-[11px] text-[var(--text-muted)] tabular-nums">
                        仅显示前 {userCandidates.length} / 共 {userTotal} 位用户，输入邮箱或昵称可精确查找
                      </div>
                    )}
                  </>
                )}
              </div>
            </div>
          )}

          {grantFormErrors.user && (
            <p role="alert" className="flex items-center gap-1.5 text-xs text-[var(--accent-danger)]">
              <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
              <span>{grantFormErrors.user}</span>
            </p>
          )}
        </div>

        {/* 分区 2：绑定平台赞助通道 */}
        <div className="space-y-1.5">
          <label
            htmlFor="grant-channel-select"
            className="block text-xs font-medium text-[var(--text-primary)]"
          >
            绑定平台赞助通道 <span className="text-[var(--accent-danger)]">*</span>
          </label>
          <select
            id="grant-channel-select"
            value={grantChannelId}
            onChange={(e) => {
              setGrantChannelId(e.target.value)
              setGrantFormErrors((prev) => ({ ...prev, channel: undefined }))
            }}
            className={ADMIN_SELECT_CLASS}
          >
            {enabledChannels.map((c) => (
              <option key={c.id} value={c.id}>
                {c.name} · {c.defaultModel}
                {c.isDefault ? '（默认）' : ''}
              </option>
            ))}
          </select>
          {selectedGrantChannel && (
            <p className="text-[11px] text-[var(--text-muted)] font-mono">
              服务商 {selectedGrantChannel.provider} · 默认模型 {selectedGrantChannel.defaultModel} · 授权模型{' '}
              {Math.max(1, selectedGrantChannel.models.length)} 个
            </p>
          )}
          {grantFormErrors.channel && (
            <p role="alert" className="flex items-center gap-1.5 text-xs text-[var(--accent-danger)]">
              <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
              <span>{grantFormErrors.channel}</span>
            </p>
          )}
        </div>

        {/* 分区 3：赠送 Token 额度（高亮快捷 chips + 实时换算预览） */}
        <div className="space-y-2">
          <div className="flex items-center justify-between gap-2">
            <label
              htmlFor="grant-total-tokens"
              className="text-xs font-medium text-[var(--text-primary)]"
            >
              赠送 Token 额度 <span className="text-[var(--accent-danger)]">*</span>
            </label>
            <span className="text-[11px] text-[var(--text-muted)]">快捷选择或自定义整数</span>
          </div>
          <div className="flex flex-wrap gap-1.5">
            {TOKEN_PRESETS.map((p) => {
              const isSelected = !Number.isNaN(parsedGrantTokens) && parsedGrantTokens === p.value
              return (
                <button
                  key={p.label}
                  type="button"
                  aria-pressed={isSelected}
                  onClick={() => {
                    setGrantTotalTokens(String(p.value))
                    setGrantFormErrors((prev) => ({ ...prev, tokens: undefined }))
                  }}
                  className={[
                    'px-3 py-1 rounded-lg text-xs font-mono border transition-colors cursor-pointer tabular-nums',
                    isSelected
                      ? 'bg-[var(--accent-primary)] text-[var(--text-inverse)] border-[var(--accent-primary)] font-semibold shadow-[var(--shadow-card)]'
                      : 'border-[var(--border-default)] bg-[var(--surface-elevated)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)]',
                  ].join(' ')}
                >
                  {p.label}
                </button>
              )
            })}
          </div>
          <div className="relative">
            <input
              id="grant-total-tokens"
              type="number"
              min={1}
              required
              placeholder="请输入大于 0 的整数，如 1000000"
              value={grantTotalTokens}
              onChange={(e) => {
                setGrantTotalTokens(e.target.value)
                setGrantFormErrors((prev) => ({ ...prev, tokens: undefined }))
              }}
              className={[
                ADMIN_INPUT_CLASS,
                'h-10 pr-32 font-mono tabular-nums',
                grantFormErrors.tokens ? 'border-[var(--accent-danger)] focus:border-[var(--accent-danger)] focus:ring-[var(--accent-danger)]/15' : '',
              ]
                .filter(Boolean)
                .join(' ')}
            />
            <span
              className={[
                'pointer-events-none absolute right-2.5 top-1/2 -translate-y-1/2 px-2 py-0.5 rounded-md text-xs font-mono tabular-nums',
                !Number.isNaN(parsedGrantTokens)
                  ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border border-[var(--accent-primary-border)]'
                  : 'bg-[var(--surface-subtle)] text-[var(--text-muted)]',
              ].join(' ')}
            >
              {!Number.isNaN(parsedGrantTokens)
                ? `= ${formatGrantTokens(parsedGrantTokens)} Tokens`
                : '无效额度'}
            </span>
          </div>
          {grantFormErrors.tokens && (
            <p role="alert" className="flex items-center gap-1.5 text-xs text-[var(--accent-danger)]">
              <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
              <span>{grantFormErrors.tokens}</span>
            </p>
          )}
        </div>

        {/* 分区 4：展示名称与有效天数（整齐 2 列栅格） */}
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
          <div>
            <label
              htmlFor="grant-display-name"
              className="block text-xs font-medium text-[var(--text-primary)] mb-1.5"
            >
              展示名称（可选）
            </label>
            <input
              id="grant-display-name"
              type="text"
              placeholder="留空自动按额度命名"
              value={grantName}
              onChange={(e) => setGrantName(e.target.value)}
              className={ADMIN_INPUT_CLASS}
            />
          </div>
          <div>
            <label
              htmlFor="grant-expires-days"
              className="block text-xs font-medium text-[var(--text-primary)] mb-1.5"
            >
              有效天数（留空长期有效）
            </label>
            <div className="relative">
              <input
                id="grant-expires-days"
                type="number"
                min={1}
                placeholder="如 30"
                value={grantExpiresInDays}
                onChange={(e) => {
                  const next = e.target.value
                  setGrantExpiresInDays(next)
                  const check = validateOptionalPositiveDays(next)
                  setGrantFormErrors((prev) => ({
                    ...prev,
                    expiresInDays: check.valid ? undefined : check.error,
                  }))
                }}
                className={[
                  ADMIN_INPUT_CLASS,
                  'pr-9 font-mono tabular-nums',
                  grantFormErrors.expiresInDays
                    ? 'border-[var(--accent-danger)] focus:border-[var(--accent-danger)] focus:ring-[var(--accent-danger)]/15'
                    : '',
                ]
                  .filter(Boolean)
                  .join(' ')}
              />
              <span className="pointer-events-none absolute right-3 top-1/2 -translate-y-1/2 text-xs text-[var(--text-muted)]">
                天
              </span>
            </div>
            {grantFormErrors.expiresInDays && (
              <p role="alert" className="mt-1.5 flex items-center gap-1.5 text-xs text-[var(--accent-danger)]">
                <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
                <span>{grantFormErrors.expiresInDays}</span>
              </p>
            )}
          </div>
        </div>

        {/* 分区 5：管理员备注与信封同步通知 */}
        <div>
          <label
            htmlFor="grant-admin-note"
            className="block text-xs font-medium text-[var(--text-primary)] mb-1.5"
          >
            备注（仅管理员可见）
          </label>
          <input
            id="grant-admin-note"
            type="text"
            placeholder="如：热心反馈奖励 / 内测补贴"
            value={grantNote}
            onChange={(e) => setGrantNote(e.target.value)}
            className={ADMIN_INPUT_CLASS}
          />
        </div>

        <label className="flex items-start gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-elevated)] px-3.5 py-2.5 cursor-pointer hover:border-[var(--border-default)] transition-colors">
          <input
            type="checkbox"
            checked={grantSendEnvelope}
            onChange={(e) => setGrantSendEnvelope(e.target.checked)}
            className="mt-0.5 accent-[var(--accent-primary)] cursor-pointer"
          />
          <div className="min-w-0">
            <div className="text-xs font-medium text-[var(--text-primary)]">
              同时向用户发送右上角信封通知（推荐）
            </div>
            <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
              用户收到信封后可一键领取并启用该托管额度，无需手动配置 API Key
            </div>
          </div>
        </label>
      </AdminModal>

      {/* 弹窗 3：追加 Token 额度 */}
      <AdminModal
        open={Boolean(topUpTarget)}
        title="追加 Token 额度"
        subtitle={
          topUpTarget
            ? `${topUpTarget.userEmail || topUpTarget.userId} · 当前剩余 ${formatGrantTokens(topUpTarget.remainingTokens)} Tokens`
            : undefined
        }
        icon={<FiPlus className="w-4 h-4" />}
        size="sm"
        closeDisabled={topUpSubmitting}
        closeAriaLabel="关闭追加弹窗"
        onClose={() => setTopUpTarget(null)}
        onSubmit={handleTopUpSubmit}
        noValidate
        bodyClassName="space-y-4"
        footer={
          <>
            <Button
              variant="secondary"
              size="sm"
              disabled={topUpSubmitting}
              onClick={() => setTopUpTarget(null)}
            >
              取消
            </Button>
            <Button type="submit" variant="primary" size="sm" loading={topUpSubmitting}>
              确认追加
            </Button>
          </>
        }
      >
        <div className="space-y-2">
          <span className="block text-xs font-medium text-[var(--text-primary)]">
            追加 Token 数量 <span className="text-[var(--accent-danger)]">*</span>
          </span>
          <div className="flex flex-wrap gap-1.5">
            {TOKEN_PRESETS.map((p) => {
              const isSelected = !Number.isNaN(parsedTopUpTokens) && parsedTopUpTokens === p.value
              return (
                <button
                  key={p.label}
                  type="button"
                  aria-pressed={isSelected}
                  onClick={() => {
                    setTopUpAmount(String(p.value))
                    setTopUpError(null)
                  }}
                  className={[
                    'px-2.5 py-1 rounded-lg text-xs font-mono border transition-colors cursor-pointer tabular-nums',
                    isSelected
                      ? 'bg-[var(--accent-primary)] text-[var(--text-inverse)] border-[var(--accent-primary)] font-semibold shadow-[var(--shadow-card)]'
                      : 'border-[var(--border-default)] bg-[var(--surface-elevated)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)]',
                  ].join(' ')}
                >
                  +{p.label}
                </button>
              )
            })}
          </div>
          <div className="relative">
            <input
              type="number"
              min={1}
              required
              value={topUpAmount}
              onChange={(e) => {
                setTopUpAmount(e.target.value)
                setTopUpError(null)
              }}
              className={[
                ADMIN_INPUT_CLASS,
                'h-10 pr-32 font-mono tabular-nums',
                topUpError ? 'border-[var(--accent-danger)] focus:border-[var(--accent-danger)] focus:ring-[var(--accent-danger)]/15' : '',
              ]
                .filter(Boolean)
                .join(' ')}
            />
            <span
              className={[
                'pointer-events-none absolute right-2.5 top-1/2 -translate-y-1/2 px-2 py-0.5 rounded-md text-xs font-mono tabular-nums',
                !Number.isNaN(parsedTopUpTokens)
                  ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border border-[var(--accent-primary-border)]'
                  : 'bg-[var(--surface-subtle)] text-[var(--text-muted)]',
              ].join(' ')}
            >
              {!Number.isNaN(parsedTopUpTokens)
                ? `+ ${formatGrantTokens(parsedTopUpTokens)} Tokens`
                : '无效数量'}
            </span>
          </div>
          {topUpError && (
            <p role="alert" className="flex items-center gap-1.5 text-xs text-[var(--accent-danger)]">
              <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
              <span>{topUpError}</span>
            </p>
          )}
        </div>
        <p className="text-[11px] text-[var(--text-muted)] leading-relaxed">
          若原账本因耗尽处于 EXHAUSTED 状态（且未过期），追加额度后将自动恢复为 ACTIVE 生效状态。
        </p>
      </AdminModal>

      <ConfirmDialog
        open={Boolean(deleteChannelTarget)}
        title="确认删除赞助通道？"
        description={
          deleteChannelTarget
            ? `仅当「${deleteChannelTarget.name}」不存在关联的赠送账本时可物理删除；若已有历史账本，建议点击编辑将其停用。`
            : undefined
        }
        confirmText="确认删除"
        variant="danger"
        loading={deletingChannel}
        onConfirm={() => void handleDeleteChannel()}
        onCancel={() => setDeleteChannelTarget(null)}
      />
    </div>
  )
}
