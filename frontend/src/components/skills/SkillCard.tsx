import { FiArrowUpRight, FiDownload, FiLayers, FiTrash2 } from 'react-icons/fi'
import { STEP_TYPE_LABELS } from '@/types/skills'
import { Badge, Button } from '@/components/ui'
import type { BadgeVariant } from '@/components/ui'
import type { Skill } from '@/types/skills'

export interface SkillCardProps {
  skill: Skill
  selected?: boolean
  onSelect: (skill: Skill) => void
  onUseInDemo: (skill: Skill) => void
  onExport: (id: string, name?: string) => void
  onDelete: (skill: Skill) => void
}

export const SKILL_CATEGORY_LABELS: Record<string, { label: string; variant: BadgeVariant }> = {
  frontend: { label: '前端', variant: 'slate' },
  backend: { label: '后端', variant: 'sage' },
  devops: { label: '运维', variant: 'amber' },
  database: { label: '数据库', variant: 'accent' },
  testing: { label: '测试', variant: 'neutral' },
  other: { label: '其他', variant: 'neutral' },
}

/** 相对时间格式化 */
function formatTimeAgo(dateStr?: string): string {
  if (!dateStr) return ''
  const date = new Date(dateStr)
  if (Number.isNaN(date.getTime())) return ''
  const diffMin = Math.floor((Date.now() - date.getTime()) / 60000)
  if (diffMin < 1) return '刚刚'
  if (diffMin < 60) return `${diffMin} 分钟前`
  const diffHour = Math.floor(diffMin / 60)
  if (diffHour < 24) return `${diffHour} 小时前`
  const diffDay = Math.floor(diffHour / 24)
  if (diffDay < 30) return `${diffDay} 天前`
  return date.toLocaleDateString('zh-CN')
}

/**
 * Skill 列表卡片组件（温暖纸感风格，支持选中、在 Demo 中使用、导出、删除）
 */
export function SkillCard({
  skill,
  selected = false,
  onSelect,
  onUseInDemo,
  onExport,
  onDelete,
}: SkillCardProps) {
  const steps = Array.isArray(skill.steps) ? skill.steps : []
  const catMeta = skill.category
    ? SKILL_CATEGORY_LABELS[skill.category] || { label: skill.category, variant: 'neutral' as BadgeVariant }
    : null
  const timeAgo = formatTimeAgo(skill.updatedAt || skill.createdAt)

  return (
    <div
      role="button"
      tabIndex={0}
      onClick={() => onSelect(skill)}
      onKeyDown={(e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault()
          onSelect(skill)
        }
      }}
      className={[
        'group rounded-xl border p-4 cursor-pointer transition-all duration-150 ease-[var(--ease-editorial)]',
        'shadow-[var(--shadow-card)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/30',
        selected
          ? 'bg-[var(--accent-primary-soft)]/40 border-[var(--accent-primary-border)]'
          : 'bg-[var(--surface-card)] border-[var(--border-default)] hover:border-[var(--border-strong)] hover:shadow-[var(--shadow-card-hover)]',
      ].join(' ')}
    >
      {/* 头部：名称 + 分类 + 版本 */}
      <div className="flex items-start justify-between gap-2 mb-1.5">
        <h3 className="text-[14.5px] font-semibold text-[var(--text-primary)] line-clamp-1">
          {skill.name}
        </h3>
        <div className="flex items-center gap-1.5 shrink-0">
          {catMeta && <Badge variant={catMeta.variant}>{catMeta.label}</Badge>}
          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)]">
            v{skill.version ?? 1}
          </span>
        </div>
      </div>

      {/* 描述 */}
      {skill.description && (
        <p className="text-xs text-[var(--text-secondary)] line-clamp-2 leading-relaxed mb-3">
          {skill.description}
        </p>
      )}

      {/* 步骤摘要 */}
      <div className="flex items-center gap-2 flex-wrap mb-3.5">
        <span className="inline-flex items-center gap-1 text-[11px] font-mono tabular-nums text-[var(--text-muted)]">
          <FiLayers className="w-3 h-3" />
          <span>{steps.length} 个步骤</span>
        </span>
        {steps.slice(0, 3).map((step, idx) => (
          <Badge key={step.id || idx} variant="neutral">
            {STEP_TYPE_LABELS[step.stepType] || step.stepType}
          </Badge>
        ))}
        {steps.length > 3 && (
          <span className="text-[11px] text-[var(--text-muted)]">+{steps.length - 3}</span>
        )}
      </div>

      {/* 底部：更新时间 + 快捷动作 */}
      <div
        className="flex items-center justify-between gap-2 pt-2.5 border-t border-[var(--border-subtle)]"
        onClick={(e) => e.stopPropagation()}
      >
        <span className="text-[11px] text-[var(--text-muted)]">{timeAgo}</span>

        <div className="flex items-center gap-1">
          <Button
            variant="secondary"
            size="sm"
            onClick={() => onUseInDemo(skill)}
            className="h-7 px-2.5 text-[11.5px] border-[var(--accent-primary-border)] text-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)] hover:border-[var(--accent-primary)]"
          >
            <span>在 Demo 中使用</span>
            <FiArrowUpRight className="w-3 h-3" />
          </Button>

          <button
            type="button"
            onClick={() => onExport(skill.id, skill.name)}
            title="导出 Markdown"
            aria-label="导出 Markdown"
            className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
          >
            <FiDownload className="w-3.5 h-3.5" />
          </button>

          <button
            type="button"
            onClick={() => onDelete(skill)}
            title="删除 Skill"
            aria-label="删除 Skill"
            className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] transition-colors cursor-pointer"
          >
            <FiTrash2 className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>
    </div>
  )
}
