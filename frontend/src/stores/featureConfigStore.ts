import { create } from 'zustand'
import { getPublicFeatures, type PublicFeatureFlags } from '@/api/runtimeConfig'

interface FeatureConfigState {
  supportChatEnabled: boolean
  inboxEnabled: boolean
  luckyWheelEnabled: boolean
  luckyWheelOnlyNewUsers: boolean
  loaded: boolean
  loading: boolean
  fetchFeatures: (force?: boolean) => Promise<void>
  applyFeatures: (flags: Partial<PublicFeatureFlags>) => void
}

/** 模块级单飞 Promise，防止 Layout / Header / HomePage 并发挂载重复请求 /api/config/features */
let inFlightFeaturesPromise: Promise<void> | null = null

export const useFeatureConfigStore = create<FeatureConfigState>((set, get) => ({
  supportChatEnabled: true,
  inboxEnabled: true,
  luckyWheelEnabled: true,
  luckyWheelOnlyNewUsers: false,
  loaded: false,
  loading: false,

  fetchFeatures: (force = false) => {
    if (!force && get().loaded) {
      return Promise.resolve()
    }
    if (inFlightFeaturesPromise) {
      return inFlightFeaturesPromise
    }

    set({ loading: true })
    const request = (async () => {
      try {
        const flags = await getPublicFeatures()
        set({
          supportChatEnabled: Boolean(flags.supportChatEnabled),
          inboxEnabled: Boolean(flags.inboxEnabled),
          luckyWheelEnabled: Boolean(flags.luckyWheelEnabled),
          luckyWheelOnlyNewUsers: Boolean(flags.luckyWheelOnlyNewUsers),
          loaded: true,
        })
      } catch {
        // 拉取失败时静默保留默认可用状态，避免阻塞页面渲染
      } finally {
        inFlightFeaturesPromise = null
        set({ loading: false })
      }
    })()

    inFlightFeaturesPromise = request
    return request
  },

  applyFeatures: (flags) => {
    set((state) => ({
      supportChatEnabled:
        flags.supportChatEnabled !== undefined ? flags.supportChatEnabled : state.supportChatEnabled,
      inboxEnabled: flags.inboxEnabled !== undefined ? flags.inboxEnabled : state.inboxEnabled,
      luckyWheelEnabled:
        flags.luckyWheelEnabled !== undefined ? flags.luckyWheelEnabled : state.luckyWheelEnabled,
      luckyWheelOnlyNewUsers:
        flags.luckyWheelOnlyNewUsers !== undefined
          ? flags.luckyWheelOnlyNewUsers
          : state.luckyWheelOnlyNewUsers,
      loaded: true,
    }))
  },
}))

/** 测试辅助：清理模块级单飞状态并恢复默认开关 */
export function resetFeatureConfigStoreForTest(): void {
  inFlightFeaturesPromise = null
  useFeatureConfigStore.setState({
    supportChatEnabled: true,
    inboxEnabled: true,
    luckyWheelEnabled: true,
    luckyWheelOnlyNewUsers: false,
    loaded: false,
    loading: false,
  })
}
