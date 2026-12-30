import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { PublicFeatureFlags } from '@/api/runtimeConfig'
import { JUST_REGISTERED_WHEEL_KEY, Layout } from '@/components/layout/Layout'
import { useAuthStore } from '@/stores/authStore'
import { useCommunicationStore } from '@/stores/communicationStore'
import { resetFeatureConfigStoreForTest } from '@/stores/featureConfigStore'
import { NotifyProvider } from '@/stores/notify'
import { useTourStore } from '@/stores/tourStore'

const mocks = vi.hoisted(() => ({
  getPublicFeatures: vi.fn<() => Promise<PublicFeatureFlags>>(),
  guidedTourMount: vi.fn(),
}))

vi.mock('@/api/runtimeConfig', async () => {
  const actual = await vi.importActual<typeof import('@/api/runtimeConfig')>('@/api/runtimeConfig')
  return {
    ...actual,
    getPublicFeatures: () => mocks.getPublicFeatures(),
  }
})

vi.mock('@/api/communication', () => ({
  communicationApi: {
    issueWsTicket: vi.fn().mockResolvedValue({ ticket: 't-1', expiresInSeconds: 30 }),
    chat: {
      getMyThread: vi.fn().mockResolvedValue({ userUnreadCount: 0 }),
    },
    inbox: {
      getUnreadCount: vi.fn().mockResolvedValue({ unreadCount: 0 }),
    },
    adminChat: {
      getUnreadCount: vi.fn().mockResolvedValue({ unreadCount: 0 }),
    },
  },
}))

vi.mock('@/utils/wsClient', () => ({
  wsClient: {
    connect: vi.fn(),
    disconnect: vi.fn(),
    on: vi.fn(() => () => {}),
    onReconnect: vi.fn(() => () => {}),
    onStatusChange: vi.fn(() => () => {}),
  },
}))

vi.mock('@/components/tour/GuidedTour', () => ({
  GuidedTour: () => {
    mocks.guidedTourMount()
    return <div data-testid="mock-guided-tour">GuidedTour</div>
  },
}))

vi.mock('@/components/wheel/LuckyWheelModal', () => ({
  LuckyWheelModal: ({
    open,
    onClose,
    onOpenInbox,
  }: {
    open: boolean
    onClose: () => void
    onOpenInbox?: () => void
  }) => {
    if (!open) return null
    return (
      <div data-testid="mock-lucky-wheel">
        <button type="button" onClick={onClose}>
          关闭转盘
        </button>
        <button
          type="button"
          onClick={() => {
            onClose()
            onOpenInbox?.()
          }}
        >
          去信封领取
        </button>
      </div>
    )
  },
}))

vi.mock('@/components/communication/InboxDrawer', () => ({
  InboxDrawer: () => (
    <div data-testid="mock-inbox-drawer">
      <button type="button" onClick={() => useCommunicationStore.getState().closeInbox()}>
        关闭信封
      </button>
    </div>
  ),
}))

vi.mock('@/components/communication/SupportChatWidget', () => ({
  SupportChatWidget: () => <div data-testid="mock-support-chat">SupportChatWidget</div>,
}))

function renderLayout(initialPath = '/workspace') {
  return render(
    <NotifyProvider>
      <MemoryRouter initialEntries={[initialPath]}>
        <Routes>
          <Route element={<Layout />}>
            <Route path="/workspace" element={<div data-testid="workspace-page">工作台</div>} />
          </Route>
        </Routes>
      </MemoryRouter>
    </NotifyProvider>
  )
}

function createDeferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

describe('Layout 新注册用户弹窗与新手引导编排', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    sessionStorage.clear()
    resetFeatureConfigStoreForTest()
    useTourStore.setState({ active: false, stepIndex: 0, startPath: '/' })
    useCommunicationStore.setState({
      chatUnreadCount: 0,
      inboxUnreadCount: 0,
      adminChatUnreadCount: 0,
      chatOpen: false,
      inboxOpen: false,
      wsConnected: false,
      latestEnvelope: null,
    })
    useAuthStore.setState({
      user: { id: 'u-new', email: 'newuser@example.com', displayName: 'NewUser', isAdmin: false },
      isAuthenticated: true,
      isLoading: false,
    })
  })

  afterEach(() => {
    useCommunicationStore.getState().disconnectRealtime()
    vi.useRealTimers()
  })

  it('新注册用户且转盘开启时：先展示转盘且绝不提前挂载 GuidedTour，关闭转盘后自动挂载 GuidedTour', async () => {
    sessionStorage.setItem(JUST_REGISTERED_WHEEL_KEY, '1')
    const deferredFeatures = createDeferred<PublicFeatureFlags>()
    mocks.getPublicFeatures.mockReturnValue(deferredFeatures.promise)

    renderLayout()

    // 功能开关尚未返回前，不提前挂载 GuidedTour
    expect(screen.queryByTestId('mock-guided-tour')).not.toBeInTheDocument()
    expect(screen.queryByTestId('mock-lucky-wheel')).not.toBeInTheDocument()
    expect(mocks.guidedTourMount).not.toHaveBeenCalled()

    // 功能开关返回 luckyWheelEnabled=true：自动弹出转盘、清除标记、仍不挂载 GuidedTour
    await act(async () => {
      deferredFeatures.resolve({
        supportChatEnabled: true,
        inboxEnabled: true,
        luckyWheelEnabled: true,
        luckyWheelOnlyNewUsers: true,
      })
    })

    expect(await screen.findByTestId('mock-lucky-wheel')).toBeInTheDocument()
    expect(sessionStorage.getItem(JUST_REGISTERED_WHEEL_KEY)).toBeNull()
    expect(screen.queryByTestId('mock-guided-tour')).not.toBeInTheDocument()
    expect(mocks.guidedTourMount).not.toHaveBeenCalled()

    // 用户关闭转盘后，自动挂载 GuidedTour
    fireEvent.click(screen.getByRole('button', { name: '关闭转盘' }))

    expect(await screen.findByTestId('mock-guided-tour')).toBeInTheDocument()
    expect(screen.queryByTestId('mock-lucky-wheel')).not.toBeInTheDocument()
    expect(mocks.guidedTourMount).toHaveBeenCalled()
  })

  it('新注册用户中奖从转盘切入信封抽屉期间不启动 GuidedTour，直到关闭信封抽屉后才挂载', async () => {
    sessionStorage.setItem(JUST_REGISTERED_WHEEL_KEY, '1')
    mocks.getPublicFeatures.mockResolvedValue({
      supportChatEnabled: true,
      inboxEnabled: true,
      luckyWheelEnabled: true,
      luckyWheelOnlyNewUsers: true,
    })

    renderLayout()

    expect(await screen.findByTestId('mock-lucky-wheel')).toBeInTheDocument()
    expect(mocks.guidedTourMount).not.toHaveBeenCalled()

    // 从转盘直接切入信封抽屉：转盘关闭、信封打开，期间全程不得触发 GuidedTour
    fireEvent.click(screen.getByRole('button', { name: '去信封领取' }))

    expect(await screen.findByTestId('mock-inbox-drawer')).toBeInTheDocument()
    expect(screen.queryByTestId('mock-lucky-wheel')).not.toBeInTheDocument()
    expect(screen.queryByTestId('mock-guided-tour')).not.toBeInTheDocument()
    expect(mocks.guidedTourMount).not.toHaveBeenCalled()

    // 关闭信封抽屉后，自动挂载 GuidedTour
    fireEvent.click(screen.getByRole('button', { name: '关闭信封' }))

    expect(await screen.findByTestId('mock-guided-tour')).toBeInTheDocument()
    expect(screen.queryByTestId('mock-inbox-drawer')).not.toBeInTheDocument()
    expect(mocks.guidedTourMount).toHaveBeenCalled()
  })

  it('luckyWheelEnabled=false 时不弹转盘并立即放行 GuidedTour', async () => {
    sessionStorage.setItem(JUST_REGISTERED_WHEEL_KEY, '1')
    mocks.getPublicFeatures.mockResolvedValue({
      supportChatEnabled: true,
      inboxEnabled: true,
      luckyWheelEnabled: false,
      luckyWheelOnlyNewUsers: true,
    })

    renderLayout()

    expect(await screen.findByTestId('mock-guided-tour')).toBeInTheDocument()
    expect(screen.queryByTestId('mock-lucky-wheel')).not.toBeInTheDocument()
    expect(sessionStorage.getItem(JUST_REGISTERED_WHEEL_KEY)).toBeNull()
  })

  it('普通未完成引导的登录用户（无刚注册标记）不受阻塞，直接挂载 GuidedTour', async () => {
    const deferredFeatures = createDeferred<PublicFeatureFlags>()
    mocks.getPublicFeatures.mockReturnValue(deferredFeatures.promise)

    renderLayout()

    // 即使功能开关尚未返回，普通新浏览器用户也立即挂载 GuidedTour
    expect(await screen.findByTestId('mock-guided-tour')).toBeInTheDocument()
    expect(screen.queryByTestId('mock-lucky-wheel')).not.toBeInTheDocument()
  })

  it('功能开关接口失败导致 featureConfigLoaded 始终为 false 时，3 秒超时兜底放行 GuidedTour', async () => {
    vi.useFakeTimers()
    sessionStorage.setItem(JUST_REGISTERED_WHEEL_KEY, '1')
    mocks.getPublicFeatures.mockRejectedValue(new Error('network error'))

    renderLayout()

    // 失败后 2.9 秒内仍暂缓引导
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2900)
    })
    expect(screen.queryByTestId('mock-guided-tour')).not.toBeInTheDocument()
    expect(mocks.guidedTourMount).not.toHaveBeenCalled()

    // 超过 3000ms 兜底超时后自动释放阻塞，挂载 GuidedTour
    await act(async () => {
      await vi.advanceTimersByTimeAsync(200)
    })
    // 释放假定时器以便动态懒加载模块解析
    vi.useRealTimers()

    await waitFor(() => {
      expect(screen.getByTestId('mock-guided-tour')).toBeInTheDocument()
    })
    expect(screen.queryByTestId('mock-lucky-wheel')).not.toBeInTheDocument()
  })

  it('已完成引导的老用户点击顶栏 ? 按钮（tourActive=true）仍可随时手动触发 GuidedTour', async () => {
    localStorage.setItem('devknowledge.tour.done.v1', 'done')
    mocks.getPublicFeatures.mockResolvedValue({
      supportChatEnabled: true,
      inboxEnabled: true,
      luckyWheelEnabled: true,
      luckyWheelOnlyNewUsers: true,
    })

    renderLayout()

    await waitFor(() => {
      expect(mocks.getPublicFeatures).toHaveBeenCalledTimes(1)
    })
    expect(screen.queryByTestId('mock-guided-tour')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: '重看使用引导' }))
    expect(await screen.findByTestId('mock-guided-tour')).toBeInTheDocument()
  })
})
