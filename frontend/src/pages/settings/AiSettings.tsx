import { useState, useEffect, useCallback, useRef, type KeyboardEvent } from 'react'
import {
  FiAlertTriangle,
  FiCheck,
  FiCheckCircle,
  FiEdit2,
  FiEye,
  FiEyeOff,
  FiPlus,
  FiShield,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import { settingsApi } from '@/api/settings'
import { formatGrantTokens, grantStatusMeta } from '@/api/tokenGrants'
import { useNotify } from '@/stores/notify'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'
import { onAiConfigsChanged } from '@/utils/aiConfigEvents'
import type {
  AiConfig,
  AiConfigRequest,
  AiConfigTestResult,
  ProviderInfo,
  TokenUsage,
} from '@/types/api'

function normalizeConfigModels(config?: Pick<AiConfig, 'model' | 'models'> | null): string[] {
  if (!config) return []
  const seen = new Set<string>()
  const list: string[] = []
  const push = (val?: string | null) => {
    const trimmed = (val || '').trim()
    if (trimmed && !seen.has(trimmed)) {
      seen.add(trimmed)
      list.push(trimmed)
    }
  }
  for (const item of config.models || []) {
    push(item)
  }
  if (config.model && !seen.has(config.model.trim())) {
    const m = config.model.trim()
    if (m) return [m, ...list]
  }
  return list
}

function splitModelIds(raw: string): string[] {
  return raw
    .split(/[,，;\n]+/)
    .map(item => item.trim())
    .filter(Boolean)
}

const INPUT_CLS =
  'w-full px-3 py-2 rounded-lg text-sm bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] transition-colors duration-150 focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20'

const FALLBACK_PROVIDERS = [
  { value: 'openai', label: 'OpenAI' },
  { value: 'anthropic', label: 'Anthropic' },
  { value: 'deepseek', label: 'DeepSeek' },
  { value: 'custom', label: 'Custom（兼容 OpenAI）' },
]

export function AiSettings() {
  const { notify } = useNotify()
  const [providers, setProviders] = useState<ProviderInfo[]>([])
  const [configs, setConfigs] = useState<AiConfig[]>([])
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [isNew, setIsNew] = useState(false)

  // 表单状态
  const [name, setName] = useState('')
  const [provider, setProvider] = useState('openai')
  const [apiKey, setApiKey] = useState('')
  const [showApiKey, setShowApiKey] = useState(false)
  const [baseUrl, setBaseUrl] = useState('')
  const [model, setModel] = useState('')
  const [models, setModels] = useState<string[]>([])
  const [modelDraft, setModelDraft] = useState('')
  const [editingModelId, setEditingModelId] = useState<string | null>(null)
  const [editingModelValue, setEditingModelValue] = useState('')
  const [maxTokens, setMaxTokens] = useState(10000)
  const [maskedKey, setMaskedKey] = useState('')

  const [testResult, setTestResult] = useState<AiConfigTestResult | null>(null)
  const [testing, setTesting] = useState(false)
  const [saving, setSaving] = useState(false)
  const [activatingId, setActivatingId] = useState<string | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<AiConfig | null>(null)
  const [deleting, setDeleting] = useState(false)

  // Token 消耗
  const [tokenUsage, setTokenUsage] = useState<TokenUsage[]>([])
  const providersRef = useRef<ProviderInfo[]>([])
  const formGuardRef = useRef({
    isNew: false,
    hasUnsavedChanges: false,
    hasNewDraftInput: false,
    hadConfigs: false,
    selectedId: null as string | null,
  })

  useEffect(() => {
    providersRef.current = providers
  }, [providers])

  const resetToEmptyForm = useCallback(() => {
    const defaultProvider = providersRef.current.find(p => p.name === 'openai')
    setSelectedId(null)
    setIsNew(true)
    setName('')
    setProvider('openai')
    setApiKey('')
    setShowApiKey(false)
    setBaseUrl(defaultProvider?.defaultBaseUrl || '')
    setModel('')
    setModels([])
    setModelDraft('')
    setEditingModelId(null)
    setEditingModelValue('')
    setMaxTokens(10000)
    setMaskedKey('')
    setTestResult(null)
  }, [])

  // 仅填充表单用于查看/编辑，不触发激活切换（避免误触）
  const applyConfigToForm = useCallback((config: AiConfig) => {
    const normalizedModels = normalizeConfigModels(config)
    setSelectedId(config.id || null)
    setIsNew(false)
    setName(config.name || '')
    setProvider(config.provider)
    setBaseUrl(config.baseUrl)
    setModel(config.model || normalizedModels[0] || '')
    setModels(normalizedModels)
    setModelDraft('')
    setEditingModelId(null)
    setEditingModelValue('')
    setMaxTokens(config.maxTokens)
    setMaskedKey(config.apiKeyMasked)
    setApiKey('')
    setShowApiKey(false)
    setTestResult(null)
  }, [])

  const loadConfigs = useCallback(
    async (preferredId?: string | null) => {
      try {
        const list = await settingsApi.getAllConfigs()
        setConfigs(list)
        if (list.length === 0) {
          resetToEmptyForm()
          return
        }
        const target =
          (preferredId && list.find(c => c.id === preferredId)) ||
          list.find(c => c.isActive) ||
          list[0]
        if (target) {
          applyConfigToForm(target)
        }
      } catch (err) {
        console.error(err)
      }
    },
    [applyConfigToForm, resetToEmptyForm]
  )

  useEffect(() => {
    settingsApi.getProviders().then(setProviders).catch(console.error)
    settingsApi.getTokenUsage().then(setTokenUsage).catch(console.error)
    loadConfigs()
  }, [loadConfigs])

  // 监听跨组件 AI 配置变更（如信封领取托管额度、后台对话流扣减余额）：
  // 始终静默刷新列表与余额展示，但用户正在新建或有未保存表单修改时绝不覆盖表单内容
  useEffect(() => {
    return onAiConfigsChanged(() => {
      void (async () => {
        try {
          const list = await settingsApi.getAllConfigs()
          setConfigs(list)
          const guard = formGuardRef.current
          const userEditingNewForm = guard.isNew && (guard.hadConfigs || guard.hasNewDraftInput)
          const userEditingExistingForm = !guard.isNew && guard.hasUnsavedChanges
          if (userEditingNewForm || userEditingExistingForm) {
            return
          }
          if (list.length === 0) {
            resetToEmptyForm()
            return
          }
          const target =
            (guard.selectedId && list.find(c => c.id === guard.selectedId)) ||
            list.find(c => c.isActive) ||
            list[0]
          if (target) {
            applyConfigToForm(target)
          }
        } catch (err) {
          console.error(err)
        }
      })()
    })
  }, [applyConfigToForm, resetToEmptyForm])

  const handleNew = () => {
    resetToEmptyForm()
  }

  const addModelIds = (raw: string) => {
    const incoming = splitModelIds(raw)
    if (incoming.length === 0) return
    const nextModels = [...models]
    for (const id of incoming) {
      if (!nextModels.includes(id)) {
        nextModels.push(id)
      }
    }
    setModels(nextModels)
    if (!model.trim() || !nextModels.includes(model.trim())) {
      setModel(nextModels[0] || '')
    }
    setModelDraft('')
  }

  const handleModelDraftKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
      e.preventDefault()
      addModelIds(modelDraft)
    }
  }

  const removeModelId = (targetId: string) => {
    const nextModels = models.filter(id => id !== targetId)
    setModels(nextModels)
    if (model === targetId) {
      setModel(nextModels[0] || '')
    }
    if (editingModelId === targetId) {
      setEditingModelId(null)
      setEditingModelValue('')
    }
  }

  const startEditModelId = (targetId: string) => {
    setEditingModelId(targetId)
    setEditingModelValue(targetId)
  }

  const cancelEditModelId = () => {
    setEditingModelId(null)
    setEditingModelValue('')
  }

  const commitEditModelId = () => {
    if (!editingModelId) return
    const nextId = editingModelValue.trim()
    if (!nextId) {
      notify('模型 ID 不能为空', 'warning')
      return
    }
    if (nextId === editingModelId) {
      cancelEditModelId()
      return
    }
    if (models.includes(nextId)) {
      notify(`模型 ID「${nextId}」已存在`, 'warning')
      return
    }
    setModels(prev => prev.map(id => (id === editingModelId ? nextId : id)))
    if (model === editingModelId) {
      setModel(nextId)
    }
    cancelEditModelId()
  }

  const handleEditModelKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
      e.preventDefault()
      commitEditModelId()
    } else if (e.key === 'Escape') {
      e.preventDefault()
      cancelEditModelId()
    }
  }

  const handleProviderChange = (nextProvider: string) => {
    setProvider(nextProvider)
    if (isNew) {
      const p = providers.find(item => item.name === nextProvider)
      if (p?.defaultBaseUrl) setBaseUrl(p.defaultBaseUrl)
    }
  }

  const handleSave = async () => {
    let baseModels = [...models]
    let currentDefaultModel = model.trim()

    // 若存在未按 Enter 确认的行内模型编辑，保存时自动应用（重名时提示并中止）
    if (editingModelId) {
      const editedId = editingModelValue.trim()
      if (!editedId) {
        notify('模型 ID 不能为空', 'warning')
        return
      }
      if (editedId !== editingModelId) {
        if (baseModels.includes(editedId)) {
          notify(`模型 ID「${editedId}」已存在`, 'warning')
          return
        }
        baseModels = baseModels.map(id => (id === editingModelId ? editedId : id))
        if (currentDefaultModel === editingModelId) {
          currentDefaultModel = editedId
        }
      }
      setEditingModelId(null)
      setEditingModelValue('')
    }

    const pendingIds = splitModelIds(modelDraft)
    const mergedModels = [...baseModels]
    for (const id of pendingIds) {
      if (!mergedModels.includes(id)) {
        mergedModels.push(id)
      }
    }
    const effectiveModel =
      currentDefaultModel && mergedModels.includes(currentDefaultModel)
        ? currentDefaultModel
        : mergedModels[0] || currentDefaultModel
    if (!effectiveModel) {
      notify('请至少添加一个模型 ID', 'warning')
      return
    }
    if (!Number.isFinite(maxTokens) || !Number.isInteger(maxTokens) || maxTokens < 1) {
      notify('最大 Token 数必须为大于等于 1 的整数', 'warning')
      return
    }
    if (!mergedModels.includes(effectiveModel)) {
      mergedModels.unshift(effectiveModel)
    }

    setSaving(true)
    try {
      const data: AiConfigRequest = {
        configId: selectedId || undefined,
        name: name.trim() || provider,
        provider,
        apiKey,
        baseUrl: baseUrl.trim(),
        model: effectiveModel,
        models: mergedModels,
        maxTokens,
      }
      const saved = await settingsApi.updateAiConfig(data)
      setMaskedKey(saved.apiKeyMasked)
      setApiKey('')
      setModelDraft('')
      setShowApiKey(false)
      setIsNew(false)
      setSelectedId(saved.id || null)
      await loadConfigs(saved.id || null)
      notify('AI 配置已保存', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存失败', 'error')
    } finally {
      setSaving(false)
    }
  }

  const handleTest = async () => {
    setTesting(true)
    setTestResult(null)
    try {
      const res = await settingsApi.testAiConfig(
        selectedId ? { configId: selectedId, model: model.trim() || undefined } : undefined
      )
      setTestResult(res)
    } catch (err) {
      setTestResult({ success: false, message: err instanceof Error ? err.message : '测试失败' })
    } finally {
      setTesting(false)
    }
  }

  const handleActivate = async (id: string) => {
    setActivatingId(id)
    try {
      await settingsApi.switchConfig(id)
      await loadConfigs(id)
      notify('已设为默认 AI 服务', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '切换失败', 'error')
    } finally {
      setActivatingId(null)
    }
  }

  const confirmDelete = async () => {
    if (!deleteTarget?.id) return
    setDeleting(true)
    try {
      await settingsApi.deleteConfig(deleteTarget.id)
      const removedSelected = selectedId === deleteTarget.id
      setDeleteTarget(null)
      notify('配置已删除', 'success')
      await loadConfigs(removedSelected ? null : selectedId)
    } catch (err) {
      notify(err instanceof Error ? err.message : '删除失败', 'error')
    } finally {
      setDeleting(false)
    }
  }

  const activeConfig = configs.find(c => c.isActive)
  const selectedConfig = configs.find(c => c.id === selectedId)
  const isManagedGrant = Boolean(!isNew && selectedConfig?.sourceType === 'MANAGED_GRANT')
  const selectedGrantStatus = isManagedGrant ? grantStatusMeta(selectedConfig?.grantStatus) : null
  const selectedGrantUsedPct =
    isManagedGrant && selectedConfig?.grantTotalTokens && selectedConfig.grantTotalTokens > 0
      ? Math.min(
          100,
          Math.round(((selectedConfig.grantUsedTokens ?? 0) / selectedConfig.grantTotalTokens) * 100)
        )
      : 0
  const savedModels = normalizeConfigModels(selectedConfig)
  const modelsChanged =
    models.length !== savedModels.length ||
    models.some((id, idx) => id !== savedModels[idx]) ||
    Boolean(modelDraft.trim()) ||
    Boolean(editingModelId && editingModelValue.trim() !== editingModelId)
  const hasUnsavedChanges =
    isNew ||
    !selectedConfig ||
    name.trim() !== (selectedConfig.name || '').trim() ||
    (!isManagedGrant && provider !== selectedConfig.provider) ||
    (!isManagedGrant && baseUrl.trim() !== (selectedConfig.baseUrl || '').trim()) ||
    model.trim() !== (selectedConfig.model || '').trim() ||
    (!isManagedGrant && modelsChanged) ||
    Number(maxTokens) !== Number(selectedConfig.maxTokens) ||
    (!isManagedGrant && Boolean(apiKey.trim()))
  const hasNewDraftInput = Boolean(
    name.trim() || apiKey.trim() || model.trim() || models.length > 0 || modelDraft.trim()
  )
  useEffect(() => {
    formGuardRef.current = {
      isNew,
      hasUnsavedChanges,
      hasNewDraftInput,
      hadConfigs: configs.length > 0,
      selectedId,
    }
  }, [isNew, hasUnsavedChanges, hasNewDraftInput, configs.length, selectedId])
  const canTestConnection = Boolean(!isNew && selectedConfig?.id && !hasUnsavedChanges)
  const providerOptions =
    providers.length > 0
      ? providers.map(p => ({ value: p.name, label: p.name }))
      : FALLBACK_PROVIDERS

  const maxTokenValue = tokenUsage.reduce((max, d) => Math.max(max, d.tokens), 0)
  const totalTokens = tokenUsage.reduce((sum, d) => sum + d.tokens, 0)

  return (
    <div className="space-y-5">
      {/* 当前服务状态摘要条 */}
      <Card elevated padding="sm" className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-wrap items-center gap-2.5 min-w-0">
          <span className="text-xs font-medium text-[var(--text-secondary)]">当前启用</span>
          {activeConfig ? (
            <>
              <Badge variant="sage" size="md" dot pill>
                {activeConfig.name || activeConfig.provider}
              </Badge>
              {activeConfig.sourceType === 'MANAGED_GRANT' && (
                <Badge variant="accent" size="sm" pill>
                  官方赠送 · 余 {formatGrantTokens(activeConfig.grantRemainingTokens)}
                </Badge>
              )}
              <span className="text-xs font-mono text-[var(--text-secondary)] truncate">
                {activeConfig.model || '未指定模型'}
              </span>
            </>
          ) : (
            <Badge variant="amber" size="md" dot pill>
              尚未配置 AI 服务
            </Badge>
          )}
        </div>
        <span className="text-xs text-[var(--text-muted)] tabular-nums">
          共 {configs.length} 项配置
        </span>
      </Card>

      <div className="grid grid-cols-1 lg:grid-cols-3 gap-5 items-start">
        {/* 左侧：配置列表 */}
        <Card padding="sm" className="space-y-3">
          <div className="flex items-center justify-between px-1">
            <h2 className="text-sm font-medium text-[var(--text-secondary)]">我的 AI</h2>
            <span className="text-[11px] text-[var(--text-muted)]">点击查看详情</span>
          </div>

          <div className="space-y-1.5">
            {configs.map(config => {
              const isSelected = !isNew && selectedId === config.id
              const cfgModels = normalizeConfigModels(config)
              const isActiveManagedGrant =
                config.sourceType === 'MANAGED_GRANT' &&
                (config.grantStatus || 'ACTIVE').toUpperCase() === 'ACTIVE' &&
                (config.grantRemainingTokens == null || config.grantRemainingTokens > 0)
              const isLastProtectedConfig =
                configs.length <= 1 &&
                (config.sourceType !== 'MANAGED_GRANT' || isActiveManagedGrant)
              return (
                <div
                  key={config.id}
                  className={[
                    'group flex items-start gap-2 p-2.5 rounded-lg border transition-colors duration-150',
                    isSelected
                      ? 'bg-[var(--accent-primary-soft)]/70 border-[var(--accent-primary-border)]'
                      : 'bg-[var(--surface-card)] border-[var(--border-subtle)] hover:border-[var(--border-strong)] hover:bg-[var(--surface-subtle)]/50',
                  ].join(' ')}
                >
                  <button
                    type="button"
                    onClick={() => applyConfigToForm(config)}
                    className="flex-1 min-w-0 text-left cursor-pointer"
                  >
                    <div className="flex items-center justify-between gap-1.5">
                      <span className="text-sm font-medium text-[var(--text-primary)] truncate">
                        {config.name || config.provider}
                      </span>
                      <div className="flex items-center gap-1 shrink-0">
                        {config.sourceType === 'MANAGED_GRANT' && (
                          <Badge variant="accent" size="sm" pill>
                            官方赠送
                          </Badge>
                        )}
                        {config.isActive && (
                          <Badge variant="sage" size="sm" dot pill>
                            使用中
                          </Badge>
                        )}
                      </div>
                    </div>
                    <div className="flex items-center gap-1.5 mt-1 min-w-0">
                      <p className="text-xs font-mono text-[var(--text-muted)] truncate">
                        {config.model || config.provider}
                      </p>
                      {cfgModels.length > 1 && (
                        <span className="shrink-0 text-[10px] font-mono px-1.5 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-secondary)]">
                          +{cfgModels.length - 1}
                        </span>
                      )}
                    </div>
                    {config.sourceType === 'MANAGED_GRANT' && config.grantTotalTokens != null && (
                      <p className="mt-1 text-[11px] font-mono text-[var(--accent-primary)] tabular-nums">
                        余 {formatGrantTokens(config.grantRemainingTokens)} /{' '}
                        {formatGrantTokens(config.grantTotalTokens)}
                      </p>
                    )}
                  </button>
                  <button
                    type="button"
                    disabled={isLastProtectedConfig}
                    onClick={e => {
                      e.stopPropagation()
                      if (isLastProtectedConfig) return
                      setDeleteTarget(config)
                    }}
                    title={
                      isLastProtectedConfig
                        ? '至少保留一条可用 AI 配置，如需移除请先新增其他配置'
                        : '删除配置'
                    }
                    aria-label={`删除配置 ${config.name || config.provider}`}
                    className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors duration-150 shrink-0 cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed disabled:hover:text-[var(--text-muted)] disabled:hover:bg-transparent"
                  >
                    <FiTrash2 className="w-3.5 h-3.5" />
                  </button>
                </div>
              )
            })}

            <button
              type="button"
              data-tour="ai-add-btn"
              onClick={handleNew}
              className="w-full flex items-center justify-center gap-1.5 p-2.5 rounded-lg border border-dashed border-[var(--border-default)] text-sm text-[var(--text-secondary)] hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)]/40 transition-colors duration-150 cursor-pointer"
            >
              <FiPlus className="w-4 h-4" />
              <span>添加新配置</span>
            </button>
          </div>
        </Card>

        {/* 右侧：配置详情表单 */}
        <Card padding="lg" className="lg:col-span-2 space-y-5">
          <div className="flex items-center justify-between gap-2 pb-3 border-b border-[var(--border-subtle)]">
            <div className="flex items-center gap-2">
              <h3 className="text-sm font-semibold text-[var(--text-primary)]">
                {isNew ? '新建配置' : '配置详情'}
              </h3>
              {isManagedGrant && (
                <Badge variant="accent" size="sm" pill>
                  官方赠送 · 平台托管
                </Badge>
              )}
              {!isNew && selectedConfig?.isActive && (
                <Badge variant="sage" size="sm" pill>
                  默认使用中
                </Badge>
              )}
            </div>
            {isNew && configs.length > 0 && (
              <button
                type="button"
                onClick={() => {
                  const first = configs.find(c => c.isActive) || configs[0]
                  if (first) applyConfigToForm(first)
                }}
                className="text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] transition-colors cursor-pointer"
              >
                ← 返回详情
              </button>
            )}
          </div>

          <div className="space-y-4">
            {isManagedGrant && selectedConfig && (
              <div
                data-testid="managed-grant-banner"
                className="rounded-xl p-4 bg-[var(--accent-primary-soft)]/50 border border-[var(--accent-primary-border)] space-y-2.5"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 text-xs font-semibold text-[var(--text-primary)]">
                    <FiShield className="w-4 h-4 text-[var(--accent-primary)]" />
                    <span>平台托管赠送额度（免配置 API Key）</span>
                  </div>
                  {selectedGrantStatus && (
                    <Badge variant={selectedGrantStatus.variant} size="sm" dot>
                      {selectedGrantStatus.label}
                    </Badge>
                  )}
                </div>

                {selectedConfig.grantTotalTokens != null && selectedConfig.grantTotalTokens > 0 && (
                  <div className="space-y-1.5">
                    <div className="flex flex-wrap items-center justify-between gap-2 text-xs font-mono tabular-nums">
                      <span className="font-semibold text-[var(--text-primary)]">
                        剩余 {formatGrantTokens(selectedConfig.grantRemainingTokens)} Tokens
                      </span>
                      <span className="text-[var(--text-secondary)]">
                        已消耗 {formatGrantTokens(selectedConfig.grantUsedTokens)} / 总计{' '}
                        {formatGrantTokens(selectedConfig.grantTotalTokens)}
                      </span>
                    </div>
                    <div className="h-2 w-full rounded-full bg-[var(--surface-card)] overflow-hidden border border-[var(--border-subtle)]">
                      <div
                        className={`h-full rounded-full transition-all ${
                          selectedGrantUsedPct >= 90
                            ? 'bg-[var(--accent-danger)]'
                            : selectedGrantUsedPct >= 70
                              ? 'bg-[var(--accent-amber)]'
                              : 'bg-[var(--accent-sage)]'
                        }`}
                        style={{ width: `${selectedGrantUsedPct}%` }}
                      />
                    </div>
                    {selectedConfig.grantExpiresAt && (
                      <p className="text-[11px] text-[var(--text-muted)]">
                        有效期至：{new Date(selectedConfig.grantExpiresAt).toLocaleString('zh-CN')}
                      </p>
                    )}
                  </div>
                )}

                <p className="text-[11px] text-[var(--text-secondary)] leading-relaxed">
                  请求由后端经平台赞助通道安全代理发送并按实际消耗自动扣减，API Key 与上游地址均锁定不可编辑；你可以在下方切换授权模型或修改配置显示名称。
                </p>
              </div>
            )}

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  配置名称
                </label>
                <input
                  type="text"
                  value={name}
                  onChange={e => setName(e.target.value)}
                  placeholder="例如：Claude 主力 / DeepSeek"
                  className={INPUT_CLS}
                />
              </div>

              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  服务商协议
                </label>
                {isManagedGrant ? (
                  <input
                    type="text"
                    readOnly
                    disabled
                    value={provider}
                    className={`${INPUT_CLS} opacity-75 cursor-not-allowed font-mono`}
                  />
                ) : (
                  <CustomSelect
                    value={provider}
                    onChange={handleProviderChange}
                    options={providerOptions}
                  />
                )}
              </div>
            </div>

            <div>
              <div className="flex items-center justify-between gap-2 mb-1.5">
                <label className="text-xs font-medium text-[var(--text-secondary)]">
                  API Key
                </label>
                {maskedKey && !isNew && !isManagedGrant && (
                  <span className="text-[11px] font-mono text-[var(--text-muted)]">
                    当前：{maskedKey}
                  </span>
                )}
              </div>
              {isManagedGrant ? (
                <input
                  type="text"
                  readOnly
                  disabled
                  aria-label="托管 API Key 状态"
                  value={maskedKey || '平台托管额度 · 无需填写'}
                  className={`${INPUT_CLS} opacity-75 cursor-not-allowed font-mono`}
                />
              ) : (
                <div className="relative">
                  <input
                    type={showApiKey ? 'text' : 'password'}
                    value={apiKey}
                    onChange={e => setApiKey(e.target.value)}
                    placeholder={isNew ? '输入 API Key' : '留空则保持现有密钥不变'}
                    className={`${INPUT_CLS} pr-9 font-mono`}
                  />
                  <button
                    type="button"
                    onClick={() => setShowApiKey(prev => !prev)}
                    aria-label={showApiKey ? '隐藏 API Key' : '显示 API Key'}
                    className="absolute right-2.5 top-1/2 -translate-y-1/2 p-1 text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
                  >
                    {showApiKey ? <FiEyeOff className="w-4 h-4" /> : <FiEye className="w-4 h-4" />}
                  </button>
                </div>
              )}
            </div>

            <div>
              <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                Base URL
              </label>
              <input
                type="text"
                readOnly={isManagedGrant}
                disabled={isManagedGrant}
                value={baseUrl}
                onChange={e => setBaseUrl(e.target.value)}
                placeholder="https://api.openai.com/v1"
                className={`${INPUT_CLS} font-mono ${isManagedGrant ? 'opacity-75 cursor-not-allowed' : ''}`}
              />
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-3 gap-4 items-start">
              <div className="sm:col-span-2 space-y-2">
                <div className="flex items-center justify-between gap-2">
                  <label className="block text-xs font-medium text-[var(--text-secondary)]">
                    {isManagedGrant
                      ? '平台授权模型列表（点击切换当前默认模型）'
                      : '模型 ID 列表（支持多个模型，点击设为当前默认）'}
                  </label>
                  <span className="text-[11px] font-mono text-[var(--text-muted)] tabular-nums">
                    {models.length} 个模型
                  </span>
                </div>

                {/* 已添加模型标签列表 */}
                {models.length > 0 && (
                  <div className="flex flex-wrap gap-1.5">
                    {models.map(itemId => {
                      const isCurrent = itemId === model
                      const isEditing = !isManagedGrant && editingModelId === itemId
                      if (isEditing) {
                        return (
                          <div
                            key={itemId}
                            className="inline-flex items-center gap-1 pl-2 pr-1 py-0.5 rounded-lg border border-[var(--accent-primary)] bg-[var(--surface-card)] text-xs font-mono"
                          >
                            <input
                              type="text"
                              autoFocus
                              value={editingModelValue}
                              onChange={e => setEditingModelValue(e.target.value)}
                              onKeyDown={handleEditModelKeyDown}
                              aria-label={`编辑模型 ID ${itemId}`}
                              className="w-44 bg-transparent text-xs font-mono text-[var(--text-primary)] focus:outline-none"
                            />
                            <button
                              type="button"
                              onClick={commitEditModelId}
                              aria-label="确认修改模型"
                              title="确认修改 (Enter)"
                              className="p-0.5 rounded text-[var(--accent-sage)] hover:bg-[var(--accent-sage-soft)] cursor-pointer"
                            >
                              <FiCheck className="w-3.5 h-3.5" />
                            </button>
                            <button
                              type="button"
                              onClick={cancelEditModelId}
                              aria-label="取消修改模型"
                              title="取消 (Esc)"
                              className="p-0.5 rounded text-[var(--text-muted)] hover:bg-[var(--surface-subtle)] cursor-pointer"
                            >
                              <FiX className="w-3.5 h-3.5" />
                            </button>
                          </div>
                        )
                      }
                      return (
                        <div
                          key={itemId}
                          className={[
                            'inline-flex items-center gap-1 pl-2.5 pr-1.5 py-1 rounded-lg border text-xs font-mono transition-colors',
                            isCurrent
                              ? 'bg-[var(--accent-sage-soft)] border-[var(--accent-sage-border)] text-[var(--accent-sage)] font-medium'
                              : 'bg-[var(--surface-subtle)]/60 border-[var(--border-default)] text-[var(--text-secondary)] hover:border-[var(--border-strong)]',
                          ].join(' ')}
                        >
                          <button
                            type="button"
                            onClick={() => setModel(itemId)}
                            onDoubleClick={() => {
                              if (!isManagedGrant) startEditModelId(itemId)
                            }}
                            title={
                              isManagedGrant
                                ? isCurrent
                                  ? '当前默认模型'
                                  : '点击设为当前默认模型'
                                : isCurrent
                                  ? '当前默认模型（双击可修改）'
                                  : '点击设为当前默认模型（双击可修改）'
                            }
                            className="inline-flex items-center gap-1 cursor-pointer"
                          >
                            {isCurrent && <FiCheck className="w-3 h-3 shrink-0" />}
                            <span>{itemId}</span>
                            {isCurrent && (
                              <span className="text-[10px] font-sans opacity-80">默认</span>
                            )}
                          </button>
                          {!isManagedGrant && (
                            <button
                              type="button"
                              onClick={() => startEditModelId(itemId)}
                              aria-label={`修改模型 ${itemId}`}
                              title="修改模型 ID"
                              className="p-0.5 rounded opacity-70 hover:opacity-100 hover:bg-black/10 dark:hover:bg-white/10 cursor-pointer"
                            >
                              <FiEdit2 className="w-3 h-3" />
                            </button>
                          )}
                          {!isManagedGrant && models.length > 1 && (
                            <button
                              type="button"
                              onClick={() => removeModelId(itemId)}
                              aria-label={`移除模型 ${itemId}`}
                              title="移除模型"
                              className="p-0.5 rounded opacity-70 hover:opacity-100 hover:bg-black/10 dark:hover:bg-white/10 cursor-pointer"
                            >
                              <FiX className="w-3 h-3" />
                            </button>
                          )}
                        </div>
                      )
                    })}
                  </div>
                )}

                {/* 新增模型 ID 输入框（仅用户自有配置展示） */}
                {!isManagedGrant && (
                  <div className="flex items-center gap-2">
                    <input
                      type="text"
                      value={modelDraft}
                      onChange={e => setModelDraft(e.target.value)}
                      onKeyDown={handleModelDraftKeyDown}
                      placeholder="输入模型 ID（支持逗号批量添加，按 Enter 加入），如 gpt-4o"
                      className={`${INPUT_CLS} font-mono flex-1`}
                    />
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => addModelIds(modelDraft)}
                      disabled={!modelDraft.trim()}
                      icon={<FiPlus className="w-3.5 h-3.5" />}
                    >
                      添加
                    </Button>
                  </div>
                )}
              </div>

              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  最大 Token 数
                </label>
                <input
                  type="number"
                  min={1}
                  value={maxTokens}
                  onChange={e => setMaxTokens(Number(e.target.value))}
                  className={`${INPUT_CLS} font-mono tabular-nums`}
                />
              </div>
            </div>

            <div className="pt-2 space-y-2">
              <div className="flex flex-wrap items-center gap-2.5">
                <Button variant="primary" size="md" loading={saving} onClick={handleSave}>
                  {saving ? '保存中…' : '保存'}
                </Button>
                <Button
                  variant="secondary"
                  size="md"
                  loading={testing}
                  disabled={!canTestConnection}
                  title={!canTestConnection ? '请先保存当前修改后再测试连接' : undefined}
                  onClick={handleTest}
                >
                  {testing ? '测试中…' : `测试连接${model ? ` (${model})` : ''}`}
                </Button>
                {!isNew && selectedId && selectedConfig && !selectedConfig.isActive && (
                  <Button
                    variant="secondary"
                    size="md"
                    loading={activatingId === selectedId}
                    icon={<FiCheckCircle className="w-4 h-4" />}
                    onClick={() => handleActivate(selectedId)}
                  >
                    设为默认
                  </Button>
                )}
              </div>
              {!canTestConnection && (
                <p className="text-xs text-[var(--text-muted)]">
                  请先保存当前配置修改后再测试连接（支持测试任意已保存配置及其选中模型）
                </p>
              )}
            </div>

            {testResult && (
              <div className="space-y-2">
                <div
                  className={`p-3 rounded-lg border text-xs leading-relaxed ${
                    testResult.success
                      ? 'bg-[var(--accent-sage-soft)] border-[var(--accent-sage-border)] text-[var(--accent-sage)]'
                      : 'bg-[var(--accent-danger-soft)] border-[var(--accent-danger-border)] text-[var(--accent-danger)]'
                  }`}
                >
                  {testResult.message}
                </div>

                {testResult.success && testResult.kvCacheHint && (
                  <div
                    data-testid="kv-cache-probe-hint"
                    className={`p-3 rounded-lg border text-xs leading-relaxed flex items-start gap-2 ${
                      testResult.kvCacheFieldSupported
                        ? 'bg-[var(--accent-sage-soft)]/70 border-[var(--accent-sage-border)] text-[var(--accent-sage)]'
                        : 'bg-[var(--accent-amber-soft)] border-[var(--accent-amber-border)] text-[var(--accent-amber)]'
                    }`}
                  >
                    {testResult.kvCacheFieldSupported ? (
                      <FiCheckCircle className="w-4 h-4 shrink-0 mt-0.5" />
                    ) : (
                      <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                    )}
                    <div className="space-y-0.5">
                      <div className="font-medium">
                        {testResult.kvCacheFieldSupported
                          ? 'KV Cache 统计字段检测通过'
                          : 'KV Cache 统计字段未检测到'}
                      </div>
                      <p className="opacity-95">{testResult.kvCacheHint}</p>
                    </div>
                  </div>
                )}
              </div>
            )}
          </div>
        </Card>
      </div>

      {/* Token 消耗柱状图 */}
      <Card padding="lg">
        <div className="flex flex-wrap items-baseline justify-between gap-2 mb-5">
          <div>
            <h3 className="text-sm font-semibold text-[var(--text-primary)]">
              Token 消耗（近 7 天）
            </h3>
            <p className="text-xs text-[var(--text-muted)] mt-0.5 tabular-nums">
              总计 {totalTokens.toLocaleString()} tokens
            </p>
          </div>
        </div>

        {totalTokens === 0 ? (
          <p className="text-sm text-[var(--text-muted)] py-8 text-center">暂无消耗数据</p>
        ) : (
          <div className="flex items-end gap-3 h-44 pt-4">
            {tokenUsage.map((d, i) => {
              const height = maxTokenValue > 0 ? (d.tokens / maxTokenValue) * 100 : 0
              return (
                <div key={`${d.date}-${i}`} className="flex-1 flex flex-col items-center gap-2 group">
                  <span className="text-[11px] font-mono tabular-nums text-[var(--text-secondary)] opacity-0 group-hover:opacity-100 transition-opacity duration-150">
                    {d.tokens.toLocaleString()}
                  </span>
                  <div className="w-full max-w-[44px] flex items-end h-[120px] rounded-t-md bg-[var(--surface-subtle)]/70">
                    <div
                      className="w-full rounded-t-md bg-[var(--accent-primary)]/85 group-hover:bg-[var(--accent-primary)] transition-all duration-150"
                      style={{ height: `${Math.max(height, d.tokens > 0 ? 4 : 0)}%` }}
                    />
                  </div>
                  <span className="text-xs font-mono tabular-nums text-[var(--text-muted)]">
                    {d.date.slice(5)}
                  </span>
                </div>
              )
            })}
          </div>
        )}
      </Card>

      {/* 删除确认弹窗 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="确认删除 AI 配置"
        description={
          <>
            确定要删除配置「
            <span className="font-medium text-[var(--text-primary)]">
              {deleteTarget?.name || deleteTarget?.provider}
            </span>
            」吗？删除后无法恢复。
          </>
        }
        confirmText="确认删除"
        variant="danger"
        loading={deleting}
        onConfirm={confirmDelete}
        onCancel={() => setDeleteTarget(null)}
      />
    </div>
  )
}
