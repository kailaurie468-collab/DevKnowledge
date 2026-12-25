import { useState, useRef, useEffect, useCallback } from 'react'
import { motion, AnimatePresence } from 'motion/react'
import { FiCheck, FiChevronDown } from 'react-icons/fi'

interface Option {
  value: string
  label: string
  description?: string
}

interface CustomSelectProps {
  options: Option[]
  value: string
  onChange: (value: string) => void
  placeholder?: string
  disabled?: boolean
  className?: string
}

export function CustomSelect({
  options,
  value,
  onChange,
  placeholder = '请选择...',
  disabled = false,
  className = '',
}: CustomSelectProps) {
  const [isOpen, setIsOpen] = useState(false)
  const [highlightIndex, setHighlightIndex] = useState(-1)
  const containerRef = useRef<HTMLDivElement>(null)
  const listRef = useRef<HTMLDivElement>(null)

  const selectedOption = options.find((o) => o.value === value)

  useEffect(() => {
    const handleClickOutside = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setIsOpen(false)
      }
    }
    document.addEventListener('mousedown', handleClickOutside)
    return () => document.removeEventListener('mousedown', handleClickOutside)
  }, [])

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (disabled) return

      switch (e.key) {
        case 'Enter':
        case ' ':
          e.preventDefault()
          if (isOpen && highlightIndex >= 0) {
            onChange(options[highlightIndex].value)
            setIsOpen(false)
          } else {
            setIsOpen((prev) => !prev)
          }
          break
        case 'ArrowDown':
          e.preventDefault()
          if (!isOpen) {
            setIsOpen(true)
          } else {
            setHighlightIndex((prev) => Math.min(prev + 1, options.length - 1))
          }
          break
        case 'ArrowUp':
          e.preventDefault()
          setHighlightIndex((prev) => Math.max(prev - 1, 0))
          break
        case 'Escape':
          setIsOpen(false)
          break
      }
    },
    [disabled, isOpen, highlightIndex, options, onChange]
  )

  useEffect(() => {
    if (!isOpen || highlightIndex < 0 || !listRef.current) return
    const items = listRef.current.querySelectorAll('[data-option]')
    items[highlightIndex]?.scrollIntoView({ block: 'nearest' })
  }, [highlightIndex, isOpen])

  const handleSelect = (optionValue: string) => {
    onChange(optionValue)
    setIsOpen(false)
  }

  return (
    <div ref={containerRef} className={`relative ${className}`}>
      <button
        type="button"
        onClick={() => !disabled && setIsOpen((prev) => !prev)}
        onKeyDown={handleKeyDown}
        disabled={disabled}
        className={[
          'w-full flex items-center justify-between gap-2 px-3 py-2 rounded-lg text-sm text-left',
          'border transition-all duration-150 ease-[var(--ease-editorial)]',
          disabled
            ? 'bg-[var(--surface-subtle)] text-[var(--text-muted)] border-[var(--border-subtle)] cursor-not-allowed'
            : isOpen
              ? 'bg-[var(--surface-card)] border-[var(--accent-primary)] ring-2 ring-[var(--accent-primary)]/20 cursor-pointer'
              : 'bg-[var(--surface-card)] border-[var(--border-default)] hover:border-[var(--border-strong)] cursor-pointer',
        ].join(' ')}
      >
        <span
          className={`truncate ${
            selectedOption ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'
          }`}
        >
          {selectedOption ? selectedOption.label : placeholder}
        </span>
        <FiChevronDown
          className={`w-4 h-4 text-[var(--text-muted)] shrink-0 transition-transform duration-150 ${
            isOpen ? 'rotate-180' : ''
          }`}
        />
      </button>

      <AnimatePresence>
        {isOpen && (
          <motion.div
            initial={{ opacity: 0, y: -4 }}
            animate={{ opacity: 1, y: 0 }}
            exit={{ opacity: 0, y: -4 }}
            transition={{ duration: 0.14, ease: [0.22, 1, 0.36, 1] }}
            className="absolute z-50 w-full mt-1.5"
          >
            <div
              ref={listRef}
              className="bg-[var(--surface-elevated)] rounded-xl shadow-[var(--shadow-popover)] border border-[var(--border-default)] max-h-60 overflow-y-auto py-1"
            >
              {options.map((option, index) => {
                const isSelected = option.value === value
                const isHighlighted = index === highlightIndex
                return (
                  <div
                    key={option.value}
                    data-option
                    onClick={() => handleSelect(option.value)}
                    onMouseEnter={() => setHighlightIndex(index)}
                    className={[
                      'flex items-center gap-2 px-3 py-2 text-sm cursor-pointer transition-colors duration-100',
                      isHighlighted
                        ? 'bg-[var(--surface-subtle)] text-[var(--text-primary)]'
                        : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]',
                      isSelected ? 'font-medium text-[var(--accent-primary)]' : '',
                    ]
                      .filter(Boolean)
                      .join(' ')}
                  >
                    <span className="flex-1 truncate">{option.label}</span>
                    {isSelected && (
                      <FiCheck className="w-4 h-4 text-[var(--accent-primary)] shrink-0" />
                    )}
                  </div>
                )
              })}
            </div>
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  )
}
