# React Native TanStack Query v5 服务端状态与缓存同步指南

> 最后更新：2026 年 5 月 | 基于 @tanstack/react-query 5.x + React Native 0.76 + TypeScript 5.8

## 1. 服务端状态特征与缓存生命周期

### 1.1 staleTime 与 gcTime 的本质区别

服务端数据（Server State）是存储在远端数据库、客户端仅持有一份异步时间点快照的数据。手工在 useEffect 中组合 useState 拉取接口不可避免会出现竞态覆盖（先发出的慢请求晚返回覆盖新结果）、重复并发请求、无切前台自动保鲜与大量的 loading/error 样板代码。TanStack Query（即 React Query v5）基于 Stale-While-Revalidate（先展示内存缓存快照，后台静默核验更新）机制彻底接管服务端状态，其中最核心的两个时间参数必须严格区分：
- staleTime（保鲜期，默认 0ms）：决定缓存数据从“新鲜（fresh）”变为“陈旧（stale）”的时长。在保鲜期内多个组件挂载订阅同一个 queryKey 时，直接同步读取内存结果，零网络请求；一旦过期变为陈旧，仍先立即返回旧数据渲染界面，同时在后台静默发起更新请求。
- gcTime（垃圾回收期，v5 由旧版 cacheTime 正式更名，默认 5 分钟）：决定当某个 queryKey 的**所有观察组件全部卸载**（活跃订阅数为 0）后，该缓存条目继续保留在内存中等待下次秒开复用的存活时长；超时仍无组件重新挂载才会被彻底从内存回收清空。

### 1.2 手写 useEffect 请求与 TanStack Query v5 对比

| 能力维度 | 手写 useEffect + useState | TanStack Query v5（推荐标准） |
| :--- | :--- | :--- |
| 相同接口多组件并发去重 | 无（头部和侧栏同时挂载会发出双倍重复 HTTP 请求） | 自动按 queryKey 合并为单次网络飞行请求 |
| 参数快速切换防竞态污染 | 需手写 AbortController 或布尔 active 锁防旧响应倒灌 | 内置按新 queryKey 隔离缓存槽位并支持 signal 自动取消 |
| 切回前台与断网恢复自动刷新 | 需每个页面手写监听 AppState 与 NetInfo | 全局一次性绑定 focusManager 与 onlineManager 自动接管 |
| 离线乐观更新与失败回滚 | 极易算错中间态导致界面与后端数据永久劈叉 | 标准 onMutate 快照保存 + onError 精确回滚 + onSettled 对账 |

## 2. React Native 原生环境适配与 Query Key 工厂

### 2.1 绑定 AppState 到 focusManager 与 NetInfo 到 onlineManager

React Query 默认监听的是 Web 浏览器的 window focus 与 navigator.onLine 事件，在 React Native 原生宿主中这两个浏览器事件根本不存在！因此必须在应用初始化入口将 react-native 的 AppState 桥接到 focusManager，并将网络连通性状态桥接到 onlineManager；同时统一维护层次化的 Query Key 工厂对象，彻底消灭散落在各文件里的魔法字符串拼写失配：

```tsx
import { AppState, AppStateStatus, Platform } from 'react-native'
import NetInfo from '@react-native-community/netinfo'
import {
  QueryClient,
  focusManager,
  onlineManager,
} from '@tanstack/react-query'

// 1. 层次化 Query Key 工厂：支持按模块前缀一键批量失效，也能按明细参数精确命中单条缓存
export const kbQueryKeys = {
  all: ['knowledge-bases'] as const,
  lists: () => [...kbQueryKeys.all, 'list'] as const,
  list: (filters: { keyword: string; tag?: string }) =>
    [...kbQueryKeys.lists(), filters] as const,
  details: () => [...kbQueryKeys.all, 'detail'] as const,
  detail: (kbId: string) => [...kbQueryKeys.details(), kbId] as const,
}

// 2. 桥接移动端网络连通性监听器：断网期间暂停重试，网络恢复瞬间自动重放陈旧查询
export function configureReactNativeQueryBridge(): () => void {
  onlineManager.setEventListener((setOnline) => {
    return NetInfo.addEventListener((state) => {
      setOnline(Boolean(state.isConnected && state.isInternetReachable !== false))
    })
  })

  const subscription = AppState.addEventListener(
    'change',
    (status: AppStateStatus) => {
      if (Platform.OS !== 'web') {
        focusManager.setFocused(status === 'active')
      }
    }
  )

  return () => {
    subscription.remove()
  }
}

export const sharedQueryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 60 * 1000, // 1 分钟内切页复用缓存不重发请求
      gcTime: 10 * 60 * 1000, // 无订阅卸载后保留 10 分钟内存快照
      retry: 2,
      refetchOnReconnect: true,
    },
  },
})
```

## 3. 游标分页无限滚动列表 useInfiniteQuery

### 3.1 v5 必填 initialPageParam 与列表触底防重入加载

在 TanStack Query v5 中，useInfiniteQuery 强制要求显式传入强类型的 initialPageParam（取代了 v4 隐式 pageParam 为 undefined 的脆弱约定）。配合列表容器的 onEndReached 触底回调时，必须同时检查 hasNextPage && !isFetchingNextPage 双重守卫，杜绝手势连续抖动触发同一游标的并发重复拉取：

```tsx
import React, { useMemo } from 'react'
import { View, Text, FlatList, ActivityIndicator, RefreshControl, StyleSheet } from 'react-native'
import { useInfiniteQuery } from '@tanstack/react-query'
import { kbQueryKeys } from './queryClientSetup'

export interface DocPageItem {
  id: string
  title: string
  updatedAt: string
}

export interface CursorPageResponse {
  items: DocPageItem[]
  nextCursor: string | null
}

async function fetchKbDocsPage(params: {
  keyword: string
  cursor: string | null
  signal?: AbortSignal
}): Promise<CursorPageResponse> {
  const query = new URLSearchParams({ keyword: params.keyword })
  if (params.cursor) query.set('cursor', params.cursor)
  const response = await fetch(`https://api.devknowledge.example.com/v1/docs?${query.toString()}`, {
    signal: params.signal,
  })
  if (!response.ok) {
    throw new Error(`加载文档分页失败: HTTP ${response.status}`)
  }
  return response.json()
}

export function InfiniteKnowledgeDocList({ keyword }: { keyword: string }) {
  const {
    data,
    isPending,
    isError,
    error,
    refetch,
    isRefetching,
    hasNextPage,
    isFetchingNextPage,
    fetchNextPage,
  } = useInfiniteQuery({
    queryKey: kbQueryKeys.list({ keyword }),
    initialPageParam: null as string | null,
    queryFn: ({ pageParam, signal }) =>
      fetchKbDocsPage({ keyword, cursor: pageParam, signal }),
    getNextPageParam: (lastPage) => lastPage.nextCursor,
  })

  const flatItems = useMemo(
    () => data?.pages.flatMap((page) => page.items) ?? [],
    [data]
  )

  if (isPending) {
    return <ActivityIndicator style={styles.center} />
  }

  if (isError) {
    return <Text style={styles.errorText}>请求异常：{error.message}</Text>
  }

  return (
    <FlatList
      data={flatItems}
      keyExtractor={(item) => item.id}
      renderItem={({ item }) => (
        <View style={styles.row}>
          <Text style={styles.rowTitle}>{item.title}</Text>
          <Text style={styles.rowMeta}>{item.updatedAt}</Text>
        </View>
      )}
      refreshControl={
        <RefreshControl refreshing={isRefetching && !isFetchingNextPage} onRefresh={refetch} />
      }
      onEndReachedThreshold={0.4}
      onEndReached={() => {
        if (hasNextPage && !isFetchingNextPage) {
          fetchNextPage()
        }
      }}
      ListFooterComponent={
        isFetchingNextPage ? <ActivityIndicator style={styles.footerLoader} /> : null
      }
    />
  )
}

const styles = StyleSheet.create({
  center: { flex: 1, justifyContent: 'center' },
  errorText: { padding: 20, color: '#DC2626', textAlign: 'center' },
  row: { padding: 16, borderBottomWidth: 1, borderColor: '#F3F4F6', backgroundColor: '#FFFFFF' },
  rowTitle: { fontSize: 16, fontWeight: '600', color: '#111827' },
  rowMeta: { fontSize: 12, color: '#6B7280', marginTop: 4 },
  footerLoader: { paddingVertical: 16 },
})
```

## 4. 乐观更新（Optimistic Updates）与异常自动回滚

### 4.1 useMutation 三步事务闭环：取消在途查询、保存快照与终态对账

对于点赞、收藏或置顶开关等高频微交互，等待几百毫秒网络往返再翻转图标会让应用显得迟钝。标准的乐观更新必须在 useMutation 中严格落实四步时序：
1. onMutate 第一时间 await queryClient.cancelQueries 取消同一 queryKey 正在飞行的后台查询，防止在途旧查询晚一步落地把乐观写入覆盖回去；
2. 读取并保存修改前的旧缓存快照 previousDetail；
3. 调用 queryClient.setQueryData 立即乐观修改缓存驱动 UI 秒级翻转；
4. 在 onError 中读取 context.previousDetail 精确回滚，并在 onSettled（无论成功失败）调用 invalidateQueries 与服务端真实状态完成最终一致性对账：

```tsx
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { kbQueryKeys } from './queryClientSetup'

export interface KbDetailDto {
  id: string
  name: string
  isStarred: boolean
  starCount: number
}

export function useToggleStarKbMutation(
  kbId: string,
  patchStarApi: (id: string, targetStarred: boolean) => Promise<KbDetailDto>
) {
  const queryClient = useQueryClient()
  const detailKey = kbQueryKeys.detail(kbId)

  return useMutation({
    mutationFn: (targetStarred: boolean) => patchStarApi(kbId, targetStarred),
    onMutate: async (targetStarred: boolean) => {
      await queryClient.cancelQueries({ queryKey: detailKey })
      const previousDetail = queryClient.getQueryData<KbDetailDto>(detailKey)

      if (previousDetail) {
        queryClient.setQueryData<KbDetailDto>(detailKey, {
          ...previousDetail,
          isStarred: targetStarred,
          starCount: Math.max(0, previousDetail.starCount + (targetStarred ? 1 : -1)),
        })
      }
      return { previousDetail }
    },
    onError: (_err, _targetStarred, context) => {
      if (context?.previousDetail) {
        queryClient.setQueryData<KbDetailDto>(detailKey, context.previousDetail)
      }
    },
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: detailKey })
    },
  })
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁把 useQuery 结果二次拷贝进 Zustand 或在 queryKey 中漏写依赖参数

最常见的新手反模式是：用 useQuery 拉回数据后，又写一个 useEffect 把 data 同步塞进本地 useState 或全局 Zustand Store——这等于凭空制造了双份互相脱节的数据源（Single Source of Truth 彻底破产，后台静默保鲜更新后副本停留旧值）。另一类严重 Bug 是 queryFn 内部读取了 keyword 或 filterTag 变量发起请求，却忘记把这两个参数放进 queryKey 数组中，导致切换筛选标签时 React Query 误以为查询条件没变而一直返回旧标签缓存。

### 5.2 TanStack Query v5 迁移与核查清单

- v5 重大变更对齐：加载初始无缓存数据状态在 v5 中统一使用 isPending（旧版 isLoading 现特指 isPending && isFetching）；useQuery 的单对象参数签名已移除 onSuccess / onError 回调（避免多订阅组件挂载时重复触发弹窗副作用），提示反馈应统一收敛到用户主动触发的 useMutation 回调中。
- 透传 AbortSignal：queryFn 参数中解构取出 signal 并传给底层 fetch({ signal })，可在用户未等加载完成就快速退出页面或连续改搜新词时及时中断废弃网络连接节省移动端流量。
- 认证退出清理：用户点击退出登录切换账号时，务必同步调用 queryClient.clear() 彻底清空内存中的前任账号私有查询缓存，防止新账号登录后瞬间闪现上一位用户的敏感数据。
