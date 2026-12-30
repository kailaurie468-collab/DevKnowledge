package com.devknowledge.service.ai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.ai.AiProviderAdapter.ChatMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.util.context.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ContextOrchestrator - KV Cache 前缀稳定、70% 水位两级减负与协议原子组保护")
class ContextOrchestratorTest {

    private final TokenCounterService tokenCounter = new TokenCounterService();
    private final ContextOrchestrator orchestrator = new ContextOrchestrator(tokenCounter);

    @Test
    @DisplayName("KV Cache 稳定前缀确定性拼装、未达 70% 水位保持 Append-Only 原样返回、当轮 reference_data 尾置且历史可剥离")
    void preservesAppendOnlyUnderThresholdAndMaintainsStablePrefix() {
        String p1 = orchestrator.buildStableSystemPrompt("基础系统指令", "工具规则", "Skill 规范");
        String p2 = orchestrator.buildStableSystemPrompt("基础系统指令", "工具规则", "Skill 规范");
        assertThat(p1).isEqualTo(p2);

        String userWithRef = orchestrator.appendReferenceDataToUserMessage(
                "解释 WebFlux", "<reference_data source=\"kb\">文档片段</reference_data>");
        assertThat(userWithRef).startsWith("解释 WebFlux").endsWith("</reference_data>");
        assertThat(orchestrator.stripHistoricalReferenceData(userWithRef)).isEqualTo("解释 WebFlux");

        List<ChatMessage> shortHistory = List.of(
                ChatMessage.user("你好"),
                ChatMessage.assistant("你好，有什么可以帮你？"),
                ChatMessage.user("解释一下 Reactor")
        );
        ContextOrchestrator.OrchestrationResult res = orchestrator.orchestrate(
                p1, shortHistory, List.of(), "gpt-4o-mini", 10_000);

        assertThat(res.folded()).isFalse();
        assertThat(res.compacted()).isFalse();
        assertThat(res.messages()).isEqualTo(shortHistory);
        assertThat(res.finalTokens()).isEqualTo(res.originalTokens());
    }

    @Test
    @DisplayName("按模型上下文窗口扣减 maxOutput 得出 inputBudget")
    void resolvesContextWindowAndInputBudgetByModel() {
        UserAiConfig deepSeek = new UserAiConfig();
        deepSeek.setModel("deepseek-chat");
        deepSeek.setMaxTokens(4096);
        assertThat(orchestrator.resolveContextWindow("deepseek-chat")).isEqualTo(64_000);
        assertThat(orchestrator.resolveInputBudget(deepSeek)).isEqualTo(64_000 - 4096);

        UserAiConfig claude = new UserAiConfig();
        claude.setModel("claude-sonnet-4-20250514");
        claude.setMaxTokens(8192);
        assertThat(orchestrator.resolveContextWindow(claude.getModel())).isEqualTo(200_000);
        assertThat(orchestrator.resolveInputBudget(claude)).isEqualTo(200_000 - 8192);
    }

    @Test
    @DisplayName("Level 1 触发（>=70%）：超 1500t 旧 role=tool 折叠为头 600t+尾 200t+明文提示（绝无 offload_id），isError=true 严禁折叠")
    void foldsOldLargeToolMessagesWithoutOffloadIdAndProtectsErrorTraces() {
        String longNormalToolOutput = "HEAD_MARKER "
                + "Spring Boot WebFlux Reactor non-blocking pipeline knowledge chunk details. ".repeat(260)
                + " TAIL_MARKER";
        String longErrorToolOutput = "ERROR_HEAD_MARKER "
                + "SQLSTATE 42P01 relation kb_chunks does not exist stack trace frame detail. ".repeat(260)
                + " ERROR_TAIL_MARKER";

        assertThat(tokenCounter.countTokens(longNormalToolOutput, "gpt-4o-mini")).isGreaterThan(1800);
        assertThat(tokenCounter.countTokens(longErrorToolOutput, "gpt-4o-mini")).isGreaterThan(1800);

        List<ChatMessage> messages = List.of(
                ChatMessage.user("帮我排查检索和数据库问题"),
                ChatMessage.assistant("", null, List.of(
                        new ToolCall("call_normal", "search_kb", "{\"query\":\"webflux\"}"),
                        new ToolCall("call_err", "search_kb", "{\"query\":\"42P01\"}")
                )),
                ChatMessage.tool("call_normal", "search_kb", longNormalToolOutput, false),
                ChatMessage.toolError("call_err", "search_kb", longErrorToolOutput),
                ChatMessage.assistant("初步检查完成"),
                ChatMessage.user("继续分析")
        );

        // 总 token 约 ~6000，设 budget=7500 -> 70% 阈值 5250 -> 触发 Level 1 折叠，折叠掉 normal 工具（减 ~2000t）后降至 <5250 不触发 Level 2
        ContextOrchestrator.OrchestrationResult res = orchestrator.orchestrate(
                "你是技术专家", messages, List.of(), "gpt-4o-mini", 7500);

        assertThat(res.folded()).isTrue();
        assertThat(res.foldedToolCount()).isEqualTo(1);
        assertThat(res.compacted()).isFalse();
        assertThat(res.finalTokens()).isLessThan(res.originalTokens());

        ChatMessage foldedNormal = res.messages().get(2);
        assertThat(foldedNormal.role()).isEqualTo("tool");
        assertThat(foldedNormal.toolCallId()).isEqualTo("call_normal");
        assertThat(foldedNormal.content()).startsWith("HEAD_MARKER");
        assertThat(foldedNormal.content()).endsWith("TAIL_MARKER");
        assertThat(foldedNormal.content()).contains("[中间已折叠 ");
        assertThat(foldedNormal.content()).contains("如需细节请调整关键词调用检索工具]");
        assertThat(foldedNormal.content()).doesNotContain("offload_id");

        // isError=true 报错轨迹一字未删、严禁折叠
        ChatMessage preservedError = res.messages().get(3);
        assertThat(preservedError.isError()).isTrue();
        assertThat(preservedError.toolCallId()).isEqualTo("call_err");
        assertThat(preservedError.content()).isEqualTo(longErrorToolOutput);
    }

    @Test
    @DisplayName("Level 2 Compaction：保留近 4 轮完整原子组、绝不腰斩 assistant.tool_calls 与 role=tool，且早期报错原子组完整保留")
    void compactsEarlyTurnsKeepingRecentFourAtomicGroupsIntactAndPreservingEarlyErrors() {
        List<ChatMessage> messages = new ArrayList<>();

        // 第 1 轮（早期普通轮，含大段内容触发压缩）
        messages.add(ChatMessage.user("第1轮提问：介绍架构 " + "架构背景描述 ".repeat(140)));
        messages.add(ChatMessage.assistant("第1轮回答：分层架构说明 " + "详细说明内容 ".repeat(140)));

        // 第 2 轮（早期含报错工具轨迹 -> 报错原子组必须完整保留且不得腰斩）
        messages.add(ChatMessage.user("第2轮提问：查一下迁移报错 " + "背景补充 ".repeat(80)));
        messages.add(ChatMessage.assistant("", null, List.of(new ToolCall("call_early_err", "search_kb", "{\"q\":\"flyway\"}"))));
        messages.add(ChatMessage.toolError("call_early_err", "search_kb", "工具 search_kb 执行失败: connection refused to vector store"));
        messages.add(ChatMessage.assistant("第2轮回答：需要检查数据库连接 " + "排查细节 ".repeat(100)));

        // 第 3~6 轮（最近 4 轮，包含完整 assistant(toolCalls) + 2 个 role="tool"，严禁拆断！）
        for (int turn = 3; turn <= 6; turn++) {
            String cidA = "call_t" + turn + "_a";
            String cidB = "call_t" + turn + "_b";
            messages.add(ChatMessage.user("第" + turn + "轮提问：模块" + turn));
            messages.add(ChatMessage.assistant("", null, List.of(
                    new ToolCall(cidA, "search_kb", "{\"q\":\"m" + turn + "a\"}"),
                    new ToolCall(cidB, "search_knowledge_links", "{\"q\":\"m" + turn + "b\"}")
            )));
            messages.add(ChatMessage.tool(cidA, "search_kb", "第" + turn + "轮工具A结果"));
            messages.add(ChatMessage.tool(cidB, "search_knowledge_links", "第" + turn + "轮工具B结果"));
            messages.add(ChatMessage.assistant("第" + turn + "轮完整结论"));
        }

        // 设为较小预算强制触发 Level 2 Compaction
        ContextOrchestrator.OrchestrationResult res = orchestrator.orchestrate(
                "你是资深架构师", messages, List.of(), "gpt-4o-mini", 2000);

        assertThat(res.compacted()).isTrue();
        assertThat(res.compactedGroupCount()).isEqualTo(2);
        assertThat(res.finalTokens()).isLessThan(res.originalTokens());

        List<ChatMessage> out = res.messages();
        // 1. 头部应含结构化摘要
        assertThat(out.get(0).role()).isEqualTo("user");
        assertThat(out.get(0).content()).contains("[早期对话结构化摘要");

        // 2. 早期报错轨迹原子组（assistant + tool(isError=true)）必须完整保留
        assertThat(out).anySatisfy(m -> {
            assertThat(m.role()).isEqualTo("tool");
            assertThat(m.toolCallId()).isEqualTo("call_early_err");
            assertThat(m.isError()).isTrue();
            assertThat(m.content()).contains("connection refused");
        });

        // 3. 最近 4 轮（第 3~6 轮）完整保留
        for (int turn = 3; turn <= 6; turn++) {
            int t = turn;
            assertThat(out).anyMatch(m -> "user".equals(m.role()) && m.content().equals("第" + t + "轮提问：模块" + t));
            assertThat(out).anyMatch(m -> "assistant".equals(m.role()) && m.content().equals("第" + t + "轮完整结论"));
        }

        // 4. 严格协议完整性检查：每个 assistant(toolCalls) 后必须紧跟完全匹配的 N 条 role="tool"，绝无腰斩或孤儿 tool 消息
        for (int i = 0; i < out.size(); i++) {
            ChatMessage m = out.get(i);
            if ("assistant".equals(m.role()) && m.hasToolCalls()) {
                List<String> expectedIds = m.toolCalls().stream().map(ToolCall::id).toList();
                assertThat(i + expectedIds.size()).isLessThan(out.size());
                for (int k = 0; k < expectedIds.size(); k++) {
                    ChatMessage toolMsg = out.get(i + 1 + k);
                    assertThat(toolMsg.role()).isEqualTo("tool");
                    assertThat(toolMsg.toolCallId()).isEqualTo(expectedIds.get(k));
                }
            }
            if ("tool".equals(m.role())) {
                // 向前找到最近的非 tool 消息，必须是包含该 toolCallId 的 assistant
                int p = i - 1;
                while (p >= 0 && "tool".equals(out.get(p).role())) {
                    p--;
                }
                assertThat(p).isGreaterThanOrEqualTo(0);
                ChatMessage parent = out.get(p);
                assertThat(parent.role()).isEqualTo("assistant");
                Set<String> parentIds = parent.toolCalls().stream().map(ToolCall::id).collect(Collectors.toSet());
                assertThat(parentIds).contains(m.toolCallId());
            }
        }
    }

    @Test
    @DisplayName("previewOrchestration 返回与 orchestrate 一致的压缩结果与 finalTokens，且无任何日志副作用")
    void previewOrchestrationMatchesOrchestrateWithoutEmittingLogs() {
        UserAiConfig config = new UserAiConfig();
        config.setModel("gpt-4"); // window=8192, maxTokens=4096 -> inputBudget=4096, 70% 阈值=2867
        config.setMaxTokens(4096);

        List<ChatMessage> messages = new ArrayList<>();
        for (int turn = 1; turn <= 3; turn++) {
            messages.add(ChatMessage.user("第" + turn + "轮历史问题：分析分布式缓存一致性与幂等性方案 "
                    + "background detail about distributed cache invalidation and retry idempotency ".repeat(45)));
            messages.add(ChatMessage.assistant("第" + turn + "轮历史回答：建议采用版本哈希与读写锁分层校验 "
                    + "structured architecture explanation covering versioning and fallback paths ".repeat(45)));
        }
        for (int turn = 4; turn <= 7; turn++) {
            messages.add(ChatMessage.user("第" + turn + "轮追问：检查模块" + turn + "实现细节"));
            messages.add(ChatMessage.assistant("第" + turn + "轮结论：模块" + turn + "已验证通过"));
        }

        Logger logger = (Logger) LoggerFactory.getLogger(ContextOrchestrator.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ContextOrchestrator.OrchestrationResult preview = orchestrator.previewOrchestration(
                    "", messages, List.of(), config);
            assertThat(appender.list).isEmpty();

            ContextOrchestrator.OrchestrationResult actual = orchestrator.orchestrate(
                    "", messages, List.of(), config);
            assertThat(appender.list).anySatisfy(evt ->
                    assertThat(evt.getFormattedMessage()).contains("Level 2 Compaction 完成"));

            assertThat(preview.compacted()).isTrue();
            assertThat(preview.finalTokens()).isLessThan(preview.originalTokens());
            assertThat(preview).isEqualTo(actual);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @DisplayName("recordCaptureIfPresent 在同一轮多步 ReAct 中保留已触发的压缩状态并采用最新 finalTokens")
    void recordCapturePreservesCompactedStateAcrossSubsequentReActRounds() {
        AtomicReference<ContextOrchestrator.OrchestrationResult> ref = new AtomicReference<>();
        Context ctx = ContextOrchestrator.attachCapture(ref);

        ContextOrchestrator.OrchestrationResult round1Compacted = new ContextOrchestrator.OrchestrationResult(
                List.of(ChatMessage.user("summary")),
                17_312,
                4_373,
                24_000,
                false,
                0,
                true,
                3);
        ContextOrchestrator.OrchestrationResult round2LowWater = new ContextOrchestrator.OrchestrationResult(
                List.of(ChatMessage.user("summary"), ChatMessage.assistant("with tool result")),
                4_973,
                4_973,
                24_000,
                false,
                0,
                false,
                0);

        ContextOrchestrator.recordCaptureIfPresent(ctx, round1Compacted);
        ContextOrchestrator.recordCaptureIfPresent(ctx, round2LowWater);

        ContextOrchestrator.OrchestrationResult merged = ref.get();
        assertThat(merged).isNotNull();
        assertThat(merged.compacted()).isTrue();
        assertThat(merged.compactedGroupCount()).isEqualTo(3);
        assertThat(merged.originalTokens()).isEqualTo(17_312);
        assertThat(merged.finalTokens()).isEqualTo(4_973);
        assertThat(merged.inputBudget()).isEqualTo(24_000);
    }
}
