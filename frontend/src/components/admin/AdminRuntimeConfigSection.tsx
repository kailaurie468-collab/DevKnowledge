import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  runtimeConfigApi,
  type AdminConfigOverview,
  type RedisTestResult,
  type RuntimeConfigItem,
  type RuntimeConfigUpdateEntry,
} from '@/api/runtimeConfig'
import { Badge, Button, Card } from '@/components/ui'
import { useFeatureConfigStore } from '@/stores/featureConfigStore'
import { useNotify } from '@/stores/notify'
import { formatDate, notifyAdminError } from './shared'

interface CategoryGroupMeta {
  id: string
  title: string
  subtitle: string
  categories: string[]
}

const NON_REDIS_GROUPS: CategoryGroupMeta[] = [
  {
    id: 'security',
    title: '安全与网络',
    subtitle: '代理透传 IP 信任策略与第三方 AI 出站 SSRF 白名单',
    categories: ['security'],
  },
  {
    id: 'ai-retrieval',
    title: 'AI 与检索',
    subtitle: '流式空闲超时、路由与改写 Fast 模型及混合检索 RRF 通道权重',
    categories: ['ai', 'router', 'rag'],
  },
  {
    id: 'observability',
    title: '观测与评测',
    subtitle: '请求链路保留周期与线上弱信号自动采集入箱开关',
    categories: ['observability'],
  },
  {
    id: 'feature',
    title: '站内功能开关',
    subtitle: '控制前端客服聊天、信封收件箱与新人幸运大转盘入口及限频，保存后实时生效',
    categories: ['feature'],
  },
]

const KEY_LABELS: Record<string, { label: string; unit?: string; placeholder?: string; step?: string }> = {
  'redis.enabled': { label: '启用 Redis L2 缓存与分布式锁' },
  'redis.host': { label: '主机地址', placeholder: '127.0.0.1 或容器服务名 redis' },
  'redis.port': { label: '端口', placeholder: '6379' },
  'redis.password': { label: '认证密码（AES-256-GCM 加密存储）' },
  'redis.database': { label: '逻辑库编号 (0-15)', placeholder: '0' },
  'redis.timeout_ms': { label: '命令超时', unit: 'ms', placeholder: '2000' },
  'security.trust_forwarded_headers': { label: '信任反向代理透传请求头' },
  'security.outbound_allow_fake_ip': { label: '放行代理 Fake-IP 网段 (198.18.0.0/15)' },
  'security.outbound_allowed_hosts': {
    label: '出站 URL 白名单主机',
    placeholder: '多个主机用逗号分隔，例如 127.0.0.1,ollama.internal',
  },
  'ai.stream_idle_timeout_seconds': { label: 'AI 流式响应空闲超时', unit: '秒', placeholder: '45' },
  'router.fast_model': { label: '路由与改写 Fast 模型名', placeholder: '留空则复用用户当前活跃 AI 模型' },
  'router.llm_timeout_ms': { label: '路由与改写 LLM 超时', unit: 'ms', placeholder: '8000' },
  'rag.bm25_weight': { label: 'BM25 词法通道权重', step: '0.1', placeholder: '1.0' },
  'rag.vector_weight': { label: 'Vector 向量通道权重', step: '0.1', placeholder: '1.0' },
  'observability.trace_retention_days': { label: '链路追踪数据保留天数', unit: '天', placeholder: '14' },
  'eval.weak_signal_capture_enabled': { label: '自动采集线上弱信号进评测箱' },
  'feature.support_chat.enabled': { label: '站内开发者实时聊天' },
  'feature.inbox.enabled': { label: '开发者信封收件箱' },
  'feature.lucky_wheel.enabled': { label: '新人幸运大转盘' },
  'lucky_wheel.only_new_users': { label: '大转盘仅限新注册用户参与' },
  'lucky_wheel.max_spins_per_ip_per_day': { label: '单 IP 每日最大抽奖次数', unit: '次/日', placeholder: '10' },
}

function sourceBadgeMeta(source: string): { label: string; variant: 'accent' | 'slate' | 'neutral' } {
  if (source === 'DB') return { label: '后台覆盖', variant: 'accent' }
  if (source === 'ENV') return { label: '环境变量', variant: 'slate' }
  return { label: '默认', variant: 'neutral' }
}

function ToggleSwitch({
  checked,
  label,
  disabled,
  onChange,
}: {
  checked: boolean
  label: string
  disabled?: boolean
  onChange: (next: boolean) => void
}) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      className={[
        'relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors duration-150 cursor-pointer',
        'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/35',
        'disabled:opacity-50 disabled:cursor-not-allowed',
        checked
          ? 'bg-[var(--accent-primary)] border-[var(--accent-primary)]'
          : 'bg-[var(--surface-subtle)] border-[var(--border-strong)]',
      ].join(' ')}
    >
      <span
        className={[
          'inline-block h-4 w-4 rounded-full bg-white shadow-sm transition-transform duration-150',
          checked ? 'translate-x-5' : 'translate-x-1',
        ].join(' ')}
      />
    </button>
  )
}

/**
 * 开发者后台 - 动态运行配置中心与 Redis 热切换面板。
 */
export function AdminRuntimeConfigSection() {
  const { notify } = useNotify()
  const fetchFeatures = useFeatureConfigStore((s) => s.fetchFeatures)

  const [overview, setOverview] = useState<AdminConfigOverview | null>(null)
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [reloading, setReloading] = useState(false)
  const [testingRedis, setTestingRedis] = useState(false)
  const [redisTestResult, setRedisTestResult] = useState<RedisTestResult | null>(null)

  /** 表单草稿：key -> string；敏感项（redis.password）默认保持空串表示「不修改现有密文」 */
  const [draft, setDraft] = useState<Record<string, string>>({})
  /** 显式清空敏感项标记（如主动清空已保存的 Redis 密码） */
  const [clearedSecrets, setClearedSecrets] = useState<Record<string, boolean>>({})

  const syncFormFromOverview = useCallback((data: AdminConfigOverview) => {
    setOverview(data)
    const nextDraft: Record<string, string> = {}
    for (const item of data.items) {
      nextDraft[item.configKey] = item.isSecret ? '' : item.value
    }
    setDraft(nextDraft)
    setClearedSecrets({})
  }, [])

  const loadOverview = useCallback(() => {
    setLoading(true)
    runtimeConfigApi
      .getOverview()
      .then((data) => {
        syncFormFromOverview(data)
      })
      .catch((error) => notifyAdminError(error, '运行配置加载失败', notify))
      .finally(() => setLoading(false))
  }, [notify, syncFormFromOverview])

  useEffect(() => {
    let active = true
    runtimeConfigApi
      .getOverview()
      .then((data) => {
        if (active) {
          syncFormFromOverview(data)
        }
      })
      .catch((error) => {
        if (active) {
          notifyAdminError(error, '运行配置加载失败', notify)
        }
      })
      .finally(() => {
        if (active) {
          setLoading(false)
        }
      })
    return () => {
      active = false
    }
  }, [notify, syncFormFromOverview])

  const itemsByKey = useMemo(() => {
    const map = new Map<string, RuntimeConfigItem>()
    for (const item of overview?.items ?? []) {
      map.set(item.configKey, item)
    }
    return map
  }, [overview])

  const dirtyEntries = useMemo<RuntimeConfigUpdateEntry[]>(() => {
    if (!overview) return []
    const entries: RuntimeConfigUpdateEntry[] = []
    for (const item of overview.items) {
      const key = item.configKey
      const currentVal = draft[key] ?? ''
      if (item.isSecret) {
        if (clearedSecrets[key]) {
          entries.push({ configKey: key, value: null, clearSecret: true })
        } else if (currentVal.trim() !== '') {
          entries.push({ configKey: key, value: currentVal, clearSecret: false })
        }
      } else if (currentVal !== item.value) {
        entries.push({ configKey: key, value: currentVal })
      }
    }
    return entries
  }, [overview, draft, clearedSecrets])

  const dirtyKeySet = useMemo(() => new Set(dirtyEntries.map((e) => e.configKey)), [dirtyEntries])

  const redisDirtyEntries = useMemo(
    () => dirtyEntries.filter((e) => e.configKey.startsWith('redis.')),
    [dirtyEntries]
  )

  const updateDraftValue = (key: string, value: string) => {
    setDraft((prev) => ({ ...prev, [key]: value }))
    if (clearedSecrets[key]) {
      setClearedSecrets((prev) => ({ ...prev, [key]: false }))
    }
  }

  const handleResetDraft = () => {
    if (!overview) return
    syncFormFromOverview(overview)
    setRedisTestResult(null)
    notify('已还原未保存的配置修改', 'info')
  }

  const handleSaveEntries = async (entriesToSave: RuntimeConfigUpdateEntry[]) => {
    if (entriesToSave.length === 0) {
      notify('当前没有需要保存的配置变更', 'info')
      return
    }
    setSaving(true)
    try {
      const updated = await runtimeConfigApi.updateConfigs(entriesToSave)
      syncFormFromOverview(updated)
      setRedisTestResult(null)

      const touchedRedis = entriesToSave.some((e) => e.configKey.startsWith('redis.'))
      const touchedFeatures = entriesToSave.some(
        (e) => e.configKey.startsWith('feature.') || e.configKey.startsWith('lucky_wheel.')
      )
      if (touchedFeatures) {
        void fetchFeatures(true)
      }

      if (touchedRedis && updated.redisStatus.lastError) {
        notify(`配置已保存，但 Redis 切换失败：${updated.redisStatus.lastError}`, 'warning')
      } else {
        notify(`已保存 ${entriesToSave.length} 项配置并热生效`, 'success')
      }
    } catch (error) {
      notifyAdminError(error, '保存运行配置失败', notify)
    } finally {
      setSaving(false)
    }
  }

  const handleReload = async () => {
    setReloading(true)
    try {
      const refreshed = await runtimeConfigApi.reloadConfigs()
      syncFormFromOverview(refreshed)
      setRedisTestResult(null)
      void fetchFeatures(true)
      notify('已从数据库重新加载全部运行配置', 'success')
    } catch (error) {
      notifyAdminError(error, '重新加载配置失败', notify)
    } finally {
      setReloading(false)
    }
  }

  const handleTestRedis = async () => {
    const host = (draft['redis.host'] ?? '').trim()
    const port = Number.parseInt(draft['redis.port'] ?? '6379', 10)
    const database = Number.parseInt(draft['redis.database'] ?? '0', 10)
    const timeoutMs = Number.parseInt(draft['redis.timeout_ms'] ?? '2000', 10)
    const typedPassword = draft['redis.password'] ?? ''
    const passwordCleared = Boolean(clearedSecrets['redis.password'])

    if (!host) {
      notify('请先填写 Redis 主机地址', 'warning')
      return
    }
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      notify('Redis 端口须为 1-65535 之间的整数', 'warning')
      return
    }

    setTestingRedis(true)
    setRedisTestResult(null)
    try {
      const result = await runtimeConfigApi.testRedis({
        host,
        port,
        password: typedPassword,
        useSavedPassword: !passwordCleared && typedPassword.length === 0,
        database: Number.isInteger(database) ? database : 0,
        timeoutMs: Number.isInteger(timeoutMs) ? timeoutMs : 2000,
      })
      setRedisTestResult(result)
      notify(
        result.success ? `Redis 连通性正常（${result.latencyMs} ms）` : result.message,
        result.success ? 'success' : 'error'
      )
    } catch (error) {
      notifyAdminError(error, 'Redis 连通性测试失败', notify)
    } finally {
      setTestingRedis(false)
    }
  }

  if (loading && !overview) {
    return (
      <Card>
        <p className="py-10 text-center text-sm text-[var(--text-muted)]">正在加载动态运行配置…</p>
      </Card>
    )
  }

  if (!overview) {
    return (
      <Card>
        <div className="py-10 text-center space-y-3">
          <p className="text-sm text-[var(--text-secondary)]">未能加载运行配置数据</p>
          <Button variant="secondary" size="sm" onClick={loadOverview}>
            重试加载
          </Button>
        </div>
      </Card>
    )
  }

  const redisStatus = overview.redisStatus
  const redisEnabled = (draft['redis.enabled'] ?? 'false') === 'true'
  const redisPasswordItem = itemsByKey.get('redis.password')
  const redisPasswordCleared = Boolean(clearedSecrets['redis.password'])

  return (
    <div className="space-y-6">
      {/* 顶部操作栏 */}
      <Card elevated className="flex flex-wrap items-center justify-between gap-4">
        <div className="space-y-1">
          <div className="flex items-center gap-2">
            <h2 className="text-base font-semibold text-[var(--text-primary)]">动态运行配置中心</h2>
            {dirtyEntries.length > 0 && (
              <Badge variant="amber" pill>
                {dirtyEntries.length} 项待保存
              </Badge>
            )}
          </div>
          <p className="text-xs text-[var(--text-secondary)]">
            所有参数写入 PostgreSQL 并立即推送到内存监听器，无需重启后端容器即可热生效。
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <Button
            variant="secondary"
            size="sm"
            loading={reloading}
            disabled={saving}
            onClick={() => void handleReload()}
          >
            从数据库重载
          </Button>
          {dirtyEntries.length > 0 && (
            <Button variant="ghost" size="sm" disabled={saving} onClick={handleResetDraft}>
              还原更改
            </Button>
          )}
          <Button
            variant="primary"
            size="sm"
            loading={saving}
            disabled={dirtyEntries.length === 0 || reloading}
            onClick={() => void handleSaveEntries(dirtyEntries)}
          >
            保存并热生效
          </Button>
        </div>
      </Card>

      {/* 一、Redis L2 缓存与热切换专属区块 */}
      <Card padding="none" className="overflow-hidden">
        <div className="px-5 py-4 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] flex flex-wrap items-center justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2.5">
              <h3 className="text-sm font-semibold text-[var(--text-primary)]">
                Redis L2 缓存与分布式锁（支持热切换）
              </h3>
              {redisStatus.active && redisStatus.mode === 'REDIS' ? (
                <Badge variant="sage" dot pill>
                  Redis L2 已连接
                </Badge>
              ) : (
                <Badge variant="amber" dot pill>
                  本地降级模式 (LOCAL_FALLBACK)
                </Badge>
              )}
            </div>
            <p className="text-xs text-[var(--text-secondary)]">
              {redisStatus.active
                ? `实时端点 ${redisStatus.host}:${redisStatus.port} · DB ${redisStatus.database}${
                    redisStatus.lastSwitchedAt ? ` · 最近切换 ${formatDate(redisStatus.lastSwitchedAt)}` : ''
                  }`
                : '当前零 Redis 依赖运行，使用本地 Caffeine 缓存、本地原子锁与有界内存队列。'}
            </p>
          </div>

          <div className="flex items-center gap-2.5">
            <span className="text-xs font-medium text-[var(--text-secondary)]">
              {redisEnabled ? '已开启' : '已关闭'}
            </span>
            <ToggleSwitch
              checked={redisEnabled}
              label="启用 Redis L2 缓存与分布式锁"
              disabled={saving}
              onChange={(next) => updateDraftValue('redis.enabled', String(next))}
            />
          </div>
        </div>

        {/* Redis 最近错误信息横幅 */}
        {redisStatus.lastError && (
          <div
            role="alert"
            className="mx-5 mt-4 rounded-lg border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] px-3.5 py-2.5 text-xs text-[var(--accent-danger)]"
          >
            <span className="font-semibold">最近一次 Redis 切换异常：</span>
            <span>{redisStatus.lastError}</span>
          </div>
        )}

        <div className="p-5 space-y-4">
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
            <label className="block space-y-1.5">
              <span className="text-xs font-medium text-[var(--text-primary)]">主机地址</span>
              <input
                type="text"
                aria-label="Redis 主机地址"
                value={draft['redis.host'] ?? ''}
                onChange={(e) => updateDraftValue('redis.host', e.target.value)}
                placeholder="127.0.0.1"
                className="w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm font-mono text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>

            <label className="block space-y-1.5">
              <span className="text-xs font-medium text-[var(--text-primary)]">端口</span>
              <input
                type="number"
                aria-label="Redis 端口"
                min={1}
                max={65535}
                value={draft['redis.port'] ?? '6379'}
                onChange={(e) => updateDraftValue('redis.port', e.target.value)}
                className="w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm font-mono text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>

            <label className="block space-y-1.5">
              <span className="text-xs font-medium text-[var(--text-primary)]">逻辑库编号 (DB)</span>
              <input
                type="number"
                aria-label="Redis 逻辑库编号"
                min={0}
                max={15}
                value={draft['redis.database'] ?? '0'}
                onChange={(e) => updateDraftValue('redis.database', e.target.value)}
                className="w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm font-mono text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>

            <label className="block space-y-1.5">
              <span className="text-xs font-medium text-[var(--text-primary)]">命令超时 (ms)</span>
              <input
                type="number"
                aria-label="Redis 命令超时"
                min={200}
                max={30000}
                value={draft['redis.timeout_ms'] ?? '2000'}
                onChange={(e) => updateDraftValue('redis.timeout_ms', e.target.value)}
                className="w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm font-mono text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between gap-2">
              <label htmlFor="redis-password-input" className="text-xs font-medium text-[var(--text-primary)]">
                认证密码（AES-256-GCM 密文存储）
              </label>
              {redisPasswordItem?.hasValue && (
                <button
                  type="button"
                  onClick={() => {
                    setClearedSecrets((prev) => ({ ...prev, 'redis.password': !prev['redis.password'] }))
                    setDraft((prev) => ({ ...prev, 'redis.password': '' }))
                  }}
                  className="text-xs text-[var(--text-secondary)] hover:text-[var(--accent-danger)] underline cursor-pointer"
                >
                  {redisPasswordCleared ? '取消清空密码' : '清空已存密码'}
                </button>
              )}
            </div>
            <input
              id="redis-password-input"
              type="password"
              autoComplete="new-password"
              value={draft['redis.password'] ?? ''}
              disabled={redisPasswordCleared}
              onChange={(e) => updateDraftValue('redis.password', e.target.value)}
              placeholder={
                redisPasswordCleared
                  ? '保存后将清空已保存的 Redis 密码'
                  : redisPasswordItem?.hasValue
                    ? `已保存密文（${redisPasswordItem.value}），留空则保持不变`
                    : '未设置密码（无密码认证请留空）'
              }
              className="w-full h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] disabled:opacity-60"
            />
          </div>

          {/* 实时 PING 测试结果反馈 */}
          {redisTestResult && (
            <div
              role="status"
              className={[
                'rounded-lg border px-3.5 py-2.5 text-xs flex items-center justify-between gap-2',
                redisTestResult.success
                  ? 'border-[var(--accent-sage-border)] bg-[var(--accent-sage-soft)] text-[var(--accent-sage)]'
                  : 'border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] text-[var(--accent-danger)]',
              ].join(' ')}
            >
              <span>{redisTestResult.message}</span>
              <span className="font-mono shrink-0">{redisTestResult.latencyMs} ms</span>
            </div>
          )}

          <div className="pt-2 flex flex-wrap items-center justify-between gap-3 border-t border-[var(--border-subtle)]">
            <p className="text-xs text-[var(--text-muted)]">
              建议先点击「测试连接」验证目标实例可 PING 通，再点击保存热切；连接失败时系统会自动安全回退至本地降级模式。
            </p>
            <div className="flex items-center gap-2">
              <Button
                variant="secondary"
                size="sm"
                loading={testingRedis}
                disabled={saving}
                onClick={() => void handleTestRedis()}
              >
                测试连接
              </Button>
              {redisDirtyEntries.length > 0 && (
                <Button
                  variant="primary"
                  size="sm"
                  loading={saving}
                  disabled={testingRedis}
                  onClick={() => void handleSaveEntries(redisDirtyEntries)}
                >
                  应用 Redis 热切换
                </Button>
              )}
            </div>
          </div>
        </div>
      </Card>

      {/* 二、四大分类动态运行配置 */}
      <div className="grid grid-cols-1 gap-5">
        {NON_REDIS_GROUPS.map((group) => {
          const groupItems = overview.items.filter((item) => group.categories.includes(item.category))
          if (groupItems.length === 0) return null

          return (
            <Card key={group.id} padding="none" className="overflow-hidden">
              <div className="px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
                <h3 className="text-sm font-semibold text-[var(--text-primary)]">{group.title}</h3>
                <p className="mt-0.5 text-xs text-[var(--text-secondary)]">{group.subtitle}</p>
              </div>

              <div className="divide-y divide-[var(--border-subtle)]">
                {groupItems.map((item) => {
                  const meta = KEY_LABELS[item.configKey]
                  const label = meta?.label ?? item.configKey
                  const value = draft[item.configKey] ?? ''
                  const isDirty = dirtyKeySet.has(item.configKey)
                  const badge = sourceBadgeMeta(item.source)

                  return (
                    <div
                      key={item.configKey}
                      className={[
                        'px-5 py-3.5 flex flex-col sm:flex-row sm:items-center sm:justify-between gap-3 transition-colors duration-100',
                        isDirty ? 'bg-[var(--accent-primary-soft)]/35' : '',
                      ].join(' ')}
                    >
                      <div className="space-y-1 min-w-0 flex-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="text-sm font-medium text-[var(--text-primary)]">{label}</span>
                          <span className="font-mono text-[11px] px-1.5 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-muted)]">
                            {item.configKey}
                          </span>
                          <Badge variant={badge.variant} size="sm">
                            {badge.label}
                          </Badge>
                          {isDirty && (
                            <Badge variant="amber" size="sm">
                              已修改
                            </Badge>
                          )}
                        </div>
                        <p className="text-xs text-[var(--text-secondary)]">{item.description}</p>
                      </div>

                      <div className="shrink-0 flex items-center gap-2 sm:min-w-[220px] sm:justify-end">
                        {item.valueType === 'BOOLEAN' ? (
                          <div className="flex items-center gap-2.5">
                            <span className="text-xs text-[var(--text-secondary)]">
                              {value === 'true' ? '已开启' : '已关闭'}
                            </span>
                            <ToggleSwitch
                              checked={value === 'true'}
                              label={label}
                              disabled={saving}
                              onChange={(next) => updateDraftValue(item.configKey, String(next))}
                            />
                          </div>
                        ) : item.valueType === 'INT' || item.valueType === 'LONG' || item.valueType === 'DOUBLE' ? (
                          <div className="flex items-center gap-1.5">
                            <input
                              type="number"
                              aria-label={label}
                              step={meta?.step ?? (item.valueType === 'DOUBLE' ? '0.1' : '1')}
                              value={value}
                              placeholder={meta?.placeholder ?? item.defaultValue}
                              onChange={(e) => updateDraftValue(item.configKey, e.target.value)}
                              className="w-28 h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm font-mono text-right text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                            />
                            {meta?.unit && (
                              <span className="text-xs text-[var(--text-muted)] w-10">{meta.unit}</span>
                            )}
                          </div>
                        ) : (
                          <input
                            type="text"
                            aria-label={label}
                            value={value}
                            placeholder={meta?.placeholder ?? item.defaultValue}
                            onChange={(e) => updateDraftValue(item.configKey, e.target.value)}
                            className="w-full sm:w-64 h-9 rounded-lg border border-[var(--border-default)] bg-[var(--surface-canvas)] px-3 text-sm font-mono text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                          />
                        )}
                      </div>
                    </div>
                  )
                })}
              </div>
            </Card>
          )
        })}
      </div>

      {/* 三、只读核心安全说明（.env 锁定项） */}
      <Card padding="none" className="overflow-hidden">
        <div className="px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] flex items-center justify-between gap-2">
          <div>
            <h3 className="text-sm font-semibold text-[var(--text-primary)]">
              核心引导与加密密钥（仅限 .env 只读）
            </h3>
            <p className="mt-0.5 text-xs text-[var(--text-secondary)]">
              以下核心凭据受后端硬编码安全黑名单保护，严禁落库或通过管理接口读取与修改，须在服务器环境变量或 .env 文件中维护。
            </p>
          </div>
          <Badge variant="neutral" size="sm">
            只读保护
          </Badge>
        </div>

        <div className="divide-y divide-[var(--border-subtle)]">
          {overview.envSecurity.map((envItem) => (
            <div
              key={envItem.key}
              className="px-5 py-3 flex flex-col sm:flex-row sm:items-center sm:justify-between gap-2"
            >
              <div className="space-y-0.5">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="text-sm font-medium text-[var(--text-primary)]">{envItem.label}</span>
                  <span className="font-mono text-[11px] px-1.5 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-muted)]">
                    {envItem.key}
                  </span>
                </div>
                <p className="text-xs text-[var(--text-secondary)]">{envItem.reason}</p>
              </div>
              <Badge variant={envItem.configured ? 'sage' : 'amber'} dot className="self-start sm:self-center">
                {envItem.configured ? '已通过环境变量配置' : '未检测到环境变量'}
              </Badge>
            </div>
          ))}
        </div>
      </Card>
    </div>
  )
}
