import { Component, Suspense, type ReactNode } from 'react'
import { BrowserRouter, Routes, Route, Navigate } from 'react-router-dom'
import { NotifyProvider } from '@/stores/notify'
import { ClientErrorReporter } from '@/components/ClientErrorReporter'
import { isDynamicImportError, lazyWithRetry } from '@/utils/lazyWithRetry'
// 确保在直接访问 /login 等独立路由时也能尽早初始化亮/暗主题 class
import '@/stores/themeStore'

// 壳布局与全路由按需懒加载：访问 / 或 /login 时无需下载 Sidebar / Header / GuidedTour / driver.js
const Layout = lazyWithRetry(() =>
  import('@/components/layout/Layout').then((m) => ({ default: m.Layout }))
)
const LandingPage = lazyWithRetry(() =>
  import('@/pages/LandingPage').then((m) => ({ default: m.LandingPage }))
)
const HomePage = lazyWithRetry(() =>
  import('@/pages/HomePage').then((m) => ({ default: m.HomePage }))
)
const KnowledgePage = lazyWithRetry(() =>
  import('@/pages/KnowledgePage').then((m) => ({ default: m.KnowledgePage }))
)
const DemoPage = lazyWithRetry(() =>
  import('@/pages/DemoPage').then((m) => ({ default: m.DemoPage }))
)
const ConversationPage = lazyWithRetry(() =>
  import('@/pages/ConversationPage').then((m) => ({ default: m.ConversationPage }))
)
const SkillsPage = lazyWithRetry(() =>
  import('@/pages/SkillsPage').then((m) => ({ default: m.SkillsPage }))
)
const KbPage = lazyWithRetry(() => import('@/pages/KbPage').then((m) => ({ default: m.KbPage })))
const WikiPage = lazyWithRetry(() =>
  import('@/pages/WikiPage').then((m) => ({ default: m.WikiPage }))
)
const AdminPage = lazyWithRetry(() =>
  import('@/pages/AdminPage').then((m) => ({ default: m.AdminPage }))
)
const LoginPage = lazyWithRetry(() =>
  import('@/pages/LoginPage').then((m) => ({ default: m.LoginPage }))
)
const SettingsPage = lazyWithRetry(() =>
  import('@/pages/SettingsPage').then((m) => ({ default: m.SettingsPage }))
)
const AiSettings = lazyWithRetry(() =>
  import('@/pages/settings/AiSettings').then((m) => ({ default: m.AiSettings }))
)
const EmbeddingSettings = lazyWithRetry(() =>
  import('@/pages/settings/EmbeddingSettings').then((m) => ({ default: m.EmbeddingSettings }))
)
const RerankerSettings = lazyWithRetry(() =>
  import('@/pages/settings/RerankerSettings').then((m) => ({ default: m.RerankerSettings }))
)
const StorageSettings = lazyWithRetry(() =>
  import('@/pages/settings/StorageSettings').then((m) => ({ default: m.StorageSettings }))
)
const RagMetricsPage = lazyWithRetry(() =>
  import('@/pages/RagMetricsPage').then((m) => ({ default: m.RagMetricsPage }))
)

interface RouteErrorBoundaryState {
  error: unknown
}

/** 顶层路由错误边界：网络中断或资源失效重试耗尽时展示暖纸恢复卡片，避免白屏卡死 */
class RouteErrorBoundary extends Component<{ children: ReactNode }, RouteErrorBoundaryState> {
  state: RouteErrorBoundaryState = { error: null }

  static getDerivedStateFromError(error: unknown): RouteErrorBoundaryState {
    return { error }
  }

  render() {
    if (!this.state.error) return this.props.children

    const isChunkError = isDynamicImportError(this.state.error)
    return (
      <div className="min-h-screen flex items-center justify-center px-5 bg-[var(--surface-canvas)] text-[var(--text-primary)]">
        <div className="w-full max-w-md rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-6 shadow-[var(--shadow-card)] text-center space-y-4">
          <h1 className="font-editorial text-xl font-semibold text-[var(--text-primary)]">
            {isChunkError ? '页面资源已更新或加载受阻' : '页面渲染遇到异常'}
          </h1>
          <p className="text-sm text-[var(--text-secondary)] leading-relaxed">
            {isChunkError
              ? '站点可能刚刚发布了新版本，或当前网络链路出现波动。刷新页面即可加载最新资源。'
              : '请尝试刷新页面恢复；若持续出现，可点击右上角反馈告知我们。'}
          </p>
          <div className="flex items-center justify-center gap-2.5 pt-1">
            <button
              type="button"
              onClick={() => window.location.reload()}
              className="px-4 py-2 rounded-lg text-sm font-medium bg-[var(--accent-primary)] text-[var(--text-inverse)] hover:bg-[var(--accent-primary-hover)] transition-colors cursor-pointer"
            >
              刷新页面
            </button>
            <a
              href="/"
              className="px-4 py-2 rounded-lg text-sm border border-[var(--border-default)] bg-[var(--surface-card)] text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors"
            >
              返回首页
            </a>
          </div>
        </div>
      </div>
    )
  }
}

function RouteFallback() {
  return (
    <div className="flex items-center justify-center min-h-[240px] w-full text-sm text-[var(--text-muted)]">
      <div className="inline-flex items-center gap-2.5">
        <span className="w-2 h-2 rounded-full bg-[var(--accent-primary)]/70 animate-pulse" />
        <span>正在加载页面…</span>
      </div>
    </div>
  )
}

export default function App() {
  return (
    <NotifyProvider>
      <ClientErrorReporter />
      <div className="app-root min-h-screen bg-[var(--surface-canvas)] text-[var(--text-primary)]">
        <RouteErrorBoundary>
          <BrowserRouter>
            <Suspense fallback={<RouteFallback />}>
              <Routes>
                <Route path="/" element={<LandingPage />} />
                <Route path="/login" element={<LoginPage />} />
                <Route element={<Layout />}>
                  <Route path="/workspace" element={<HomePage />} />
                  <Route path="/knowledge" element={<KnowledgePage />} />
                  <Route path="/demos" element={<DemoPage />} />
                  <Route path="/conversations" element={<ConversationPage />} />
                  <Route path="/skills" element={<SkillsPage />} />
                  <Route path="/kb" element={<KbPage />} />
                  <Route path="/wiki" element={<WikiPage />} />
                  <Route path="/admin/*" element={<AdminPage />} />

                  {/* 设置嵌套路由 */}
                  <Route path="/settings" element={<SettingsPage />}>
                    <Route index element={<Navigate to="ai" replace />} />
                    <Route path="ai" element={<AiSettings />} />
                    <Route path="embedding" element={<EmbeddingSettings />} />
                    <Route path="reranker" element={<RerankerSettings />} />
                    <Route path="storage" element={<StorageSettings />} />
                    <Route path="rag-metrics" element={<RagMetricsPage />} />
                  </Route>
                </Route>
              </Routes>
            </Suspense>
          </BrowserRouter>
        </RouteErrorBoundary>
      </div>
    </NotifyProvider>
  )
}
