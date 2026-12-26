# Android Retrofit 与 OkHttp 企业级网络层指南

> 最后更新：2026 年 5 月 | 基于 Retrofit 2.11.x + OkHttp 4.12.x + Java 17

## 1. 网络层分层设计与连接池机制

### 1.1 OkHttpClient 单例复用与超时预算

在 Android 生产应用中，Retrofit 负责将 RESTful HTTP 契约映射为类型安全的 Java/Kotlin 接口，而真正的 TCP/TLS 握手、HTTP/2 多路复用连接池（ConnectionPool）、Gzip 透明压缩与拦截器链全部由底层 OkHttpClient 承担。全应用必须共享同一个 OkHttpClient 单例（或通过 newBuilder 派生共享连接池的子客户端），以便复用存活 Keep-Alive 套接字并共享 Dispatcher 并发队列。

超时预算不可仅依赖默认值，应按阶段精细划分：
- connectTimeout（建议 10 秒）：覆盖 DNS 解析后的 TCP 三次握手耗时。
- readTimeout（建议 15 至 30 秒）：覆盖服务端处理并返回响应字节流的最大空闲间隔；针对大模型流式生成或大报表导出接口可通过动态 Header 单独放宽。
- writeTimeout（建议 15 至 30 秒）：覆盖客户端上传请求体或附件流的分片发送耗时。
- callTimeout（按需配置，如 45 秒）：约束从发起请求到完整读完响应体的端到端总墙钟上限。

### 1.2 序列化转换器选型对比

为 Retrofit 配置 Converter.Factory 时，主流 JSON 引擎在反射开销、空安全与包体积上的权衡如下：

| 转换器方案 | 核心解析机制 | 默认值与空安全防护 | 方法数与体积开销 | 适用工程建议 |
| :--- | :--- | :--- | :--- | :--- |
| Moshi（推荐 Java/混合） | 基于 Okio 流缓冲与编译期代码生成 Adapter | 强校验，拒绝把非法 null 静默塞入非空字段 | 轻量，天然复用 OkHttp 底层 Okio 缓冲区 | Java 17 与 Java/Kotlin 混合工程首选 |
| Kotlinx Serialization | Kotlin 编译器插件直接生成零反射序列化字节码 | 极强，原生识别 Kotlin 语言级默认参数与非空类型 | 极小，零运行时反射开销 | 纯 Kotlin 现代 Android 工程首选 |
| Gson（传统存量） | 纯运行时 Java 反射（无官方 Kotlin 空安全感知） | 弱，后端返回 null 可能绕过构造函数注入非空字段致后续 NPE | 轻，但大 JSON 解析吞吐与内存分配逊于Okio | 仅建议存量老项目维持兼容，新模块谨慎引入 |

## 2. 声明式 REST 接口与多形态请求建模

### 2.1 路径参数、查询映射、JSON 请求体与 Multipart 上传

定义 Retrofit 接口时，路径占位符统一使用 @Path，可选分页筛选条件使用 @Query 或 @QueryMap，文件流上传必须结合 @Multipart 与 MultipartBody.Part（切忌将几十 MB 文件先一次性读入 Base64 字符串撑爆 JVM 堆内存）：

```java
package com.devknowledge.network.api;

import java.util.List;
import java.util.Map;

import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import retrofit2.Call;
import retrofit2.http.Body;
import retrofit2.http.DELETE;
import retrofit2.http.GET;
import retrofit2.http.Header;
import retrofit2.http.Multipart;
import retrofit2.http.POST;
import retrofit2.http.Part;
import retrofit2.http.Path;
import retrofit2.http.Query;
import retrofit2.http.QueryMap;

public interface DocumentApiService {

    record DocumentSummaryDto(String id, String title, String fileType, int chunkCount) {}

    record CreateKbRequest(String name, String description, String embeddingModel) {}

    record KbCreatedDto(String kbId, String status) {}

    @GET("api/kbs/{kbId}/documents")
    Call<List<DocumentSummaryDto>> listDocuments(
            @Path("kbId") String kbId,
            @Query("page") int page,
            @Query("size") int size,
            @QueryMap Map<String, String> filters
    );

    @POST("api/kbs")
    Call<KbCreatedDto> createKnowledgeBase(
            @Header("X-Idempotency-Key") String idempotencyKey,
            @Body CreateKbRequest request
    );

    @Multipart
    @POST("api/kbs/{kbId}/documents/upload")
    Call<DocumentSummaryDto> uploadDocument(
            @Path("kbId") String kbId,
            @Part("category") RequestBody categoryText,
            @Part MultipartBody.Part filePart
    );

    @DELETE("api/kbs/{kbId}/documents/{docId}")
    Call<Void> deleteDocument(
            @Path("kbId") String kbId,
            @Path("docId") String docId
    );
}
```

## 3. OkHttp 拦截器链与统一鉴权脱敏

### 3.1 应用拦截器、敏感头脱敏与客户端工厂

OkHttp 区分两类拦截器：Application Interceptor（addInterceptor）每次业务调用固定执行一次，适合注入全局 Authorization Bearer 令牌与追踪头 X-Request-Id；Network Interceptor（addNetworkInterceptor）贴近物理线路，会观察到 302 重定向与自动重试细节。挂载 HttpLoggingInterceptor 时，必须在构建期调用 redactHeader 剥离 Authorization 与 Cookie，并在 Release 构建强制降级为 Level.NONE，彻底杜绝用户凭据落入系统 Logcat：

```java
package com.devknowledge.network.client;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.logging.HttpLoggingInterceptor;
import retrofit2.Converter;
import retrofit2.Retrofit;

public final class NetworkClientFactory {

    private NetworkClientFactory() {}

    public static final class BearerAuthInterceptor implements Interceptor {
        private final Supplier<String> accessTokenProvider;

        public BearerAuthInterceptor(@NonNull Supplier<String> accessTokenProvider) {
            this.accessTokenProvider = accessTokenProvider;
        }

        @NonNull
        @Override
        public Response intercept(@NonNull Chain chain) throws IOException {
            Request original = chain.request();
            Request.Builder builder = original.newBuilder()
                    .header("Accept", "application/json")
                    .header("X-Request-Id", UUID.randomUUID().toString());

            String token = accessTokenProvider.get();
            if (token != null && !token.isBlank() && original.header("Authorization") == null) {
                builder.header("Authorization", "Bearer " + token.trim());
            }
            return chain.proceed(builder.build());
        }
    }

    public static OkHttpClient createSharedOkHttpClient(
            @NonNull Supplier<String> tokenProvider,
            boolean isDebugBuild) {
        HttpLoggingInterceptor logging = new HttpLoggingInterceptor();
        // 强制脱敏鉴权敏感头，即便在线下调试期也不输出明文密钥
        logging.redactHeader("Authorization");
        logging.redactHeader("Cookie");
        logging.setLevel(isDebugBuild
                ? HttpLoggingInterceptor.Level.HEADERS
                : HttpLoggingInterceptor.Level.NONE);

        return new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .addInterceptor(new BearerAuthInterceptor(tokenProvider))
                .addInterceptor(logging)
                .build();
    }

    public static Retrofit createRetrofit(
            @NonNull String baseUrl,
            @NonNull OkHttpClient sharedClient,
            @NonNull Converter.Factory converterFactory) {
        if (!baseUrl.endsWith("/")) {
            throw new IllegalArgumentException("Retrofit baseUrl 必须以斜杠 / 结尾: " + baseUrl);
        }
        return new Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(sharedClient)
                .addConverterFactory(converterFactory)
                .build();
    }
}
```

## 4. 统一错误分类与安全响应解包

### 4.1 区分 HTTP 非 2xx 状态码与底层网络 IO 异常

Retrofit 有一处极易踩坑的行为：当服务端返回 401、403、429 或 500 等非 2xx 状态码时，仍然会进入 onResponse（或正常返回 Response 对象）而非走异常分支！调用方必须显式检查 response.isSuccessful()，并在读取失败分支的 response.errorBody() 时使用 try-with-resources 确保底层缓冲流及时关闭防泄漏：

```java
package com.devknowledge.network.result;

import java.io.IOException;
import java.net.SocketTimeoutException;

import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.Response;

public sealed interface NetworkResult<T> {

    record Success<T>(T data, int httpCode) implements NetworkResult<T> {}

    record HttpError<T>(int httpCode, String errorPayload) implements NetworkResult<T> {}

    record TransportError<T>(boolean isTimeout, String message) implements NetworkResult<T> {}

    static <T> NetworkResult<T> executeSafely(Call<T> call) {
        try {
            Response<T> response = call.execute();
            if (response.isSuccessful()) {
                return new Success<>(response.body(), response.code());
            }
            String errText = "";
            try (ResponseBody errorBody = response.errorBody()) {
                if (errorBody != null) {
                    errText = errorBody.string();
                }
            }
            return new HttpError<>(response.code(), errText);
        } catch (SocketTimeoutException timeoutEx) {
            return new TransportError<>(true, "请求超时，请稍后重试");
        } catch (IOException ioEx) {
            return new TransportError<>(false, "网络连接异常: " + ioEx.getMessage());
        }
    }
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁按次新建 OkHttpClient 或在相对路径前误加斜杠

在 Repository 方法内每次请求都执行 new OkHttpClient() 会创建独立的线程池与空闲连接池，高频请求数分钟内即可耗尽系统文件描述符（Too many open files）引发进程闪退。此外，当 baseUrl 包含上下文子路径（如 https://gw.example.com/v2/）时，接口注解中的路径若以斜杠 / 开头（如 @GET("/users")），Retrofit 会直接丢弃 /v2/ 子路径回退到域名根路径。

```java
package com.devknowledge.network.antipattern;

import okhttp3.OkHttpClient;
import retrofit2.Call;
import retrofit2.Retrofit;
import retrofit2.http.GET;

public final class RetrofitAntiPatternExamples {

    interface BadEndpointApi {
        // ❌ 反模式 1：前导斜杠 / 会把 baseUrl 中的 /api/v1/ 子目录直接抹掉
        @GET("/kbs/list")
        Call<Object> listWrongPath();

        // ✅ 最佳实践：使用不带前导斜杠的相对路径，配合以 / 结尾的 baseUrl
        @GET("kbs/list")
        Call<Object> listCorrectPath();
    }

    // ❌ 反模式 2：每次发请求都重新 new OkHttpClient 和 Retrofit，导致连接池失效与线程泄漏
    public BadEndpointApi createPerRequestClientBad(String baseUrl) {
        OkHttpClient leakedClient = new OkHttpClient();
        return new Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(leakedClient)
                .build()
                .create(BadEndpointApi.class);
    }
}
```

### 5.2 企业级网络稳定性核查清单

- 令牌过期 401 自动刷新应优先实现 OkHttp 的 Authenticator 接口并加同步锁防并发惊群刷新，而非在普通拦截器里盲目无限递归重试（必须限制重试深度上限防死循环）。
- 非幂等的 POST 创建操作在弱网超时情况下严禁配置无脑自动重试，若业务确实需要重试，客户端必须生成并在请求头携带稳定的 X-Idempotency-Key。
- 调试大文件上传或 SSE 流式接口时切勿挂载 Level.BODY 日志拦截器，否则拦截器会把整段流式响应全部缓存在内存中，既阻塞首字到达又极易触发 OutOfMemoryError。
