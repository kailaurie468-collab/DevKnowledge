import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import {
  FiCheck,
  FiCheckCircle,
  FiCopy,
  FiDownload,
  FiEye,
  FiEyeOff,
  FiKey,
  FiMail,
  FiShield,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import {
  communicationApi,
  type EnvelopeRevealPayload,
  type UserEnvelope,
} from '@/api/communication'
import { formatGrantTokens, grantStatusMeta } from '@/api/tokenGrants'
import type { AdminPageResponse } from '@/api/admin'
import { Badge, Button, ConfirmDialog, type BadgeVariant } from '@/components/ui'
import { useCommunicationStore } from '@/stores/communicationStore'
import { useNotify } from '@/stores/notify'
import { emitAiConfigsChanged } from '@/utils/aiConfigEvents'
import { wsClient } from '@/utils/wsClient'

const PAGE_SIZE = 20

export interface InboxDrawerProps {
  /** 可选受控开关，不传时默认绑定 useCommunicationStore.inboxOpen */
  open?: boolean
  /** 可选关闭回调，不传时默认调用 useCommunicationStore.closeInbox */
  onClose?: () => void
}

function categoryMeta(category: string): { label: string; variant: BadgeVariant } {
  switch (category?.toUpperCase()) {
    case 'PRIZE':
      return { label: '奖品发放', variant: 'amber' }
    case 'BROADCAST':
      return { label: '全站公告', variant: 'slate' }
    case 'SYSTEM':
      return { label: '系统通知', variant: 'neutral' }
    default:
      return { label: '开发者来信', variant: 'accent' }
  }
}

function formatDateTime(iso: string, includeYear = false): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return d.toLocaleString('zh-CN', {
    ...(includeYear ? { year: 'numeric' } : {}),
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

function formatTokenCount(tokens?: number): string | null {
  if (!tokens || tokens <= 0) return null
  if (tokens >= 100_000_000 && tokens % 100_000_000 === 0) {
    return `${tokens / 100_000_000} 亿 Token`
  }
  if (tokens >= 1_000_000 && tokens % 1_000_000 === 0) {
    return `${tokens / 1_000_000}M Token`
  }
  if (tokens >= 1_000 && tokens % 1_000 === 0) {
    return `${tokens / 1_000}K Token`
  }
  return `${tokens.toLocaleString('zh-CN')} Token`
}

function hasUnclaimedReward(env: UserEnvelope): boolean {
  return !env.claimedAt && (Boolean(env.hasGrant || env.grantId) || env.hasPayload)
}

/**
 * 温暖纸感滑出式开发者信封抽屉：
 * 展示开发者通知与加密 API Key 奖品（列表零解密，支持显式查看、一键复制、一键导入 AI 配置）。
 */
export function InboxDrawer({ open: openProp, onClose }: InboxDrawerProps = {}) {
  const storeOpen = useCommunicationStore((s) => s.inboxOpen)
  const storeClose = useCommunicationStore((s) => s.closeInbox)
  const inboxUnreadCount = useCommunicationStore((s) => s.inboxUnreadCount)
  const setInboxUnreadCount = useCommunicationStore((s) => s.setInboxUnreadCount)
  const { notify } = useNotify()

  const isOpen = openProp !== undefined ? openProp : storeOpen
  const handleClose = useCallback(() => {
    if (onClose) {
      onClose()
    } else {
      storeClose()
    }
  }, [onClose, storeClose])

  const [pageNum, setPageNum] = useState(1)
  const [pageData, setPageData] = useState<AdminPageResponse<UserEnvelope> | null>(null)
  const [loading, setLoading] = useState(false)
  const [markingAll, setMarkingAll] = useState(false)
  const [expandedId, setExpandedId] = useState<string | null>(null)

  const [revealedMap, setRevealedMap] = useState<Record<string, EnvelopeRevealPayload>>({})
  const [hiddenKeyMap, setHiddenKeyMap] = useState<Record<string, boolean>>({})
  const [revealingId, setRevealingId] = useState<string | null>(null)
  const [importingId, setImportingId] = useState<string | null>(null)
  const [activateOnImportMap, setActivateOnImportMap] = useState<Record<string, boolean>>({})
  const importingRef = useRef(false)
  const [deletingId, setDeletingId] = useState<string | null>(null)
  const [clearingRead, setClearingRead] = useState(false)
  const [confirmClearOpen, setConfirmClearOpen] = useState(false)
  const [pendingDeleteEnv, setPendingDeleteEnv] = useState<UserEnvelope | null>(null)
  const deletingIdRef = useRef<string | null>(null)
  const clearingReadRef = useRef(false)

  const fetchEnvelopes = useCallback(
    async (page: number) => {
      await Promise.resolve()
      setLoading(true)
      try {
        const [listRes, unreadRes] = await Promise.all([
          communicationApi.inbox.list(page, PAGE_SIZE),
          communicationApi.inbox.getUnreadCount(),
        ])
        setPageData(listRes)
        setInboxUnreadCount(unreadRes.unreadCount)
      } catch (error) {
        notify(error instanceof Error ? error.message : '加载信封收件箱失败', 'error')
      } finally {
        setLoading(false)
      }
    },
    [notify, setInboxUnreadCount]
  )

  useEffect(() => {
    if (!isOpen) return
    let active = true
    void (async () => {
      await Promise.resolve()
      if (!active) return
      await fetchEnvelopes(pageNum)
    })()
    return () => {
      active = false
    }
  }, [isOpen, pageNum, fetchEnvelopes])

  // 关闭抽屉时清理已解密明文 Key 缓存并重置页码，避免敏感凭据驻留内存或重开停留在旧页
  useEffect(() => {
    if (isOpen) return
    let cancelled = false
    void Promise.resolve().then(() => {
      if (cancelled) return
      setRevealedMap({})
      setHiddenKeyMap({})
      setExpandedId(null)
      setPageNum(1)
      setConfirmClearOpen(false)
      setPendingDeleteEnv(null)
    })
    return () => {
      cancelled = true
    }
  }, [isOpen])

  // 实时插入新送达信封
  useEffect(() => {
    if (!isOpen) return

    const unsubNew = wsClient.on('inbox.new', (payload) => {
      if (!payload?.envelope) return
      setPageData((prev) => {
        if (!prev) return prev
        if (prev.page !== 1) return prev
        if (prev.items.some((item) => item.id === payload.envelope.id)) return prev
        return {
          ...prev,
          items: [payload.envelope, ...prev.items],
          total: prev.total + 1,
        }
      })
    })

    return () => {
      unsubNew()
    }
  }, [isOpen])

  // 支持 Escape 关闭抽屉（存在确认弹窗时交给 ConfirmDialog 优先消费）
  useEffect(() => {
    if (!isOpen) return
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !confirmClearOpen && !pendingDeleteEnv) {
        handleClose()
      }
    }
    window.addEventListener('keydown', handleEsc)
    return () => {
      window.removeEventListener('keydown', handleEsc)
    }
  }, [isOpen, handleClose, confirmClearOpen, pendingDeleteEnv])

  const handleToggleExpand = async (env: UserEnvelope) => {
    const nextExpanded = expandedId === env.id ? null : env.id
    setExpandedId(nextExpanded)

    if (nextExpanded === env.id && !env.isRead) {
      // 乐观更新已读态与角标
      setPageData((prev) => {
        if (!prev) return prev
        return {
          ...prev,
          items: prev.items.map((item) =>
            item.id === env.id
              ? { ...item, isRead: true, readAt: new Date().toISOString() }
              : item
          ),
        }
      })
      setInboxUnreadCount(Math.max(0, useCommunicationStore.getState().inboxUnreadCount - 1))
      try {
        await communicationApi.inbox.markRead(env.id)
      } catch {
        // 静默回补，避免打断阅读
      }
    }
  }

  const handleMarkAllRead = async () => {
    if (markingAll) return
    setMarkingAll(true)
    try {
      await communicationApi.inbox.markAllRead()
      const nowIso = new Date().toISOString()
      setPageData((prev) => {
        if (!prev) return prev
        return {
          ...prev,
          items: prev.items.map((item) => ({
            ...item,
            isRead: true,
            readAt: item.readAt || nowIso,
          })),
        }
      })
      setInboxUnreadCount(0)
      notify('已将全部信封标记为已读', 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '操作失败', 'error')
    } finally {
      setMarkingAll(false)
    }
  }

  const handleReveal = async (env: UserEnvelope) => {
    if (revealingId) return
    setRevealingId(env.id)
    try {
      const revealed = await communicationApi.inbox.reveal(env.id)
      setRevealedMap((prev) => ({ ...prev, [env.id]: revealed }))
      setHiddenKeyMap((prev) => ({ ...prev, [env.id]: false }))
      if (!env.isRead) {
        setPageData((prev) =>
          prev
            ? {
                ...prev,
                items: prev.items.map((item) =>
                  item.id === env.id ? { ...item, isRead: true } : item
                ),
              }
            : prev
        )
        setInboxUnreadCount(Math.max(0, useCommunicationStore.getState().inboxUnreadCount - 1))
      }
    } catch (error) {
      notify(error instanceof Error ? error.message : '查看 API Key 失败', 'error')
    } finally {
      setRevealingId(null)
    }
  }

  const handleCopyKey = async (apiKey: string) => {
    try {
      await navigator.clipboard.writeText(apiKey)
      notify('API Key 已复制到剪贴板', 'success')
    } catch {
      notify('复制失败，请手动选中复制', 'warning')
    }
  }

  const handleImportAiConfig = async (env: UserEnvelope) => {
    if (importingRef.current || importingId) return
    importingRef.current = true
    setImportingId(env.id)
    const isManagedGrant = Boolean(env.hasGrant || env.grantId)
    // 托管赠送额度默认勾选立即设为默认模型，外部独立 Key 默认保持 false 不抢占用户当前配置
    const activate =
      activateOnImportMap[env.id] !== undefined
        ? Boolean(activateOnImportMap[env.id])
        : isManagedGrant
    try {
      const res = await communicationApi.inbox.importAiConfig(env.id, { activate })
      setPageData((prev) => {
        if (!prev) return prev
        return {
          ...prev,
          items: prev.items.map((item) =>
            item.id === env.id
              ? { ...item, claimedAt: res.claimedAt, isRead: true }
              : item
          ),
        }
      })
      if (!env.isRead) {
        setInboxUnreadCount(Math.max(0, useCommunicationStore.getState().inboxUnreadCount - 1))
      }
      emitAiConfigsChanged()
      notify(
        isManagedGrant
          ? activate
            ? '已领取官方赠送额度并设为当前默认模型，可立即使用'
            : '已领取官方赠送额度至你的 AI 配置列表'
          : activate
            ? '已导入 AI 配置并设为当前默认模型'
            : '已导入到你的 AI 配置列表（未改动当前默认模型）',
        'success'
      )
    } catch (error) {
      notify(error instanceof Error ? error.message : '导入 AI 配置失败', 'error')
    } finally {
      importingRef.current = false
      setImportingId(null)
    }
  }

  const executeDeleteEnvelope = async (env: UserEnvelope) => {
    if (deletingIdRef.current || clearingReadRef.current) return
    deletingIdRef.current = env.id
    setDeletingId(env.id)
    try {
      const res = await communicationApi.inbox.delete(env.id)
      setPendingDeleteEnv(null)
      if (!res?.deleted) {
        notify('该信封已不存在或状态已变更，已刷新列表', 'info')
        await fetchEnvelopes(pageNum)
        return
      }

      setRevealedMap((prev) => {
        if (!(env.id in prev)) return prev
        const next = { ...prev }
        delete next[env.id]
        return next
      })
      setHiddenKeyMap((prev) => {
        if (!(env.id in prev)) return prev
        const next = { ...prev }
        delete next[env.id]
        return next
      })
      setExpandedId((prev) => (prev === env.id ? null : prev))

      const remainingOnPage = (pageData?.items ?? []).filter((item) => item.id !== env.id)
      if (remainingOnPage.length === 0 && pageNum > 1) {
        setPageNum((p) => Math.max(1, p - 1))
      } else if (pageData?.hasNext) {
        await fetchEnvelopes(pageNum)
      } else {
        setPageData((prev) => {
          if (!prev) return prev
          const nextItems = prev.items.filter((item) => item.id !== env.id)
          const nextTotal = Math.max(0, prev.total - 1)
          const nextTotalPages = nextTotal === 0 ? 0 : Math.ceil(nextTotal / prev.size)
          return {
            ...prev,
            items: nextItems,
            total: nextTotal,
            totalPages: nextTotalPages,
            hasNext: prev.page < nextTotalPages,
            hasPrevious: prev.page > 1,
          }
        })
      }
      notify('已删除信封', 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '删除信封失败', 'error')
    } finally {
      deletingIdRef.current = null
      setDeletingId(null)
    }
  }

  const handleRequestDeleteEnvelope = (env: UserEnvelope) => {
    if (!env.isRead || deletingIdRef.current || clearingReadRef.current) return
    if (hasUnclaimedReward(env)) {
      setPendingDeleteEnv(env)
      return
    }
    void executeDeleteEnvelope(env)
  }

  const handleConfirmClearRead = async () => {
    if (clearingReadRef.current) return
    clearingReadRef.current = true
    setClearingRead(true)
    try {
      const res = await communicationApi.inbox.deleteAllRead()
      setConfirmClearOpen(false)
      setRevealedMap({})
      setHiddenKeyMap({})
      setExpandedId((prev) => {
        if (!prev) return null
        const target = pageData?.items.find((item) => item.id === prev)
        return target && !target.isRead ? prev : null
      })

      const deletedCount = res?.deletedCount ?? 0
      if (deletedCount === 0) {
        notify('暂无可清理的已读信封', 'info')
      } else {
        notify(`已清理 ${deletedCount} 封已读信封`, 'success')
      }

      if (pageNum !== 1) {
        setPageNum(1)
      } else {
        await fetchEnvelopes(1)
      }
    } catch (error) {
      notify(error instanceof Error ? error.message : '清理已读信封失败', 'error')
    } finally {
      clearingReadRef.current = false
      setClearingRead(false)
    }
  }

  if (!isOpen || typeof document === 'undefined') {
    return null
  }

  const items = pageData?.items ?? []
  const readCountEstimate = Math.max(0, (pageData?.total ?? 0) - inboxUnreadCount)
  const hasUnclaimedReadInPage = items.some((item) => item.isRead && hasUnclaimedReward(item))

  return (
    <>
      {createPortal(
        <div
          className="fixed inset-0 z-[220] flex justify-end bg-black/35 dark:bg-black/55 backdrop-blur-[2px] animate-editorial-in"
          role="presentation"
          onMouseDown={handleClose}
        >
          <div
            role="dialog"
            aria-modal="true"
            aria-label="开发者信封收件箱"
            className="h-full w-full max-w-lg flex flex-col bg-[var(--surface-elevated)] border-l border-[var(--border-default)] shadow-[var(--shadow-popover)] text-[var(--text-primary)]"
            onMouseDown={(e) => e.stopPropagation()}
          >
            {/* 顶栏 */}
            <header className="flex items-center justify-between gap-3 px-5 py-4 border-b border-[var(--border-subtle)] bg-[var(--surface-card)] shrink-0">
              <div className="flex items-center gap-2.5 min-w-0">
                <span className="w-8 h-8 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-[var(--accent-amber)] inline-flex items-center justify-center shrink-0">
                  <FiMail className="w-4 h-4" />
                </span>
                <div className="min-w-0">
                  <div className="flex items-center gap-2">
                    <h2 className="text-base font-semibold text-[var(--text-primary)]">开发者信封</h2>
                    {inboxUnreadCount > 0 && (
                      <Badge variant="accent" size="sm" pill>
                        {inboxUnreadCount} 未读
                      </Badge>
                    )}
                  </div>
                  <p className="text-xs text-[var(--text-muted)] truncate">
                    开发者消息、活动奖品与加密 API Key 派发
                  </p>
                </div>
              </div>

              <div className="flex items-center gap-1.5 shrink-0">
                <Button
                  variant="secondary"
                  size="sm"
                  loading={markingAll}
                  disabled={inboxUnreadCount === 0}
                  icon={<FiCheck className="w-3.5 h-3.5" />}
                  onClick={() => void handleMarkAllRead()}
                >
                  全部已读
                </Button>
                <Button
                  variant="ghost"
                  size="sm"
                  loading={clearingRead}
                  disabled={readCountEstimate === 0 || clearingRead}
                  icon={<FiTrash2 className="w-3.5 h-3.5" />}
                  onClick={() => setConfirmClearOpen(true)}
                  className="hover:text-[var(--accent-danger)]"
                >
                  清理已读
                </Button>
                <button
                  type="button"
                  onClick={handleClose}
                  aria-label="关闭信封抽屉"
                  className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
                >
                  <FiX className="w-4 h-4" />
                </button>
              </div>
            </header>

        {/* 信封列表 */}
        <div className="flex-1 overflow-y-auto px-5 py-4 space-y-3 bg-[var(--surface-canvas)]">
          {loading && items.length === 0 ? (
            <div className="py-12 text-center text-sm text-[var(--text-muted)]">正在打开信箱...</div>
          ) : items.length === 0 ? (
            <div className="py-16 text-center space-y-2">
              <p className="text-sm font-medium text-[var(--text-primary)]">信箱空空如也</p>
              <p className="text-xs text-[var(--text-muted)]">
                开发者向你发送通知或奖品 API Key 时，会第一时间送达这里。
              </p>
            </div>
          ) : (
            items.map((env) => {
              const meta = categoryMeta(env.category)
              const isManagedGrant = Boolean(env.hasGrant || env.grantId)
              const expanded = expandedId === env.id
              const revealed = revealedMap[env.id]
              const keyHidden = Boolean(hiddenKeyMap[env.id])
              const activateChecked =
                activateOnImportMap[env.id] !== undefined
                  ? Boolean(activateOnImportMap[env.id])
                  : isManagedGrant
              const grantStatus = isManagedGrant ? grantStatusMeta(env.grantStatus) : null
              const grantUsedPct =
                isManagedGrant && env.grantTotalTokens && env.grantTotalTokens > 0
                  ? Math.min(
                      100,
                      Math.round(((env.grantUsedTokens ?? 0) / env.grantTotalTokens) * 100)
                    )
                  : 0

              return (
                <article
                  key={env.id}
                  className={[
                    'rounded-xl border transition-colors bg-[var(--surface-card)] shadow-[var(--shadow-card)] overflow-hidden',
                    !env.isRead
                      ? 'border-[var(--accent-primary-border)]'
                      : 'border-[var(--border-default)]',
                  ].join(' ')}
                >
                  {/* 摘要行（左侧点击展开/收起，右侧仅已读信封显示独立删除按钮，避免嵌套 button） */}
                  <div className="flex items-start hover:bg-[var(--surface-subtle)]/50 transition-colors">
                    <button
                      type="button"
                      onClick={() => void handleToggleExpand(env)}
                      className={`flex-1 min-w-0 text-left py-3.5 cursor-pointer ${
                        env.isRead ? 'pl-4 pr-2' : 'px-4'
                      }`}
                    >
                      <div className="flex items-center gap-2 text-xs mb-1.5">
                        {!env.isRead && (
                          <span
                            className="w-2 h-2 rounded-full bg-[var(--accent-primary)] shrink-0"
                            aria-label="未读"
                          />
                        )}
                        <Badge variant={meta.variant} size="sm">
                          {meta.label}
                        </Badge>
                        {isManagedGrant && (
                          <Badge variant={env.claimedAt ? 'sage' : 'accent'} size="sm" pill>
                            {env.claimedAt ? '已领取启用' : '官方赠送额度'}
                          </Badge>
                        )}
                        {!isManagedGrant && env.hasPayload && (
                          <Badge variant={env.claimedAt ? 'sage' : 'amber'} size="sm" pill>
                            {env.claimedAt ? '已导入配置' : '含 API Key'}
                          </Badge>
                        )}
                        <span className="ml-auto text-[var(--text-muted)] tabular-nums shrink-0">
                          {formatDateTime(env.createdAt)}
                        </span>
                      </div>

                      <h3
                        className={`text-sm leading-snug break-words ${
                          env.isRead
                            ? 'font-medium text-[var(--text-primary)]'
                            : 'font-semibold text-[var(--text-primary)]'
                        }`}
                      >
                        {env.title}
                      </h3>

                      <div className="mt-1 flex items-center justify-between gap-2 text-xs text-[var(--text-secondary)]">
                        <span className="truncate">发件人：{env.senderName || '开发者'}</span>
                        {env.payloadPreview && (
                          <span className="font-mono text-[11px] text-[var(--accent-amber)] truncate max-w-[220px]">
                            {env.payloadPreview}
                          </span>
                        )}
                      </div>
                    </button>

                    {env.isRead && (
                      <div className="pr-2.5 pt-2.5 shrink-0">
                        <button
                          type="button"
                          disabled={deletingId === env.id || clearingRead}
                          aria-busy={deletingId === env.id || undefined}
                          aria-label="删除已读信封"
                          title="删除已读信封"
                          onClick={() => handleRequestDeleteEnvelope(env)}
                          className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors disabled:opacity-45 disabled:cursor-not-allowed cursor-pointer"
                        >
                          <FiTrash2
                            className={`w-3.5 h-3.5 ${deletingId === env.id ? 'animate-pulse' : ''}`}
                          />
                        </button>
                      </div>
                    )}
                  </div>

                  {/* 展开详情 */}
                  {expanded && (
                    <div className="px-4 pb-4 pt-2 border-t border-[var(--border-subtle)] space-y-3.5">
                      <p className="text-sm text-[var(--text-primary)] leading-relaxed whitespace-pre-wrap break-words">
                        {env.body}
                      </p>

                      {isManagedGrant && (
                        <div
                          data-testid="envelope-managed-grant-card"
                          className="rounded-xl p-3.5 bg-[var(--accent-primary-soft)]/55 border border-[var(--accent-primary-border)] space-y-3"
                        >
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="flex items-center gap-1.5 text-xs font-semibold text-[var(--text-primary)]">
                              <FiShield className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
                              <span>官方托管赠送额度 · 无需填写 API Key</span>
                            </div>
                            <div className="flex items-center gap-1.5">
                              {grantStatus && (
                                <Badge variant={grantStatus.variant} size="sm" dot>
                                  {grantStatus.label}
                                </Badge>
                              )}
                              {env.claimedAt && (
                                <Badge variant="sage" size="sm" pill>
                                  <FiCheckCircle className="w-3 h-3" />
                                  已领取
                                </Badge>
                              )}
                            </div>
                          </div>

                          {env.grantTotalTokens != null && env.grantTotalTokens > 0 && (
                            <div className="space-y-1.5">
                              <div className="flex items-center justify-between text-xs font-mono tabular-nums">
                                <span className="font-semibold text-[var(--text-primary)]">
                                  剩余 {formatGrantTokens(env.grantRemainingTokens)} Tokens
                                </span>
                                <span className="text-[var(--text-secondary)]">
                                  已用 {formatGrantTokens(env.grantUsedTokens)} / 总计{' '}
                                  {formatGrantTokens(env.grantTotalTokens)}
                                </span>
                              </div>
                              <div className="h-1.5 w-full rounded-full bg-[var(--surface-card)] overflow-hidden border border-[var(--border-subtle)]">
                                <div
                                  className={`h-full rounded-full transition-all ${
                                    grantUsedPct >= 90
                                      ? 'bg-[var(--accent-danger)]'
                                      : grantUsedPct >= 70
                                        ? 'bg-[var(--accent-amber)]'
                                        : 'bg-[var(--accent-sage)]'
                                  }`}
                                  style={{ width: `${grantUsedPct}%` }}
                                />
                              </div>
                              {env.grantExpiresAt && (
                                <p className="text-[11px] text-[var(--text-muted)]">
                                  有效期至：{formatDateTime(env.grantExpiresAt, true)}
                                </p>
                              )}
                            </div>
                          )}

                          <p className="text-[11px] text-[var(--text-secondary)] leading-relaxed">
                            由平台赞助通道安全代理调用并按实际 Token 用量自动扣减，点击下方按钮即可一键挂载到你的 AI 配置并直接使用。
                          </p>

                          <div className="pt-2 border-t border-[var(--border-subtle)] flex flex-wrap items-center justify-between gap-2">
                            <label className="inline-flex items-center gap-1.5 text-xs text-[var(--text-secondary)] cursor-pointer select-none">
                              <input
                                type="checkbox"
                                checked={activateChecked}
                                onChange={(e) =>
                                  setActivateOnImportMap((prev) => ({
                                    ...prev,
                                    [env.id]: e.target.checked,
                                  }))
                                }
                                className="rounded border-[var(--border-strong)] accent-[var(--accent-primary)]"
                              />
                              领取后立即设为默认模型
                            </label>

                            <Button
                              variant="primary"
                              size="sm"
                              loading={importingId === env.id}
                              icon={<FiDownload className="w-3.5 h-3.5" />}
                              onClick={() => void handleImportAiConfig(env)}
                            >
                              {env.claimedAt ? '重新同步到 AI 配置' : '一键领取并启用'}
                            </Button>
                          </div>
                        </div>
                      )}

                      {!isManagedGrant && env.hasPayload && (
                        <div className="rounded-xl p-3.5 bg-[var(--surface-subtle)] border border-[var(--accent-amber-border)] space-y-3">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="flex items-center gap-1.5 text-xs font-semibold text-[var(--text-primary)]">
                              <FiKey className="w-3.5 h-3.5 text-[var(--accent-amber)]" />
                              <span>加密 API Key 凭据</span>
                            </div>
                            {env.claimedAt && (
                              <Badge variant="sage" size="sm" pill>
                                <FiCheckCircle className="w-3 h-3" />
                                已导入 AI 配置
                              </Badge>
                            )}
                          </div>

                          {env.payloadPreview && (
                            <p className="text-xs font-mono text-[var(--text-secondary)]">
                              摘要：{env.payloadPreview}
                            </p>
                          )}

                          {revealed ? (
                            <div className="space-y-2.5">
                              <div className="flex items-center gap-2 p-2.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-default)]">
                                <code className="flex-1 text-xs font-mono text-[var(--text-primary)] break-all select-all">
                                  {keyHidden ? '••••••••••••••••••••••••' : revealed.apiKey}
                                </code>
                                <button
                                  type="button"
                                  onClick={() =>
                                    setHiddenKeyMap((prev) => ({
                                      ...prev,
                                      [env.id]: !prev[env.id],
                                    }))
                                  }
                                  aria-label={keyHidden ? '显示明文' : '隐藏明文'}
                                  className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] cursor-pointer"
                                >
                                  {keyHidden ? (
                                    <FiEye className="w-3.5 h-3.5" />
                                  ) : (
                                    <FiEyeOff className="w-3.5 h-3.5" />
                                  )}
                                </button>
                              </div>

                              <div className="grid grid-cols-2 gap-2 text-[11px] text-[var(--text-secondary)]">
                                {revealed.provider && (
                                  <div>
                                    厂商：<span className="font-mono text-[var(--text-primary)]">{revealed.provider}</span>
                                  </div>
                                )}
                                {revealed.modelName && (
                                  <div>
                                    模型：<span className="font-mono text-[var(--text-primary)]">{revealed.modelName}</span>
                                  </div>
                                )}
                                {revealed.tokenAmount && revealed.tokenAmount > 0 ? (
                                  <div>
                                    额度：
                                    <span className="font-medium text-[var(--accent-amber)]">
                                      {formatTokenCount(revealed.tokenAmount)}
                                    </span>
                                  </div>
                                ) : null}
                                {revealed.baseUrl && (
                                  <div className="col-span-2 truncate">
                                    Base URL：
                                    <span className="font-mono text-[var(--text-primary)]">
                                      {revealed.baseUrl}
                                    </span>
                                  </div>
                                )}
                              </div>

                              <div className="flex flex-wrap items-center gap-2 pt-1">
                                <Button
                                  variant="secondary"
                                  size="sm"
                                  icon={<FiCopy className="w-3.5 h-3.5" />}
                                  onClick={() => void handleCopyKey(revealed.apiKey)}
                                >
                                  复制 Key
                                </Button>
                              </div>
                            </div>
                          ) : (
                            <div className="flex flex-wrap items-center gap-2">
                              <Button
                                variant="secondary"
                                size="sm"
                                loading={revealingId === env.id}
                                icon={<FiEye className="w-3.5 h-3.5" />}
                                onClick={() => void handleReveal(env)}
                              >
                                查看完整 API Key
                              </Button>
                            </div>
                          )}

                          <div className="pt-2 border-t border-[var(--border-subtle)] flex flex-wrap items-center justify-between gap-2">
                            <label className="inline-flex items-center gap-1.5 text-xs text-[var(--text-secondary)] cursor-pointer select-none">
                              <input
                                type="checkbox"
                                checked={activateChecked}
                                onChange={(e) =>
                                  setActivateOnImportMap((prev) => ({
                                    ...prev,
                                    [env.id]: e.target.checked,
                                  }))
                                }
                                className="rounded border-[var(--border-strong)] accent-[var(--accent-primary)]"
                              />
                              导入后立即设为默认
                            </label>

                            <Button
                              variant="primary"
                              size="sm"
                              loading={importingId === env.id}
                              icon={<FiDownload className="w-3.5 h-3.5" />}
                              onClick={() => void handleImportAiConfig(env)}
                            >
                              {env.claimedAt ? '再次导入 AI 配置' : '一键导入 AI 配置'}
                            </Button>
                          </div>
                        </div>
                      )}
                    </div>
                  )}
                </article>
              )
            })
          )}
        </div>

        {/* 分页 */}
        {pageData && pageData.totalPages > 1 && (
          <footer className="flex items-center justify-between px-5 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-card)] text-xs shrink-0">
            <span className="text-[var(--text-secondary)] tabular-nums">
              第 {pageData.page} / {pageData.totalPages} 页 · 共 {pageData.total} 封
            </span>
            <div className="flex items-center gap-2">
              <Button
                variant="secondary"
                size="sm"
                disabled={!pageData.hasPrevious || loading}
                onClick={() => setPageNum((p) => Math.max(1, p - 1))}
              >
                上一页
              </Button>
              <Button
                variant="secondary"
                size="sm"
                disabled={!pageData.hasNext || loading}
                onClick={() => setPageNum((p) => p + 1)}
              >
                下一页
              </Button>
            </div>
          </footer>
        )}
      </div>
    </div>,
        document.body
      )}

      {/* 一键清理全部已读信封确认弹窗 */}
      <ConfirmDialog
        open={confirmClearOpen}
        title="确认清理全部已读信封？"
        description={
          <div className="space-y-2">
            <p>将清空收件箱中全部已读信封，未读信封将保留，清理后无法恢复。</p>
            {hasUnclaimedReadInPage && (
              <div className="rounded-lg p-2.5 bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)] leading-relaxed">
                其中包含尚未领取的额度或密钥，清理后将无法从收件箱查看或领取；已领取的额度不受影响。
              </div>
            )}
          </div>
        }
        confirmText="确认清理"
        cancelText="取消"
        variant="danger"
        loading={clearingRead}
        onConfirm={() => void handleConfirmClearRead()}
        onCancel={() => {
          if (!clearingRead) setConfirmClearOpen(false)
        }}
      />

      {/* 删除含未领取额度/密钥的单封已读信封确认弹窗 */}
      <ConfirmDialog
        open={Boolean(pendingDeleteEnv)}
        title="确认删除未领取的信封？"
        description={
          pendingDeleteEnv ? (
            <div className="space-y-2">
              <p>
                信封「
                <span className="font-medium text-[var(--text-primary)]">
                  {pendingDeleteEnv.title}
                </span>
                」包含尚未领取的
                {pendingDeleteEnv.hasGrant || pendingDeleteEnv.grantId
                  ? '官方赠送额度'
                  : '加密 API Key'}
                ，删除后将无法再从收件箱查看或领取。
              </p>
              <p className="text-xs text-[var(--text-muted)]">
                如需使用，建议先展开信封完成领取或导入后再删除。
              </p>
            </div>
          ) : undefined
        }
        confirmText="仍然删除"
        cancelText="取消"
        variant="danger"
        loading={Boolean(pendingDeleteEnv && deletingId === pendingDeleteEnv.id)}
        onConfirm={() => {
          if (pendingDeleteEnv) {
            void executeDeleteEnvelope(pendingDeleteEnv)
          }
        }}
        onCancel={() => {
          if (!deletingId) setPendingDeleteEnv(null)
        }}
      />
    </>
  )
}
