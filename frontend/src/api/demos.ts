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

/** 扩展 GenerateDemoRequest 以透传自动修复轮次（硬限 0..2） */
export type GenerateDemoPayload = GenerateDemoRequest & {
  repairRound?: number
}

export interface CodeVerifyRequest {
  code: string
  language: string
  filename?: string
}

export interface CodeVerifyDiagnostic {
  file?: string
  line?: number
  column?: number
  severity?: string
  code?: string
  message: string
}

export interface CodeVerifyResponse {
  verified: boolean
  skipped?: boolean
  skipReason?: string | null
  language: string
  checker?: string
  diagnostics: CodeVerifyDiagnostic[]
  warnings?: string[]
  externalDependencyNotes?: string[]
  durationMs?: number
}

export const demosApi = {
  /** 流式生成 Demo（支持透传 retrievalSource、skillId、cagMode 与 repairRound） */
  generate: (request: GenerateDemoPayload) => {
    const payload: GenerateDemoPayload = {
      prompt: request.prompt,
      ...(request.frameworkId ? { frameworkId: request.frameworkId } : {}),
      ...(request.language ? { language: request.language } : {}),
      ...(request.maxIterations !== undefined ? { maxIterations: request.maxIterations } : {}),
      ...(request.kbId ? { kbId: request.kbId } : {}),
      ...(request.topK !== undefined ? { topK: request.topK } : {}),
      ...(request.retrievalSource ? { retrievalSource: request.retrievalSource } : {}),
      ...(request.skillId ? { skillId: request.skillId } : {}),
      ...(request.cagMode !== undefined ? { cagMode: request.cagMode } : {}),
      ...(request.repairRound !== undefined ? { repairRound: request.repairRound } : {}),
    }
    return (signal: AbortSignal) => api.stream('/demos/generate', payload, signal)
  },

  /** 调用后端零 RCE 静态编译校验接口（Java / Android / TS / TSX / JS / RN） */
  verifyCode: (request: CodeVerifyRequest) =>
    api.post<CodeVerifyResponse>('/demos/verify', request),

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
