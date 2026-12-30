import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  FiCheck,
  FiKey,
  FiMail,
  FiMessageSquare,
  FiRefreshCw,
  FiSearch,
  FiSend,
  FiShield,
  FiTrash2,
  FiUser,
  FiUsers,
} from 'react-icons/fi'
import { adminApi, type AdminPageResponse, type AdminUser } from '@/api/admin'
import {
  communicationApi,
  type AdminSendEnvelopeRequest,
  type EnvelopeCategory,
  type SupportChatMessage,
  type SupportChatThread,
  type UserEnvelope,
} from '@/api/communication'
import { formatGrantTokens, tokenGrantsApi, type PlatformAiChannel } from '@/api/tokenGrants'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'
import { useCommunicationStore } from '@/stores/communicationStore'
import { useNotify } from '@/stores/notify'
import { wsClient } from '@/utils/wsClient'
import { Pager, formatDate, notifyAdminError } from './shared'

type SubTab = 'chat' | 'inbox'

const CATEGORY_OPTIONS: Array<{ value: EnvelopeCategory; label: string }> = [
  { value: 'DEVELOPER', label: '开发者来信' },
  { value: 'PRIZE', label: '奖品发放' },
  { value: 'SYSTEM', label: '系统通知' },
  { value: 'BROADCAST', label: '全站公告' },
]

function categoryLabel(category: string): string {
  const upper = (category || '').toUpperCase()
  return CATEGORY_OPTIONS.find((opt) => opt.value === upper)?.label ?? (category || '开发者来信')
}

function generateBroadcastIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `bc-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`
}

const PROVIDER_PRESETS = ['deepseek', 'openai', 'anthropic', 'xiaomi', 'custom']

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

function formatShortTime(iso?: string): string {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '—'
  return d.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

/**
 * 开发者后台工作台 — 实时沟通与信封派发中心。
 * 含两个清晰子页签：1) 用户实时对话；2) 发送信封通知（定向/广播 + 加密 API Key 附件 + 发件记录）。
 */
export function AdminChatInboxSection() {
  const { notify } = useNotify()
  const adminChatUnreadCount = useCommunicationStore((s) => s.adminChatUnreadCount)
  const setAdminChatUnreadCount = useCommunicationStore((s) => s.setAdminChatUnreadCount)
  const wsConnected = useCommunicationStore((s) => s.wsConnected)

  const [subTab, setSubTab] = useState<SubTab>('chat')

  // ==================== 子页签 1：用户实时对话状态 ====================
  const [threadKeyword, setThreadKeyword] = useState('')
  const [appliedKeyword, setAppliedKeyword] = useState('')
  const [threadPageNum, setThreadPageNum] = useState(1)
  const [threadsPage, setThreadsPage] = useState<AdminPageResponse<SupportChatThread> | null>(null)
  const [threadsLoading, setThreadsLoading] = useState(false)
  const [selectedThreadId, setSelectedThreadId] = useState<string | null>(null)
  const [messages, setMessages] = useState<SupportChatMessage[]>([])
  const [messagesLoading, setMessagesLoading] = useState(false)
  const [replyText, setReplyText] = useState('')
  const [replySending, setReplySending] = useState(false)

  const selectedThreadIdRef = useRef<string | null>(null)
  const threadsPageRef = useRef<AdminPageResponse<SupportChatThread> | null>(null)
  const messagesSeqRef = useRef(0)
  const chatEndRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    selectedThreadIdRef.current = selectedThreadId
  }, [selectedThreadId])

  useEffect(() => {
    threadsPageRef.current = threadsPage
  }, [threadsPage])

  const selectedThread = useMemo(
    () => threadsPage?.items.find((t) => t.id === selectedThreadId) ?? null,
    [threadsPage, selectedThreadId]
  )

  const scrollChatBottom = useCallback(() => {
    requestAnimationFrame(() => {
      chatEndRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' })
    })
  }, [])

  const fetchThreads = useCallback(async () => {
    await Promise.resolve()
    setThreadsLoading(true)
    try {
      const [pageRes, unreadRes] = await Promise.all([
        communicationApi.adminChat.listThreads({
          keyword: appliedKeyword || undefined,
          page: threadPageNum,
          size: 20,
        }),
        communicationApi.adminChat.getUnreadCount(),
      ])
      setThreadsPage(pageRes)
      setAdminChatUnreadCount(unreadRes.unreadCount)
      if (!selectedThreadIdRef.current && pageRes.items.length > 0) {
        setSelectedThreadId(pageRes.items[0].id)
      }
    } catch (error) {
      notifyAdminError(error, '加载用户对话列表失败', notify)
    } finally {
      setThreadsLoading(false)
    }
  }, [appliedKeyword, threadPageNum, notify, setAdminChatUnreadCount])

  useEffect(() => {
    if (subTab !== 'chat') return
    let active = true
    void (async () => {
      await Promise.resolve()
      if (!active) return
      await fetchThreads()
    })()
    return () => {
      active = false
    }
  }, [subTab, fetchThreads])

  const loadThreadMessages = useCallback(
    async (threadId: string) => {
      const seq = ++messagesSeqRef.current
      await Promise.resolve()
      if (messagesSeqRef.current !== seq) return
      setMessagesLoading(true)
      try {
        const list = await communicationApi.adminChat.listMessages(threadId, { limit: 60 })
        if (messagesSeqRef.current !== seq) return
        setMessages(list)
        scrollChatBottom()

        const current = threadsPageRef.current?.items.find((t) => t.id === threadId)
        if (current && current.adminUnreadCount > 0) {
          await communicationApi.adminChat.markRead(threadId).catch(() => {})
          setThreadsPage((prev) =>
            prev
              ? {
                  ...prev,
                  items: prev.items.map((item) =>
                    item.id === threadId ? { ...item, adminUnreadCount: 0 } : item
                  ),
                }
              : prev
          )
          void communicationApi.adminChat
            .getUnreadCount()
            .then((r) => setAdminChatUnreadCount(r.unreadCount))
            .catch(() => {})
        }
      } catch (error) {
        if (messagesSeqRef.current === seq) {
          notifyAdminError(error, '加载消息记录失败', notify)
        }
      } finally {
        if (messagesSeqRef.current === seq) {
          setMessagesLoading(false)
        }
      }
    },
    [notify, scrollChatBottom, setAdminChatUnreadCount]
  )

  useEffect(() => {
    if (subTab !== 'chat' || !selectedThreadId) return
    let active = true
    void (async () => {
      await Promise.resolve()
      if (!active) return
      await loadThreadMessages(selectedThreadId)
    })()
    return () => {
      active = false
    }
  }, [subTab, selectedThreadId, loadThreadMessages])

  // 实时监听用户消息与已读回执
  useEffect(() => {
    const unsubMsg = wsClient.on('chat.message', (payload) => {
      if (!payload?.message || !payload.threadId) return

      const isActiveThread = selectedThreadIdRef.current === payload.threadId
      if (isActiveThread) {
        setMessages((prev) => mergeMessages(prev, [payload.message]))
        scrollChatBottom()
        if (payload.message.senderRole === 'USER') {
          void communicationApi.adminChat.markRead(payload.threadId).catch(() => {})
        }
      }

      setThreadsPage((prev) => {
        if (!prev) return prev
        const existing = prev.items.find((t) => t.id === payload.threadId)
        if (!existing) {
          // 新用户首条消息：在首页时触发列表刷新
          if (prev.page === 1) {
            void fetchThreads()
          }
          return prev
        }
        const updated: SupportChatThread = {
          ...existing,
          lastMessagePreview: payload.lastMessagePreview ?? payload.message.content.slice(0, 180),
          lastMessageAt: payload.lastMessageAt ?? payload.message.createdAt,
          adminUnreadCount: isActiveThread
            ? 0
            : typeof payload.adminUnreadCount === 'number'
              ? payload.adminUnreadCount
              : payload.message.senderRole === 'USER'
                ? existing.adminUnreadCount + 1
                : existing.adminUnreadCount,
          userOnline: payload.message.senderRole === 'USER' ? true : existing.userOnline,
        }
        const rest = prev.items.filter((t) => t.id !== payload.threadId)
        return { ...prev, items: [updated, ...rest] }
      })
    })

    const unsubRead = wsClient.on('chat.read', (payload) => {
      if (!payload?.threadId) return
      if (payload.readBy === 'ADMIN') {
        setThreadsPage((prev) =>
          prev
            ? {
                ...prev,
                items: prev.items.map((t) =>
                  t.id === payload.threadId ? { ...t, adminUnreadCount: 0 } : t
                ),
              }
            : prev
        )
      } else if (payload.readBy === 'USER') {
        if (selectedThreadIdRef.current === payload.threadId) {
          const readAtIso = payload.readAt || new Date().toISOString()
          setMessages((prev) =>
            prev.map((m) =>
              m.senderRole === 'ADMIN' && !m.readAt ? { ...m, readAt: readAtIso } : m
            )
          )
        }
      }
    })

    return () => {
      unsubMsg()
      unsubRead()
    }
  }, [fetchThreads, scrollChatBottom])

  const handleAdminReply = async () => {
    if (!selectedThreadId) return
    const content = replyText.trim()
    if (!content || replySending) return
    setReplySending(true)
    try {
      const sent = await communicationApi.adminChat.reply(selectedThreadId, content)
      setReplyText('')
      setMessages((prev) => mergeMessages(prev, [sent]))
      setThreadsPage((prev) => {
        if (!prev) return prev
        const target = prev.items.find((t) => t.id === selectedThreadId)
        if (!target) return prev
        const updated: SupportChatThread = {
          ...target,
          lastMessagePreview: content.slice(0, 180),
          lastMessageAt: sent.createdAt,
          adminUnreadCount: 0,
        }
        return {
          ...prev,
          items: [updated, ...prev.items.filter((t) => t.id !== selectedThreadId)],
        }
      })
      scrollChatBottom()
    } catch (error) {
      notifyAdminError(error, '回复消息失败', notify)
    } finally {
      setReplySending(false)
    }
  }

  const handleMarkSelectedRead = async () => {
    if (!selectedThreadId) return
    try {
      await communicationApi.adminChat.markRead(selectedThreadId)
      setThreadsPage((prev) =>
        prev
          ? {
              ...prev,
              items: prev.items.map((t) =>
                t.id === selectedThreadId ? { ...t, adminUnreadCount: 0 } : t
              ),
            }
          : prev
      )
      const unreadRes = await communicationApi.adminChat.getUnreadCount()
      setAdminChatUnreadCount(unreadRes.unreadCount)
      notify('已标记该会话为已读', 'success')
    } catch (error) {
      notifyAdminError(error, '标记已读失败', notify)
    }
  }

  // ==================== 子页签 2：发送信封通知状态 ====================
  const [broadcastAll, setBroadcastAll] = useState(false)
  const [usersList, setUsersList] = useState<AdminUser[]>([])
  const [userSearch, setUserSearch] = useState('')
  const [recipientUserId, setRecipientUserId] = useState('')
  const [senderName, setSenderName] = useState('开发者')
  const [category, setCategory] = useState<EnvelopeCategory>('DEVELOPER')
  const [title, setTitle] = useState('')
  const [body, setBody] = useState('')
  const [attachSecret, setAttachSecret] = useState(false)
  const [grantManagedTokens, setGrantManagedTokens] = useState(false)
  const [platformChannels, setPlatformChannels] = useState<PlatformAiChannel[]>([])
  const [grantChannelId, setGrantChannelId] = useState('')
  const [grantExpiresInDays, setGrantExpiresInDays] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [provider, setProvider] = useState('deepseek')
  const [baseUrl, setBaseUrl] = useState('https://api.deepseek.com/v1')
  const [modelName, setModelName] = useState('deepseek-chat')
  const [tokenAmount, setTokenAmount] = useState('')
  const [sendingEnvelope, setSendingEnvelope] = useState(false)
  const [usersSearching, setUsersSearching] = useState(false)
  const [pendingBroadcast, setPendingBroadcast] = useState<{
    payload: AdminSendEnvelopeRequest
    channelName?: string
  } | null>(null)

  const sendingEnvelopeRef = useRef(false)
  const broadcastIdempotencyKeyRef = useRef<string | null>(null)
  const broadcastFingerprintRef = useRef<string | null>(null)
  const channelsLoadedRef = useRef(false)
  const usersInitializedRef = useRef(false)
  const userSearchTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const userSearchSeqRef = useRef(0)

  const [sentPageNum, setSentPageNum] = useState(1)
  const [sentPage, setSentPage] = useState<AdminPageResponse<UserEnvelope> | null>(null)
  const [sentLoading, setSentLoading] = useState(false)
  const [deletingSentId, setDeletingSentId] = useState<string | null>(null)
  const [clearingReadSent, setClearingReadSent] = useState(false)
  const [confirmClearSentOpen, setConfirmClearSentOpen] = useState(false)
  const deletingSentIdRef = useRef<string | null>(null)
  const clearingReadSentRef = useRef(false)

  const fetchSentEnvelopes = useCallback(async () => {
    await Promise.resolve()
    setSentLoading(true)
    try {
      const res = await communicationApi.adminInbox.listSent(sentPageNum, 15)
      setSentPage(res)
    } catch (error) {
      notifyAdminError(error, '加载发件记录失败', notify)
    } finally {
      setSentLoading(false)
    }
  }, [sentPageNum, notify])

  // 发件记录随页码与切回 inbox 页签刷新
  useEffect(() => {
    if (subTab !== 'inbox') return
    let active = true
    void (async () => {
      await Promise.resolve()
      if (!active) return
      await fetchSentEnvelopes()
    })()
    return () => {
      active = false
    }
  }, [subTab, fetchSentEnvelopes])

  // 平台赞助通道仅在首次切入 inbox 时一次性加载，避免翻页重复拉取
  useEffect(() => {
    if (subTab !== 'inbox' || channelsLoadedRef.current) return
    channelsLoadedRef.current = true
    let active = true
    void tokenGrantsApi.admin
      .listChannels()
      .then((list) => {
        if (!active) return
        const enabled = (list || []).filter((c) => c.enabled)
        setPlatformChannels(enabled)
        const def = enabled.find((c) => c.isDefault) || enabled[0]
        if (def) {
          setGrantChannelId((prev) => prev || def.id)
        }
      })
      .catch(() => {
        if (active) channelsLoadedRef.current = false
      })
    return () => {
      active = false
    }
  }, [subTab])

  // 收件用户列表：初次切入立即加载前 50 名，输入关键词时 250ms 防抖远程搜索
  const fetchRecipientUsers = useCallback((keyword: string) => {
    const seq = ++userSearchSeqRef.current
    setUsersSearching(true)
    void adminApi
      .users(1, 50, keyword.trim() || undefined)
      .then((res) => {
        if (userSearchSeqRef.current !== seq) return
        setUsersList(res.items || [])
      })
      .catch(() => {})
      .finally(() => {
        if (userSearchSeqRef.current === seq) {
          setUsersSearching(false)
        }
      })
  }, [])

  useEffect(() => {
    if (subTab !== 'inbox' || usersInitializedRef.current) return
    usersInitializedRef.current = true
    let active = true
    void Promise.resolve().then(() => {
      if (active) fetchRecipientUsers('')
    })
    return () => {
      active = false
    }
  }, [subTab, fetchRecipientUsers])

  useEffect(() => {
    return () => {
      if (userSearchTimerRef.current !== null) {
        clearTimeout(userSearchTimerRef.current)
        userSearchTimerRef.current = null
      }
      userSearchSeqRef.current += 1
    }
  }, [])

  const handleUserSearchChange = (nextKeyword: string) => {
    setUserSearch(nextKeyword)
    if (userSearchTimerRef.current !== null) {
      clearTimeout(userSearchTimerRef.current)
      userSearchTimerRef.current = null
    }
    userSearchTimerRef.current = setTimeout(() => {
      userSearchTimerRef.current = null
      fetchRecipientUsers(nextKeyword)
    }, 250)
  }

  const filteredUsers = useMemo(() => {
    const q = userSearch.trim().toLowerCase()
    if (!q) return usersList.slice(0, 50)
    return usersList
      .filter(
        (u) =>
          u.email.toLowerCase().includes(q) ||
          (u.displayName || '').toLowerCase().includes(q) ||
          u.id.toLowerCase().includes(q)
      )
      .slice(0, 50)
  }, [usersList, userSearch])

  // 广播表单内容变更或退出广播模式时清空挂起的幂等键，确保下次新广播使用全新 key
  useEffect(() => {
    broadcastIdempotencyKeyRef.current = null
    broadcastFingerprintRef.current = null
  }, [
    broadcastAll,
    category,
    senderName,
    title,
    body,
    grantManagedTokens,
    grantChannelId,
    tokenAmount,
    grantExpiresInDays,
    attachSecret,
    apiKey,
    provider,
    baseUrl,
    modelName,
  ])

  const executeSendEnvelope = async (payload: AdminSendEnvelopeRequest) => {
    if (sendingEnvelopeRef.current) return
    sendingEnvelopeRef.current = true
    setSendingEnvelope(true)
    try {
      const res = await communicationApi.adminInbox.send(payload)
      notify(
        res.broadcast
          ? `全员信封已派发给 ${res.sentCount} 位用户`
          : payload.grantManagedTokens
            ? '托管 Token 额度已签发并通过信封实时推送'
            : '开发者信封已发送并实时推送',
        'success'
      )
      broadcastIdempotencyKeyRef.current = null
      broadcastFingerprintRef.current = null
      setPendingBroadcast(null)
      setTitle('')
      setBody('')
      setApiKey('')
      setTokenAmount('')
      setGrantExpiresInDays('')
      setSentPageNum(1)
      void fetchSentEnvelopes()
    } catch (error) {
      notifyAdminError(error, '发送信封失败', notify)
    } finally {
      sendingEnvelopeRef.current = false
      setSendingEnvelope(false)
    }
  }

  const handleSendEnvelope = async (e: React.FormEvent) => {
    e.preventDefault()
    if (sendingEnvelopeRef.current) return
    if (!title.trim() || !body.trim()) {
      notify('请填写信封标题与正文内容', 'warning')
      return
    }
    if (!broadcastAll && !recipientUserId.trim()) {
      notify('请选择目标用户或切换为全员广播', 'warning')
      return
    }
    if (grantManagedTokens && platformChannels.length === 0) {
      notify('暂无可用平台赞助通道，请先创建并启用赞助通道', 'warning')
      return
    }
    if (attachSecret && !apiKey.trim()) {
      notify('已勾选附带外部加密 API Key，请填写完整的 API Key', 'warning')
      return
    }

    const rawTokens = tokenAmount.trim()
    let parsedTokens: number | undefined
    if (grantManagedTokens || attachSecret) {
      if (rawTokens) {
        if (!/^\d+$/.test(rawTokens)) {
          notify('Token 额度必须为正整数', 'warning')
          return
        }
        const num = Number(rawTokens)
        if (!Number.isSafeInteger(num) || num <= 0) {
          notify('Token 额度必须为大于 0 的正整数', 'warning')
          return
        }
        parsedTokens = num
      }
      if (grantManagedTokens && !parsedTokens) {
        notify('赠送平台托管额度时请填写大于 0 的正整数 Token 数量', 'warning')
        return
      }
    }

    let parsedExpDays: number | undefined
    if (grantManagedTokens && grantExpiresInDays.trim()) {
      const rawDays = grantExpiresInDays.trim()
      if (!/^\d+$/.test(rawDays) || Number.parseInt(rawDays, 10) <= 0) {
        notify('有效天数必须为大于 0 的正整数（留空表示长期有效）', 'warning')
        return
      }
      parsedExpDays = Number.parseInt(rawDays, 10)
    }

    const payload: AdminSendEnvelopeRequest = {
      recipientUserId: broadcastAll ? undefined : recipientUserId.trim(),
      broadcastAll,
      senderName: senderName.trim() || '开发者',
      category: broadcastAll && category === 'DEVELOPER' ? 'BROADCAST' : category,
      title: title.trim(),
      body: body.trim(),
      ...(grantManagedTokens
        ? {
            grantManagedTokens: true,
            grantChannelId: grantChannelId || undefined,
            tokenAmount: parsedTokens,
            grantExpiresInDays: parsedExpDays,
          }
        : attachSecret
          ? {
              apiKey: apiKey.trim(),
              provider: provider.trim() || undefined,
              baseUrl: baseUrl.trim() || undefined,
              modelName: modelName.trim() || undefined,
              ...(parsedTokens ? { tokenAmount: parsedTokens } : {}),
            }
          : {}),
    }

    if (broadcastAll) {
      const fingerprint = JSON.stringify(payload)
      if (!broadcastIdempotencyKeyRef.current || broadcastFingerprintRef.current !== fingerprint) {
        broadcastIdempotencyKeyRef.current = generateBroadcastIdempotencyKey()
        broadcastFingerprintRef.current = fingerprint
      }
      const ch = platformChannels.find((c) => c.id === grantChannelId)
      setPendingBroadcast({
        payload: {
          ...payload,
          idempotencyKey: broadcastIdempotencyKeyRef.current,
        },
        channelName: ch ? `${ch.name} · ${ch.defaultModel}` : undefined,
      })
      return
    }

    await executeSendEnvelope(payload)
  }

  const handleDeleteSentEnvelope = async (env: UserEnvelope) => {
    if (!env.isRead || deletingSentIdRef.current || clearingReadSentRef.current) return
    deletingSentIdRef.current = env.id
    setDeletingSentId(env.id)
    try {
      const res = await communicationApi.adminInbox.deleteSent(env.id)
      if (!res?.deleted) {
        notify('该发件记录已不存在或状态已变更，已刷新列表', 'info')
        await fetchSentEnvelopes()
        return
      }
      notify('已删除该条发件记录', 'success')
      const remainingOnPage = (sentPage?.items ?? []).filter((item) => item.id !== env.id)
      if (remainingOnPage.length === 0 && sentPageNum > 1) {
        setSentPageNum((p) => Math.max(1, p - 1))
      } else {
        await fetchSentEnvelopes()
      }
    } catch (error) {
      notifyAdminError(error, '删除发件记录失败', notify)
    } finally {
      deletingSentIdRef.current = null
      setDeletingSentId(null)
    }
  }

  const handleConfirmClearReadSent = async () => {
    if (clearingReadSentRef.current) return
    clearingReadSentRef.current = true
    setClearingReadSent(true)
    try {
      const res = await communicationApi.adminInbox.deleteAllReadSent()
      setConfirmClearSentOpen(false)
      const deletedCount = res?.deletedCount ?? 0
      if (deletedCount === 0) {
        notify('暂无可清理的已读发件记录', 'info')
        return
      }
      notify(`已清理 ${deletedCount} 条已读发件记录`, 'success')
      if (sentPageNum !== 1) {
        setSentPageNum(1)
      } else {
        await fetchSentEnvelopes()
      }
    } catch (error) {
      notifyAdminError(error, '清理已读发件记录失败', notify)
    } finally {
      clearingReadSentRef.current = false
      setClearingReadSent(false)
    }
  }

  return (
    <div className="space-y-4">
      {/* 顶部子页签切换条 */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="inline-flex items-center p-1 rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
          <button
            type="button"
            onClick={() => setSubTab('chat')}
            className={[
              'inline-flex items-center gap-2 px-3.5 py-1.5 rounded-lg text-xs font-medium transition-all cursor-pointer',
              subTab === 'chat'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            <FiMessageSquare className="w-3.5 h-3.5" />
            <span>用户实时对话</span>
            {adminChatUnreadCount > 0 && (
              <Badge variant="accent" size="sm" pill>
                {adminChatUnreadCount}
              </Badge>
            )}
          </button>

          <button
            type="button"
            onClick={() => setSubTab('inbox')}
            className={[
              'inline-flex items-center gap-2 px-3.5 py-1.5 rounded-lg text-xs font-medium transition-all cursor-pointer',
              subTab === 'inbox'
                ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            ].join(' ')}
          >
            <FiMail className="w-3.5 h-3.5" />
            <span>发送信封通知</span>
          </button>
        </div>

        <Badge variant={wsConnected ? 'sage' : 'amber'} size="sm" dot pill>
          {wsConnected ? 'WebSocket 实时通道已连接' : 'WebSocket 重连中'}
        </Badge>
      </div>

      {/* ==================== 1. 用户实时对话 ==================== */}
      {subTab === 'chat' && (
        <Card padding="none" className="overflow-hidden">
          <div className="grid grid-cols-1 lg:grid-cols-[320px_1fr] min-h-[540px]">
            {/* 左侧会话列表 */}
            <aside className="border-b lg:border-b-0 lg:border-r border-[var(--border-subtle)] flex flex-col bg-[var(--surface-elevated)]">
              <div className="p-3 border-b border-[var(--border-subtle)] flex items-center gap-2">
                <div className="relative flex-1">
                  <FiSearch className="w-3.5 h-3.5 text-[var(--text-muted)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
                  <input
                    type="text"
                    value={threadKeyword}
                    onChange={(e) => setThreadKeyword(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') {
                        setThreadPageNum(1)
                        setAppliedKeyword(threadKeyword.trim())
                      }
                    }}
                    placeholder="搜索用户邮箱/昵称..."
                    aria-label="搜索会话用户"
                    className="w-full pl-8 pr-2.5 py-1.5 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                  />
                </div>
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={() => {
                    setThreadPageNum(1)
                    setAppliedKeyword(threadKeyword.trim())
                  }}
                >
                  搜索
                </Button>
                <button
                  type="button"
                  onClick={() => void fetchThreads()}
                  aria-label="刷新会话列表"
                  className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] cursor-pointer"
                >
                  <FiRefreshCw className={`w-3.5 h-3.5 ${threadsLoading ? 'animate-spin' : ''}`} />
                </button>
              </div>

              <div className="flex-1 overflow-y-auto divide-y divide-[var(--border-subtle)] max-h-[460px] lg:max-h-[500px]">
                {threadsLoading && !threadsPage ? (
                  <p className="py-10 text-center text-xs text-[var(--text-muted)]">加载会话中...</p>
                ) : (threadsPage?.items.length ?? 0) === 0 ? (
                  <p className="py-10 text-center text-xs text-[var(--text-muted)]">暂无用户对话</p>
                ) : (
                  threadsPage?.items.map((thread) => {
                    const active = thread.id === selectedThreadId
                    return (
                      <button
                        key={thread.id}
                        type="button"
                        onClick={() => setSelectedThreadId(thread.id)}
                        className={[
                          'w-full text-left px-3.5 py-3 transition-colors cursor-pointer',
                          active
                            ? 'bg-[var(--accent-primary-soft)]/60'
                            : 'hover:bg-[var(--surface-subtle)]/70',
                        ].join(' ')}
                      >
                        <div className="flex items-center justify-between gap-2 mb-1">
                          <div className="flex items-center gap-1.5 min-w-0">
                            <span
                              className={`w-2 h-2 rounded-full shrink-0 ${
                                thread.userOnline ? 'bg-[var(--accent-sage)]' : 'bg-[var(--border-strong)]'
                              }`}
                              title={thread.userOnline ? '用户在线' : '用户离线'}
                            />
                            <span className="text-xs font-semibold text-[var(--text-primary)] truncate">
                              {thread.userDisplayName || thread.userEmail || thread.userId.slice(0, 8)}
                            </span>
                          </div>
                          {thread.adminUnreadCount > 0 && (
                            <Badge variant="accent" size="sm" pill>
                              {thread.adminUnreadCount}
                            </Badge>
                          )}
                        </div>
                        {thread.userEmail && (
                          <p className="text-[11px] font-mono text-[var(--text-muted)] truncate mb-1">
                            {thread.userEmail}
                          </p>
                        )}
                        <div className="flex items-center justify-between gap-2 text-[11px] text-[var(--text-secondary)]">
                          <span className="truncate">
                            {thread.lastMessagePreview || '暂无消息'}
                          </span>
                          <span className="tabular-nums text-[var(--text-muted)] shrink-0">
                            {formatShortTime(thread.lastMessageAt)}
                          </span>
                        </div>
                      </button>
                    )
                  })
                )}
              </div>

              {threadsPage && threadsPage.totalPages > 1 && (
                <div className="flex items-center justify-between px-3 py-2 border-t border-[var(--border-subtle)] text-[11px] bg-[var(--surface-card)]">
                  <span className="text-[var(--text-muted)] tabular-nums">
                    {threadsPage.page}/{threadsPage.totalPages} 页
                  </span>
                  <div className="flex gap-1.5">
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={!threadsPage.hasPrevious}
                      onClick={() => setThreadPageNum((p) => Math.max(1, p - 1))}
                    >
                      上页
                    </Button>
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={!threadsPage.hasNext}
                      onClick={() => setThreadPageNum((p) => p + 1)}
                    >
                      下页
                    </Button>
                  </div>
                </div>
              )}
            </aside>

            {/* 右侧双向对话面板 */}
            <section className="flex flex-col bg-[var(--surface-canvas)] min-h-[460px]">
              {!selectedThread ? (
                <div className="flex-1 flex items-center justify-center p-8 text-sm text-[var(--text-muted)]">
                  请从左侧选择一个用户会话开始实时回复
                </div>
              ) : (
                <>
                  <header className="flex flex-wrap items-center justify-between gap-2 px-4 py-3 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]">
                    <div className="min-w-0">
                      <div className="flex items-center gap-2">
                        <h3 className="text-sm font-semibold text-[var(--text-primary)] truncate">
                          {selectedThread.userDisplayName || selectedThread.userEmail || '用户'}
                        </h3>
                        <Badge variant={selectedThread.userOnline ? 'sage' : 'neutral'} size="sm" dot pill>
                          {selectedThread.userOnline ? '在线' : '离线'}
                        </Badge>
                      </div>
                      {selectedThread.userEmail && (
                        <p className="text-xs font-mono text-[var(--text-muted)] truncate">
                          {selectedThread.userEmail}
                        </p>
                      )}
                    </div>

                    <div className="flex items-center gap-2">
                      <Button
                        variant="secondary"
                        size="sm"
                        icon={<FiCheck className="w-3.5 h-3.5" />}
                        onClick={() => void handleMarkSelectedRead()}
                      >
                        标记已读
                      </Button>
                    </div>
                  </header>

                  <div className="flex-1 overflow-y-auto px-4 py-4 space-y-3 max-h-[380px]">
                    {messagesLoading && messages.length === 0 ? (
                      <p className="py-10 text-center text-xs text-[var(--text-muted)]">加载消息中...</p>
                    ) : messages.length === 0 ? (
                      <p className="py-10 text-center text-xs text-[var(--text-muted)]">该会话暂无历史消息</p>
                    ) : (
                      messages.map((msg) => {
                        const isAdminMsg = msg.senderRole === 'ADMIN'
                        return (
                          <div
                            key={msg.id}
                            className={`flex flex-col ${isAdminMsg ? 'items-end' : 'items-start'}`}
                          >
                            <div className="flex items-center gap-1.5 mb-1 px-1 text-[11px] text-[var(--text-muted)]">
                              <span>{isAdminMsg ? msg.senderName || '开发者' : msg.senderName || '用户'}</span>
                              <span className="tabular-nums">{formatShortTime(msg.createdAt)}</span>
                            </div>
                            <div
                              className={`flex items-end gap-1.5 max-w-[88%] ${
                                isAdminMsg ? 'justify-end' : 'justify-start'
                              }`}
                            >
                              {isAdminMsg && (
                                <span
                                  data-testid={`admin-chat-read-status-${msg.id}`}
                                  title={
                                    msg.readAt
                                      ? `已读于 ${formatShortTime(msg.readAt)}`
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
                                  isAdminMsg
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
                    <div ref={chatEndRef} />
                  </div>

                  <footer className="p-3 border-t border-[var(--border-subtle)] bg-[var(--surface-card)]">
                    <div className="flex items-end gap-2">
                      <textarea
                        value={replyText}
                        onChange={(e) => setReplyText(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                            e.preventDefault()
                            void handleAdminReply()
                          }
                        }}
                        rows={2}
                        maxLength={4000}
                        placeholder="输入开发者回复，Enter 发送，Shift+Enter 换行..."
                        aria-label="开发者回复输入框"
                        className="flex-1 resize-none rounded-xl px-3 py-2 text-sm bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                      />
                      <Button
                        variant="primary"
                        size="md"
                        loading={replySending}
                        disabled={!replyText.trim()}
                        icon={<FiSend className="w-3.5 h-3.5" />}
                        onClick={() => void handleAdminReply()}
                        className="h-[58px] shrink-0"
                      >
                        回复
                      </Button>
                    </div>
                  </footer>
                </>
              )}
            </section>
          </div>
        </Card>
      )}

      {/* ==================== 2. 发送信封通知 ==================== */}
      {subTab === 'inbox' && (
        <div className="grid grid-cols-1 xl:grid-cols-[1.05fr_1fr] gap-5 items-start">
          {/* 发送表单 */}
          <Card padding="md">
            <form onSubmit={(e) => void handleSendEnvelope(e)} className="space-y-4">
              <div className="flex items-center justify-between gap-2 pb-3 border-b border-[var(--border-subtle)]">
                <div>
                  <h3 className="text-sm font-semibold text-[var(--text-primary)]">撰写开发者信封</h3>
                  <p className="text-xs text-[var(--text-muted)] mt-0.5">
                    支持定向发给单用户或全员广播，API Key 附件将在服务端 AES-256-GCM 加密落库
                  </p>
                </div>
              </div>

              {/* 发送对象模式 */}
              <div className="flex flex-wrap items-center gap-2">
                <button
                  type="button"
                  onClick={() => setBroadcastAll(false)}
                  className={[
                    'inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border cursor-pointer transition-colors',
                    !broadcastAll
                      ? 'bg-[var(--accent-primary-soft)] border-[var(--accent-primary-border)] text-[var(--accent-primary)]'
                      : 'bg-[var(--surface-card)] border-[var(--border-default)] text-[var(--text-secondary)]',
                  ].join(' ')}
                >
                  <FiUser className="w-3.5 h-3.5" />
                  指定用户
                </button>
                <button
                  type="button"
                  onClick={() => setBroadcastAll(true)}
                  className={[
                    'inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border cursor-pointer transition-colors',
                    broadcastAll
                      ? 'bg-[var(--accent-primary-soft)] border-[var(--accent-primary-border)] text-[var(--accent-primary)]'
                      : 'bg-[var(--surface-card)] border-[var(--border-default)] text-[var(--text-secondary)]',
                  ].join(' ')}
                >
                  <FiUsers className="w-3.5 h-3.5" />
                  全员广播
                </button>
              </div>

              {!broadcastAll && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2">
                    <label className="block text-xs font-medium text-[var(--text-secondary)]">
                      选择收件用户
                    </label>
                    {usersSearching && (
                      <span className="text-[11px] text-[var(--text-muted)]">检索中…</span>
                    )}
                  </div>
                  <input
                    type="text"
                    value={userSearch}
                    onChange={(e) => handleUserSearchChange(e.target.value)}
                    placeholder="按邮箱或昵称搜索用户..."
                    className="w-full px-3 py-1.5 rounded-lg text-xs bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                  />
                  <select
                    value={recipientUserId}
                    onChange={(e) => setRecipientUserId(e.target.value)}
                    aria-label="收件用户"
                    className="w-full px-3 py-2 rounded-lg text-xs bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                  >
                    <option value="">-- 请选择用户 --</option>
                    {filteredUsers.map((u) => (
                      <option key={u.id} value={u.id}>
                        {u.displayName ? `${u.displayName} (${u.email})` : u.email}
                      </option>
                    ))}
                  </select>
                </div>
              )}

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div className="space-y-1">
                  <label className="block text-xs font-medium text-[var(--text-secondary)]">
                    信封分类
                  </label>
                  <select
                    value={category}
                    onChange={(e) => setCategory(e.target.value as EnvelopeCategory)}
                    className="w-full px-3 py-2 rounded-lg text-xs bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                  >
                    {CATEGORY_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </select>
                </div>

                <div className="space-y-1">
                  <label className="block text-xs font-medium text-[var(--text-secondary)]">
                    发件人署名
                  </label>
                  <input
                    type="text"
                    value={senderName}
                    onChange={(e) => setSenderName(e.target.value)}
                    maxLength={100}
                    placeholder="开发者"
                    className="w-full px-3 py-2 rounded-lg text-xs bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                  />
                </div>
              </div>

              <div className="space-y-1">
                <label className="block text-xs font-medium text-[var(--text-secondary)]">
                  信封标题
                </label>
                <input
                  type="text"
                  value={title}
                  onChange={(e) => setTitle(e.target.value)}
                  maxLength={200}
                  required
                  placeholder="例如：欢迎体验 DevKnowledge / 你的专属 API Key 已送达"
                  className="w-full px-3 py-2 rounded-lg text-sm bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                />
              </div>

              <div className="space-y-1">
                <label className="block text-xs font-medium text-[var(--text-secondary)]">
                  信封正文
                </label>
                <textarea
                  value={body}
                  onChange={(e) => setBody(e.target.value)}
                  rows={4}
                  maxLength={10000}
                  required
                  placeholder="输入要传达给用户的详细内容..."
                  className="w-full px-3 py-2 rounded-lg text-sm bg-[var(--surface-canvas)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                />
              </div>

              {/* 方案 2 推荐：附带平台托管 Token 额度（后端代发请求，绝不暴露平台主 Key） */}
              <div className="rounded-xl p-3.5 bg-[var(--surface-subtle)] border border-[var(--border-default)] space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 text-xs font-medium text-[var(--text-primary)]">
                    <FiShield className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
                    <span>赠送平台托管 Token 额度（推荐 · 不暴露主 Key）</span>
                  </div>
                  <button
                    type="button"
                    onClick={() => {
                      const next = !grantManagedTokens
                      setGrantManagedTokens(next)
                      if (next) {
                        setAttachSecret(false)
                        setApiKey('')
                        if (!tokenAmount.trim()) setTokenAmount('1000000')
                      } else {
                        setTokenAmount('')
                        setGrantExpiresInDays('')
                      }
                    }}
                    className={[
                      'px-2.5 py-1 rounded-md text-xs font-medium border transition-colors cursor-pointer',
                      grantManagedTokens
                        ? 'bg-[var(--accent-primary)] text-[var(--text-inverse)] border-[var(--accent-primary)]'
                        : 'bg-[var(--surface-card)] text-[var(--text-secondary)] border-[var(--border-default)] hover:text-[var(--text-primary)]',
                    ].join(' ')}
                  >
                    {grantManagedTokens ? '已启用托管赠送' : '启用托管赠送'}
                  </button>
                </div>

                {grantManagedTokens && (
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 pt-1">
                    <div className="sm:col-span-2 space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">
                        选择平台赞助通道
                      </label>
                      {platformChannels.length === 0 ? (
                        <p className="text-[11px] text-[var(--accent-amber)]">
                          暂无可用通道，请先在「新人幸运转盘 → 赞助通道与额度账本」中创建并启用通道。
                        </p>
                      ) : (
                        <select
                          value={grantChannelId}
                          onChange={(e) => setGrantChannelId(e.target.value)}
                          className="w-full px-3 py-1.5 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                        >
                          {platformChannels.map((c) => (
                            <option key={c.id} value={c.id}>
                              {c.name} · {c.defaultModel}
                              {c.isDefault ? '（默认）' : ''}
                            </option>
                          ))}
                        </select>
                      )}
                    </div>
                    <div className="space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">
                        赠送 Token 额度（必填）
                      </label>
                      <input
                        type="number"
                        min={1}
                        value={tokenAmount}
                        onChange={(e) => setTokenAmount(e.target.value)}
                        placeholder="如 1000000"
                        className="w-full px-3 py-1.5 rounded-lg text-xs font-mono bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                      />
                    </div>
                    <div className="space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">
                        有效天数（留空长期有效）
                      </label>
                      <input
                        type="number"
                        min={1}
                        value={grantExpiresInDays}
                        onChange={(e) => setGrantExpiresInDays(e.target.value)}
                        placeholder="如 30"
                        className="w-full px-3 py-1.5 rounded-lg text-xs font-mono bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                      />
                    </div>
                  </div>
                )}
              </div>

              {/* 可选加密 API Key 附件（兼容第三方外部独立子 Key） */}
              <div className="rounded-xl p-3.5 bg-[var(--surface-subtle)] border border-[var(--border-default)] space-y-3">
                <label className="inline-flex items-center gap-2 text-xs font-medium text-[var(--text-primary)] cursor-pointer select-none">
                  <input
                    type="checkbox"
                    checked={attachSecret}
                    onChange={(e) => {
                      const next = e.target.checked
                      setAttachSecret(next)
                      if (next) {
                        if (grantManagedTokens) {
                          setGrantManagedTokens(false)
                          setTokenAmount('')
                          setGrantExpiresInDays('')
                        }
                      } else {
                        setTokenAmount('')
                      }
                    }}
                    className="rounded accent-[var(--accent-primary)]"
                  />
                  <FiKey className="w-3.5 h-3.5 text-[var(--accent-amber)]" />
                  附带外部加密 API Key / AI 配置（用户可在信封内查看或一键导入）
                </label>

                {attachSecret && (
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 pt-1">
                    <div className="sm:col-span-2 space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">
                        API Key（AES-256-GCM 加密存储）
                      </label>
                      <input
                        type="password"
                        value={apiKey}
                        onChange={(e) => setApiKey(e.target.value)}
                        placeholder="sk-..."
                        autoComplete="off"
                        className="w-full px-3 py-1.5 rounded-lg text-xs font-mono bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                      />
                    </div>

                    <div className="space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">厂商 Provider</label>
                      <select
                        value={provider}
                        onChange={(e) => setProvider(e.target.value)}
                        className="w-full px-3 py-1.5 rounded-lg text-xs bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                      >
                        {PROVIDER_PRESETS.map((p) => (
                          <option key={p} value={p}>
                            {p}
                          </option>
                        ))}
                      </select>
                    </div>

                    <div className="space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">默认模型 Model</label>
                      <input
                        type="text"
                        value={modelName}
                        onChange={(e) => setModelName(e.target.value)}
                        placeholder="deepseek-chat"
                        className="w-full px-3 py-1.5 rounded-lg text-xs font-mono bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                      />
                    </div>

                    <div className="space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">Base URL</label>
                      <input
                        type="text"
                        value={baseUrl}
                        onChange={(e) => setBaseUrl(e.target.value)}
                        placeholder="https://api.deepseek.com/v1"
                        className="w-full px-3 py-1.5 rounded-lg text-xs font-mono bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                      />
                    </div>

                    <div className="space-y-1">
                      <label className="block text-[11px] text-[var(--text-secondary)]">
                        赠送 Token 额度（可选）
                      </label>
                      <input
                        type="number"
                        min={0}
                        value={tokenAmount}
                        onChange={(e) => setTokenAmount(e.target.value)}
                        placeholder="例如 100000"
                        className="w-full px-3 py-1.5 rounded-lg text-xs font-mono bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)]"
                      />
                    </div>
                  </div>
                )}
              </div>

              <div className="flex justify-end">
                <Button
                  type="submit"
                  variant="primary"
                  loading={sendingEnvelope}
                  disabled={sendingEnvelope || (grantManagedTokens && platformChannels.length === 0)}
                  title={
                    grantManagedTokens && platformChannels.length === 0
                      ? '请先创建并启用至少一个平台赞助通道'
                      : undefined
                  }
                  icon={<FiSend className="w-3.5 h-3.5" />}
                >
                  {broadcastAll ? '发送全员广播信封' : '发送信封'}
                </Button>
              </div>
            </form>
          </Card>

          {/* 近期发件记录（仅脱敏预览，绝无明文密钥） */}
          <Card padding="none" className="overflow-hidden">
            <div className="flex items-center justify-between gap-2 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
              <div className="flex items-center gap-2">
                <h3 className="text-sm font-semibold text-[var(--text-primary)]">近期发件记录</h3>
                {sentPage && (
                  <Badge variant="neutral" size="sm">
                    {sentPage.total} 封
                  </Badge>
                )}
              </div>
              <div className="flex items-center gap-1.5">
                <Button
                  variant="ghost"
                  size="sm"
                  loading={clearingReadSent}
                  disabled={
                    clearingReadSent ||
                    sentLoading ||
                    Boolean(deletingSentId) ||
                    !(sentPage && (sentPage.total > 0 || sentPage.items.length > 0))
                  }
                  icon={<FiTrash2 className="w-3.5 h-3.5" />}
                  onClick={() => setConfirmClearSentOpen(true)}
                  className="hover:text-[var(--accent-danger)]"
                >
                  清理已读
                </Button>
                <button
                  type="button"
                  onClick={() => void fetchSentEnvelopes()}
                  aria-label="刷新发件记录"
                  className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] cursor-pointer"
                >
                  <FiRefreshCw className={`w-3.5 h-3.5 ${sentLoading ? 'animate-spin' : ''}`} />
                </button>
              </div>
            </div>

            {sentLoading && !sentPage ? (
              <p className="py-10 text-center text-xs text-[var(--text-muted)]">加载发件记录...</p>
            ) : (sentPage?.items.length ?? 0) === 0 ? (
              <p className="py-10 text-center text-xs text-[var(--text-muted)]">暂无发件记录</p>
            ) : (
              <div className="divide-y divide-[var(--border-subtle)]">
                {sentPage?.items.map((env) => {
                  const recipientLabel = env.recipientDisplayName
                    ? `${env.recipientDisplayName} (${env.recipientEmail || env.recipientUserId})`
                    : env.recipientEmail || env.recipientUserId
                  const attachmentSummary = `${env.payloadPreview || ''}${
                    env.hasGrant && env.grantRemainingTokens != null && env.grantTotalTokens != null
                      ? `（剩余 ${formatGrantTokens(env.grantRemainingTokens)} / ${formatGrantTokens(env.grantTotalTokens)}）`
                      : ''
                  }`
                  return (
                    <div key={env.id} className="px-5 py-3.5 space-y-1.5 text-xs">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <Badge variant="neutral" size="sm">
                          {categoryLabel(env.category)}
                        </Badge>
                        {env.hasGrant && (
                          <Badge variant={env.claimedAt ? 'sage' : 'accent'} size="sm" pill>
                            {env.claimedAt ? '已领取托管额度' : '含托管额度'}
                          </Badge>
                        )}
                        {env.hasPayload && !env.hasGrant && (
                          <Badge variant={env.claimedAt ? 'sage' : 'amber'} size="sm" pill>
                            {env.claimedAt ? '已领取导入' : '含加密凭据'}
                          </Badge>
                        )}
                        <Badge variant={env.isRead ? 'sage' : 'slate'} size="sm">
                          {env.isRead ? '已读' : '未读'}
                        </Badge>
                        <div className="ml-auto flex items-center gap-1.5 shrink-0">
                          <span className="text-[var(--text-muted)] tabular-nums">
                            {formatDate(env.createdAt)}
                          </span>
                          {env.isRead && (
                            <button
                              type="button"
                              disabled={deletingSentId === env.id || clearingReadSent}
                              aria-busy={deletingSentId === env.id || undefined}
                              aria-label="删除已读发件记录"
                              title="删除已读发件记录（不影响用户收件箱）"
                              onClick={() => void handleDeleteSentEnvelope(env)}
                              className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors disabled:opacity-45 disabled:cursor-not-allowed cursor-pointer"
                            >
                              <FiTrash2
                                className={`w-3.5 h-3.5 ${deletingSentId === env.id ? 'animate-pulse' : ''}`}
                              />
                            </button>
                          )}
                        </div>
                      </div>
                      <p
                        className="text-sm font-medium text-[var(--text-primary)] break-words line-clamp-2"
                        title={env.title}
                      >
                        {env.title}
                      </p>
                      <p className="text-[var(--text-secondary)] flex items-center gap-1 min-w-0">
                        <span className="shrink-0">收件人：</span>
                        <span className="font-mono truncate" title={recipientLabel}>
                          {recipientLabel}
                        </span>
                      </p>
                      {env.payloadPreview && (
                        <p
                          className="font-mono text-[11px] text-[var(--accent-amber)] truncate"
                          title={attachmentSummary}
                        >
                          附件摘要：{attachmentSummary}
                        </p>
                      )}
                    </div>
                  )
                })}
              </div>
            )}

            {sentPage && sentPage.totalPages > 0 && (
              <Pager pageInfo={sentPage} loading={sentLoading} onPage={setSentPageNum} />
            )}
          </Card>
        </div>
      )}

      {/* 全员广播二次确认弹窗（防止群发误操作，尤其启用托管赠送时二次核对单人额度） */}
      <ConfirmDialog
        open={Boolean(pendingBroadcast)}
        title={
          pendingBroadcast?.payload.grantManagedTokens
            ? '确认向全员广播托管额度？'
            : '确认发送全员广播信封？'
        }
        description={
          pendingBroadcast ? (
            <div className="space-y-2">
              <p>
                即将向<strong>全体注册用户</strong>派发信封「
                <span className="font-medium text-[var(--text-primary)]">
                  {pendingBroadcast.payload.title}
                </span>
                」，发送后无法撤回。
              </p>
              {pendingBroadcast.payload.grantManagedTokens &&
                pendingBroadcast.payload.tokenAmount && (
                  <div className="rounded-lg p-2.5 bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)] space-y-1">
                    <div>
                      单人赠送额度：
                      <strong className="font-mono">
                        {formatGrantTokens(pendingBroadcast.payload.tokenAmount)} Tokens / 人
                      </strong>
                    </div>
                    {pendingBroadcast.channelName && (
                      <div className="truncate">绑定通道：{pendingBroadcast.channelName}</div>
                    )}
                    {pendingBroadcast.payload.grantExpiresInDays && (
                      <div>有效期：{pendingBroadcast.payload.grantExpiresInDays} 天</div>
                    )}
                  </div>
                )}
            </div>
          ) : undefined
        }
        confirmText="确认全员发送"
        cancelText="取消"
        variant={pendingBroadcast?.payload.grantManagedTokens ? 'danger' : 'primary'}
        loading={sendingEnvelope}
        onConfirm={() => {
          if (pendingBroadcast) {
            void executeSendEnvelope(pendingBroadcast.payload)
          }
        }}
        onCancel={() => {
          if (!sendingEnvelope) setPendingBroadcast(null)
        }}
      />

      {/* 清理全部已读发件记录二次确认弹窗 */}
      <ConfirmDialog
        open={confirmClearSentOpen}
        title="确认清理全部已读发件记录？"
        description="仅清理后台已读发件记录，不影响用户收件箱与已发放额度。未读发件记录将继续保留，清理后无法恢复。"
        confirmText="确认清理"
        cancelText="取消"
        variant="danger"
        loading={clearingReadSent}
        onConfirm={() => void handleConfirmClearReadSent()}
        onCancel={() => {
          if (!clearingReadSent) setConfirmClearSentOpen(false)
        }}
      />
    </div>
  )
}
