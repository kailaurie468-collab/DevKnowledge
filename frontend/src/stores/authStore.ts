import { create } from 'zustand'
import type { User } from '@/types/api'
import { authApi } from '@/api/auth'

/** token 存储工具：根据「记住我」选择 localStorage 或 sessionStorage */
const tokenStore = {
  get(key: string): string | null {
    return localStorage.getItem(key) || sessionStorage.getItem(key)
  },
  set(key: string, value: string, remember: boolean) {
    if (remember) {
      localStorage.setItem(key, value)
      sessionStorage.removeItem(key)
    } else {
      sessionStorage.setItem(key, value)
      localStorage.removeItem(key)
    }
  },
  remove(key: string) {
    localStorage.removeItem(key)
    sessionStorage.removeItem(key)
  },
}

interface AuthState {
  user: User | null
  isAuthenticated: boolean
  isLoading: boolean
  login: (email: string, password: string, remember?: boolean) => Promise<void>
  register: (email: string, password: string, displayName?: string) => Promise<void>
  logout: () => void
  loadProfile: () => Promise<void>
}

/** 模块级单飞 Promise 与会话纪元，避免多处挂载并发重复请求 /api/user/profile 及登出竞态回写 */
let inFlightProfilePromise: Promise<void> | null = null
let authSessionVersion = 0

export const useAuthStore = create<AuthState>((set) => ({
  user: null,
  isAuthenticated: !!tokenStore.get('accessToken'),
  isLoading: false,

  login: async (email, password, remember = false) => {
    authSessionVersion += 1
    inFlightProfilePromise = null
    const res = await authApi.login({ email, password })
    tokenStore.set('accessToken', res.accessToken, remember)
    tokenStore.set('refreshToken', res.refreshToken, remember)
    set({ isAuthenticated: true })
    const user = await authApi.getProfile()
    set({ user })
  },

  register: async (email, password, displayName) => {
    authSessionVersion += 1
    inFlightProfilePromise = null
    const res = await authApi.register({ email, password, displayName })
    // 注册默认记住（和登录行为一致）
    tokenStore.set('accessToken', res.accessToken, true)
    tokenStore.set('refreshToken', res.refreshToken, true)
    set({ isAuthenticated: true })
    const user = await authApi.getProfile()
    set({ user })
  },

  logout: () => {
    authSessionVersion += 1
    inFlightProfilePromise = null
    tokenStore.remove('accessToken')
    tokenStore.remove('refreshToken')
    set({ user: null, isAuthenticated: false, isLoading: false })
  },

  loadProfile: () => {
    if (inFlightProfilePromise) {
      return inFlightProfilePromise
    }
    const version = authSessionVersion
    set({ isLoading: true })
    const request = (async () => {
      try {
        const user = await authApi.getProfile()
        if (version !== authSessionVersion) return
        set({ user, isAuthenticated: true })
      } catch {
        if (version !== authSessionVersion) return
        tokenStore.remove('accessToken')
        tokenStore.remove('refreshToken')
        set({ user: null, isAuthenticated: false })
      } finally {
        if (version === authSessionVersion) {
          inFlightProfilePromise = null
          set({ isLoading: false })
        }
      }
    })()
    inFlightProfilePromise = request
    return request
  },
}))

// 订阅底层 ApiClient 派发的会话过期事件，确保内存登录态与存储同步清理
if (typeof window !== 'undefined') {
  window.addEventListener('auth-session-expired', () => {
    authSessionVersion += 1
    inFlightProfilePromise = null
    tokenStore.remove('accessToken')
    tokenStore.remove('refreshToken')
    useAuthStore.setState({ user: null, isAuthenticated: false, isLoading: false })
  })
}
