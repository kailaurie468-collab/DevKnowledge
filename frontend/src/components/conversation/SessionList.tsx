import { memo, useEffect, useMemo, useRef, useState } from 'react'
import {
  FiCheck,
  FiChevronLeft,
  FiChevronRight,
  FiChevronsLeft,
  FiChevronsRight,
  FiEdit2,
  FiMessageSquare,
  FiPlus,
  FiSearch,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import { Button } from '@/components/ui'
import type { DemoSession } from '@/types/conversation'

export interface SessionListProps {
  sessions: DemoSession[]
  activeSessionId: string | null
  /** 正在流式响应中的会话 ID 列表（用于在会话列表与折叠态显示生成中状态） */
  streamingSessionIds?: string[]
  loading: boolean
  keyword: string
  page: number
  totalPages: number
  total: number
  mobileOpen: boolean
  collapsed?: boolean
  onToggleCollapse?: () => void
  onCloseMobile: () => void
  onKeywordChange: (keyword: string) => void
  onSearch: (keyword: string) => void
  onPageChange: (page: number) => void
  onSelect: (session: DemoSession) => void
  onCreate: () => void
  onRename: (id: string, title: string) => Promise<void>
  onRequestDelete: (session: DemoSession) => void
}

function formatRelativeTime(iso?: string): string {
  if (!iso) return ''
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return ''
  const diffMin = Math.floor((Date.now() - date.getTime()) / 60000)
  if (diffMin < 1) return '刚刚'
  if (diffMin < 60) return `${diffMin}分钟前`
  const diffHour = Math.floor(diffMin / 60)
  if (diffHour < 24) return `${diffHour}小时前`
  const diffDay = Math.floor(diffHour / 24)
  if (diffDay < 30) return `${diffDay}天前`
  return date.toLocaleDateString('zh-CN')
}

/** 将后端累计消息数（user + assistant 成对计数）折算为用户发起的提问轮次 */
function getTurnCount(messageCount?: number): number {
  const raw = typeof messageCount === 'number' && Number.isFinite(messageCount) ? messageCount : 0
  return raw > 0 ? Math.ceil(raw / 2) : 0
}

/**
 * 左侧会话列表栏（桌面端支持 260px / 52px 左右折叠展开，移动端可折叠抽屉）
 */
export const SessionList = memo(function SessionList({
  sessions,
  activeSessionId,
  streamingSessionIds = [],
  loading,
  keyword,
  page,
  totalPages,
  total,
  mobileOpen,
  collapsed = false,
  onToggleCollapse,
  onCloseMobile,
  onKeywordChange,
  onSearch,
  onPageChange,
  onSelect,
  onCreate,
  onRename,
  onRequestDelete,
}: SessionListProps) {
  const [editingId, setEditingId] = useState<string | null>(null)
  const [editingTitle, setEditingTitle] = useState('')
  const [savingRename, setSavingRename] = useState(false)
  const renameInputRef = useRef<HTMLInputElement>(null)
  const streamingIdSet = useMemo(() => new Set(streamingSessionIds), [streamingSessionIds])
  const streamingCount = streamingIdSet.size

  useEffect(() => {
    if (editingId) {
      renameInputRef.current?.focus()
      renameInputRef.current?.select()
    }
  }, [editingId])

  const startRename = (session: DemoSession) => {
    setEditingId(session.id)
    setEditingTitle(session.title || '新对话')
  }

  const cancelRename = () => {
    setEditingId(null)
    setEditingTitle('')
  }

  const commitRename = async (session: DemoSession) => {
    if (savingRename) return
    const trimmed = editingTitle.trim()
    if (!trimmed || trimmed === session.title) {
      cancelRename()
      return
    }
    setSavingRename(true)
    try {
      await onRename(session.id, trimmed)
      cancelRename()
    } finally {
      setSavingRename(false)
    }
  }

  const renderPanelContent = (isDrawer: boolean) => (
    <div className="flex flex-col h-full bg-[var(--surface-sidebar)] text-[var(--text-primary)]">
      {/* 顶栏：标题 + 新建会话 */}
      <div className="shrink-0 p-3 border-b border-[var(--border-subtle)] space-y-2.5">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2 min-w-0">
            <FiMessageSquare className="w-4 h-4 text-[var(--accent-primary)] shrink-0" />
            <span className="text-sm font-semibold truncate">对话会话</span>
            {total > 0 && (
              <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)]">
                {total}
              </span>
            )}
          </div>
          <div className="flex items-center gap-1">
            <Button
              variant="primary"
              size="sm"
              onClick={() => {
                onCreate()
                if (isDrawer) onCloseMobile()
              }}
              icon={<FiPlus className="w-3.5 h-3.5" />}
            >
              新建
            </Button>
            {!isDrawer && onToggleCollapse && (
              <button
                type="button"
                onClick={onToggleCollapse}
                title="收起会话列表"
                aria-label="收起会话列表"
                className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
              >
                <FiChevronsLeft className="w-4 h-4" />
              </button>
            )}
            {isDrawer && (
              <button
                type="button"
                onClick={onCloseMobile}
                aria-label="关闭会话列表"
                className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
              >
                <FiX className="w-4 h-4" />
              </button>
            )}
          </div>
        </div>

        {/* 搜索框 */}
        <div className="relative">
          <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
          <input
            type="text"
            value={keyword}
            onChange={(e) => onKeywordChange(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                onSearch(keyword)
              }
            }}
            placeholder="搜索会话标题…"
            aria-label="搜索会话"
            className="w-full h-8 pl-8 pr-7 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
          />
          {keyword && (
            <button
              type="button"
              onClick={() => {
                onKeywordChange('')
                onSearch('')
              }}
              aria-label="清空搜索词"
              className="p-0.5 rounded text-[var(--text-muted)] hover:text-[var(--text-primary)] absolute right-2 top-1/2 -translate-y-1/2 cursor-pointer"
            >
              <FiX className="w-3 h-3" />
            </button>
          )}
        </div>
      </div>

      {/* 会话列表滚动区 */}
      <div className="flex-1 min-h-0 overflow-y-auto p-2 space-y-1">
        {loading && sessions.length === 0 ? (
          <div className="py-10 text-center text-xs text-[var(--text-muted)]">正在加载会话…</div>
        ) : sessions.length === 0 ? (
          <div className="py-10 px-3 text-center space-y-2">
            <p className="text-xs text-[var(--text-muted)]">
              {keyword.trim() ? '未找到匹配的会话' : '暂无历史会话'}
            </p>
            {!keyword.trim() && (
              <p className="text-[11px] text-[var(--text-muted)] leading-relaxed">
                在右侧直接提问，或点击「新建」开启多轮追问对话。
              </p>
            )}
          </div>
        ) : (
          sessions.map((session) => {
            const isActive = session.id === activeSessionId
            const isEditing = editingId === session.id
            const isSessionStreaming = streamingIdSet.has(session.id)
            return (
              <div
                key={session.id}
                className={`group relative rounded-lg px-2.5 py-2 transition-colors duration-150 ${
                  isActive
                    ? 'bg-[var(--surface-active)] text-[var(--text-primary)]'
                    : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)]/80 hover:text-[var(--text-primary)]'
                }`}
              >
                {isActive && (
                  <span
                    className="absolute left-0 top-2 bottom-2 w-[2.5px] rounded-full bg-[var(--accent-primary)]"
                    aria-hidden="true"
                  />
                )}

                {isEditing ? (
                  <div className="flex items-center gap-1">
                    <input
                      ref={renameInputRef}
                      type="text"
                      value={editingTitle}
                      maxLength={120}
                      disabled={savingRename}
                      onChange={(e) => setEditingTitle(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter') {
                          e.preventDefault()
                          void commitRename(session)
                        } else if (e.key === 'Escape') {
                          e.preventDefault()
                          cancelRename()
                        }
                      }}
                      onBlur={() => void commitRename(session)}
                      aria-label="重命名会话标题"
                      className="flex-1 min-w-0 px-1.5 py-0.5 rounded text-xs bg-[var(--surface-card)] border border-[var(--accent-primary)] text-[var(--text-primary)] focus:outline-none"
                    />
                    <button
                      type="button"
                      onMouseDown={(e) => e.preventDefault()}
                      onClick={() => void commitRename(session)}
                      aria-label="保存标题"
                      className="p-1 rounded text-[var(--accent-sage)] hover:bg-[var(--accent-sage-soft)] cursor-pointer"
                    >
                      <FiCheck className="w-3.5 h-3.5" />
                    </button>
                    <button
                      type="button"
                      onMouseDown={(e) => e.preventDefault()}
                      onClick={cancelRename}
                      aria-label="取消重命名"
                      className="p-1 rounded text-[var(--text-muted)] hover:bg-[var(--surface-card)] cursor-pointer"
                    >
                      <FiX className="w-3.5 h-3.5" />
                    </button>
                  </div>
                ) : (
                  <div className="flex items-start gap-1.5">
                    <button
                      type="button"
                      onClick={() => {
                        onSelect(session)
                        if (isDrawer) onCloseMobile()
                      }}
                      className="flex-1 min-w-0 text-left cursor-pointer"
                    >
                      <div
                        className={`text-[13px] truncate ${
                          isActive ? 'font-medium text-[var(--text-primary)]' : ''
                        }`}
                      >
                        {session.title || '新对话'}
                      </div>
                      <div className="mt-1 flex items-center gap-2 text-[11px] text-[var(--text-muted)] tabular-nums">
                        <span>{getTurnCount(session.messageCount)} 轮</span>
                        {isSessionStreaming ? (
                          <span
                            data-testid={`session-streaming-${session.id}`}
                            className="inline-flex items-center gap-1 text-[10.5px] font-medium text-[var(--accent-primary)]"
                          >
                            <span className="relative flex h-1.5 w-1.5" aria-hidden="true">
                              <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-[var(--accent-primary)] opacity-75" />
                              <span className="relative inline-flex rounded-full h-1.5 w-1.5 bg-[var(--accent-primary)]" />
                            </span>
                            <span>生成中</span>
                          </span>
                        ) : (
                          session.updatedAt && <span>{formatRelativeTime(session.updatedAt)}</span>
                        )}
                      </div>
                    </button>

                    <div className="flex items-center gap-0.5 opacity-0 group-hover:opacity-100 focus-within:opacity-100 transition-opacity shrink-0">
                      <button
                        type="button"
                        onClick={() => startRename(session)}
                        title="重命名会话"
                        aria-label={`重命名会话 ${session.title || '新对话'}`}
                        className="p-1 rounded text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-card)] cursor-pointer"
                      >
                        <FiEdit2 className="w-3 h-3" />
                      </button>
                      <button
                        type="button"
                        onClick={() => onRequestDelete(session)}
                        title="删除会话"
                        aria-label={`删除会话 ${session.title || '新对话'}`}
                        className="p-1 rounded text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] cursor-pointer"
                      >
                        <FiTrash2 className="w-3 h-3" />
                      </button>
                    </div>
                  </div>
                )}
              </div>
            )
          })
        )}
      </div>

      {/* 分页脚 */}
      {totalPages > 1 && (
        <div className="shrink-0 flex items-center justify-between px-3 py-2 border-t border-[var(--border-subtle)] bg-[var(--surface-sidebar)]">
          <button
            type="button"
            disabled={page <= 1 || loading}
            onClick={() => onPageChange(page - 1)}
            aria-label="上一页会话"
            className="p-1 rounded text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer"
          >
            <FiChevronLeft className="w-4 h-4" />
          </button>
          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)]">
            {page} / {totalPages}
          </span>
          <button
            type="button"
            disabled={page >= totalPages || loading}
            onClick={() => onPageChange(page + 1)}
            aria-label="下一页会话"
            className="p-1 rounded text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer"
          >
            <FiChevronRight className="w-4 h-4" />
          </button>
        </div>
      )}
    </div>
  )

  return (
    <>
      {/* 桌面端可左右折叠左侧栏（展开 260px / 收起 52px 窄轨，与工作台侧边栏一致） */}
      <aside
        data-testid="session-list-desktop"
        data-collapsed={collapsed ? 'true' : 'false'}
        className={`hidden lg:flex shrink-0 flex-col h-full border-r border-[var(--border-default)] bg-[var(--surface-sidebar)] overflow-hidden transition-[width] duration-150 ease-[var(--ease-editorial)] ${
          collapsed ? 'w-[52px]' : 'w-[260px]'
        }`}
      >
        {collapsed ? (
          <div className="flex flex-col items-center h-full py-3 gap-2.5 select-none">
            {onToggleCollapse && (
              <button
                type="button"
                onClick={onToggleCollapse}
                title="展开会话列表"
                aria-label="展开会话列表"
                className="p-2 rounded-lg text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
              >
                <FiChevronsRight className="w-4 h-4" />
              </button>
            )}
            <button
              type="button"
              onClick={onCreate}
              title="新建对话"
              aria-label="新建对话"
              className="p-2 rounded-lg bg-[var(--accent-primary)] text-[var(--text-inverse)] hover:bg-[var(--accent-primary-hover)] shadow-[var(--shadow-card)] transition-colors cursor-pointer"
            >
              <FiPlus className="w-4 h-4" />
            </button>
            {(total > 0 || streamingCount > 0) && (
              <button
                type="button"
                onClick={onToggleCollapse}
                title={
                  streamingCount > 0
                    ? `有 ${streamingCount} 个会话正在生成中，点击展开查看`
                    : `共 ${total} 个会话，点击展开`
                }
                aria-label={
                  streamingCount > 0
                    ? `有 ${streamingCount} 个会话正在生成中，展开会话列表`
                    : `共 ${total} 个会话，展开会话列表`
                }
                className="mt-auto mb-1 relative flex flex-col items-center gap-0.5 px-1.5 py-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
              >
                {streamingCount > 0 && (
                  <span
                    data-testid="session-list-collapsed-streaming"
                    className="absolute top-1 right-1 flex h-2 w-2"
                    aria-hidden="true"
                  >
                    <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-[var(--accent-primary)] opacity-75" />
                    <span className="relative inline-flex rounded-full h-2 w-2 bg-[var(--accent-primary)]" />
                  </span>
                )}
                <FiMessageSquare className="w-3.5 h-3.5" />
                <span className="text-[10px] font-mono tabular-nums">{total}</span>
              </button>
            )}
          </div>
        ) : (
          renderPanelContent(false)
        )}
      </aside>

      {/* 移动端折叠抽屉 */}
      {mobileOpen && (
        <div
          className="fixed inset-0 z-[190] lg:hidden flex bg-black/35 dark:bg-black/55 backdrop-blur-[1px]"
          onMouseDown={onCloseMobile}
        >
          <aside
            className="w-[260px] max-w-[84vw] h-full border-r border-[var(--border-default)] shadow-[var(--shadow-popover)]"
            onMouseDown={(e) => e.stopPropagation()}
          >
            {renderPanelContent(true)}
          </aside>
        </div>
      )}
    </>
  )
})
