import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { AdminRuntimeConfigSection } from '../AdminRuntimeConfigSection'
import * as runtimeConfigModule from '@/api/runtimeConfig'
import { runtimeConfigApi, type AdminConfigOverview } from '@/api/runtimeConfig'
import {
  resetFeatureConfigStoreForTest,
  useFeatureConfigStore,
} from '@/stores/featureConfigStore'
import { NotifyProvider } from '@/stores/notify'

function buildMockOverview(overrides?: Partial<AdminConfigOverview>): AdminConfigOverview {
  const items: AdminConfigOverview['items'] = [
    {
      configKey: 'redis.enabled',
      category: 'redis',
      valueType: 'BOOLEAN',
      value: 'false',
      isSecret: false,
      hasValue: true,
      description: '是否启用 Redis L2 缓存与分布式锁（支持后台热切换）',
      defaultValue: 'false',
      source: 'DEFAULT',
    },
    {
      configKey: 'redis.host',
      category: 'redis',
      valueType: 'STRING',
      value: '127.0.0.1',
      isSecret: false,
      hasValue: true,
      description: 'Redis 服务主机地址',
      defaultValue: '127.0.0.1',
      source: 'DEFAULT',
    },
    {
      configKey: 'redis.port',
      category: 'redis',
      valueType: 'INT',
      value: '6379',
      isSecret: false,
      hasValue: true,
      description: 'Redis 服务端口',
      defaultValue: '6379',
      source: 'DEFAULT',
    },
    {
      configKey: 'redis.password',
      category: 'redis',
      valueType: 'STRING',
      value: 's3cr****2026',
      isSecret: true,
      hasValue: true,
      description: 'Redis 认证密码（AES-256-GCM 密文存储）',
      defaultValue: '',
      source: 'DB',
    },
    {
      configKey: 'redis.database',
      category: 'redis',
      valueType: 'INT',
      value: '0',
      isSecret: false,
      hasValue: true,
      description: 'Redis 逻辑库编号',
      defaultValue: '0',
      source: 'DEFAULT',
    },
    {
      configKey: 'redis.timeout_ms',
      category: 'redis',
      valueType: 'INT',
      value: '2000',
      isSecret: false,
      hasValue: true,
      description: 'Redis 命令超时时间（毫秒）',
      defaultValue: '2000',
      source: 'DEFAULT',
    },
    {
      configKey: 'security.outbound_allow_fake_ip',
      category: 'security',
      valueType: 'BOOLEAN',
      value: 'false',
      isSecret: false,
      hasValue: true,
      description: '出站 URL 校验是否放行本地代理 Fake-IP 网段（198.18.0.0/15）',
      defaultValue: 'false',
      source: 'DEFAULT',
    },
    {
      configKey: 'ai.stream_idle_timeout_seconds',
      category: 'ai',
      valueType: 'INT',
      value: '45',
      isSecret: false,
      hasValue: true,
      description: 'AI 流式输出空闲超时时间（秒）',
      defaultValue: '45',
      source: 'DEFAULT',
    },
    {
      configKey: 'observability.trace_retention_days',
      category: 'observability',
      valueType: 'INT',
      value: '14',
      isSecret: false,
      hasValue: true,
      description: '请求链路追踪保留天数',
      defaultValue: '14',
      source: 'DEFAULT',
    },
    {
      configKey: 'feature.support_chat.enabled',
      category: 'feature',
      valueType: 'BOOLEAN',
      value: 'true',
      isSecret: false,
      hasValue: true,
      description: '是否开启站内开发者实时聊天入口',
      defaultValue: 'true',
      source: 'DEFAULT',
    },
  ]

  return {
    items,
    grouped: {
      redis: items.filter((i) => i.category === 'redis'),
      security: items.filter((i) => i.category === 'security'),
      ai: items.filter((i) => i.category === 'ai'),
      observability: items.filter((i) => i.category === 'observability'),
      feature: items.filter((i) => i.category === 'feature'),
    },
    redisStatus: {
      active: false,
      mode: 'LOCAL_FALLBACK',
      host: '127.0.0.1',
      port: 6379,
      database: 0,
      lastSwitchedAt: null,
      lastError: null,
    },
    envSecurity: [
      {
        key: 'DB_URL / DB_PASSWORD',
        label: 'PostgreSQL 数据源凭据',
        configured: true,
        reason: '应用启动引导与 Flyway 持久化底座，仅支持通过 .env 注入',
      },
      {
        key: 'JWT_SECRET',
        label: 'JWT 会话签名密钥',
        configured: true,
        reason: '签发与校验全站用户登录凭证，严格锁定在服务器环境变量',
      },
      {
        key: 'AES_MASTER_KEY',
        label: 'AES-256-GCM 主加密密钥',
        configured: true,
        reason: '严禁写入数据库或通过后台接口暴露',
      },
    ],
    ...overrides,
  }
}

describe('AdminRuntimeConfigSection 动态运行配置中心与 Redis 热切换', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    resetFeatureConfigStoreForTest()
  })

  it('渲染 Redis 实时状态、四大分类配置、脱敏密码占位与 .env 只读安全说明', async () => {
    vi.spyOn(runtimeConfigApi, 'getOverview').mockResolvedValue(buildMockOverview())

    render(
      <NotifyProvider>
        <AdminRuntimeConfigSection />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByText('动态运行配置中心')).toBeInTheDocument()
    })

    expect(screen.getByText('本地降级模式 (LOCAL_FALLBACK)')).toBeInTheDocument()
    expect(screen.getByText('安全与网络')).toBeInTheDocument()
    expect(screen.getByText('AI 与检索')).toBeInTheDocument()
    expect(screen.getByText('观测与评测')).toBeInTheDocument()
    expect(screen.getByText('站内功能开关')).toBeInTheDocument()

    // 密码框值为空且 placeholder 展示脱敏掩码
    const pwdInput = screen.getByLabelText('认证密码（AES-256-GCM 密文存储）') as HTMLInputElement
    expect(pwdInput.value).toBe('')
    expect(pwdInput.placeholder).toContain('s3cr****2026')

    // .env 只读安全说明
    expect(screen.getByText('核心引导与加密密钥（仅限 .env 只读）')).toBeInTheDocument()
    expect(screen.getByText('DB_URL / DB_PASSWORD')).toBeInTheDocument()
    expect(screen.getByText('JWT_SECRET')).toBeInTheDocument()
    expect(screen.getByText('AES_MASTER_KEY')).toBeInTheDocument()
  })

  it('点击「测试连接」调用 /admin/configs/redis/test 并展示 PING 延迟结果', async () => {
    vi.spyOn(runtimeConfigApi, 'getOverview').mockResolvedValue(buildMockOverview())
    const testSpy = vi.spyOn(runtimeConfigApi, 'testRedis').mockResolvedValue({
      success: true,
      latencyMs: 4,
      message: '连接成功（PONG）',
    })

    render(
      <NotifyProvider>
        <AdminRuntimeConfigSection />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByRole('button', { name: '测试连接' })).toBeInTheDocument()
    })

    fireEvent.click(screen.getByRole('button', { name: '测试连接' }))

    await waitFor(() => {
      expect(testSpy).toHaveBeenCalledWith({
        host: '127.0.0.1',
        port: 6379,
        password: '',
        useSavedPassword: true,
        database: 0,
        timeoutMs: 2000,
      })
    })
    expect(await screen.findByText('连接成功（PONG）')).toBeInTheDocument()
    expect(screen.getByText('4 ms')).toBeInTheDocument()
  })

  it('修改 Redis 与功能开关后点击「保存并热生效」，提交差异项、更新 Redis 状态并刷新 featureConfigStore', async () => {
    const initial = buildMockOverview()
    vi.spyOn(runtimeConfigApi, 'getOverview').mockResolvedValue(initial)

    const updatedItems = initial.items.map((item) => {
      if (item.configKey === 'redis.enabled') return { ...item, value: 'true', source: 'DB' }
      if (item.configKey === 'feature.support_chat.enabled') return { ...item, value: 'false', source: 'DB' }
      return item
    })
    const updateSpy = vi.spyOn(runtimeConfigApi, 'updateConfigs').mockResolvedValue(
      buildMockOverview({
        items: updatedItems,
        redisStatus: {
          active: true,
          mode: 'REDIS',
          host: '127.0.0.1',
          port: 6379,
          database: 0,
          lastSwitchedAt: '2026-12-29T07:30:00Z',
          lastError: null,
        },
      })
    )
    const fetchFeaturesSpy = vi
      .spyOn(useFeatureConfigStore.getState(), 'fetchFeatures')
      .mockResolvedValue()

    render(
      <NotifyProvider>
        <AdminRuntimeConfigSection />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByRole('switch', { name: '启用 Redis L2 缓存与分布式锁' })).toBeInTheDocument()
    })

    fireEvent.click(screen.getByRole('switch', { name: '启用 Redis L2 缓存与分布式锁' }))
    fireEvent.click(screen.getByRole('switch', { name: '站内开发者实时聊天' }))

    fireEvent.click(screen.getByRole('button', { name: '保存并热生效' }))

    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith([
        { configKey: 'redis.enabled', value: 'true' },
        { configKey: 'feature.support_chat.enabled', value: 'false' },
      ])
    })

    await waitFor(() => {
      expect(screen.getByText('Redis L2 已连接')).toBeInTheDocument()
    })
    expect(fetchFeaturesSpy).toHaveBeenCalledWith(true)
  })

  it('featureConfigStore.fetchFeatures 具备单飞并发去重保护并正确更新开关状态', async () => {
    let resolveRequest!: (value: runtimeConfigModule.PublicFeatureFlags) => void
    const getFeaturesSpy = vi.spyOn(runtimeConfigModule, 'getPublicFeatures').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveRequest = resolve
        })
    )

    const p1 = useFeatureConfigStore.getState().fetchFeatures()
    const p2 = useFeatureConfigStore.getState().fetchFeatures()
    expect(getFeaturesSpy).toHaveBeenCalledTimes(1)

    resolveRequest({
      supportChatEnabled: false,
      inboxEnabled: true,
      luckyWheelEnabled: false,
      luckyWheelOnlyNewUsers: true,
    })

    await Promise.all([p1, p2])
    const state = useFeatureConfigStore.getState()
    expect(state.loaded).toBe(true)
    expect(state.supportChatEnabled).toBe(false)
    expect(state.inboxEnabled).toBe(true)
    expect(state.luckyWheelEnabled).toBe(false)
    expect(state.luckyWheelOnlyNewUsers).toBe(true)

    // 已加载后不传 force 不重复发起网络请求
    await useFeatureConfigStore.getState().fetchFeatures()
    expect(getFeaturesSpy).toHaveBeenCalledTimes(1)
  })
})
