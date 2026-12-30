import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { ChatInput } from '@/components/conversation/ChatInput'
import { GuidedTour, isTourFunctionalPage } from '@/components/tour/GuidedTour'
import { TOUR_STEPS } from '@/components/tour/tourSteps'
import { useAuthStore } from '@/stores/authStore'
import { isTourDone, useTourStore } from '@/stores/tourStore'

const highlightSpy = vi.fn()
const destroySpy = vi.fn()

vi.mock('driver.js', () => ({
  driver: vi.fn(() => ({
    highlight: highlightSpy,
    destroy: destroySpy,
  })),
}))

function mockGlobalVisibleRects() {
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue({
    width: 320,
    height: 80,
    top: 20,
    left: 20,
    right: 340,
    bottom: 100,
    x: 20,
    y: 20,
    toJSON: () => ({}),
  })
}

describe('新版 5 步使用引导回归测试', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    vi.clearAllMocks()
    localStorage.clear()
    sessionStorage.clear()
    useTourStore.setState({ active: false, stepIndex: 0, startPath: '/' })
    useAuthStore.setState({
      user: { id: 'u-1', email: 'dev@example.com', displayName: 'Dev' },
      isAuthenticated: true,
      isLoading: false,
    })
  })

  it('TOUR_STEPS 固定为 5 步，串联侧栏、AI 多模型、知识库/Wiki、Demo 与多轮对话', () => {
    expect(TOUR_STEPS).toHaveLength(5)
    expect(TOUR_STEPS.map(step => step.page)).toEqual([
      null,
      '/settings/ai',
      '/kb',
      '/demos',
      '/conversations',
    ])
    expect(TOUR_STEPS.map(step => step.target)).toEqual([
      '[data-tour="sidebar"]',
      '[data-tour="ai-add-btn"]',
      '[data-tour="kb-create-btn"]',
      '[data-tour="demo-prompt"]',
      '[data-tour="conversation-composer"]',
    ])
  })

  it('isTourFunctionalPage 包含 /conversations 与各工作台页，排除公开展示页与后台页', () => {
    expect(isTourFunctionalPage('/workspace')).toBe(true)
    expect(isTourFunctionalPage('/conversations')).toBe(true)
    expect(isTourFunctionalPage('/conversations/abc')).toBe(true)
    expect(isTourFunctionalPage('/demos')).toBe(true)
    expect(isTourFunctionalPage('/kb')).toBe(true)
    expect(isTourFunctionalPage('/settings/ai')).toBe(true)

    expect(isTourFunctionalPage('/')).toBe(false)
    expect(isTourFunctionalPage('/login')).toBe(false)
    expect(isTourFunctionalPage('/admin')).toBe(false)
  })

  it('ChatInput 挂载 data-tour="conversation-composer" 锚点，且 GuidedTour 可在 /conversations 自动触发并走完 5 步', async () => {
    mockGlobalVisibleRects()
    const { container } = render(
      <MemoryRouter initialEntries={['/conversations']}>
        <aside data-tour="sidebar">侧栏</aside>
        <Routes>
          <Route
            path="/conversations"
            element={
              <ChatInput
                value=""
                isStreaming={false}
                onChange={() => {}}
                onSend={() => {}}
                onStop={() => {}}
              />
            }
          />
          <Route
            path="/settings/ai"
            element={
              <button type="button" data-tour="ai-add-btn">
                添加新配置
              </button>
            }
          />
          <Route
            path="/kb"
            element={
              <button type="button" data-tour="kb-create-btn">
                新建知识库
              </button>
            }
          />
          <Route
            path="/demos"
            element={<textarea data-tour="demo-prompt" aria-label="Demo 输入" />}
          />
        </Routes>
        <GuidedTour />
      </MemoryRouter>
    )

    // 第 1 步：/conversations 自动触发并高亮侧栏
    await waitFor(() => {
      expect(useTourStore.getState().active).toBe(true)
      expect(highlightSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          element: '[data-tour="sidebar"]',
          popover: expect.objectContaining({
            title: TOUR_STEPS[0].title,
            side: 'right',
          }),
        })
      )
    })

    // 依次步进至第 5 步（/conversations），并校验 ChatInput 实际锚点被高亮
    for (let nextIndex = 1; nextIndex < TOUR_STEPS.length; nextIndex += 1) {
      useTourStore.getState().next()
      const expectedTarget = TOUR_STEPS[nextIndex].target!
      await waitFor(() => {
        expect(container.querySelector(expectedTarget)).not.toBeNull()
        expect(highlightSpy).toHaveBeenLastCalledWith(
          expect.objectContaining({
            element: expectedTarget,
            popover: expect.objectContaining({
              title: TOUR_STEPS[nextIndex].title,
            }),
          })
        )
      })
    }

    // 第 5 步完成写入本地标记
    useTourStore.getState().finish()
    expect(useTourStore.getState().active).toBe(false)
    expect(isTourDone()).toBe(true)
  })

  it('同页目标隐藏（如移动端隐藏侧栏）时快速降级为居中卡片并支持跳过', async () => {
    render(
      <MemoryRouter initialEntries={['/workspace']}>
        <aside data-tour="sidebar" style={{ display: 'none' }}>
          移动端隐藏侧栏
        </aside>
        <GuidedTour />
      </MemoryRouter>
    )

    await waitFor(
      () => {
        expect(screen.getByText('第 1 步 / 共 5 步')).toBeInTheDocument()
        expect(screen.getByText(TOUR_STEPS[0].title)).toBeInTheDocument()
      },
      { timeout: 1500 }
    )

    fireEvent.click(screen.getByRole('button', { name: '跳过' }))
    expect(useTourStore.getState().active).toBe(false)
    expect(isTourDone()).toBe(true)
  })
})
