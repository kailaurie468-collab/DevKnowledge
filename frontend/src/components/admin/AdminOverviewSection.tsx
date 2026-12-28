import { useEffect, useMemo, useState } from 'react'
import {
  adminApi,
  type AdminModuleTokenUsage,
  type AdminOverview,
  type AdminTokenUsageSummary,
} from '@/api/admin'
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

const CORE_MODULE_META: Array<{ key: string; label: string }> = [
  { key: 'demo', label: 'Demo 生成' },
  { key: 'wiki', label: 'Wiki 图谱' },
  { key: 'skills', label: 'Skills 构建' },
  { key: 'router', label: '意图路由' },
]

/** 后台-概览：统计指标卡，明确隔离展示 LLM Token（真实/估算 + 四模块拆解）与 Embedding Token */
export function AdminOverviewSection() {
  const { notify } = useNotify()
  const [overview, setOverview] = useState<AdminOverview | null>(null)
  const [tokenSummary, setTokenSummary] = useState<AdminTokenUsageSummary | null>(null)

  useEffect(() => {
    adminApi
      .overview()
      .then(setOverview)
      .catch(error => notifyAdminError(error, '概览加载失败', notify))
    adminApi
      .tokenUsage()
      .then(setTokenSummary)
      .catch(error => notifyAdminError(error, 'Token 模块账单加载失败', notify))
  }, [notify])

  const llmTokens = overview
    ? (overview.llmTokens ?? overview.totalTokens)
    : tokenSummary
      ? tokenSummary.llmTokens
      : null
  const embeddingTokens = overview
    ? (overview.embeddingTokens ?? 0)
    : tokenSummary
      ? tokenSummary.embeddingTokens
      : null
  const hasLlmBreakdown =
    overview &&
    (overview.llmActualTokens !== undefined ||
      overview.llmEstimatedTokens !== undefined ||
      overview.llmPromptTokens !== undefined ||
      overview.llmCompletionTokens !== undefined)

  const moduleRows = useMemo(() => {
    const byKey = new Map<string, AdminModuleTokenUsage>()
    for (const item of tokenSummary?.byModule || []) {
      if (item?.module) {
        byKey.set(item.module.toLowerCase(), item)
      }
    }
    const rows: Array<{ key: string; label: string; usage: AdminModuleTokenUsage }> =
      CORE_MODULE_META.map(({ key, label }) => ({
        key,
        label,
        usage: byKey.get(key) ?? {
          module: key,
          callCount: 0,
          promptTokens: 0,
          completionTokens: 0,
          totalTokens: 0,
          cachedTokens: 0,
          actualTokens: 0,
          estimatedTokens: 0,
        },
      }))

    const coreSet = new Set(CORE_MODULE_META.map(m => m.key))
    for (const [key, usage] of byKey.entries()) {
      if (!coreSet.has(key)) {
        rows.push({ key, label: usage.module, usage })
      }
    }
    return rows
  }, [tokenSummary])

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

      {/* 按模块（demo / wiki / skills / router）LLM Token 账单拆解 */}
      <Card padding="md" className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <p className="text-xs font-medium text-[var(--text-secondary)]">
            LLM 模块用量明细（demo / wiki / skills / router）
          </p>
          {tokenSummary && (
            <span className="text-xs font-mono tabular-nums text-[var(--text-muted)]">
              累计调用 {formatValue(tokenSummary.callCount, 0)} 次（真实{' '}
              {formatValue(tokenSummary.actualCalls, 0)} / 估算{' '}
              {formatValue(tokenSummary.estimatedCalls, 0)}）
            </span>
          )}
        </div>

        <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3">
          {moduleRows.map(({ key, label, usage }) => (
            <div
              key={key}
              className="p-3 rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] space-y-1.5"
            >
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-medium text-[var(--text-primary)]">{label}</span>
                <span className="text-[11px] font-mono text-[var(--text-muted)]">{key}</span>
              </div>
              <p className="text-lg font-semibold tabular-nums text-[var(--text-primary)]">
                {tokenSummary ? formatValue(usage.totalTokens, 0) : '—'}
                <span className="ml-1 text-[11px] font-normal text-[var(--text-muted)]">
                  tokens
                </span>
              </p>
              <div className="flex items-center justify-between text-[11px] text-[var(--text-secondary)] tabular-nums pt-1 border-t border-[var(--border-subtle)]">
                <span>调用 {tokenSummary ? formatValue(usage.callCount, 0) : '—'} 次</span>
                <span>
                  实 {formatValue(usage.actualTokens, 0)} / 估{' '}
                  {formatValue(usage.estimatedTokens, 0)}
                </span>
              </div>
            </div>
          ))}
        </div>
      </Card>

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
