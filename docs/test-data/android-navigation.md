# Android Jetpack Navigation 类型安全导航指南

> 最后更新：2026 年 5 月 | 基于 Jetpack Navigation 2.8.x + Kotlin Serialization

## 1. Navigation 组件核心架构

### 1.1 NavHost、NavController 与 NavGraph 协作职责

Jetpack Navigation 为单 Activity 多屏幕架构（Single-Activity Architecture）提供统一的返回栈管理、转场动画、深层链接解析与作用域级 ViewModel 生命周期托管：
- NavGraph（导航图）：定义应用内全部屏幕目的地（Destination）、嵌套子图边界及所需路由参数契约。
- NavHost（导航宿主容器）：在界面中承载当前栈顶目的地内容，随返回栈变化自动切换展示组件并在目的地彻底出栈时销毁其专属 ViewModelStore。
- NavController（导航控制器）：驱动跳转、弹出返回栈与状态恢复的唯一协调者，必须与单个 NavHost 一对一绑定。

### 1.2 三代路由传参方案对比

Navigation 2.8 正式引入基于 Kotlin Serialization 编译期插件的强类型路由机制，彻底终结了手拼 URL 模板字符串的运行时崩溃隐患：

| 方案维度 | 手写字符串路由（旧版 Compose） | XML Safe Args 插件 | Navigation 2.8 类型安全路由（推荐） |
| :--- | :--- | :--- | :--- |
| 路由契约定义方式 | 手写 "profile/{userId}?tab={tab}" 字符串 | 维护独立 nav_graph.xml 并生成辅助类 | 直接使用 @Serializable Kotlin 对象与数据类 |
| 编译期类型校验 | 无（参数漏传或拼错仅在跳转瞬间崩溃） | 支持（强依赖 XML 与 Fragment 体系） | 100% 编译期强校验，零字符串拼接 |
| Compose 契合度 | 一般，需手动声明 navArgument 转型列表 | 差，不适用于纯 Compose 工程 | 极高，直接通过 toRoute<T>() 还原强类型参数 |
| 重构与查引用体验 | 全局文本搜索易遗漏 | 需重新触发 Gradle 代码生成 | 原生支持 IDE 重命名与结构化查找调用点 |

## 2. 类型安全路由定义与嵌套导航图

### 2.1 使用 @Serializable 定义强类型路由契约

无参数目的地统一定义为 @Serializable data object，带参数目的地定义为仅含基础可序列化标量（如主键 ID、枚举名、筛选布尔值）的 @Serializable data class。

### 2.2 构建顶层 NavHost 与业务嵌套子图

将强关联的多步流程（如登录、验证码校验与忘记密码）归入独立的嵌套子图（Nested Graph），既能对外隐藏子流程内部节点，又能在子流程结束时通过单条 popUpTo 指令整组出栈：

```kotlin
package com.devknowledge.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable

// 1. 强类型路由契约：仅传递轻量唯一标识符，不塞入整块业务实体
@Serializable
data object HomeRoute

@Serializable
data class DocDetailRoute(
    val docId: String,
    val highlightSection: String? = null
)

@Serializable
data object AuthGraphRoute

@Serializable
data object SignInRoute

@Serializable
data class VerifyOtpRoute(val phoneMasked: String)

// 2. 顶层导航宿主
@Composable
fun DevKnowledgeNavHost(
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
    isAuthenticated: Boolean = true
) {
    NavHost(
        navController = navController,
        startDestination = if (isAuthenticated) HomeRoute else AuthGraphRoute,
        modifier = modifier
    ) {
        composable<HomeRoute> {
            HomeScreen(
                onOpenDocument = { id, section ->
                    navController.navigate(DocDetailRoute(docId = id, highlightSection = section))
                }
            )
        }

        composable<DocDetailRoute> { backStackEntry ->
            val args = backStackEntry.toRoute<DocDetailRoute>()
            DocDetailScreen(
                docId = args.docId,
                highlightSection = args.highlightSection,
                onNavigateUp = { navController.navigateUp() }
            )
        }

        authNestedGraph(navController = navController)
    }
}

private fun NavGraphBuilder.authNestedGraph(navController: NavHostController) {
    navigation<AuthGraphRoute>(startDestination = SignInRoute) {
        composable<SignInRoute> {
            SignInScreen(
                onOtpSent = { masked ->
                    navController.navigate(VerifyOtpRoute(phoneMasked = masked))
                }
            )
        }
        composable<VerifyOtpRoute> { entry ->
            val route = entry.toRoute<VerifyOtpRoute>()
            VerifyOtpScreen(
                phoneMasked = route.phoneMasked,
                onLoginSuccess = {
                    // 登录完成后将整个认证嵌套子图连根弹出，防止按系统返回键退回验证码页
                    navController.navigate(HomeRoute) {
                        popUpTo<AuthGraphRoute> { inclusive = true }
                        launchSingleTop = true
                    }
                }
            )
        }
    }
}

@Composable
private fun HomeScreen(onOpenDocument: (String, String?) -> Unit) {}

@Composable
private fun DocDetailScreen(docId: String, highlightSection: String?, onNavigateUp: () -> Unit) {}

@Composable
private fun SignInScreen(onOtpSent: (String) -> Unit) {}

@Composable
private fun VerifyOtpScreen(phoneMasked: String, onLoginSuccess: () -> Unit) {}
```

## 3. 多返回栈底部页签与深层链接

### 3.1 底部导航栏状态保持与 launchSingleTop

在包含“知识库、图谱、个人中心”等多个一级底部标签页的应用中，切换标签时若直接调用普通 navigate 会导致返回栈无限堆积重复页面且丢失原有滚动位置。标准写法必须组合 popUpTo(findStartDestination)、saveState、restoreState 与 launchSingleTop 四项导航选项：

```kotlin
package com.devknowledge.navigation

import androidx.navigation.NavController
import androidx.navigation.NavDeepLink
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.navDeepLink

object TopLevelNavigation {

    /**
     * 底部一级标签切换标准实现：保存离开页签的子栈状态，恢复目标页签历史栈，且防连点重复入栈
     */
    fun navigateToTopLevelTab(navController: NavController, targetTabRoute: Any) {
        navController.navigate(targetTabRoute) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    /**
     * 为文档详情页声明 HTTPS App Links 与自定义 Scheme 深层链接映射
     */
    fun buildDocDetailDeepLinks(): List<NavDeepLink> {
        return listOf(
            navDeepLink<DocDetailRoute>(
                basePath = "https://kb.devknowledge.example.com/docs"
            ),
            navDeepLink<DocDetailRoute>(
                basePath = "devknowledge://docs"
            )
        )
    }
}
```

## 4. 导航解耦与 TestNavHostController 测试

### 4.1 屏幕组件零 NavController 依赖与自动化验证

任何具体业务屏幕（如 HomeScreen、DocDetailScreen）的参数签名中严禁接收 NavController 实例，而只应暴露语义化事件回调（如 onOpenDocument、onNavigateUp）。这样不仅消除了子组件擅自篡改全局返回栈的风险，还能在测试中直接挂载 TestNavHostController 断言路由跳转目标：

```kotlin
package com.devknowledge.navigation

import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.testing.TestNavHostController

class NavigationVerificationHelper {

    /**
     * 断言点击文档卡片回调后，返回栈顶已精确切换至 DocDetailRoute 且携带预期主键
     */
    fun verifyNavigateToDetail(
        navController: TestNavHostController,
        expectedDocId: String
    ): Boolean {
        navController.navigate(DocDetailRoute(docId = expectedDocId, highlightSection = "intro"))
        val currentEntry = navController.currentBackStackEntry ?: return false
        if (!currentEntry.destination.hasRoute<DocDetailRoute>()) {
            return false
        }
        val parsedArgs = currentEntry.toRoute<DocDetailRoute>()
        return parsedArgs.docId == expectedDocId && parsedArgs.highlightSection == "intro"
    }
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁把大型复杂对象塞入路由参数或混用 navigateUp 与 popBackStack

路由参数会被同步序列化进系统 Bundle 以便跨进程重建恢复。若将几十 KB 的文章正文或列表对象塞入路由参数，极易触发 TransactionTooLargeException 崩溃；正确做法是路由仅传轻量主键 docId，进入目标页后由其专属 ViewModel 从本地 Room 单一可信数据源读取完整记录。

```kotlin
package com.devknowledge.navigation

import androidx.navigation.NavController
import kotlinx.serialization.Serializable

// ❌ 反模式 1：在路由中携带大段 Markdown 原文与复杂嵌套列表，诱发 Bundle 超限崩溃
@Serializable
data class BloatedArticleRouteBad(
    val id: String,
    val fullMarkdownBody: String,
    val relatedComments: List<String>
)

// ❌ 反模式 2：顶部返回箭头无脑调用无参 popBackStack()，当通过外部 DeepLink 直接唤起详情页时可能把栈弹空致白屏
fun handleToolbarBackBad(navController: NavController) {
    navController.popBackStack()
}

// ✅ 最佳实践：顶部导航栏返回统一调用 navigateUp()，妥善兼容外部深层链接唤起返回上级宿主场景
fun handleToolbarBackSafe(navController: NavController) {
    navController.navigateUp()
}
```

### 5.2 导航工程化核查清单

- 快速双击列表项可能触发两次连续 navigate 导致压入双份详情页；应在跳转入口校验当前 currentDestination 或对无参页附加 launchSingleTop = true。
- 详情页编辑完成需向列表页回传轻量标记（如“已删除需刷新提示”）时，优先通过共享的数据层（Room 响应式流自动通知列表更新）同步，仅对纯瞬态 UI 信号使用 previousBackStackEntry 的状态回传。
- 所有对外公开的 DeepLink 路由参数必须做空值与越界校验，防止恶意第三方应用通过特制 URI 触发未捕获异常。
