import { FiChevronRight } from 'react-icons/fi'
import { Badge, Card, type BadgeVariant } from '@/components/ui'
import type { Framework } from '@/types/api'

interface FrameworkGridProps {
  frameworks: Framework[]
  onSelect: (framework: Framework) => void
}

const CATEGORY_VARIANTS: Record<string, BadgeVariant> = {
  frontend: 'slate',
  backend: 'sage',
  mobile: 'amber',
}

const CATEGORY_LABELS: Record<string, string> = {
  frontend: '前端',
  backend: '后端',
  mobile: '移动端',
}

export function FrameworkGrid({ frameworks, onSelect }: FrameworkGridProps) {
  if (frameworks.length === 0) {
    return (
      <Card
        elevated
        className="text-center py-12 text-sm text-[var(--text-muted)] border-dashed"
      >
        暂无可用框架条目
      </Card>
    )
  }

  return (
    <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-4">
      {frameworks.map(fw => (
        <button
          key={fw.id}
          type="button"
          onClick={() => onSelect(fw)}
          className="group w-full text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/25 rounded-xl cursor-pointer"
        >
          <Card hover padding="md" className="h-full flex flex-col">
            <div className="flex items-start justify-between gap-2.5 mb-2.5">
              <div className="flex items-center gap-3 min-w-0">
                {fw.iconUrl ? (
                  <img
                    src={fw.iconUrl}
                    alt={fw.name}
                    className="w-9 h-9 rounded-lg object-contain p-1 bg-[var(--surface-subtle)] border border-[var(--border-subtle)] shrink-0"
                  />
                ) : (
                  <div className="w-9 h-9 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-sm font-semibold text-[var(--text-primary)] shrink-0">
                    {fw.name[0]}
                  </div>
                )}
                <div className="min-w-0">
                  <h3 className="font-medium text-sm text-[var(--text-primary)] truncate group-hover:text-[var(--accent-primary)] transition-colors duration-150">
                    {fw.name}
                  </h3>
                  <Badge
                    variant={CATEGORY_VARIANTS[fw.category] || 'neutral'}
                    size="sm"
                    pill
                    className="mt-1"
                  >
                    {CATEGORY_LABELS[fw.category] || fw.category}
                  </Badge>
                </div>
              </div>
              <FiChevronRight className="w-4 h-4 text-[var(--text-muted)] shrink-0 mt-1 opacity-60 group-hover:opacity-100 group-hover:translate-x-0.5 transition-all duration-150" />
            </div>
            {fw.description && (
              <p className="text-[13px] leading-relaxed text-[var(--text-secondary)] line-clamp-2">
                {fw.description}
              </p>
            )}
          </Card>
        </button>
      ))}
    </div>
  )
}
