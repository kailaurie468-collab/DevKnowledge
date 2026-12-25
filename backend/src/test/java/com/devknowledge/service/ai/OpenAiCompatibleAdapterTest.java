package com.devknowledge.service.ai;

import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.AiConfigService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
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
    }

    // ==================== 2. OutboundUrlValidator SSRF 拦截 ====================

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
