# React Native 新架构原生模块开发指南（TurboModules 与 Codegen）

> 最后更新：2026 年 5 月 | 基于 React Native 0.76+ 新架构（New Architecture / JSI + TurboModules）

## 1. 新架构通信演进：从异步 JSON Bridge 到 JSI 同步直调

### 1.1 JSI、Codegen 与 TurboModules 协作流水线

React Native 0.76 起默认全面启用新架构（New Architecture），彻底废除了旧架构中依赖异步批处理 JSON 序列化的通信桥（Legacy Bridge）。核心原生模块体系由三层关键技术协同驱动：
1. JSI（JavaScript Interface）：一层轻量级 C++ 引擎抽象接口。Hermes 引擎通过 JSI 直接持有原生 C++ HostObject 的内存引用，允许 JavaScript 像调用普通本地函数一样零 JSON 序列化开销地同步或异步调用原生能力。
2. Codegen（静态编译期代码生成器）：以前端编写的强类型 TypeScript 规范文件（Spec）作为唯一真值源，在构建 Android（Gradle）与 iOS（CocoaPods）时自动生成 C++ JSI 胶水代码、Kotlin 抽象基类与 Objective-C++ 协议头文件，消灭跨端类型不一致引发的运行时闪退。
3. TurboModules：按需懒加载的新一代原生模块运行时。旧架构在 App 启动瞬间被迫初始化全部已注册原生模块，而 TurboModules 仅在业务代码首次调用该模块时才按需实例化，显著缩短冷启动首屏耗时（TTI）。

### 1.2 三类原生扩展技术路线对比

| 评估维度 | 旧版 Legacy NativeModules | 新架构 TurboModules（JSI + Codegen） | Expo Modules API |
| :--- | :--- | :--- | :--- |
| 跨语言通信机制 | 异步 JSON 字符串序列化跨桥传输 | 基于 C++ JSI 主机对象直调，支持零拷贝 | 底层基于 JSI 封装现代 Swift / Kotlin DSL |
| 同步方法返回支持 | 不支持（同步阻塞极易死锁且破坏桥接） | 原生支持同步返回标量与对象（如读取设备指纹） | 原生支持 Function（同步）与 AsyncFunction |
| 启动初始化时机 | 启动期全量预初始化，拖慢冷启动 | 首次调用时按需懒加载（Lazy Loading） | 按需加载，自动管理生命周期钩子 |
| 编译期跨端类型检查 | 无，JS 传错参数类型仅在原生层运行时崩溃 | 极强，由 Native*.ts 强约束生成双端抽象基类 | 强，Swift / Kotlin 类型自动对齐 TS 定义 |

## 2. 编写 Codegen TypeScript 规范契约

### 2.1 严格命名规范 Native<ModuleName>.ts 与 TurboModuleRegistry

为了让 Codegen 扫描器自动识别并生成双端桥接基类，TypeScript 规范文件必须严格遵守两项硬性约束：
1. 文件名必须以 Native 开头（例如 NativeDeviceSecurity.ts），并存放在 package.json 中 codegenConfig.jsSrcsDir 指向的源码目录内。
2. 接口名称必须固定命名为 Spec 并继承自 react-native 导出的 TurboModule，不能使用外部复杂工具泛型或动态联合类型，最后通过 TurboModuleRegistry.getEnforcing<Spec>('DeviceSecurity') 导出强校验实例（若模块可选降级则使用 get<Spec>）：

```tsx
import type { TurboModule } from 'react-native'
import { TurboModuleRegistry } from 'react-native'

export interface IntegrityAuditResult {
  readonly isRootedOrJailbroken: boolean
  readonly isEmulator: boolean
  readonly securityPatchLevel: string
  readonly evaluatedAtMs: number
}

export interface Spec extends TurboModule {
  /**
   * JSI 同步方法：微秒级读取内存缓存的设备安全哈希摘要（严禁做重磁盘或网络 IO）
   */
  getCachedHardwareDigestSync(): string

  /**
   * 异步 Promise 方法：在原生后台工作线程执行证书链与环境完整性核验
   */
  verifyEnvironmentIntegrity(challengeNonce: string): Promise<IntegrityAuditResult>

  /**
   * 清理原生安全会话内存缓存
   */
  clearNativeSecurityCache(): void
}

export default TurboModuleRegistry.getEnforcing<Spec>('DeviceSecurity')
```

## 3. 配置 codegenConfig 与 Android Kotlin 原生实现

### 3.1 Android 端继承 Codegen 生成基类并注册 BaseReactPackage

在 package.json 配置好 codegenConfig（指定 name、type 为 modules、jsSrcsDir 与 android.javaPackageName）并运行 Gradle 构建任务后，Codegen 会自动产出 NativeDeviceSecuritySpec 抽象类。Android 侧只需使用 Kotlin 继承该抽象类、实现所有编译期强制重写的方法，并通过 BaseReactPackage 注册模块元信息即可完成零反射挂载：

```kotlin
package com.devknowledge.nativemodules.security

import android.os.Build
import com.facebook.react.BaseReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.module.model.ReactModuleInfo
import com.facebook.react.module.model.ReactModuleInfoProvider
import java.util.concurrent.Executors

// 模拟 Codegen 根据 NativeDeviceSecurity.ts 自动生成的抽象基类签名继承实现
class DeviceSecurityModule(
    reactContext: ReactApplicationContext
) : NativeDeviceSecuritySpec(reactContext) {

    private val auditExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cachedDigest: String = "${Build.BRAND}-${Build.DEVICE}-${Build.VERSION.SDK_INT}"

    override fun getName(): String = NAME

    override fun getCachedHardwareDigestSync(): String {
        // JSI 同步直调运行在 JS 引擎线程，必须仅做纯内存读取确保 1ms 内返回
        return cachedDigest
    }

    override fun verifyEnvironmentIntegrity(challengeNonce: String, promise: Promise) {
        if (challengeNonce.isBlank()) {
            promise.reject("ERR_INVALID_NONCE", "安全挑战随机数不能为空")
            return
        }
        // 耗时检测必须切换至后台线程池，完成后通过 Promise 异步回调 JS 层
        auditExecutor.execute {
            try {
                val fingerprint = Build.FINGERPRINT.lowercase()
                val isEmulator = fingerprint.contains("generic") || fingerprint.contains("emulator")
                val payload = Arguments.createMap().apply {
                    putBoolean("isRootedOrJailbroken", false)
                    putBoolean("isEmulator", isEmulator)
                    putString("securityPatchLevel", Build.VERSION.SECURITY_PATCH ?: "unknown")
                    putDouble("evaluatedAtMs", System.currentTimeMillis().toDouble())
                }
                promise.resolve(payload)
            } catch (ex: Exception) {
                promise.reject("ERR_AUDIT_FAILED", "原生环境安全核验异常: ${ex.message}", ex)
            }
        }
    }

    override fun clearNativeSecurityCache() {
        cachedDigest = "cleared"
    }

    override fun invalidate() {
        super.invalidate()
        auditExecutor.shutdown()
    }

    companion object {
        const val NAME = "DeviceSecurity"
    }
}

class DeviceSecurityPackage : BaseReactPackage() {

    override fun getModule(name: String, reactContext: ReactApplicationContext): NativeModule? {
        return if (name == DeviceSecurityModule.NAME) {
            DeviceSecurityModule(reactContext)
        } else {
            null
        }
    }

    override fun getReactModuleInfoProvider(): ReactModuleInfoProvider {
        return ReactModuleInfoProvider {
            mapOf(
                DeviceSecurityModule.NAME to ReactModuleInfo(
                    DeviceSecurityModule.NAME,
                    DeviceSecurityModule::class.java.name,
                    false, // canOverrideExistingModule
                    false, // needsEagerInit（保持 false 开启 TurboModule 按需懒加载）
                    false, // isCxxModule
                    true   // isTurboModule
                )
            )
        }
    }
}
```

## 4. JS 业务门面封装与优雅降级保护

### 4.1 统一错误码归一化与跨端门面组件

业务 UI 组件不应直接裸调底层 NativeDeviceSecurity Spec，而应封装一层带平台判断、异常兜底（例如在 Expo Go 沙盒或 Web 预览环境未链接自定义原生二进制时优雅降级）的 TypeScript 服务门面：

```tsx
import React, { useEffect, useState } from 'react'
import { View, Text, StyleSheet, Platform } from 'react-native'
import NativeDeviceSecurity, { IntegrityAuditResult } from './NativeDeviceSecurity'

export async function runDeviceSecurityCheck(nonce: string): Promise<{
  digest: string
  audit: IntegrityAuditResult | null
  errorCode: string | null
}> {
  if (Platform.OS !== 'android' && Platform.OS !== 'ios') {
    return { digest: 'unsupported-platform', audit: null, errorCode: null }
  }
  try {
    const digest = NativeDeviceSecurity.getCachedHardwareDigestSync()
    const audit = await NativeDeviceSecurity.verifyEnvironmentIntegrity(nonce)
    return { digest, audit, errorCode: null }
  } catch (err: unknown) {
    const code =
      typeof err === 'object' && err !== null && 'code' in err
        ? String((err as { code?: unknown }).code)
        : 'ERR_UNKNOWN_NATIVE'
    return { digest: 'unavailable', audit: null, errorCode: code }
  }
}

export function SecurityStatusCard({ challengeNonce }: { challengeNonce: string }) {
  const [summary, setSummary] = useState<string>('正在核验终端运行环境...')

  useEffect(() => {
    let active = true
    runDeviceSecurityCheck(challengeNonce).then((res) => {
      if (!active) return
      if (res.errorCode || !res.audit) {
        setSummary(`环境核验已降级 (${res.errorCode ?? 'N/A'})`)
        return
      }
      const envTag = res.audit.isEmulator ? '模拟器环境' : '真机环境'
      setSummary(`摘要: ${res.digest} | ${envTag} | 补丁: ${res.audit.securityPatchLevel}`)
    })
    return () => {
      active = false
    }
  }, [challengeNonce])

  return (
    <View style={styles.card}>
      <Text style={styles.text}>{summary}</Text>
    </View>
  )
}

const styles = StyleSheet.create({
  card: { padding: 14, borderRadius: 8, backgroundColor: '#EFF6FF' },
  text: { fontSize: 13, color: '#1E3A8A' },
})
```

## 5. 最佳实践与常见反模式

### 5.1 严禁滥用 JSI 同步方法执行阻塞 IO 或遗漏 Promise 单次结算约束

虽然 JSI 赋予了 TurboModules 同步返回值的能力，但同步方法直接运行在 JavaScript 单线程上——一旦在同步方法内读取大文件、查询慢 SQLite 或发起同步 HTTP 请求，整个 React Native 交互响应与动画状态更新将被彻底卡死！此外，原生 Promise 对象只能被 resolve 或 reject 结算一次，重复调用会引发跨端异常，且所有在原生模块内启动的线程池或广播接收器必须在 invalidate() 生命周期钩子中显式销毁（严禁沿用旧版已废弃的 onCatalystInstanceDestroy）。

### 5.2 TurboModules 上线核查清单

- ReactModuleInfo 配置中的 needsEagerInit 务必设为 false，保留 TurboModules 首次按需懒加载优势，避免退化回旧架构启动阻塞。
- 向 JS 层 reject 错误时统一传入明确的英文大写业务错误码（如 ERR_BIOMETRIC_LOCKED），方便前端按 code 分支国际化提示，而非依赖脆弱的异常文本正则匹配。
- 修改 Native<Name>.ts 中的方法签名后，必须重新触发 Android Gradle generateCodegenArtifactsFromSchema 与 iOS pod install，确保原生层生成的抽象基类与 TS 契约保持 100% 同步。
