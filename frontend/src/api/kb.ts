import { api } from './client'
import type { KnowledgeBase, KbDocument, KbChunkSearchResult } from '@/types/api'

/** 后端 KbController 批量上传单次上限 */
export const KB_BATCH_UPLOAD_LIMIT = 10

export const kbApi = {
  createKb: (data: { name: string; description?: string; embeddingModel?: string }) =>
    api.post<KnowledgeBase>('/kb', data),

  getKbs: () =>
    api.get<KnowledgeBase[]>('/kb'),

  getKb: (id: string) =>
    api.get<KnowledgeBase>(`/kb/${id}`),

  deleteKb: (id: string) =>
    api.delete<void>(`/kb/${id}`),

  reorderKbs: (orderedIds: string[]) =>
    api.patch<void>('/kb/reorder', { orderedIds }),

  uploadDocument: (kbId: string, file: File) => {
    const formData = new FormData()
    formData.append('file', file)
    return api.uploadFormData<KbDocument>(`/kb/${kbId}/documents`, formData)
  },

  batchUpload: (kbId: string, files: File[]) => {
    const formData = new FormData()
    files.forEach((file) => formData.append('files', file))
    return api.uploadFormData<KbDocument[]>(`/kb/${kbId}/documents/batch`, formData)
  },

  getDocuments: (kbId: string) =>
    api.get<KbDocument[]>(`/kb/${kbId}/documents`),

  deleteDocument: (docId: string) =>
    api.delete<void>(`/kb/documents/${docId}`),

  retryDocument: (docId: string) =>
    api.post<KbDocument>(`/kb/documents/${docId}/retry`),

  searchKb: (kbId: string, query: string) =>
    api.get<KbDocument[]>(`/kb/${kbId}/search`, { q: query }),

  /** BM25 关键词切片检索（Jieba + PostgreSQL tsvector） */
  searchKbBm25: (kbId: string, query: string, topK = 10) =>
    api.get<KbChunkSearchResult[]>(`/kb/${kbId}/search/bm25`, {
      q: query,
      topK: String(topK),
    }),

  /** 重建知识库 BM25 索引，返回重建切片数量 */
  reindexBm25: (kbId: string) =>
    api.post<{ reindexed: number }>(`/kb/${kbId}/reindex-bm25`),
}
