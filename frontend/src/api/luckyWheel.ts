import { api } from './client'

export type LuckyWheelPrizeType = 'API_KEY' | 'TOKEN_PACK' | 'THANKS'
export type LuckyWheelFulfillmentStatus = 'NONE' | 'PENDING' | 'FULFILLED'
export type LuckyWheelSpinFilter = 'ALL' | LuckyWheelFulfillmentStatus

export interface LuckyWheelPrizePublic {
  id: string
  name: string
  prizeType: LuckyWheelPrizeType
  description?: string | null
  tokenAmount: number
  weight: number
  probability: number
  sortOrder: number
  available: boolean
}

export interface LuckyWheelSpinResult {
  spinId: string
  prizeId?: string | null
  prizeName: string
  prizeType: LuckyWheelPrizeType
  tokenAmount: number
  fulfillmentStatus: LuckyWheelFulfillmentStatus
  envelopeId?: string | null
  grantId?: string | null
  won: boolean
  message: string
  createdAt: string
  fulfilledAt?: string | null
}

export interface LuckyWheelStatus {
  enabled: boolean
  eligible: boolean
  hasSpun: boolean
  onlyNewUsers: boolean
  ineligibleReason?: string | null
  prizes: LuckyWheelPrizePublic[]
  existingSpin?: LuckyWheelSpinResult | null
}

export interface AdminLuckyWheelPrize {
  id: string
  name: string
  prizeType: LuckyWheelPrizeType
  description?: string | null
  weight: number
  probability: number
  totalStock: number
  remainingStock: number
  provider?: string | null
  baseUrl?: string | null
  modelName?: string | null
  hasSharedApiKey: boolean
  sharedApiKeyMask?: string | null
  channelId?: string | null
  tokenAmount: number
  enabled: boolean
  sortOrder: number
  poolTotalCount: number
  poolAvailableCount: number
  poolAssignedCount: number
  createdAt: string
  updatedAt: string
}

export interface AdminLuckyWheelPrizeRequest {
  name: string
  prizeType: LuckyWheelPrizeType
  description?: string
  weight: number
  totalStock?: number
  remainingStock?: number
  provider?: string
  baseUrl?: string
  modelName?: string
  apiKey?: string
  clearApiKey?: boolean
  channelId?: string | null
  tokenAmount?: number
  enabled?: boolean
  sortOrder?: number
}

export interface AdminImportKeyPoolResponse {
  prizeId: string
  importedCount: number
  skippedCount: number
  availableCount: number
}

export interface AdminFulfillSpinRequest {
  fulfillMode?: 'MANAGED_GRANT' | 'API_KEY'
  channelId?: string
  tokenAmount?: number
  expiresInDays?: number
  apiKey?: string
  provider?: string
  baseUrl?: string
  modelName?: string
  customMessage?: string
}

export interface AdminLuckyWheelSpin {
  id: string
  userId: string
  userEmail?: string | null
  userDisplayName?: string | null
  prizeId?: string | null
  prizeName: string
  prizeType: LuckyWheelPrizeType
  tokenAmount: number
  fulfillmentStatus: LuckyWheelFulfillmentStatus
  keyPoolId?: string | null
  envelopeId?: string | null
  grantId?: string | null
  fulfilledAt?: string | null
  fulfilledBy?: string | null
  clientIp?: string | null
  createdAt: string
}

export interface AdminLuckyWheelSpinPage {
  items: AdminLuckyWheelSpin[]
  page: number
  size: number
  total: number
  totalPages: number
  hasNext: boolean
  hasPrevious: boolean
  pendingCount: number
}

/** 格式化奖品 Token 额度（如 100000 -> 100K，100000000 -> 1 亿） */
export function formatWheelTokens(amount?: number | null): string {
  if (!amount || amount <= 0) return '—'
  if (amount >= 100_000_000) {
    const yi = amount / 100_000_000
    return `${Number.isInteger(yi) ? yi : yi.toFixed(1)} 亿`
  }
  if (amount >= 1_000_000) {
    const m = amount / 1_000_000
    return `${Number.isInteger(m) ? m : m.toFixed(1)}M`
  }
  if (amount >= 1_000) {
    const k = amount / 1_000
    return `${Number.isInteger(k) ? k : k.toFixed(1)}K`
  }
  return amount.toLocaleString()
}

export const luckyWheelApi = {
  getStatus: () => api.get<LuckyWheelStatus>('/lucky-wheel/status'),
  spin: () => api.post<LuckyWheelSpinResult>('/lucky-wheel/spin'),

  adminListPrizes: () => api.get<AdminLuckyWheelPrize[]>('/admin/lucky-wheel/prizes'),
  adminCreatePrize: (req: AdminLuckyWheelPrizeRequest) =>
    api.post<AdminLuckyWheelPrize>('/admin/lucky-wheel/prizes', req),
  adminUpdatePrize: (id: string, req: AdminLuckyWheelPrizeRequest) =>
    api.put<AdminLuckyWheelPrize>(`/admin/lucky-wheel/prizes/${id}`, req),
  adminDeletePrize: (id: string) => api.delete<void>(`/admin/lucky-wheel/prizes/${id}`),
  adminImportKeys: (prizeId: string, apiKeys: string[]) =>
    api.post<AdminImportKeyPoolResponse>(`/admin/lucky-wheel/prizes/${prizeId}/keys`, { apiKeys }),

  adminListSpins: (options?: {
    fulfillmentStatus?: LuckyWheelSpinFilter
    page?: number
    size?: number
  }) =>
    api.get<AdminLuckyWheelSpinPage>('/admin/lucky-wheel/spins', {
      fulfillmentStatus: options?.fulfillmentStatus || 'ALL',
      page: String(options?.page ?? 1),
      size: String(options?.size ?? 20),
    }),
  adminFulfillSpin: (spinId: string, req: AdminFulfillSpinRequest) =>
    api.post<AdminLuckyWheelSpin>(`/admin/lucky-wheel/spins/${spinId}/fulfill`, req),
}
