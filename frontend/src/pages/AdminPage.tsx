import { Suspense, useEffect, useRef, useState } from 'react'
import { Navigate, NavLink, Route, Routes, useLocation } from 'react-router-dom'
import { AdminEvalInboxTab } from '@/components/admin/AdminEvalInboxTab'
import { AdminFeedbackSection } from '@/components/admin/AdminFeedbackSection'
import { AdminOverviewSection } from '@/components/admin/AdminOverviewSection'
import { AdminTracesSection } from '@/components/admin/AdminTracesSection'
import { AdminUsersSection } from '@/components/admin/AdminUsersSection'
import { useAuthStore } from '@/stores/authStore'
import { useCommunicationStore } from '@/stores/communicationStore'
import { useNotify } from '@/stores/notify'
import { lazyWithRetry } from '@/utils/lazyWithRetry'

/** 新增运维子模块按需懒加载，避免拉重后台首屏主包 */
const AdminRuntimeConfigSection = lazyWithRetry(() =>
  import('@/components/admin/AdminRuntimeConfigSection').then((m) => ({
    default: m.AdminRuntimeConfigSection,
  }))
)
const AdminChatInboxSection = lazyWithRetry(() =>
  import('@/components/admin/AdminChatInboxSection').then((m) => ({
    default: m.AdminChatInboxSection,
  }))
)
const AdminLuckyWheelSection = lazyWithRetry(() =>
  import('@/components/admin/AdminLuckyWheelSection').then((m) => ({
    default: m.AdminLuckyWheelSection,
  }))
)

const ADMIN_TABS = [
  { key: 'overview', to: '/admin', label: '概览', end: true },
  { key: 'users', to: '/admin/users', label: '用户', end: false },
  { key: 'traces', to: '/admin/traces', label: '请求与错误', end: false },
  { key: 'feedback', to: '/admin/feedback', label: '反馈', end: false },
  { key: 'eval-inbox', to: '/admin/eval-inbox', label: '评测收件箱', end: false },
  { key: 'configs', to: '/admin/configs', label: '运行配置', end: false },
  { key: 'comm', to: '/admin/comm', label: '站内通信', end: false },
  { key: 'wheel', to: '/admin/wheel', label: '幸运转盘', end: false },
]

const SECTION_FALLBACK = (
  <div className="flex items-center justify-center min-h-[200px] w-full text-sm text-[var(--text-muted)]">
    正在加载模块…
  </div>
)

/**
 * 开发者后台壳：温暖纸感下划线 tab 导航 + 子路由。
 * 前端先按登录态与 user.isAdmin 拦截（未登录跳登录页，非管理员直接跳工作台不渲染后台界面）；
 * 后端邮箱白名单仍作为最终强鉴权，收到 403 同样由壳层单次提示并弹回工作台。
 */
export function AdminPage() {
  const location = useLocation()
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const user = useAuthStore((s) => s.user)
  const isLoading = useAuthStore((s) => s.isLoading)
  const loadProfile = useAuthStore((s) => s.loadProfile)
  const adminChatUnreadCount = useCommunicationStore((s) => s.adminChatUnreadCount)
  const { notify } = useNotify()
  const [accessDenied, setAccessDenied] = useState(false)
  const notifiedRef = useRef(false)

  // 直接刷新 /admin 时确保用户信息已拉取完毕再渲染子页面
  useEffect(() => {
    if (isAuthenticated && !user && !isLoading) {
      void loadProfile()
    }
  }, [isAuthenticated, user, isLoading, loadProfile])

  // 子区块收到 403 时通知到壳统一处理（避免每个子组件重复弹窗）
  useEffect(() => {
    const handler = () => setAccessDenied(true)
    window.addEventListener('admin-access-denied', handler)
    return () => window.removeEventListener('admin-access-denied', handler)
  }, [])

  const isForbidden = accessDenied || (user !== null && !user.isAdmin)

  useEffect(() => {
    if (isForbidden && !notifiedRef.current) {
      notifiedRef.current = true
      notify('仅开发者管理员可访问后台', 'warning')
    }
  }, [isForbidden, notify])

  if (!isAuthenticated) {
    return <Navigate to="/login" state={{ from: location.pathname + location.search }} replace />
  }

  if (isForbidden) {
    return <Navigate to="/workspace" replace />
  }

  // 用户信息仍在拉取中，先不渲染后台壳与子组件，避免普通用户看到后台界面或触发无效 403 请求
  if (!user) {
    return (
      <div className="flex items-center justify-center min-h-[240px] w-full text-sm text-[var(--text-muted)]">
        正在校验访问权限…
      </div>
    )
  }

  return (
    <div className="max-w-[1160px] mx-auto space-y-6 animate-editorial-in">
      <div>
        <h1 className="font-editorial text-2xl font-semibold text-[var(--text-primary)]">
          开发者后台
        </h1>
        <p className="mt-1 text-sm text-[var(--text-secondary)]">
          请求链路、异常堆栈、用户用量与反馈状态概览
        </p>
      </div>

      {/* 后台内水平下划线导航 */}
      <nav
        aria-label="开发者后台分类"
        className="flex items-center gap-1 overflow-x-auto border-b border-[var(--border-subtle)] -mb-1"
      >
        {ADMIN_TABS.map(tab => (
          <NavLink
            key={tab.to}
            to={tab.to}
            end={tab.end}
            className={({ isActive }) =>
              [
                'inline-flex items-center gap-1.5 px-3.5 py-2.5 text-sm whitespace-nowrap border-b-2 -mb-px transition-colors duration-150',
                isActive
                  ? 'border-[var(--accent-primary)] text-[var(--accent-primary)] font-medium'
                  : 'border-transparent text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:border-[var(--border-strong)]',
              ].join(' ')
            }
          >
            <span>{tab.label}</span>
            {tab.key === 'comm' && adminChatUnreadCount > 0 && (
              <span
                aria-label={`${adminChatUnreadCount} 条未读站内消息`}
                className="inline-flex items-center justify-center min-w-[18px] h-[18px] px-1.5 rounded-full bg-[var(--accent-primary)] text-[var(--text-inverse)] text-[11px] font-medium leading-none tabular-nums"
              >
                {adminChatUnreadCount > 99 ? '99+' : adminChatUnreadCount}
              </span>
            )}
          </NavLink>
        ))}
      </nav>

      <div className="pt-1">
        <Routes>
          <Route index element={<AdminOverviewSection />} />
          <Route path="users" element={<AdminUsersSection />} />
          <Route path="traces" element={<AdminTracesSection />} />
          <Route path="feedback" element={<AdminFeedbackSection />} />
          <Route path="eval-inbox" element={<AdminEvalInboxTab />} />
          <Route
            path="configs"
            element={
              <Suspense fallback={SECTION_FALLBACK}>
                <AdminRuntimeConfigSection />
              </Suspense>
            }
          />
          <Route
            path="comm"
            element={
              <Suspense fallback={SECTION_FALLBACK}>
                <AdminChatInboxSection />
              </Suspense>
            }
          />
          <Route
            path="wheel"
            element={
              <Suspense fallback={SECTION_FALLBACK}>
                <AdminLuckyWheelSection />
              </Suspense>
            }
          />
          <Route path="*" element={<Navigate to="/admin" replace />} />
        </Routes>
      </div>
    </div>
  )
}
