# React Navigation 7 进阶路由架构指南

> 最后更新：2026 年 5 月 | 基于 React Navigation 7.x + TypeScript 5.8 + React Native 0.76

## 1. 嵌套导航拓扑与导航器选型

### 1.1 根栈、底部标签与全屏模态框标准分层

在中大型 React Native 应用中，单一扁平栈无法同时满足底部常驻页签切换、全屏沉浸式详情推入以及底部半屏弹窗需求。工业级标准导航拓扑采用三层嵌套结构：
1. 最外层根原生栈（Root Native Stack）：统筹管理“未登录认证流”、“已登录主业务容器（内嵌底部标签导航器）”、“隐藏底部栏的全屏二级详情页”以及“presentation 设为 modal 的全局全屏弹窗”。
2. 中间层底部标签导航器（Main Bottom Tabs）：仅挂载首页、知识库、探索与个人中心等一级平级入口，绝不将二级详情页塞进每个 Tab 各自维护的深层子栈（除非设计明确要求保留底部导航栏）。
3. 局部业务子栈或顶部分段页签：按需承载多步引导表单或分类筛选视图。

### 1.2 主流导航器特性与性能对比

不同导航器在底层视图驱动方式、手势流畅度与定制自由度上存在本质差异：

| 导航器包名 | 底层驱动引擎 | 转场帧率与返回手势 | 内存与视图回收特性 | 适用场景建议 |
| :--- | :--- | :--- | :--- | :--- |
| @react-navigation/native-stack | iOS UINavigationController 与 Android Fragment 原生容器 | 原生 60/120fps，完美贴合系统边缘侧滑返回 | 原生系统级冻结与生命周期管理，性能最优 | 95% 以上标准页面推入与模态栈首选 |
| @react-navigation/stack | 纯 JS + Animated / Gesture Handler 模拟栈 | 依赖 UI Worklet，复杂阴影下略逊于原生容器 | 所有栈内视图由 JS 侧自行裁剪管理 | 仅在需要深度定制非标卡片堆叠转场曲线时使用 |
| @react-navigation/bottom-tabs | 原生屏幕容器懒加载（默认 lazy 为 true） | 页签秒切，首次聚焦时按需挂载对应屏幕 | 已访问页签默认常驻内存以保留滚动位置 | 应用一级主导航入口 |
| @react-navigation/drawer | Reanimated + Gesture Handler 侧滑抽屉 | 边缘拖拽跟手，支持 overlay 与 slide 模式 | 抽屉内容随宿主容器保活 | 多工作区切换或企业级后台多级菜单 |

## 2. 全局 TypeScript 路由类型体系与嵌套传参

### 2.1 使用 NavigatorScreenParams 组合嵌套路由类型

当从根栈直接跳转到内嵌底部标签页中的某个具体子屏幕并传参时，必须使用 React Navigation 提供的 NavigatorScreenParams 工具类型建立父子参数映射，并通过扩展 ReactNavigation.RootParamList 全局接口消除业务组件每次手写 useNavigation 泛型的冗余样板：

```tsx
import React from 'react'
import { View, Text, Pressable, StyleSheet } from 'react-native'
import {
  NavigationContainer,
  NavigatorScreenParams,
  CompositeScreenProps,
  useNavigation,
} from '@react-navigation/native'
import {
  createNativeStackNavigator,
  NativeStackScreenProps,
} from '@react-navigation/native-stack'
import {
  createBottomTabNavigator,
  BottomTabScreenProps,
} from '@react-navigation/bottom-tabs'

// 1. 分层定义各导航器路由参数契约
export type MainTabParamList = {
  FeedTab: undefined
  KnowledgeTab: { initialTag?: string }
  ProfileTab: undefined
}

export type RootStackParamList = {
  SignIn: undefined
  MainTabs: NavigatorScreenParams<MainTabParamList>
  ArticleDetail: { articleId: string; sourceChannel: 'feed' | 'search' }
  QuickCaptureModal: { draftTitle?: string }
}

// 2. 注入全局默认路由类型，使全工程无参调用 useNavigation() 自动获得完整类型推导
declare global {
  namespace ReactNavigation {
    interface RootParamList extends RootStackParamList {}
  }
}

// 3. 组合嵌套屏幕 Props：既能切换同层 Tab，又能直接向父级根栈推入全屏详情页
export type KnowledgeTabProps = CompositeScreenProps<
  BottomTabScreenProps<MainTabParamList, 'KnowledgeTab'>,
  NativeStackScreenProps<RootStackParamList>
>

export function KnowledgeTabScreen({ route }: KnowledgeTabProps) {
  const navigation = useNavigation()
  const activeTag = route.params?.initialTag ?? '全部专题'

  return (
    <View style={styles.container}>
      <Text style={styles.title}>当前筛选标签：{activeTag}</Text>
      <Pressable
        style={styles.cardButton}
        onPress={() =>
          navigation.navigate('ArticleDetail', {
            articleId: 'doc-rn-nav-07',
            sourceChannel: 'feed',
          })
        }
      >
        <Text style={styles.buttonText}>阅读架构详情</Text>
      </Pressable>
    </View>
  )
}

const styles = StyleSheet.create({
  container: { flex: 1, padding: 20, justifyContent: 'center' },
  title: { fontSize: 18, fontWeight: '600', marginBottom: 16 },
  cardButton: { backgroundColor: '#1D4ED8', padding: 14, borderRadius: 10 },
  buttonText: { color: '#FFFFFF', textAlign: 'center', fontWeight: '600' },
})
```

## 3. 认证守卫流（Auth Flow）与安全返回栈切换

### 3.1 声明式条件渲染自动销毁未登录返回栈

处理登录与退出登录跳转时，官方推荐在 Stack.Navigator 内部根据全局鉴权布尔状态条件渲染不同的 Stack.Screen 分支。一旦用户状态由未登录翻转为已登录，React Navigation 会自动卸载整个 SignIn 返回栈并平滑挂载主界面；当用户点击退出登录使布尔值变为 false 时，所有受保护业务页立即彻底销毁，从根源上杜绝在 Android 上按物理返回键退回已退出账号页面的安全漏洞：

```tsx
import React from 'react'
import { View, Text } from 'react-native'
import { NavigationContainer } from '@react-navigation/native'
import { createNativeStackNavigator } from '@react-navigation/native-stack'
import { createBottomTabNavigator } from '@react-navigation/bottom-tabs'
import type { MainTabParamList, RootStackParamList } from './navigationTypes'

const RootStack = createNativeStackNavigator<RootStackParamList>()
const MainTab = createBottomTabNavigator<MainTabParamList>()

function PlaceholderScreen({ label }: { label: string }) {
  return (
    <View style={{ flex: 1, alignItems: 'center', justifyContent: 'center' }}>
      <Text>{label}</Text>
    </View>
  )
}

function MainTabNavigator() {
  return (
    <MainTab.Navigator screenOptions={{ headerShown: false, lazy: true }}>
      <MainTab.Screen name="FeedTab">
        {() => <PlaceholderScreen label="动态流" />}
      </MainTab.Screen>
      <MainTab.Screen name="KnowledgeTab">
        {() => <PlaceholderScreen label="知识库" />}
      </MainTab.Screen>
      <MainTab.Screen name="ProfileTab">
        {() => <PlaceholderScreen label="个人中心" />}
      </MainTab.Screen>
    </MainTab.Navigator>
  )
}

export function AuthGuardedRootNavigator({ isSignedIn }: { isSignedIn: boolean }) {
  return (
    <NavigationContainer>
      <RootStack.Navigator>
        {isSignedIn ? (
          <RootStack.Group>
            <RootStack.Screen
              name="MainTabs"
              component={MainTabNavigator}
              options={{ headerShown: false }}
            />
            <RootStack.Screen
              name="ArticleDetail"
              options={{ title: '文档详情' }}
            >
              {() => <PlaceholderScreen label="全屏详情内容" />}
            </RootStack.Screen>
            <RootStack.Screen
              name="QuickCaptureModal"
              options={{ presentation: 'modal', title: '快速速记' }}
            >
              {() => <PlaceholderScreen label="模态编辑框" />}
            </RootStack.Screen>
          </RootStack.Group>
        ) : (
          <RootStack.Screen
            name="SignIn"
            options={{ headerShown: false, animationTypeForReplace: 'pop' }}
          >
            {() => <PlaceholderScreen label="请登录账号" />}
          </RootStack.Screen>
        )}
      </RootStack.Navigator>
    </NavigationContainer>
  )
}
```

## 4. 深层链接（Deep Linking）与页面焦点生命周期

### 4.1 LinkingOptions 映射与 useFocusEffect 焦点订阅

与 Web 浏览器切页即卸载组件不同，原生栈推入新屏幕后，下层旧屏幕依然保持挂载状态（组件的 useEffect 清理函数不会触发！）。若需要在屏幕每次回到栈顶可见时刷新实时状态、离开可见态时立即暂停轮询或相机预览，必须使用 useFocusEffect 并配合 React.useCallback 稳定依赖引用：

```tsx
import React, { useCallback, useState } from 'react'
import { View, Text } from 'react-native'
import { LinkingOptions, useFocusEffect } from '@react-navigation/native'
import type { RootStackParamList } from './navigationTypes'

export const appLinkingConfig: LinkingOptions<RootStackParamList> = {
  prefixes: ['devknowledge://', 'https://app.devknowledge.example.com'],
  config: {
    screens: {
      MainTabs: {
        screens: {
          FeedTab: 'feed',
          KnowledgeTab: 'kb/:initialTag?',
          ProfileTab: 'me',
        },
      },
      ArticleDetail: {
        path: 'articles/:articleId',
        parse: {
          articleId: (raw: string) => decodeURIComponent(raw),
        },
      },
    },
  },
}

export function LiveSyncStatusBanner({ docId }: { docId: string }) {
  const [focusedCount, setFocusedCount] = useState(0)

  // 必须包裹 useCallback，否则每次组件重渲染都会导致焦点副作用反复解绑并重启
  useFocusEffect(
    useCallback(() => {
      setFocusedCount((prev) => prev + 1)
      const timerId = setInterval(() => {
        // 仅在当前屏幕处于栈顶可见焦点态时轮询协同状态
      }, 10_000)

      return () => {
        clearInterval(timerId)
      }
    }, [docId])
  )

  return (
    <View>
      <Text>文档 {docId} 已进入可见态次数：{focusedCount}</Text>
    </View>
  )
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁在路由参数中传递函数回调、类实例或完整大列表

路由参数需要支持深层链接 URL 还原、开发期热重载状态持久化与导航日志序列化。将闭包函数（如 onSaved 回调）、Date 实例或整条列表记录塞入 navigate 参数不仅会触发 Non-serializable values were found in the navigation state 告警，还会造成详情页持有过期数据快照与父页状态脱节。

```tsx
import type { NativeStackNavigationProp } from '@react-navigation/native-stack'
import type { RootStackParamList } from './navigationTypes'

type BadParamList = {
  // ❌ 反模式：传递巨大对象与不可序列化回调函数，破坏 Deep Link 兼容性并引发状态陈旧
  EditNoteBad: {
    fullNoteObject: { id: string; content: string; createdAt: Date }
    onSaveCallback: (updatedText: string) => void
  }
}

// ✅ 最佳实践：仅传递最小唯一标识符 articleId，进入目标页后通过 React Query 或 Zustand 按 ID 读取单一数据源
export function openArticleSafely(
  navigation: NativeStackNavigationProp<RootStackParamList>,
  articleId: string
) {
  navigation.navigate('ArticleDetail', {
    articleId,
    sourceChannel: 'search',
  })
}
```

### 5.2 导航工程化排障清单

- 使用 useFocusEffect 时若漏包 useCallback，会在每次 setState 渲染时无限重跑副作用造成严重卡顿或请求风暴。
- 登录态切换务必采用声明式条件渲染分支，严禁在登录按钮回调里手写 navigation.navigate('MainTabs')（会把登录页残留在栈底）或到处散落脆弱的命令式 navigation.reset。
- 必须在应用入口最顶层包裹 SafeAreaProvider 与 GestureHandlerRootView，确保异形屏刘海与底部横条安全区间距计算准确无误。
