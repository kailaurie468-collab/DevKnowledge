import { useEffect, useState } from 'react'
import { Outlet, useLocation } from 'react-router-dom'
import { useAuthStore } from '@/stores/authStore'
import { GuidedTour } from '@/components/tour/GuidedTour'
import { Header } from './Header'
import { Sidebar } from './Sidebar'

/**
 * 自管分栏滚动的全高工作台路由前缀（避免与外层 main 产生内外双滚动条）
 */
const FULL_BLEED_PATHS = ['/wiki', '/conversations']

/**
 * 统一单壳布局：左侧燕麦导航栏 + 右侧精简顶栏与石纸主画布
 */
export function Layout() {
  const { user, isAuthenticated } = useAuthStore()
  const location = useLocation()
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)

  // 刷新后 token 还在但 user 丢失（isAdmin 等字段需要重新拉取）
  useEffect(() => {
    if (isAuthenticated && !user) {
      useAuthStore.getState().loadProfile().catch(console.error)
    }
  }, [isAuthenticated, user])

  // 路由切换自动关闭移动端抽屉
  useEffect(() => {
    setMobileMenuOpen(false)
  }, [location.pathname])

  const isFullBleed = FULL_BLEED_PATHS.some(
    (prefix) => location.pathname === prefix || location.pathname.startsWith(`${prefix}/`)
  )

  return (
    <div className="h-screen w-screen overflow-hidden flex bg-[var(--surface-canvas)] text-[var(--text-primary)] transition-colors duration-150">
      <Sidebar mobileOpen={mobileMenuOpen} onCloseMobile={() => setMobileMenuOpen(false)} />

      <div className="flex-1 min-w-0 flex flex-col overflow-hidden">
        <Header onOpenMobileMenu={() => setMobileMenuOpen(true)} />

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

      {/* 首次使用引导 */}
      <GuidedTour />
    </div>
  )
}
