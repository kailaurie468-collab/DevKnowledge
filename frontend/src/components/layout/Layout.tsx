import { Suspense, useEffect, useRef, useState } from 'react'
import { Outlet, useLocation } from 'react-router-dom'
import { useAuthStore } from '@/stores/authStore'
import { useCommunicationStore } from '@/stores/communicationStore'
import { useFeatureConfigStore } from '@/stores/featureConfigStore'
import { useNotify } from '@/stores/notify'
import { isTourDone, useTourStore } from '@/stores/tourStore'
import { lazyWithRetry } from '@/utils/lazyWithRetry'
import { Header } from './Header'
import { Sidebar } from './Sidebar'

/** 按需懒加载新手引导（避免老用户在普通工作台路由提前下载 driver.js 与 driver.css） */
const GuidedTour = lazyWithRetry(() =>
  import('@/components/tour/GuidedTour').then((m) => ({ default: m.GuidedTour }))
)

/** 按需懒加载站内通信与新人转盘浮层（仅在用户打开时下载对应分包，保持 Layout 轻量） */
const SupportChatWidget = lazyWithRetry(() =>
  import('@/components/communication/SupportChatWidget').then((m) => ({
    default: m.SupportChatWidget,
  }))
)
const InboxDrawer = lazyWithRetry(() =>
  import('@/components/communication/InboxDrawer').then((m) => ({
    default: m.InboxDrawer,
  }))
)
const LuckyWheelModal = lazyWithRetry(() =>
  import('@/components/wheel/LuckyWheelModal').then((m) => ({
    default: m.LuckyWheelModal,
  }))
)

export const JUST_REGISTERED_WHEEL_KEY = 'devknowledge.lucky_wheel.just_registered'
const FEATURE_CONFIG_WAIT_TIMEOUT_MS = 3000

/** 安全检测新注册待弹转盘标记（隐私模式禁用 sessionStorage 时静默返回 false） */
function hasJustRegisteredWheelFlag(): boolean {
  try {
    return sessionStorage.getItem(JUST_REGISTERED_WHEEL_KEY) === '1'
  } catch {
    return false
  }
}

/** 安全清除新注册待弹转盘标记 */
function clearJustRegisteredWheelFlag(): void {
  try {
    sessionStorage.removeItem(JUST_REGISTERED_WHEEL_KEY)
  } catch {
    // 隐私模式禁用 sessionStorage 时静默跳过
  }
}

/**
 * 自管分栏滚动的全高工作台路由前缀（避免与外层 main 产生内外双滚动条）
 */
const FULL_BLEED_PATHS = ['/wiki', '/conversations']

/**
 * 统一单壳布局：左侧燕麦导航栏 + 右侧精简顶栏与石纸主画布
 */
export function Layout() {
  const user = useAuthStore((s) => s.user)
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const tourActive = useTourStore((s) => s.active)
  const luckyWheelEnabled = useFeatureConfigStore((s) => s.luckyWheelEnabled)
  const featureConfigLoaded = useFeatureConfigStore((s) => s.loaded)
  const chatOpen = useCommunicationStore((s) => s.chatOpen)
  const inboxOpen = useCommunicationStore((s) => s.inboxOpen)
  const latestEnvelope = useCommunicationStore((s) => s.latestEnvelope)
  const { notify } = useNotify()
  const location = useLocation()
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)
  const [wheelOpen, setWheelOpen] = useState(false)
  const [pendingRegistrationWheel, setPendingRegistrationWheel] = useState<boolean>(
    () => isAuthenticated && hasJustRegisteredWheelFlag()
  )

  const userId = user?.id ?? null
  const isAdmin = user?.isAdmin === true
  const prevUserIdRef = useRef<string | null>(null)
  const lastNotifiedEnvelopeIdRef = useRef<string | null>(latestEnvelope?.id ?? null)

  // 首次挂载拉取全局功能开关（单飞去重）
  useEffect(() => {
    void useFeatureConfigStore.getState().fetchFeatures()
  }, [])

  // 刷新后 token 还在但 user 丢失（isAdmin 等字段需要重新拉取）
  useEffect(() => {
    if (isAuthenticated && !user) {
      useAuthStore.getState().loadProfile().catch(console.error)
    }
  }, [isAuthenticated, user])

  // 登录态与身份变更时维护实时 WebSocket 通道；登出立即断连清理
  useEffect(() => {
    if (!isAuthenticated) {
      prevUserIdRef.current = null
      useCommunicationStore.getState().disconnectRealtime()
      const timer = window.setTimeout(() => {
        setWheelOpen(false)
        setPendingRegistrationWheel(false)
      }, 0)
      return () => window.clearTimeout(timer)
    }
    if (prevUserIdRef.current && userId && prevUserIdRef.current !== userId) {
      useCommunicationStore.getState().disconnectRealtime()
    }
    if (userId) {
      prevUserIdRef.current = userId
    }
    useCommunicationStore.getState().connectRealtime({ isAdmin })
  }, [isAuthenticated, userId, isAdmin])

  // 离开主壳卸载时释放实时连接
  useEffect(() => {
    return () => {
      useCommunicationStore.getState().disconnectRealtime()
    }
  }, [])

  // 收到实时送达的新信封时弹出温和通知，便于第一时间感知发奖/开发者来信
  useEffect(() => {
    if (!latestEnvelope) {
      lastNotifiedEnvelopeIdRef.current = null
      return
    }
    if (latestEnvelope.id && latestEnvelope.id !== lastNotifiedEnvelopeIdRef.current) {
      lastNotifiedEnvelopeIdRef.current = latestEnvelope.id
      notify(`收到开发者新信封：${latestEnvelope.title}`, 'info')
    }
  }, [latestEnvelope, notify])

  // 监听跨页轻量自定义事件（如 HomePage 横幅）统一唤起幸运转盘弹窗
  useEffect(() => {
    const handleOpenWheel = () => setWheelOpen(true)
    window.addEventListener('devknowledge:open-lucky-wheel', handleOpenWheel)
    return () => window.removeEventListener('devknowledge:open-lucky-wheel', handleOpenWheel)
  }, [])

  // 功能开关加载超时兜底：若 /api/config/features 请求失败导致 loaded 始终未变为 true，
  // 超时后清除 pendingRegistrationWheel，避免新手引导被永久阻塞
  useEffect(() => {
    if (!isAuthenticated || !pendingRegistrationWheel || featureConfigLoaded) return
    const timer = window.setTimeout(() => {
      setPendingRegistrationWheel(false)
    }, FEATURE_CONFIG_WAIT_TIMEOUT_MS)
    return () => window.clearTimeout(timer)
  }, [isAuthenticated, pendingRegistrationWheel, featureConfigLoaded])

  // 新注册用户首次进入工作台：等待功能开关就绪后统一决策弹出转盘或直接放行新手引导
  useEffect(() => {
    if (!isAuthenticated || !featureConfigLoaded || !pendingRegistrationWheel) return
    let cancelled = false
    const timer = window.setTimeout(() => {
      if (cancelled) return
      clearJustRegisteredWheelFlag()
      if (luckyWheelEnabled) {
        setWheelOpen(true)
        setPendingRegistrationWheel(false)
      } else {
        setPendingRegistrationWheel(false)
      }
    }, 0)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [isAuthenticated, featureConfigLoaded, pendingRegistrationWheel, luckyWheelEnabled])

  // 路由切换自动关闭移动端抽屉
  useEffect(() => {
    setMobileMenuOpen(false)
  }, [location.pathname])

  const isFullBleed = FULL_BLEED_PATHS.some(
    (prefix) => location.pathname === prefix || location.pathname.startsWith(`${prefix}/`)
  )
  const tourAutoStartBlocked = pendingRegistrationWheel || wheelOpen || inboxOpen || chatOpen
  const shouldMountTour = tourActive || (isAuthenticated && !isTourDone() && !tourAutoStartBlocked)

  return (
    <div className="h-screen w-screen overflow-hidden flex bg-[var(--surface-canvas)] text-[var(--text-primary)] transition-colors duration-150">
      <Sidebar mobileOpen={mobileMenuOpen} onCloseMobile={() => setMobileMenuOpen(false)} />

      <div className="flex-1 min-w-0 flex flex-col overflow-hidden">
        <Header
          onOpenMobileMenu={() => setMobileMenuOpen(true)}
          onOpenLuckyWheel={() => setWheelOpen(true)}
        />

        <main
          className={
            isFullBleed
              ? 'flex-1 min-h-0 flex flex-col overflow-hidden'
              : 'flex-1 min-h-0 overflow-y-auto px-5 py-6 sm:px-8 sm:py-7'
          }
        >
          <Outlet />
        </main>
      </div>

      {/* 首次使用引导（老用户仅在点击顶栏 ? 按钮时按需加载） */}
      {shouldMountTour && (
        <Suspense fallback={null}>
          <GuidedTour />
        </Suspense>
      )}

      {/* 站内双向客服聊天（按需懒加载） */}
      {isAuthenticated && chatOpen && (
        <Suspense fallback={null}>
          <SupportChatWidget />
        </Suspense>
      )}

      {/* 开发者信封抽屉（按需懒加载） */}
      {isAuthenticated && inboxOpen && (
        <Suspense fallback={null}>
          <InboxDrawer />
        </Suspense>
      )}

      {/* 新人幸运大转盘弹窗（按需懒加载） */}
      {isAuthenticated && wheelOpen && (
        <Suspense fallback={null}>
          <LuckyWheelModal
            open={wheelOpen}
            onClose={() => setWheelOpen(false)}
            onOpenInbox={() => {
              setWheelOpen(false)
              useCommunicationStore.getState().openInbox()
            }}
            onSpinComplete={(result) => {
              window.dispatchEvent(new CustomEvent('devknowledge:lucky-wheel-spun'))
              if (result.won && result.fulfillmentStatus === 'FULFILLED') {
                void useCommunicationStore.getState().refreshCounts(isAdmin)
              }
            }}
          />
        </Suspense>
      )}
    </div>
  )
}
