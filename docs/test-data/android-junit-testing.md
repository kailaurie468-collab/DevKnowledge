# Android 单元测试与分层测试实战指南

> 最后更新：2026 年 5 月 | 基于 JUnit 4/5 + kotlinx-coroutines-test 1.9.x + MockWebServer

## 1. Android 测试金字塔与运行环境选型

### 1.1 本地 JVM 单元测试与设备仪器化测试边界

健康的 Android 工程遵循经典的 70 / 20 / 10 分层测试金字塔：
- 70% 本地 JVM 单元测试（src/test）：直接运行在开发机或 CI 容器的标准 JDK 上，无需启动模拟器或打包 APK，千条用例可在数秒内跑完，覆盖 ViewModel 状态机、UseCase 业务规则、Repository 缓存编排、分词器及网络 DTO 契约解析。
- 20% 组件集成测试（src/androidTest 或 Robolectric）：验证依赖真实 SQLite 引擎的复杂 Room 迁移脚本、DAO 多表关联 SQL 与单屏幕无状态 Compose 节点交互。
- 10% 端到端全链路测试：覆盖登录至核心交易路径的关键主干验收。

### 1.2 测试替身（Fake vs Mock）与运行容器对比

过度依赖动态字节码 Mock 框架会让测试与内部私有调用顺序强耦合（一重构实现就全盘挂红）。现代 Jetpack 测试规范优先推荐面向接口编写有状态的内存 Fake 替身：

| 方案类型 | 执行速度与隔离度 | 行为真实度 | 重构脆弱性 | 推荐适用对象 |
| :--- | :--- | :--- | :--- | :--- |
| 手写内存 Fake 实现 | 极快（纯内存集合与 MutableStateFlow） | 高，拥有真实读写状态闭环 | 极低，只校验输入输出契约而非调用过程 | Repository 接口、LocalDataSource、时钟与配置开关 |
| MockK / Mockito | 快（首次字节码代理有百毫秒冷启动） | 低，返回硬编码桩值 | 较高，verify 锁死方法调用次数易随重构破碎 | 埋点上报器、第三方 SDK 边界门面、异常注入探测 |
| OkHttp MockWebServer | 快（本地回环端口真实 HTTP 套接字） | 极高，完整跑通拦截器、Header 与 JSON 解析器 | 低，直接锁定线上真实 HTTP 报文契约 | Retrofit API Service、鉴权拦截器、429/500 错误映射 |
| Room inMemoryDatabase | 中（需 Robolectric 或真实设备 SQLite） | 极高，真实校验 SQL 语法、唯一索引与级联外键 | 极低 | 复杂自定义 @Query、@Transaction 关联查询与统计聚合 |

## 2. 协程与 StateFlow 确定性测试

### 2.1 MainDispatcherRule 与虚拟时间推进

本地 JVM 环境不存在 Android 主线程 Looper，任何调用 viewModelScope.launch（默认绑定 Dispatchers.Main.immediate）的代码都会直接抛出 Module with the Main dispatcher had failed to initialize。必须封装可复用的 MainDispatcherRule 在测试前后自动接管与重置主调度器，并配合 runTest 与 advanceTimeBy 瞬间跨越防抖延迟（Debounce），实现零真实等待的毫秒级测试：

```kotlin
package com.devknowledge.testing.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val testDispatcher: TestDispatcher = UnconfinedTestDispatcher()
) : TestWatcher() {

    override fun starting(description: Description) {
        Dispatchers.setMain(testDispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

class SearchBoxViewModel(
    private val searchGateway: suspend (String) -> List<String>
) : ViewModel() {

    private val _results = MutableStateFlow<List<String>>(emptyList())
    val results: StateFlow<List<String>> = _results.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    fun onQueryTyped(keyword: String) {
        viewModelScope.launch {
            _isSearching.value = true
            delay(300L) // 300ms 输入防抖窗口
            _results.value = if (keyword.isBlank()) emptyList() else searchGateway(keyword.trim())
            _isSearching.value = false
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SearchBoxViewModelTest {

    // 使用 StandardTestDispatcher 精确卡住每个挂起点，验证加载中间态与防抖时序
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(StandardTestDispatcher())

    @Test
    fun onQueryTyped_waitsForDebounceWindow_andEmitsLoadingThenResults() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = SearchBoxViewModel(
            searchGateway = { q -> listOf("$q-进阶指南", "$q-最佳实践") }
        )

        viewModel.onQueryTyped("Compose")
        // 推进 100ms：尚未到达 300ms 防抖阈值，此时应处于加载态且结果仍为空
        advanceTimeBy(100L)
        assertEquals(true, viewModel.isSearching.value)
        assertEquals(emptyList<String>(), viewModel.results.value)

        // 推进剩余虚拟时间直至所有队列协程执行完毕，零真实物理阻塞
        advanceUntilIdle()
        assertEquals(false, viewModel.isSearching.value)
        assertEquals(listOf("Compose-进阶指南", "Compose-最佳实践"), viewModel.results.value)
    }
}
```

## 3. 网络层 MockWebServer 契约测试

### 3.1 验证真实路径拼接、请求头注入与错误报文解析

MockRetrofit 接口对象只能测试调用方逻辑，无法发现注解路径漏写参数或 JSON 字段名不匹配的问题。使用 MockWebServer 在本地启动轻量级 HTTP 桩服务，可端到端检验真实 OkHttp 拦截器与转换器行为：

```kotlin
package com.devknowledge.testing.network

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path

class MockWebServerContractTest {

    interface RawHealthApi {
        @GET("api/kbs/{kbId}/ping")
        fun pingKb(
            @Path("kbId") kbId: String,
            @Header("Authorization") bearer: String
        ): Call<Void>
    }

    private lateinit var mockWebServer: MockWebServer
    private lateinit var api: RawHealthApi

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()

        api = Retrofit.Builder()
                .baseUrl(mockWebServer.url("/"))
                .client(OkHttpClient.Builder().build())
                .build()
                .create(RawHealthApi::class.java)
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    @Test
    fun pingKb_sendsExpectedPathAndBearer_andHandles429RateLimit() {
        mockWebServer.enqueue(MockResponse().setResponseCode(200))
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "30")
                .setBody("{\"error\":\"rate_limited\"}")
        )

        val okResponse = api.pingKb("kb-android-01", "Bearer test-token-xyz").execute()
        assertTrue(okResponse.isSuccessful)

        val recorded = mockWebServer.takeRequest()
        assertEquals("/api/kbs/kb-android-01/ping", recorded.path)
        assertEquals("Bearer test-token-xyz", recorded.getHeader("Authorization"))

        val limitedResponse = api.pingKb("kb-android-01", "Bearer test-token-xyz").execute()
        assertFalse(limitedResponse.isSuccessful)
        assertEquals(429, limitedResponse.code())
        assertEquals("30", limitedResponse.headers()["Retry-After"])
    }
}
```

## 4. 数据层内存 Fake Repository 与隔离测试

### 4.1 构建可确定性注入故障的 Fake Repository

相比每次写十余行 when/thenReturn 桩代码，为核心 Repository 编写一个支持内存增删改与故障开关的 Fake 类，可被数十个 ViewModel 与 UseCase 测试零成本复用：

```kotlin
package com.devknowledge.testing.fake

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.io.IOException

class FakeBookmarkRepository {

    private val bookmarkedIds = MutableStateFlow<Set<String>>(emptySet())
    var shouldFailNextWrite: Boolean = false

    fun observeIsBookmarked(docId: String): Flow<Boolean> {
        return bookmarkedIds.map { set -> docId in set }
    }

    suspend fun setBookmarked(docId: String, bookmarked: Boolean): Result<Unit> {
        if (shouldFailNextWrite) {
            shouldFailNextWrite = false
            return Result.failure(IOException("Simulated disk or sync failure"))
        }
        bookmarkedIds.update { current ->
            if (bookmarked) current + docId else current - docId
        }
        return Result.success(Unit)
    }
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁在测试中使用 Thread.sleep 或遗漏重置全局静态状态

在单元测试中使用 Thread.sleep(1000) 既会把测试套件总耗时拖慢数十倍，又会在高负载 CI 机器上因线程调度抖动沦为偶发失败测试（Flaky Test）。此外，在 Room 内存数据库测试（Room.inMemoryDatabaseBuilder）中虽然允许在测试期开启 allowMainThreadQueries 简化同步断言，但必须在 @After 钩子中显式调用 database.close() 释放底层文件句柄。

```kotlin
package com.devknowledge.testing.antipattern

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

class TestingAntiPatternExamples {

    // ❌ 反模式：用物理线程休眠硬等异步逻辑，既缓慢又在高负载 CI 下频繁偶发超时失败
    fun flakySleepTestBad() {
        var finished = false
        Thread {
            Thread.sleep(500L)
            finished = true
        }.start()
        Thread.sleep(520L) // CPU 抖动稍慢 30ms 即断言失败！
        check(finished)
    }

    // ✅ 最佳实践：通过 runTest 虚拟时钟确定性推进挂起耗时，1ms 内稳定跑完且 100% 可复现
    @OptIn(ExperimentalCoroutinesApi::class)
    fun deterministicVirtualClockGood() = runTest {
        var finished = false
        val job = kotlinx.coroutines.launch {
            delay(5_000L)
            finished = true
        }
        advanceTimeBy(5_001L)
        check(finished && job.isCompleted)
    }
}
```

### 5.2 单元测试质量自检准则

- 命名清晰表达业务契约：推荐使用 被测动作_前置条件_预期状态变更 三段式命名（例如 refreshNotes_whenRemoteThrowsTimeout_emitsSnackbarEffectAndClearsSyncFlag）。
- 订阅型 StateFlow（使用 SharingStarted.WhileSubscribed 构建的冷转热流）在测试中若无活跃收集者将保持初始值不变；断言前应在 backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) 中启动一个空收集协程激活上游管道。
- 每个测试方法必须 100% 独立，严禁依赖多个 @Test 方法的执行先后顺序或共享静态可变单例。
