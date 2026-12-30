import { create } from 'zustand'
import { communicationApi, type UserEnvelope } from '@/api/communication'
import { wsClient } from '@/utils/wsClient'
import { useAuthStore } from './authStore'

interface CommunicationState {
  chatUnreadCount: number
  inboxUnreadCount: number
  adminChatUnreadCount: number
  chatOpen: boolean
  inboxOpen: boolean
  wsConnected: boolean
  latestEnvelope: UserEnvelope | null

  openChat: () => void
  closeChat: () => void
  toggleChat: () => void
  openInbox: () => void
  closeInbox: () => void
  toggleInbox: () => void
  setChatUnreadCount: (count: number) => void
  setInboxUnreadCount: (count: number) => void
  setAdminChatUnreadCount: (count: number) => void
  refreshCounts: (isAdmin?: boolean) => Promise<void>
  connectRealtime: (options?: { isAdmin?: boolean }) => void
  disconnectRealtime: () => void
}

/** 模块级实时监听清理句柄，确保重复调用 connectRealtime 不会产生重复订阅 */
let activeUnsubscribers: Array<() => void> = []
let realtimeAdminMode = false

function clearRealtimeBindings(): void {
  for (const unsub of activeUnsubscribers) {
    try {
      unsub()
    } catch {
      // 忽略清理异常
    }
  }
  activeUnsubscribers = []
}

export const useCommunicationStore = create<CommunicationState>((set, get) => ({
  chatUnreadCount: 0,
  inboxUnreadCount: 0,
  adminChatUnreadCount: 0,
  chatOpen: false,
  inboxOpen: false,
  wsConnected: false,
  latestEnvelope: null,

  openChat: () => set({ chatOpen: true, inboxOpen: false }),
  closeChat: () => set({ chatOpen: false }),
  toggleChat: () =>
    set((state) => ({
      chatOpen: !state.chatOpen,
      inboxOpen: !state.chatOpen ? false : state.inboxOpen,
    })),

  openInbox: () => set({ inboxOpen: true, chatOpen: false }),
  closeInbox: () => set({ inboxOpen: false }),
  toggleInbox: () =>
    set((state) => ({
      inboxOpen: !state.inboxOpen,
      chatOpen: !state.inboxOpen ? false : state.chatOpen,
    })),

  setChatUnreadCount: (count) => set({ chatUnreadCount: Math.max(0, count) }),
  setInboxUnreadCount: (count) => set({ inboxUnreadCount: Math.max(0, count) }),
  setAdminChatUnreadCount: (count) => set({ adminChatUnreadCount: Math.max(0, count) }),

  refreshCounts: async (isAdminOverride?: boolean) => {
    const isAdmin = isAdminOverride ?? Boolean(useAuthStore.getState().user?.isAdmin)
    const tasks: Array<Promise<void>> = [
      communicationApi.chat
        .getMyThread()
        .then((thread) => {
          set({ chatUnreadCount: Math.max(0, thread.userUnreadCount || 0) })
        })
        .catch(() => {}),
      communicationApi.inbox
        .getUnreadCount()
        .then((res) => {
          set({ inboxUnreadCount: Math.max(0, res.unreadCount || 0) })
        })
        .catch(() => {}),
    ]

    if (isAdmin) {
      tasks.push(
        communicationApi.adminChat
          .getUnreadCount()
          .then((res) => {
            set({ adminChatUnreadCount: Math.max(0, res.unreadCount || 0) })
          })
          .catch(() => {})
      )
    }

    await Promise.allSettled(tasks)
  },

  connectRealtime: (options) => {
    const isAdmin = options?.isAdmin ?? Boolean(useAuthStore.getState().user?.isAdmin)
    realtimeAdminMode = isAdmin

    if (activeUnsubscribers.length === 0) {
      activeUnsubscribers = [
        wsClient.onStatusChange((connected) => {
          set({ wsConnected: connected })
        }),
        wsClient.on('chat.message', (payload) => {
          const currentUserId = useAuthStore.getState().user?.id
          const senderRole = payload.message?.senderRole

          // 用户自身会话收到管理员回复：若弹窗未打开，累加/同步未读角标
          if (senderRole === 'ADMIN' && (!currentUserId || payload.userId === currentUserId)) {
            if (!get().chatOpen) {
              set((state) => ({
                chatUnreadCount:
                  typeof payload.userUnreadCount === 'number'
                    ? Math.max(0, payload.userUnreadCount)
                    : state.chatUnreadCount + 1,
              }))
            }
          }

          // 管理员视角收到用户消息：累加后台未读总数
          if (realtimeAdminMode && senderRole === 'USER') {
            set((state) => ({
              adminChatUnreadCount: state.adminChatUnreadCount + 1,
            }))
          }
        }),
        wsClient.on('chat.read', (payload) => {
          const currentUserId = useAuthStore.getState().user?.id
          if (payload.readBy === 'USER' && (!currentUserId || payload.userId === currentUserId)) {
            set({ chatUnreadCount: 0 })
          }
          if (payload.readBy === 'ADMIN' && realtimeAdminMode) {
            void communicationApi.adminChat
              .getUnreadCount()
              .then((res) => set({ adminChatUnreadCount: Math.max(0, res.unreadCount || 0) }))
              .catch(() => {})
          }
        }),
        wsClient.on('inbox.new', (payload) => {
          set((state) => ({
            inboxUnreadCount: state.inboxUnreadCount + 1,
            latestEnvelope: payload.envelope ?? state.latestEnvelope,
          }))
        }),
        wsClient.onReconnect(() => {
          void get().refreshCounts(realtimeAdminMode)
        }),
      ]
    }

    void get().refreshCounts(isAdmin)
    wsClient.connect()
  },

  disconnectRealtime: () => {
    realtimeAdminMode = false
    clearRealtimeBindings()
    wsClient.disconnect()
    set({
      wsConnected: false,
      chatUnreadCount: 0,
      inboxUnreadCount: 0,
      adminChatUnreadCount: 0,
      chatOpen: false,
      inboxOpen: false,
      latestEnvelope: null,
    })
  },
}))

if (typeof window !== 'undefined') {
  window.addEventListener('auth-session-expired', () => {
    useCommunicationStore.getState().disconnectRealtime()
  })
}
