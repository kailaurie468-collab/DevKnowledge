package com.devknowledge.service.ai;

import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.TokenCounterService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OpenAiCompatibleAdapter 单元测试
 * 覆盖：streamCompletion 流式提取 delta.content、缺 usage 兼容、空 tools 不发空数组、
 * 以及 OutboundUrlValidator 拦截私网/环回/云元数据 SSRF。
 */
@DisplayName("OpenAiCompatibleAdapter - 流式协议与 SSRF 防护")
class OpenAiCompatibleAdapterTest {

    private HttpServer mockServer;
    private String localBaseUrl;
    private OpenAiCompatibleAdapter localWhitelistedAdapter;

    @BeforeEach
    void setUp() throws Exception {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        localBaseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1";
        // 本地流式协议测试仅显式白名单放行 127.0.0.1
        localWhitelistedAdapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    private UserAiConfig buildConfig(String baseUrl) {
        UserAiConfig cfg = new UserAiConfig();
        cfg.setProvider("openai");
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey("sk-unit-test-key");
        cfg.setModel("gpt-4o-mini");
        cfg.setMaxTokens(256);
        return cfg;
    }

    // ==================== 1. streamCompletion 流式文本恢复 ====================

    @Nested
    @DisplayName("streamCompletion - 流式 delta.content 提取与缺 usage 兼容")
    class StreamCompletionTests {

        @Test
        @DisplayName("正常流式输出多段 delta.content（含空格分片与末尾 usage 分片），不再误返回 total_tokens")
        void streamsDeltaContentInsteadOfUsageTokens() {
            String sseBody = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\" \"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Wiki 图谱\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":5,\"total_tokens\":17}}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            List<String> parts = localWhitelistedAdapter
                    .streamCompletion("system", "say hello", buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(parts).containsExactly("Hello", " ", "Wiki 图谱");
            assertThat(String.join("", parts)).isEqualTo("Hello Wiki 图谱");
        }

        @Test
        @DisplayName("服务端不返回 usage 字段时正常输出文本且 AiConfigService.testConfig 测试通过")
        void compatibleWithEndpointsWithoutUsageField() {
            String sseWithoutUsage = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseWithoutUsage.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            // 1. 直接调用 streamCompletion 验证不抛 NoSuchElementException
            List<String> parts = localWhitelistedAdapter
                    .streamCompletion("sys", "ping", buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));
            assertThat(parts).containsExactly("OK");

            // 2. 通过 AiConfigService.testConfig 验证无 usage 服务端点连通性测试成功
            EncryptionService encryptionService = new EncryptionService("unit-test-aes-master-key-32bytes!");
            UserAiConfig storedEntity = buildConfig(localBaseUrl);
            storedEntity.setId(UUID.randomUUID());
            UUID userId = UUID.randomUUID();
            storedEntity.setUserId(userId);
            storedEntity.setIsActive(true);
            storedEntity.setApiKey(encryptionService.encrypt("sk-plain-test-key"));

            UserAiConfigMapper mapper = mock(UserAiConfigMapper.class);
            when(mapper.selectOne(any())).thenReturn(storedEntity);

            AiProviderFactory factory = new AiProviderFactory(List.of(localWhitelistedAdapter));
            AiConfigService aiConfigService = new AiConfigService(mapper, factory, encryptionService);

            AiConfigResponse.TestResult testResult = aiConfigService.testConfig(userId)
                    .block(Duration.ofSeconds(3));

            assertThat(testResult).isNotNull();
            assertThat(testResult.isSuccess()).isTrue();
            assertThat(testResult.getMessage()).contains("连接成功");
        }

        @Test
        @DisplayName("streamWithTools 在 tools 为空时不发送空 tools 数组，有工具时正确聚合分片 tool_calls")
        void streamWithToolsOmitsEmptyToolsAndAggregatesToolCalls() {
            AtomicReference<String> lastRequestBody = new AtomicReference<>();
            String sseToolCall = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"先查库\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"search_kb\",\"arguments\":\"{\\\"qu\"}}]}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"ery\\\":\\\"react\\\"}\"}}]}}]}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                lastRequestBody.set(reqBody);
                byte[] bytes = sseToolCall.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            // 传空 tools 列表：请求体中不应包含 "tools":[]
            List<AiChunk> chunks = localWhitelistedAdapter
                    .streamWithTools(
                            "sys",
                            List.of(new AiProviderAdapter.ChatMessage("user", "hi")),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(lastRequestBody.get()).doesNotContain("\"tools\"");
            assertThat(chunks).hasSize(1);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.TOOL_CALL);
            assertThat(chunks.get(0).getFunctionName()).isEqualTo("search_kb");
            assertThat(chunks.get(0).getArguments()).isEqualTo("{\"query\":\"react\"}");
            assertThat(chunks.get(0).getReasoningContent()).isEqualTo("先查库");
        }

        @Test
        @DisplayName("streamWithTools 在上游返回 finish_reason=length 时发出 WARNING 截断告警块")
        void streamWithToolsEmitsWarningWhenTruncatedByLength() {
            String sseTruncated = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"const a = 1;\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"length\"}]}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseTruncated.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            List<AiChunk> chunks = localWhitelistedAdapter
                    .streamWithTools(
                            "sys",
                            List.of(new AiProviderAdapter.ChatMessage("user", "write long code")),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.TEXT);
            assertThat(chunks.get(0).getContent()).isEqualTo("const a = 1;");
            assertThat(chunks.get(1).getType()).isEqualTo(AiChunkType.WARNING);
            assertThat(chunks.get(1).getContent()).contains("finish_reason=length");
        }

        @Test
        @DisplayName("上游发完 data: [DONE] 后即使不关闭连接也立即结束流，且正文包含 [DONE] 文本不会误中断")
        void terminatesImmediatelyOnDoneMarkerEvenWhenServerKeepsConnectionOpen() {
            java.util.concurrent.CountDownLatch holdLatch = new java.util.concurrent.CountDownLatch(1);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0); // chunked encoding，不关闭连接模拟 Keep-Alive/代理延迟关流
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"literal [DONE] text\"}}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\" still going\"}}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    // 刻意挂住服务端连接 5 秒，验证客户端在收到 [DONE] 后立刻完成而不死等
                    holdLatch.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            mockServer.start();

            try {
                List<AiChunk> chunks = localWhitelistedAdapter
                        .streamWithTools(
                                "sys",
                                List.of(new AiProviderAdapter.ChatMessage("user", "test done")),
                                List.of(),
                                buildConfig(localBaseUrl))
                        .collectList()
                        .block(Duration.ofSeconds(2));

                assertThat(chunks).extracting(AiChunk::getContent)
                        .containsExactly("literal [DONE] text", " still going");
            } finally {
                holdLatch.countDown();
            }
        }

        @Test
        @DisplayName("上游流式响应静默挂死超过空闲超时时，主动抛出明确超时异常而不无限等待")
        void failsFastWithClearErrorWhenStreamIdlesOut() {
            java.util.concurrent.CountDownLatch holdLatch = new java.util.concurrent.CountDownLatch(1);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"half\"}}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    holdLatch.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            mockServer.start();

            OpenAiCompatibleAdapter shortTimeoutAdapter = new OpenAiCompatibleAdapter(
                    new OutboundUrlValidator("127.0.0.1"),
                    Duration.ofMillis(350));

            try {
                assertThatThrownBy(() -> shortTimeoutAdapter
                        .streamWithTools(
                                "sys",
                                List.of(new AiProviderAdapter.ChatMessage("user", "hang")),
                                List.of(),
                                buildConfig(localBaseUrl))
                        .collectList()
                        .block(Duration.ofSeconds(3)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("流式响应空闲超时");
            } finally {
                holdLatch.countDown();
            }
        }
    }

    // ==================== 2. stream_options usage 采集、400 自动回退与 JTokkit 兜底 ====================

    @Nested
    @DisplayName("Token Usage 采集 - stream_options 解析、400 回退与 JTokkit 兜底")
    class StreamUsageCaptureTests {

        @Test
        @DisplayName("streamCompletion 携带 stream_options.include_usage 并精准解析 prompt/completion/total/cached_tokens")
        void streamCompletionSendsStreamOptionsAndCapturesRealUsage() {
            AtomicReference<String> requestBody = new AtomicReference<>();
            String sseBody = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"世界\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":64,\"completion_tokens\":18,\"total_tokens\":82,\"prompt_tokens_details\":{\"cached_tokens\":32}}}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = sseBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            AtomicReference<LlmUsageCapture.UsageSnapshot> callbackUsage = new AtomicReference<>();
            LlmUsageCapture contextCapture = new LlmUsageCapture();

            List<String> parts = localWhitelistedAdapter
                    .streamCompletion("system prompt", "user prompt", buildConfig(localBaseUrl), callbackUsage::set)
                    .contextWrite(LlmUsageCapture.attach(contextCapture))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(parts).containsExactly("你好", "世界");
            assertThat(requestBody.get()).contains("\"stream_options\"").contains("\"include_usage\":true");

            assertThat(callbackUsage.get()).isNotNull();
            assertThat(callbackUsage.get().promptTokens()).isEqualTo(64);
            assertThat(callbackUsage.get().completionTokens()).isEqualTo(18);
            assertThat(callbackUsage.get().totalTokens()).isEqualTo(82);
            assertThat(callbackUsage.get().cachedTokens()).isEqualTo(32);
            assertThat(callbackUsage.get().estimated()).isFalse();

            LlmUsageCapture.UsageSnapshot resolved = contextCapture.resolve(
                    new TokenCounterService(), "gpt-4o-mini", "system prompt", "user prompt", "你好世界");
            assertThat(resolved.totalTokens()).isEqualTo(82);
            assertThat(resolved.cachedTokens()).isEqualTo(32);
            assertThat(resolved.estimated()).isFalse();
        }

        @Test
        @DisplayName("上游返回 HTTP 400 且报错含 stream_options 时，自动剥离 stream_options 重试一次并由 JTokkit 兜底估算")
        void retriesOnceWithoutStreamOptionsOn400AndFallsBackToJtokkit() {
            List<String> seenBodies = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger attempts = new AtomicInteger(0);
            String sseFallback = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"兼容回退成功\"}}]}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                seenBodies.add(body);
                int attempt = attempts.incrementAndGet();
                if (attempt == 1 && body.contains("stream_options")) {
                    byte[] err = "{\"error\":{\"message\":\"Unrecognized request argument supplied: stream_options\"}}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(400, err.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(err);
                    }
                    return;
                }
                byte[] bytes = sseFallback.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            AtomicReference<LlmUsageCapture.UsageSnapshot> callbackUsage = new AtomicReference<>();
            LlmUsageCapture contextCapture = new LlmUsageCapture();

            List<String> parts = localWhitelistedAdapter
                    .streamCompletion("你是助手", "测试回退", buildConfig(localBaseUrl), callbackUsage::set)
                    .contextWrite(LlmUsageCapture.attach(contextCapture))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(attempts.get()).isEqualTo(2);
            assertThat(seenBodies).hasSize(2);
            assertThat(seenBodies.get(0)).contains("\"stream_options\"");
            assertThat(seenBodies.get(1)).doesNotContain("\"stream_options\"");
            assertThat(parts).containsExactly("兼容回退成功");
            assertThat(callbackUsage.get()).isNull();

            // 无上游 usage 时，调用方通过 TokenCounterService 兜底并标记 estimated=true
            LlmUsageCapture.UsageSnapshot resolved = contextCapture.resolve(
                    new TokenCounterService(), "gpt-4o-mini", "你是助手", "测试回退", "兼容回退成功");
            assertThat(resolved.estimated()).isTrue();
            assertThat(resolved.promptTokens()).isGreaterThan(0);
            assertThat(resolved.completionTokens()).isGreaterThan(0);
            assertThat(resolved.totalTokens()).isEqualTo(resolved.promptTokens() + resolved.completionTokens());
        }

        @Test
        @DisplayName("streamWithTools 在遇到 stream_options 400 时同样自动回退重试，非 stream_options 的 400 不触发重试")
        void streamWithToolsRetriesOnlyForStreamOptions400() {
            AtomicInteger attempts = new AtomicInteger(0);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                attempts.incrementAndGet();
                byte[] err = "{\"error\":{\"message\":\"Invalid model specified\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
            });
            mockServer.start();

            assertThatThrownBy(() -> localWhitelistedAdapter
                    .streamWithTools(
                            "sys",
                            List.of(new AiProviderAdapter.ChatMessage("user", "hello", null, null)),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(WebClientResponseException.BadRequest.class);

            assertThat(attempts.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("streamWithTools 正确解析末尾 usage（含 DeepSeek prompt_cache_hit_tokens）并与工具调用共存")
        void streamWithToolsCapturesUsageAlongsideToolCalls() {
            String sseBody = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"search_kb\",\"arguments\":\"{\\\"query\\\":\\\"jtokkit\\\"}\"}}]}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":140,\"completion_tokens\":30,\"total_tokens\":170,\"prompt_cache_hit_tokens\":24}}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            LlmUsageCapture capture = new LlmUsageCapture();
            List<AiChunk> chunks = localWhitelistedAdapter
                    .streamWithTools(
                            "sys",
                            List.of(new AiProviderAdapter.ChatMessage("user", "查一下 jtokkit", null, null)),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .contextWrite(LlmUsageCapture.attach(capture))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).hasSize(1);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.TOOL_CALL);
            assertThat(chunks.get(0).getFunctionName()).isEqualTo("search_kb");

            LlmUsageCapture.UsageSnapshot resolved = capture.resolve(
                    new TokenCounterService(), "deepseek-chat", "sys", "查一下 jtokkit", "");
            assertThat(resolved.estimated()).isFalse();
            assertThat(resolved.promptTokens()).isEqualTo(140);
            assertThat(resolved.completionTokens()).isEqualTo(30);
            assertThat(resolved.totalTokens()).isEqualTo(170);
            assertThat(resolved.cachedTokens()).isEqualTo(24);
        }
    }

    // ==================== 3. OutboundUrlValidator SSRF 拦截 ====================

    @Nested
    @DisplayName("SSRF 防护 - OutboundUrlValidator 拦截受限地址")
    class SsrfValidationTests {

        private final OpenAiCompatibleAdapter strictAdapter =
                new OpenAiCompatibleAdapter(new OutboundUrlValidator(""));

        @ParameterizedTest
        @ValueSource(strings = {
                "http://127.0.0.1:11434/v1",
                "http://10.0.0.8:8080/v1",
                "http://172.16.5.4/v1",
                "http://192.168.1.100:8000/v1",
                "http://169.254.169.254/latest/meta-data",
                "http://100.100.100.200/latest/meta-data",
                "http://[::1]:11434/v1",
                "file:///etc/passwd",
                "ftp://api.openai.com/v1"
        })
        @DisplayName("streamCompletion 与 streamWithTools 均拦截环回、私网、云元数据与非法协议地址")
        void blocksPrivateLoopbackMetadataAndInvalidSchemeUrls(String forbiddenUrl) {
            UserAiConfig badConfig = buildConfig(forbiddenUrl);

            assertThatThrownBy(() -> strictAdapter
                    .streamCompletion("sys", "hi", badConfig)
                    .collectList()
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(IllegalArgumentException.class);

            assertThatThrownBy(() -> strictAdapter
                    .streamWithTools("sys", List.of(), List.of(), badConfig)
                    .collectList()
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
