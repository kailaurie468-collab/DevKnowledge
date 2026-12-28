import { useState, useEffect, useCallback } from 'react'
import { FiCheckCircle, FiEye, FiEyeOff, FiInfo, FiPlus, FiTrash2 } from 'react-icons/fi'
import { rerankerApi } from '@/api/reranker'
import { useNotify } from '@/stores/notify'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'
import type { RerankerConfig, RerankerConfigRequest } from '@/types/api'

const INPUT_CLS =
  'w-full px-3 py-2 rounded-lg text-sm bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] transition-colors duration-150 focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20'

export function RerankerSettings() {
  const { notify } = useNotify()
  const [configs, setConfigs] = useState<RerankerConfig[]>([])
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [isNew, setIsNew] = useState(false)

  const [name, setName] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [showApiKey, setShowApiKey] = useState(false)
  const [baseUrl, setBaseUrl] = useState('https://api.openai.com/v1')
  const [model, setModel] = useState('')
  const [maskedKey, setMaskedKey] = useState('')

  const [testResult, setTestResult] = useState<{ success: boolean; message: string } | null>(null)
  const [testing, setTesting] = useState(false)
  const [saving, setSaving] = useState(false)
  const [activatingId, setActivatingId] = useState<string | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<RerankerConfig | null>(null)
  const [deleting, setDeleting] = useState(false)

  // 仅选中展示详情，避免浏览时误触发激活
  const applyConfigToForm = useCallback((config: RerankerConfig) => {
    setSelectedId(config.id || null)
    setIsNew(false)
    setName(config.name || '')
    setBaseUrl(config.baseUrl)
    setModel(config.model)
    setMaskedKey(config.apiKeyMasked)
    setApiKey('')
    setShowApiKey(false)
    setTestResult(null)
  }, [])

  const loadConfigs = useCallback(
    async (preferredId?: string | null) => {
      try {
        const list = await rerankerApi.getAllConfigs()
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
  }, [loadConfigs])

  const handleNew = () => {
    setSelectedId(null)
    setIsNew(true)
    setName('')
    setBaseUrl('https://api.openai.com/v1')
    setModel('')
    setApiKey('')
    setShowApiKey(false)
    setMaskedKey('')
    setTestResult(null)
  }

  const handleSave = async () => {
    setSaving(true)
    try {
      const data: RerankerConfigRequest = {
        configId: selectedId || undefined,
        name: name.trim() || 'Reranker',
        apiKey,
        baseUrl: baseUrl.trim(),
        model: model.trim(),
      }
      const saved = await rerankerApi.updateConfig(data)
      setMaskedKey(saved.apiKeyMasked)
      setModel(saved.model)
      setApiKey('')
      setShowApiKey(false)
      setIsNew(false)
      setSelectedId(saved.id || null)
      await loadConfigs(saved.id || null)
      notify('Reranker 配置已保存', 'success')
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
      const res = await rerankerApi.testConfig()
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
      await rerankerApi.switchConfig(id)
      await loadConfigs(id)
      notify('已设为默认 Reranker', 'success')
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
      await rerankerApi.deleteConfig(deleteTarget.id)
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
    model.trim() !== (selectedConfig.model || '').trim() ||
    Boolean(apiKey.trim())
  const canTestConnection = Boolean(!isNew && selectedConfig?.isActive && !hasUnsavedChanges)

  return (
    <div className="space-y-5">
      {/* 当前服务状态摘要条 */}
      <Card elevated padding="sm" className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-wrap items-center gap-2.5 min-w-0">
          <span className="text-xs font-medium text-[var(--text-secondary)]">当前启用</span>
          {activeConfig ? (
            <>
              <Badge variant="sage" size="md" dot pill>
                {activeConfig.name || 'Reranker'}
              </Badge>
              <span className="text-xs font-mono text-[var(--text-secondary)] truncate">
                {activeConfig.model || '未指定模型'}
              </span>
            </>
          ) : (
            <Badge variant="neutral" size="md" pill>
              未启用（可选）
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
            <h2 className="text-sm font-medium text-[var(--text-secondary)]">我的 Reranker</h2>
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
                        {config.name || 'Reranker'}
                      </span>
                      {config.isActive && (
                        <Badge variant="sage" size="sm" dot pill className="shrink-0">
                          使用中
                        </Badge>
                      )}
                    </div>
                    <p className="text-xs font-mono text-[var(--text-muted)] truncate mt-1">
                      {config.model || config.baseUrl}
                    </p>
                  </button>
                  <button
                    type="button"
                    onClick={e => {
                      e.stopPropagation()
                      setDeleteTarget(config)
                    }}
                    title="删除配置"
                    aria-label={`删除配置 ${config.name || 'Reranker'}`}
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

        {/* 右侧：配置表单 */}
        <Card padding="lg" className="lg:col-span-2 space-y-5">
          <div className="flex items-center justify-between gap-2 pb-3 border-b border-[var(--border-subtle)]">
            <h3 className="text-sm font-semibold text-[var(--text-primary)]">
              {isNew ? '新建配置' : '配置详情'}
            </h3>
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
            <div>
              <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                配置名称
              </label>
              <input
                type="text"
                value={name}
                onChange={e => setName(e.target.value)}
                placeholder="如：BGE Reranker"
                className={INPUT_CLS}
              />
            </div>
            <div>
              <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                API Base URL
              </label>
              <input
                type="text"
                value={baseUrl}
                onChange={e => setBaseUrl(e.target.value)}
                className={`${INPUT_CLS} font-mono`}
              />
            </div>
            <div>
              <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                模型名称
              </label>
              <input
                type="text"
                value={model}
                onChange={e => setModel(e.target.value)}
                placeholder="如：bge-reranker-v2-m3"
                className={`${INPUT_CLS} font-mono`}
              />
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

            <div className="flex items-start gap-2.5 p-3 rounded-xl bg-[var(--accent-slate-soft)] border border-[var(--accent-slate-border)] text-xs leading-relaxed">
              <FiInfo className="w-4 h-4 text-[var(--accent-slate)] shrink-0 mt-0.5" />
              <ul className="text-[var(--text-secondary)] space-y-0.5 list-disc list-inside">
                <li>对初始混合检索结果进行精细重排，提升 RAG 召回精度</li>
                <li>支持 OpenAI 兼容接口及自部署模型（如 BGE Reranker）</li>
                <li>保存并启用后，RAG 检索流程将自动调用当前激活的 Reranker</li>
              </ul>
            </div>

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
        </Card>
      </div>

      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="确认删除 Reranker 配置"
        description={
          <>
            确定要删除配置「
            <span className="font-medium text-[var(--text-primary)]">
              {deleteTarget?.name || 'Reranker'}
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
