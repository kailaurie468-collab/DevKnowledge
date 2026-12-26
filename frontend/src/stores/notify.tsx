import { createContext, useContext, useState, useCallback, useRef } from 'react'
import type { ReactNode } from 'react'
import { FiAlertCircle, FiAlertTriangle, FiCheckCircle, FiInfo } from 'react-icons/fi'

interface Notify {
  id: number
  type: 'error' | 'success' | 'info' | 'warning'
  message: string
}

interface NotifyContextValue {
  notify: (message: string, type?: Notify['type']) => void
}

const NotifyContext = createContext<NotifyContextValue>({ notify: () => {} })

export function useNotify() {
  return useContext(NotifyContext)
}

const TYPE_STYLES: Record<Notify['type'], string> = {
  error:
    'bg-[var(--surface-card)] border-[var(--accent-danger-border)] text-[var(--text-primary)]',
  success:
    'bg-[var(--surface-card)] border-[var(--accent-sage-border)] text-[var(--text-primary)]',
  warning:
    'bg-[var(--surface-card)] border-[var(--accent-amber-border)] text-[var(--text-primary)]',
  info: 'bg-[var(--surface-card)] border-[var(--border-default)] text-[var(--text-primary)]',
}

function NotifyIcon({ type }: { type: Notify['type'] }) {
  switch (type) {
    case 'error':
      return <FiAlertCircle className="w-4 h-4 text-[var(--accent-danger)] shrink-0 mt-0.5" />
    case 'success':
      return <FiCheckCircle className="w-4 h-4 text-[var(--accent-sage)] shrink-0 mt-0.5" />
    case 'warning':
      return <FiAlertTriangle className="w-4 h-4 text-[var(--accent-amber)] shrink-0 mt-0.5" />
    default:
      return <FiInfo className="w-4 h-4 text-[var(--accent-slate)] shrink-0 mt-0.5" />
  }
}

export function NotifyProvider({ children }: { children: ReactNode }) {
  const [notices, setNotices] = useState<Notify[]>([])
  const nextId = useRef(0)

  const notify = useCallback((message: string, type: Notify['type'] = 'error') => {
    const id = nextId.current++
    setNotices((prev) => [...prev, { id, type, message }])
    setTimeout(() => {
      setNotices((prev) => prev.filter((n) => n.id !== id))
    }, 4000)
  }, [])

  return (
    <NotifyContext.Provider value={{ notify }}>
      {children}
      {/* 温暖纸感轻通知栈：置于顶栏（56px）下方，避免遮挡右上角主题切换等操作按钮 */}
      <div
        className="fixed top-[68px] right-4 z-[240] space-y-2 max-w-sm w-[calc(100vw-2rem)] sm:w-auto"
        style={{ pointerEvents: 'none' }}
      >
        {notices.map((n) => (
          <div
            key={n.id}
            className={`flex items-start gap-2.5 px-4 py-3 rounded-xl border shadow-[var(--shadow-popover)] text-sm leading-snug animate-slide-in ${TYPE_STYLES[n.type]}`}
            style={{ pointerEvents: 'auto' }}
          >
            <NotifyIcon type={n.type} />
            <span className="min-w-0 break-words">{n.message}</span>
          </div>
        ))}
      </div>
    </NotifyContext.Provider>
  )
}
