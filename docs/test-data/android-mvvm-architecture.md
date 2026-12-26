# Android 现代 MVVM 分层架构与单向数据流指南

> 最后更新：2026 年 5 月 | 基于 Jetpack Architecture Guidelines + Hilt + Kotlin Coroutines

## 1. 三层清洁架构职责边界

### 1.1 UI 层、可选 Domain 层与 Data 层依赖方向

Google 官方推荐的现代 Android 应用架构将工程严格划分为单向依赖的三层结构（上层仅依赖下层抽象接口，下层绝不反向感知上层实现）：
- UI Layer（界面层）：由 UI 元素（Compose 或 Activity/Fragment）与状态持有者（ViewModel）组成，负责将应用数据渲染到屏幕并将用户交互转化为结构化意图。
- Domain Layer（领域层，可选）：由单一职责的 UseCase / Interactor 与纯净领域模型组成，专门收敛跨多个 Repository 复用的复杂业务规则。
- Data Layer（数据层）：由各类 Repository 与底层 DataSource（Room 本地源、Retrofit 远程源、DataStore 偏好配置源）组成，是应用业务数据的唯一出口与单一可信数据源（Single Source of Truth，简称 SSOT）。

### 1.2 主流 Android 客户端架构模式对比

在工程规模演进过程中，各模式在可测试性、状态一致性与样板成本上的权衡如下：

| 架构模式 | 视图与逻辑耦合方式 | 状态收敛与回溯能力 | 单元测试摩擦成本 | 适用工程规模与推荐结论 |
| :--- | :--- | :--- | :--- | :--- |
| MVC / 胖 Activity | Activity 同时充当控制器与视图，直接调网络和数据库 | 极差，多处零散字段随时互相覆盖 | 极高，强依赖 Android SDK 环境 | 仅限一次性原型验证，生产项目严禁采用 |
| MVP | Presenter 持有 View 接口引用并手动调用命令式刷新方法 | 一般，多异步回调并发时易出现旋转空指针或状态打架 | 中，需大量编写验证 View 接口调用次数的 Mock | 维护期存量老模块过渡，新模块不推荐 |
| MVVM + UDF（推荐） | ViewModel 暴露单一不可变 StateFlow，UI 按声明式订阅渲染 | 优秀，持久状态与一次性副作用通道物理分离 | 极低，注入 Fake Repository 与测试调度器即可毫秒验证 | 绝大多数中大型现代 Android 生产应用首选标准 |
| 严格 MVI | 强制所有交互封装为密封 Intent 经纯函数 Reducer 归约 | 极强，天然支持时间旅行调试与全状态回放 | 极低，Reducer 为无副作用纯函数 | 复杂富文本协同编辑器、多状态机画布等重交互子域 |

## 2. 离线优先数据层与单一可信数据源（SSOT）

### 2.1 模型三层隔离与 Offline-First 数据流

高可靠移动端数据层必须贯彻两项核心准则：
1. 模型严格解耦：网络传输 DTO（带序列化注解与可空容错字段）、本地持久化 Entity（带表索引与外键列）以及向上暴露的纯净领域模型（Domain Model）各司其职，由 Repository 内部映射函数转换，绝不跨层泄漏。
2. 单一可信数据源（SSOT）：UI 永远只订阅来自本地 Room 数据库的响应式 Flow；远程 Retrofit 拉取到新数据后只负责写入本地 Room，由 Room 的表变更通知自动驱动界面平滑刷新，从根源上消除网络抖动或无网启动时的白屏体验。

```kotlin
package com.devknowledge.mvvm.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

// 1. 纯净领域模型（对 UI 与 UseCase 暴露，不带任何 Room 或 Gson/Moshi 框架注解）
data class KnowledgeNote(
    val id: String,
    val title: String,
    val summary: String,
    val isPinned: Boolean
)

// 2. 网络 DTO 与数据库 Entity 最小契约
data class KnowledgeNoteDto(
    val id: String,
    val title: String?,
    val summary: String?,
    val pinned: Boolean?
)

data class KnowledgeNoteEntity(
    val id: String,
    val title: String,
    val summary: String,
    val isPinned: Boolean
)

interface NoteLocalDataSource {
    fun observeAllNotes(): Flow<List<KnowledgeNoteEntity>>
    suspend fun upsertAll(entities: List<KnowledgeNoteEntity>)
    suspend fun updatePinState(noteId: String, pinned: Boolean)
}

interface NoteRemoteDataSource {
    suspend fun fetchLatestNotes(): List<KnowledgeNoteDto>
}

interface KnowledgeNoteRepository {
    fun observeNotes(): Flow<List<KnowledgeNote>>
    suspend fun syncWithRemote(): Result<Unit>
    suspend fun togglePin(noteId: String, targetPinned: Boolean)
}

// 3. 离线优先 Repository 实现：以本地持久化层作为唯一 SSOT
class OfflineFirstNoteRepository(
    private val localSource: NoteLocalDataSource,
    private val remoteSource: NoteRemoteDataSource,
    private val ioDispatcher: CoroutineDispatcher
) : KnowledgeNoteRepository {

    override fun observeNotes(): Flow<List<KnowledgeNote>> {
        return localSource.observeAllNotes().map { list ->
            list.map { entity ->
                KnowledgeNote(
                    id = entity.id,
                    title = entity.title,
                    summary = entity.summary,
                    isPinned = entity.isPinned
                )
            }
        }
    }

    override suspend fun syncWithRemote(): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            val remoteDtos = remoteSource.fetchLatestNotes()
            val mappedEntities = remoteDtos.map { dto ->
                KnowledgeNoteEntity(
                    id = dto.id,
                    title = dto.title?.trim().orEmpty().ifEmpty { "未命名笔记" },
                    summary = dto.summary?.trim().orEmpty(),
                    isPinned = dto.pinned ?: false
                )
            }
            localSource.upsertAll(mappedEntities)
        }
    }

    override suspend fun togglePin(noteId: String, targetPinned: Boolean) = withContext(ioDispatcher) {
        localSource.updatePinState(noteId, targetPinned)
    }
}
```

## 3. UI 状态建模与一次性副作用通道

### 3.1 聚合不可变 UiState 与缓冲 Channel 副作用

在 ViewModel 中管理屏幕状态时，应将当前画面所需的所有持久属性收敛到单一不可变数据类或密封接口，通过 StateFlow（配合 stateIn 与 WhileSubscribed(5000) 超时策略兼顾屏幕旋转零闪烁与退后台省电）对外暴露；而对于 Toast 提示、Snackbar 告警或触发路由跳转等“只应消费一次”的瞬态副作用，则应使用容量为 Channel.BUFFERED 的独立 Channel 转 receiveAsFlow 发送，确保单观察者精确消费一次且不因屏幕旋转重复触发：

```kotlin
package com.devknowledge.mvvm.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.devknowledge.mvvm.data.KnowledgeNote
import com.devknowledge.mvvm.data.KnowledgeNoteRepository
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class NoteBoardUiState(
    val notes: List<KnowledgeNote> = emptyList(),
    val isSyncing: Boolean = false,
    val searchQuery: String = ""
)

sealed interface NoteBoardEffect {
    data class ShowMessage(val text: String) : NoteBoardEffect
    data class NavigateToDetail(val noteId: String) : NoteBoardEffect
}

class NoteBoardViewModel(
    private val repository: KnowledgeNoteRepository
) : ViewModel() {

    private val isSyncingFlow = MutableStateFlow(false)
    private val searchQueryFlow = MutableStateFlow("")

    private val effectChannel = Channel<NoteBoardEffect>(Channel.BUFFERED)
    val effects: Flow<NoteBoardEffect> = effectChannel.receiveAsFlow()

    // WhileSubscribed(5000) 在屏幕旋转的短暂 5 秒窗口内保持上游连接不断开，真正切后台超 5 秒后自动释放资源
    val uiState: StateFlow<NoteBoardUiState> = combine(
        repository.observeNotes(),
        isSyncingFlow,
        searchQueryFlow
    ) { allNotes, syncing, query ->
        val filtered = if (query.isBlank()) {
            allNotes
        } else {
            allNotes.filter { it.title.contains(query, ignoreCase = true) }
        }
        NoteBoardUiState(
            notes = filtered,
            isSyncing = syncing,
            searchQuery = query
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = NoteBoardUiState(isSyncing = true)
    )

    fun onSearchQueryChanged(newQuery: String) {
        searchQueryFlow.value = newQuery
    }

    fun refreshNotes() {
        if (isSyncingFlow.value) return
        viewModelScope.launch {
            isSyncingFlow.value = true
            val result = repository.syncWithRemote()
            isSyncingFlow.value = false
            result.onFailure { err ->
                effectChannel.send(
                    NoteBoardEffect.ShowMessage("同步失败: ${err.message ?: "请检查网络连接"}")
                )
            }
        }
    }

    fun onNoteClicked(noteId: String) {
        viewModelScope.launch {
            effectChannel.send(NoteBoardEffect.NavigateToDetail(noteId))
        }
    }
}
```

## 4. 协程调度器依赖注入与结构化并发

### 4.1 通过 Hilt Qualifier 注入 CoroutineDispatcher

在业务代码中直接硬编码 Dispatchers.IO 会导致单元测试难以统一接管虚拟时间推进。应通过 Hilt 限定符注解将 IO、Default 与 Main 调度器作为构造函数依赖显式注入：

```kotlin
package com.devknowledge.mvvm.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import javax.inject.Qualifier

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DefaultDispatcher

@Module
@InstallIn(SingletonComponent::class)
object CoroutineDispatchersModule {

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁拆分零散互斥状态流或使用 GlobalScope 破坏结构化并发

将 isLoading、isError、data 拆成三个彼此独立的公开流会导致中间帧出现“既在转圈加载又同时渲染旧错误提示”的视觉撕裂；而在 ViewModel 或 Repository 中使用 GlobalScope.launch 则会让后台协程脱离页面生命周期管控，酿成隐蔽的内存与流量泄漏。

```kotlin
package com.devknowledge.mvvm.antipattern

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class ArchitectureAntiPatternShowcase : ViewModel() {

    // ❌ 反模式 1：散落多个可变公开属性，外部组件甚至可绕过 ViewModel 直接篡改状态
    val rawLoadingBad = MutableStateFlow(false)
    val rawErrorBad = MutableStateFlow<String?>(null)

    // ❌ 反模式 2：使用 GlobalScope 且笼统吞掉 Exception（连带吞掉协程取消信号 CancellationException！）
    @Suppress("OPT_IN_USAGE")
    fun fireAndForgetBad(block: suspend () -> Unit) {
        GlobalScope.launch {
            try {
                block()
            } catch (e: Exception) {
                // 致命隐患：捕获并吞掉 CancellationException 会破坏父子协程结构化取消传播
            }
        }
    }

    // ✅ 最佳实践：绑定 viewModelScope，并在通用异常捕获中显式重抛 CancellationException
    fun executeStructuredSafe(
        block: suspend () -> Unit,
        onBusinessError: (Throwable) -> Unit
    ) {
        viewModelScope.launch {
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                onBusinessError(err)
            }
        }
    }
}
```

### 5.2 分层架构审查要点

- Data 层的挂起函数必须保证主线程安全（Main-Safe）：调用方在主线程直接调用挂起方法时，由 Repository 内部通过 withContext(ioDispatcher) 自行切换到后台线程池。
- Domain 层的 UseCase 仅在确实存在“多个 ViewModel 共享同一段复杂编排逻辑”时按需引入，切忌为所有简单的一行透传查询机械套壳空洞 UseCase。
- UI 层只发送“用户做了什么事件”（如 onRefreshPulled、onSubmitClicked），由 ViewModel 决定接下来该执行什么业务动作，绝不在 Composable 的 onClick 里拼装多步业务编排。
