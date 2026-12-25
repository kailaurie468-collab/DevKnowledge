import { FiMoon, FiSun } from 'react-icons/fi'
import { useThemeStore } from '@/stores/themeStore'

export interface ThemeToggleProps {
  /** 是否在图标旁显示当前主题文案（适用于侧栏底部） */
  showLabel?: boolean
  className?: string
}

/**
 * 克制温暖纸感主题切换按钮（浅色石纸 / 深色炭纸）
 */
export function ThemeToggle({ showLabel = false, className = '' }: ThemeToggleProps) {
  const { theme, toggleTheme } = useThemeStore()
  const isDark = theme === 'dark'

  return (
    <button
      type="button"
      onClick={toggleTheme}
      title={isDark ? '切换到浅色纸面模式' : '切换到深色炭纸模式'}
      aria-label={isDark ? '切换到浅色模式' : '切换到深色模式'}
      className={[
        'inline-flex items-center gap-2 rounded-lg text-[var(--text-secondary)]',
        'hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)]',
        'transition-colors duration-150 ease-[var(--ease-editorial)] cursor-pointer',
        'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-primary)]/30',
        showLabel ? 'px-2.5 py-1.5 text-xs font-medium w-full' : 'p-1.5 justify-center',
        className,
      ]
        .filter(Boolean)
        .join(' ')}
    >
      {isDark ? (
        <FiSun className="w-[17px] h-[17px] shrink-0" strokeWidth={1.75} />
      ) : (
        <FiMoon className="w-[17px] h-[17px] shrink-0" strokeWidth={1.75} />
      )}
      {showLabel && <span className="truncate">{isDark ? '切换浅色模式' : '切换深色模式'}</span>}
    </button>
  )
}
