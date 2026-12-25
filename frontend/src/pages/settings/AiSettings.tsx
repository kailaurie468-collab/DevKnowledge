import { useState, useEffect, useCallback } from 'react'
import { FiCheckCircle, FiEye, FiEyeOff, FiPlus, FiTrash2 } from 'react-icons/fi'
import { settingsApi } from '@/api/settings'
import { useNotify } from '@/stores/notify'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'
import type { AiConfig, AiConfigRequest, ProviderInfo, TokenUsage } from '@/types/api'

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
  const [maxTokens, setMaxTokens] = useState(10000)
  const [maskedKey, setMaskedKey] = useState('')

  const [testResult, setTestResult] = useState<{ success: boolean; message: string } | null>(null)
  const [testing, setTesting] = useState(false)
  const [saving, setSaving] = useState(false)
  const [activatingId, setActivatingId] = useState<string | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<AiConfig | null>(null)
  const [deleting, setDeleting] = useState(false)

  // Token 消耗
  const [tokenUsage, setTokenUsage] = useState<TokenUsage[]>([])

  // 仅填充表单用于查看/编辑，不触发激活切换（避免误触）
  const applyConfigToForm = useCallback((config: AiConfig) => {
    setSelectedId(config.id || null)
    setIsNew(false)
    setName(config.name || '')
    setProvider(config.provider)
    setBaseUrl(config.baseUrl)
    setModel(config.model)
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
          setSelectedId(null)
          setIsNew(true)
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
    [applyConfigToForm]
  )

  useEffect(() => {
    settingsApi.getProviders().then(setProviders).catch(console.error)
    settingsApi.getTokenUsage().then(setTokenUsage).catch(console.error)
    loadConfigs()
  }, [loadConfigs])

  const handleNew = () => {
    setSelectedId(null)
    setIsNew(true)
    setName('')
    setProvider('openai')
    setApiKey('')
    setShowApiKey(false)
    const defaultProvider = providers.find(p => p.name === 'openai')
    setBaseUrl(defaultProvider?.defaultBaseUrl || '')
    setModel('')
    setMaxTokens(10000)
    setMaskedKey('')
    setTestResult(null)
  }

  const handleProviderChange = (nextProvider: string) => {
    setProvider(nextProvider)
    if (isNew) {
      const p = providers.find(item => item.name === nextProvider)
      if (p?.defaultBaseUrl) setBaseUrl(p.defaultBaseUrl)
    }
  }

  const handleSave = async () => {
    setSaving(true)
    try {
      const data: AiConfigRequest = {
        configId: selectedId || undefined,
        name: name.trim() || provider,
        provider,
        apiKey,
        baseUrl: baseUrl.trim(),
        model: model.trim(),
        maxTokens,
      }
      const saved = await settingsApi.updateAiConfig(data)
      setMaskedKey(saved.apiKeyMasked)
      setApiKey('')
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
      const res = await settingsApi.testAiConfig()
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
  const providerOptions =
    providers.length > 0
      ? providers.map(p => ({ value: p.name, label: p.name }))
      : FALLBACK_PROVIDERS
  const currentProviderInfo = providers.find(p => p.name === provider)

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
                      {config.isActive && (
                        <Badge variant="sage" size="sm" dot pill className="shrink-0">
                          使用中
                        </Badge>
                      )}
                    </div>
                    <p className="text-xs font-mono text-[var(--text-muted)] truncate mt-1">
                      {config.model || config.provider}
                    </p>
                  </button>
                  <button
                    type="button"
                    onClick={e => {
                      e.stopPropagation()
                      setDeleteTarget(config)
                    }}
                    title="删除配置"
                    aria-label={`删除配置 ${config.name || config.provider}`}
                    className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors duration-150 shrink-0 cursor-pointer"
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
                <CustomSelect
                  value={provider}
                  onChange={handleProviderChange}
                  options={providerOptions}
                />
              </div>
            </div>

            <div>
              <div className="flex items-center justify-between gap-2 mb-1.5">
                <label className="text-xs font-medium text-[var(--text-secondary)]">
                  API Key
                </label>
                {maskedKey && !isNew && (
                  <span className="text-[11px] font-mono text-[var(--text-muted)]">
                    当前：{maskedKey}
                  </span>
                )}
              </div>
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
            </div>

            <div>
              <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                Base URL
              </label>
              <input
                type="text"
                value={baseUrl}
                onChange={e => setBaseUrl(e.target.value)}
                placeholder="https://api.openai.com/v1"
                className={`${INPUT_CLS} font-mono`}
              />
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-3 gap-4">
              <div className="sm:col-span-2">
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  模型名称
                </label>
                <input
                  type="text"
                  value={model}
                  onChange={e => setModel(e.target.value)}
                  placeholder="如：gpt-4o / deepseek-chat"
                  className={`${INPUT_CLS} font-mono`}
                />
                {currentProviderInfo?.models?.length ? (
                  <p className="mt-1 text-[11px] text-[var(--text-muted)] truncate">
                    可选参考：{currentProviderInfo.models.slice(0, 4).join('、')}
                  </p>
                ) : null}
              </div>

              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  最大 Token 数
                </label>
                <input
                  type="number"
                  value={maxTokens}
                  onChange={e => setMaxTokens(Number(e.target.value))}
                  className={`${INPUT_CLS} font-mono tabular-nums`}
                />
              </div>
            </div>

            <div className="pt-2 flex flex-wrap items-center gap-2.5">
              <Button variant="primary" size="md" loading={saving} onClick={handleSave}>
                {saving ? '保存中…' : '保存'}
              </Button>
              <Button
                variant="secondary"
                size="md"
                loading={testing}
                disabled={isNew}
                title={isNew ? '请先保存配置后再测试连接' : undefined}
                onClick={handleTest}
              >
                {testing ? '测试中…' : '测试连接'}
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

            {testResult && (
              <div
                className={`p-3 rounded-lg border text-xs leading-relaxed ${
                  testResult.success
                    ? 'bg-[var(--accent-sage-soft)] border-[var(--accent-sage-border)] text-[var(--accent-sage)]'
                    : 'bg-[var(--accent-danger-soft)] border-[var(--accent-danger-border)] text-[var(--accent-danger)]'
                }`}
              >
                {testResult.message}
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
