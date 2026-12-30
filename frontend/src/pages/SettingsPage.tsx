import { Link, NavLink, Outlet, useLocation } from 'react-router-dom'
import { FiSettings } from 'react-icons/fi'
import { useAuthStore } from '@/stores/authStore'
import { Button, Card } from '@/components/ui'

const SETTINGS_TABS = [
  { to: '/settings/ai', label: 'AI 服务' },
  { to: '/settings/embedding', label: 'Embedding' },
  { to: '/settings/reranker', label: 'Reranker' },
  { to: '/settings/storage', label: '数据存储' },
  { to: '/settings/rag-metrics', label: 'RAG 指标' },
]

export function SettingsPage() {
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const location = useLocation()

  // RAG 指标页包含宽表与趋势图，适度放宽至 1040px
  const isMetrics = location.pathname.startsWith('/settings/rag-metrics')
  const containerWidth = isMetrics ? 'max-w-[1040px]' : 'max-w-[920px]'

  if (!isAuthenticated) {
    return (
      <div className="max-w-[520px] mx-auto pt-12 animate-editorial-in">
        <Card padding="lg" className="text-center space-y-4">
          <div className="w-11 h-11 mx-auto rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-[var(--text-secondary)]">
            <FiSettings className="w-5 h-5" />
          </div>
          <div>
            <h1 className="font-editorial text-xl font-semibold text-[var(--text-primary)]">
              设置
            </h1>
            <p className="mt-1.5 text-sm text-[var(--text-secondary)]">
              请先登录后配置 AI 服务、向量模型、存储选项与检索指标
            </p>
          </div>
          <Link
            to="/login"
            state={{ from: location.pathname + location.search }}
            className="inline-block"
          >
            <Button variant="primary" size="md">
              前往登录
            </Button>
          </Link>
        </Card>
      </div>
    )
  }

  return (
    <div className={`${containerWidth} mx-auto space-y-6 animate-editorial-in`}>
      <div>
        <h1 className="font-editorial text-2xl font-semibold text-[var(--text-primary)]">
          设置
        </h1>
        <p className="mt-1 text-sm text-[var(--text-secondary)]">
          管理模型服务凭证、向量与重排配置、本地存储策略及 RAG 检索质量
        </p>
      </div>

      {/* 精致纸感水平下划线导航 */}
      <nav
        aria-label="设置分类"
        className="flex items-center gap-1 overflow-x-auto border-b border-[var(--border-subtle)] -mb-1"
      >
        {SETTINGS_TABS.map(tab => (
          <NavLink
            key={tab.to}
            to={tab.to}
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
        <Outlet />
      </div>
    </div>
  )
}
