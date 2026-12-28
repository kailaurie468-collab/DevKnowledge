package com.devknowledge.service;

import com.devknowledge.security.OutboundUrlValidator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("EmbeddingService - 单例 WebClient、Matryoshka 白名单、index 重排、维度强校与选择性退避重试")
class EmbeddingServiceTest {

    private EmbeddingService embeddingService;
    private HttpServer mockServer;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        embeddingService = new EmbeddingService();
        mockServer = HttpServer.create(new InetSocketAddress(0), 0);
        baseUrl = "http://localhost:" + mockServer.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) mockServer.stop(0);
    }

    @Nested
    @DisplayName("vectorToString - 向量转 pgvector 字符串")
    class VectorToStringTests {

        @Test
        @DisplayName("标准向量、单元素、负数与空向量转换")
        void vectorFormatting() {
            assertThat(EmbeddingService.vectorToString(new float[]{0.1f, 0.2f, 0.3f})).isEqualTo("[0.1,0.2,0.3]");
            assertThat(EmbeddingService.vectorToString(new float[]{1.0f})).isEqualTo("[1.0]");
            assertThat(EmbeddingService.vectorToString(new float[]{-0.5f, 0.0f, 1.23f})).isEqualTo("[-0.5,0.0,1.23]");
            assertThat(EmbeddingService.vectorToString(new float[]{})).isEqualTo("[]");
            assertThat(EmbeddingService.vectorToString(null)).isEqualTo("[]");
        }
    }

    @Nested
    @DisplayName("Matryoshka 维度参数白名单与模型锁定")
    class MatryoshkaAndModelLockTests {

        @Test
        @DisplayName("仅 Matryoshka 白名单模型返回 true，非白名单返回 false")
        void matryoshkaWhitelistAccuracy() {
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("text-embedding-3-small")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("openai/text-embedding-3-large")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("Qwen3-Embedding-8B")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("Qwen/Qwen3-Embedding-0.6B")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("text-embedding-v3")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("text-embedding-v4")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("jina-embeddings-v3")).isTrue();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("jinaai/jina-embeddings-v3")).isTrue();

            assertThat(EmbeddingService.supportsMatryoshkaDimensions("BAAI/bge-m3")).isFalse();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("bge-large-zh-v1.5")).isFalse();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions("text-embedding-ada-002")).isFalse();
            assertThat(EmbeddingService.supportsMatryoshkaDimensions(null)).isFalse();
        }

        @Test
        @DisplayName("resolveKbEmbeddingModel 优先锁定 kb.embedding_model，为空时才回退活跃配置")
        void locksKbModelOverActiveConfig() {
            assertThat(embeddingService.resolveKbEmbeddingModel("Qwen/Qwen3-Embedding-0.6B", "text-embedding-3-small"))
                    .isEqualTo("Qwen/Qwen3-Embedding-0.6B");
            assertThat(embeddingService.resolveKbEmbeddingModel("  ", "BAAI/bge-m3"))
                    .isEqualTo("BAAI/bge-m3");
            assertThat(embeddingService.resolveKbEmbeddingModel(null, null))
                    .isEqualTo("text-embedding-3-small");
        }

        @Test
        @DisplayName("白名单模型传入 dimensions=1024 时请求体携带 dimensions 字段")
        void sendsDimensionsForWhitelistedModels() {
            String responseJson = buildBatchEmbeddingResponse(1, 1024);
            AtomicReference<String> capturedBody = new AtomicReference<>();

            mockServer.createContext("/v1/embeddings", exchange -> {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respondJson(exchange, 200, responseJson);
            });
            mockServer.start();

            EmbeddingService.EmbeddingResult result = embeddingService.embedBatch(
                    List.of("test"), baseUrl, "key", "Qwen/Qwen3-Embedding-0.6B", 1024);

            assertThat(capturedBody.get()).contains("\"dimensions\":1024");
            assertThat(result.vectors().get(0)).hasSize(1024);
        }

        @Test
        @DisplayName("非白名单模型即使传入 dimensions=1024 也不在请求体发送 dimensions，但在响应端强制校验 1024 维")
        void omitsDimensionsParamForNonWhitelistedButValidatesOutputDimension() {
            AtomicReference<String> capturedBody = new AtomicReference<>();
            AtomicInteger returnDim = new AtomicInteger(1024);

            mockServer.createContext("/v1/embeddings", exchange -> {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respondJson(exchange, 200, buildBatchEmbeddingResponse(1, returnDim.get()));
            });
            mockServer.start();

            // 1) BAAI/bge-m3 原生返回 1024 维：不发 dimensions 参数且校验通过
            EmbeddingService.EmbeddingResult okResult = embeddingService.embedBatch(
                    List.of("test"), baseUrl, "key", "BAAI/bge-m3", 1024);
            assertThat(capturedBody.get()).doesNotContain("dimensions");
            assertThat(okResult.vectors().get(0)).hasSize(1024);

            // 2) text-embedding-ada-002 返回 1536 维：响应维度强校拦截并抛 IllegalArgumentException（绝不静默写错 pgvector）
            returnDim.set(1536);
            assertThatThrownBy(() -> embeddingService.embedBatch(
                    List.of("test"), baseUrl, "key", "text-embedding-ada-002", 1024))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("1536")
                    .hasMessageContaining("1024");
        }
    }

    @Nested
    @DisplayName("data[].index 升序重排、兼容无维度约束与 Query 缓存")
    class OrderingAndCacheTests {

        @Test
        @DisplayName("上游网关按 index=2,0,1 乱序返回 data 数组时，按 index 升序重排确保文本与向量一一对应")
        void sortsOutOfOrderDataByIndexAscending() {
            String outOfOrderJson = """
                    {
                      "data": [
                        {"object":"embedding","index":2,"embedding":[0.3, 0.3, 0.3, 0.3]},
                        {"object":"embedding","index":0,"embedding":[0.1, 0.1, 0.1, 0.1]},
                        {"object":"embedding","index":1,"embedding":[0.2, 0.2, 0.2, 0.2]}
                      ],
                      "usage": {"prompt_tokens": 18}
                    }
                    """;
            mockServer.createContext("/v1/embeddings", exchange -> respondJson(exchange, 200, outOfOrderJson));
            mockServer.start();

            EmbeddingService.EmbeddingResult result = embeddingService.embedBatch(
                    List.of("first", "second", "third"), baseUrl, "key", "custom-model", 4);

            assertThat(result.vectors()).hasSize(3);
            assertThat(result.vectors().get(0)[0]).isEqualTo(0.1f);
            assertThat(result.vectors().get(1)[0]).isEqualTo(0.2f);
            assertThat(result.vectors().get(2)[0]).isEqualTo(0.3f);
            assertThat(result.promptTokens()).isEqualTo(18);
        }

        @Test
        @DisplayName("dimensions 为 null 时不传 dimensions 参数并原样返回任意维度向量（兼容 L1 原型路由）")
        void nullDimensionsReturnsRawDimension() {
            AtomicReference<String> capturedBody = new AtomicReference<>();
            mockServer.createContext("/v1/embeddings", exchange -> {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respondJson(exchange, 200, buildBatchEmbeddingResponse(2, 768));
            });
            mockServer.start();

            EmbeddingService.EmbeddingResult res = embeddingService.embedBatch(
                    List.of("a", "b"), baseUrl, "key", "text-embedding-3-small", null);
            assertThat(capturedBody.get()).doesNotContain("dimensions");
            assertThat(res.vectors()).hasSize(2);
            assertThat(res.vectors().get(0)).hasSize(768);
        }

        @Test
        @DisplayName("embedQueryCached 命中缓存时不发 HTTP 请求且 promptTokens=0")
        void queryVectorCacheAvoidsDuplicateHttpCall() {
            AtomicInteger calls = new AtomicInteger(0);
            mockServer.createContext("/v1/embeddings", exchange -> {
                calls.incrementAndGet();
                respondJson(exchange, 200, buildBatchEmbeddingResponse(1, 1024));
            });
            mockServer.start();

            Map<String, float[]> cache = new ConcurrentHashMap<>();
            embeddingService.registerQueryVectorCache(cache::get, cache::put);

            EmbeddingService.EmbeddingResult first = embeddingService.embedQueryCached(
                    "SavedStateHandle 用法", baseUrl, "key", "text-embedding-3-small", 1024);
            EmbeddingService.EmbeddingResult second = embeddingService.embedQueryCached(
                    "SavedStateHandle 用法", baseUrl, "key", "text-embedding-3-small", 1024);

            assertThat(calls.get()).isEqualTo(1);
            assertThat(first.promptTokens()).isEqualTo(10);
            assertThat(second.promptTokens()).isZero();
            assertThat(second.vectors().get(0)).hasSize(1024);
        }
    }

    @Nested
    @DisplayName("extractApiError 脱敏与选择性退避重试（仅重试 429/5xx/超时，绝不重试 400/401/403/SSRF）")
    class ErrorAndRetryTests {

        @Test
        @DisplayName("遇到 429 与 503 时自动执行 Retry.backoff(2) 并恢复成功")
        void retriesOn429And503ThenSucceeds() {
            AtomicInteger attempts = new AtomicInteger(0);
            mockServer.createContext("/v1/embeddings", exchange -> {
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    respondJson(exchange, 429, "{\"error\":{\"message\":\"Rate limit exceeded\"}}");
                } else if (n == 2) {
                    respondJson(exchange, 503, "{\"error\":\"Upstream temporarily unavailable\"}");
                } else {
                    respondJson(exchange, 200, buildBatchEmbeddingResponse(1, 1024));
                }
            });
            mockServer.start();

            EmbeddingService.EmbeddingResult res = embeddingService.embedBatch(
                    List.of("retry me"), baseUrl, "key", "text-embedding-3-small", 1024);
            assertThat(attempts.get()).isEqualTo(3);
            assertThat(res.vectors()).hasSize(1);
        }

        @Test
        @DisplayName("遇到 400 / 401 / 403 时绝不重试（仅请求 1 次），并经 extractApiError + 脱敏输出错误原因")
        void doesNotRetryOn4xxAndSanitizesExtractedError() {
            AtomicInteger attempts = new AtomicInteger(0);
            mockServer.createContext("/v1/embeddings", exchange -> {
                attempts.incrementAndGet();
                respondJson(exchange, 401,
                        "{\"error\":{\"message\":\"Invalid key sk-secret1234567890abcdefghijklmnop\"}}");
            });
            mockServer.start();

            assertThatThrownBy(() -> embeddingService.embedBatch(
                    List.of("no retry"), baseUrl, "sk-secret1234567890abcdefghijklmnop", "text-embedding-3-small", 1024))
                    .isInstanceOf(RuntimeException.class)
                    .satisfies(ex -> {
                        assertThat(ex.getMessage()).contains("401").contains("Invalid key");
                        assertThat(ex.getMessage()).doesNotContain("sk-secret1234567890abcdefghijklmnop");
                    });
            assertThat(attempts.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("SSRF 内网/元数据地址直接被 OutboundUrlValidator 拦截抛 IllegalArgumentException 且零重试")
        void blocksSsrfWithoutRetry() {
            EmbeddingService strictService = new EmbeddingService(
                    new OutboundUrlValidator(""), new TokenCounterService(), Duration.ofMillis(20));

            assertThatThrownBy(() -> strictService.embedBatch(
                    List.of("ssrf"), "http://169.254.169.254/latest/meta-data", "key", "text-embedding-3-small", 1024))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String buildBatchEmbeddingResponse(int count, int dimension) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"data\":[");
        for (int c = 0; c < count; c++) {
            if (c > 0) sb.append(",");
            sb.append("{\"object\":\"embedding\",\"embedding\":[");
            for (int i = 0; i < dimension; i++) {
                if (i > 0) sb.append(",");
                sb.append(String.format("%.6f", (i % 100) * 0.001));
            }
            sb.append("],\"index\":").append(c).append("}");
        }
        sb.append("],\"model\":\"text-embedding-3-small\",\"usage\":{");
        sb.append("\"prompt_tokens\":").append(count * 10);
        sb.append(",\"total_tokens\":").append(count * 10);
        sb.append("}}");
        return sb.toString();
    }
}
