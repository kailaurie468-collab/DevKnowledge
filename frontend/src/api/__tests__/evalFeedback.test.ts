import { describe, it, expect, vi, beforeEach } from 'vitest'
import { buildEvalFeedbackPayload, evalFeedbackApi, routerPrototypeApi } from '@/api/evalFeedback'
import { api } from '@/api/client'

describe('evalFeedback API 契约与表单组装', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('buildEvalFeedbackPayload 严格对齐后端 DTO 约束并过滤无效字段', () => {
    const upPayload = buildEvalFeedbackPayload({
      demoId: '  demo-123  ',
      rating: 'thumbs_up',
      reasonTag: 'hallucination',
      consentForEval: false,
      comment: '   ',
    })
    expect(upPayload).toEqual({
      demoId: 'demo-123',
      rating: 'thumbs_up',
      consentForEval: false,
    })

    const overlongComment = 'a'.repeat(1200)
    const downPayload = buildEvalFeedbackPayload({
      demoId: 'demo-456',
      rating: 'thumbs_down',
      reasonTag: 'missed_doc',
      consentForEval: true,
      kbId: 'kb-1',
      requestId: 'req-99',
      comment: `  ${overlongComment}  `,
    })
    expect(downPayload.demoId).toBe('demo-456')
    expect(downPayload.rating).toBe('thumbs_down')
    expect(downPayload.reasonTag).toBe('missed_doc')
    expect(downPayload.consentForEval).toBe(true)
    expect(downPayload.kbId).toBe('kb-1')
    expect(downPayload.requestId).toBe('req-99')
    expect(downPayload.comment).toHaveLength(1000)
  })

  it('submitFeedback / getAdminInbox / triageInboxItem / deleteInboxItem 调用正确路径与参数', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      id: 'fb-1',
      demoId: 'demo-1',
      sourceType: 'user_thumbs_down',
      status: 'pending',
      consentForEval: true,
      createdAt: '2026-12-26T00:00:00Z',
    })
    await evalFeedbackApi.submitFeedback({
      demoId: 'demo-1',
      rating: 'thumbs_down',
      reasonTag: 'code_error',
      consentForEval: true,
    })
    expect(postSpy).toHaveBeenCalledWith('/eval-feedback', {
      demoId: 'demo-1',
      rating: 'thumbs_down',
      reasonTag: 'code_error',
      consentForEval: true,
    })

    const getSpy = vi.spyOn(api, 'get').mockResolvedValueOnce({
      items: [],
      page: 2,
      size: 10,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: true,
    })
    await evalFeedbackApi.getAdminInbox({
      status: 'pending',
      sourceType: 'user_thumbs_down',
      page: 2,
      size: 10,
    })
    expect(getSpy).toHaveBeenCalledWith('/admin/eval-inbox', {
      page: '2',
      size: '10',
      status: 'pending',
      sourceType: 'user_thumbs_down',
    })

    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValueOnce({ id: 'fb-1', status: 'triaged' })
    await evalFeedbackApi.triageInboxItem('fb-1', {
      attributionTag: 'routing',
      status: 'triaged',
      referenceAnswer: '正确参考答案',
      expectedSources: [{ filename: 'router.md', heading: '策略', relevance_grade: 3 }],
    })
    expect(patchSpy).toHaveBeenCalledWith('/admin/eval-inbox/fb-1', {
      attributionTag: 'routing',
      status: 'triaged',
      referenceAnswer: '正确参考答案',
      expectedSources: [{ filename: 'router.md', heading: '策略', relevance_grade: 3 }],
    })

    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce(undefined)
    await evalFeedbackApi.deleteInboxItem('fb-1')
    expect(deleteSpy).toHaveBeenCalledWith('/admin/eval-inbox/fb-1')
  })

  it('exportInboxJsonl 通过 api.postRaw 解析 JSONL 内容、导出计数与文件名', async () => {
    const jsonlContent = '{"sample_id":"dk-prod-1"}\n{"sample_id":"dk-prod-2"}'
    const postRawSpy = vi.spyOn(api, 'postRaw').mockResolvedValueOnce(
      new Response(jsonlContent, {
        status: 200,
        headers: {
          'Content-Type': 'application/x-ndjson',
          'Content-Disposition': 'attachment; filename="golden-prod-badcases.jsonl"',
          'X-Exported-Count': '2',
        },
      })
    )

    const result = await evalFeedbackApi.exportInboxJsonl(['id-1', 'id-2'])
    expect(postRawSpy).toHaveBeenCalledWith('/admin/eval-inbox/export', { ids: ['id-1', 'id-2'] })
    expect(result).toEqual({
      jsonl: jsonlContent,
      exportedCount: 2,
      filename: 'golden-prod-badcases.jsonl',
    })
  })

  it('routerPrototypeApi 准确调用动态路由原型概览、新增、启停与删除端点', async () => {
    const getSpy = vi.spyOn(api, 'get').mockResolvedValueOnce({
      builtInCounts: { direct_llm: 23 },
      activeCounts: { direct_llm: 24 },
      dynamicPrototypes: [],
      cachedEmbeddingModels: 1,
    })
    await routerPrototypeApi.getOverview('direct_llm')
    expect(getSpy).toHaveBeenCalledWith('/admin/router-prototypes', { target: 'direct_llm' })

    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      id: 'proto-1',
      target: 'direct_llm',
      utterance: '解释一下前缀提示词缓存复用原理',
      enabled: true,
      sourceInboxId: 'inbox-1',
      createdAt: '2026-12-28T00:00:00Z',
    })
    await routerPrototypeApi.create({
      target: 'direct_llm',
      utterance: '解释一下前缀提示词缓存复用原理',
      sourceInboxId: 'inbox-1',
    })
    expect(postSpy).toHaveBeenCalledWith('/admin/router-prototypes', {
      target: 'direct_llm',
      utterance: '解释一下前缀提示词缓存复用原理',
      sourceInboxId: 'inbox-1',
    })

    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValueOnce({ id: 'proto-1', enabled: false })
    await routerPrototypeApi.toggle('proto-1', false)
    expect(patchSpy).toHaveBeenCalledWith('/admin/router-prototypes/proto-1', { enabled: false })

    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce(undefined)
    await routerPrototypeApi.remove('proto-1')
    expect(deleteSpy).toHaveBeenCalledWith('/admin/router-prototypes/proto-1')
  })
})
