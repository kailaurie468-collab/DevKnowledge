import { api } from './client'
import type {
  KnowledgeBase,
  KbDocument,
  KbChunkSearchResult,
  KbTocNode,
  KbSectionDetail,
} from '@/types/api'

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

  /** 获取文档 AST 目录树（兼容直接返回数组或 { tocTree } 包装） */
  getDocumentToc: async (kbId: string, docId: string): Promise<KbTocNode[]> => {
    const res = await api.get<KbTocNode[] | { tocTree?: KbTocNode[] }>(
      `/kb/${encodeURIComponent(kbId)}/docs/${encodeURIComponent(docId)}/toc`
    )
    if (Array.isArray(res)) return res
    return Array.isArray(res?.tocTree) ? res.tocTree : []
  },

  /** 获取完整父章节正文（点击 AST 目录节点精读） */
  getSection: (kbId: string, docId: string, nodeId: string) =>
    api.get<KbSectionDetail>(
      `/kb/${encodeURIComponent(kbId)}/sections/${encodeURIComponent(docId)}/${encodeURIComponent(nodeId)}`
    ),
}
