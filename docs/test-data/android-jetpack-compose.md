# Android Jetpack Compose 声明式 UI 开发指南

> 最后更新：2026 年 5 月 | 基于 Compose BOM 2026.05 + Material 3 + Kotlin 2.0

## 1. 声明式 UI 与重组机制

### 1.1 组合三阶段与智能重组

Jetpack Compose 是 Android 现代原生声明式 UI 工具包。与传统命令式 XML View 通过 findViewById 手动修改控件内部状态不同，Compose 将界面建模为状态的纯函数映射：每当可观察状态发生变化时，Compose 运行时仅对读取了该状态的局部作用域触发智能重组（Recomposition），自动跳过输入参数未发生实质改变的子树。

每一帧界面渲染依次经历三个确定性阶段：
1. 组合阶段（Composition）：执行 Composable 函数树，构建描述界面结构的内存布局节点树。
2. 布局阶段（Layout）：自顶向下传递尺寸约束（Constraints）、测量子节点宽高并计算屏幕摆放坐标。
3. 绘制阶段（Drawing）：在底层 Canvas 画布上按顺序渲染背景、文本、图标与裁剪阴影。

工程优化的核心铁律是：尽量将高频变化的状态读取推迟到布局阶段（例如使用 graphicsLayer 闭包或 offset 修饰符 Lambda 重载）甚至绘制阶段（例如 drawBehind），从而在动画或滚动过程中彻底绕过昂贵的组合阶段。

### 1.2 状态与缓存原语选型对比

在声明式组件内部管理状态时，不同原语在生命周期跨度、配置更改存活能力与触发重组的粒度上差异显著：

| 状态原语 | 存活生命周期范围 | 屏幕旋转是否保留 | 典型适用场景 | 常见误用风险 |
| :--- | :--- | :--- | :--- | :--- |
| remember | 单次组合树挂载周期 | 否（Activity 重建即丢失） | 展开折叠态、滚动控制器、动画内存对象 | 存储用户输入文本导致旋转屏幕后表单清空 |
| rememberSaveable | 跨配置更改与轻度进程重建 | 是（走 Bundle 序列化或自定义 Saver） | 搜索框关键字、当前选中标签索引、弹窗开关 | 直接存入未实现 Parcelable 的大型业务对象抛异常 |
| derivedStateOf | 跟随外层 remember 绑定 | 否（纯内存衍生计算缓存） | 从高频变化列表位置衍生出布尔吸顶或回到顶部状态 | 对同频一对一字符串拼接滥用反而增加快照追踪开销 |
| collectAsStateWithLifecycle | 感知宿主 Lifecycle 状态 | 依赖上游 ViewModel StateFlow | 在界面层安全订阅 ViewModel 暴露的业务数据流 | 误用无生命周期感知的 collectAsState 导致退后台仍持续耗电更新 |

## 2. 状态提升与生命周期安全收集

### 2.1 单向数据流与无状态组件拆分

遵循单向数据流（Unidirectional Data Flow，简称 UDF）规范，状态始终向下流动，交互事件始终通过 Lambda 回调向上冒泡。每个业务页面应拆分为两层 Composable：
- 路由级有状态入口（Stateful Screen）：负责接入 ViewModel 并通过 collectAsStateWithLifecycle 收集状态，但不直接编写具体视觉排版细节。
- 纯展示无状态组件（Stateless Content）：只接收不可变 UiState 数据参数与事件回调 Lambda，彻底解耦 ViewModel 与依赖注入容器，使其既能支持 Android Studio Preview 多态预览，又能直接用于高可靠 UI 自动化测试。

### 2.2 使用 collectAsStateWithLifecycle 订阅状态流

以下代码展示了文章列表页的标准单向数据流拆分与 Material 3 组件集成方式：

```kotlin
package com.devknowledge.compose.article

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

@Immutable
data class ArticleSummary(
    val id: String,
    val title: String,
    val tag: String,
    val readMinutes: Int
)

sealed interface ArticleListUiState {
    data object Loading : ArticleListUiState
    data class Success(val articles: List<ArticleSummary>) : ArticleListUiState
    data class Error(val message: String) : ArticleListUiState
}

@Composable
fun ArticleListRoute(
    uiStateFlow: StateFlow<ArticleListUiState>,
    onArticleClick: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 宿主退至后台低于 STARTED 状态时自动暂停上游收集，回到前台自动恢复
    val uiState by uiStateFlow.collectAsStateWithLifecycle()

    ArticleListScreen(
        uiState = uiState,
        onArticleClick = onArticleClick,
        onRetry = onRetry,
        modifier = modifier
    )
}

@Composable
fun ArticleListScreen(
    uiState: ArticleListUiState,
    onArticleClick: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when (uiState) {
                is ArticleListUiState.Loading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                is ArticleListUiState.Error -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(text = uiState.message, style = MaterialTheme.typography.bodyLarge)
                        Button(onClick = onRetry) { Text(text = "重新加载") }
                    }
                }
                is ArticleListUiState.Success -> {
                    ArticleFeedTimeline(articles = uiState.articles, onArticleClick = onArticleClick)
                }
            }
        }
    }
}
```

## 3. 高性能延迟列表与衍生状态

### 3.1 LazyColumn 稳定 key 与 contentType

渲染数十条以上动态集合时必须使用 LazyColumn 或 LazyVerticalGrid 按视口按需组合。为保证增删排序场景下的重组效率与节点复用率，必须严格落实两项配置：
1. 显式传入业务唯一主键 key：避免默认按索引对齐导致头部插入一条数据时整屏所有可见卡片全部重新组合并丢失内部记忆状态。
2. 针对多类型异构列表声明 contentType：帮助底层 SubcomposeLayout 按卡片模板分类复用组合槽位，显著降低滑动尖峰耗时。

### 3.2 使用 derivedStateOf 降低高频滚动重组

当需要监听 LazyListState 的 firstVisibleItemIndex 控制“回到顶部”悬浮按钮显隐时，直接读取该整数会导致每划过一项就触发外层容器重组。必须将其包裹在 remember 与 derivedStateOf 中，仅在布尔比较结果真正翻转时才通知订阅者：

```kotlin
package com.devknowledge.compose.article

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun ArticleFeedTimeline(
    articles: List<ArticleSummary>,
    onArticleClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    // 仅当布尔阈值跨越 3 时才触发重组，避免滚动期间每帧重复执行组合
    val showScrollToTop by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 3 }
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(
                items = articles,
                key = { item -> item.id },
                contentType = { "article_summary_card" }
            ) { article ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onArticleClick(article.id) }
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = article.title,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "${article.tag} · 预计阅读 ${article.readMinutes} 分钟",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showScrollToTop,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(20.dp)
        ) {
            ExtendedFloatingActionButton(
                onClick = {
                    coroutineScope.launch {
                        listState.animateScrollToItem(0)
                    }
                }
            ) {
                Text(text = "回到顶部")
            }
        }
    }
}
```

## 4. 副作用 API 选型与生命周期绑定

### 4.1 常见副作用原语对比

Composable 函数在任意时刻都可能被并发、高频或中断重跑，因此必须将网络请求、系统广播注册、Snackbar 弹窗等逃逸出纯 UI 渲染的外部动作封装进受控副作用 API：

| 副作用 API | 执行时机与协程环境 | 自动取消或清理机制 | 核心适用场景 |
| :--- | :--- | :--- | :--- |
| LaunchedEffect(keys) | 首次进入组合或任一 key 变化时启动协程 | key 变更前或离开组合树时自动 cancel 旧协程 | 消费一次性 Snackbar 消息、触发进入页面动画 |
| rememberCoroutineScope | 返回与当前组合点绑定的 CoroutineScope | 组件离开组合树时自动取消作用域内全部子任务 | 在按钮 onClick 等非 Composable 用户事件回调中启动协程 |
| DisposableEffect(keys) | 首次进入或 key 变化时同步执行，强制要求 onDispose | key 重跑前与组件卸载时必定调用 onDispose | 注册 LifecycleEventObserver、传感器或广播监听器 |
| SideEffect | 每次成功完成组合并提交快照后在主线程执行 | 无清理钩子，不启动协程 | 将 Compose 内部状态单向同步给非 Compose 统计埋点对象 |

### 4.2 LaunchedEffect 与 DisposableEffect 实战示例

```kotlin
package com.devknowledge.compose.effect

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.Flow

@Composable
fun ObserveOneTimeMessages(
    messageFlow: Flow<String>,
    snackbarHostState: SnackbarHostState
) {
    LaunchedEffect(messageFlow, snackbarHostState) {
        messageFlow.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }
}

@Composable
fun TrackScreenResumeEffect(
    lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
    onScreenResumed: () -> Unit
) {
    // 始终捕获最新回调引用，避免因外部 Lambda 变化反复解绑重注册观察者
    val currentOnResumed by rememberUpdatedState(onScreenResumed)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                currentOnResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁在组合函数体内直接启动副作用或原地修改状态

在 Composable 函数顶层直接向集合增删元素、修改 MutableState 或触发仓库请求属于严重反模式，会引发无限死循环重组与重复网络请求。同时，自定义组件的首个默认可选修饰符参数必须命名为 modifier: Modifier = Modifier 并挂载到根布局节点。

```kotlin
package com.devknowledge.compose.antipattern

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

// ❌ 反模式：在组合阶段直接写状态，导致状态变更 -> 触发重组 -> 再次写状态的死循环崩溃
@Composable
fun BrokenCounterBadExample() {
    val count = remember { mutableIntStateOf(0) }
    count.intValue += 1 // 错误：严禁在组合执行路径直接变更状态
    Text(text = "计数: ${count.intValue}")
}

// ✅ 最佳实践：仅在受控副作用或用户事件回调中更新状态，并规范暴露默认 Modifier
@Composable
fun SafeAutoLoadBanner(
    bannerId: String,
    onLoadBanner: suspend (String) -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(bannerId) {
        onLoadBanner(bannerId)
    }
    Text(
        text = "当前专题标识: $bannerId",
        modifier = modifier
    )
}
```

### 5.2 稳定性与重组调优核查清单

- 传递给 Composable 的数据模型优先使用不可变属性（val）与不可变集合接口，对跨模块公开的数据类显式标注 @Immutable 或 @Stable，协助 Compose 编译器开启强跳过模式（Strong Skipping Mode）。
- 在高频动画中避免直接修改 Dp 宽高或颜色触发重组，改用 Modifier.graphicsLayer 在绘制层执行缩放、平移与透明度变换。
- 避免将整个大体积 ViewModel 实例向下穿透到叶子卡片组件，只传递卡片所需的最小标量字段或不可变子模型。
