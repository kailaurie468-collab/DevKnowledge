package com.devknowledge.service;

import com.devknowledge.service.ai.AiFunction;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.ToolCall;
import com.knuddels.jtokkit.api.EncodingType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@DisplayName("TokenCounterService - JTokkit BPE 编码与 Token 精确计数")
class TokenCounterServiceTest {

    private final TokenCounterService counter = new TokenCounterService();

    @ParameterizedTest
    @CsvSource({
            "gpt-4o, O200K_BASE",
            "gpt-4o-mini, O200K_BASE",
            "openai/gpt-4o-mini, O200K_BASE",
            "gpt-4.1-mini, O200K_BASE",
            "o1-preview, O200K_BASE",
            "o3-mini, O200K_BASE",
            "gpt-4, CL100K_BASE",
            "gpt-3.5-turbo, CL100K_BASE",
            "deepseek-chat, CL100K_BASE",
            "claude-sonnet-4-20250514, CL100K_BASE",
            "qwen-plus, CL100K_BASE",
            "custom-local-model, CL100K_BASE"
    })
    @DisplayName("按模型名匹配对应 BPE 编码并在未知模型时安全兜底 cl100k_base")
    void resolvesExpectedEncodingType(String model, EncodingType expected) {
        assertThat(counter.resolveEncodingType(model)).isEqualTo(expected);
    }

    @Test
    @DisplayName("空字符串与 null 模型名安全兜底")
    void handlesNullAndEmptyGracefully() {
        assertThat(counter.resolveEncodingType(null)).isEqualTo(EncodingType.CL100K_BASE);
        assertThat(counter.resolveEncodingType("   ")).isEqualTo(EncodingType.CL100K_BASE);
        assertThat(counter.countTokens(null, "gpt-4o")).isZero();
        assertThat(counter.countTokens("", "gpt-4o")).isZero();
        assertThat(counter.countMessagesTokens((List<AiProviderAdapter.ChatMessage>) null, "gpt-4o")).isZero();
        assertThat(counter.countMessagesTokens(List.of(), "gpt-4o")).isZero();
    }

    @Test
    @DisplayName("准确统计英文、中文与代码文本 Token 且包含特殊标记字符串时不抛异常")
    void countsMixedTextAndSpecialTokensSafely() {
        int enTokens = counter.countTokens("Hello, world!", "gpt-4o-mini");
        int zhTokens = counter.countTokens("你好，这是一个 Spring Boot WebFlux 知识库检索系统。", "gpt-4o-mini");
        int codeTokens = counter.countTokens("public Mono<String> fetch(UUID id) { return Mono.just(id.toString()); }", "deepseek-chat");

        assertThat(enTokens).isBetween(3, 6);
        assertThat(zhTokens).isGreaterThan(8);
        assertThat(codeTokens).isBetween(12, 30);

        // 包含特殊控制符文本必须通过 countTokensOrdinary 安全计数，绝不抛 UnsupportedOperationException
        String textWithSpecialTokens = "测试 <|endoftext|> 和 <|im_start|>system<|im_end|> 内容";
        assertThatCode(() -> {
            int count = counter.countTokens(textWithSpecialTokens, "gpt-4o");
            assertThat(count).isGreaterThan(5);
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("countMessagesTokens 正确叠加消息角色模板开销、name 与 reasoningContent")
    void countsChatMessagesWithTemplateOverhead() {
        String sys = "你是资深 Java 架构师";
        String user = "请写一个 Reactor 非阻塞示例";

        int plainSys = counter.countTokens(sys, "gpt-4o-mini");
        int plainUser = counter.countTokens(user, "gpt-4o-mini");
        int messageTokens = counter.countMessagesTokens(sys, user, "gpt-4o-mini");

        // 两条消息（每条 >= 3 + role token）+ 3 priming tokens，必然大于纯文本 token 之和
        assertThat(messageTokens).isGreaterThan(plainSys + plainUser + 6);

        AiProviderAdapter.ChatMessage withToolName =
                new AiProviderAdapter.ChatMessage("tool", "{\"hits\":3}", "search_kb", null);
        AiProviderAdapter.ChatMessage withReasoning =
                new AiProviderAdapter.ChatMessage("assistant", "最终答案", null, "先分析上下文");

        int richTotal = counter.countMessagesTokens(sys, List.of(withToolName, withReasoning), "gpt-4o-mini");
        int withoutReasoning = counter.countMessagesTokens(
                sys,
                List.of(withToolName, new AiProviderAdapter.ChatMessage("assistant", "最终答案", null, null)),
                "gpt-4o-mini");
        assertThat(richTotal).isGreaterThan(withoutReasoning);
    }

    @Test
    @DisplayName("countMessagesTokens 正确计入标准 toolCalls 与 toolCallId，且 truncateHead/Tail 精确按 BPE 截取")
    void countsToolCallsToolCallIdAndTruncatesByBpeTokens() {
        ToolCall tc = new ToolCall("call_abc_123", "search_kb", "{\"query\":\"Spring WebFlux backpressure\"}");
        AiProviderAdapter.ChatMessage asstWithTools =
                AiProviderAdapter.ChatMessage.assistant("", null, List.of(tc));
        AiProviderAdapter.ChatMessage asstWithoutTools =
                AiProviderAdapter.ChatMessage.assistant("");

        int withToolsTokens = counter.countMessagesTokens(List.of(asstWithTools), "gpt-4o-mini");
        int withoutToolsTokens = counter.countMessagesTokens(List.of(asstWithoutTools), "gpt-4o-mini");
        assertThat(withToolsTokens).isGreaterThan(withoutToolsTokens + 10);

        AiProviderAdapter.ChatMessage toolWithId =
                AiProviderAdapter.ChatMessage.tool("call_abc_123", "search_kb", "命中文档片段");
        AiProviderAdapter.ChatMessage toolWithoutId =
                new AiProviderAdapter.ChatMessage("tool", "命中文档片段", "search_kb", null);
        assertThat(counter.countMessageTokens(toolWithId, "gpt-4o-mini"))
                .isGreaterThan(counter.countMessageTokens(toolWithoutId, "gpt-4o-mini"));

        int toolsSchemaTokens = counter.countToolsTokens(
                List.of(new AiFunction("search_kb", "检索私有知识库", "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}")),
                "gpt-4o-mini");
        assertThat(toolsSchemaTokens).isGreaterThan(15);

        String longChineseAndCode = "Spring Boot WebFlux 响应式编程最佳实践 ".repeat(120);
        int fullCount = counter.countTokens(longChineseAndCode, "gpt-4o-mini");
        assertThat(fullCount).isGreaterThan(500);

        String head = counter.truncateHeadTokens(longChineseAndCode, 50, "gpt-4o-mini");
        String tail = counter.truncateTailTokens(longChineseAndCode, 30, "gpt-4o-mini");
        assertThat(counter.countTokens(head, "gpt-4o-mini")).isLessThanOrEqualTo(50);
        assertThat(counter.countTokens(tail, "gpt-4o-mini")).isLessThanOrEqualTo(30);
        assertThat(head).doesNotContain("\uFFFD");
        assertThat(tail).doesNotContain("\uFFFD");
    }
}
