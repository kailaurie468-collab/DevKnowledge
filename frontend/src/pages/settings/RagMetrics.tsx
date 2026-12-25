import { useState, useEffect, useMemo } from 'react'
import { settingsApi } from '@/api/settings'
import { Badge, Card } from '@/components/ui'
import type { RagMetric } from '@/types/api'

// 标准数值 SVG 坐标系，避免百分比写进 polyline points 导致不渲染
const CHART_W = 600
const CHART_H = 200
const CHART_PAD = { top: 24, right: 24, bottom: 28, left: 46 }
const PLOT_W = CHART_W - CHART_PAD.left - CHART_PAD.right
const PLOT_H = CHART_H - CHART_PAD.top - CHART_PAD.bottom
const BASELINE_Y = CHART_PAD.top + PLOT_H

export function RagMetrics() {
  const [metrics, setMetrics] = useState<RagMetric[]>([])
  const [loading, setLoading] = useState(true)
  const [hoveredIdx, setHoveredIdx] = useState<number | null>(null)

  useEffect(() => {
    setLoading(true)
    settingsApi
      .getRagMetrics()
      .then(setMetrics)
      .catch(console.error)
      .finally(() => setLoading(false))
  }, [])

  const {
    ragUsedMetrics,
    avgSimilarity,
    avgRetrievalMs,
    ragUsageRate,
    avgBm25Count,
    avgVectorCount,
    avgMergedCount,
    chartData,
    yMax,
  } = useMemo(() => {
    const ragUsed = metrics.filter(m => m.ragUsed)
    // V22 起相似度为向量余弦口径；旧数据是 RRF 排名分（~0.016），混算会拉低真实值
    const newOnly = ragUsed.filter(m => m.vectorCount != null)

    const sim =
      newOnly.length > 0
        ? newOnly.reduce((sum, m) => sum + (m.avgSimilarity || 0), 0) / newOnly.length
        : 0
    const latency =
      ragUsed.length > 0
        ? ragUsed.reduce((sum, m) => sum + (m.retrievalMs || 0), 0) / ragUsed.length
        : 0
    const rate = metrics.length > 0 ? (ragUsed.length / metrics.length) * 100 : 0
    const bm25 =
      newOnly.length > 0
        ? newOnly.reduce((sum, m) => sum + (m.bm25Count || 0), 0) / newOnly.length
        : 0
    const vec =
      newOnly.length > 0
        ? newOnly.reduce((sum, m) => sum + (m.vectorCount || 0), 0) / newOnly.length
        : 0
    const merged =
      newOnly.length > 0
        ? newOnly.reduce((sum, m) => sum + (m.mergedCount || 0), 0) / newOnly.length
        : 0

    // 按日期聚合新口径余弦相似度
    const dailyMap = new Map<string, number[]>()
    newOnly.forEach(m => {
      const date = m.createdAt.slice(0, 10)
      if (!dailyMap.has(date)) dailyMap.set(date, [])
      dailyMap.get(date)!.push(m.avgSimilarity || 0)
    })
    const daily = Array.from(dailyMap.entries())
      .map(([date, values]) => ({
        date,
        avg: values.reduce((a, b) => a + b, 0) / values.length,
        count: values.length,
      }))
      .sort((a, b) => a.date.localeCompare(b.date))
      .slice(-7)

    const rawMax = Math.max(...daily.map(d => d.avg), 0)
    const computedYMax = Math.min(1, Math.max(Math.ceil(rawMax * 10) / 10, 0.2))

    return {
      ragUsedMetrics: ragUsed,
      avgSimilarity: sim,
      avgRetrievalMs: latency,
      ragUsageRate: rate,
      avgBm25Count: bm25,
      avgVectorCount: vec,
      avgMergedCount: merged,
      chartData: daily,
      yMax: computedYMax,
    }
  }, [metrics])

  // 计算精确的数值 SVG 点坐标
  const chartPoints = useMemo(() => {
    return chartData.map((d, i) => {
      const x =
        chartData.length === 1
          ? CHART_PAD.left + PLOT_W / 2
          : CHART_PAD.left + (i / (chartData.length - 1)) * PLOT_W
      const clampedVal = Math.max(0, Math.min(d.avg, yMax))
      const y = BASELINE_Y - (clampedVal / yMax) * PLOT_H
      return { ...d, x, y }
    })
  }, [chartData, yMax])

  const polylinePoints = chartPoints.map(p => `${p.x.toFixed(2)},${p.y.toFixed(2)}`).join(' ')
  const areaPoints =
    chartPoints.length >= 2
      ? [
          `${chartPoints[0].x.toFixed(2)},${BASELINE_Y}`,
          ...chartPoints.map(p => `${p.x.toFixed(2)},${p.y.toFixed(2)}`),
          `${chartPoints[chartPoints.length - 1].x.toFixed(2)},${BASELINE_Y}`,
        ].join(' ')
      : ''

  const yTicks = [0, 0.25, 0.5, 0.75, 1].map(ratio => ({
    value: yMax * ratio,
    y: BASELINE_Y - ratio * PLOT_H,
  }))

  const activePoint = hoveredIdx !== null ? chartPoints[hoveredIdx] : null

  if (loading) {
    return (
      <Card padding="lg" className="text-center text-sm text-[var(--text-muted)]">
        正在加载检索指标…
      </Card>
    )
  }

  const statCards = [
    { label: '平均相似度（向量余弦）', value: `${(avgSimilarity * 100).toFixed(1)}%` },
    { label: '平均检索耗时', value: `${avgRetrievalMs.toFixed(0)}`, unit: 'ms' },
    { label: 'RAG 使用率', value: `${ragUsageRate.toFixed(0)}%` },
    { label: 'BM25 平均召回', value: avgBm25Count.toFixed(1), unit: '篇' },
    { label: '向量平均召回', value: avgVectorCount.toFixed(1), unit: '篇' },
    { label: '融合后平均结果', value: avgMergedCount.toFixed(1), unit: '篇' },
  ]

  return (
    <div className="space-y-5">
      {/* 概览指标卡 */}
      <div className="grid grid-cols-2 md:grid-cols-3 gap-4">
        {statCards.map(item => (
          <Card key={item.label} hover padding="md">
            <p className="text-xs text-[var(--text-secondary)]">{item.label}</p>
            <p className="mt-2 text-2xl font-semibold text-[var(--text-primary)] tabular-nums tracking-tight">
              {item.value}
              {item.unit && (
                <span className="ml-1 text-xs font-normal text-[var(--text-muted)]">
                  {item.unit}
                </span>
              )}
            </p>
          </Card>
        ))}
      </div>

      {/* 相似度趋势折线图（标准 viewBox="0 0 600 200" 数值坐标系） */}
      <Card padding="lg" className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 className="text-sm font-semibold text-[var(--text-primary)]">
              相似度趋势（近 7 天）
            </h2>
            <p className="text-xs text-[var(--text-muted)] mt-0.5">
              仅统计向量余弦口径记录，悬停数据点查看明细
            </p>
          </div>
          {chartData.length > 0 && (
            <Badge variant="accent" size="sm" pill>
              近 {chartData.length} 个活跃日
            </Badge>
          )}
        </div>

        {chartPoints.length === 0 ? (
          <p className="text-sm text-[var(--text-muted)] py-10 text-center">
            暂无可绘制的新口径相似度数据
          </p>
        ) : (
          <div className="relative w-full">
            <svg
              viewBox={`0 0 ${CHART_W} ${CHART_H}`}
              className="w-full h-auto block select-none"
              role="img"
              aria-label="近 7 天 RAG 相似度趋势折线图"
            >
              <defs>
                <linearGradient id="ragSimilarityArea" x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stopColor="var(--accent-primary)" stopOpacity="0.2" />
                  <stop offset="100%" stopColor="var(--accent-primary)" stopOpacity="0.01" />
                </linearGradient>
              </defs>

              {/* 水平辅助网格线与 Y 轴刻度 */}
              {yTicks.map((tick, idx) => (
                <g key={tick.value}>
                  <line
                    x1={CHART_PAD.left}
                    y1={tick.y}
                    x2={CHART_W - CHART_PAD.right}
                    y2={tick.y}
                    stroke={idx === 0 ? 'var(--border-default)' : 'var(--border-subtle)'}
                    strokeDasharray={idx === 0 ? undefined : '4 4'}
                    strokeWidth="1"
                  />
                  <text
                    x={CHART_PAD.left - 8}
                    y={tick.y + 4}
                    textAnchor="end"
                    fontSize="10"
                    fill="var(--text-muted)"
                    style={{ fontVariantNumeric: 'tabular-nums' }}
                  >
                    {(tick.value * 100).toFixed(0)}%
                  </text>
                </g>
              ))}

              {/* 悬停垂线 */}
              {activePoint && (
                <line
                  x1={activePoint.x}
                  y1={CHART_PAD.top}
                  x2={activePoint.x}
                  y2={BASELINE_Y}
                  stroke="var(--border-strong)"
                  strokeDasharray="3 3"
                  strokeWidth="1"
                />
              )}

              {/* 渐变面积填充 */}
              {areaPoints && <polygon points={areaPoints} fill="url(#ragSimilarityArea)" />}

              {/* 折线主体（合法纯数值坐标） */}
              {chartPoints.length >= 2 && (
                <polyline
                  points={polylinePoints}
                  fill="none"
                  stroke="var(--accent-primary)"
                  strokeWidth="2.5"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                />
              )}

              {/* X 轴日期标签 */}
              {chartPoints.map(p => (
                <text
                  key={`x-${p.date}`}
                  x={p.x}
                  y={CHART_H - 8}
                  textAnchor="middle"
                  fontSize="10"
                  fill="var(--text-muted)"
                  style={{ fontVariantNumeric: 'tabular-nums' }}
                >
                  {p.date.slice(5)}
                </text>
              ))}

              {/* 数据圆点与大热区 Hover */}
              {chartPoints.map((p, i) => {
                const isActive = hoveredIdx === i
                return (
                  <g
                    key={p.date}
                    onMouseEnter={() => setHoveredIdx(i)}
                    onMouseLeave={() => setHoveredIdx(null)}
                    onFocus={() => setHoveredIdx(i)}
                    onBlur={() => setHoveredIdx(null)}
                    tabIndex={0}
                    className="outline-none cursor-pointer"
                  >
                    {isActive && (
                      <circle
                        cx={p.x}
                        cy={p.y}
                        r="10"
                        fill="var(--accent-primary)"
                        fillOpacity="0.14"
                      />
                    )}
                    <circle
                      cx={p.x}
                      cy={p.y}
                      r={isActive ? 5.5 : 4}
                      fill="var(--surface-card)"
                      stroke="var(--accent-primary)"
                      strokeWidth="2.5"
                    />
                    {/* 扩大交互热区，提升悬停手感 */}
                    <circle cx={p.x} cy={p.y} r="16" fill="transparent" />
                  </g>
                )
              })}
            </svg>

            {/* HTML 悬浮提示卡（靠近顶部自动下翻，亮暗自适应、不裁切） */}
            {activePoint && (
              <div
                className="pointer-events-none absolute z-10 px-2.5 py-1.5 rounded-lg bg-[var(--surface-elevated)] border border-[var(--border-default)] shadow-[var(--shadow-popover)] text-xs whitespace-nowrap"
                style={{
                  left: `${Math.min(90, Math.max(10, (activePoint.x / CHART_W) * 100))}%`,
                  top: `${
                    activePoint.y < 64
                      ? ((activePoint.y + 14) / CHART_H) * 100
                      : ((activePoint.y - 12) / CHART_H) * 100
                  }%`,
                  transform: activePoint.y < 64 ? 'translate(-50%, 0)' : 'translate(-50%, -100%)',
                }}
              >
                <div className="font-mono text-[11px] text-[var(--text-muted)] tabular-nums">
                  {activePoint.date}
                </div>
                <div className="font-semibold text-[var(--accent-primary)] tabular-nums">
                  {(activePoint.avg * 100).toFixed(1)}%
                  <span className="ml-1.5 font-normal text-[11px] text-[var(--text-secondary)]">
                    {activePoint.count} 次检索
                  </span>
                </div>
              </div>
            )}
          </div>
        )}
      </Card>

      {/* 检索详情表格 */}
      <Card padding="none" className="overflow-hidden">
        <div className="flex items-center justify-between px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
          <h3 className="text-sm font-semibold text-[var(--text-primary)]">
            检索详情（最近 20 条）
          </h3>
          <Badge variant="neutral" size="sm">
            {ragUsedMetrics.length} 条记录
          </Badge>
        </div>

        {ragUsedMetrics.length === 0 ? (
          <p className="text-sm text-[var(--text-muted)] py-10 text-center">暂无 RAG 检索记录</p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-sm text-left">
              <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
                <tr>
                  <th className="py-2.5 pl-5 pr-4 font-medium">Demo</th>
                  <th className="py-2.5 px-3 font-medium">top-K</th>
                  <th className="py-2.5 px-3 font-medium">命中数</th>
                  <th className="py-2.5 px-3 font-medium">BM25</th>
                  <th className="py-2.5 px-3 font-medium">向量</th>
                  <th className="py-2.5 px-3 font-medium">最终</th>
                  <th className="py-2.5 px-3 font-medium">精排</th>
                  <th className="py-2.5 px-3 font-medium">相似度</th>
                  <th className="py-2.5 px-3 font-medium">耗时</th>
                  <th className="py-2.5 pl-3 pr-5 font-medium">工具调用</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[var(--border-subtle)] tabular-nums">
                {ragUsedMetrics.slice(0, 20).map((m, i) => (
                  <tr
                    key={`${m.demoId}-${m.createdAt}-${i}`}
                    className="hover:bg-[var(--surface-subtle)]/40 transition-colors duration-100"
                  >
                    <td className="py-2.5 pl-5 pr-4 max-w-[210px] truncate text-[var(--text-primary)] font-medium">
                      {m.demoTitle}
                    </td>
                    <td className="py-2.5 px-3 text-[var(--text-secondary)]">{m.topK}</td>
                    <td className="py-2.5 px-3 text-[var(--text-secondary)]">{m.chunkCount}</td>
                    <td className="py-2.5 px-3 text-[var(--text-secondary)]">
                      {m.bm25Count ?? '-'}
                    </td>
                    <td className="py-2.5 px-3 text-[var(--text-secondary)]">
                      {m.vectorCount ?? '-'}
                    </td>
                    <td className="py-2.5 px-3 text-[var(--text-secondary)]">
                      {m.mergedCount ?? '-'}
                    </td>
                    <td className="py-2.5 px-3">
                      {m.rerankUsed == null ? (
                        <span className="text-[var(--text-muted)]">-</span>
                      ) : m.rerankUsed ? (
                        <Badge variant="sage" size="sm" pill>
                          是
                        </Badge>
                      ) : (
                        <Badge variant="neutral" size="sm" pill>
                          否
                        </Badge>
                      )}
                    </td>
                    <td className="py-2.5 px-3 font-mono text-[var(--text-primary)]">
                      {m.vectorCount == null ? (
                        <span
                          title="旧口径数据（RRF 排名分），与向量余弦不可比"
                          className="text-[var(--text-muted)]"
                        >
                          {((m.avgSimilarity || 0) * 100).toFixed(1)}%*
                        </span>
                      ) : (
                        `${((m.avgSimilarity || 0) * 100).toFixed(1)}%`
                      )}
                    </td>
                    <td className="py-2.5 px-3 font-mono text-[var(--text-secondary)]">
                      {m.retrievalMs}ms
                    </td>
                    <td className="py-2.5 pl-3 pr-5 text-[var(--text-secondary)]">
                      {m.toolCallCount}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}

        {ragUsedMetrics.some(m => m.vectorCount == null) && (
          <p className="px-5 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)] text-xs text-[var(--text-muted)]">
            * 旧口径数据：当时相似度记录的是 RRF 排名分（典型值约 1.6%），并非向量余弦相似度，仅供参考。
          </p>
        )}
      </Card>
    </div>
  )
}
