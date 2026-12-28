import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { AiSettings } from '@/pages/settings/AiSettings'
import { settingsApi } from '@/api/settings'

vi.mock('@/stores/notify', () => ({
  useNotify: () => ({ notify: vi.fn() }),
}))

describe('AiSettings 多模型 ID 与连接测试 KV Cache 探测提示', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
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
})
