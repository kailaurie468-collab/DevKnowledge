# React Native Reanimated 3 与手势交互动画实战指南

> 最后更新：2026 年 5 月 | 基于 react-native-reanimated 3.16+ + react-native-gesture-handler 2.20+

## 1. UI 线程 Worklet 架构与零线程阻塞原理

### 1.1 Worklet 独立运行时与 SharedValue 共享变量

在复杂跟手拖拽、折叠吸顶导航栏与卡片侧滑归档场景中，若每一帧手势坐标都要先传回 JS 主线程计算样式再下发 UI 线程，一旦 JS 线程恰好在处理列表分页渲染或网络 JSON 解析，手势动画就会立刻掉帧卡顿。Reanimated 3 通过在 UI 线程开辟一个专用的轻量级 JavaScript 虚拟机（UI Runtime）彻底化解该矛盾：
- Worklet 函数：函数体首行带有 'worklet' 指令（或传给 useAnimatedStyle、useAnimatedScrollHandler、Gesture 回调由 Babel 插件自动标记转换）的特殊闭包，可直接在 UI 线程每帧以 60/120fps 同步执行，完全不受业务 JS 线程繁忙阻塞影响。
- SharedValue（共享值）：通过 useSharedValue 创建的跨线程响应式数据单元，支持 UI 线程读写驱动样式更新，也支持业务 JS 线程赋值触发物理弹簧或时序曲线过渡。

### 1.2 React Native 四类动画方案选型对比

| 动画方案 | 帧计算所在线程 | 可驱动的样式属性范围 | 手势跟手与实时打断衔接 | 推荐适用场景 |
| :--- | :--- | :--- | :--- | :--- |
| 内置 Animated（useNativeDriver: false） | 业务 JS 线程 | 包含 width、height 等布局属性 | 差，JS 线程稍忙即明显卡顿 | 历史遗留代码维护，新功能不推荐 |
| 内置 Animated（useNativeDriver: true） | 原生 UI 线程 | 仅限 transform 与 opacity 非布局属性 | 中等，复杂多手势联动表达力受限 | 极简淡入淡出或旋转加载图标 |
| Reanimated 3 Worklet（推荐） | 原生 UI 线程 Worklet VM | 支持全部变换、颜色插值与动态宽高布局属性 | 极佳，物理速度无缝继承与零延迟跟手 | 折叠头部、侧滑手势交互、复杂共享微交互首选 |
| Reanimated Layout Animations | 原生布局层自动过渡 | 组件挂载（Entering）、卸载（Exiting）与重排位移 | 自动接管增删过渡，零手写插值样板 | 待办列表增删、通知横幅弹入弹出 |

## 2. 滚动联动折叠头部：useAnimatedScrollHandler 与 interpolate

### 2.1 在 UI 线程完成滚动偏移插值与边界钳制

构建随列表向上滚动平滑收起并渐隐的顶部封面栏时，必须使用 Animated.ScrollView（或 Animated.FlatList）配合 useAnimatedScrollHandler 在 UI 线程直接写入 scrollY.value，并在 useAnimatedStyle 中借助 interpolate 与 Extrapolation.CLAMP 严格钳制上下界，防止下拉回弹时标题过度放大失真：

```tsx
import React from 'react'
import { View, Text, StyleSheet } from 'react-native'
import Animated, {
  Extrapolation,
  interpolate,
  useAnimatedScrollHandler,
  useAnimatedStyle,
  useSharedValue,
} from 'react-native-reanimated'

const HEADER_MAX_HEIGHT = 180
const HEADER_MIN_HEIGHT = 64
const SCROLL_DISTANCE = HEADER_MAX_HEIGHT - HEADER_MIN_HEIGHT

export function CollapsibleDocScreen({ paragraphs }: { paragraphs: string[] }) {
  const scrollY = useSharedValue(0)

  const onScroll = useAnimatedScrollHandler({
    onScroll: (event) => {
      scrollY.value = event.contentOffset.y
    },
  })

  const headerAnimatedStyle = useAnimatedStyle(() => {
    const height = interpolate(
      scrollY.value,
      [0, SCROLL_DISTANCE],
      [HEADER_MAX_HEIGHT, HEADER_MIN_HEIGHT],
      Extrapolation.CLAMP
    )
    return { height }
  })

  const subtitleAnimatedStyle = useAnimatedStyle(() => {
    const opacity = interpolate(
      scrollY.value,
      [0, SCROLL_DISTANCE * 0.6],
      [1, 0],
      Extrapolation.CLAMP
    )
    const translateY = interpolate(
      scrollY.value,
      [0, SCROLL_DISTANCE],
      [0, -16],
      Extrapolation.CLAMP
    )
    return {
      opacity,
      transform: [{ translateY }],
    }
  })

  return (
    <View style={styles.screen}>
      <Animated.View style={[styles.header, headerAnimatedStyle]}>
        <Text style={styles.headerTitle}>架构演进知识手册</Text>
        <Animated.Text style={[styles.headerSubtitle, subtitleAnimatedStyle]}>
          向下滚动体验 UI 线程 120fps 零桥接折叠联动
        </Animated.Text>
      </Animated.View>

      <Animated.ScrollView
        onScroll={onScroll}
        scrollEventThrottle={16}
        contentContainerStyle={styles.scrollContent}
      >
        {paragraphs.map((item, idx) => (
          <View key={idx} style={styles.paragraphCard}>
            <Text style={styles.paragraphText}>{item}</Text>
          </View>
        ))}
      </Animated.ScrollView>
    </View>
  )
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: '#F9FAFB' },
  header: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    zIndex: 10,
    backgroundColor: '#1E293B',
    paddingHorizontal: 20,
    justifyContent: 'flex-end',
    paddingBottom: 14,
  },
  headerTitle: { color: '#FFFFFF', fontSize: 20, fontWeight: '700' },
  headerSubtitle: { color: '#94A3B8', fontSize: 13, marginTop: 4 },
  scrollContent: { paddingTop: HEADER_MAX_HEIGHT + 16, paddingHorizontal: 16, paddingBottom: 32, gap: 12 },
  paragraphCard: { padding: 16, backgroundColor: '#FFFFFF', borderRadius: 10 },
  paragraphText: { fontSize: 15, lineHeight: 22, color: '#334155' },
})
```

## 3. 手势跟手拖拽与 runOnJS 跨线程安全回调

### 3.1 Gesture.Pan 结合 withSpring 回弹与完成回调切回 JS

使用 react-native-gesture-handler v2 的声明式 Gesture.Pan() API 时，onUpdate 与 onEnd 回调以及 withTiming / withSpring 的动画完成回调默认都运行在 **UI 线程 Worklet 上下文** 中。当卡片滑动超过删除阈值并在离场动画结束后需要调用 React 的 setState、Zustand Action 或路由跳转 navigation.goBack() 时，**必须**通过 runOnJS(callback)(args) 显式切回业务 JS 线程，否则会因在 UI Worklet 虚拟机访问未捕获的 React 宿主闭包而直接崩溃：

```tsx
import React from 'react'
import { Text, StyleSheet, Dimensions } from 'react-native'
import { Gesture, GestureDetector } from 'react-native-gesture-handler'
import Animated, {
  runOnJS,
  useAnimatedStyle,
  useSharedValue,
  withSpring,
  withTiming,
} from 'react-native-reanimated'

const SCREEN_WIDTH = Dimensions.get('window').width
const DISMISS_THRESHOLD = SCREEN_WIDTH * 0.32

export function SwipeToArchiveCard({
  itemId,
  title,
  onArchived,
}: {
  itemId: string
  title: string
  onArchived: (id: string) => void
}) {
  const translateX = useSharedValue(0)
  const cardOpacity = useSharedValue(1)

  const panGesture = Gesture.Pan()
    .activeOffsetX([-12, 12])
    .onUpdate((event) => {
      translateX.value = event.translationX
    })
    .onEnd((event) => {
      if (Math.abs(event.translationX) > DISMISS_THRESHOLD) {
        const exitTarget = event.translationX > 0 ? SCREEN_WIDTH : -SCREEN_WIDTH
        cardOpacity.value = withTiming(0, { duration: 180 })
        translateX.value = withTiming(exitTarget, { duration: 200 }, (finished) => {
          if (finished) {
            // 动画完成回调运行在 UI Worklet 线程，必须通过 runOnJS 安全通知 JS 业务层更新列表状态
            runOnJS(onArchived)(itemId)
          }
        })
      } else {
        translateX.value = withSpring(0, {
          damping: 18,
          stiffness: 180,
          velocity: event.velocityX,
        })
      }
    })

  const animatedCardStyle = useAnimatedStyle(() => ({
    opacity: cardOpacity.value,
    transform: [{ translateX: translateX.value }],
  }))

  return (
    <GestureDetector gesture={panGesture}>
      <Animated.View style={[styles.card, animatedCardStyle]}>
        <Text style={styles.title}>{title}</Text>
        <Text style={styles.hint}>左右滑动超过屏幕 32% 自动归档</Text>
      </Animated.View>
    </GestureDetector>
  )
}

const styles = StyleSheet.create({
  card: {
    padding: 16,
    borderRadius: 12,
    backgroundColor: '#FFFFFF',
    borderWidth: 1,
    borderColor: '#E2E8F0',
  },
  title: { fontSize: 16, fontWeight: '600', color: '#0F172A' },
  hint: { fontSize: 12, color: '#64748B', marginTop: 4 },
})
```

## 4. 声明式进出场与重排布局过渡（Entering / Exiting / Layout）

### 4.1 列表增删零样板平滑过渡

对于动态添加或移除的通知气泡与任务条目，无需手写每个节点的高度和位移 SharedValue，直接为 Animated.View 指定 entering、exiting 以及 layout={LinearTransition.springify()}，下方剩余条目即可自动平滑向上补位：

```tsx
import React from 'react'
import { View, Text, Pressable, StyleSheet } from 'react-native'
import Animated, {
  FadeInDown,
  FadeOutRight,
  LinearTransition,
} from 'react-native-reanimated'

export interface ToastNotice {
  id: string
  message: string
}

export function AnimatedNoticeStack({
  notices,
  onDismiss,
}: {
  notices: ToastNotice[]
  onDismiss: (id: string) => void
}) {
  return (
    <View style={styles.stack}>
      {notices.map((notice) => (
        <Animated.View
          key={notice.id}
          entering={FadeInDown.duration(220)}
          exiting={FadeOutRight.duration(180)}
          layout={LinearTransition.springify().damping(16)}
          style={styles.banner}
        >
          <Text style={styles.msg}>{notice.message}</Text>
          <Pressable onPress={() => onDismiss(notice.id)}>
            <Text style={styles.closeBtn}>关闭</Text>
          </Pressable>
        </Animated.View>
      ))}
    </View>
  )
}

const styles = StyleSheet.create({
  stack: { gap: 10, padding: 16 },
  banner: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    padding: 14,
    borderRadius: 10,
    backgroundColor: '#0F172A',
  },
  msg: { color: '#F8FAFC', fontSize: 14, flex: 1, marginRight: 12 },
  closeBtn: { color: '#38BDF8', fontWeight: '600', fontSize: 13 },
})
```

## 5. 最佳实践与常见反模式

### 5.1 严禁在 React 同步渲染期直接读取 sharedValue.value 或漏配 Babel 插件

在组件的顶层 JSX 渲染表达式中直接写 progress.value > 0.5 ? <DoneIcon /> : null 属于典型反模式：其一，sharedValue.value 在 UI 线程动画期间持续变化并不会触发 React 组件重渲染，JSX 分支永远停留在初始帧；其二，Reanimated 3 严格模式会直接报出 Reading from value during component render 警告。若确实需要根据动画阈值驱动 React 状态切换，应使用 useAnimatedReaction 在值跨越阈值瞬间通过 runOnJS 单次同步布尔状态。

### 5.2 Reanimated 与手势工程核查清单

- Babel 配置顺序铁律：在 babel.config.js 的 plugins 数组中，react-native-reanimated/plugin 必须排在最后一个元素位置，修改该配置后必须执行 npx react-native start --reset-cache 清空 Metro 编译缓存方可生效。
- 手势根容器挂载：全应用必须在根组件最外层包裹 GestureHandlerRootView（设置 style={{ flex: 1 }}），否则 Android 真机上所有 GestureDetector 手势均不会响应。
- 纵向滚动列表内的横向侧滑卡片务必配置 .activeOffsetX([-12, 12])（或 failOffsetY），防止用户正常上下滑动浏览列表时轻微斜滑误抢占纵向滚动手势。
