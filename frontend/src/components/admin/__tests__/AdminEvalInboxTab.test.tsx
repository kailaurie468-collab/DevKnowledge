import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { AdminEvalInboxTab } from '../AdminEvalInboxTab'
import { evalFeedbackApi, routerPrototypeApi } from '@/api/evalFeedback'
import { NotifyProvider } from '@/stores/notify'

describe('AdminEvalInboxTab 异常待归因与正向点赞样本拆分', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    vi.spyOn(routerPrototypeApi, 'getOverview').mockResolvedValue({
      builtInCounts: {},
      activeCounts: {},
      dynamicPrototypes: [],
      cachedEmbeddingModels: 0,
    })
  })

  it('默认异常与点踩视图传 excludePositive=true 排除点赞，切换正向点赞样本后隐藏故障归因并支持一键收编', async () => {
    const getInboxSpy = vi.spyOn(evalFeedbackApi, 'getAdminInbox').mockImplementation(async params => {
      if (params?.sourceType === 'user_thumbs_up') {
        return {
          items: [
            {
              id: 'pos-1',
              sourceType: 'user_thumbs_up',
              anonymizedQuery: 'Spring WebFlux 如何避免在 Netty 线程阻塞？',
              anonymizedAnswer: '使用 Schedulers.boundedElastic() 包装阻塞调用。',
              consentForEval: false,
              status: 'pending',
              createdAt: '2026-12-28T10:00:00Z',
            },
          ],
          page: 1,
          size: params.size ?? 20,
          total: 1,
          totalPages: 1,
          hasNext: false,
          hasPrevious: false,
        }
      }
      return {
        items: [
          {
            id: 'neg-1',
            sourceType: 'user_thumbs_down',
            anonymizedQuery: '混合检索为什么没命中关键词？',
            anonymizedAnswer: '旧回答内容',
            consentForEval: false,
            status: 'pending',
            createdAt: '2026-12-28T09:00:00Z',
          },
        ],
        page: 1,
        size: 20,
        total: 1,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      }
    })

    const triageSpy = vi.spyOn(evalFeedbackApi, 'triageInboxItem').mockResolvedValue({
      id: 'pos-1',
      sourceType: 'user_thumbs_up',
      anonymizedQuery: 'Spring WebFlux 如何避免在 Netty 线程阻塞？',
      anonymizedAnswer: '使用 Schedulers.boundedElastic() 包装阻塞调用。',
      referenceAnswer: '使用 Schedulers.boundedElastic() 包装阻塞调用。',
      consentForEval: false,
      status: 'triaged',
      createdAt: '2026-12-28T10:00:00Z',
    })

    render(
      <NotifyProvider>
        <AdminEvalInboxTab />
      </NotifyProvider>
    )

    // 1. 默认「异常与点踩」视图排除 user_thumbs_up
    await waitFor(() => {
      expect(screen.getByText('混合检索为什么没命中关键词？')).toBeInTheDocument()
    })
    expect(getInboxSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        excludePositive: true,
        page: 1,
        size: 20,
      })
    )
    expect(screen.getByRole('button', { name: /正向点赞样本 \(1\)/ })).toBeInTheDocument()

    // 2. 切到「正向点赞样本」视图
    fireEvent.click(screen.getByRole('button', { name: /正向点赞样本 \(1\)/ }))

    await waitFor(() => {
      expect(screen.getByText('Spring WebFlux 如何避免在 Netty 线程阻塞？')).toBeInTheDocument()
    })
    const card = screen.getByRole('article')
    expect(within(card).getByText('待收编')).toBeInTheDocument()
    expect(within(card).queryByText('需先归因后导出')).not.toBeInTheDocument()

    // 3. 展开正样本详情：不出现「归因标签」故障表单，参考答案默认预填高赞回答，支持直接收编
    fireEvent.click(within(card).getByRole('button', { name: '查看 / 收编正样本' }))
    expect(screen.queryByText('归因标签')).not.toBeInTheDocument()
    expect(
      screen.getByDisplayValue('使用 Schedulers.boundedElastic() 包装阻塞调用。')
    ).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: '收编为回归正样本' }))

    await waitFor(() => {
      expect(triageSpy).toHaveBeenCalledWith('pos-1', {
        status: 'triaged',
        referenceAnswer: '使用 Schedulers.boundedElastic() 包装阻塞调用。',
        expectedSources: [],
      })
    })
    await waitFor(() => {
      expect(within(screen.getByRole('article')).getByText('已收编')).toBeInTheDocument()
      expect(within(screen.getByRole('article')).getByText('可导出')).toBeInTheDocument()
    })
  })
})
