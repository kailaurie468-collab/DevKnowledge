import { useEffect, useState } from 'react'
import { adminApi, type AdminOverview } from '@/api/admin'
import { Card } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { notifyAdminError } from './shared'

const CORE_CARDS = [
  { key: 'totalUsers', label: '用户数' },
  { key: 'totalRequests', label: '请求总数' },
  { key: 'successRate', label: '请求成功率', suffix: '%' },
  { key: 'averageLatencyMs', label: '平均耗时', suffix: 'ms' },
  { key: 'p95LatencyMs', label: 'P95 耗时', suffix: 'ms' },
  { key: 'errorCount', label: '错误数' },
  { key: 'feedbackCount', label: '反馈数' },
] as const

/** 后台-概览：统计指标卡，明确隔离展示 LLM Token（真实/估算）与 Embedding Token */
export function AdminOverviewSection() {
  const { notify } = useNotify()
  const [overview, setOverview] = useState<AdminOverview | null>(null)

  useEffect(() => {
    adminApi
      .overview()
      .then(setOverview)
      .catch(error => notifyAdminError(error, '概览加载失败', notify))
  }, [notify])

  const llmTokens = overview ? (overview.llmTokens ?? overview.totalTokens) : null
  const embeddingTokens = overview ? (overview.embeddingTokens ?? 0) : null
  const hasLlmBreakdown =
    overview &&
    (overview.llmActualTokens !== undefined ||
      overview.llmEstimatedTokens !== undefined ||
      overview.llmPromptTokens !== undefined ||
      overview.llmCompletionTokens !== undefined)

  return (
    <div className="space-y-4">
      {/* 独立 Token 口径展示行 */}
      <div className="grid grid-cols-1 gap-3.5 md:grid-cols-2">
        <Card hover padding="md" className="space-y-2.5">
          <div className="flex items-center justify-between gap-2">
            <p className="text-xs font-medium text-[var(--text-secondary)]">
              LLM Token 用量
            </p>
            <span className="text-[11px] px-2 py-0.5 rounded-full bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
              对话与生成
            </span>
          </div>
          <p className="text-2xl font-semibold tabular-nums tracking-tight text-[var(--text-primary)]">
            {llmTokens != null ? formatValue(llmTokens, 0) : '—'}
          </p>
          {hasLlmBreakdown && (
            <div className="grid grid-cols-2 gap-x-4 gap-y-1 pt-2 border-t border-[var(--border-subtle)] text-xs text-[var(--text-secondary)] tabular-nums">
              <span>真实计费：{formatValue(overview.llmActualTokens ?? 0, 0)}</span>
              <span>估算补齐：{formatValue(overview.llmEstimatedTokens ?? 0, 0)}</span>
              <span>输入 Token：{formatValue(overview.llmPromptTokens ?? 0, 0)}</span>
              <span>输出 Token：{formatValue(overview.llmCompletionTokens ?? 0, 0)}</span>
              {(overview.llmCachedTokens ?? 0) > 0 && (
                <span className="col-span-2 text-[var(--accent-sage)]">
                  缓存命中：{formatValue(overview.llmCachedTokens ?? 0, 0)}
                </span>
              )}
            </div>
          )}
        </Card>

        <Card hover padding="md" className="space-y-2.5">
          <div className="flex items-center justify-between gap-2">
            <p className="text-xs font-medium text-[var(--text-secondary)]">
              Embedding Token 用量
            </p>
            <span className="text-[11px] px-2 py-0.5 rounded-full bg-[var(--accent-slate-soft)] text-[var(--accent-slate)]">
              独立口径
            </span>
          </div>
          <p className="text-2xl font-semibold tabular-nums tracking-tight text-[var(--text-primary)]">
            {embeddingTokens != null ? formatValue(embeddingTokens, 0) : '—'}
          </p>
          <p className="pt-2 border-t border-[var(--border-subtle)] text-xs text-[var(--text-muted)]">
            仅统计文档向量化与查询嵌入消耗，不计入上方 LLM Token 口径。
          </p>
        </Card>
      </div>

      {/* 其余核心指标卡 */}
      <div className="grid grid-cols-2 gap-3.5 lg:grid-cols-4">
        {CORE_CARDS.map(card => {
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
    </div>
  )
}

function formatValue(value: number, digits: number) {
  return new Intl.NumberFormat('zh-CN', {
    maximumFractionDigits: digits,
  }).format(value)
}
