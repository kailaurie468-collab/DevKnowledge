import { useState, useEffect, useCallback, useMemo } from 'react'
import { FiCheckCircle, FiEye, FiEyeOff, FiInfo, FiPlus, FiTrash2 } from 'react-icons/fi'
import { embeddingApi } from '@/api/embedding'
import { kbApi } from '@/api/kb'
import { useNotify } from '@/stores/notify'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'
import type {
  EmbeddingConfig,
  EmbeddingConfigRequest,
  TokenUsage,
  KnowledgeBase,
} from '@/types/api'

const INPUT_CLS =
  'w-full px-3 py-2 rounded-lg text-sm bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] transition-colors duration-150 focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20'

export function EmbeddingSettings() {
  const { notify } = useNotify()
  const [configs, setConfigs] = useState<EmbeddingConfig[]>([])
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [isNew, setIsNew] = useState(false)
  const [knowledgeBases, setKnowledgeBases] = useState<KnowledgeBase[]>([])

  const [name, setName] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [showApiKey, setShowApiKey] = useState(false)
  const [baseUrl, setBaseUrl] = useState('https://api.openai.com/v1')
  const [modelName, setModelName] = useState('text-embedding-3-small')
  const [maskedKey, setMaskedKey] = useState('')

  const [testResult, setTestResult] = useState<{ success: boolean; message: string } | null>(null)
  const [testing, setTesting] = useState(false)
  const [saving, setSaving] = useState(false)
  const [activatingId, setActivatingId] = useState<string | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<EmbeddingConfig | null>(null)
  const [deleting, setDeleting] = useState(false)
  const [tokenUsage, setTokenUsage] = useState<TokenUsage[]>([])

  // 仅填充表单供查看/编辑，避免浏览时误触发默认激活切换
  const applyConfigToForm = useCallback((config: EmbeddingConfig) => {
    setSelectedId(config.id || null)
    setIsNew(false)
    setName(config.name || '')
    setBaseUrl(config.baseUrl)
    setModelName(config.modelName || 'text-embedding-3-small')
    setMaskedKey(config.apiKeyMasked)
    setApiKey('')
    setShowApiKey(false)
    setTestResult(null)
  }, [])

  const loadConfigs = useCallback(
    async (preferredId?: string | null) => {
      try {
        const list = await embeddingApi.getAllConfigs()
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
        if (target) applyConfigToForm(target)
      } catch (err) {
        console.error(err)
      }
    },
    [applyConfigToForm]
  )

  useEffect(() => {
    loadConfigs()
    kbApi.getKbs().then(setKnowledgeBases).catch(console.error)
    embeddingApi.getTokenUsage().then(setTokenUsage).catch(console.error)
  }, [loadConfigs])

  const handleNew = () => {
    setSelectedId(null)
    setIsNew(true)
    setName('')
    setBaseUrl('https://api.openai.com/v1')
    setModelName('text-embedding-3-small')
    setApiKey('')
    setShowApiKey(false)
    setMaskedKey('')
    setTestResult(null)
  }

  const handleSave = async () => {
    if (!name.trim()) {
      notify('请输入配置名称', 'error')
      return
    }
    if (!modelName.trim()) {
      notify('请输入 Embedding 模型名', 'error')
      return
    }
    if (!baseUrl.trim()) {
      notify('请输入 API Base URL', 'error')
      return
    }
    if (!apiKey.trim() && isNew) {
      notify('请输入 API Key', 'error')
      return
    }

    setSaving(true)
    try {
      const data: EmbeddingConfigRequest = {
        configId: selectedId || undefined,
        name: name.trim(),
        apiKey,
        baseUrl: baseUrl.trim(),
        modelName: modelName.trim(),
      }
      const saved = await embeddingApi.updateConfig(data)
      setMaskedKey(saved.apiKeyMasked)
      setApiKey('')
      setShowApiKey(false)
      setIsNew(false)
      setSelectedId(saved.id || null)
      await loadConfigs(saved.id || null)
      notify('Embedding 配置已保存', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存失败', 'error')
    } finally {
      setSaving(false)
    }
  }

  const handleActivate = async (id: string) => {
    setActivatingId(id)
    try {
      await embeddingApi.switchConfig(id)
      await loadConfigs(id)
      notify('已设为默认 Embedding 配置', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '切换失败', 'error')
    } finally {
      setActivatingId(null)
    }
  }

  const handleTest = async () => {
    setTesting(true)
    setTestResult(null)
    try {
      const res = await embeddingApi.testConfig()
      setTestResult(res)
    } catch (err) {
      setTestResult({ success: false, message: err instanceof Error ? err.message : '测试失败' })
    } finally {
      setTesting(false)
    }
  }

  const confirmDelete = async () => {
    if (!deleteTarget?.id) return
    setDeleting(true)
    try {
      await embeddingApi.deleteConfig(deleteTarget.id)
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
  const hasUnsavedChanges =
    isNew ||
    !selectedConfig ||
    name.trim() !== (selectedConfig.name || '').trim() ||
    baseUrl.trim() !== (selectedConfig.baseUrl || '').trim() ||
    modelName.trim() !== (selectedConfig.modelName || 'text-embedding-3-small').trim() ||
    Boolean(apiKey.trim())
  const canTestConnection = Boolean(!isNew && selectedConfig?.isActive && !hasUnsavedChanges)

  // 仅展示与当前查看/编辑配置的模型名匹配的知识库
  const currentConfigModel = (
    (isNew ? modelName : selectedConfig?.modelName) || ''
  )
    .trim()
    .toLowerCase()
  const matchedKnowledgeBases = useMemo(() => {
    if (!currentConfigModel) return []
    return knowledgeBases.filter(
      kb => (kb.embeddingModel || '').trim().toLowerCase() === currentConfigModel
    )
  }, [currentConfigModel, knowledgeBases])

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
                {activeConfig.name || 'Embedding AI'}
              </Badge>
              <span className="text-xs font-mono text-[var(--text-secondary)] truncate">
                {activeConfig.modelName || '未指定模型'}
              </span>
            </>
          ) : (
            <Badge variant="amber" size="md" dot pill>
              尚未配置 Embedding
            </Badge>
          )}
        </div>
        <span className="text-xs text-[var(--text-muted)] tabular-nums">
          共 {configs.length} 项配置 · {knowledgeBases.length} 个知识库
        </span>
      </Card>

      <div className="grid grid-cols-1 lg:grid-cols-3 gap-5 items-start">
        {/* 左侧：配置列表 */}
        <Card padding="sm" className="space-y-3">
          <div className="flex items-center justify-between px-1">
            <h2 className="text-sm font-medium text-[var(--text-secondary)]">我的 Embedding</h2>
            <span className="text-[11px] text-[var(--text-muted)]">点击查看或编辑</span>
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
                        {config.name || 'OpenAI Embedding'}
                      </span>
                      {config.isActive && (
                        <Badge variant="sage" size="sm" dot pill className="shrink-0">
                          使用中
                        </Badge>
                      )}
                    </div>
                    <p className="text-xs font-mono text-[var(--text-muted)] truncate mt-1">
                      {config.modelName || config.baseUrl}
                    </p>
                  </button>
                  <button
                    type="button"
                    onClick={e => {
                      e.stopPropagation()
                      setDeleteTarget(config)
                    }}
                    title="删除配置"
                    aria-label={`删除配置 ${config.name || 'OpenAI Embedding'}`}
                    className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors duration-150 shrink-0 cursor-pointer"
                  >
                    <FiTrash2 className="w-3.5 h-3.5" />
                  </button>
                </div>
              )
            })}

            <button
              type="button"
              onClick={handleNew}
              className="w-full flex items-center justify-center gap-1.5 p-2.5 rounded-lg border border-dashed border-[var(--border-default)] text-sm text-[var(--text-secondary)] hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)]/40 transition-colors duration-150 cursor-pointer"
            >
              <FiPlus className="w-4 h-4" />
              <span>添加新配置</span>
            </button>
          </div>
        </Card>

        {/* 右侧：配置编辑 / 新建表单 */}
        <Card padding="lg" className="lg:col-span-2 space-y-5">
          <div className="flex items-center justify-between gap-2 pb-3 border-b border-[var(--border-subtle)]">
            <div className="flex items-center gap-2">
              <h3 className="text-sm font-semibold text-[var(--text-primary)]">
                {isNew ? '新建配置' : '配置详情'}
              </h3>
              {!isNew && selectedConfig && (
                selectedConfig.isActive ? (
                  <Badge variant="sage" size="sm" dot pill>
                    默认使用中
                  </Badge>
                ) : (
                  <Badge variant="neutral" size="sm" pill>
                    未激活
                  </Badge>
                )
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

          {isNew || selectedConfig ? (
            <div className="space-y-4">
              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  配置名称
                </label>
                <input
                  type="text"
                  value={name}
                  onChange={e => setName(e.target.value)}
                  placeholder="My Embedding AI"
                  className={INPUT_CLS}
                />
              </div>

              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  Embedding 模型
                </label>
                <input
                  type="text"
                  value={modelName}
                  onChange={e => setModelName(e.target.value)}
                  placeholder="如：text-embedding-3-small"
                  className={`${INPUT_CLS} font-mono`}
                />
                <p className="text-[11px] text-[var(--text-muted)] mt-1">
                  常见模型：text-embedding-3-small、text-embedding-3-large、text-embedding-ada-002
                </p>
              </div>

              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  API Base URL
                </label>
                <input
                  type="text"
                  value={baseUrl}
                  onChange={e => setBaseUrl(e.target.value)}
                  placeholder="https://api.openai.com/v1"
                  className={`${INPUT_CLS} font-mono`}
                />
                <p className="text-[11px] text-[var(--text-muted)] mt-1">
                  不含端点路径，例如 https://api.openai.com/v1
                </p>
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
                    placeholder={isNew ? 'sk-...' : '留空则保持现有密钥不变'}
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

              <div className="flex items-start gap-2.5 p-3 rounded-xl bg-[var(--accent-slate-soft)] border border-[var(--accent-slate-border)] text-xs leading-relaxed">
                <FiInfo className="w-4 h-4 text-[var(--accent-slate)] shrink-0 mt-0.5" />
                <div className="text-[var(--text-secondary)] space-y-0.5">
                  <p className="font-medium text-[var(--accent-slate)]">关于 Embedding 模型</p>
                  <p>此处管理 API 凭证，不同知识库可按需在同一服务下指定不同 Embedding 模型。</p>
                </div>
              </div>

              {!isNew && selectedConfig && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2">
                    <p className="text-xs font-medium text-[var(--text-secondary)]">
                      关联的知识库
                    </p>
                    <span className="text-[11px] text-[var(--text-muted)] tabular-nums">
                      匹配模型 {selectedConfig.modelName || '未指定'} · {matchedKnowledgeBases.length}{' '}
                      个
                    </span>
                  </div>
                  {matchedKnowledgeBases.length > 0 ? (
                    <div className="space-y-1.5">
                      {matchedKnowledgeBases.map(kb => (
                        <div
                          key={kb.id}
                          className="flex items-center justify-between gap-3 px-3 py-2 rounded-lg bg-[var(--surface-elevated)] border border-[var(--border-subtle)]"
                        >
                          <span className="text-sm font-medium text-[var(--text-primary)] truncate">
                            {kb.name}
                          </span>
                          <span className="text-xs font-mono text-[var(--text-muted)] shrink-0">
                            {kb.embeddingModel || '未指定'}
                          </span>
                        </div>
                      ))}
                    </div>
                  ) : (
                    <p className="text-xs text-[var(--text-muted)]">
                      暂无使用模型 {selectedConfig.modelName || '未指定'} 的知识库
                    </p>
                  )}
                </div>
              )}

              <div className="pt-1 space-y-2">
                <div className="flex flex-wrap items-center gap-2.5">
                  <Button variant="primary" size="md" loading={saving} onClick={handleSave}>
                    {saving ? '保存中…' : '保存'}
                  </Button>
                  <Button
                    variant="secondary"
                    size="md"
                    loading={testing}
                    disabled={!canTestConnection}
                    title={!canTestConnection ? '请先保存并设为默认配置后再测试' : undefined}
                    onClick={handleTest}
                  >
                    {testing ? '测试中…' : '测试连接'}
                  </Button>
                  {!isNew && selectedConfig?.id && !selectedConfig.isActive && (
                    <Button
                      variant="secondary"
                      size="md"
                      loading={activatingId === selectedConfig.id}
                      icon={<FiCheckCircle className="w-4 h-4" />}
                      onClick={() => handleActivate(selectedConfig.id!)}
                    >
                      设为默认
                    </Button>
                  )}
                </div>
                {!canTestConnection && (
                  <p className="text-xs text-[var(--text-muted)]">
                    请先保存并设为默认配置后再测试
                  </p>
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
          ) : (
            <p className="text-sm text-[var(--text-muted)]">请选择或创建一个配置</p>
          )}
        </Card>
      </div>

      {/* Token 消耗柱状图 */}
      <Card padding="lg">
        <div className="mb-5">
          <h3 className="text-sm font-semibold text-[var(--text-primary)]">
            Embedding Token 消耗（近 7 天）
          </h3>
          <p className="text-xs text-[var(--text-muted)] mt-0.5 tabular-nums">
            总计 {totalTokens.toLocaleString()} tokens
          </p>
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

      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="确认删除 Embedding 配置"
        description={
          <>
            确定要删除配置「
            <span className="font-medium text-[var(--text-primary)]">
              {deleteTarget?.name || 'OpenAI Embedding'}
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
