import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { DemoPage, SourceCard } from '@/pages/DemoPage'
import { KbPage } from '@/pages/KbPage'
import { WikiPage } from '@/pages/WikiPage'
import { demosApi } from '@/api/demos'
import { embeddingApi } from '@/api/embedding'
import { kbApi } from '@/api/kb'
import { knowledgeApi } from '@/api/knowledge'
import { settingsApi } from '@/api/settings'
import { skillsApi } from '@/api/skills'
import { wikiApi } from '@/api/wiki'
import { NotifyProvider } from '@/stores/notify'
import { useAuthStore } from '@/stores/authStore'
import { useDemoStore } from '@/stores/demoStore'

describe('P2-T03 / P2-T04 前端交互升级单测', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    localStorage.clear()
    sessionStorage.clear()
    useDemoStore.getState().reset()
    useAuthStore.setState({
      user: { id: 'u-1', email: 'dev@example.com' },
      isAuthenticated: true,
      isLoading: false,
    })
  })

  it('SourceCard 展示 headingPath 面包屑及独立的 Rerank / Vector / BM25 分值', () => {
    render(
      <MemoryRouter>
        <SourceCard
          index={0}
          item={{
            sourceType: 'rag',
            title: 'SavedStateHandle 状态恢复',
            snippet: '在 ViewModel 中通过 SavedStateHandle 持久化轻量界面状态。',
            filename: 'android-viewmodel.md',
            headingPath: 'android-viewmodel.md > SavedStateHandle',
            rerankScore: 0.892,
            vectorScore: 0.745,
            bm25Score: 1.42,
            score: 0.892,
          }}
        />
      </MemoryRouter>
    )

    expect(screen.getByText('android-viewmodel.md > SavedStateHandle')).toBeInTheDocument()
    expect(screen.getByText('Rerank 0.892')).toBeInTheDocument()
    expect(screen.getByText('Vector 0.745')).toBeInTheDocument()
    expect(screen.getByText('BM25 1.420')).toBeInTheDocument()
    expect(screen.queryByText(/相关度/)).toBeNull()
  })

  it('DemoPage CAG 开关：<=48K 默认关闭可开启预警并携带 cagMode:true，>48K 禁用并提示原因', async () => {
    vi.spyOn(knowledgeApi, 'getFrameworks').mockResolvedValue([])
    vi.spyOn(demosApi, 'getDemos').mockResolvedValue({
      records: [],
      total: 0,
      pages: 1,
      size: 6,
      current: 1,
    })
    vi.spyOn(settingsApi, 'getRagMetrics').mockResolvedValue([])
    vi.spyOn(skillsApi, 'getSkills').mockResolvedValue([])
    vi.spyOn(embeddingApi, 'getAllConfigs').mockResolvedValue([
      {
        id: 'e-1',
        apiKeyMasked: 'sk-***',
        baseUrl: 'https://api.openai.com/v1',
        model: 'text-embedding-3-small',
        isActive: true,
      } as never,
    ])
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([
      {
        id: 'kb-small',
        name: 'Android 文档',
        documentCount: 3,
        totalTokens: 12400,
        versionHash: 'ab12cd34ef56',
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
      {
        id: 'kb-large',
        name: '超大归档库',
        documentCount: 60,
        totalTokens: 60000,
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
    ])
    const generateSpy = vi.spyOn(demosApi, 'generate').mockReturnValue(
      async function* () {
        yield { event: 'text', data: 'ok' }
      }
    )

    const { unmount } = render(
      <NotifyProvider>
        <MemoryRouter initialEntries={['/demos?retrievalSource=rag']}>
          <DemoPage />
        </MemoryRouter>
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByRole('switch', { name: '全库精读 CAG' })).toBeInTheDocument()
    })
    const cagSwitch = screen.getByRole('switch', { name: '全库精读 CAG' })
    expect(cagSwitch).not.toBeDisabled()
    expect(cagSwitch).toHaveAttribute('aria-checked', 'false')
    expect(screen.getByText('12.4K tokens')).toBeInTheDocument()

    // 手动开启并验证预警文案与请求体 cagMode: true
    fireEvent.click(cagSwitch)
    expect(
      screen.getByText(/全库精读将把整库全文注入前缀，首次冷写消耗较多 Input Tokens，后续复用缓存降本/)
    ).toBeInTheDocument()

    fireEvent.change(screen.getByLabelText('描述你的编码需求'), {
      target: { value: '写一个 SavedStateHandle 示例' },
    })
    fireEvent.click(screen.getByRole('button', { name: '开始生成' }))

    await waitFor(() => {
      expect(generateSpy).toHaveBeenCalledWith(
        expect.objectContaining({ kbId: 'kb-small', cagMode: true })
      )
    })

    // 切换本地记忆为超大库（>48K）重新挂载校验禁用态与 Tooltip 提示
    unmount()
    localStorage.setItem('devknowledge.demo.selectedKbId', 'kb-large')

    render(
      <NotifyProvider>
        <MemoryRouter initialEntries={['/demos?retrievalSource=rag']}>
          <DemoPage />
        </MemoryRouter>
      </NotifyProvider>
    )

    await waitFor(() => {
      const disabledSwitch = screen.getByRole('switch', { name: '全库精读 CAG' })
      expect(disabledSwitch).toBeDisabled()
      expect(disabledSwitch).toHaveAttribute(
        'title',
        '当前知识库体量超过 48K Tokens 上限，请使用混合检索'
      )
    })
  })

  it('KbPage 展示 Token 体量与 versionHash、展开 AST 目录树精读父章节、编译入 Wiki 前弹 Token 确认', async () => {
    vi.spyOn(embeddingApi, 'getAllConfigs').mockResolvedValue([])
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([
      {
        id: 'kb-1',
        name: 'Android 指南',
        documentCount: 1,
        totalTokens: 12400,
        versionHash: 'ab12cd34567890',
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
    ])
    vi.spyOn(kbApi, 'getDocuments').mockResolvedValue([
      {
        id: 'doc-1',
        kbId: 'kb-1',
        filename: 'android-viewmodel.md',
        fileType: 'md',
        fileSize: 4096,
        status: 'ready',
        chunkCount: 8,
        totalTokens: 2100,
        createdAt: '2026-12-01T00:00:00Z',
      },
    ])
    const tocSpy = vi.spyOn(kbApi, 'getDocumentToc').mockResolvedValue([
      {
        nodeId: 'sec-1',
        headingLevel: 2,
        title: 'SavedStateHandle',
        headingPath: 'android-viewmodel.md > SavedStateHandle',
        tokenCount: 680,
        hasCode: true,
        children: [],
      },
    ])
    const sectionSpy = vi.spyOn(kbApi, 'getSection').mockResolvedValue({
      nodeId: 'sec-1',
      title: 'SavedStateHandle',
      headingPath: 'android-viewmodel.md > SavedStateHandle',
      tokenCount: 680,
      hasCode: true,
      content: '这是完整的 SavedStateHandle 父章节内容。',
    })
    const compileSpy = vi.spyOn(wikiApi, 'compileFromKb').mockResolvedValue({
      docId: 'wiki-doc-1',
      filename: 'android-viewmodel.md',
      status: 'ready',
      message: '编译完成',
    })

    render(
      <NotifyProvider>
        <MemoryRouter initialEntries={['/kb']}>
          <KbPage />
        </MemoryRouter>
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByText('android-viewmodel.md')).toBeInTheDocument()
    })
    expect(screen.getAllByText('12.4K tokens').length).toBeGreaterThan(0)
    expect(screen.getByText('可全库精读')).toBeInTheDocument()
    expect(screen.getAllByText('#ab12cd34').length).toBeGreaterThan(0)

    // 展开 AST 目录树并点击节点精读完整父章节
    fireEvent.click(screen.getByRole('button', { name: '目录树' }))
    await waitFor(() => {
      expect(tocSpy).toHaveBeenCalledWith('kb-1', 'doc-1')
      expect(screen.getByText('SavedStateHandle')).toBeInTheDocument()
    })
    fireEvent.click(screen.getByText('SavedStateHandle'))
    await waitFor(() => {
      expect(sectionSpy).toHaveBeenCalledWith('kb-1', 'doc-1', 'sec-1')
      expect(screen.getByText('这是完整的 SavedStateHandle 父章节内容。')).toBeInTheDocument()
    })
    fireEvent.click(screen.getByRole('button', { name: '关闭章节精读' }))

    // 点击「编译入 Wiki」先弹出 Token 确认弹窗，绝不静默扣费
    fireEvent.click(screen.getByRole('button', { name: '编译入 Wiki' }))
    expect(compileSpy).not.toHaveBeenCalled()
    expect(screen.getByText('确认编译入 Wiki 知识图谱？')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: '确认编译' }))
    await waitFor(() => {
      expect(compileSpy).toHaveBeenCalledWith('doc-1')
    })
  })

  it('WikiPage 严格只显不藏展示 versionTag / active / deprecated / conflicting 与 stale 状态及导出 MD', async () => {
    vi.spyOn(wikiApi, 'getPages').mockResolvedValue([
      {
        id: 'p-1',
        userId: 'u-1',
        pagePath: 'entities/hilt.md',
        title: 'Hilt 依赖注入',
        category: 'entity',
        tags: ['android'],
        docIds: ['d-1'],
        versionTag: 'v2',
        status: 'conflicting',
        stale: true,
        updatedAt: '2026-12-26T00:00:00Z',
      },
      {
        id: 'p-2',
        userId: 'u-1',
        pagePath: 'concepts/async-task.md',
        title: 'AsyncTask',
        category: 'concept',
        tags: ['legacy'],
        docIds: ['d-2'],
        versionTag: 'v1',
        status: 'deprecated',
        stale: false,
        updatedAt: '2026-12-20T00:00:00Z',
      },
      {
        id: 'p-3',
        userId: 'u-1',
        pagePath: 'concepts/viewmodel.md',
        title: 'ViewModel',
        category: 'concept',
        tags: ['jetpack'],
        docIds: ['d-3'],
        versionTag: 'v3',
        status: 'active',
        stale: false,
        updatedAt: '2026-12-26T00:00:00Z',
      },
    ])
    vi.spyOn(wikiApi, 'getGraph').mockResolvedValue({ entities: [], relations: [] })
    vi.spyOn(wikiApi, 'getFailedDocuments').mockResolvedValue([])
    vi.spyOn(wikiApi, 'getPage').mockResolvedValue('# Hilt 依赖注入\n\n存在多个版本描述。')

    render(
      <NotifyProvider>
        <MemoryRouter initialEntries={['/wiki']}>
          <WikiPage />
        </MemoryRouter>
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByText('Hilt 依赖注入')).toBeInTheDocument()
      expect(screen.getByText('AsyncTask')).toBeInTheDocument()
      expect(screen.getByText('ViewModel')).toBeInTheDocument()
    })

    // 侧边栏严格保留全部三种状态与版本、stale 标签
    expect(screen.getByText('v2')).toBeInTheDocument()
    expect(screen.getByText('v1')).toBeInTheDocument()
    expect(screen.getByText('v3')).toBeInTheDocument()
    expect(screen.getByText('正常')).toBeInTheDocument()
    expect(screen.getByText('已过时')).toBeInTheDocument()
    expect(screen.getByText('存在冲突')).toBeInTheDocument()
    expect(screen.getByText('待重编')).toBeInTheDocument()

    // 点击冲突 + stale 条目进入详情页，校验提醒条与导出 MD 按钮
    fireEvent.click(screen.getByText('Hilt 依赖注入'))
    await waitFor(() => {
      expect(screen.getByText('源文档已变更/删除，待重编')).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /导出 MD/ })).toBeInTheDocument()
    })
  })
})
