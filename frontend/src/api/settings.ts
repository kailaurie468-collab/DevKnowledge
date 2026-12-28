import { api } from './client'
import type {
  AiConfig,
  AiConfigRequest,
  AiConfigTestResult,
  ProviderInfo,
  TokenUsage,
  RagMetric,
} from '@/types/api'

export const settingsApi = {
  getActiveConfig: () =>
    api.get<AiConfig>('/user/ai-config'),

  getAllConfigs: () =>
    api.get<AiConfig[]>('/user/ai-configs'),

  updateAiConfig: (data: AiConfigRequest) =>
    api.put<AiConfig>('/user/ai-config', data),

  switchConfig: (id: string, model?: string) =>
    api.post(`/user/ai-configs/${id}/activate`, model ? { model } : undefined),

  deleteConfig: (id: string) =>
    api.delete(`/user/ai-configs/${id}`),

  testAiConfig: (payload?: { configId?: string; model?: string }) =>
    api.post<AiConfigTestResult>('/user/ai-config/test', payload),

  getTokenUsage: () =>
    api.get<TokenUsage[]>('/user/token-usage'),

  getProviders: () =>
    api.get<ProviderInfo[]>('/providers'),

  getRagMetrics: () =>
    api.get<RagMetric[]>('/user/rag-metrics'),
}
