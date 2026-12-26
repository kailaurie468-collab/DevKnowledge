# React Native Zustand 状态管理进阶与持久化架构

> 最后更新：2026 年 5 月 | 基于 Zustand 5.x + react-native-mmkv 3.x + TypeScript 5.8

## 1. Zustand 核心设计哲学与选型边界

### 1.1 外部订阅式 Store 与客户端状态边界

Zustand 基于 React 18/19 原生的 useSyncExternalStore 构建，将状态托管在 React 组件树外部的轻量闭包中。与传统 React Context 任何字段变更都会迫使 Provider 下所有消费组件无差别重渲染不同，Zustand 天然支持原子级 Selector 选择器订阅，且彻底免去了在根组件层层嵌套十余个 Context Provider（Provider Hell）的工程负担。

在现代 React Native 架构中，必须严格划清状态职责边界：
- 客户端全局 UI 与会话状态（交由 Zustand 管理）：当前登录令牌摘要、主题深浅色偏好、全局离线草稿队列、多步向导跨页表单输入、音频悬浮播放器控制态。
- 服务端远程异步缓存状态（交由 TanStack React Query 管理）：知识库列表分页、文章详情缓存、后台自动失效刷新与乐观更新，绝不应手工抄写进 Zustand。

### 1.2 React Native 客户端状态方案对比

| 评估维度 | React Context + useReducer | Zustand 5（主推方案） | Jotai（原子化方案） |
| :--- | :--- | :--- | :--- |
| 根部 Provider 依赖 | 强依赖，多领域拆分易产生深层嵌套树 | 零 Provider，组件与纯 TS 服务层均可直接读写 | 可选 Provider，适合局部子树作用域隔离 |
| 细粒度重渲染控制 | 差，同一 Context 内任一字段改动触发全员重绘 | 极佳，按 Selector 返回引用严格比对按需更新 | 极佳，按细粒度 Atom 依赖图精确重算 |
| React 组件外读写能力 | 不支持，无法在原生网络拦截器中直接读取 | 原生支持 getState() 与 setState() 同步调用 | 需额外持有显式 createStore 实例引用 |
| 同步持久化中间件生态 | 无内置，需手写 useEffect 异步读写防闪烁 | 内置 persist 中间件，无缝对接 MMKV 同步水合 | 提供 atomWithStorage，跨多原子批量迁移稍繁琐 |

## 2. Slice 模块化拆分与 TypeScript 类型合并

### 2.1 使用 StateCreator 拆分领域 Slice 并聚合单一 Store

当业务扩张后，不应将上百个字段塞进同一个巨型文件，也不应过度碎片化创建几十个无法互相协同更新的小 Store。官方推荐采用 Slice 模式：每个业务子域用 StateCreator<AppStore, [], [], SubSlice> 独立维护状态与 Action，最终在统一入口合并为一个强类型 Store，从而支持“退出登录 Action 一键原子清空会话与个人偏好草稿”的跨领域协同：

```tsx
import { create, StateCreator } from 'zustand'

export interface SessionSlice {
  accessToken: string | null
  currentUserId: string | null
  setSession: (token: string, userId: string) => void
  clearSession: () => void
}

export interface ReaderPreferenceSlice {
  themeMode: 'light' | 'dark' | 'system'
  fontScale: number
  recentKbIds: string[]
  setThemeMode: (mode: 'light' | 'dark' | 'system') => void
  setFontScale: (scale: number) => void
  recordVisitedKb: (kbId: string) => void
}

export type AppBoundStore = SessionSlice & ReaderPreferenceSlice

const createSessionSlice: StateCreator<
  AppBoundStore,
  [],
  [],
  SessionSlice
> = (set) => ({
  accessToken: null,
  currentUserId: null,
  setSession: (token, userId) =>
    set({ accessToken: token, currentUserId: userId }),
  // 跨 Slice 协同清理：退出登录时同时清空最近访问的私有知识库记录
  clearSession: () =>
    set({ accessToken: null, currentUserId: null, recentKbIds: [] }),
})

const createReaderPreferenceSlice: StateCreator<
  AppBoundStore,
  [],
  [],
  ReaderPreferenceSlice
> = (set) => ({
  themeMode: 'system',
  fontScale: 1.0,
  recentKbIds: [],
  setThemeMode: (mode) => set({ themeMode: mode }),
  setFontScale: (scale) =>
    set({ fontScale: Math.min(1.5, Math.max(0.85, scale)) }),
  recordVisitedKb: (kbId) =>
    set((state) => {
      const deduplicated = state.recentKbIds.filter((id) => id !== kbId)
      return { recentKbIds: [kbId, ...deduplicated].slice(0, 10) }
    }),
})

export const useAppStore = create<AppBoundStore>()((...args) => ({
  ...createSessionSlice(...args),
  ...createReaderPreferenceSlice(...args),
}))
```

## 3. 细粒度重渲染优化与 useShallow 防死循环

### 3.1 原子标量订阅、useShallow 浅比较与组件外同步读取

在 Zustand 5 中（底层严格对齐 useSyncExternalStore），如果 Selector 每次都返回一个新构造的对象字面量（如 state => ({ mode: state.themeMode, scale: state.fontScale })），由于两次调用返回对象的引用地址不同（Object.is 为 false），在 Zustand 5 下会直接触发 Maximum update depth exceeded 无限重渲染崩溃！多字段聚合选择必须包裹 zustand/react/shallow 导出的 useShallow：

```tsx
import React from 'react'
import { View, Text, Pressable, StyleSheet } from 'react-native'
import { useShallow } from 'zustand/react/shallow'
import { useAppStore } from './appStore'

// 在非 React 的网络请求模块中直接通过 getState() 零延迟同步读取最新令牌
export function buildAuthorizedHeaders(): Record<string, string> {
  const token = useAppStore.getState().accessToken
  return token
    ? { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }
    : { 'Content-Type': 'application/json' }
}

export function ReaderToolbar() {
  // 1. 单标量字段优先采用独立原子 Selector，性能开销最低
  const isLoggedIn = useAppStore((state) => Boolean(state.accessToken))

  // 2. 多字段返回新对象或新数组时，必须使用 useShallow 执行一级属性浅比较
  const { themeMode, fontScale, setThemeMode, setFontScale } = useAppStore(
    useShallow((state) => ({
      themeMode: state.themeMode,
      fontScale: state.fontScale,
      setThemeMode: state.setThemeMode,
      setFontScale: state.setFontScale,
    }))
  )

  return (
    <View style={styles.bar}>
      <Text style={styles.meta}>
        模式：{themeMode} | 字号倍率：{fontScale.toFixed(2)} | 登录态：{isLoggedIn ? '在线' : '访客'}
      </Text>
      <View style={styles.actions}>
        <Pressable
          style={styles.btn}
          onPress={() => setThemeMode(themeMode === 'dark' ? 'light' : 'dark')}
        >
          <Text>切换主题</Text>
        </Pressable>
        <Pressable
          style={styles.btn}
          onPress={() => setFontScale(fontScale + 0.1)}
        >
          <Text>放大字号</Text>
        </Pressable>
      </View>
    </View>
  )
}

const styles = StyleSheet.create({
  bar: { padding: 12, borderBottomWidth: 1, borderColor: '#E5E7EB', gap: 8 },
  meta: { fontSize: 13, color: '#374151' },
  actions: { flexDirection: 'row', gap: 12 },
  btn: { paddingHorizontal: 12, paddingVertical: 6, backgroundColor: '#F3F4F6', borderRadius: 6 },
})
```

## 4. MMKV 高速同步持久化与字段白名单迁移

### 4.1 桥接 react-native-mmkv 与 partialize 白名单裁剪

传统 AsyncStorage 基于异步跨桥 JSON 读写，应用冷启动首屏会经历一段未水合（unhydrated）的默认状态闪烁。改用基于 C++ JSI 内存映射的 react-native-mmkv 配合 Zustand persist 中间件，可在毫秒级同步完成首屏状态恢复；同时必须配置 partialize 显式挑选允许落盘的白名单字段（绝不把瞬态加载弹窗标志或敏感明文凭据无脑写入非加密普通存储实例），并配置 version 与 migrate 保障老版本数据结构平滑升级：

```tsx
import { create } from 'zustand'
import { persist, createJSONStorage, StateStorage } from 'zustand/middleware'
import { MMKV } from 'react-native-mmkv'

const preferenceMmkv = new MMKV({ id: 'devknowledge-reader-prefs' })

const mmkvStateStorage: StateStorage = {
  getItem: (name: string): string | null => {
    const value = preferenceMmkv.getString(name)
    return value ?? null
  },
  setItem: (name: string, value: string): void => {
    preferenceMmkv.set(name, value)
  },
  removeItem: (name: string): void => {
    preferenceMmkv.delete(name)
  },
}

interface PersistedDraftStore {
  draftMarkdown: string
  autoSaveEnabled: boolean
  isUploadingTransient: boolean
  updateDraft: (content: string) => void
  setUploading: (uploading: boolean) => void
}

export const useDraftStore = create<PersistedDraftStore>()(
  persist(
    (set) => ({
      draftMarkdown: '',
      autoSaveEnabled: true,
      isUploadingTransient: false,
      updateDraft: (content) => set({ draftMarkdown: content }),
      setUploading: (uploading) => set({ isUploadingTransient: uploading }),
    }),
    {
      name: 'dk-editor-draft-storage',
      version: 2,
      storage: createJSONStorage(() => mmkvStateStorage),
      // 仅持久化用户草稿正文与自动保存开关，显式排除瞬态上传中标志位
      partialize: (state) => ({
        draftMarkdown: state.draftMarkdown,
        autoSaveEnabled: state.autoSaveEnabled,
      }),
      migrate: (persistedState, oldVersion) => {
        const prev = (persistedState ?? {}) as Record<string, unknown>
        if (oldVersion < 2) {
          return {
            draftMarkdown: typeof prev.draftText === 'string' ? prev.draftText : '',
            autoSaveEnabled: true,
          }
        }
        return prev as unknown as PersistedDraftStore
      },
    }
  )
)
```

## 5. 最佳实践与常见反模式

### 5.1 严禁无参全量订阅 Store 或原地变异嵌套数组

在组件中直接调用无参 useAppStore() 等同于订阅整个 Store 的每一个字段——哪怕用户在设置页改了字号，毫不相关的底部徽标组件也会跟着重渲染。此外，Zustand 依赖不可变引用变更（Immutability）检测状态差异，原地调用 state.items.push(...) 再返回原数组会导致界面完全不刷新。

```tsx
import React from 'react'
import { Text } from 'react-native'
import { useAppStore } from './appStore'

// ❌ 反模式 1：无 Selector 全量解构整个 Store，任何无关字段变化都会拖累当前组件重绘
export function BadBadgeCounter() {
  const entireStore = useAppStore()
  return <Text>{entireStore.recentKbIds.length}</Text>
}

// ✅ 最佳实践：Selector 直接投影出原始 number 标量，只有长度数值真正变化时才重绘
export function GoodBadgeCounter() {
  const visitedCount = useAppStore((state) => state.recentKbIds.length)
  return <Text>{visitedCount}</Text>
}
```

### 5.2 Zustand 架构与测试自检清单

- 单元测试隔离重置：多个 Jest 用例共享模块级 Store 时会相互污染状态；应在测试辅助初始化文件中捕获初始快照 initialState，并在每个测试的 beforeEach 中调用 useAppStore.setState(initialState, true) 彻底还原。
- 敏感令牌加密分级：高敏 AccessToken / RefreshToken 不应混存于明文偏好 MMKV 实例，应存入开启系统级密钥链保护的独立加密存储容器或 Keychain / Keystore 模块。
- Action 函数引用天然稳定：Zustand Store 初始化时定义的 Action 函数引用终身不变，只需通过 useAppStore(s => s.recordVisitedKb) 单独取出即可安全作为 useEffect 或 React.memo 子组件的稳定属性传递。
