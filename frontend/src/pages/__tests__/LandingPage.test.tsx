import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { LandingPage } from '@/pages/LandingPage'
import { landingApi } from '@/api/landing'

vi.mock('@/api/landing', () => ({
  landingApi: {
    getFunClicks: vi.fn(),
    clickFun: vi.fn(),
  },
}))

vi.mock('@/stores/authStore', () => ({
  useAuthStore: Object.assign(
    vi.fn(() => ({ user: null, isAuthenticated: false })),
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
})
