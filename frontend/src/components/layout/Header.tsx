import { useEffect, useRef, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import {
  FiGift,
  FiHelpCircle,
  FiLogOut,
  FiMail,
  FiMenu,
  FiMessageCircle,
  FiSettings,
} from 'react-icons/fi'
import { useAuthStore } from '@/stores/authStore'
import { useCommunicationStore } from '@/stores/communicationStore'
import { useFeatureConfigStore } from '@/stores/featureConfigStore'
import { useTourStore } from '@/stores/tourStore'
import { ThemeToggle } from '@/components/effects/ThemeToggle'
import { FeedbackDialog } from '@/components/FeedbackDialog'

interface BreadcrumbMeta {
  group?: string
  title: string
}

function resolveBreadcrumb(pathname: string): BreadcrumbMeta {
  if (pathname === '/workspace' || pathname === '/workspace/') return { title: '工作台概览' }
  if (pathname.startsWith('/demos')) return { group: '工作台', title: 'Demo 生成' }
  if (pathname.startsWith('/conversations')) return { group: '工作台', title: '多轮对话' }
  if (pathname.startsWith('/skills')) return { group: '工作台', title: 'Skills 构建' }
  if (pathname.startsWith('/knowledge')) return { group: '知识资产', title: '知识搜索' }
  if (pathname.startsWith('/kb')) return { group: '知识资产', title: '知识库' }
  if (pathname.startsWith('/wiki')) return { group: '知识资产', title: 'Wiki 知识图谱' }
  if (pathname === '/settings/ai') return { group: '系统设置', title: 'AI 服务配置' }
  if (pathname === '/settings/embedding') return { group: '系统设置', title: 'Embedding AI' }
  if (pathname === '/settings/reranker') return { group: '系统设置', title: 'Reranker AI' }
  if (pathname === '/settings/storage') return { group: '系统设置', title: '数据存储' }
  if (pathname === '/settings/rag-metrics') return { group: '系统设置', title: 'RAG 指标' }
  if (pathname.startsWith('/settings')) return { group: '系统设置', title: '偏好与服务' }
  if (pathname.startsWith('/admin')) return { group: '系统管理', title: '运维后台' }
  return { title: 'DevKnowledge' }
}

export interface HeaderProps {
  onOpenMobileMenu?: () => void
  onOpenLuckyWheel?: () => void
}

/**
 * 精简 48px 顶栏：页面面包屑、Guided Tour 引导、反馈、站内通信、主题与快捷操作
 */
export function Header({ onOpenMobileMenu, onOpenLuckyWheel }: HeaderProps) {
  const user = useAuthStore((s) => s.user)
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const logout = useAuthStore((s) => s.logout)
  const supportChatEnabled = useFeatureConfigStore((s) => s.supportChatEnabled)
  const inboxEnabled = useFeatureConfigStore((s) => s.inboxEnabled)
  const luckyWheelEnabled = useFeatureConfigStore((s) => s.luckyWheelEnabled)
  const chatUnreadCount = useCommunicationStore((s) => s.chatUnreadCount)
  const inboxUnreadCount = useCommunicationStore((s) => s.inboxUnreadCount)
  const location = useLocation()
  const [menuOpen, setMenuOpen] = useState(false)
  const menuRef = useRef<HTMLDivElement>(null)

  const breadcrumb = resolveBreadcrumb(location.pathname)
  const userInitial = (user?.displayName || user?.email || 'U').trim().charAt(0).toUpperCase()

  useEffect(() => {
    if (!menuOpen) return
    const handleOutside = (e: MouseEvent) => {
      if (menuRef.current && !menuRef.current.contains(e.target as Node)) {
        setMenuOpen(false)
      }
    }
    document.addEventListener('mousedown', handleOutside)
    return () => document.removeEventListener('mousedown', handleOutside)
  }, [menuOpen])

  return (
    <header className="h-12 shrink-0 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]/90 backdrop-blur-sm px-4 sm:px-6 flex items-center justify-between gap-3 relative z-20 transition-colors duration-150">
      {/* 左侧：移动端菜单按钮 + 当前页轻面包屑 */}
      <div className="flex items-center gap-2.5 min-w-0">
        {onOpenMobileMenu && (
          <button
            type="button"
            onClick={onOpenMobileMenu}
            aria-label="打开导航菜单"
            className="lg:hidden p-1.5 -ml-1 rounded-lg text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
          >
            <FiMenu className="w-[18px] h-[18px]" strokeWidth={1.75} />
          </button>
        )}

        <nav aria-label="当前位置" className="flex items-center gap-1.5 text-sm min-w-0">
          {breadcrumb.group && (
            <>
              <span className="text-[var(--text-muted)] hidden sm:inline shrink-0">
                {breadcrumb.group}
              </span>
              <span className="text-[var(--border-strong)] hidden sm:inline shrink-0">/</span>
            </>
          )}
          <span className="font-medium text-[var(--text-primary)] truncate">
            {breadcrumb.title}
          </span>
        </nav>
      </div>

      {/* 右侧：主题切换 + 引导 + 反馈 + 用户 */}
      <div className="flex items-center gap-1.5 sm:gap-2 shrink-0">
        <ThemeToggle />

        {/* 引导重看入口 */}
        <button
          type="button"
          onClick={() => useTourStore.getState().start(location.pathname)}
          title="重看使用引导"
          aria-label="重看使用引导"
          className="p-1.5 rounded-lg text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
        >
          <FiHelpCircle className="w-[17px] h-[17px]" strokeWidth={1.75} />
        </button>

        <FeedbackDialog />

        {isAuthenticated && supportChatEnabled && (
          <button
            type="button"
            onClick={() => useCommunicationStore.getState().toggleChat()}
            title="联系开发者"
            aria-label="联系开发者"
            className="relative p-1.5 rounded-lg text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
          >
            <FiMessageCircle className="w-[17px] h-[17px]" strokeWidth={1.75} />
            {chatUnreadCount > 0 && (
              <span
                aria-label={`${chatUnreadCount} 条未读消息`}
                className="absolute -top-0.5 -right-0.5 min-w-[16px] h-4 px-1 rounded-full bg-[var(--accent-primary)] text-[var(--text-inverse)] text-[10px] font-semibold leading-none inline-flex items-center justify-center tabular-nums ring-2 ring-[var(--surface-elevated)]"
              >
                {chatUnreadCount > 99 ? '99+' : chatUnreadCount}
              </span>
            )}
          </button>
        )}

        {isAuthenticated && inboxEnabled && (
          <button
            type="button"
            onClick={() => useCommunicationStore.getState().toggleInbox()}
            title="开发者信封"
            aria-label="开发者信封"
            className="relative p-1.5 rounded-lg text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
          >
            <FiMail className="w-[17px] h-[17px]" strokeWidth={1.75} />
            {inboxUnreadCount > 0 && (
              <span
                aria-label={`${inboxUnreadCount} 封未读信封`}
                className="absolute -top-0.5 -right-0.5 min-w-[16px] h-4 px-1 rounded-full bg-[var(--accent-primary)] text-[var(--text-inverse)] text-[10px] font-semibold leading-none inline-flex items-center justify-center tabular-nums ring-2 ring-[var(--surface-elevated)]"
              >
                {inboxUnreadCount > 99 ? '99+' : inboxUnreadCount}
              </span>
            )}
          </button>
        )}

        {isAuthenticated && luckyWheelEnabled && onOpenLuckyWheel && (
          <button
            type="button"
            onClick={onOpenLuckyWheel}
            title="新人转盘抽 Token"
            aria-label="新人转盘抽 Token"
            className="p-1.5 rounded-lg text-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)] transition-colors duration-150 cursor-pointer"
          >
            <FiGift className="w-[17px] h-[17px]" strokeWidth={1.75} />
          </button>
        )}

        <span className="h-4 w-px bg-[var(--border-default)] mx-0.5" aria-hidden="true" />

        {isAuthenticated ? (
          <div ref={menuRef} className="relative">
            <button
              type="button"
              onClick={() => setMenuOpen((prev) => !prev)}
              aria-expanded={menuOpen}
              aria-haspopup="menu"
              className="inline-flex items-center gap-2 pl-1 pr-2 py-1 rounded-full hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
            >
              <span className="w-6 h-6 rounded-full bg-[var(--surface-active)] border border-[var(--border-default)] text-[var(--text-primary)] text-[11px] font-semibold inline-flex items-center justify-center">
                {userInitial}
              </span>
              <span className="text-xs font-medium text-[var(--text-secondary)] max-w-[110px] truncate hidden md:inline">
                {user?.displayName || user?.email}
              </span>
            </button>

            {menuOpen && (
              <div
                role="menu"
                className="absolute right-0 mt-1.5 w-52 rounded-xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] py-1.5 z-50 animate-editorial-in"
              >
                <div className="px-3.5 py-2 border-b border-[var(--border-subtle)]">
                  <div className="text-xs font-medium text-[var(--text-primary)] truncate">
                    {user?.displayName || '已登录用户'}
                  </div>
                  {user?.email && (
                    <div className="text-[11px] text-[var(--text-muted)] truncate mt-0.5">
                      {user.email}
                    </div>
                  )}
                </div>

                <Link
                  to="/settings/ai"
                  role="menuitem"
                  onClick={() => setMenuOpen(false)}
                  className="flex items-center gap-2 px-3.5 py-2 text-xs text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)] transition-colors"
                >
                  <FiSettings className="w-3.5 h-3.5" />
                  <span>偏好与服务设置</span>
                </Link>

                <button
                  type="button"
                  role="menuitem"
                  onClick={() => {
                    setMenuOpen(false)
                    logout()
                  }}
                  className="w-full flex items-center gap-2 px-3.5 py-2 text-xs text-[var(--text-secondary)] hover:bg-[var(--accent-danger-soft)] hover:text-[var(--accent-danger)] transition-colors cursor-pointer"
                >
                  <FiLogOut className="w-3.5 h-3.5" />
                  <span>退出登录</span>
                </button>
              </div>
            )}
          </div>
        ) : (
          <Link
            to="/login"
            state={{ from: location.pathname + location.search }}
            className="px-2.5 py-1 rounded-lg text-xs font-medium text-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)] transition-colors duration-150"
          >
            登录
          </Link>
        )}
      </div>
    </header>
  )
}
