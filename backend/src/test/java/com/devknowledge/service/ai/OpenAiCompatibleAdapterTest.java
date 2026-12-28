package com.devknowledge.service.ai;

import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.TokenCounterService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Disposable;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.THOUGHT);
            assertThat(chunks.get(0).getContent()).isEqualTo("先查库");
            assertThat(chunks.get(1).getType()).isEqualTo(AiChunkType.TOOL_CALL);
            assertThat(chunks.get(1).getFunctionName()).isEqualTo("search_kb");
            assertThat(chunks.get(1).getArguments()).isEqualTo("{\"query\":\"react\"}");
            assertThat(chunks.get(1).getReasoningContent()).isEqualTo("先查库");
        }

        @Test
        @DisplayName("streamWithTools 实时发射 reasoning_content THOUGHT 块，同帧含 tool_calls 与 content 时不丢文本")
        void streamWithToolsEmitsThoughtAndPreservesSameFrameContentWithToolCalls() {
            String sseBody = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"分析需求，\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"准备查库\"}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"我先帮你检索一下\",\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"search_kb\",\"arguments\":\"{\\\"query\\\":\\\"hooks\\\"}\"}}]}}]}",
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

            List<AiChunk> chunks = localWhitelistedAdapter
                    .streamWithTools(
                            "sys",
                            List.of(new AiProviderAdapter.ChatMessage("user", "react hooks")),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).hasSize(4);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.THOUGHT);
            assertThat(chunks.get(0).getContent()).isEqualTo("分析需求，");
            assertThat(chunks.get(1).getType()).isEqualTo(AiChunkType.THOUGHT);
            assertThat(chunks.get(1).getContent()).isEqualTo("准备查库");
            assertThat(chunks.get(2).getType()).isEqualTo(AiChunkType.TEXT);
            assertThat(chunks.get(2).getContent()).isEqualTo("我先帮你检索一下");
            assertThat(chunks.get(3).getType()).isEqualTo(AiChunkType.TOOL_CALL);
            assertThat(chunks.get(3).getFunctionName()).isEqualTo("search_kb");
            assertThat(chunks.get(3).getReasoningContent()).isEqualTo("分析需求，准备查库");
        }

        @Test
        @DisplayName("上游返回 HTTP 200 且响应体为 {\"error\": ...} 时识别为异常，不再静默空回复")
        void failsWhenUpstreamReturnsHttp200WithErrorBody() {
            String body = "{\"error\":{\"message\":\"insufficient_quota for key Bearer sk-secret-1234567890\"}}";
            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            assertThatThrownBy(() -> localWhitelistedAdapter
                    .streamWithTools(
                            "sys",
                            List.of(new AiProviderAdapter.ChatMessage("user", "hi")),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("上游 AI 返回错误")
                    .hasMessageContaining("insufficient_quota")
                    .hasMessageNotContaining("sk-secret-1234567890");
        }

        @Test
        @DisplayName("outboundUrlValidator.validate 在 boundedElastic 线程执行，绝不阻塞非阻塞调用线程")
        void outboundUrlValidationRunsOnBoundedElasticThread() {
            String sseOk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n";
            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseOk.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            AtomicReference<String> validatorThread = new AtomicReference<>();
            OutboundUrlValidator spyValidator = new OutboundUrlValidator("127.0.0.1") {
                @Override
                public void validate(String rawUrl) {
                    validatorThread.set(Thread.currentThread().getName());
                    super.validate(rawUrl);
                }
            };
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(spyValidator);
            reactor.core.scheduler.Scheduler nonBlocking = reactor.core.scheduler.Schedulers.newParallel("adapter-nb", 1);
            try {
                List<String> out = adapter.streamCompletion("sys", "hi", buildConfig(localBaseUrl))
                        .subscribeOn(nonBlocking)
                        .collectList()
                        .block(Duration.ofSeconds(3));
                assertThat(out).containsExactly("ok");
                assertThat(validatorThread.get()).contains("boundedElastic");
            } finally {
                nonBlocking.dispose();
            }
        }

        @Test
        @DisplayName("AiConfigService.testConfig 报错返回经 SensitiveDataSanitizer 脱敏，不泄露 Bearer/apiKey")
        void aiConfigTestSanitizesErrorMessage() {
            EncryptionService encryptionService = new EncryptionService("unit-test-aes-master-key-32bytes!");
            UUID userId = UUID.randomUUID();
            UserAiConfig storedEntity = buildConfig("https://api.openai.com/v1");
            storedEntity.setId(UUID.randomUUID());
            storedEntity.setUserId(userId);
            storedEntity.setIsActive(true);
            storedEntity.setApiKey(encryptionService.encrypt("sk-plain-test-key"));

            UserAiConfigMapper mapper = mock(UserAiConfigMapper.class);
            when(mapper.selectOne(any())).thenReturn(storedEntity);

            AiProviderAdapter failingAdapter = mock(AiProviderAdapter.class);
            when(failingAdapter.getProviderName()).thenReturn("openai-compatible");
            when(failingAdapter.streamCompletion(any(), any(), any()))
                    .thenReturn(reactor.core.publisher.Flux.error(
                            new RuntimeException("Upstream error with Authorization: Bearer secret-jwt-token-xyz and api_key=my-raw-key")));

            AiConfigService aiConfigService = new AiConfigService(
                    mapper, new AiProviderFactory(List.of(failingAdapter)), encryptionService);
            AiConfigResponse.TestResult result = aiConfigService.testConfig(userId).block(Duration.ofSeconds(3));

            assertThat(result).isNotNull();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage())
                    .doesNotContain("secret-jwt-token-xyz")
                    .doesNotContain("my-raw-key")
                    .contains("[REDACTED]");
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

        @Test
        @DisplayName("上游持续发送 : keep-alive 注释行而不产有效数据帧时，不得重置空闲超时且须快速失败")
        void keepAliveCommentsDoNotResetStreamIdleTimeout() {
            java.util.concurrent.atomic.AtomicBoolean stopKeepAlive = new java.util.concurrent.atomic.AtomicBoolean(false);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"half\"}}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    for (int i = 0; i < 25 && !stopKeepAlive.get(); i++) {
                        Thread.sleep(70);
                        os.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (Exception ignored) {
                    // 客户端主动超时断开连接后写出失败属预期行为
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
                                List.of(new AiProviderAdapter.ChatMessage("user", "keepalive-hang")),
                                List.of(),
                                buildConfig(localBaseUrl))
                        .collectList()
                        .block(Duration.ofSeconds(3)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("流式响应空闲超时");
            } finally {
                stopKeepAlive.set(true);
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
        @DisplayName("streamCompletion 兼容 Anthropic 透传网关返回的 cache_read_input_tokens 并修正 promptTokens 防命中率超 100%")
        void streamCompletionParsesAnthropicCacheReadInputTokens() {
            String sseBody = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":400,\"completion_tokens\":50,\"total_tokens\":450,\"cache_read_input_tokens\":1600}}",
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

            AtomicReference<LlmUsageCapture.UsageSnapshot> callbackUsage = new AtomicReference<>();
            List<String> parts = localWhitelistedAdapter
                    .streamCompletion("sys", "usr", buildConfig(localBaseUrl), callbackUsage::set)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(parts).containsExactly("OK");
            assertThat(callbackUsage.get()).isNotNull();
            assertThat(callbackUsage.get().cachedTokens()).isEqualTo(1600);
            assertThat(callbackUsage.get().promptTokens()).isEqualTo(2000);
            assertThat(callbackUsage.get().totalTokens()).isEqualTo(2050);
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

    // ==================== 4. P2-T01 标准协议、reasoning_content 保真、取消态补记与非流式结构化 ====================

    @Nested
    @DisplayName("P2-T01 - 标准 OpenAI 工具协议、DeepSeek/OpenAI reasoning_content、取消态用量补记与 completeStructured")
    class StandardProtocolAndCancellationTests {

        private final ObjectMapper objectMapper = new ObjectMapper();

        @Test
        @DisplayName("标准协议序列化：assistant 必发 tool_calls[i].type=function 且 content 为空串；role=tool 仅发三键不含 name；JSON 键序固定")
        void serializesStandardToolProtocolWithFixedKeyOrder() throws Exception {
            AtomicReference<String> capturedBody = new AtomicReference<>();
            String sseOk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"done\"}}]}\n\ndata: [DONE]\n\n";

            mockServer.createContext("/v1/chat/completions", exchange -> {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = sseOk.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            List<AiProviderAdapter.ChatMessage> messages = List.of(
                    AiProviderAdapter.ChatMessage.user("查一下 WebFlux 和 Reactor"),
                    AiProviderAdapter.ChatMessage.assistant(null, null, List.of(
                            new ToolCall("call_1", "search_kb", "{\"query\":\"WebFlux\"}"),
                            new ToolCall("call_2", "search_knowledge_links", "{\"query\":\"Reactor\"}")
                    )),
                    AiProviderAdapter.ChatMessage.tool("call_1", "search_kb", "WebFlux 结果"),
                    AiProviderAdapter.ChatMessage.tool("call_2", "search_knowledge_links", "Reactor 链接")
            );

            List<AiFunction> tools = List.of(new AiFunction("search_kb", "查库", "{\"type\":\"object\"}"));
            localWhitelistedAdapter
                    .streamWithTools("sys", messages, tools, buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            String rawJson = capturedBody.get();
            assertThat(rawJson).isNotNull();
            JsonNode root = objectMapper.readTree(rawJson);

            // 验证顶层固定键序：model -> messages -> tools -> max_tokens -> stream -> stream_options
            List<String> topKeys = new ArrayList<>();
            root.fieldNames().forEachRemaining(topKeys::add);
            assertThat(topKeys).containsExactly("model", "messages", "tools", "max_tokens", "stream", "stream_options");

            JsonNode msgArr = root.get("messages");
            assertThat(msgArr).hasSize(5);

            // assistant 含 tool_calls：content 为 ""（非 null），tool_calls[i].type = "function"，OpenAI 不发 reasoning_content
            JsonNode asst = msgArr.get(2);
            assertThat(asst.get("role").asText()).isEqualTo("assistant");
            assertThat(asst.get("content").asText()).isEqualTo("");
            assertThat(asst.has("reasoning_content")).isFalse();
            assertThat(asst.get("tool_calls")).hasSize(2);
            JsonNode tc0 = asst.get("tool_calls").get(0);
            List<String> tcKeys = new ArrayList<>();
            tc0.fieldNames().forEachRemaining(tcKeys::add);
            assertThat(tcKeys).containsExactly("id", "type", "function");
            assertThat(tc0.get("id").asText()).isEqualTo("call_1");
            assertThat(tc0.get("type").asText()).isEqualTo("function");
            assertThat(tc0.get("function").get("name").asText()).isEqualTo("search_kb");
            assertThat(tc0.get("function").get("arguments").asText()).isEqualTo("{\"query\":\"WebFlux\"}");

            // role="tool" 仅发标准三键 {role, tool_call_id, content}，严禁携带 name
            JsonNode tool0 = msgArr.get(3);
            List<String> toolKeys = new ArrayList<>();
            tool0.fieldNames().forEachRemaining(toolKeys::add);
            assertThat(toolKeys).containsExactly("role", "tool_call_id", "content");
            assertThat(tool0.get("tool_call_id").asText()).isEqualTo("call_1");
            assertThat(tool0.get("content").asText()).isEqualTo("WebFlux 结果");
            assertThat(tool0.has("name")).isFalse();
        }

        @Test
        @DisplayName("流式按 index 聚合多工具 id（非空首次写入不覆盖）及缺 id 自动合成 call_{round}_{idx}")
        void aggregatesToolCallIdsWithoutOverwritingAndSynthesizesMissingIds() {
            String sseBody = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_real_0\",\"function\":{\"name\":\"search_kb\",\"arguments\":\"{\\\"q\\\":\"}}]}}]}",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"\",\"function\":{\"arguments\":\"\\\"a\\\"}\"}},{\"index\":1,\"function\":{\"name\":\"search_knowledge_links\",\"arguments\":\"{\\\"q\\\":\\\"b\\\"}\"}}]}}]}",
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

            // 模拟已有 1 轮历史 assistant(toolCalls)，故本轮缺失 id 应合成为 call_1_1
            List<AiProviderAdapter.ChatMessage> prior = List.of(
                    AiProviderAdapter.ChatMessage.user("q"),
                    AiProviderAdapter.ChatMessage.assistant("", null, List.of(new ToolCall("call_prev", "search_kb", "{}"))),
                    AiProviderAdapter.ChatMessage.tool("call_prev", "search_kb", "prev")
            );

            List<AiChunk> chunks = localWhitelistedAdapter
                    .streamWithTools("sys", prior, List.of(), buildConfig(localBaseUrl))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).getToolCallId()).isEqualTo("call_real_0");
            assertThat(chunks.get(0).getFunctionName()).isEqualTo("search_kb");
            assertThat(chunks.get(0).getArguments()).isEqualTo("{\"q\":\"a\"}");
            assertThat(chunks.get(1).getToolCallId()).isEqualTo("call_1_1");
            assertThat(chunks.get(1).getFunctionName()).isEqualTo("search_knowledge_links");
            assertThat(chunks.get(1).getArguments()).isEqualTo("{\"q\":\"b\"}");
        }

        @Test
        @DisplayName("DeepSeek reasoning_content 同 user turn 必带（含空串）且新 user turn 剥离历史；OpenAI 非思考模型绝不发该键")
        void reasoningContentFidelityForDeepSeekVsOpenAi() throws Exception {
            List<String> capturedBodies = Collections.synchronizedList(new ArrayList<>());
            String sseOk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n";

            mockServer.createContext("/v1/chat/completions", exchange -> {
                capturedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = sseOk.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            // 1. DeepSeek reasoner：第 1 轮历史 reasoning 应在新 user turn 被剥离；第 2 轮同 turn 内两轮 tool call 必带 reasoning_content（含空串）
            UserAiConfig deepSeekCfg = buildConfig(localBaseUrl);
            deepSeekCfg.setProvider("deepseek");
            deepSeekCfg.setModel("deepseek-reasoner");

            List<AiProviderAdapter.ChatMessage> deepSeekMsgs = List.of(
                    AiProviderAdapter.ChatMessage.user("第1轮提问"),
                    new AiProviderAdapter.ChatMessage("assistant", "第1轮回答", null, "旧轮思考内容"),
                    AiProviderAdapter.ChatMessage.user("第2轮追问"),
                    AiProviderAdapter.ChatMessage.assistant("", "本轮思考A", List.of(new ToolCall("c1", "search_kb", "{}"))),
                    AiProviderAdapter.ChatMessage.tool("c1", "search_kb", "res1"),
                    AiProviderAdapter.ChatMessage.assistant("", "", List.of(new ToolCall("c2", "search_kb", "{}"))),
                    AiProviderAdapter.ChatMessage.tool("c2", "search_kb", "res2")
            );

            localWhitelistedAdapter.streamWithTools("sys", deepSeekMsgs, List.of(), deepSeekCfg)
                    .collectList().block(Duration.ofSeconds(3));

            JsonNode dsMessages = objectMapper.readTree(capturedBodies.get(0)).get("messages");
            // index 0=system, 1=user1, 2=assistant1(历史轮), 3=user2, 4=assistant2(本轮1), 5=tool1, 6=assistant3(本轮2空串), 7=tool2
            assertThat(dsMessages.get(2).has("reasoning_content")).isFalse();
            assertThat(dsMessages.get(4).has("reasoning_content")).isTrue();
            assertThat(dsMessages.get(4).get("reasoning_content").asText()).isEqualTo("本轮思考A");
            assertThat(dsMessages.get(6).has("reasoning_content")).isTrue();
            assertThat(dsMessages.get(6).get("reasoning_content").asText()).isEqualTo("");

            // 2. OpenAI gpt-4o：无 reasoning_content 命中时绝不发送该键
            UserAiConfig openAiCfg = buildConfig(localBaseUrl);
            openAiCfg.setModel("gpt-4o");
            List<AiProviderAdapter.ChatMessage> openAiMsgs = List.of(
                    AiProviderAdapter.ChatMessage.user("提问"),
                    AiProviderAdapter.ChatMessage.assistant("", null, List.of(new ToolCall("c1", "search_kb", "{}"))),
                    AiProviderAdapter.ChatMessage.tool("c1", "search_kb", "res1")
            );

            localWhitelistedAdapter.streamWithTools("sys", openAiMsgs, List.of(), openAiCfg)
                    .collectList().block(Duration.ofSeconds(3));

            JsonNode oaMessages = objectMapper.readTree(capturedBodies.get(1)).get("messages");
            assertThat(oaMessages.get(2).has("reasoning_content")).isFalse();
        }

        @Test
        @DisplayName("streamWithTools 与 streamCompletion 中途取消时，doOnCancel 将已累积 content+reasoning 补记入 LlmUsageCapture 且不重复")
        void recordsPartialContentAndReasoningUsageOnCancelWithoutDuplicates() throws Exception {
            CountDownLatch holdLatch = new CountDownLatch(1);
            CountDownLatch chunkReceivedLatch = new CountDownLatch(2);

            mockServer.createContext("/v1/chat/completions", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"深度推理过程第一段内容\"}}]}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"部分生成的正式回答正文\"}}]}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    holdLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            mockServer.start();

            LlmUsageCapture capture = new LlmUsageCapture();
            Disposable sub = localWhitelistedAdapter
                    .streamWithTools(
                            "system prompt",
                            List.of(AiProviderAdapter.ChatMessage.user("请详细解释")),
                            List.of(),
                            buildConfig(localBaseUrl))
                    .contextWrite(LlmUsageCapture.attach(capture))
                    .subscribe(chunk -> chunkReceivedLatch.countDown());

            try {
                assertThat(chunkReceivedLatch.await(3, TimeUnit.SECONDS)).isTrue();
                sub.dispose();
                // 再次 dispose 也不应重复记录
                sub.dispose();

                assertThat(capture.hasUnreportedRounds()).isTrue();
                LlmUsageCapture.UsageSnapshot resolved = capture.resolve(
                        new TokenCounterService(), "gpt-4o-mini", "fallback", "fallback", "");
                assertThat(resolved.estimated()).isTrue();
                assertThat(resolved.promptTokens()).isGreaterThan(0);
                assertThat(resolved.completionTokens()).isGreaterThan(5);
                assertThat(resolved.totalTokens()).isEqualTo(resolved.promptTokens() + resolved.completionTokens());
            } finally {
                holdLatch.countDown();
            }
        }

        @Test
        @DisplayName("streamCompletion 中途取消时，doOnCancel 同样补记已接收文本用量且不重复上报")
        void streamCompletionRecordsPartialUsageOnCancelWithoutDuplicates() throws Exception {
            CountDownLatch holdLatch = new CountDownLatch(1);
            CountDownLatch chunkLatch = new CountDownLatch(1);

            mockServer.createContext("/v1/chat/completions", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"流式普通补全已吐出正文内容\"}}]}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    holdLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            mockServer.start();

            LlmUsageCapture capture = new LlmUsageCapture();
            Disposable sub = localWhitelistedAdapter
                    .streamCompletion("system prompt", "user question", buildConfig(localBaseUrl))
                    .contextWrite(LlmUsageCapture.attach(capture))
                    .subscribe(part -> chunkLatch.countDown());

            try {
                assertThat(chunkLatch.await(3, TimeUnit.SECONDS)).isTrue();
                sub.dispose();
                sub.dispose();

                assertThat(capture.hasUnreportedRounds()).isTrue();
                LlmUsageCapture.UsageSnapshot resolved = capture.resolve(
                        new TokenCounterService(), "gpt-4o-mini", "", "", "");
                assertThat(resolved.estimated()).isTrue();
                assertThat(resolved.promptTokens()).isGreaterThan(0);
                assertThat(resolved.completionTokens()).isGreaterThan(3);
            } finally {
                holdLatch.countDown();
            }
        }

        @Test
        @DisplayName("completeStructured 发送非流式 response_format、在 boundedElastic 校验 SSRF 并上报 usage 至 LlmUsageCapture")
        void completeStructuredSendsResponseFormatAndCapturesUsage() throws Exception {
            AtomicReference<String> capturedBody = new AtomicReference<>();
            String jsonResp = """
                    {
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "{\\"rewritten\\":\\"Spring Boot WebFlux\\"}"
                          }
                        }
                      ],
                      "usage": {
                        "prompt_tokens": 55,
                        "completion_tokens": 12,
                        "total_tokens": 67,
                        "prompt_tokens_details": {"cached_tokens": 10}
                      }
                    }
                    """;

            mockServer.createContext("/v1/chat/completions", exchange -> {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = jsonResp.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            Map<String, Object> responseFormat = new LinkedHashMap<>();
            responseFormat.put("type", "json_object");

            LlmUsageCapture capture = new LlmUsageCapture();
            String content = localWhitelistedAdapter.completeStructured(
                            buildConfig(localBaseUrl),
                            List.of(
                                    AiProviderAdapter.ChatMessage.system("输出 JSON"),
                                    AiProviderAdapter.ChatMessage.user("改写查询")),
                            responseFormat,
                            256,
                            Duration.ofSeconds(3))
                    .contextWrite(LlmUsageCapture.attach(capture))
                    .block(Duration.ofSeconds(3));

            assertThat(content).isEqualTo("{\"rewritten\":\"Spring Boot WebFlux\"}");
            JsonNode reqNode = objectMapper.readTree(capturedBody.get());
            assertThat(reqNode.get("stream").asBoolean()).isFalse();
            assertThat(reqNode.get("max_tokens").asInt()).isEqualTo(256);
            assertThat(reqNode.get("response_format").get("type").asText()).isEqualTo("json_object");

            LlmUsageCapture.UsageSnapshot usage = capture.resolve(new TokenCounterService(), "gpt-4o-mini", "", "", "");
            assertThat(usage.estimated()).isFalse();
            assertThat(usage.promptTokens()).isEqualTo(55);
            assertThat(usage.completionTokens()).isEqualTo(12);
            assertThat(usage.cachedTokens()).isEqualTo(10);
        }

        @Test
        @DisplayName("testConfig 精准探测上游 KV Cache 字段：有缓存字段报通过，仅有 usage 无缓存字段给出 0% 风险提示，且兼容 Gemini 缓存字段")
        void testConfigProbesKvCacheFieldSupportAndParsesExtraCacheFields() {
            // 1. 仅返回 usage 但无任何缓存字段（模拟未透传缓存字段的本地反代）
            String sseUsageNoCache = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":22,\"completion_tokens\":2,\"total_tokens\":24}}",
                    "data: [DONE]\n\n"
            );
            // 2. 返回 prompt_tokens_details.cached_tokens=0（字段存在即判定支持上报）
            String sseUsageWithCacheField = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":22,\"completion_tokens\":2,\"total_tokens\":24,\"prompt_tokens_details\":{\"cached_tokens\":0}}}",
                    "data: [DONE]\n\n"
            );
            // 3. 兼容 Gemini 风格 cached_content_token_count 字段
            String sseGeminiStyleCache = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":500,\"completion_tokens\":10,\"total_tokens\":510,\"cached_content_token_count\":400}}",
                    "data: [DONE]\n\n"
            );

            java.util.concurrent.atomic.AtomicInteger callCount = new java.util.concurrent.atomic.AtomicInteger(0);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                int idx = callCount.incrementAndGet();
                String payload = switch (idx) {
                    case 1 -> sseUsageNoCache;
                    case 2 -> sseUsageWithCacheField;
                    default -> sseGeminiStyleCache;
                };
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            EncryptionService encryptionService = new EncryptionService("unit-test-aes-master-key-32bytes!");
            UUID userId = UUID.randomUUID();
            UUID cfgId = UUID.randomUUID();
            UserAiConfig stored = buildConfig(localBaseUrl);
            stored.setId(cfgId);
            stored.setUserId(userId);
            stored.setIsActive(false);
            stored.setModel("model-a");
            stored.setModels(List.of("model-a", "model-b"));
            stored.setApiKey(encryptionService.encrypt("sk-plain-test-key"));

            UserAiConfigMapper mapper = mock(UserAiConfigMapper.class);
            when(mapper.selectById(cfgId)).thenReturn(stored);
            AiProviderFactory factory = new AiProviderFactory(List.of(localWhitelistedAdapter));
            AiConfigService aiConfigService = new AiConfigService(mapper, factory, encryptionService);

            // 1) 无缓存字段 -> success=true, usageReported=true, kvCacheFieldSupported=false + 风险提示
            AiConfigResponse.TestResult noCacheRes = aiConfigService.testConfig(userId, cfgId, "model-b")
                    .block(Duration.ofSeconds(3));
            assertThat(noCacheRes).isNotNull();
            assertThat(noCacheRes.isSuccess()).isTrue();
            assertThat(noCacheRes.getMessage()).contains("model-b");
            assertThat(noCacheRes.getUsageReported()).isTrue();
            assertThat(noCacheRes.getKvCacheFieldSupported()).isFalse();
            assertThat(noCacheRes.getKvCacheFieldName()).isNull();
            assertThat(noCacheRes.getKvCacheHint()).contains("0%");

            // 2) 有 prompt_tokens_details.cached_tokens=0 -> kvCacheFieldSupported=true
            AiConfigResponse.TestResult withCacheRes = aiConfigService.testConfig(userId, cfgId, "model-a")
                    .block(Duration.ofSeconds(3));
            assertThat(withCacheRes).isNotNull();
            assertThat(withCacheRes.isSuccess()).isTrue();
            assertThat(withCacheRes.getUsageReported()).isTrue();
            assertThat(withCacheRes.getKvCacheFieldSupported()).isTrue();
            assertThat(withCacheRes.getKvCacheFieldName()).isEqualTo("prompt_tokens_details.cached_tokens");
            assertThat(withCacheRes.getKvCacheHint()).contains("prompt_tokens_details.cached_tokens");

            // 3) Gemini 风格 cached_content_token_count 既能被探测又能正确解析数值
            LlmUsageCapture capture = new LlmUsageCapture();
            localWhitelistedAdapter.streamCompletion("sys", "hi", buildConfig(localBaseUrl))
                    .contextWrite(LlmUsageCapture.attach(capture))
                    .collectList()
                    .block(Duration.ofSeconds(3));
            LlmUsageCapture.UsageSnapshot snap = capture.resolve(new TokenCounterService(), "gemini", "", "", "");
            assertThat(snap.cachedTokens()).isEqualTo(400);
        }

        @Test
        @DisplayName("AiConfigService 支持单配置绑定多个模型 ID 去重落库，并支持 switchConfig(userId, configId, targetModel) 切换模型")
        void aiConfigServiceSupportsMultipleModelsAndModelSwitch() {
            EncryptionService encryptionService = new EncryptionService("unit-test-aes-master-key-32bytes!");
            UUID userId = UUID.randomUUID();
            UserAiConfigMapper mapper = mock(UserAiConfigMapper.class);
            AiProviderFactory factory = new AiProviderFactory(List.of(localWhitelistedAdapter));
            AiConfigService aiConfigService = new AiConfigService(mapper, factory, encryptionService);

            com.devknowledge.dto.AiConfigRequest req = new com.devknowledge.dto.AiConfigRequest();
            req.setName("本地聚合网关");
            req.setProvider("openai");
            req.setApiKey("sk-multi-key");
            req.setBaseUrl("http://127.0.0.1:8083/v1");
            req.setModel("gemini-4-neon-thinking");
            req.setModels(List.of("gemini-4-neon-thinking", "deepseek-v4-flash", "gemini-4-neon-thinking", "  "));
            req.setMaxTokens(10000);

            AiConfigResponse created = aiConfigService.updateConfig(userId, req).block(Duration.ofSeconds(2));
            assertThat(created).isNotNull();
            assertThat(created.getModel()).isEqualTo("gemini-4-neon-thinking");
            assertThat(created.getModels()).containsExactly("gemini-4-neon-thinking", "deepseek-v4-flash");

            // 模拟切换至同一配置下的第二个模型 ID
            UserAiConfig persisted = new UserAiConfig();
            persisted.setId(created.getId());
            persisted.setUserId(userId);
            persisted.setModel("gemini-4-neon-thinking");
            persisted.setModels(List.of("gemini-4-neon-thinking", "deepseek-v4-flash"));
            when(mapper.selectById(created.getId())).thenReturn(persisted);

            aiConfigService.switchConfig(userId, created.getId(), "deepseek-v4-flash")
                    .block(Duration.ofSeconds(2));

            org.mockito.ArgumentCaptor<UserAiConfig> updateCaptor =
                    org.mockito.ArgumentCaptor.forClass(UserAiConfig.class);
            org.mockito.Mockito.verify(mapper).updateById(updateCaptor.capture());
            assertThat(updateCaptor.getValue().getIsActive()).isTrue();
            assertThat(updateCaptor.getValue().getModel()).isEqualTo("deepseek-v4-flash");

            // 尝试切换不存在于该配置的模型 ID -> 抛 IllegalArgumentException
            assertThatThrownBy(() -> aiConfigService.switchConfig(userId, created.getId(), "non-existent-model")
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未找到模型 ID");
        }
    }
}
