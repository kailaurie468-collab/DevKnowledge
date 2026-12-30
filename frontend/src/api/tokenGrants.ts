import { api } from './client'
import type { AdminPageResponse } from './admin'
import type { AiConfigTestResult } from '@/types/api'

export type TokenGrantStatus = 'ACTIVE' | 'EXHAUSTED' | 'REVOKED' | 'EXPIRED'
export type TokenGrantStatusFilter = 'ALL' | TokenGrantStatus

export interface PlatformAiChannel {
  id: string
  name: string
  provider: string
  baseUrl: string
  apiKeyMasked: string
  defaultModel: string
  models: string[]
  maxTokens: number
  enabled: boolean
  isDefault: boolean
  activeGrantCount: number
  createdAt: string
  updatedAt: string
}

export interface AdminPlatformChannelRequest {
  name: string
  provider: string
  baseUrl: string
  apiKey?: string
  defaultModel: string
  models?: string[]
  maxTokens?: number
  enabled?: boolean
  isDefault?: boolean
}

export interface AdminTokenGrant {
  id: string
  userId: string
  userEmail?: string | null
  userDisplayName?: string | null
  channelId: string
  channelName?: string | null
  channelProvider?: string | null
  channelDefaultModel?: string | null
  name: string
  totalTokens: number
  usedTokens: number
  remainingTokens: number
  status: TokenGrantStatus | string
  source: string
  sourceRefId?: string | null
  expiresAt?: string | null
  note?: string | null
  createdAt: string
  updatedAt: string
}

export interface AdminCreateGrantRequest {
  userId: string
  channelId?: string
  name?: string
  totalTokens: number
  allowedModels?: string[]
  expiresInDays?: number
  note?: string
  sendEnvelope?: boolean
  envelopeTitle?: string
  envelopeBody?: string
}

export interface UserTokenGrantSummary {
  id: string
  name: string
  provider: string
  defaultModel: string
  allowedModels: string[]
  totalTokens: number
  usedTokens: number
  remainingTokens: number
  status: TokenGrantStatus | string
  source: string
  expiresAt?: string | null
  createdAt: string
}

/** 将 Token 数量格式化为紧凑易读字符串（如 100K / 1.5M / 1亿） */
export function formatGrantTokens(amount?: number | null): string {
  if (amount == null || Number.isNaN(amount)) return '0'
  const safe = Math.max(0, amount)
  if (safe >= 100_000_000) {
    const v = safe / 100_000_000
    return `${Number.isInteger(v) ? v : v.toFixed(1)}亿`
  }
  if (safe >= 1_000_000) {
    const v = safe / 1_000_000
    return `${Number.isInteger(v) ? v : v.toFixed(1)}M`
  }
  if (safe >= 1_000) {
    const v = safe / 1_000
    return `${Number.isInteger(v) ? v : v.toFixed(1)}K`
  }
  return safe.toLocaleString('zh-CN')
}

export function grantStatusMeta(status?: string | null): {
  label: string
  variant: 'sage' | 'danger' | 'neutral' | 'amber'
} {
  switch ((status || '').toUpperCase()) {
    case 'ACTIVE':
      return { label: '生效中', variant: 'sage' }
    case 'EXHAUSTED':
      return { label: '已用尽', variant: 'danger' }
    case 'EXPIRED':
      return { label: '已过期', variant: 'amber' }
    case 'REVOKED':
      return { label: '已停用', variant: 'neutral' }
    default:
      return { label: status || '未知', variant: 'neutral' }
  }
}

export const tokenGrantsApi = {
  /** 用户端：查询名下所有官方赠送的平台托管额度账本 */
  listMyGrants: () => api.get<UserTokenGrantSummary[]>('/grants/my'),

  /** 管理端：平台赞助 AI 通道与用户额度账本 */
  admin: {
    listChannels: () => api.get<PlatformAiChannel[]>('/admin/grants/channels'),
    createChannel: (req: AdminPlatformChannelRequest) =>
      api.post<PlatformAiChannel>('/admin/grants/channels', req),
    updateChannel: (id: string, req: AdminPlatformChannelRequest) =>
      api.put<PlatformAiChannel>(`/admin/grants/channels/${id}`, req),
    deleteChannel: (id: string) => api.delete<void>(`/admin/grants/channels/${id}`),
    testChannel: (id: string, model?: string) =>
      api.post<AiConfigTestResult>(`/admin/grants/channels/${id}/test`, model ? { model } : {}),

    listGrants: (params?: {
      status?: TokenGrantStatusFilter
      keyword?: string
      page?: number
      size?: number
    }) => {
      const query: Record<string, string> = {
        status: params?.status || 'ALL',
        page: String(params?.page ?? 1),
        size: String(params?.size ?? 20),
      }
      if (params?.keyword?.trim()) query.keyword = params.keyword.trim()
      return api.get<AdminPageResponse<AdminTokenGrant>>('/admin/grants', query)
    },
    createGrant: (req: AdminCreateGrantRequest) =>
      api.post<AdminTokenGrant>('/admin/grants', req),
    topUpGrant: (id: string, additionalTokens: number) =>
      api.post<AdminTokenGrant>(`/admin/grants/${id}/top-up`, { additionalTokens }),
    updateGrantStatus: (id: string, status: 'ACTIVE' | 'REVOKED') =>
      api.patch<AdminTokenGrant>(`/admin/grants/${id}/status`, { status }),
  },
}
