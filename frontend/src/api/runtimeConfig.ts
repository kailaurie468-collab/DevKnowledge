import { api } from './client'

export type RuntimeConfigValueType = 'BOOLEAN' | 'INT' | 'LONG' | 'DOUBLE' | 'STRING' | 'JSON'

export type RuntimeConfigSource = 'DB' | 'ENV' | 'DEFAULT'

export interface RuntimeConfigItem {
  configKey: string
  category: string
  valueType: RuntimeConfigValueType | string
  value: string
  isSecret: boolean
  hasValue: boolean
  description: string
  defaultValue: string
  source: RuntimeConfigSource | string
  updatedBy?: string | null
  updatedAt?: string | null
}

export interface RedisRuntimeStatus {
  active: boolean
  mode: 'REDIS' | 'LOCAL_FALLBACK' | string
  host: string
  port: number
  database: number
  lastSwitchedAt?: string | null
  lastError?: string | null
}

export interface EnvSecuritySummaryItem {
  key: string
  label: string
  configured: boolean
  reason: string
}

export interface AdminConfigOverview {
  items: RuntimeConfigItem[]
  grouped: Record<string, RuntimeConfigItem[]>
  redisStatus: RedisRuntimeStatus
  envSecurity: EnvSecuritySummaryItem[]
}

export interface RuntimeConfigUpdateEntry {
  configKey: string
  value: string | null
  clearSecret?: boolean
}

export interface RedisTestRequest {
  host: string
  port: number
  password?: string
  useSavedPassword?: boolean
  database?: number
  timeoutMs?: number
}

export interface RedisTestResult {
  success: boolean
  latencyMs: number
  message: string
}

export interface PublicFeatureFlags {
  supportChatEnabled: boolean
  inboxEnabled: boolean
  luckyWheelEnabled: boolean
  luckyWheelOnlyNewUsers: boolean
}

/**
 * 公开读取站内功能开关（无需重构前端即可随后台动态配置热生效）。
 */
export function getPublicFeatures(): Promise<PublicFeatureFlags> {
  return api.get<PublicFeatureFlags>('/config/features')
}

export const runtimeConfigApi = {
  getOverview: () => api.get<AdminConfigOverview>('/admin/configs'),
  updateConfigs: (items: RuntimeConfigUpdateEntry[]) =>
    api.put<AdminConfigOverview>('/admin/configs', { items }),
  testRedis: (request: RedisTestRequest) =>
    api.post<RedisTestResult>('/admin/configs/redis/test', request),
  reloadConfigs: () => api.post<AdminConfigOverview>('/admin/configs/reload'),
  getPublicFeatures,
}
