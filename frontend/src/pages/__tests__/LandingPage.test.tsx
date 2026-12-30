import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { LandingPage } from '@/pages/LandingPage'
import { landingApi } from '@/api/landing'

vi.mock('@/api/landing', () => ({
  landingApi: {
    getFunClicks: vi.fn(),
    clickFun: vi.fn(),
  },
}))

const mockAuthState = { user: null, isAuthenticated: false, isLoading: false }

vi.mock('@/stores/authStore', () => ({
  useAuthStore: Object.assign(
    vi.fn((selector?: (state: typeof mockAuthState) => unknown) =>
      selector ? selector(mockAuthState) : mockAuthState
    ),
    { getState: () => ({ loadProfile: vi.fn().mockResolvedValue(undefined) }) }
  ),
}))

describe('LandingPage 确实好玩全站每日限点 1 次按钮', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('挂载拉取全站总数，点击后 +1 并锁为今日已赞禁用态防止重复点击', async () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 18,
      clickedToday: false,
    })
    vi.mocked(landingApi.clickFun).mockResolvedValueOnce({
      totalCount: 19,
      clickedToday: true,
      alreadyClicked: false,
    })

    render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const btn = await screen.findByRole('button', { name: /确实好玩 · 18/ })
    expect(btn).not.toBeDisabled()

    fireEvent.click(btn)

    await waitFor(() => {
      const clickedBtn = screen.getByRole('button', { name: /今日已赞 · 19/ })
      expect(clickedBtn).toBeDisabled()
      expect(clickedBtn).toHaveAttribute('data-clicked', 'true')
    })

    // 禁用后再次点击不触发第二次请求
    fireEvent.click(screen.getByRole('button', { name: /今日已赞 · 19/ }))
    expect(landingApi.clickFun).toHaveBeenCalledTimes(1)
  })

  it('若服务端返回今日已点过，初始渲染即为禁用态且展示全站总数', async () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 42,
      clickedToday: true,
    })

    render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const btn = await screen.findByRole('button', { name: /今日已赞 · 42/ })
    expect(btn).toBeDisabled()
    expect(btn).toHaveAttribute('data-clicked', 'true')
  })

  it('「不好玩」恶搞按钮悬停/聚焦变为「你还真想点啊？」，离开恢复，点击不调后端并在 1.8 秒后恢复', () => {
    vi.useFakeTimers()
    try {
      vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
        totalCount: 10,
        clickedToday: false,
      })

      render(
        <MemoryRouter>
          <LandingPage />
        </MemoryRouter>
      )

      const notFunBtn = screen.getByRole('button', { name: /不好玩/ })
      expect(notFunBtn).toHaveTextContent('不好玩')
      expect(notFunBtn).toHaveAttribute('title', '你还真想点啊？')
      expect(notFunBtn).toHaveAttribute('data-teased', 'false')

      // 悬停变为调侃文案，离开恢复
      fireEvent.mouseEnter(notFunBtn)
      expect(notFunBtn).toHaveTextContent('你还真想点啊？')
      expect(notFunBtn).toHaveAttribute('data-teased', 'true')

      fireEvent.mouseLeave(notFunBtn)
      expect(notFunBtn).toHaveTextContent('不好玩')
      expect(notFunBtn).toHaveAttribute('data-teased', 'false')

      // 键盘聚焦与失焦同样切换与恢复
      fireEvent.focus(notFunBtn)
      expect(notFunBtn).toHaveTextContent('你还真想点啊？')

      fireEvent.blur(notFunBtn)
      expect(notFunBtn).toHaveTextContent('不好玩')

      // 点击后保持调侃文案并触发轻量抖动，不发起后端请求，1.8 秒后自动恢复
      fireEvent.click(notFunBtn)
      expect(notFunBtn).toHaveTextContent('你还真想点啊？')
      expect(notFunBtn).toHaveAttribute('data-teased', 'true')
      expect(notFunBtn).toHaveAttribute('data-wiggle', 'true')
      expect(landingApi.clickFun).not.toHaveBeenCalled()

      act(() => {
        vi.advanceTimersByTime(1800)
      })
      expect(notFunBtn).toHaveTextContent('不好玩')
      expect(notFunBtn).toHaveAttribute('data-teased', 'false')
      expect(notFunBtn).toHaveAttribute('data-wiggle', 'false')
      expect(landingApi.clickFun).not.toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  })

  it('一次提问内部链路展示完整 5 步闭环，切换各步可正确呈现 KV Cache 编排、防卡死与 Phase 0-2 已上线状态', async () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 10,
      clickedToday: false,
    })

    render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const tabs = screen.getAllByRole('tab')
    expect(tabs).toHaveLength(5)
    let panel = screen.getByRole('tabpanel')
    expect(within(panel).getByText('STEP 01 / 05')).toBeInTheDocument()
    expect(within(panel).getByText(/FOLLOW-UP · 指代消解/)).toBeInTheDocument()

    // 切到 STEP 02：多通道召回与安全隔离
    fireEvent.click(tabs[1])
    panel = screen.getByRole('tabpanel')
    expect(within(panel).getByText('STEP 02 / 05')).toBeInTheDocument()
    expect(within(panel).getByText(/AST 父子 RAG/)).toBeInTheDocument()
    expect(within(panel).getByText(/小库直开全库精读 CAG/)).toBeInTheDocument()

    // 切到 STEP 03：上下文编排与 KV Cache 护航
    fireEvent.click(tabs[2])
    panel = screen.getByRole('tabpanel')
    expect(within(panel).getByText('STEP 03 / 05')).toBeInTheDocument()
    expect(within(panel).getByText(/云端 Action Masking/)).toBeInTheDocument()
    expect(within(panel).getByText(/turn_context/)).toBeInTheDocument()
    expect(within(panel).getByText(/70% 水位两级减负/)).toBeInTheDocument()

    // 切到 STEP 04：ReAct 执行与流式防卡死
    fireEvent.click(tabs[3])
    panel = screen.getByRole('tabpanel')
    expect(within(panel).getByText('STEP 04 / 05')).toBeInTheDocument()
    expect(within(panel).getByText(/15s : ping 心跳保活/)).toBeInTheDocument()
    expect(within(panel).getByText(/75s 看门狗/)).toBeInTheDocument()

    // 切到 STEP 05：沙箱自修复与评测闭环（校验 Phase 2 已更新为已上线）
    fireEvent.click(tabs[4])
    panel = screen.getByRole('tabpanel')
    expect(within(panel).getByText('STEP 05 / 05')).toBeInTheDocument()
    expect(within(panel).getByText(/Sandpack 预览 \+ 静态编译自修/)).toBeInTheDocument()
    const phase2Row = within(panel).getByText('Phase 2').closest('div')?.parentElement
    expect(phase2Row?.textContent).toContain('已上线')
  })

  it('ACP 自动迭代闭环板块默认展示报错排查流程、不暴露内部 API 路径，并支持切换三条场景', () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 10,
      clickedToday: false,
    })

    render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const acpSection = screen.getByRole('region', {
      name: /不止回答问题，还能连上 ACP 自己改进/,
    })
    expect(within(acpSection).getByText('Phase 3 规划')).toBeInTheDocument()
    expect(within(acpSection).getByText('无需改代码')).toBeInTheDocument()
    expect(within(acpSection).getByText('已起草修复')).toBeInTheDocument()
    expect(within(acpSection).getByText('绝不自动推送')).toBeInTheDocument()
    expect(within(acpSection).queryByRole('link', { name: /最近错误/ })).toBeNull()
    expect(acpSection.textContent).not.toContain('/api/admin/')
    expect(acpSection.textContent).not.toContain('request_spans')

    // 切换到「02 评测跑分自动优化」
    fireEvent.click(within(acpSection).getByRole('button', { name: /评测跑分自动优化/ }))
    expect(within(acpSection).getByText('盲测过关才算数')).toBeInTheDocument()
    expect(within(acpSection).getByText('指标提升才推荐')).toBeInTheDocument()

    // 切换到「03 路由误判自动补充」
    fireEvent.click(within(acpSection).getByRole('button', { name: /路由误判自动补充/ }))
    expect(within(acpSection).getByText('先测过再推荐')).toBeInTheDocument()
    expect(within(acpSection).getByText('免重启生效')).toBeInTheDocument()
  })

  it('左侧手绘便签导航渲染歪七扭八章节项，点击「技术问答」平滑跳转至 #faq 并高亮当前项', () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 10,
      clickedToday: false,
    })

    const scrollSpy = vi.fn()
    Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {
      configurable: true,
      value: scrollSpy,
    })

    render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const sideNav = screen.getByRole('navigation', { name: '展示页章节导航' })
    const buttons = within(sideNav).getAllByRole('button')
    expect(buttons).toHaveLength(7)

    // 每枚标签自带非零手绘倾斜角度与错落横向偏移
    for (const btn of buttons) {
      expect(btn.style.getPropertyValue('--lp-tilt')).toMatch(/^-?\d+(\.\d+)?deg$/)
      expect(btn.style.getPropertyValue('--lp-shift-x')).toMatch(/^-?\d+px$/)
    }

    const faqBtn = within(sideNav).getByRole('button', { name: /技术问答/ })
    fireEvent.click(faqBtn)

    expect(scrollSpy).toHaveBeenCalledTimes(1)
    expect(faqBtn).toHaveAttribute('aria-current', 'location')
    expect(faqBtn).toHaveAttribute('data-active', 'true')

    // 窄屏小书签按钮可展开并收起目录
    const bookmarkBtn = screen.getByRole('button', { name: '展开页面目录' })
    fireEvent.click(bookmarkBtn)
    const compactNav = screen.getByRole('navigation', { name: '展示页章节快捷目录' })
    fireEvent.click(within(compactNav).getByRole('button', { name: /内部链路/ }))
    expect(screen.queryByRole('navigation', { name: '展示页章节快捷目录' })).toBeNull()
  })

  it('Footer 渲染指向本项目 Git 仓库的外链并带安全新标签页属性', () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 10,
      clickedToday: false,
    })

    render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const footer = screen.getByRole('contentinfo')
    const repoLink = within(footer).getByRole('link', {
      name: /^github$/,
    })
    expect(repoLink).toHaveTextContent('github')
    expect(repoLink).toHaveAttribute(
      'href',
      'https://github.com/kailaurie468-collab/DevKnowledge'
    )
    expect(repoLink).toHaveAttribute(
      'title',
      'https://github.com/kailaurie468-collab/DevKnowledge'
    )
    expect(repoLink).toHaveAttribute('target', '_blank')
    expect(repoLink).toHaveAttribute('rel', 'noopener noreferrer')
  })

  it('首屏双操作入口次级按钮指向 /conversations 且文案为「多轮对话」，不再展示旧 Demo CTA', () => {
    vi.mocked(landingApi.getFunClicks).mockResolvedValueOnce({
      totalCount: 10,
      clickedToday: false,
    })

    const { container } = render(
      <MemoryRouter>
        <LandingPage />
      </MemoryRouter>
    )

    const heroSection = container.querySelector<HTMLElement>('section#top')
    expect(heroSection).not.toBeNull()

    const secondaryCta = within(heroSection!).getByRole('link', { name: '多轮对话' })
    expect(secondaryCta).toHaveTextContent('多轮对话')
    expect(secondaryCta).toHaveAttribute('href', '/conversations')
    expect(screen.queryByText(/体验 AI Demo 生成/)).toBeNull()

    // 确认底部工作台模块快捷入口保留 AI Demo 生成等原有入口
    const quickNav = screen.getByRole('navigation', { name: '工作台模块快捷入口' })
    expect(within(quickNav).getByRole('link', { name: 'AI Demo 生成' })).toHaveAttribute(
      'href',
      '/demos'
    )
  })
})
