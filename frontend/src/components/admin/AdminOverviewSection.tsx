import { useEffect, useState } from 'react'
import { adminApi, type AdminOverview } from '@/api/admin'
import { Card } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { notifyAdminError } from './shared'

const OVERVIEW_CARDS = [
  { key: 'totalUsers', label: '用户数' },
  { key: 'totalTokens', label: '累计 Token' },
  { key: 'totalRequests', label: '请求总数' },
  { key: 'successRate', label: '请求成功率', suffix: '%' },
  { key: 'averageLatencyMs', label: '平均耗时', suffix: 'ms' },
  { key: 'p95LatencyMs', label: 'P95 耗时', suffix: 'ms' },
  { key: 'errorCount', label: '错误数' },
  { key: 'feedbackCount', label: '反馈数' },
] as const

/** 后台-概览：统计指标卡 */
export function AdminOverviewSection() {
  const { notify } = useNotify()
  const [overview, setOverview] = useState<AdminOverview | null>(null)

  useEffect(() => {
    adminApi
      .overview()
      .then(setOverview)
      .catch(error => notifyAdminError(error, '概览加载失败', notify))
  }, [notify])

  return (
    <div className="grid grid-cols-2 gap-3.5 lg:grid-cols-4">
      {OVERVIEW_CARDS.map(card => {
        const value = overview ? overview[card.key] : null
        const isErrorHighlight = card.key === 'errorCount' && value != null && value > 0
        return (
          <Card key={card.key} hover padding="md">
            <p className="text-xs text-[var(--text-secondary)]">{card.label}</p>
            <p
              className={[
                'mt-2 text-2xl font-semibold tabular-nums tracking-tight',
                isErrorHighlight ? 'text-[var(--accent-danger)]' : 'text-[var(--text-primary)]',
              ].join(' ')}
            >
              {value != null ? formatValue(value, card.key === 'successRate' ? 2 : 0) : '—'}
              {value != null && 'suffix' in card && (
                <span className="ml-1 text-xs font-normal text-[var(--text-muted)]">
                  {card.suffix}
                </span>
              )}
            </p>
          </Card>
        )
      })}
    </div>
  )
}

function formatValue(value: number, digits: number) {
  return new Intl.NumberFormat('zh-CN', {
    maximumFractionDigits: digits,
  }).format(value)
}
