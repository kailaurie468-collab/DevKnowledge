package com.devknowledge.service;

import com.devknowledge.security.OutboundUrlValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("RerankerService - 单例 WebClient、4s 硬超时、1024t 护头截断与缓存")
class RerankerServiceTest {

    private RerankerService rerankerService;
    private TokenCounterService tokenCounterService;
    private HttpServer mockServer;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        tokenCounterService = new TokenCounterService();
        rerankerService = new RerankerService();
        mockServer = HttpServer.create(new InetSocketAddress(0), 0);
        baseUrl = "http://localhost:" + mockServer.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) mockServer.stop(0);
    }

    @Nested
    @DisplayName("rerank - 精排调用、1024t 护头截断与乱序归一化")
    class RerankTests {

        @Test
        @DisplayName("正常精排：即使上游未按分数排序且含越界 index，仍严格过滤越界并按相关性降序返回")
        void successfulRerankAndSortsDescending() {
            String responseJson = """
                    {
                      "results": [
                        {"index": 2, "relevance_score": 0.31},
                        {"index": 99, "relevance_score": 0.99},
                        {"index": 0, "relevance_score": 0.95},
                        {"index": 1, "relevance_score": 0.72}
                      ]
                    }
                    """;

            mockServer.createContext("/v1/rerank", exchange -> respondJson(exchange, 200, responseJson));
            mockServer.start();

            List<RerankerService.RerankResult> results = rerankerService.rerank(
                    "如何配置 JWT 认证",
                    List.of("JwtTokenProvider 使用 HMAC-SHA256 签名...",
                            "Spring Security 配置类放行公开接口...",
                            "数据库迁移脚本说明..."),
                    baseUrl, "test-api-key", "Qwen/Qwen3-Reranker-0.6B", 3);

            assertThat(results).hasSize(3);
            assertThat(results.get(0)).isEqualTo(new RerankerService.RerankResult(0, 0.95));
            assertThat(results.get(1)).isEqualTo(new RerankerService.RerankResult(1, 0.72));
            assertThat(results.get(2)).isEqualTo(new RerankerService.RerankResult(2, 0.31));
        }

        @Test
        @DisplayName("超长候选切片按 JTokkit 1024 Tokens 护头截断，完整保留块首面包屑前缀")
        void truncatesLongCandidateDocumentsTo1024TokensPreservingBreadcrumbHeader() throws Exception {
            AtomicReference<String> capturedBody = new AtomicReference<>();
            mockServer.createContext("/v1/rerank", exchange -> {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respondJson(exchange, 200, buildRerankResponse(new double[]{0.89}));
            });
            mockServer.start();

            String breadcrumb = "android-viewmodel.md > Jetpack 架构 > SavedStateHandle\n";
            String hugeBody = breadcrumb + "ViewModel state persistence detail token ".repeat(600);
            assertThat(tokenCounterService.countTokens(hugeBody, null)).isGreaterThan(2000);

            rerankerService.rerank("SavedStateHandle", List.of(hugeBody), baseUrl, "key", "Qwen3-Reranker", 1);

            JsonNode reqJson = new ObjectMapper().readTree(capturedBody.get());
            String sentDoc = reqJson.get("documents").get(0).asText();
            assertThat(sentDoc).startsWith("android-viewmodel.md > Jetpack 架构 > SavedStateHandle");
            assertThat(tokenCounterService.countTokens(sentDoc, null))
                    .isLessThanOrEqualTo(RerankerService.MAX_DOCUMENT_TOKENS);
        }

        @Test
        @DisplayName("默认超时常量为 4 秒，且上游响应超时时快速中止不挂死检索线程")
        void enforcesHardTimeout() {
            assertThat(RerankerService.DEFAULT_REQUEST_TIMEOUT).isEqualTo(Duration.ofSeconds(4));

            CountDownLatch releaseLatch = new CountDownLatch(1);
            mockServer.createContext("/v1/rerank", exchange -> {
                try {
                    releaseLatch.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            });
            mockServer.start();

            RerankerService fastTimeoutService = new RerankerService(
                    new OutboundUrlValidator("localhost"), tokenCounterService, Duration.ofMillis(180));

            try {
                assertThatThrownBy(() -> fastTimeoutService.rerank(
                        "query", List.of("doc1"), baseUrl, "key", "model", 1))
                        .isInstanceOf(RuntimeException.class)
                        .hasMessageContaining("超时");
            } finally {
                releaseLatch.countDown();
            }
        }

        @Test
        @DisplayName("空文档或 null 文档列表直接返回空结果；401 返回 API Key 无效；缓存命中零重复 HTTP 请求")
        void handlesEmpty401AndCache() {
            assertThat(rerankerService.rerank("query", List.of(), baseUrl, "key", "model", 5)).isEmpty();
            assertThat(rerankerService.rerank("query", null, baseUrl, "key", "model", 5)).isEmpty();

            AtomicInteger httpCalls = new AtomicInteger(0);
            mockServer.createContext("/v1/rerank", exchange -> {
                int c = httpCalls.incrementAndGet();
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if ("Bearer bad-key".equals(auth)) {
                    respondJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                    return;
                }
                respondJson(exchange, 200, buildRerankResponse(new double[]{0.91 - c * 0.01}));
            });
            mockServer.start();

            assertThatThrownBy(() -> rerankerService.rerank(
                    "query", List.of("doc"), baseUrl, "bad-key", "model", 1))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("API Key 无效");

            Map<String, List<RerankerService.RerankResult>> cache = new ConcurrentHashMap<>();
            rerankerService.registerRerankCache(cache::get, cache::put);

            List<RerankerService.RerankResult> r1 = rerankerService.rerank(
                    "jwt", List.of("doc-a", "doc-b"), baseUrl, "good-key", "Qwen3-Reranker", 2);
            List<RerankerService.RerankResult> r2 = rerankerService.rerank(
                    "jwt", List.of("doc-a", "doc-b"), baseUrl, "good-key", "Qwen3-Reranker", 2);

            assertThat(r1).isEqualTo(r2);
            // 1 次 401 + 1 次首次命中缓存写入，第二次完全走缓存
            assertThat(httpCalls.get()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("testConnection - 连通性测试")
    class TestConnectionTests {

        @Test
        @DisplayName("连通性测试成功返回 true，失败返回 false")
        void connectionCheck() {
            mockServer.createContext("/v1/rerank",
                    exchange -> respondJson(exchange, 200, buildRerankResponse(new double[]{0.5})));
            mockServer.start();

            assertThat(rerankerService.testConnection(baseUrl, "key", "model")).isTrue();
            assertThat(rerankerService.testConnection("http://localhost:1", "key", "model")).isFalse();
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

    private static String buildRerankResponse(double[] scores) {
        StringBuilder sb = new StringBuilder("{\"results\":[");
        for (int i = 0; i < scores.length; i++) {
            if (i > 0) sb.append(",");
            sb.append("{\"index\":").append(i)
              .append(",\"relevance_score\":").append(scores[i]).append("}");
        }
        sb.append("]}");
        return sb.toString();
    }
}
