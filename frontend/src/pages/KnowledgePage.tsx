import { useState, useEffect, useCallback, useRef } from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import { FiArrowLeft, FiArrowRight, FiExternalLink, FiGlobe, FiBookOpen } from 'react-icons/fi'
import { knowledgeApi, type WebSearchResult } from '@/api/knowledge'
import { SearchBar } from '@/components/knowledge/SearchBar'
import { FrameworkGrid } from '@/components/knowledge/FrameworkGrid'
import { LinkCard } from '@/components/knowledge/LinkCard'
import { Badge, Button, Card, type BadgeVariant } from '@/components/ui'
import type { Framework, KnowledgeLink, LinkSearchResult } from '@/types/api'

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

export function KnowledgePage() {
  const location = useLocation()
  const navigate = useNavigate()
  const [searchParams, setSearchParams] = useSearchParams()
  const consumedRouteQueryRef = useRef('')

  const [frameworks, setFrameworks] = useState<Framework[]>([])
  const [selectedFw, setSelectedFw] = useState<Framework | null>(null)
  const [links, setLinks] = useState<KnowledgeLink[]>([])
  const [searchResults, setSearchResults] = useState<LinkSearchResult[]>([])
  const [webResults, setWebResults] = useState<WebSearchResult[]>([])
  const [isSearching, setIsSearching] = useState(false)
  const [searchQuery, setSearchQuery] = useState('')
  const [globalInputSync, setGlobalInputSync] = useState<string | undefined>(undefined)

  // 框架内搜索
  const [fwSearchQuery, setFwSearchQuery] = useState('')
  const [fwSearchResults, setFwSearchResults] = useState<LinkSearchResult[]>([])
  const [fwSearching, setFwSearching] = useState(false)

  useEffect(() => {
    knowledgeApi.getFrameworks().then(setFrameworks).catch(console.error)
  }, [])

  useEffect(() => {
    if (selectedFw) {
      knowledgeApi.getFrameworkLinks(selectedFw.slug).then(setLinks).catch(console.error)
      // 切换框架时清除框架内搜索
      setFwSearchQuery('')
      setFwSearchResults([])
    }
  }, [selectedFw])

  // 全局搜索
  const handleSearch = useCallback(async (query: string) => {
    const trimmed = query.trim()
    if (!trimmed) {
      consumedRouteQueryRef.current = ''
      setSearchResults([])
      setWebResults([])
      setIsSearching(false)
      setSearchQuery('')
      setSearchParams(
        (prev) => {
          if (!prev.has('q')) return prev
          const next = new URLSearchParams(prev)
          next.delete('q')
          return next
        },
        { replace: true }
      )
      return
    }
    setSearchQuery(trimmed)
    setIsSearching(true)
    try {
      const [localResults, webSearchResults] = await Promise.all([
        knowledgeApi.searchLinks(trimmed).catch(() => []),
        knowledgeApi.webSearch(trimmed, 8).catch(() => []),
      ])
      setSearchResults(localResults)
      setWebResults(webSearchResults)
    } catch (err) {
      console.error(err)
    } finally {
      setIsSearching(false)
    }
  }, [setSearchParams])

  // 读取 URL ?q=... 或 HomePage 传入的 location.state.initialQuery 自动回填并触发检索
  useEffect(() => {
    const stateQuery =
      (location.state as { initialQuery?: string } | null)?.initialQuery?.trim() || ''
    const paramQuery = searchParams.get('q')?.trim() || ''
    const incoming = paramQuery || stateQuery
    if (!incoming) {
      consumedRouteQueryRef.current = ''
      return
    }
    if (consumedRouteQueryRef.current === incoming) return
    consumedRouteQueryRef.current = incoming
    setSelectedFw(null)
    setGlobalInputSync(incoming)
    void handleSearch(incoming)
    if (stateQuery) {
      navigate(location.pathname + location.search, { replace: true, state: null })
    }
  }, [handleSearch, location.pathname, location.search, location.state, navigate, searchParams])

  // 框架内搜索
  const handleFwSearch = useCallback(async (query: string) => {
    if (!query.trim() || !selectedFw) {
      setFwSearchQuery('')
      setFwSearchResults([])
      return
    }
    setFwSearchQuery(query)
    setFwSearching(true)
    try {
      const results = await knowledgeApi.searchLinks(query, selectedFw.slug).catch(() => [])
      setFwSearchResults(results)
    } catch (err) {
      console.error(err)
    } finally {
      setFwSearching(false)
    }
  }, [selectedFw])

  // 框架内搜索 → 扩大至全局搜索
  const expandToGlobalSearch = useCallback(() => {
    if (fwSearchQuery) {
      const q = fwSearchQuery
      setGlobalInputSync(q)
      setSearchQuery(q)
      handleSearch(q)
      setFwSearchQuery('')
      setFwSearchResults([])
    }
  }, [fwSearchQuery, handleSearch])

  const resetGlobalSearch = () => {
    consumedRouteQueryRef.current = ''
    setGlobalInputSync('')
    setSearchQuery('')
    setSearchResults([])
    setWebResults([])
    if (searchParams.has('q')) {
      const next = new URLSearchParams(searchParams)
      next.delete('q')
      setSearchParams(next, { replace: true })
    }
  }

  const showGlobalSearch = searchQuery.length > 0

  return (
    <div className="max-w-[960px] mx-auto space-y-6 animate-editorial-in">
      {/* 页头 */}
      <div>
        <h1 className="font-editorial text-2xl font-semibold text-[var(--text-primary)]">
          知识搜索
        </h1>
        <p className="mt-1 text-sm text-[var(--text-secondary)]">
          浏览常用框架文档索引，或融合本地知识链接与 Web 实时检索
        </p>
      </div>

      {/* 主搜索框 */}
      <SearchBar
        onSearch={handleSearch}
        externalValue={globalInputSync}
        enableShortcut
        placeholder="搜索文档或技术主题，例如 React useEffect…"
      />

      {showGlobalSearch ? (
        <div className="space-y-7">
          <div className="flex items-center justify-between gap-3">
            <button
              type="button"
              onClick={resetGlobalSearch}
              className="inline-flex items-center gap-1.5 text-sm text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] transition-colors duration-150 cursor-pointer"
            >
              <FiArrowLeft className="w-4 h-4" />
              <span>返回框架列表</span>
            </button>
            <span className="text-xs text-[var(--text-muted)] truncate max-w-[320px]">
              关键词：{searchQuery}
            </span>
          </div>

          {/* 本地知识库结果 */}
          <section className="space-y-3">
            <div className="flex items-center gap-2">
              <FiBookOpen className="w-4 h-4 text-[var(--text-muted)]" />
              <h2 className="text-sm font-medium text-[var(--text-primary)]">本地文档索引</h2>
              {isSearching ? (
                <Badge variant="slate" size="sm" dot>
                  检索中…
                </Badge>
              ) : (
                <Badge variant="neutral" size="sm">
                  {searchResults.length} 条
                </Badge>
              )}
            </div>
            {searchResults.length > 0 ? (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
                {searchResults.map(result => (
                  <LinkCard key={result.link.id} result={result} />
                ))}
              </div>
            ) : (
              !isSearching && (
                <Card
                  elevated
                  padding="md"
                  className="text-center text-sm text-[var(--text-muted)] border-dashed"
                >
                  本地索引暂无匹配结果
                </Card>
              )
            )}
          </section>

          {/* Web 搜索结果 */}
          {!isSearching && (
            <section className="space-y-3">
              <div className="flex items-center gap-2">
                <FiGlobe className="w-4 h-4 text-[var(--text-muted)]" />
                <h2 className="text-sm font-medium text-[var(--text-primary)]">Web 搜索</h2>
                <Badge variant="neutral" size="sm">
                  {webResults.length} 条
                </Badge>
              </div>
              {webResults.length > 0 ? (
                <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
                  {webResults.map((result, i) => (
                    <a
                      key={`${result.url}-${i}`}
                      href={result.url}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="group block rounded-xl focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/25"
                    >
                      <Card hover padding="md" className="h-full flex flex-col">
                        <div className="flex items-start justify-between gap-2 mb-1">
                          <h3 className="font-medium text-sm text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors duration-150 line-clamp-1">
                            {result.title}
                          </h3>
                          <FiExternalLink className="w-3.5 h-3.5 text-[var(--text-muted)] shrink-0 mt-0.5 opacity-0 group-hover:opacity-100 transition-opacity duration-150" />
                        </div>
                        <p className="text-xs font-mono text-[var(--text-muted)] mb-2 truncate">
                          {result.url}
                        </p>
                        {result.description && (
                          <p className="text-[13px] leading-relaxed text-[var(--text-secondary)] line-clamp-2 mt-auto">
                            {result.description}
                          </p>
                        )}
                      </Card>
                    </a>
                  ))}
                </div>
              ) : (
                <Card
                  elevated
                  padding="md"
                  className="text-center text-sm text-[var(--text-muted)] border-dashed"
                >
                  暂无 Web 搜索结果
                </Card>
              )}
            </section>
          )}
        </div>
      ) : selectedFw ? (
        <div className="space-y-5">
          {/* 面包屑 */}
          <div className="flex items-center gap-2 text-sm">
            <button
              type="button"
              onClick={() => { setSelectedFw(null); setLinks([]) }}
              className="inline-flex items-center gap-1.5 text-[var(--text-secondary)] hover:text-[var(--accent-primary)] transition-colors duration-150 cursor-pointer"
            >
              <FiArrowLeft className="w-4 h-4" />
              <span>框架列表</span>
            </button>
            <span className="text-[var(--text-muted)]">/</span>
            <span className="font-medium text-[var(--text-primary)]">{selectedFw.name}</span>
          </div>

          {/* 框架信息卡片 */}
          <Card elevated padding="md" className="flex flex-wrap items-start justify-between gap-4">
            <div className="flex items-start gap-3.5 min-w-0">
              {selectedFw.iconUrl ? (
                <img
                  src={selectedFw.iconUrl}
                  alt={selectedFw.name}
                  className="w-11 h-11 rounded-xl object-contain p-1.5 bg-[var(--surface-card)] border border-[var(--border-subtle)] shrink-0"
                />
              ) : (
                <div className="w-11 h-11 rounded-xl bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-base font-semibold text-[var(--text-primary)] shrink-0">
                  {selectedFw.name[0]}
                </div>
              )}
              <div className="min-w-0">
                <div className="flex flex-wrap items-center gap-2">
                  <h2 className="text-lg font-semibold text-[var(--text-primary)]">
                    {selectedFw.name}
                  </h2>
                  <Badge
                    variant={CATEGORY_VARIANTS[selectedFw.category] || 'neutral'}
                    size="sm"
                    pill
                  >
                    {CATEGORY_LABELS[selectedFw.category] || selectedFw.category}
                  </Badge>
                </div>
                {selectedFw.description && (
                  <p className="mt-1 text-sm text-[var(--text-secondary)] leading-relaxed">
                    {selectedFw.description}
                  </p>
                )}
              </div>
            </div>
            {selectedFw.baseUrl && (
              <a
                href={selectedFw.baseUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-1.5 text-xs font-medium px-3 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:border-[var(--border-strong)] transition-colors duration-150 shrink-0"
              >
                <span>官方文档</span>
                <FiExternalLink className="w-3.5 h-3.5" />
              </a>
            )}
          </Card>

          {/* 框架内搜索框 */}
          <SearchBar
            onSearch={handleFwSearch}
            placeholder={`在 ${selectedFw.name} 中搜索文档链接…`}
          />

          {/* 框架内搜索结果 */}
          {fwSearchQuery ? (
            <div className="space-y-3.5">
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <h3 className="text-sm font-medium text-[var(--text-primary)]">
                    {selectedFw.name} 检索结果
                  </h3>
                  {fwSearching ? (
                    <Badge variant="slate" size="sm" dot>
                      搜索中…
                    </Badge>
                  ) : (
                    <Badge variant="neutral" size="sm">
                      {fwSearchResults.length} 条
                    </Badge>
                  )}
                </div>
                <button
                  type="button"
                  onClick={() => { setFwSearchQuery(''); setFwSearchResults([]) }}
                  className="text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] transition-colors cursor-pointer"
                >
                  清除搜索
                </button>
              </div>
              {fwSearchResults.length > 0 ? (
                <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
                  {fwSearchResults.map(result => (
                    <LinkCard key={result.link.id} result={result} />
                  ))}
                </div>
              ) : (
                !fwSearching && (
                  <Card
                    elevated
                    padding="md"
                    className="text-center text-sm text-[var(--text-muted)] border-dashed"
                  >
                    当前框架下暂无匹配结果
                  </Card>
                )
              )}
              <div>
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={expandToGlobalSearch}
                  className="text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] px-2"
                >
                  <span>扩大至全部框架与 Web 搜索</span>
                  <FiArrowRight className="w-3.5 h-3.5 ml-1" />
                </Button>
              </div>
            </div>
          ) : (
            /* 框架链接列表 */
            <div className="space-y-3">
              <div className="flex items-center gap-2">
                <h3 className="text-sm font-medium text-[var(--text-secondary)]">文档链接</h3>
                <Badge variant="neutral" size="sm">
                  {links.length}
                </Badge>
              </div>
              {links.length > 0 ? (
                <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
                  {links.map(link => (
                    <a
                      key={link.id}
                      href={link.anchor ? `${link.url}#${link.anchor}` : link.url}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="group block rounded-xl focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/25"
                    >
                      <Card hover padding="md" className="h-full flex flex-col">
                        <div className="flex items-start justify-between gap-2 mb-1">
                          <h4 className="font-medium text-sm text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors duration-150 line-clamp-1">
                            {link.title}
                          </h4>
                          <FiExternalLink className="w-3.5 h-3.5 text-[var(--text-muted)] shrink-0 mt-0.5 opacity-0 group-hover:opacity-100 transition-opacity duration-150" />
                        </div>
                        {link.description && (
                          <p className="text-[13px] leading-relaxed text-[var(--text-secondary)] line-clamp-2 mb-2">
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
                  ))}
                </div>
              ) : (
                <Card
                  elevated
                  padding="md"
                  className="text-center text-sm text-[var(--text-muted)] border-dashed"
                >
                  该框架暂无收录链接
                </Card>
              )}
            </div>
          )}
        </div>
      ) : (
        <section className="space-y-3.5">
          <div className="flex items-center gap-2">
            <h2 className="text-sm font-medium text-[var(--text-secondary)]">框架列表</h2>
            <Badge variant="neutral" size="sm">
              {frameworks.length}
            </Badge>
          </div>
          <FrameworkGrid frameworks={frameworks} onSelect={setSelectedFw} />
        </section>
      )}
    </div>
  )
}
