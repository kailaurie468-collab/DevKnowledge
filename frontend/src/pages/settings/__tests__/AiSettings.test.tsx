import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { AiSettings } from '@/pages/settings/AiSettings'
import { settingsApi } from '@/api/settings'
import { emitAiConfigsChanged } from '@/utils/aiConfigEvents'

const notifyMock = vi.fn()

vi.mock('@/stores/notify', () => ({
  useNotify: () => ({ notify: (...args: unknown[]) => notifyMock(...args) }),
}))

describe('AiSettings 多模型 ID 与连接测试 KV Cache 探测提示', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    notifyMock.mockReset()
    vi.spyOn(settingsApi, 'getProviders').mockResolvedValue([
      {
        name: 'openai',
        defaultBaseUrl: 'https://api.openai.com/v1',
        models: ['gpt-4o', 'gpt-4o-mini'],
      },
    ])
    vi.spyOn(settingsApi, 'getTokenUsage').mockResolvedValue([])
  })

  it('支持向同一 AI 配置批量添加多个模型 ID 保存，并在测试连接缺失缓存字段时展示风险提示', async () => {
    vi.spyOn(settingsApi, 'getAllConfigs').mockResolvedValue([
      {
        id: 'cfg-1',
        name: '本地网关',
        provider: 'openai',
        apiKeyMasked: 'sk-***111',
        baseUrl: 'http://127.0.0.1:8083/v1',
        model: 'gemini-4-neon-thinking',
        models: ['gemini-4-neon-thinking'],
        maxTokens: 10000,
        isActive: true,
      },
    ])
    const updateSpy = vi.spyOn(settingsApi, 'updateAiConfig').mockResolvedValue({
      id: 'cfg-1',
      name: '本地网关',
      provider: 'openai',
      apiKeyMasked: 'sk-***111',
      baseUrl: 'http://127.0.0.1:8083/v1',
      model: 'gemini-4-neon-thinking',
      models: ['gemini-4-neon-thinking', 'deepseek-v4-flash', 'claude-sonnet-4-6'],
      maxTokens: 10000,
      isActive: true,
    })
    const testSpy = vi.spyOn(settingsApi, 'testAiConfig').mockResolvedValue({
      success: true,
      message: '连接成功！模型 gemini-4-neon-thinking 响应正常',
      usageReported: true,
      kvCacheFieldSupported: false,
      kvCacheFieldName: null,
      kvCacheHint:
        '未在响应 usage 中检测到缓存统计字段（如 cached_tokens / prompt_cache_hit_tokens）。该服务商或中转代理可能不支持 Prefix KV Cache 或未透传缓存字段，后续会话 KV 缓存命中率可能始终为 0%。',
    })

    render(<AiSettings />)

    await waitFor(() => {
      expect(screen.getByText('1 个模型')).toBeInTheDocument()
    })
    // 已移除「快捷添加」行
    expect(screen.queryByText('快捷添加：')).not.toBeInTheDocument()

    // 1. 测试当前已保存配置 -> 展示未检测到 KV Cache 统计字段的提示
    fireEvent.click(screen.getByRole('button', { name: /测试连接/ }))
    await waitFor(() => {
      expect(testSpy).toHaveBeenCalledWith({
        configId: 'cfg-1',
        model: 'gemini-4-neon-thinking',
      })
      expect(screen.getByTestId('kv-cache-probe-hint')).toHaveTextContent('KV Cache 统计字段未检测到')
      expect(screen.getByTestId('kv-cache-probe-hint')).toHaveTextContent('始终为 0%')
    })

    // 2. 修改已添加的默认模型 ID（同步更新默认选中值）
    fireEvent.click(screen.getByRole('button', { name: '修改模型 gemini-4-neon-thinking' }))
    const editInput = screen.getByRole('textbox', { name: '编辑模型 ID gemini-4-neon-thinking' })
    fireEvent.change(editInput, { target: { value: 'gemini-4-neon-pro' } })
    fireEvent.click(screen.getByRole('button', { name: '确认修改模型' }))
    expect(screen.getByText('gemini-4-neon-pro')).toBeInTheDocument()

    // 3. 通过逗号批量添加多个模型 ID 并保存
    const input = screen.getByPlaceholderText(/输入模型 ID/)
    fireEvent.change(input, { target: { value: 'deepseek-v4-flash, claude-sonnet-4-6' } })
    fireEvent.click(screen.getByRole('button', { name: '添加' }))

    expect(screen.getByText('3 个模型')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: '保存' }))

    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          configId: 'cfg-1',
          model: 'gemini-4-neon-pro',
          models: ['gemini-4-neon-pro', 'deepseek-v4-flash', 'claude-sonnet-4-6'],
        })
      )
    })
  })

  it('平台托管赠送配置展示剩余额度进度条、锁定 API Key 与 Base URL，仅允许切换授权模型', async () => {
    vi.spyOn(settingsApi, 'getAllConfigs').mockResolvedValue([
      {
        id: 'cfg-managed',
        name: '幸运转盘 · 1M 进阶额度',
        provider: 'deepseek',
        apiKeyMasked: '平台托管额度 · 无需填写',
        baseUrl: '平台安全托管',
        model: 'deepseek-chat',
        models: ['deepseek-chat', 'deepseek-reasoner'],
        maxTokens: 8192,
        isActive: true,
        sourceType: 'MANAGED_GRANT',
        grantId: 'grant-99',
        grantTotalTokens: 1_000_000,
        grantUsedTokens: 200_000,
        grantRemainingTokens: 800_000,
        grantStatus: 'ACTIVE',
      },
    ])

    render(<AiSettings />)

    const banner = await screen.findByTestId('managed-grant-banner')
    expect(banner).toHaveTextContent('剩余 800K Tokens')
    expect(banner).toHaveTextContent('生效中')
    expect(screen.getByLabelText('托管 API Key 状态')).toBeDisabled()
    expect(screen.queryByPlaceholderText(/输入模型 ID/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /修改模型/ })).not.toBeInTheDocument()
    // 仅剩 1 条生效中托管配置时禁用删除按钮并附 tooltip 说明
    const delBtn = screen.getByRole('button', { name: '删除配置 幸运转盘 · 1M 进阶额度' })
    expect(delBtn).toBeDisabled()
    expect(delBtn).toHaveAttribute('title', expect.stringContaining('至少保留一条可用'))
  })

  it('F4+F6: 监听 ai-configs-changed 自动刷新，仅剩 1 条已用尽托管配置允许删除并在清空后重置表单，maxTokens <= 0 校验拦截', async () => {
    const getAllSpy = vi
      .spyOn(settingsApi, 'getAllConfigs')
      .mockResolvedValueOnce([
        {
          id: 'cfg-exhausted',
          name: '已耗尽赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管额度 · 无需填写',
          baseUrl: '平台安全托管',
          model: 'deepseek-chat',
          models: ['deepseek-chat'],
          maxTokens: 4096,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantId: 'grant-old',
          grantTotalTokens: 100_000,
          grantUsedTokens: 100_000,
          grantRemainingTokens: 0,
          grantStatus: 'EXHAUSTED',
        },
      ])
      .mockResolvedValueOnce([])
      .mockResolvedValueOnce([
        {
          id: 'cfg-claimed',
          name: '新领取 1M 额度',
          provider: 'deepseek',
          apiKeyMasked: '平台托管额度 · 无需填写',
          baseUrl: '平台安全托管',
          model: 'deepseek-chat',
          models: ['deepseek-chat'],
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantId: 'grant-new',
          grantTotalTokens: 1_000_000,
          grantUsedTokens: 0,
          grantRemainingTokens: 1_000_000,
          grantStatus: 'ACTIVE',
        },
      ])
    const updateSpy = vi.spyOn(settingsApi, 'updateAiConfig')
    const deleteSpy = vi.spyOn(settingsApi, 'deleteConfig').mockResolvedValue(undefined)

    render(<AiSettings />)

    const delBtn = await screen.findByRole('button', { name: '删除配置 已耗尽赠额' })

    // 1. maxTokens <= 0 校验拦截
    const maxTokensInput = screen.getByDisplayValue('4096')
    fireEvent.change(maxTokensInput, { target: { value: '0' } })
    fireEvent.click(screen.getByRole('button', { name: '保存' }))
    expect(updateSpy).not.toHaveBeenCalled()
    expect(notifyMock).toHaveBeenCalledWith(expect.stringContaining('最大 Token 数'), 'warning')

    // 2. 已耗尽的最后一条托管配置允许删除，删除后列表为空时完整重置表单字段
    expect(delBtn).not.toBeDisabled()
    fireEvent.click(delBtn)
    fireEvent.click(await screen.findByRole('button', { name: '确认删除' }))

    await waitFor(() => expect(deleteSpy).toHaveBeenCalledWith('cfg-exhausted'))
    await waitFor(() => expect(screen.getByText('新建配置')).toBeInTheDocument())
    expect(screen.getByPlaceholderText(/例如：Claude 主力/)).toHaveValue('')
    expect(screen.getByDisplayValue('10000')).toBeInTheDocument()

    // 3. 收到跨组件 ai-configs-changed 事件后自动重拉配置列表
    emitAiConfigsChanged()
    expect(
      await screen.findByRole('button', { name: '删除配置 新领取 1M 额度' })
    ).toBeInTheDocument()
    expect(getAllSpy).toHaveBeenCalledTimes(3)
  })

  it('P1 回归：正在新建或编辑未保存表单时收到 ai-configs-changed 仅刷新列表余额，绝不覆盖用户输入', async () => {
    const getAllSpy = vi
      .spyOn(settingsApi, 'getAllConfigs')
      .mockResolvedValueOnce([
        {
          id: 'cfg-grant-1',
          name: '官方赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管额度 · 无需填写',
          baseUrl: '平台安全托管',
          model: 'deepseek-chat',
          models: ['deepseek-chat'],
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantId: 'grant-1',
          grantTotalTokens: 1_000_000,
          grantUsedTokens: 100_000,
          grantRemainingTokens: 900_000,
          grantStatus: 'ACTIVE',
        },
      ])
      .mockResolvedValueOnce([
        {
          id: 'cfg-grant-1',
          name: '官方赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管额度 · 无需填写',
          baseUrl: '平台安全托管',
          model: 'deepseek-chat',
          models: ['deepseek-chat'],
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantId: 'grant-1',
          grantTotalTokens: 1_000_000,
          grantUsedTokens: 250_000,
          grantRemainingTokens: 750_000,
          grantStatus: 'ACTIVE',
        },
      ])
      .mockResolvedValueOnce([
        {
          id: 'cfg-grant-1',
          name: '官方赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管额度 · 无需填写',
          baseUrl: '平台安全托管',
          model: 'deepseek-chat',
          models: ['deepseek-chat'],
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantId: 'grant-1',
          grantTotalTokens: 1_000_000,
          grantUsedTokens: 300_000,
          grantRemainingTokens: 700_000,
          grantStatus: 'ACTIVE',
        },
      ])

    render(<AiSettings />)

    await screen.findByTestId('managed-grant-banner')

    // 1. 点击「添加新配置」并输入草稿 -> 后台流结束触发 ai-configs-changed 必须刷新列表余额但保留新建表单
    fireEvent.click(screen.getByRole('button', { name: /添加新配置/ }))
    const nameInput = screen.getByPlaceholderText(/例如：Claude 主力/)
    const keyInput = screen.getByPlaceholderText('输入 API Key')
    fireEvent.change(nameInput, { target: { value: '我的自定义 Claude' } })
    fireEvent.change(keyInput, { target: { value: 'sk-user-typing-secret' } })

    emitAiConfigsChanged()
    await waitFor(() => expect(getAllSpy).toHaveBeenCalledTimes(2))
    expect(await screen.findByText(/官方赠送 · 余 750K/)).toBeInTheDocument()
    expect(screen.getByText('新建配置')).toBeInTheDocument()
    expect(nameInput).toHaveValue('我的自定义 Claude')
    expect(keyInput).toHaveValue('sk-user-typing-secret')

    // 2. 返回编辑已有配置并修改名称（未保存）-> 再次收到 ai-configs-changed 也不覆盖已编辑名称
    fireEvent.click(screen.getByRole('button', { name: /返回详情/ }))
    const editNameInput = screen.getByPlaceholderText(/例如：Claude 主力/)
    fireEvent.change(editNameInput, { target: { value: '改名中的赠额' } })

    emitAiConfigsChanged()
    await waitFor(() => expect(getAllSpy).toHaveBeenCalledTimes(3))
    expect(await screen.findByText(/官方赠送 · 余 700K/)).toBeInTheDocument()
    expect(editNameInput).toHaveValue('改名中的赠额')
  })
})
