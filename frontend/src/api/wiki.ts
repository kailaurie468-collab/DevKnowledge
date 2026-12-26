import { api } from './client'
import type {
  WikiUploadResponse,
  WikiIndexEntry,
  WikiGraphData,
  WikiLintResult,
  WikiFailedDocument,
} from '@/types/wiki'

export const wikiApi = {
  /**
   * 上传单个文档（走统一 api.uploadFormData，享 401 自动刷新保护）
   */
  uploadDocument: (file: File): Promise<WikiUploadResponse> => {
    const formData = new FormData()
    formData.append('file', file)
    return api.uploadFormData<WikiUploadResponse>('/wiki/upload', formData)
  },

  /**
   * 上传 Obsidian vault 目录（走统一 api.uploadFormData，享 401 自动刷新保护）
   */
  uploadVault: (files: File[]): Promise<WikiUploadResponse[]> => {
    const formData = new FormData()
    files.forEach((file) => formData.append('files', file))
    return api.uploadFormData<WikiUploadResponse[]>('/wiki/upload-vault', formData)
  },

  /**
   * 获取页面列表
   */
  getPages: (category?: string) => {
    return api.get<WikiIndexEntry[]>(
      '/wiki/pages',
      category ? { category } : undefined
    )
  },

  /**
   * 获取摄取失败的文档列表（默认只查 error 状态）
   */
  getFailedDocuments: () => api.get<WikiFailedDocument[]>('/wiki/documents'),

  /**
   * 读取页面内容（走统一 api.getText 返回纯文本，享 401 自动刷新保护）
   */
  getPage: (path: string): Promise<string> => {
    return api.getText('/wiki/page', { path })
  },

  /**
   * 获取图谱数据
   */
  getGraph: () => api.get<WikiGraphData>('/wiki/graph'),

  /**
   * 触发深度分析
   */
  analyzeDocument: (docId: string) =>
    api.post<WikiUploadResponse>(`/wiki/analyze/${docId}`),

  /**
   * Wiki 健康检查
   */
  lint: () => api.post<WikiLintResult>('/wiki/lint'),

  /**
   * 从知识库导入已就绪文档到 Wiki（后端校验归属并读取库内正文，不透传正文参数）
   */
  importFromKb: (kbDocId: string) =>
    api.post<WikiUploadResponse>(`/wiki/import/${encodeURIComponent(kbDocId)}`),

  /**
   * 删除文档
   */
  deleteDocument: (docId: string) => api.delete<void>(`/wiki/doc/${docId}`),
}
