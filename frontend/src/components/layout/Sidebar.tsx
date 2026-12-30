import { useState, useEffect, type ComponentType } from 'react'
import { Link, NavLink, useLocation, useNavigate } from 'react-router-dom'
import {
  FiArrowUpRight,
  FiChevronDown,
  FiChevronsLeft,
  FiChevronsRight,
  FiCode,
  FiCompass,
  FiDatabase,
  FiGitBranch,
  FiHome,
  FiLayers,
  FiLogIn,
  FiLogOut,
  FiMessageSquare,
  FiSearch,
  FiSettings,
  FiShield,
  FiX,
} from 'react-icons/fi'
import { useAuthStore } from '@/stores/authStore'

interface NavItem {
  to: string
  label: string
  icon: ComponentType<{ className?: string; strokeWidth?: number }>
  end?: boolean
}

interface NavGroup {
  label: string
  items: NavItem[]
}

const NAV_GROUPS: NavGroup[] = [
  {
    label: '工作台',
    items: [
      { to: '/workspace', label: '工作台首页', icon: FiHome, end: true },
      { to: '/demos', label: 'Demo 生成', icon: FiCode },
      { to: '/conversations', label: '多轮对话', icon: FiMessageSquare },
      { to: '/skills', label: 'Skills 构建', icon: FiLayers },
    ],
  },
  {
    label: '知识资产',
    items: [
      { to: '/knowledge', label: '知识搜索', icon: FiSearch },
      { to: '/kb', label: '知识库', icon: FiDatabase },
      { to: '/wiki', label: 'Wiki 图谱', icon: FiGitBranch },
    ],
  },
]

const SETTINGS_CHILDREN = [
  { to: '/settings/ai', label: 'AI 服务配置' },
  { to: '/settings/embedding', label: 'Embedding AI' },
  { to: '/settings/reranker', label: 'Reranker AI' },
  { to: '/settings/storage', label: '数据存储' },
  { to: '/settings/rag-metrics', label: 'RAG 指标' },
]

const SIDEBAR_COLLAPSED_KEY = 'devknowledge.sidebar.collapsed'

export interface SidebarProps {
  mobileOpen?: boolean
  onCloseMobile?: () => void
}

/** 温暖克制几何品牌标识 */
function BrandMark() {
  return (
    <span
      className="w-7 h-7 rounded-lg bg-[var(--accent-primary)] text-[var(--text-inverse)] inline-flex items-center justify-center shrink-0 shadow-[var(--shadow-card)]"
      aria-hidden="true"
    >
      <svg className="w-4 h-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={2}>
        <path
          strokeLinecap="round"
          strokeLinejoin="round"
          d="M4 6.5C4 5.67 4.67 5 5.5 5H11c1.66 0 3 1.34 3 3v11c-.9-.6-2-1-3.2-1H5.5A1.5 1.5 0 014 16.5v-10z"
        />
        <path
          strokeLinecap="round"
          strokeLinejoin="round"
          d="M20 6.5c0-.83-.67-1.5-1.5-1.5H14c-1.66 0-3 1.34-3 3v11c.9-.6 2-1 3.2-1h4.3c.83 0 1.5-.67 1.5-1.5v-10z"
        />
      </svg>
    </span>
  )
}

export function Sidebar({ mobileOpen = false, onCloseMobile }: SidebarProps) {
  const location = useLocation()
  const navigate = useNavigate()
  const user = useAuthStore((s) => s.user)
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const logout = useAuthStore((s) => s.logout)
  const isAdmin = user?.isAdmin === true
  const isSettingsActive = location.pathname.startsWith('/settings')

  const [collapsed, setCollapsed] = useState<boolean>(() => {
    try {
      return localStorage.getItem(SIDEBAR_COLLAPSED_KEY) === 'true'
    } catch {
      return false
    }
  })

  const [settingsOpen, setSettingsOpen] = useState(isSettingsActive)

  useEffect(() => {
    if (isSettingsActive) setSettingsOpen(true)
  }, [isSettingsActive])

  const toggleCollapsed = () => {
    setCollapsed((prev) => {
      const next = !prev
      try {
        localStorage.setItem(SIDEBAR_COLLAPSED_KEY, String(next))
      } catch {
        // 忽略无痕模式存储限制
      }
      return next
    })
  }

  const displayName = user?.displayName || user?.email || '未登录'
  const userInitial = (user?.displayName || user?.email || 'U').trim().charAt(0).toUpperCase()

  const handleSettingsClick = () => {
    if (collapsed) {
      navigate('/settings/ai')
    } else {
      setSettingsOpen((prev) => !prev)
    }
  }

  const sidebarInner = (isMobileDrawer: boolean) => {
    const isNarrow = !isMobileDrawer && collapsed

    return (
      <div className="flex flex-col h-full bg-[var(--surface-sidebar)] text-[var(--text-primary)] select-none">
        {/* 顶部品牌栏（与 48px Header 水平对齐） */}
        <div
          className={`h-12 shrink-0 flex items-center border-b border-[var(--border-subtle)] ${
            isNarrow ? 'justify-center px-2' : 'justify-between px-4'
          }`}
        >
          {!isNarrow && (
            <Link
              to="/"
              title="返回技术展示页"
              onClick={onCloseMobile}
              className="flex items-center gap-2.5 min-w-0 group"
            >
              <BrandMark />
              <span className="font-editorial text-[16.5px] font-semibold tracking-[-0.02em] text-[var(--text-primary)] truncate">
                DevKnowledge
              </span>
            </Link>
          )}

          {isMobileDrawer ? (
            <button
              type="button"
              onClick={onCloseMobile}
              aria-label="关闭侧边导航"
              className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
            >
              <FiX className="w-[18px] h-[18px]" strokeWidth={1.75} />
            </button>
          ) : (
            <button
              type="button"
              onClick={toggleCollapsed}
              title={isNarrow ? '展开侧边栏' : '收起侧边栏'}
              aria-label={isNarrow ? '展开侧边栏' : '收起侧边栏'}
              className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
            >
              {isNarrow ? (
                <FiChevronsRight className="w-[17px] h-[17px]" strokeWidth={1.75} />
              ) : (
                <FiChevronsLeft className="w-[17px] h-[17px]" strokeWidth={1.75} />
              )}
            </button>
          )}
        </div>

        {/* 主导航分组区 */}
        <nav className="flex-1 overflow-y-auto px-2.5 py-4 space-y-5">
          {NAV_GROUPS.map((group) => (
            <div key={group.label}>
              {!isNarrow && (
                <div className="px-2.5 mb-1.5 text-[11px] font-medium tracking-[0.04em] text-[var(--text-muted)]">
                  {group.label}
                </div>
              )}
              <div className="space-y-0.5">
                {group.items.map(({ to, label, icon: Icon, end }) => (
                  <NavLink
                    key={to}
                    to={to}
                    end={end}
                    title={isNarrow ? label : undefined}
                    onClick={onCloseMobile}
                    className={({ isActive }) =>
                      [
                        'group relative flex items-center rounded-lg text-[13.5px] transition-colors duration-150 ease-[var(--ease-editorial)]',
                        isNarrow ? 'justify-center px-2 py-2.5' : 'gap-2.5 px-2.5 py-2',
                        isActive
                          ? 'bg-[var(--surface-active)] text-[var(--text-primary)] font-medium'
                          : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]',
                      ].join(' ')
                    }
                  >
                    {({ isActive }) => (
                      <>
                        {isActive && !isNarrow && (
                          <span
                            className="absolute left-0 top-2 bottom-2 w-[2.5px] rounded-full bg-[var(--accent-primary)]"
                            aria-hidden="true"
                          />
                        )}
                        <Icon
                          className={`w-[18px] h-[18px] shrink-0 transition-colors ${
                            isActive
                              ? 'text-[var(--accent-primary)]'
                              : 'text-[var(--text-muted)] group-hover:text-[var(--text-primary)]'
                          }`}
                          strokeWidth={1.75}
                        />
                        {!isNarrow && <span className="truncate">{label}</span>}
                      </>
                    )}
                  </NavLink>
                ))}
              </div>
            </div>
          ))}

          {/* 系统分组：设置（含子项） + 管理员后台 */}
          <div>
            {!isNarrow && (
              <div className="px-2.5 mb-1.5 text-[11px] font-medium tracking-[0.04em] text-[var(--text-muted)]">
                系统
              </div>
            )}

            <div className="space-y-0.5">
              <button
                type="button"
                onClick={handleSettingsClick}
                title={isNarrow ? '设置' : undefined}
                className={[
                  'group relative w-full flex items-center rounded-lg text-[13.5px] transition-colors duration-150 ease-[var(--ease-editorial)] cursor-pointer',
                  isNarrow ? 'justify-center px-2 py-2.5' : 'gap-2.5 px-2.5 py-2 text-left',
                  isSettingsActive
                    ? 'bg-[var(--surface-active)] text-[var(--text-primary)] font-medium'
                    : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]',
                ].join(' ')}
              >
                {isSettingsActive && !isNarrow && (
                  <span
                    className="absolute left-0 top-2 bottom-2 w-[2.5px] rounded-full bg-[var(--accent-primary)]"
                    aria-hidden="true"
                  />
                )}
                <FiSettings
                  className={`w-[18px] h-[18px] shrink-0 ${
                    isSettingsActive
                      ? 'text-[var(--accent-primary)]'
                      : 'text-[var(--text-muted)] group-hover:text-[var(--text-primary)]'
                  }`}
                  strokeWidth={1.75}
                />
                {!isNarrow && (
                  <>
                    <span className="flex-1 truncate">系统设置</span>
                    <FiChevronDown
                      className={`w-3.5 h-3.5 text-[var(--text-muted)] transition-transform duration-150 ${
                        settingsOpen ? 'rotate-0' : '-rotate-90'
                      }`}
                    />
                  </>
                )}
              </button>

              {!isNarrow && settingsOpen && (
                <div className="pl-7 pr-1 pt-0.5 space-y-0.5">
                  {SETTINGS_CHILDREN.map(({ to, label }) => (
                    <NavLink
                      key={to}
                      to={to}
                      onClick={onCloseMobile}
                      className={({ isActive }) =>
                        [
                          'block px-2.5 py-1.5 rounded-md text-[12.5px] transition-colors duration-150',
                          isActive
                            ? 'bg-[var(--surface-active)]/80 text-[var(--accent-primary)] font-medium'
                            : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]',
                        ].join(' ')
                      }
                    >
                      {label}
                    </NavLink>
                  ))}
                </div>
              )}

              {isAdmin && (
                <NavLink
                  to="/admin"
                  title={isNarrow ? '管理后台' : undefined}
                  onClick={onCloseMobile}
                  className={({ isActive }) =>
                    [
                      'group relative flex items-center rounded-lg text-[13.5px] transition-colors duration-150 ease-[var(--ease-editorial)]',
                      isNarrow ? 'justify-center px-2 py-2.5' : 'gap-2.5 px-2.5 py-2',
                      isActive
                        ? 'bg-[var(--surface-active)] text-[var(--text-primary)] font-medium'
                        : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]',
                    ].join(' ')
                  }
                >
                  {({ isActive }) => (
                    <>
                      {isActive && !isNarrow && (
                        <span
                          className="absolute left-0 top-2 bottom-2 w-[2.5px] rounded-full bg-[var(--accent-primary)]"
                          aria-hidden="true"
                        />
                      )}
                      <FiShield
                        className={`w-[18px] h-[18px] shrink-0 ${
                          isActive
                            ? 'text-[var(--accent-primary)]'
                            : 'text-[var(--text-muted)] group-hover:text-[var(--text-primary)]'
                        }`}
                        strokeWidth={1.75}
                      />
                      {!isNarrow && <span className="truncate">管理后台</span>}
                    </>
                  )}
                </NavLink>
              )}
            </div>
          </div>
        </nav>

        {/* 底部技术展示页入口与用户区 */}
        <div className="shrink-0 border-t border-[var(--border-subtle)] p-2.5 space-y-1.5">
          <Link
            to="/"
            onClick={onCloseMobile}
            title={isNarrow ? '技术展示页' : '回到独立前沿技术展示页'}
            className={`group flex items-center rounded-lg text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--accent-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 ${
              isNarrow ? 'justify-center p-2' : 'justify-between gap-2 px-2.5 py-1.5'
            }`}
          >
            <span className="inline-flex items-center gap-2 min-w-0">
              <FiCompass
                className="w-[16px] h-[16px] shrink-0 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] transition-colors"
                strokeWidth={1.75}
              />
              {!isNarrow && <span className="truncate">技术展示页</span>}
            </span>
            {!isNarrow && (
              <FiArrowUpRight className="w-3.5 h-3.5 shrink-0 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] transition-colors" />
            )}
          </Link>

          {isAuthenticated ? (
            <div
              className={`flex items-center rounded-lg px-2 py-1.5 ${
                isNarrow ? 'justify-center' : 'gap-2.5'
              }`}
            >
              <span
                className="w-7 h-7 rounded-full bg-[var(--surface-active)] border border-[var(--border-default)] text-[var(--text-primary)] text-xs font-medium inline-flex items-center justify-center shrink-0"
                title={displayName}
              >
                {userInitial}
              </span>
              {!isNarrow && (
                <>
                  <div className="min-w-0 flex-1">
                    <div className="text-xs font-medium text-[var(--text-primary)] truncate">
                      {displayName}
                    </div>
                    {user?.displayName && user?.email && (
                      <div className="text-[11px] text-[var(--text-muted)] truncate">
                        {user.email}
                      </div>
                    )}
                  </div>
                  <button
                    type="button"
                    onClick={logout}
                    title="退出登录"
                    aria-label="退出登录"
                    className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer shrink-0"
                  >
                    <FiLogOut className="w-[15px] h-[15px]" strokeWidth={1.75} />
                  </button>
                </>
              )}
            </div>
          ) : (
            <Link
              to="/login"
              state={{ from: location.pathname + location.search }}
              onClick={onCloseMobile}
              title={isNarrow ? '登录 / 注册' : undefined}
              className={`flex items-center rounded-lg text-xs font-medium text-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)] transition-colors duration-150 ${
                isNarrow ? 'justify-center p-2' : 'gap-2 px-2.5 py-2'
              }`}
            >
              <FiLogIn className="w-[16px] h-[16px] shrink-0" strokeWidth={1.75} />
              {!isNarrow && <span>登录 / 注册</span>}
            </Link>
          )}
        </div>
      </div>
    )
  }

  return (
    <>
      {/* 桌面端固定侧边栏 */}
      <aside
        data-tour="sidebar"
        className={`hidden lg:flex shrink-0 flex-col border-r border-[var(--border-subtle)] transition-[width] duration-150 ease-[var(--ease-editorial)] ${
          collapsed ? 'w-[64px]' : 'w-[240px]'
        }`}
      >
        {sidebarInner(false)}
      </aside>

      {/* 移动端抽屉侧边栏 */}
      {mobileOpen && (
        <div
          className="fixed inset-0 z-[180] lg:hidden flex bg-black/35 dark:bg-black/55 backdrop-blur-[1px]"
          onMouseDown={onCloseMobile}
        >
          <aside
            className="w-[240px] max-w-[82vw] h-full border-r border-[var(--border-default)] shadow-[var(--shadow-popover)]"
            onMouseDown={(e) => e.stopPropagation()}
          >
            {sidebarInner(true)}
          </aside>
        </div>
      )}
    </>
  )
}
