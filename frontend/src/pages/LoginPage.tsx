import { useState, type FormEvent } from 'react'
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import { FiArrowLeft, FiEye, FiEyeOff } from 'react-icons/fi'
import { useAuthStore } from '@/stores/authStore'
import { useNotify } from '@/stores/notify'
import { ThemeToggle } from '@/components/effects/ThemeToggle'
import { Button } from '@/components/ui/Button'

/** 解析并校验登录成功后的站内回跳路径，阻断外部协议与 // 开放重定向 */
export function resolvePostLoginRedirect(
  stateFrom: unknown,
  redirectParam: string | null
): string {
  let candidate = ''
  if (typeof stateFrom === 'string') {
    candidate = stateFrom.trim()
  } else if (stateFrom && typeof stateFrom === 'object') {
    const loc = stateFrom as { pathname?: unknown; search?: unknown; hash?: unknown }
    if (typeof loc.pathname === 'string') {
      const search = typeof loc.search === 'string' ? loc.search : ''
      const hash = typeof loc.hash === 'string' ? loc.hash : ''
      candidate = `${loc.pathname}${search}${hash}`.trim()
    }
  }
  if (!candidate && typeof redirectParam === 'string') {
    candidate = redirectParam.trim()
  }
  if (
    candidate.startsWith('/') &&
    !candidate.startsWith('//') &&
    !candidate.startsWith('/\\') &&
    !candidate.startsWith('/login')
  ) {
    return candidate
  }
  return '/workspace'
}

export function LoginPage() {
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [displayName, setDisplayName] = useState('')
  const [remember, setRemember] = useState(false)
  const [isRegister, setIsRegister] = useState(false)
  const [showPassword, setShowPassword] = useState(false)
  const [loading, setLoading] = useState(false)
  const navigate = useNavigate()
  const location = useLocation()
  const [searchParams] = useSearchParams()
  const login = useAuthStore((s) => s.login)
  const register = useAuthStore((s) => s.register)
  const { notify } = useNotify()

  const redirectTarget = resolvePostLoginRedirect(
    (location.state as { from?: unknown } | null)?.from,
    searchParams.get('redirect')
  )

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault()
    setLoading(true)
    try {
      if (isRegister) {
        await register(email, password, displayName || undefined)
        try {
          sessionStorage.setItem('devknowledge.lucky_wheel.just_registered', '1')
        } catch {
          // 隐私模式禁用 sessionStorage 时静默跳过新注册转盘标记
        }
      } else {
        await login(email, password, remember)
      }
      navigate(redirectTarget, { replace: true })
    } catch (err) {
      notify(err instanceof Error ? err.message : '发生错误', 'error')
    } finally {
      setLoading(false)
    }
  }

  const inputClass =
    'w-full px-3.5 py-2.5 rounded-lg text-sm bg-[var(--surface-canvas)] text-[var(--text-primary)] ' +
    'placeholder:text-[var(--text-muted)] border border-[var(--border-default)] ' +
    'focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/20 ' +
    'transition-colors duration-150'

  return (
    <div className="min-h-screen flex flex-col bg-[var(--surface-canvas)] text-[var(--text-primary)] transition-colors duration-150">
      {/* 顶栏轻导航（预留右侧安全留白，避免通知 Toast 遮挡主题切换按钮） */}
      <div className="flex items-center justify-between px-5 sm:px-8 h-14 shrink-0">
        <div className="flex items-center gap-3">
          <Link
            to="/"
            className="inline-flex items-center gap-1.5 text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] transition-colors"
          >
            <FiArrowLeft className="w-4 h-4" />
            <span>返回展示页</span>
          </Link>
        </div>
        <div className="pr-1">
          <ThemeToggle />
        </div>
      </div>

      {/* 居中温暖纸感卡片 */}
      <div className="flex-1 flex items-center justify-center px-4 pb-12">
        <div className="w-full max-w-[392px] p-8 rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-card)] animate-editorial-in">
          {/* 品牌与标题 */}
          <div className="text-center mb-7">
            <div className="w-10 h-10 mx-auto mb-3.5 rounded-xl bg-[var(--accent-primary)] text-[var(--text-inverse)] inline-flex items-center justify-center shadow-[var(--shadow-card)]">
              <svg
                className="w-5 h-5"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth={2}
                aria-hidden="true"
              >
                <path
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  d="M4 6.5C4 5.67 4.67 5 5.5 5H11c1.66 0 3 1.34 3 3v11c-.9-.6-2-1-3.2-1H5.5A1.5 1.5 0 014 16.5v-10z"
                />
                <path
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  d="M20 6.5c0-.83-.67-1.5-1.5-1.5H14c-1.66 0-3 1.34-3 3v11c.9-.6 2-1 3.2-1h4.3c.83 0 1.5-.67 1.5-1.5v-10z"
                />
              </svg>
            </div>
            <h1 className="font-editorial text-[26px] font-medium tracking-[-0.025em] text-[var(--text-primary)]">
              DevKnowledge
            </h1>
            <p className="mt-1.5 text-sm text-[var(--text-secondary)]">
              {isRegister ? '创建你的个人 AI 知识工作台账号' : '登录以继续你的知识与代码工作流'}
            </p>
          </div>

          <form onSubmit={handleSubmit} className="space-y-4">
            {isRegister && (
              <div>
                <label
                  htmlFor="login-name"
                  className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5"
                >
                  昵称（选填）
                </label>
                <input
                  id="login-name"
                  type="text"
                  value={displayName}
                  onChange={(e) => setDisplayName(e.target.value)}
                  placeholder="例如：Alex"
                  className={inputClass}
                />
              </div>
            )}

            <div>
              <label
                htmlFor="login-email"
                className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5"
              >
                邮箱
              </label>
              <input
                id="login-email"
                type="email"
                required
                autoComplete="email"
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                placeholder="name@example.com"
                className={inputClass}
              />
            </div>

            <div>
              <label
                htmlFor="login-password"
                className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5"
              >
                密码
              </label>
              <div className="relative">
                <input
                  id="login-password"
                  type={showPassword ? 'text' : 'password'}
                  required
                  autoComplete={isRegister ? 'new-password' : 'current-password'}
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  placeholder="请输入密码"
                  className={`${inputClass} pr-10`}
                />
                <button
                  type="button"
                  onClick={() => setShowPassword((prev) => !prev)}
                  aria-label={showPassword ? '隐藏密码' : '显示密码'}
                  className="absolute right-2.5 top-1/2 -translate-y-1/2 p-1 rounded text-[var(--text-muted)] hover:text-[var(--text-primary)] transition-colors cursor-pointer"
                >
                  {showPassword ? <FiEyeOff className="w-4 h-4" /> : <FiEye className="w-4 h-4" />}
                </button>
              </div>
            </div>

            {!isRegister && (
              <label className="flex items-center gap-2 text-xs text-[var(--text-secondary)] cursor-pointer select-none pt-0.5">
                <input
                  type="checkbox"
                  checked={remember}
                  onChange={(e) => setRemember(e.target.checked)}
                  className="w-4 h-4 rounded border-[var(--border-default)] accent-[var(--accent-primary)] cursor-pointer"
                />
                <span>在此设备上保持登录状态</span>
              </label>
            )}

            <div className="pt-1">
              <Button type="submit" variant="primary" size="lg" fullWidth loading={loading}>
                {loading ? '处理中…' : isRegister ? '创建账号' : '登录'}
              </Button>
            </div>
          </form>

          <p className="text-xs text-center mt-6 text-[var(--text-secondary)]">
            {isRegister ? '已有账号？' : '还没有账号？'}{' '}
            <button
              type="button"
              onClick={() => setIsRegister((prev) => !prev)}
              className="font-medium text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] hover:underline cursor-pointer"
            >
              {isRegister ? '立即登录' : '免费注册'}
            </button>
          </p>
        </div>
      </div>
    </div>
  )
}
