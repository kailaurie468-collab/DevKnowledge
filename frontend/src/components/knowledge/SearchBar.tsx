import { useState, useEffect, useRef } from 'react'
import { FiSearch, FiX } from 'react-icons/fi'

interface SearchBarProps {
  onSearch: (query: string) => void
  placeholder?: string
  /** 外部同步关键词（例如从框架内搜索扩大至全局搜索） */
  externalValue?: string
  /** 是否响应 Cmd/Ctrl+K 快速聚焦（同页存在多个搜索框时仅主搜索框开启） */
  enableShortcut?: boolean
}

export function SearchBar({
  onSearch,
  placeholder = '搜索...',
  externalValue,
  enableShortcut = false,
}: SearchBarProps) {
  const [query, setQuery] = useState(externalValue ?? '')
  const inputRef = useRef<HTMLInputElement>(null)
  const timerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const isFirstRender = useRef(true)
  const skipNextDebounce = useRef(false)

  // 同步外部传入值，避免重复触发防抖搜索
  useEffect(() => {
    if (externalValue === undefined) return
    skipNextDebounce.current = true
    setQuery(externalValue)
  }, [externalValue])

  // Cmd/Ctrl+K 聚焦快捷键
  useEffect(() => {
    if (!enableShortcut) return
    const handleKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault()
        inputRef.current?.focus()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [enableShortcut])

  useEffect(() => {
    if (isFirstRender.current) {
      isFirstRender.current = false
      return
    }
    if (skipNextDebounce.current) {
      skipNextDebounce.current = false
      return
    }
    clearTimeout(timerRef.current)
    timerRef.current = setTimeout(() => {
      onSearch(query)
    }, 300)
    return () => clearTimeout(timerRef.current)
  }, [query, onSearch])

  const handleClear = () => {
    clearTimeout(timerRef.current)
    skipNextDebounce.current = true
    setQuery('')
    onSearch('')
    inputRef.current?.focus()
  }

  return (
    <div className="relative group">
      <span className="absolute left-3.5 top-1/2 -translate-y-1/2 text-[var(--text-muted)] group-focus-within:text-[var(--accent-primary)] transition-colors duration-150 pointer-events-none">
        <FiSearch className="w-4 h-4" />
      </span>
      <input
        ref={inputRef}
        type="text"
        value={query}
        onChange={e => setQuery(e.target.value)}
        onKeyDown={e => {
          if (e.key === 'Escape' && query) {
            e.preventDefault()
            handleClear()
          }
        }}
        placeholder={placeholder}
        className="w-full h-10 pl-10 pr-16 rounded-xl text-sm bg-[var(--surface-card)] border border-[var(--border-default)] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] shadow-[var(--shadow-card)] transition-[border-color,box-shadow] duration-150 ease-[var(--ease-editorial)] hover:border-[var(--border-strong)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20"
      />
      <div className="absolute right-2.5 top-1/2 -translate-y-1/2 flex items-center gap-1.5">
        {query ? (
          <button
            type="button"
            onClick={handleClear}
            aria-label="清空搜索"
            className="p-1 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
          >
            <FiX className="w-3.5 h-3.5" />
          </button>
        ) : (
          enableShortcut && (
            <kbd className="hidden sm:inline-flex items-center px-1.5 py-0.5 text-[11px] font-mono rounded-md border border-[var(--border-default)] bg-[var(--surface-subtle)] text-[var(--text-muted)] select-none pointer-events-none">
              ⌘K
            </kbd>
          )
        )}
      </div>
    </div>
  )
}
