import { api } from './client'
import type { AdminPageResponse } from './admin'
import type { AiConfig } from '@/types/api'

export interface WsTicketResponse {
  ticket: string
  expiresInSeconds: number
}

export interface SupportChatThread {
  id: string
  userId: string
  userEmail?: string
  userDisplayName?: string
  status: string
  lastMessageAt?: string
  lastMessagePreview?: string
  userUnreadCount: number
  adminUnreadCount: number
  userOnline: boolean
  createdAt: string
  updatedAt: string
}

export interface SupportChatMessage {
  id: string
  threadId: string
  senderId?: string
  senderRole: 'USER' | 'ADMIN' | 'SYSTEM' | string
  senderName?: string
  content: string
  readAt?: string
  createdAt: string
}

export type EnvelopeCategory = 'DEVELOPER' | 'PRIZE' | 'SYSTEM' | 'BROADCAST'

export interface UserEnvelope {
  id: string
  recipientUserId: string
  recipientEmail?: string
  recipientDisplayName?: string
  senderUserId?: string
  senderName: string
  category: EnvelopeCategory | string
  title: string
  body: string
  hasPayload: boolean
  payloadPreview?: string
  grantId?: string | null
  hasGrant?: boolean
  grantTotalTokens?: number | null
  grantUsedTokens?: number | null
  grantRemainingTokens?: number | null
  grantStatus?: string | null
  grantExpiresAt?: string | null
  isRead: boolean
  readAt?: string
  claimedAt?: string
  createdAt: string
}

export interface EnvelopeRevealPayload {
  envelopeId: string
  apiKey: string
  provider?: string
  baseUrl?: string
  modelName?: string
  tokenAmount?: number
  payloadPreview?: string
  claimedAt?: string
}

export interface EnvelopeImportAiConfigResult {
  envelopeId: string
  aiConfig: AiConfig
  claimedAt: string
}

export interface AdminSendEnvelopeRequest {
  recipientUserId?: string
  broadcastAll: boolean
  /** 全员广播幂等防重键（同一确认会话内重试复用，成功后清空重置） */
  idempotencyKey?: string
  senderName?: string
  category?: EnvelopeCategory | string
  title: string
  body: string
  apiKey?: string
  provider?: string
  baseUrl?: string
  modelName?: string
  tokenAmount?: number
  grantManagedTokens?: boolean
  grantChannelId?: string
  grantExpiresInDays?: number
}

export interface AdminSendEnvelopeResult {
  sentCount: number
  broadcast: boolean
  envelopeId?: string
}

export const communicationApi = {
  /** 换取 30s 一次性 WebSocket 握手票据（避免 URL 泄露 JWT） */
  issueWsTicket: () => api.post<WsTicketResponse>('/ws/ticket'),

  /** 用户端：双向客服/开发者对话 */
  chat: {
    getMyThread: () => api.get<SupportChatThread>('/chat/my-thread'),
    listMyMessages: (params?: { limit?: number; beforeId?: string }) => {
      const query: Record<string, string> = {}
      if (params?.limit) query.limit = String(params.limit)
      if (params?.beforeId) query.beforeId = params.beforeId
      return api.get<SupportChatMessage[]>('/chat/my-thread/messages', query)
    },
    sendMyMessage: (content: string) =>
      api.post<SupportChatMessage>('/chat/my-thread/messages', { content }),
    markMyThreadRead: () => api.post<void>('/chat/my-thread/read'),
  },

  /** 管理员端：双向客服/开发者对话管理 */
  adminChat: {
    listThreads: (params?: { keyword?: string; page?: number; size?: number }) => {
      const query: Record<string, string> = {
        page: String(params?.page ?? 1),
        size: String(params?.size ?? 20),
      }
      if (params?.keyword?.trim()) query.keyword = params.keyword.trim()
      return api.get<AdminPageResponse<SupportChatThread>>('/admin/chat/threads', query)
    },
    listMessages: (threadId: string, params?: { limit?: number; beforeId?: string }) => {
      const query: Record<string, string> = {}
      if (params?.limit) query.limit = String(params.limit)
      if (params?.beforeId) query.beforeId = params.beforeId
      return api.get<SupportChatMessage[]>(`/admin/chat/threads/${threadId}/messages`, query)
    },
    reply: (threadId: string, content: string) =>
      api.post<SupportChatMessage>(`/admin/chat/threads/${threadId}/reply`, { content }),
    markRead: (threadId: string) => api.post<void>(`/admin/chat/threads/${threadId}/read`),
    getUnreadCount: () => api.get<{ unreadCount: number }>('/admin/chat/unread-count'),
  },

  /** 用户端：开发者信封收件箱 */
  inbox: {
    list: (page = 1, size = 20) =>
      api.get<AdminPageResponse<UserEnvelope>>('/inbox', {
        page: String(page),
        size: String(size),
      }),
    getUnreadCount: () => api.get<{ unreadCount: number }>('/inbox/unread-count'),
    markRead: (id: string) => api.post<UserEnvelope>(`/inbox/${id}/read`),
    markAllRead: () => api.post<{ updatedCount: number }>('/inbox/read-all'),
    reveal: (id: string) => api.post<EnvelopeRevealPayload>(`/inbox/${id}/reveal`),
    importAiConfig: (id: string, options?: { activate?: boolean; name?: string }) =>
      api.post<EnvelopeImportAiConfigResult>(`/inbox/${id}/import-ai-config`, options ?? {}),
    delete: (id: string) => api.delete<{ deleted: boolean }>(`/inbox/${id}`),
    deleteAllRead: () => api.delete<{ deletedCount: number }>('/inbox/read'),
  },

  /** 管理员端：信封派发与记录查询 */
  adminInbox: {
    send: (payload: AdminSendEnvelopeRequest) =>
      api.post<AdminSendEnvelopeResult>('/admin/inbox/send', payload),
    listSent: (page = 1, size = 20) =>
      api.get<AdminPageResponse<UserEnvelope>>('/admin/inbox/sent', {
        page: String(page),
        size: String(size),
      }),
    deleteSent: (id: string) => api.delete<{ deleted: boolean }>(`/admin/inbox/sent/${id}`),
    deleteAllReadSent: () => api.delete<{ deletedCount: number }>('/admin/inbox/sent/read'),
  },
}
