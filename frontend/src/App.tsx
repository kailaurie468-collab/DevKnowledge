import { lazy, Suspense } from 'react'
import { BrowserRouter, Routes, Route, Navigate } from 'react-router-dom'
import { NotifyProvider } from '@/stores/notify'
import { ClientErrorReporter } from '@/components/ClientErrorReporter'
// 确保在直接访问 /login 等独立路由时也能尽早初始化亮/暗主题 class
import '@/stores/themeStore'

// 壳布局与全路由按需懒加载：访问 / 或 /login 时无需下载 Sidebar / Header / GuidedTour / driver.js
const Layout = lazy(() =>
  import('@/components/layout/Layout').then((m) => ({ default: m.Layout }))
)
const LandingPage = lazy(() =>
  import('@/pages/LandingPage').then((m) => ({ default: m.LandingPage }))
)
const HomePage = lazy(() => import('@/pages/HomePage').then((m) => ({ default: m.HomePage })))
const KnowledgePage = lazy(() =>
  import('@/pages/KnowledgePage').then((m) => ({ default: m.KnowledgePage }))
)
const DemoPage = lazy(() => import('@/pages/DemoPage').then((m) => ({ default: m.DemoPage })))
const ConversationPage = lazy(() =>
  import('@/pages/ConversationPage').then((m) => ({ default: m.ConversationPage }))
)
const SkillsPage = lazy(() =>
  import('@/pages/SkillsPage').then((m) => ({ default: m.SkillsPage }))
)
const KbPage = lazy(() => import('@/pages/KbPage').then((m) => ({ default: m.KbPage })))
const WikiPage = lazy(() => import('@/pages/WikiPage').then((m) => ({ default: m.WikiPage })))
const AdminPage = lazy(() => import('@/pages/AdminPage').then((m) => ({ default: m.AdminPage })))
const LoginPage = lazy(() => import('@/pages/LoginPage').then((m) => ({ default: m.LoginPage })))
const SettingsPage = lazy(() =>
  import('@/pages/SettingsPage').then((m) => ({ default: m.SettingsPage }))
)
const AiSettings = lazy(() =>
  import('@/pages/settings/AiSettings').then((m) => ({ default: m.AiSettings }))
)
const EmbeddingSettings = lazy(() =>
  import('@/pages/settings/EmbeddingSettings').then((m) => ({ default: m.EmbeddingSettings }))
)
const RerankerSettings = lazy(() =>
  import('@/pages/settings/RerankerSettings').then((m) => ({ default: m.RerankerSettings }))
)
const StorageSettings = lazy(() =>
  import('@/pages/settings/StorageSettings').then((m) => ({ default: m.StorageSettings }))
)
const RagMetricsPage = lazy(() =>
  import('@/pages/RagMetricsPage').then((m) => ({ default: m.RagMetricsPage }))
)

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
      </div>
    </NotifyProvider>
  )
}
