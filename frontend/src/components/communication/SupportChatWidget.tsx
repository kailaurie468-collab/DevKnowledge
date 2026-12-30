import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { FiMessageSquare, FiRefreshCw, FiSend, FiX } from 'react-icons/fi'
import {
  communicationApi,
  type SupportChatMessage,
  type SupportChatThread,
} from '@/api/communication'
import { Badge, Button } from '@/components/ui'
import { useAuthStore } from '@/stores/authStore'
import { useCommunicationStore } from '@/stores/communicationStore'
import { useNotify } from '@/stores/notify'
import { wsClient } from '@/utils/wsClient'

const PAGE_LIMIT = 50

export interface SupportChatWidgetProps {
  /** 可选受控开关，不传时默认绑定 useCommunicationStore.chatOpen */
  open?: boolean
  /** 可选关闭回调，不传时默认调用 useCommunicationStore.closeChat */
  onClose?: () => void
}

function formatMessageTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const now = new Date()
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate()
  if (sameDay) {
    return d.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
  }
  return d.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

function formatReadTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return d.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

function mergeMessages(
  existing: SupportChatMessage[],
  incoming: SupportChatMessage[],
  prepend = false
): SupportChatMessage[] {
  const indexById = new Map<string, number>()
  const combined = prepend ? [...incoming, ...existing] : [...existing, ...incoming]
  const deduped: SupportChatMessage[] = []
  for (const item of combined) {
    if (!item?.id) continue
    const existingIdx = indexById.get(item.id)
    if (existingIdx !== undefined) {
      const prevItem = deduped[existingIdx]
      if (!prevItem.readAt && item.readAt) {
        deduped[existingIdx] = { ...prevItem, readAt: item.readAt }
      }
      continue
    }
    indexById.set(item.id, deduped.length)
    deduped.push(item)
  }
  return deduped
}

/**
 * 温暖纸感悬浮/抽屉式站内双向实时对话窗口（用户 <-> 开发者）。
 */
export function SupportChatWidget({ open: openProp, onClose }: SupportChatWidgetProps = {}) {
  const storeOpen = useCommunicationStore((s) => s.chatOpen)
  const storeClose = useCommunicationStore((s) => s.closeChat)
  const wsConnected = useCommunicationStore((s) => s.wsConnected)
  const setChatUnreadCount = useCommunicationStore((s) => s.setChatUnreadCount)
  const currentUserId = useAuthStore((s) => s.user?.id)
  const { notify } = useNotify()

  const isOpen = openProp !== undefined ? openProp : storeOpen
  const handleClose = useCallback(() => {
    if (onClose) {
      onClose()
    } else {
      storeClose()
    }
  }, [onClose, storeClose])

  const [thread, setThread] = useState<SupportChatThread | null>(null)
  const [messages, setMessages] = useState<SupportChatMessage[]>([])
  const [loading, setLoading] = useState(false)
  const [refreshing, setRefreshing] = useState(false)
  const [loadingMore, setLoadingMore] = useState(false)
  const [hasMore, setHasMore] = useState(false)
  const [input, setInput] = useState('')
  const [sending, setSending] = useState(false)

  const listEndRef = useRef<HTMLDivElement | null>(null)
  const threadIdRef = useRef<string | null>(null)
  const hasLoadedOnceRef = useRef(false)
  const loadingInFlightRef = useRef(false)

  useEffect(() => {
    threadIdRef.current = thread?.id ?? null
  }, [thread?.id])

  const scrollToBottom = useCallback(() => {
    requestAnimationFrame(() => {
      listEndRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' })
    })
  }, [])

  const markReadQuietly = useCallback(() => {
    setChatUnreadCount(0)
    void communicationApi.chat.markMyThreadRead().catch(() => {})
  }, [setChatUnreadCount])

  const loadInitial = useCallback(
    async (silent = false) => {
      if (loadingInFlightRef.current) return
      loadingInFlightRef.current = true
      const showSkeleton = !silent && !hasLoadedOnceRef.current
      if (showSkeleton) {
        setLoading(true)
      } else {
        setRefreshing(true)
      }
      try {
        const [t, msgs] = await Promise.all([
          communicationApi.chat.getMyThread(),
          communicationApi.chat.listMyMessages({ limit: PAGE_LIMIT }),
        ])
        hasLoadedOnceRef.current = true
        setThread(t)
        setMessages((prev) => {
          if (!silent) return msgs
          return mergeMessages(prev, msgs).sort((a, b) => {
            const ta = Date.parse(a.createdAt || '')
            const tb = Date.parse(b.createdAt || '')
            if (Number.isNaN(ta) || Number.isNaN(tb)) return 0
            return ta - tb
          })
        })
        setHasMore((prev) => (silent ? prev || msgs.length >= PAGE_LIMIT : msgs.length >= PAGE_LIMIT))
        if (t.userUnreadCount > 0) {
          markReadQuietly()
        } else {
          setChatUnreadCount(0)
        }
        if (!silent) {
          scrollToBottom()
        }
      } catch (error) {
        if (!silent) {
          const msg = error instanceof Error ? error.message : '加载对话记录失败'
          notify(msg, 'error')
        }
      } finally {
        loadingInFlightRef.current = false
        setLoading(false)
        setRefreshing(false)
      }
    },
    [markReadQuietly, notify, scrollToBottom, setChatUnreadCount]
  )

  useEffect(() => {
    if (!isOpen) return
    let active = true
    void (async () => {
      await Promise.resolve()
      if (!active) return
      await loadInitial(hasLoadedOnceRef.current)
    })()
    return () => {
      active = false
    }
  }, [isOpen, loadInitial])

  // 打开状态下订阅实时消息与重连静默补拉（绝不闪回“正在加载对话...”）
  useEffect(() => {
    if (!isOpen) return

    const unsubMsg = wsClient.on('chat.message', (payload) => {
      if (!payload?.message) return
      if (threadIdRef.current && payload.threadId !== threadIdRef.current) return
      if (currentUserId && payload.userId && payload.userId !== currentUserId) return

      setMessages((prev) => mergeMessages(prev, [payload.message]))
      scrollToBottom()

      if (payload.message.senderRole === 'ADMIN') {
        markReadQuietly()
      }
    })

    const unsubRead = wsClient.on('chat.read', (payload) => {
      if (!payload || payload.readBy !== 'ADMIN') return
      if (threadIdRef.current && payload.threadId && payload.threadId !== threadIdRef.current) {
        return
      }
      if (currentUserId && payload.userId && payload.userId !== currentUserId) return
      const readAtIso = payload.readAt || new Date().toISOString()
      setMessages((prev) =>
        prev.map((m) =>
          m.senderRole === 'USER' && !m.readAt ? { ...m, readAt: readAtIso } : m
        )
      )
    })

    const unsubReconnect = wsClient.onReconnect(() => {
      void loadInitial(true)
    })

    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === 'Escape') handleClose()
    }
    window.addEventListener('keydown', handleEsc)

    return () => {
      unsubMsg()
      unsubRead()
      unsubReconnect()
      window.removeEventListener('keydown', handleEsc)
    }
  }, [isOpen, currentUserId, handleClose, loadInitial, markReadQuietly, scrollToBottom])

  const handleLoadOlder = async () => {
    const oldest = messages[0]
    if (!oldest || loadingMore) return
    setLoadingMore(true)
    try {
      const older = await communicationApi.chat.listMyMessages({
        limit: PAGE_LIMIT,
        beforeId: oldest.id,
      })
      setMessages((prev) => mergeMessages(prev, older, true))
      setHasMore(older.length >= PAGE_LIMIT)
    } catch (error) {
      notify(error instanceof Error ? error.message : '加载历史消息失败', 'error')
    } finally {
      setLoadingMore(false)
    }
  }

  const handleSend = async () => {
    const content = input.trim()
    if (!content || sending) return
    setSending(true)
    try {
      const created = await communicationApi.chat.sendMyMessage(content)
      setInput('')
      setMessages((prev) => mergeMessages(prev, [created]))
      scrollToBottom()
    } catch (error) {
      notify(error instanceof Error ? error.message : '发送消息失败', 'error')
    } finally {
      setSending(false)
    }
  }

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
      e.preventDefault()
      void handleSend()
    }
  }

  if (!isOpen || typeof document === 'undefined') {
    return null
  }

  return createPortal(
    <div
      role="dialog"
      aria-label="联系开发者实时对话"
      className="fixed bottom-4 right-4 left-4 sm:left-auto z-[215] sm:w-[410px] h-[540px] max-h-[calc(100vh-5rem)] flex flex-col rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] overflow-hidden animate-editorial-in"
    >
      {/* 顶栏 */}
      <header className="flex items-center justify-between gap-2 px-4 py-3 border-b border-[var(--border-subtle)] bg-[var(--surface-card)] shrink-0">
        <div className="flex items-center gap-2.5 min-w-0">
          <span className="w-8 h-8 rounded-xl bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] inline-flex items-center justify-center shrink-0">
            <FiMessageSquare className="w-4 h-4" />
          </span>
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h2 className="text-sm font-semibold text-[var(--text-primary)] truncate">
                联系开发者
              </h2>
              <Badge variant={wsConnected ? 'sage' : 'amber'} size="sm" dot pill>
                {wsConnected ? '实时在线' : '离线留言可用'}
              </Badge>
            </div>
            <p className="text-[11px] text-[var(--text-muted)] truncate">
              1对1 双向消息 · 支持离线留言与实时回复
            </p>
          </div>
        </div>

        <div className="flex items-center gap-1 shrink-0">
          <button
            type="button"
            onClick={() => void loadInitial(true)}
            aria-label="刷新消息"
            title="刷新消息"
            disabled={loading || refreshing}
            className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer disabled:opacity-50"
          >
            <FiRefreshCw className={`w-3.5 h-3.5 ${loading || refreshing ? 'animate-spin' : ''}`} />
          </button>
          <button
            type="button"
            onClick={handleClose}
            aria-label="关闭对话窗口"
            className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
          >
            <FiX className="w-4 h-4" />
          </button>
        </div>
      </header>

      {/* 消息列表 */}
      <div className="flex-1 overflow-y-auto px-4 py-3.5 space-y-3 bg-[var(--surface-canvas)]">
        {hasMore && (
          <div className="flex justify-center">
            <Button
              variant="ghost"
              size="sm"
              loading={loadingMore}
              onClick={() => void handleLoadOlder()}
            >
              加载更早消息
            </Button>
          </div>
        )}

        {loading && messages.length === 0 ? (
          <div className="py-12 text-center text-xs text-[var(--text-muted)]">正在加载对话...</div>
        ) : messages.length === 0 ? (
          <div className="my-8 mx-2 p-4 rounded-xl bg-[var(--surface-card)] border border-[var(--border-subtle)] text-center space-y-1.5">
            <p className="text-sm font-medium text-[var(--text-primary)]">你好，欢迎随时交流</p>
            <p className="text-xs text-[var(--text-secondary)] leading-relaxed">
              遇到使用问题、功能建议或 API 额度咨询，直接发送消息即可。开发者上线后会在此实时回复你。
            </p>
          </div>
        ) : (
          messages.map((msg) => {
            const isSelf = msg.senderRole === 'USER'
            return (
              <div
                key={msg.id}
                className={`flex flex-col ${isSelf ? 'items-end' : 'items-start'}`}
              >
                <div className="flex items-center gap-1.5 mb-1 px-1 text-[11px] text-[var(--text-muted)]">
                  <span>{isSelf ? '我' : msg.senderName || '开发者'}</span>
                  <span className="tabular-nums">{formatMessageTime(msg.createdAt)}</span>
                </div>
                <div
                  className={`flex items-end gap-1.5 max-w-[92%] ${
                    isSelf ? 'justify-end' : 'justify-start'
                  }`}
                >
                  {isSelf && (
                    <span
                      data-testid={`chat-read-status-${msg.id}`}
                      title={
                        msg.readAt
                          ? `已读于 ${formatReadTime(msg.readAt) || msg.readAt}`
                          : '对方尚未查看'
                      }
                      className={`shrink-0 pb-1 text-[10.5px] leading-none select-none ${
                        msg.readAt
                          ? 'text-[var(--accent-sage)]'
                          : 'text-[var(--text-muted)]'
                      }`}
                    >
                      {msg.readAt ? '已读' : '未读'}
                    </span>
                  )}
                  <div
                    className={[
                      'min-w-0 rounded-2xl px-3.5 py-2.5 text-sm leading-relaxed whitespace-pre-wrap break-words border shadow-[var(--shadow-card)]',
                      isSelf
                        ? 'bg-[var(--accent-primary-soft)] border-[var(--accent-primary-border)] text-[var(--text-primary)] rounded-tr-sm'
                        : 'bg-[var(--surface-card)] border-[var(--border-default)] text-[var(--text-primary)] rounded-tl-sm',
                    ].join(' ')}
                  >
                    {msg.content}
                  </div>
                </div>
              </div>
            )
          })
        )}
        <div ref={listEndRef} />
      </div>

      {/* 输入区 */}
      <footer className="p-3 border-t border-[var(--border-subtle)] bg-[var(--surface-card)] shrink-0">
        <div className="flex items-end gap-2">
          <textarea
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={handleKeyDown}
            rows={2}
            maxLength={4000}
            placeholder="输入消息，按 Enter 发送，Shift+Enter 换行..."
            aria-label="对话消息输入框"
            className="flex-1 resize-none rounded-xl px-3 py-2 text-sm bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
          />
          <Button
            variant="primary"
            size="md"
            loading={sending}
            disabled={!input.trim()}
            icon={<FiSend className="w-3.5 h-3.5" />}
            onClick={() => void handleSend()}
            className="h-[58px] shrink-0"
          >
            发送
          </Button>
        </div>
      </footer>
    </div>,
    document.body
  )
}
