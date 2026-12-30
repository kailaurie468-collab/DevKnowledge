import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { LuckyWheelModal, computeTargetWheelRotation } from '../LuckyWheelModal'
import {
  luckyWheelApi,
  type LuckyWheelPrizePublic,
  type LuckyWheelSpinResult,
  type LuckyWheelStatus,
} from '@/api/luckyWheel'

const SAMPLE_PRIZES: LuckyWheelPrizePublic[] = [
  { id: 'p-1', name: '谢谢参与', prizeType: 'THANKS', tokenAmount: 0, weight: 30, probability: 30, sortOrder: 1, available: true },
  { id: 'p-2', name: '100K 体验额度', prizeType: 'API_KEY', tokenAmount: 100_000, weight: 28, probability: 28, sortOrder: 2, available: true },
  { id: 'p-3', name: '200K 标准额度', prizeType: 'API_KEY', tokenAmount: 200_000, weight: 20, probability: 20, sortOrder: 3, available: true },
  { id: 'p-4', name: '1M 进阶额度', prizeType: 'API_KEY', tokenAmount: 1_000_000, weight: 12, probability: 12, sortOrder: 4, available: true },
  { id: 'p-5', name: '5M 高能额度', prizeType: 'API_KEY', tokenAmount: 5_000_000, weight: 6, probability: 6, sortOrder: 5, available: true },
  { id: 'p-6', name: '10M 旗舰额度', prizeType: 'API_KEY', tokenAmount: 10_000_000, weight: 3, probability: 3, sortOrder: 6, available: true },
  { id: 'p-7', name: '1 亿锦鲤大奖', prizeType: 'API_KEY', tokenAmount: 100_000_000, weight: 1, probability: 1, sortOrder: 7, available: true },
]

function mockMatchMedia(reducedMotion: boolean) {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: vi.fn().mockImplementation((query: string) => ({
      matches: query.includes('prefers-reduced-motion') ? reducedMotion : false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })),
  })
}

describe('LuckyWheelModal 新人幸运大转盘弹窗', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    mockMatchMedia(false)
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('精确计算停针旋转角度，确保目标扇区中线落于 12 点指针下方', () => {
    // 4 等分时第 0 扇区中线在 45°，旋转 315°（+ 6*360°）后恰好对齐 0°
    const deg0 = computeTargetWheelRotation(0, 0, 4, 6)
    expect(deg0).toBe(6 * 360 + 315)
    expect((45 + deg0) % 360).toBeCloseTo(0, 5)

    // 7 等分时第 6 扇区（1 亿锦鲤大奖）中线在 (6.5 / 7) * 360°
    const deg6 = computeTargetWheelRotation(0, 6, 7, 6)
    const center6 = (6.5 / 7) * 360
    expect((center6 + deg6) % 360).toBeCloseTo(0, 5)
  })

  it('渲染 7 档奖项，抽奖命中待发奖奖项后在 4.2s 动画结束展示信封提示并支持打开信封', async () => {
    const eligibleStatus: LuckyWheelStatus = {
      enabled: true,
      eligible: true,
      hasSpun: false,
      onlyNewUsers: false,
      prizes: SAMPLE_PRIZES,
    }
    const winResult: LuckyWheelSpinResult = {
      spinId: 'spin-1',
      prizeId: 'p-4',
      prizeName: '1M 进阶额度',
      prizeType: 'API_KEY',
      tokenAmount: 1_000_000,
      fulfillmentStatus: 'PENDING',
      won: true,
      message: '恭喜抽中 1M 进阶额度！开发者确认后将通过右上角信封把 API Key 发送给你',
      createdAt: '2026-12-29T08:00:00Z',
    }

    vi.spyOn(luckyWheelApi, 'getStatus').mockResolvedValue(eligibleStatus)
    const spinSpy = vi.spyOn(luckyWheelApi, 'spin').mockResolvedValue(winResult)
    const onClose = vi.fn()
    const onOpenInbox = vi.fn()
    const onSpinComplete = vi.fn()

    render(
      <LuckyWheelModal
        open={true}
        onClose={onClose}
        onOpenInbox={onOpenInbox}
        onSpinComplete={onSpinComplete}
      />
    )

    // 等待 7 档奖项加载完成，且不向用户暴露具体中奖概率
    await waitFor(() => {
      expect(screen.getByTestId('wheel-sector-6')).toBeInTheDocument()
    })
    expect(screen.getByText('1 亿锦鲤大奖')).toBeInTheDocument()
    expect(screen.queryByText('30%')).toBeNull()
    expect(screen.queryByText('1%')).toBeNull()

    vi.useFakeTimers()

    const spinBtn = screen.getByTestId('lucky-wheel-spin-btn')
    expect(spinBtn).not.toBeDisabled()
    fireEvent.click(spinBtn)

    await act(async () => {
      await Promise.resolve()
    })
    expect(spinSpy).toHaveBeenCalledTimes(1)

    // 动画未结束前尚不显示中奖横幅
    expect(screen.queryByTestId('lucky-wheel-result-banner')).not.toBeInTheDocument()

    // 推进 4.3s 动画完成
    await act(async () => {
      vi.advanceTimersByTime(4300)
    })

    const banner = screen.getByTestId('lucky-wheel-result-banner')
    expect(banner).toHaveTextContent('恭喜抽中 1M 进阶额度！')
    expect(banner).toHaveTextContent('右上角信封')
    expect(onSpinComplete).toHaveBeenCalledWith(winResult)

    // 点击「打开信封查看」关闭弹窗并触发回调
    fireEvent.click(screen.getByRole('button', { name: /打开信封查看/ }))
    expect(onClose).toHaveBeenCalledTimes(1)
    expect(onOpenInbox).toHaveBeenCalledTimes(1)
  })

  it('在 prefers-reduced-motion 模式下立即展示中奖结果，无需等待 4.2s 旋转', async () => {
    mockMatchMedia(true)
    vi.spyOn(luckyWheelApi, 'getStatus').mockResolvedValue({
      enabled: true,
      eligible: true,
      hasSpun: false,
      onlyNewUsers: false,
      prizes: SAMPLE_PRIZES,
    })
    vi.spyOn(luckyWheelApi, 'spin').mockResolvedValue({
      spinId: 'spin-2',
      prizeId: 'p-2',
      prizeName: '100K 体验额度',
      prizeType: 'API_KEY',
      tokenAmount: 100_000,
      fulfillmentStatus: 'FULFILLED',
      envelopeId: 'env-1',
      won: true,
      message: '恭喜抽中 100K 体验额度！API Key 已自动送达你的右上角信封，请立即查收',
      createdAt: '2026-12-29T08:00:00Z',
      fulfilledAt: '2026-12-29T08:00:00Z',
    })

    render(<LuckyWheelModal open={true} onClose={vi.fn()} onOpenInbox={vi.fn()} />)

    await waitFor(() => {
      expect(screen.getByTestId('lucky-wheel-spin-btn')).not.toBeDisabled()
    })

    fireEvent.click(screen.getByTestId('lucky-wheel-spin-btn'))

    await waitFor(() => {
      const banner = screen.getByTestId('lucky-wheel-result-banner')
      expect(banner).toHaveTextContent('恭喜抽中 100K 体验额度！')
      expect(banner).toHaveTextContent('已送达信封')
    })
  })

  it('已参与或无资格用户禁用抽奖按钮并展示对应说明', async () => {
    vi.spyOn(luckyWheelApi, 'getStatus').mockResolvedValue({
      enabled: true,
      eligible: false,
      hasSpun: false,
      onlyNewUsers: true,
      ineligibleReason: '当前活动仅限近 7 天新注册用户参与',
      prizes: SAMPLE_PRIZES,
    })

    render(<LuckyWheelModal open={true} onClose={vi.fn()} />)

    await waitFor(() => {
      expect(screen.getByTestId('lucky-wheel-ineligible-banner')).toHaveTextContent(
        '当前活动仅限近 7 天新注册用户参与'
      )
    })
    expect(screen.getByTestId('lucky-wheel-spin-btn')).toBeDisabled()
  })

  it('已抽过奖的老记录回显中奖横幅与信封入口且禁止重复抽奖', async () => {
    vi.spyOn(luckyWheelApi, 'getStatus').mockResolvedValue({
      enabled: true,
      eligible: false,
      hasSpun: true,
      onlyNewUsers: false,
      ineligibleReason: '您已经参与过新人转盘抽奖了',
      prizes: SAMPLE_PRIZES,
      existingSpin: {
        spinId: 'spin-old',
        prizeId: 'p-7',
        prizeName: '1 亿锦鲤大奖',
        prizeType: 'API_KEY',
        tokenAmount: 100_000_000,
        fulfillmentStatus: 'PENDING',
        won: true,
        message: '恭喜抽中 1 亿锦鲤大奖！开发者确认后将通过右上角信封把 API Key 发送给你',
        createdAt: '2026-12-28T08:00:00Z',
      },
    })

    const onOpenInbox = vi.fn()
    render(<LuckyWheelModal open={true} onClose={vi.fn()} onOpenInbox={onOpenInbox} />)

    await waitFor(() => {
      const banner = screen.getByTestId('lucky-wheel-result-banner')
      expect(banner).toHaveTextContent('恭喜抽中 1 亿锦鲤大奖！')
      expect(banner).toHaveTextContent('待开发者发奖')
    })
    expect(screen.getByTestId('lucky-wheel-spin-btn')).toBeDisabled()
    expect(screen.getByTestId('lucky-wheel-spin-btn')).toHaveTextContent('已参与')

    fireEvent.click(screen.getByRole('button', { name: /打开信封查看/ }))
    expect(onOpenInbox).toHaveBeenCalledTimes(1)
  })

  it('F16: 打开弹窗锁定 body 滚动并关闭恢复，重开时重置 loadError 并重新拉取成功', async () => {
    document.body.style.overflow = ''
    vi.spyOn(luckyWheelApi, 'getStatus')
      .mockRejectedValueOnce(new Error('网络波动加载失败'))
      .mockResolvedValueOnce({
        enabled: true,
        eligible: true,
        hasSpun: false,
        onlyNewUsers: false,
        prizes: SAMPLE_PRIZES,
      })

    const { rerender } = render(<LuckyWheelModal open={true} onClose={vi.fn()} />)
    expect(document.body.style.overflow).toBe('hidden')
    expect(await screen.findByText('网络波动加载失败')).toBeInTheDocument()

    // 关闭弹窗后恢复滚动
    rerender(<LuckyWheelModal open={false} onClose={vi.fn()} />)
    expect(document.body.style.overflow).toBe('')

    // 重开弹窗后清除旧 loadError 并成功渲染转盘
    rerender(<LuckyWheelModal open={true} onClose={vi.fn()} />)
    expect(document.body.style.overflow).toBe('hidden')
    await waitFor(() => {
      expect(screen.getByTestId('wheel-sector-6')).toBeInTheDocument()
    })
    expect(screen.queryByText('网络波动加载失败')).not.toBeInTheDocument()
  })
})
