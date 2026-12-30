import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { FiAward, FiCheckCircle, FiGift, FiMail, FiRefreshCw, FiX } from 'react-icons/fi'
import {
  formatWheelTokens,
  luckyWheelApi,
  type LuckyWheelPrizePublic,
  type LuckyWheelSpinResult,
  type LuckyWheelStatus,
} from '@/api/luckyWheel'
import { Badge, Button } from '@/components/ui'

export interface LuckyWheelModalProps {
  open: boolean
  onClose: () => void
  /** 打开右上角开发者信封抽屉的回调（中奖后点击「打开信封查看」触发） */
  onOpenInbox?: () => void
  /** 抽奖动画完全结束后触发，便于外部同步角标或引导状态 */
  onSpinComplete?: (result: LuckyWheelSpinResult) => void
}

const SPIN_DURATION_MS = 4200
const WHEEL_SIZE = 360
const CENTER = WHEEL_SIZE / 2
const OUTER_RIM_RADIUS = 172
const SECTOR_RADIUS = 160
const HUB_RADIUS = 44

interface SectorStyle {
  fill: string
  text: string
  subText: string
  accentDot: string
}

/** 暖纸墨线视觉系统的低饱和转盘扇区配色 */
function getSectorStyle(prize: LuckyWheelPrizePublic, index: number): SectorStyle {
  if (prize.prizeType === 'THANKS') {
    return {
      fill: '#efece4',
      text: '#5c5850',
      subText: '#7a756c',
      accentDot: '#b6b0a3',
    }
  }
  if (prize.tokenAmount >= 100_000_000) {
    // 1 亿锦鲤大奖：赤陶暖金高光
    return {
      fill: '#c06040',
      text: '#faf9f5',
      subText: '#f6e4dc',
      accentDot: '#f8d58c',
    }
  }
  if (prize.tokenAmount >= 10_000_000) {
    return {
      fill: '#f5e1c8',
      text: '#6d3b14',
      subText: '#8f5220',
      accentDot: '#c06040',
    }
  }
  if (prize.tokenAmount >= 1_000_000) {
    return {
      fill: '#f6e9e3',
      text: '#7f3822',
      subText: '#9c4e36',
      accentDot: '#c06040',
    }
  }
  const paperPalette: SectorStyle[] = [
    { fill: '#fbfaf7', text: '#1f1e1b', subText: '#6b675f', accentDot: '#c06040' },
    { fill: '#eaf1ea', text: '#2f4d34', subText: '#4d7052', accentDot: '#4d7052' },
    { fill: '#f9f2e3', text: '#6e450a', subText: '#a16207', accentDot: '#a16207' },
    { fill: '#edf1f4', text: '#2f4354', subText: '#4f6478', accentDot: '#4f6478' },
  ]
  return paperPalette[index % paperPalette.length]
}

/** 将奖品名拆分为 1-2 行紧凑标签，适配扇区宽度 */
function splitPrizeLabel(name: string): [string, string?] {
  const trimmed = name.trim()
  const spaceIdx = trimmed.indexOf(' ')
  if (spaceIdx > 0 && spaceIdx < trimmed.length - 1) {
    return [trimmed.slice(0, spaceIdx), trimmed.slice(spaceIdx + 1)]
  }
  if (trimmed.length <= 4) {
    return [trimmed]
  }
  const mid = Math.ceil(trimmed.length / 2)
  return [trimmed.slice(0, mid), trimmed.slice(mid)]
}

/** 极坐标（0° 位于 12 点方向，顺时针增加）转 SVG 笛卡尔坐标 */
function polarToCartesian(cx: number, cy: number, radius: number, angleDeg: number) {
  const rad = ((angleDeg - 90) * Math.PI) / 180
  return {
    x: cx + radius * Math.cos(rad),
    y: cy + radius * Math.sin(rad),
  }
}

/** 生成单个扇区的 SVG 路径（支持 N >= 2；N === 1 时单独画整圆） */
function describeSectorPath(startDeg: number, endDeg: number, radius: number): string {
  const start = polarToCartesian(CENTER, CENTER, radius, startDeg)
  const end = polarToCartesian(CENTER, CENTER, radius, endDeg)
  const largeArc = endDeg - startDeg > 180 ? 1 : 0
  return [
    `M ${CENTER} ${CENTER}`,
    `L ${start.x.toFixed(2)} ${start.y.toFixed(2)}`,
    `A ${radius} ${radius} 0 ${largeArc} 1 ${end.x.toFixed(2)} ${end.y.toFixed(2)}`,
    'Z',
  ].join(' ')
}

/** 计算使目标扇区中线精确停在 12 点指针下方的最终顺时针旋转角度 */
export function computeTargetWheelRotation(
  currentRotation: number,
  targetIndex: number,
  sectorCount: number,
  extraTurns = 6
): number {
  if (sectorCount <= 0 || targetIndex < 0) return currentRotation
  const sectorAngle = 360 / sectorCount
  const centerDeg = (targetIndex + 0.5) * sectorAngle
  const targetMod = (360 - (centerDeg % 360) + 360) % 360
  const currentMod = ((currentRotation % 360) + 360) % 360
  const delta = (targetMod - currentMod + 360) % 360
  return currentRotation + extraTurns * 360 + delta
}

function detectReducedMotion(): boolean {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
    return false
  }
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches
}

/**
 * 新人幸运大转盘弹窗：
 * - 暖纸墨线风纯 SVG 扇区转盘 + CSS cubic-bezier(0.16, 1, 0.3, 1) 4.2s 顺滑减速停针
 * - 自动兼容 prefers-reduced-motion
 * - 中奖后展示清晰信封领奖引导，并支持一键打开右上角信封查看 API Key
 */
export function LuckyWheelModal({
  open,
  onClose,
  onOpenInbox,
  onSpinComplete,
}: LuckyWheelModalProps) {
  const titleId = useId()
  const [status, setStatus] = useState<LuckyWheelStatus | null>(null)
  const [loading, setLoading] = useState(false)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [spinError, setSpinError] = useState<string | null>(null)

  const [spinning, setSpinning] = useState(false)
  const [isAnimating, setIsAnimating] = useState(false)
  const [rotation, setRotation] = useState(0)
  const [revealedResult, setRevealedResult] = useState<LuckyWheelSpinResult | null>(null)

  const spinTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const mountedRef = useRef(true)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      if (spinTimerRef.current) {
        clearTimeout(spinTimerRef.current)
        spinTimerRef.current = null
      }
    }
  }, [])

  const clearSpinTimer = useCallback(() => {
    if (spinTimerRef.current) {
      clearTimeout(spinTimerRef.current)
      spinTimerRef.current = null
    }
  }, [])

  const applyLoadedStatus = useCallback((data: LuckyWheelStatus) => {
    setStatus(data)
    setLoadError(null)
    if (data.existingSpin) {
      setRevealedResult(data.existingSpin)
      // 如果历史中奖奖项仍在转盘上，静态对准该扇区方便回看
      const idx = data.prizes.findIndex((p) => p.id === data.existingSpin?.prizeId)
      if (idx >= 0 && data.prizes.length > 0) {
        setIsAnimating(false)
        setRotation(computeTargetWheelRotation(0, idx, data.prizes.length, 0))
      }
    } else {
      setRevealedResult(null)
    }
  }, [])

  const fetchStatus = useCallback(async () => {
    setLoading(true)
    setLoadError(null)
    setSpinError(null)
    try {
      const data = await luckyWheelApi.getStatus()
      if (!mountedRef.current) return
      applyLoadedStatus(data)
    } catch (error) {
      if (!mountedRef.current) return
      const message = error instanceof Error ? error.message : '加载幸运大转盘状态失败'
      setLoadError(message)
    } finally {
      if (mountedRef.current) {
        setLoading(false)
      }
    }
  }, [applyLoadedStatus])

  useEffect(() => {
    if (!open) {
      clearSpinTimer()
      return
    }
    let cancelled = false
    void (async () => {
      await Promise.resolve()
      if (cancelled || !mountedRef.current) return
      setLoading(true)
      setLoadError(null)
      setSpinError(null)
      try {
        const data = await luckyWheelApi.getStatus()
        if (cancelled || !mountedRef.current) return
        applyLoadedStatus(data)
      } catch (error) {
        if (cancelled || !mountedRef.current) return
        const message = error instanceof Error ? error.message : '加载幸运大转盘状态失败'
        setLoadError(message)
      } finally {
        if (!cancelled && mountedRef.current) {
          setLoading(false)
        }
      }
    })()
    return () => {
      cancelled = true
    }
  }, [open, applyLoadedStatus, clearSpinTimer])

  // 打开弹窗时锁定背景页面滚动，关闭或卸载时还原
  useEffect(() => {
    if (!open || typeof document === 'undefined') return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.body.style.overflow = prevOverflow
    }
  }, [open])

  useEffect(() => {
    if (!open) return
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !spinning) {
        onClose()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [open, spinning, onClose])

  const prizes = useMemo(() => status?.prizes ?? [], [status])
  const reducedMotion = detectReducedMotion()

  const handleSpin = useCallback(async () => {
    if (spinning || !status?.eligible || prizes.length === 0) {
      return
    }
    setSpinError(null)
    setSpinning(true)

    try {
      const result = await luckyWheelApi.spin()
      if (!mountedRef.current) return

      const targetIndex = prizes.findIndex((p) => p.id === result.prizeId)
      const safeIndex = targetIndex >= 0 ? targetIndex : 0
      const prefersReduced = detectReducedMotion()

      const finishReveal = () => {
        if (!mountedRef.current) return
        setSpinning(false)
        setIsAnimating(false)
        setRevealedResult(result)
        setStatus((prev) =>
          prev
            ? {
                ...prev,
                eligible: false,
                hasSpun: true,
                ineligibleReason: '您已经参与过新人转盘抽奖了',
                existingSpin: result,
              }
            : prev
        )
        onSpinComplete?.(result)
      }

      if (prefersReduced) {
        setIsAnimating(false)
        setRotation((prev) => computeTargetWheelRotation(prev, safeIndex, prizes.length, 0))
        finishReveal()
        return
      }

      setIsAnimating(true)
      setRotation((prev) => computeTargetWheelRotation(prev, safeIndex, prizes.length, 6))
      clearSpinTimer()
      spinTimerRef.current = setTimeout(finishReveal, SPIN_DURATION_MS + 60)
    } catch (error) {
      if (!mountedRef.current) return
      setSpinning(false)
      setIsAnimating(false)
      const message = error instanceof Error ? error.message : '抽奖失败，请稍后重试'
      setSpinError(message)
      // 若触发 409 已参与等状态变更，静默拉取最新状态同步 UI
      void fetchStatus()
    }
  }, [spinning, status, prizes, clearSpinTimer, onSpinComplete, fetchStatus])

  const handleOpenInboxClick = useCallback(() => {
    onClose()
    onOpenInbox?.()
  }, [onClose, onOpenInbox])

  // 装饰外环小铜钉坐标
  const rimDots = useMemo(() => {
    const count = 14
    return Array.from({ length: count }, (_, idx) =>
      polarToCartesian(CENTER, CENTER, OUTER_RIM_RADIUS - 5, (idx * 360) / count)
    )
  }, [])

  if (!open) return null

  const activeResult = revealedResult ?? status?.existingSpin ?? null
  const canSpin = Boolean(status?.eligible && !spinning && prizes.length > 0)

  const centerLabel = spinning
    ? '旋转中'
    : status?.hasSpun
      ? '已参与'
      : status?.eligible
        ? '立即抽奖'
        : '暂不可抽'

  return createPortal(
    <div
      className="fixed inset-0 z-[210] flex items-center justify-center p-4 bg-black/40 dark:bg-black/60 backdrop-blur-[2px] animate-editorial-in overflow-y-auto"
      role="presentation"
      onMouseDown={() => {
        if (!spinning) onClose()
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        onMouseDown={(e) => e.stopPropagation()}
        className="w-full max-w-[540px] max-h-[92vh] overflow-y-auto rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] text-[var(--text-primary)]"
      >
        {/* 顶栏 */}
        <div className="flex items-start justify-between gap-3 px-6 pt-5 pb-4 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <span className="inline-flex items-center justify-center w-7 h-7 rounded-lg bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)]">
                <FiGift className="w-4 h-4" />
              </span>
              <h2
                id={titleId}
                className="font-editorial text-lg font-semibold text-[var(--text-primary)]"
              >
                新人幸运大转盘
              </h2>
              {status?.onlyNewUsers && (
                <Badge variant="amber" size="sm" pill>
                  新注册专享
                </Badge>
              )}
            </div>
            <p className="mt-1 text-xs text-[var(--text-secondary)]">
              每位账号限享 1 次机会 · 抽中额度将通过右上角信封发放站内体验额度，一键领取即可使用
            </p>
          </div>
          <button
            type="button"
            disabled={spinning}
            onClick={onClose}
            aria-label="关闭转盘弹窗"
            className="p-1.5 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 disabled:opacity-40 cursor-pointer"
          >
            <FiX className="w-4 h-4" />
          </button>
        </div>

        {/* 内容主体 */}
        <div className="px-6 py-5 space-y-5">
          {!status && !loadError ? (
            <div className="py-16 flex flex-col items-center justify-center gap-3 text-sm text-[var(--text-secondary)]">
              <div className="w-8 h-8 rounded-full border-2 border-[var(--border-default)] border-t-[var(--accent-primary)] animate-spin" />
              <span>正在准备幸运转盘…</span>
            </div>
          ) : loadError && !status ? (
            <div className="py-12 flex flex-col items-center justify-center gap-3 text-center">
              <p className="text-sm text-[var(--accent-danger)]">{loadError}</p>
              <Button
                variant="secondary"
                size="sm"
                loading={loading}
                icon={<FiRefreshCw />}
                onClick={() => void fetchStatus()}
              >
                重试加载
              </Button>
            </div>
          ) : (
            <>
              {/* 转盘舞台 */}
              <div className="flex flex-col items-center">
                <div className="relative w-[300px] h-[300px] sm:w-[336px] sm:h-[336px] select-none">
                  {/* 顶部 12 点固定指针 */}
                  <div
                    className="absolute left-1/2 -top-2.5 -translate-x-1/2 z-20 pointer-events-none drop-shadow-sm"
                    aria-hidden="true"
                  >
                    <svg width="30" height="36" viewBox="0 0 30 36" fill="none">
                      <path
                        d="M15 34L4.5 14.5C2.5 10.8 4.4 2 15 2C25.6 2 27.5 10.8 25.5 14.5L15 34Z"
                        fill="#c06040"
                        stroke="#faf9f5"
                        strokeWidth="2"
                      />
                      <circle cx="15" cy="12" r="4" fill="#faf9f5" />
                    </svg>
                  </div>

                  {/* 外圈静态底盘 + 内圈旋转 SVG 转盘 */}
                  <svg
                    viewBox={`0 0 ${WHEEL_SIZE} ${WHEEL_SIZE}`}
                    className="w-full h-full overflow-visible"
                    role="img"
                    aria-label="幸运大转盘扇区图"
                  >
                    {/* 暖灰墨线外环 */}
                    <circle
                      cx={CENTER}
                      cy={CENTER}
                      r={OUTER_RIM_RADIUS}
                      fill="#2b2723"
                      stroke="#d3cec0"
                      strokeWidth="2"
                    />
                    {rimDots.map((dot, idx) => (
                      <circle
                        key={idx}
                        cx={dot.x}
                        cy={dot.y}
                        r="2.4"
                        fill={idx % 2 === 0 ? '#f6e4dc' : '#d4a353'}
                      />
                    ))}

                    {/* 旋转盘面 */}
                    <g
                      data-testid="lucky-wheel-rotor"
                      style={{
                        transformOrigin: `${CENTER}px ${CENTER}px`,
                        transform: `rotate(${rotation}deg)`,
                        transition:
                          isAnimating && !reducedMotion
                            ? `transform ${SPIN_DURATION_MS}ms cubic-bezier(0.16, 1, 0.3, 1)`
                            : 'none',
                      }}
                    >
                      {prizes.length === 1 ? (
                        <circle
                          cx={CENTER}
                          cy={CENTER}
                          r={SECTOR_RADIUS}
                          fill={getSectorStyle(prizes[0], 0).fill}
                          stroke="#d3cec0"
                          strokeWidth="1.5"
                        />
                      ) : (
                        prizes.map((prize, idx) => {
                          const sectorAngle = 360 / prizes.length
                          const startDeg = idx * sectorAngle
                          const endDeg = (idx + 1) * sectorAngle
                          const centerDeg = startDeg + sectorAngle / 2
                          const style = getSectorStyle(prize, idx)
                          const [line1, line2] = splitPrizeLabel(prize.name)

                          return (
                            <g key={prize.id} data-testid={`wheel-sector-${idx}`}>
                              <path
                                d={describeSectorPath(startDeg, endDeg, SECTOR_RADIUS)}
                                fill={style.fill}
                                stroke="#d3cec0"
                                strokeWidth="1.25"
                              />
                              <g transform={`rotate(${centerDeg} ${CENTER} ${CENTER})`}>
                                <circle
                                  cx={CENTER}
                                  cy={CENTER - SECTOR_RADIUS + 14}
                                  r="2.8"
                                  fill={style.accentDot}
                                />
                                <text
                                  x={CENTER}
                                  y={CENTER - 108}
                                  textAnchor="middle"
                                  fill={style.text}
                                  fontSize={prizes.length > 8 ? '11' : '12.5'}
                                  fontWeight="700"
                                  style={{ letterSpacing: '-0.01em' }}
                                >
                                  {line1}
                                </text>
                                {line2 && (
                                  <text
                                    x={CENTER}
                                    y={CENTER - 91}
                                    textAnchor="middle"
                                    fill={style.subText}
                                    fontSize={prizes.length > 8 ? '10' : '11'}
                                    fontWeight="600"
                                  >
                                    {line2}
                                  </text>
                                )}
                              </g>
                            </g>
                          )
                        })
                      )}
                      {/* 中心内环描边 */}
                      <circle
                        cx={CENTER}
                        cy={CENTER}
                        r={HUB_RADIUS + 4}
                        fill="#faf9f5"
                        stroke="#d3cec0"
                        strokeWidth="1.5"
                      />
                    </g>
                  </svg>

                  {/* 居中抽奖按钮 */}
                  <button
                    type="button"
                    data-testid="lucky-wheel-spin-btn"
                    disabled={!canSpin}
                    onClick={() => void handleSpin()}
                    className={[
                      'absolute left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2 z-10',
                      'w-[80px] h-[80px] sm:w-[86px] sm:h-[86px] rounded-full',
                      'flex flex-col items-center justify-center text-center font-semibold text-xs leading-tight',
                      'border-[3px] border-[#faf9f5] shadow-md transition-all duration-150',
                      'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)] focus-visible:ring-offset-2',
                      canSpin
                        ? 'bg-[var(--accent-primary)] text-[var(--text-inverse)] hover:bg-[var(--accent-primary-hover)] active:scale-95 cursor-pointer'
                        : 'bg-[var(--surface-subtle)] text-[var(--text-muted)] cursor-not-allowed',
                    ].join(' ')}
                  >
                    <span className="text-[13px] tracking-tight">{centerLabel}</span>
                    {canSpin && (
                      <span className="mt-0.5 text-[10px] font-normal opacity-90">GO</span>
                    )}
                  </button>
                </div>
              </div>

              {/* 抽奖报错提示 */}
              {spinError && (
                <div
                  role="alert"
                  className="rounded-xl px-4 py-3 text-xs bg-[var(--accent-danger-soft)] border border-[var(--accent-danger-border)] text-[var(--accent-danger)]"
                >
                  {spinError}
                </div>
              )}

              {/* 抽奖结果 / 已参与结果展示横幅 */}
              {activeResult && !spinning && (
                <div
                  data-testid="lucky-wheel-result-banner"
                  className={[
                    'rounded-xl p-4 border animate-editorial-in',
                    activeResult.won
                      ? activeResult.fulfillmentStatus === 'FULFILLED'
                        ? 'bg-[var(--accent-sage-soft)] border-[var(--accent-sage-border)]'
                        : 'bg-[var(--accent-primary-soft)] border-[var(--accent-primary-border)]'
                      : 'bg-[var(--surface-elevated)] border-[var(--border-default)]',
                  ].join(' ')}
                >
                  <div className="flex items-start gap-3">
                    <div
                      className={[
                        'w-9 h-9 rounded-lg flex items-center justify-center shrink-0 mt-0.5 border',
                        activeResult.won
                          ? activeResult.fulfillmentStatus === 'FULFILLED'
                            ? 'bg-[var(--surface-card)] border-[var(--accent-sage-border)] text-[var(--accent-sage)]'
                            : 'bg-[var(--surface-card)] border-[var(--accent-primary-border)] text-[var(--accent-primary)]'
                          : 'bg-[var(--surface-card)] border-[var(--border-default)] text-[var(--text-secondary)]',
                      ].join(' ')}
                    >
                      {activeResult.won ? (
                        activeResult.fulfillmentStatus === 'FULFILLED' ? (
                          <FiCheckCircle className="w-4 h-4" />
                        ) : (
                          <FiAward className="w-4 h-4" />
                        )
                      ) : (
                        <FiGift className="w-4 h-4" />
                      )}
                    </div>
                    <div className="flex-1 min-w-0">
                      <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-sm font-semibold text-[var(--text-primary)]">
                          {activeResult.won
                            ? `恭喜抽中 ${activeResult.prizeName}！`
                            : `本次抽中「${activeResult.prizeName}」`}
                        </h3>
                        {activeResult.won && activeResult.tokenAmount > 0 && (
                          <Badge variant="accent" size="sm">
                            {formatWheelTokens(activeResult.tokenAmount)} Tokens
                          </Badge>
                        )}
                        {activeResult.won && (
                          <Badge
                            variant={activeResult.fulfillmentStatus === 'FULFILLED' ? 'sage' : 'amber'}
                            size="sm"
                          >
                            {activeResult.fulfillmentStatus === 'FULFILLED'
                              ? '已送达信封'
                              : '待开发者发奖'}
                          </Badge>
                        )}
                      </div>
                      <p className="mt-1.5 text-xs text-[var(--text-secondary)] leading-relaxed">
                        {activeResult.won
                          ? activeResult.fulfillmentStatus === 'FULFILLED'
                            ? `恭喜抽中 ${activeResult.prizeName}！奖励已送达你的右上角信封，打开信封点击「一键领取并启用」即可直接使用。`
                            : `恭喜抽中 ${activeResult.prizeName}！开发者确认后将通过右上角信封为你发放站内体验额度，无需配置 API Key。`
                          : '感谢参与，祝你在 DevKnowledge 使用愉快！'}
                      </p>
                      {activeResult.won && onOpenInbox && (
                        <div className="mt-3">
                          <Button
                            variant="primary"
                            size="sm"
                            icon={<FiMail className="w-3.5 h-3.5" />}
                            onClick={handleOpenInboxClick}
                          >
                            打开信封查看
                          </Button>
                        </div>
                      )}
                    </div>
                  </div>
                </div>
              )}

              {/* 未抽奖但无资格提示（如活动未开启 / 仅限新用户） */}
              {!activeResult && !spinning && status && !status.eligible && status.ineligibleReason && (
                <div
                  data-testid="lucky-wheel-ineligible-banner"
                  className="rounded-xl px-4 py-3 text-xs bg-[var(--surface-elevated)] border border-[var(--border-default)] text-[var(--text-secondary)]"
                >
                  {status.ineligibleReason}
                </div>
              )}

              {/* 本轮奖项一览（仅展示奖项名称与库存状态，不暴露具体抽奖概率） */}
              {prizes.length > 0 && (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-elevated)] p-3.5">
                  <div className="flex items-center justify-between mb-2">
                    <span className="text-xs font-medium text-[var(--text-secondary)]">
                      本轮奖项一览（共 {prizes.length} 档）
                    </span>
                    <span className="text-[11px] text-[var(--text-muted)]">
                      中奖后经右上角信封发放
                    </span>
                  </div>
                  <div className="grid grid-cols-2 sm:grid-cols-3 gap-1.5">
                    {prizes.map((p) => (
                      <div
                        key={p.id}
                        className="flex items-center justify-between gap-1.5 px-2.5 py-1.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] text-xs"
                      >
                        <span className="truncate font-medium text-[var(--text-primary)]">
                          {p.name}
                        </span>
                        {!p.available && (
                          <span className="shrink-0 text-[11px] text-[var(--text-muted)]">
                            已领完
                          </span>
                        )}
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </>
          )}
        </div>
      </div>
    </div>,
    document.body
  )
}
