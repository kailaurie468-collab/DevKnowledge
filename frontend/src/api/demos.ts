import { api } from './client'
import type { Demo, GenerateDemoRequest } from '@/types/api'

export interface DemoPageParams {
  page?: number
  size?: number
  keyword?: string
}

export interface PageResponse<T> {
  records: T[]
  total: number
  pages: number
  size: number
  current: number
}

export const demosApi = {
  /** 流式生成 Demo（支持透传 retrievalSource 与 skillId） */
  generate: (request: GenerateDemoRequest) => {
    const payload: GenerateDemoRequest = {
      prompt: request.prompt,
      ...(request.frameworkId ? { frameworkId: request.frameworkId } : {}),
      ...(request.language ? { language: request.language } : {}),
      ...(request.maxIterations !== undefined ? { maxIterations: request.maxIterations } : {}),
      ...(request.kbId ? { kbId: request.kbId } : {}),
      ...(request.topK !== undefined ? { topK: request.topK } : {}),
      ...(request.retrievalSource ? { retrievalSource: request.retrievalSource } : {}),
      ...(request.skillId ? { skillId: request.skillId } : {}),
    }
    return (signal: AbortSignal) => api.stream('/demos/generate', payload, signal)
  },

  getDemos: (params?: DemoPageParams) => {
    const qs = new URLSearchParams()
    if (params?.page) qs.set('page', String(params.page))
    if (params?.size) qs.set('size', String(params.size))
    if (params?.keyword) qs.set('keyword', params.keyword)
    const query = qs.toString()
    return api.get<PageResponse<Demo>>(`/demos${query ? '?' + query : ''}`)
  },

  getDemo: (id: string) =>
    api.get<Demo>(`/demos/${id}`),

  deleteDemo: (id: string) =>
    api.delete<void>(`/demos/${id}`),
}
