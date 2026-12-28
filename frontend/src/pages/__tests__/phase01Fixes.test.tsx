import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { buildReasoningSteps, extractRouteClarifyOptions } from '@/pages/DemoPage'
import { resolvePostLoginRedirect } from '@/pages/LoginPage'
import { isTourTargetVisible } from '@/components/tour/GuidedTour'
import { KnowledgePage } from '@/pages/KnowledgePage'
import { WikiPage } from '@/pages/WikiPage'
import { EmbeddingSettings } from '@/pages/settings/EmbeddingSettings'
import { AdminOverviewSection } from '@/components/admin/AdminOverviewSection'
import { WikiUpload } from '@/components/wiki/WikiUpload'
import { knowledgeApi } from '@/api/knowledge'
import { wikiApi } from '@/api/wiki'
import { embeddingApi } from '@/api/embedding'
import { kbApi } from '@/api/kb'
import { adminApi } from '@/api/admin'
import { NotifyProvider } from '@/stores/notify'
import { useAuthStore } from '@/stores/authStore'

describe('Phase 0 & Phase 1 前端核心修复回归测试', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    localStorage.clear()
    sessionStorage.clear()
    useAuthStore.setState({ user: null, isAuthenticated: false, isLoading: false })
  })

  it('buildReasoningSteps 合并同轮相邻流式 thought 增量，且按序配对多个 tool_call 与 tool_result', () => {
    const steps = buildReasoningSteps([
      { event: 'thought', data: '先分析' },
      { event: 'thought', data: '用户的 React ' },
      { event: 'thought', data: 'Hook 需求' },
      { event: 'tool_call', data: 'search_kb:{"query":"useEffect"}' },
      { event: 'tool_call', data: 'search_wiki:{"entity":"React 19"}' },
      { event: 'tool_result', data: 'KB 命中结果 #1' },
      { event: 'tool_result', data: 'Wiki 命中结果 #2' },
      { event: 'thought', data: '第二轮汇总' },
      { event: 'thought', data: '生成代码' },
    ])

    // 第 1 轮 3 条 thought 合并为 1 步 + 2 条 tool_call（各自配对对应 tool_result）+ 第 2 轮 2 条 thought 合并为 1 步 = 共 4 步
    expect(steps).toHaveLength(4)
    expect(steps[0]).toMatchObject({
      type: 'thought',
      detail: '先分析用户的 React Hook 需求',
    })
    expect(steps[1]).toMatchObject({
      type: 'tool_call',
      title: '调用工具 · search_kb',
      toolResult: 'KB 命中结果 #1',
    })
    expect(steps[2]).toMatchObject({
      type: 'tool_call',
      title: '调用工具 · search_wiki',
      toolResult: 'Wiki 命中结果 #2',
    })
    expect(steps[3]).toMatchObject({
      type: 'thought',
      detail: '第二轮汇总生成代码',
    })
  })

  it('extractRouteClarifyOptions 从 route 事件提取去重后的快捷追问建议', () => {
    const opts = extractRouteClarifyOptions([
      {
        event: 'route',
        data: JSON.stringify({
          target: 'clarify_or_refuse',
          clarifyOptions: [' 补充框架与版本号 ', '提供报错堆栈', '补充框架与版本号', ''],
        }),
      },
    ])
    expect(opts).toEqual(['补充框架与版本号', '提供报错堆栈'])
  })

  it('resolvePostLoginRedirect 支持站内回跳并拦截开放重定向', () => {
    expect(resolvePostLoginRedirect('/wiki?path=hooks.md', null)).toBe('/wiki?path=hooks.md')
    expect(
      resolvePostLoginRedirect({ pathname: '/demos', search: '?demoId=123' }, null)
    ).toBe('/demos?demoId=123')
    expect(resolvePostLoginRedirect(undefined, '/kb?kbId=kb-9')).toBe('/kb?kbId=kb-9')

    // 开放重定向与登录页自环一律回退至 /workspace
    expect(resolvePostLoginRedirect('//evil.example.com', null)).toBe('/workspace')
    expect(resolvePostLoginRedirect('https://evil.example.com', null)).toBe('/workspace')
    expect(resolvePostLoginRedirect('/\\evil.example.com', null)).toBe('/workspace')
    expect(resolvePostLoginRedirect('/login?redirect=/kb', null)).toBe('/workspace')
  })

  it('isTourTargetVisible 过滤 display:none 或零尺寸的隐藏节点', () => {
    const hiddenEl = document.createElement('div')
    hiddenEl.style.display = 'none'
    document.body.appendChild(hiddenEl)
    expect(isTourTargetVisible(hiddenEl)).toBe(false)

    const visibleEl = document.createElement('div')
    vi.spyOn(visibleEl, 'getBoundingClientRect').mockReturnValue({
      width: 240,
      height: 600,
      top: 0,
      left: 0,
      right: 240,
      bottom: 600,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    })
    document.body.appendChild(visibleEl)
    expect(isTourTargetVisible(visibleEl)).toBe(true)

    hiddenEl.remove()
    visibleEl.remove()
  })

  it('KnowledgePage 读取 URL ?q=... 自动回填搜索框并触发本地与 Web 检索', async () => {
    vi.spyOn(knowledgeApi, 'getFrameworks').mockResolvedValue([])
    const searchLinksSpy = vi.spyOn(knowledgeApi, 'searchLinks').mockResolvedValue([])
    const webSearchSpy = vi.spyOn(knowledgeApi, 'webSearch').mockResolvedValue([])

    render(
      <MemoryRouter initialEntries={['/knowledge?q=React%20useEffect']}>
        <KnowledgePage />
      </MemoryRouter>
    )

    await waitFor(() => {
      expect(searchLinksSpy).toHaveBeenCalledWith('React useEffect')
      expect(webSearchSpy).toHaveBeenCalledWith('React useEffect', 8)
    })
    const input = screen.getByPlaceholderText(/搜索文档或技术主题/) as HTMLInputElement
    expect(input.value).toBe('React useEffect')
  })

  it('WikiPage 未登录访问时展示温和登录引导卡且不裸发 401 鉴权请求', () => {
    const getPagesSpy = vi.spyOn(wikiApi, 'getPages')
    const getGraphSpy = vi.spyOn(wikiApi, 'getGraph')
    const getFailedSpy = vi.spyOn(wikiApi, 'getFailedDocuments')

    render(
      <NotifyProvider>
        <MemoryRouter initialEntries={['/wiki']}>
          <WikiPage />
        </MemoryRouter>
      </NotifyProvider>
    )

    expect(screen.getByText('前往登录')).toBeInTheDocument()
    expect(getPagesSpy).not.toHaveBeenCalled()
    expect(getGraphSpy).not.toHaveBeenCalled()
    expect(getFailedSpy).not.toHaveBeenCalled()
  })

  it('WikiUpload 展示 KB 派生视图引导卡片并提供直达 /kb 链接', () => {
    const { container } = render(
      <MemoryRouter>
        <WikiUpload />
      </MemoryRouter>
    )

    expect(
      screen.getByText(/Wiki 已升级为知识库派生视图，请先在知识库上传文档后显式触发编译/)
    ).toBeInTheDocument()
    const kbLink = screen.getByRole('link', { name: /前往知识库/ })
    expect(kbLink).toHaveAttribute('href', '/kb')
    expect(container.querySelectorAll('input[type="file"]')).toHaveLength(0)
  })

  it('EmbeddingSettings 支持编辑已有配置、仅展示匹配模型的关联知识库，且未保存或非默认时禁用测试连接', async () => {
    vi.spyOn(embeddingApi, 'getAllConfigs').mockResolvedValue([
      {
        id: 'emb-1',
        name: 'OpenAI Small',
        baseUrl: 'https://api.openai.com/v1',
        modelName: 'text-embedding-3-small',
        apiKeyMasked: 'sk-****1111',
        isActive: true,
      },
      {
        id: 'emb-2',
        name: 'BGE M3',
        baseUrl: 'https://api.siliconflow.cn/v1',
        modelName: 'BAAI/bge-m3',
        apiKeyMasked: 'sk-****2222',
        isActive: false,
      },
    ])
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([
      {
        id: 'kb-a',
        name: 'React 知识库',
        embeddingModel: 'text-embedding-3-small',
        createdAt: '2026-12-26T00:00:00Z',
        updatedAt: '2026-12-26T00:00:00Z',
      },
      {
        id: 'kb-b',
        name: 'BGE 知识库',
        embeddingModel: 'BAAI/bge-m3',
        createdAt: '2026-12-26T00:00:00Z',
        updatedAt: '2026-12-26T00:00:00Z',
      },
    ])
    vi.spyOn(embeddingApi, 'getTokenUsage').mockResolvedValue([])

    render(
      <NotifyProvider>
        <EmbeddingSettings />
      </NotifyProvider>
    )

    // 默认选中激活的 emb-1：仅展示匹配 text-embedding-3-small 的「React 知识库」，不展示「BGE 知识库」
    await waitFor(() => {
      expect(screen.getByText('React 知识库')).toBeInTheDocument()
    })
    expect(screen.queryByText('BGE 知识库')).toBeNull()

    // 当前为已激活且无未保存改动 -> 测试连接可点击
    const testBtn = screen.getByRole('button', { name: '测试连接' })
    expect(testBtn).not.toBeDisabled()

    // 修改表单字段未保存 -> 立即禁用测试连接并提示「请先保存并设为默认配置后再测试」
    const nameInput = screen.getByDisplayValue('OpenAI Small')
    fireEvent.change(nameInput, { target: { value: 'OpenAI Small Edited' } })
    expect(screen.getByRole('button', { name: '测试连接' })).toBeDisabled()
    expect(screen.getByText('请先保存并设为默认配置后再测试')).toBeInTheDocument()

    // 切换查看未激活配置 emb-2 -> 测试连接同样禁用，关联知识库切换为「BGE 知识库」
    fireEvent.click(screen.getByText('BGE M3'))
    await waitFor(() => {
      expect(screen.getByText('BGE 知识库')).toBeInTheDocument()
    })
    expect(screen.queryByText('React 知识库')).toBeNull()
    expect(screen.getByRole('button', { name: '测试连接' })).toBeDisabled()
  })

  it('AdminOverviewSection 接线 /api/admin/token-usage 展示 demo/wiki/skills/router 四模块明细', async () => {
    vi.spyOn(adminApi, 'overview').mockResolvedValue({
      totalUsers: 5,
      totalTokens: 12000,
      llmTokens: 12000,
      embeddingTokens: 3400,
      totalRequests: 80,
      successfulRequests: 79,
      successRate: 98.75,
      averageLatencyMs: 120,
      p95LatencyMs: 450,
      errorCount: 1,
      feedbackCount: 2,
    })
    const tokenUsageSpy = vi.spyOn(adminApi, 'tokenUsage').mockResolvedValue({
      totalTokens: 12000,
      llmTokens: 12000,
      promptTokens: 8000,
      completionTokens: 4000,
      cachedTokens: 500,
      actualTokens: 11000,
      estimatedTokens: 1000,
      callCount: 20,
      actualCalls: 18,
      estimatedCalls: 2,
      embeddingTokens: 3400,
      byModule: [
        {
          module: 'demo',
          callCount: 10,
          promptTokens: 5000,
          completionTokens: 3000,
          totalTokens: 8000,
          cachedTokens: 500,
          actualTokens: 7500,
          estimatedTokens: 500,
        },
        {
          module: 'router',
          callCount: 6,
          promptTokens: 1200,
          completionTokens: 300,
          totalTokens: 1500,
          cachedTokens: 0,
          actualTokens: 1500,
          estimatedTokens: 0,
        },
      ],
    })

    render(
      <NotifyProvider>
        <AdminOverviewSection />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(tokenUsageSpy).toHaveBeenCalledTimes(1)
      expect(screen.getByText('8,000')).toBeInTheDocument()
      expect(screen.getByText('1,500')).toBeInTheDocument()
    })
    expect(screen.getByText('Demo 生成')).toBeInTheDocument()
    expect(screen.getByText('Wiki 图谱')).toBeInTheDocument()
    expect(screen.getByText('Skills 构建')).toBeInTheDocument()
    expect(screen.getByText('意图路由')).toBeInTheDocument()
  })
})
