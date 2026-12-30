package com.devknowledge.service;

import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.ai.StructuredOutputHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("QueryRewriterService - 多轮指代消解门控、3 轮 <1200t 截断、3s 超时降级与代码符号保留护栏")
class QueryRewriterServiceTest {

    private StructuredOutputHelper structuredOutputHelper;
    private AiConfigService aiConfigService;
    private TokenCounterService tokenCounterService;
    private QueryRewriterService queryRewriterService;

    private UUID userId;
    private UserAiConfig baseConfig;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        baseConfig = new UserAiConfig();
        baseConfig.setId(UUID.randomUUID());
        baseConfig.setUserId(userId);
        baseConfig.setProvider("openai");
        baseConfig.setBaseUrl("https://api.openai.com/v1");
        baseConfig.setApiKey("sk-test-decrypted");
        baseConfig.setModel("gpt-4o");
        baseConfig.setMaxTokens(4096);

        structuredOutputHelper = mock(StructuredOutputHelper.class);
        aiConfigService = mock(AiConfigService.class);
        tokenCounterService = new TokenCounterService();

        queryRewriterService = new QueryRewriterService(
                structuredOutputHelper,
                aiConfigService,
                tokenCounterService,
                "gpt-4o-mini",
                Duration.ofMillis(250));
    }

    private static DemoMessage msg(String role, String content) {
        DemoMessage m = new DemoMessage();
        m.setId(UUID.randomUUID());
        m.setRole(role);
        m.setContent(content);
        m.setCreatedAt(Instant.now());
        return m;
    }

    @Nested
    @DisplayName("触发门控校验（零多余 LLM 调用）")
    class TriggerGateTests {

        @Test
        @DisplayName("空历史（首轮对话）不触发改写，零 LLM 调用原样返回")
        void emptyHistorySkipsRewrite() {
            QueryRewriterService.RewriteResult result = queryRewriterService
                    .rewriteIfNeeded(userId, "把它改成 Hilt 注入", List.of(), "auto", baseConfig)
                    .block(Duration.ofSeconds(2));

            assertThat(result).isNotNull();
            assertThat(result.rewritten()).isFalse();
            assertThat(result.effectiveQuery()).isEqualTo("把它改成 Hilt 注入");
            verify(structuredOutputHelper, never())
                    .generate(any(), any(), anyString(), anyString(), anyString(), anyMap(), any(Class.class), anyInt(), any());
        }

        @Test
        @DisplayName("retrievalSource=none 时不触发改写，避免无检索场景白白消耗延迟与 Token")
        void retrievalSourceNoneSkipsRewrite() {
            List<DemoMessage> history = List.of(
                    msg("user", "写一个 Android ViewModel 示例"),
                    msg("assistant", "这是 ViewModel 代码示例")
            );

            QueryRewriterService.RewriteResult result = queryRewriterService
                    .rewriteIfNeeded(userId, "把它改成 Hilt 注入", history, "none", baseConfig)
                    .block(Duration.ofSeconds(2));

            assertThat(result).isNotNull();
            assertThat(result.rewritten()).isFalse();
            assertThat(result.effectiveQuery()).isEqualTo("把它改成 Hilt 注入");
            verify(structuredOutputHelper, never())
                    .generate(any(), any(), anyString(), anyString(), anyString(), anyMap(), any(Class.class), anyInt(), any());
        }

        @Test
        @DisplayName("长度 >= 40 字且无任何指代/省略线索词的独立长问题不触发改写")
        void longSelfContainedQueryWithoutCoreferenceSkipsRewrite() {
            List<DemoMessage> history = List.of(
                    msg("user", "React useState 基础用法"),
                    msg("assistant", "useState 用于管理函数组件状态")
            );
            String longSelfContained = "请详细说明 PostgreSQL 16 中 pgvector HNSW 向量索引的 m 参数与 ef_construction 构建参数对召回率的影响";
            assertThat(longSelfContained.length()).isGreaterThanOrEqualTo(40);

            assertThat(queryRewriterService.shouldTriggerRewrite(longSelfContained, history, "auto")).isFalse();

            QueryRewriterService.RewriteResult result = queryRewriterService
                    .rewriteIfNeeded(userId, longSelfContained, history, "auto", baseConfig)
                    .block(Duration.ofSeconds(2));

            assertThat(result).isNotNull();
            assertThat(result.rewritten()).isFalse();
            assertThat(result.effectiveQuery()).isEqualTo(longSelfContained);
            verify(structuredOutputHelper, never())
                    .generate(any(), any(), anyString(), anyString(), anyString(), anyMap(), any(Class.class), anyInt(), any());
        }

        @Test
        @DisplayName("命中中英文指代词（它/这个/上面/改成/继续/it/this/above）或 < 40 字短追问准确触发")
        void triggersOnCoreferenceCuesOrShortFollowUp() {
            List<DemoMessage> history = List.of(msg("user", "ViewModel 状态恢复"), msg("assistant", "使用 SavedStateHandle"));

            assertThat(queryRewriterService.shouldTriggerRewrite("把它改成 Hilt 注入", history, "auto")).isTrue();
            assertThat(queryRewriterService.shouldTriggerRewrite("配置变更会丢失吗？", history, "rag")).isTrue();
            assertThat(queryRewriterService.shouldTriggerRewrite(
                    "How does it interact with the lifecycle owner mentioned above when configuration changes occur in production?",
                    history, "wiki")).isTrue();
        }
    }

    @Nested
    @DisplayName("多轮指代消解、Fast 模型切换与代码符号保留护栏")
    class CoreferenceAndSymbolGuardrailTests {

        @Test
        @DisplayName("多轮追问“把它改成 Hilt 注入”：消解“它”为上文 ViewModel，使用 app.router.fast-model + max_tokens=256 + module=router")
        void rewritesPronounToHiltInjectionAndUsesFastModel() {
            List<DemoMessage> history = List.of(
                    msg("user", "帮我写一个 Jetpack ViewModel 配合 SavedStateHandle 保存页面状态的示例"),
                    msg("assistant", "可以通过 ViewModelProvider 创建 MyViewModel 并注入 SavedStateHandle。")
            );

            QueryRewriterService.RewritePayload llmOut = new QueryRewriterService.RewritePayload();
            llmOut.setRewrittenQuery("将 Jetpack ViewModel 配合 SavedStateHandle 保存页面状态的示例改成 Hilt 依赖注入实现");

            when(structuredOutputHelper.generate(
                    eq(userId),
                    any(UserAiConfig.class),
                    eq(LlmUsageService.MODULE_ROUTER),
                    anyString(),
                    anyString(),
                    anyMap(),
                    eq(QueryRewriterService.RewritePayload.class),
                    eq(256),
                    any(Duration.class)))
                    .thenReturn(Mono.just(llmOut));

            QueryRewriterService.RewriteResult result = queryRewriterService
                    .rewriteIfNeeded(userId, "把它改成 Hilt 注入", history, "auto", baseConfig)
                    .block(Duration.ofSeconds(2));

            assertThat(result).isNotNull();
            assertThat(result.rewritten()).isTrue();
            assertThat(result.degradedOnError()).isFalse();
            assertThat(result.effectiveQuery())
                    .contains("Jetpack ViewModel")
                    .contains("SavedStateHandle")
                    .contains("Hilt");

            // 验证 fast-model 生效、maxTokens=256 且不污染原 baseConfig
            ArgumentCaptor<UserAiConfig> cfgCaptor = ArgumentCaptor.forClass(UserAiConfig.class);
            verify(structuredOutputHelper).generate(
                    eq(userId),
                    cfgCaptor.capture(),
                    eq("router"),
                    anyString(),
                    anyString(),
                    anyMap(),
                    eq(QueryRewriterService.RewritePayload.class),
                    eq(256),
                    any(Duration.class));
            assertThat(cfgCaptor.getValue().getModel()).isEqualTo("gpt-4o-mini");
            assertThat(cfgCaptor.getValue().getMaxTokens()).isEqualTo(256);
            assertThat(baseConfig.getModel()).isEqualTo("gpt-4o");
            assertThat(baseConfig.getMaxTokens()).isEqualTo(4096);
        }

        @Test
        @DisplayName("代码符号保留护栏：当模型改写遗漏 Hilt、@HiltViewModel、反引号、蛇形、错误码或版本号时确定性补附末尾")
        void deterministicallyAppendsMissingCodeSymbolsDroppedByModel() {
            List<DemoMessage> history = List.of(
                    msg("user", "知识库里 ViewModel 怎么写？"),
                    msg("assistant", "继承 androidx.lifecycle.ViewModel")
            );
            String followUp = "把它改成 Hilt 注入，加上 @HiltViewModel、`hnsw.iterative_scan`、tool_call_id、SQLSTATE 42P01 和 v2.51.1";

            // 模拟弱模型在改写时把精确技术符号全部泛化丢失
            QueryRewriterService.RewritePayload sloppyPayload = new QueryRewriterService.RewritePayload();
            sloppyPayload.setRewrittenQuery("将 Android ViewModel 示例改为依赖注入并补充索引配置与错误处理");

            when(structuredOutputHelper.generate(
                    any(), any(), anyString(), anyString(), anyString(), anyMap(),
                    eq(QueryRewriterService.RewritePayload.class), anyInt(), any()))
                    .thenReturn(Mono.just(sloppyPayload));

            QueryRewriterService.RewriteResult result = queryRewriterService
                    .rewriteIfNeeded(userId, followUp, history, "rag", baseConfig)
                    .block(Duration.ofSeconds(2));

            assertThat(result).isNotNull();
            assertThat(result.rewritten()).isTrue();
            assertThat(result.effectiveQuery())
                    .startsWith("将 Android ViewModel 示例改为依赖注入并补充索引配置与错误处理")
                    .contains("Hilt")
                    .contains("@HiltViewModel")
                    .contains("hnsw.iterative_scan")
                    .contains("tool_call_id")
                    .contains("SQLSTATE 42P01")
                    .contains("v2.51.1");
        }

        @Test
        @DisplayName("extractCodeSymbols 精准识别反引号/驼峰/蛇形/注解/报错码/版本号，且过滤 It/This/Above 等普通英文虚词")
        void extractCodeSymbolsCoversAllCategoriesAndFiltersStopwords() {
            String input = "Why does it fail with `SavedStateHandle`, @Transactional, useLayoutEffect, kb_chunks, TS2307, HTTP 409 in 3.3.0 above?";
            List<String> symbols = queryRewriterService.extractCodeSymbols(input);

            assertThat(symbols)
                    .contains("SavedStateHandle", "@Transactional", "useLayoutEffect", "kb_chunks", "TS2307", "HTTP 409", "3.3.0")
                    .doesNotContain("Why", "it", "above", "in", "with");
        }
    }

    @Nested
    @DisplayName("近 3 轮 < 1200 Tokens 历史截断与 3s 硬超时优雅降级")
    class ContextBudgetAndTimeoutFallbackTests {

        @Test
        @DisplayName("超过 3 轮且包含超长代码块与 <reference_data> 时，仅取近 3 轮、剥离 <reference_data> 且总 Token < 1200")
        void truncatesToLastThreeTurnsUnder1200TokensAndStripsReferenceData() {
            List<DemoMessage> longHistory = new ArrayList<>();
            // 构造 5 轮（10 条）历史，其中第 1-2 轮应被滑窗丢弃，近 3 轮带超长代码与 <reference_data>
            longHistory.add(msg("user", "TURN_1_OLD_MARKER 早期无关问题"));
            longHistory.add(msg("assistant", "TURN_1_OLD_ANSWER 早期无关回答"));
            longHistory.add(msg("user", "TURN_2_OLD_MARKER 次早期问题"));
            longHistory.add(msg("assistant", "TURN_2_OLD_ANSWER 次早期回答"));

            String hugeCode = "public class DemoComponent {\n" + "    private final String line = \"abcdef123456\";\n".repeat(160) + "}";
            for (int t = 3; t <= 5; t++) {
                longHistory.add(msg("user", "第 " + t + " 轮问题\n<reference_data source=\"knowledge_base\">机密大段检索原文_" + t + "</reference_data>"));
                longHistory.add(msg("assistant", "第 " + t + " 轮回答 ViewModel_" + t + "\n```java\n" + hugeCode + "\n```"));
            }

            String context = queryRewriterService.buildTruncatedHistoryContext(longHistory, "gpt-4o-mini");

            assertThat(context)
                    .doesNotContain("TURN_1_OLD_MARKER", "TURN_2_OLD_MARKER")
                    .doesNotContain("<reference_data", "机密大段检索原文")
                    .contains("第 5 轮问题")
                    .contains("ViewModel_5");

            int tokens = tokenCounterService.countTokens(context, "gpt-4o-mini");
            assertThat(tokens)
                    .as("近 3 轮截断上下文必须严格 < 1200 tokens，实际=%d", tokens)
                    .isLessThan(1200);
        }

        @Test
        @DisplayName("上游 LLM 超过硬超时阈值或抛出异常时，不阻塞主链路，立即无损降级回原 query")
        void hardTimeoutAndUpstreamErrorDegradeGracefullyToOriginalQuery() {
            List<DemoMessage> history = List.of(
                    msg("user", "讲解 React useMemo"),
                    msg("assistant", "useMemo 用于缓存计算值")
            );

            // 1) 模拟上游挂起超时（构造器配置 rewriteTimeout=250ms）
            when(structuredOutputHelper.generate(
                    any(), any(), anyString(), anyString(), anyString(), anyMap(),
                    eq(QueryRewriterService.RewritePayload.class), anyInt(), any()))
                    .thenReturn(Mono.never());

            long startMs = System.currentTimeMillis();
            QueryRewriterService.RewriteResult timeoutResult = queryRewriterService
                    .rewriteIfNeeded(userId, "它和 useCallback 有什么区别？", history, "auto", baseConfig)
                    .block(Duration.ofSeconds(2));
            long costMs = System.currentTimeMillis() - startMs;

            assertThat(timeoutResult).isNotNull();
            assertThat(timeoutResult.rewritten()).isFalse();
            assertThat(timeoutResult.degradedOnError()).isTrue();
            assertThat(timeoutResult.effectiveQuery()).isEqualTo("它和 useCallback 有什么区别？");
            assertThat(costMs).isLessThan(1200L);

            // 2) 模拟上游直接报错 503
            when(structuredOutputHelper.generate(
                    any(), any(), anyString(), anyString(), anyString(), anyMap(),
                    eq(QueryRewriterService.RewritePayload.class), anyInt(), any()))
                    .thenReturn(Mono.error(new RuntimeException("Upstream 503 Service Unavailable")));

            QueryRewriterService.RewriteResult errorResult = queryRewriterService
                    .rewriteIfNeeded(userId, "它和 useCallback 有什么区别？", history, "auto", baseConfig)
                    .block(Duration.ofSeconds(2));

            assertThat(errorResult).isNotNull();
            assertThat(errorResult.rewritten()).isFalse();
            assertThat(errorResult.degradedOnError()).isTrue();
            assertThat(errorResult.effectiveQuery()).isEqualTo("它和 useCallback 有什么区别？");
        }

        @Test
        @DisplayName("S2 + B2：托管配置拷贝 grantId/sourceType/models，fastModel 不在白名单时禁止越权切换模型")
        void managedGrantRewriteConfigPreservesGrantMetadataAndEnforcesModelWhitelist() {
            UUID grantId = UUID.randomUUID();
            UserAiConfig managed = new UserAiConfig();
            managed.setId(UUID.randomUUID());
            managed.setUserId(userId);
            managed.setProvider("deepseek");
            managed.setBaseUrl("https://api.deepseek.com/v1");
            managed.setApiKey("sk-channel-secret");
            managed.setModel("deepseek-chat");
            managed.setModels(List.of("deepseek-chat"));
            managed.setSourceType("MANAGED_GRANT");
            managed.setGrantId(grantId);
            managed.setMaxTokens(4096);

            // queryRewriterService 的 fastModel 为 "gpt-4o-mini"，不在托管白名单内 -> 必须保持原模型 deepseek-chat
            UserAiConfig blockedCopy = queryRewriterService.buildFastRewriteConfig(managed);
            assertThat(blockedCopy.getGrantId()).isEqualTo(grantId);
            assertThat(blockedCopy.getSourceType()).isEqualTo("MANAGED_GRANT");
            assertThat(blockedCopy.getModels()).containsExactly("deepseek-chat");
            assertThat(blockedCopy.getModel()).isEqualTo("deepseek-chat");

            // 当 fastModel 在托管白名单内时允许切换，并完整保留 grantId/sourceType/models
            managed.setModels(List.of("deepseek-chat", "gpt-4o-mini"));
            UserAiConfig allowedCopy = queryRewriterService.buildFastRewriteConfig(managed);
            assertThat(allowedCopy.getGrantId()).isEqualTo(grantId);
            assertThat(allowedCopy.getSourceType()).isEqualTo("MANAGED_GRANT");
            assertThat(allowedCopy.getModels()).containsExactly("deepseek-chat", "gpt-4o-mini");
            assertThat(allowedCopy.getModel()).isEqualTo("gpt-4o-mini");
        }
    }
}
