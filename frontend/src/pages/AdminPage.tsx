import { useEffect, useRef, useState } from 'react'
import { Navigate, NavLink, Route, Routes, useLocation } from 'react-router-dom'
import { AdminEvalInboxTab } from '@/components/admin/AdminEvalInboxTab'
import { AdminFeedbackSection } from '@/components/admin/AdminFeedbackSection'
import { AdminOverviewSection } from '@/components/admin/AdminOverviewSection'
import { AdminTracesSection } from '@/components/admin/AdminTracesSection'
import { AdminUsersSection } from '@/components/admin/AdminUsersSection'
import { useAuthStore } from '@/stores/authStore'
import { useNotify } from '@/stores/notify'

const ADMIN_TABS = [
  { to: '/admin', label: '概览', end: true },
  { to: '/admin/users', label: '用户', end: false },
  { to: '/admin/traces', label: '请求与错误', end: false },
  { to: '/admin/feedback', label: '反馈', end: false },
  { to: '/admin/eval-inbox', label: '评测收件箱', end: false },
]

/**
 * 开发者后台壳：温暖纸感下划线 tab 导航 + 子路由。
 * 前端先按登录态与 user.isAdmin 拦截（未登录跳登录页，非管理员直接跳工作台不渲染后台界面）；
 * 后端邮箱白名单仍作为最终强鉴权，收到 403 同样由壳层单次提示并弹回工作台。
 */
export function AdminPage() {
  const location = useLocation()
  const { isAuthenticated, user, isLoading, loadProfile } = useAuthStore()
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
                'px-3.5 py-2.5 text-sm whitespace-nowrap border-b-2 -mb-px transition-colors duration-150',
                isActive
                  ? 'border-[var(--accent-primary)] text-[var(--accent-primary)] font-medium'
                  : 'border-transparent text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:border-[var(--border-strong)]',
              ].join(' ')
            }
          >
            {tab.label}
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
          <Route path="*" element={<Navigate to="/admin" replace />} />
        </Routes>
      </div>
    </div>
  )
}
