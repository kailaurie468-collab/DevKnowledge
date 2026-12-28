package com.devknowledge.service.ai;

import com.devknowledge.mapper.LlmUsageMapper;
import com.devknowledge.model.LlmUsage;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.LlmUsageService;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.WikiLlmService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("StructuredOutputHelper - 三级降级、10m 能力缓存、URL/单引号安全清理与带错重试")
class StructuredOutputHelperTest {

    private HttpServer mockServer;
    private String localBaseUrl;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        localBaseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    private UserAiConfig buildConfig(String model) {
        UserAiConfig cfg = new UserAiConfig();
        cfg.setProvider("openai");
        cfg.setBaseUrl(localBaseUrl);
        cfg.setApiKey("sk-structured-test");
        cfg.setModel(model);
        cfg.setMaxTokens(512);
        return cfg;
    }

    public record SampleDto(String title, String url, String code, List<String> tags) {}

    @Test
    @DisplayName("三级自动降级（json_schema -> 400 -> json_object -> 422 -> PROMPT_ONLY）并按 provider|baseUrl|model 缓存 10 分钟")
    void degradesAcrossThreeTiersAndCachesCapabilityForTenMinutes() throws Exception {
        List<String> receivedBodies = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger callCount = new AtomicInteger(0);

        mockServer.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedBodies.add(reqBody);
            int attempt = callCount.incrementAndGet();

            if (reqBody.contains("\"json_schema\"")) {
                byte[] err = "{\"error\":{\"message\":\"json_schema not supported\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            if (reqBody.contains("\"json_object\"")) {
                byte[] err = "{\"error\":{\"message\":\"response_format json_object rejected\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(422, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }

            // PROMPT_ONLY 级别返回带围栏、URL 与尾逗号的响应
            String payload = """
                    {
                      "choices": [{
                        "message": {
                          "role": "assistant",
                          "content": "以下是结果：\\n```json\\n{\\n  // 注释\\n  \\"title\\": \\"It's a hook\\",\\n  \\"url\\": \\"https://react.dev/reference//useEffect\\",\\n  \\"code\\": \\"const s = 'hello';\\",\\n  \\"tags\\": [\\"react\\", \\"hooks\\",],\\n}\\n```"
                        }
                      }],
                      "usage": {"prompt_tokens": 40, "completion_tokens": 25, "total_tokens": 65}
                    }
                    """;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();

        MutableClock mutableClock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
        StructuredOutputHelper helper = new StructuredOutputHelper(
                new AiProviderFactory(List.of(adapter)),
                objectMapper,
                null,
                new TokenCounterService(),
                Duration.ofMinutes(10),
                mutableClock);

        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of("title", Map.of("type", "string")),
                "required", List.of("title"));
        UserAiConfig cfg = buildConfig("legacy-relay-model");

        // 第 1 次调用：经历 json_schema(400) -> json_object(422) -> PROMPT_ONLY(200) 共 3 次请求
        SampleDto first = helper.generate(
                        UUID.randomUUID(), cfg, LlmUsageService.MODULE_ROUTER,
                        "请输出结构化结果", "分析 React", schema, SampleDto.class, Duration.ofSeconds(5))
                .block(Duration.ofSeconds(5));

        assertThat(first).isNotNull();
        assertThat(first.title()).isEqualTo("It's a hook");
        assertThat(first.url()).isEqualTo("https://react.dev/reference//useEffect");
        assertThat(first.code()).isEqualTo("const s = 'hello';");
        assertThat(first.tags()).containsExactly("react", "hooks");
        assertThat(callCount.get()).isEqualTo(3);
        assertThat(receivedBodies.get(0)).contains("\"json_schema\"").contains("\"strict\":true");
        // 降级到 json_object 时自动注入了 "JSON" 关键字
        assertThat(receivedBodies.get(1)).contains("\"json_object\"").containsIgnoringCase("json");
        assertThat(receivedBodies.get(2)).doesNotContain("\"response_format\"");
        assertThat(helper.getCachedSupportLevel(cfg)).isEqualTo(StructuredOutputHelper.SupportLevel.PROMPT_ONLY);

        // 第 2 次调用（5 分钟后仍在 10 分钟缓存期内）：直接走 PROMPT_ONLY，仅发 1 次请求
        mutableClock.advance(Duration.ofMinutes(5));
        SampleDto second = helper.generate(
                        UUID.randomUUID(), cfg, LlmUsageService.MODULE_ROUTER,
                        "请输出结构化结果", "再次分析", schema, SampleDto.class, Duration.ofSeconds(5))
                .block(Duration.ofSeconds(5));
        assertThat(second).isNotNull();
        assertThat(callCount.get()).isEqualTo(4);
        assertThat(receivedBodies.get(3)).doesNotContain("\"response_format\"");

        // 超过 10 分钟后缓存过期：重新从 json_schema 探测
        mutableClock.advance(Duration.ofMinutes(6));
        assertThat(helper.getCachedSupportLevel(cfg)).isNull();
    }

    @Test
    @DisplayName("JSON 解析失败时触发至多 1 次带错重试并汇总两轮用量记账；连续 2 次均坏 JSON 时明确报错")
    void retriesOnceWithErrorFeedbackAndRecordsUsage() throws Exception {
        AtomicInteger attempt = new AtomicInteger(0);
        AtomicReference<String> secondReqBody = new AtomicReference<>();

        mockServer.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int cur = attempt.incrementAndGet();
            if (cur == 2) {
                secondReqBody.set(reqBody);
            }

            String content = (cur == 1)
                    ? "抱歉，我忘了按 JSON 输出"
                    : "{\"title\":\"Retry OK\",\"url\":\"https://dev.local\",\"code\":\"int x = 1;\",\"tags\":[\"ok\"]}";

            String payload = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                    + objectMapper.writeValueAsString(content)
                    + "}}],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":10,\"total_tokens\":40}}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();

        LlmUsageMapper usageMapper = mock(LlmUsageMapper.class);
        LlmUsageService usageService = new LlmUsageService(usageMapper);
        OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
        StructuredOutputHelper helper = new StructuredOutputHelper(
                new AiProviderFactory(List.of(adapter)), objectMapper, usageService, new TokenCounterService());

        UUID userId = UUID.randomUUID();
        SampleDto result = helper.generate(
                        userId, buildConfig("gpt-4o-mini"), LlmUsageService.MODULE_WIKI,
                        "输出 JSON", "分析文档", null, SampleDto.class, Duration.ofSeconds(5))
                .block(Duration.ofSeconds(5));

        assertThat(result).isNotNull();
        assertThat(result.title()).isEqualTo("Retry OK");
        assertThat(attempt.get()).isEqualTo(2);
        assertThat(secondReqBody.get()).contains("上次的输出无法解析为合法 JSON");

        // 两轮实际 token 用量（40 + 40 = 80）完整汇总记入 llm_usage
        ArgumentCaptor<LlmUsage> usageCaptor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(usageMapper).insert(usageCaptor.capture());
        assertThat(usageCaptor.getValue().getModule()).isEqualTo(LlmUsageService.MODULE_WIKI);
        assertThat(usageCaptor.getValue().getTotalTokens()).isEqualTo(80);
        assertThat(usageCaptor.getValue().getEstimated()).isFalse();
    }

    @Test
    @DisplayName("extractAndCleanJson 彻底保护 URL（https://）、单引号与内嵌代码块，仅删字符串外行首 // 与尾逗号")
    void safeJsonCleaningPreservesUrlsSingleQuotesAndNestedFences() throws Exception {
        String tricky = """
                [结果提示] 以下是分析输出：
                ```json
                {
                  // 行首注释应删除
                  "title": "Don't break 'single quotes' or https://example.com/a//b",
                  "url": "https://spring.io/projects/spring-boot?a='1'",
                  "code": "```java\\n// keep inside string\\nString u = \\"https://a.com\\";\\nchar c = 'x';\\n```",
                  /* 块注释应删除 */
                  "tags": ["a", "b",],
                }
                ```
                附加尾注 } 不应干扰提取
                """;

        String cleaned = StructuredOutputHelper.extractAndCleanJson(tricky);
        SampleDto parsed = objectMapper.readValue(cleaned, SampleDto.class);
        assertThat(parsed.title()).isEqualTo("Don't break 'single quotes' or https://example.com/a//b");
        assertThat(parsed.url()).isEqualTo("https://spring.io/projects/spring-boot?a='1'");
        assertThat(parsed.code()).contains("// keep inside string").contains("char c = 'x';");
        assertThat(parsed.tags()).containsExactly("a", "b");
    }

    @Test
    @DisplayName("WikiLlmService 替换旧 repairJson 后，包含 https:// URL 与单引号的实体描述可无损解析")
    void wikiLlmServicePreservesUrlsAndSingleQuotesAfterReplacingRepairJson() {
        UUID userId = UUID.randomUUID();
        AiConfigService aiConfigService = mock(AiConfigService.class);
        AiProviderAdapter adapter = mock(AiProviderAdapter.class);
        when(adapter.getProviderName()).thenReturn("openai-compatible");

        UserAiConfig cfg = buildConfig("gpt-4o-mini");
        when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));
        when(adapter.streamCompletion(anyString(), anyString(), any()))
                .thenReturn(Flux.just("""
                        ```json
                        {
                          // 实体列表
                          "entities": [
                            {
                              "name": "spring-webflux",
                              "type": "framework",
                              "description": "See https://docs.spring.io/spring-framework/reference/web/webflux.html - it's 'reactive'",
                            },
                          ],
                          "relations": [],
                          "summary": "WebFlux 简介",
                        }
                        ```
                        """));

        WikiLlmService wikiLlmService = new WikiLlmService(
                new AiProviderFactory(List.of(adapter)), aiConfigService, objectMapper);

        WikiLlmService.AnalysisResult analysis = wikiLlmService
                .analyzeEntities(userId, "doc", "webflux.md")
                .block(Duration.ofSeconds(3));

        assertThat(analysis).isNotNull();
        assertThat(analysis.getEntities()).hasSize(1);
        assertThat(analysis.getEntities().get(0).getDescription())
                .isEqualTo("See https://docs.spring.io/spring-framework/reference/web/webflux.html - it's 'reactive'");
    }

    @Test
    @DisplayName("连续两次输出均不可解析为 JSON 时，最多调用 2 次后抛出明确 IllegalStateException")
    void failsFastAfterSingleRetryWhenOutputRemainsInvalid() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            calls.incrementAndGet();
            String payload = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"not valid json\"}}]}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();

        OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
        StructuredOutputHelper helper = new StructuredOutputHelper(new AiProviderFactory(List.of(adapter)), objectMapper);

        assertThatThrownBy(() -> helper.generate(
                        UUID.randomUUID(), buildConfig("gpt-4o-mini"), LlmUsageService.MODULE_ROUTER,
                        "sys JSON", "user", null, SampleDto.class, Duration.ofSeconds(3))
                .block(Duration.ofSeconds(3)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已重试一次");

        assertThat(calls.get()).isEqualTo(2);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant initial) {
            this.instant = initial;
        }

        void advance(Duration delta) {
            this.instant = this.instant.plus(delta);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
