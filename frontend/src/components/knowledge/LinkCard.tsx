import { FiExternalLink } from 'react-icons/fi'
import { Badge, Card } from '@/components/ui'
import type { LinkSearchResult } from '@/types/api'

interface LinkCardProps {
  result: LinkSearchResult
}

export function LinkCard({ result }: LinkCardProps) {
  const { link, frameworkName } = result
  const fullUrl = link.anchor ? `${link.url}#${link.anchor}` : link.url

  return (
    <a
      href={fullUrl}
      target="_blank"
      rel="noopener noreferrer"
      className="group block rounded-xl focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/25"
    >
      <Card hover padding="md" className="h-full flex flex-col">
        <div className="flex items-start justify-between gap-2 mb-1.5">
          <div className="flex items-center gap-1.5 min-w-0">
            <h3 className="font-medium text-sm text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors duration-150 line-clamp-1">
              {link.title}
            </h3>
            <FiExternalLink className="w-3.5 h-3.5 text-[var(--text-muted)] shrink-0 opacity-0 group-hover:opacity-100 transition-opacity duration-150" />
          </div>
          <Badge variant="neutral" size="sm" className="shrink-0">
            {frameworkName}
          </Badge>
        </div>
        {link.description && (
          <p className="text-[13px] leading-relaxed text-[var(--text-secondary)] line-clamp-2 mb-2.5">
            {link.description}
          </p>
        )}
        {link.tags.length > 0 && (
          <div className="flex flex-wrap gap-1.5 mt-auto pt-1">
            {link.tags.map(tag => (
              <Badge key={tag} variant="neutral" size="sm">
                {tag}
              </Badge>
            ))}
          </div>
        )}
      </Card>
    </a>
  )
}
