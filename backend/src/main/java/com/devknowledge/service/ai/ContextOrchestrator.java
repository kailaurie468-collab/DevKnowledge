package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.ai.AiProviderAdapter.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 统一上下文工程编排器（替代旧 ContextManager）：
 * 1. KV Cache 稳定前缀：系统静态指令固定在前，严禁顶部塞入秒级时间戳或 requestId，未达水位时历史 Append-Only 原样保留；
 *    当轮 {@code <reference_data>} 仅尾置到当轮 user 消息，历史轮次不重复携带旧检索块；
 * 2. 预算感知两级减负（基于 JTokkit 按模型窗口扣 maxOutput 得 inputBudget，达到 >=70% 水位时触发）：
 *    - Level 1 折叠：超过 1500 tokens 的旧 {@code role="tool"} 消息折叠为头 600t + 尾 200t + 明文折叠提示
 *      （{@code [中间已折叠 N tokens，如需细节请调整关键词调用检索工具]}），严禁暴露无读工具的伪 offload_id；
 *      {@code isError=true} 报错轨迹严禁折叠或裁剪；
 *    - Level 2 Compaction：折叠后仍超水位时保留近 4 轮完整原子组（严禁拆断 {@code assistant.tool_calls} 与其 {@code role="tool"}），
 *      更早历史压缩为结构化摘要，早期报错原子组完整保留。
 */
@Component
public class ContextOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ContextOrchestrator.class);

    public static final double TRIGGER_BUDGET_RATIO = 0.70;
    public static final String ORCHESTRATION_CAPTURE_CONTEXT_KEY = "devknowledge.contextOrchestrationCapture";
    public static final int FOLD_TOOL_THRESHOLD_TOKENS = 1500;
    public static final int FOLD_HEAD_TOKENS = 600;
    public static final int FOLD_TAIL_TOKENS = 200;
    public static final int RECENT_GROUPS_TO_KEEP = 4;

    private static final int DEFAULT_CONTEXT_WINDOW = 32_768;
    private static final int DEFAULT_MAX_OUTPUT_RESERVE = 4_096;
    private static final int MIN_INPUT_BUDGET = 1_024;
    private static final int SUMMARY_USER_PREVIEW_CHARS = 120;
    private static final int SUMMARY_ASSISTANT_PREVIEW_CHARS = 160;
    private static final int SUMMARY_TOOL_PREVIEW_CHARS = 100;

    private static final Pattern REFERENCE_DATA_BLOCK_PATTERN = Pattern.compile(
            "\\s*<reference_data\\b[^>]*>[\\s\\S]*?</reference_data>\\s*",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TURN_CONTEXT_BLOCK_PATTERN = Pattern.compile(
            "\\s*<turn_context\\b[^>]*>[\\s\\S]*?</turn_context>\\s*",
            Pattern.CASE_INSENSITIVE);

    private final TokenCounterService tokenCounterService;

    public ContextOrchestrator() {
        this(new TokenCounterService());
    }

    @Autowired
    public ContextOrchestrator(TokenCounterService tokenCounterService) {
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
    }

    // ==================== 公开编排入口 ====================

    /**
     * 按用户模型配置自动推导 inputBudget 并编排上下文（未达 70% 水位时原样 Append-Only 返回）。
     */
    public OrchestrationResult orchestrate(String systemPrompt,
                                           List<ChatMessage> messages,
                                           List<AiFunction> tools,
                                           UserAiConfig config) {
        String model = config != null ? config.getModel() : null;
        int inputBudget = resolveInputBudget(config);
        return orchestrateInternal(systemPrompt, messages, tools, model, inputBudget, true);
    }

    /**
     * 使用显式 inputBudget 编排上下文（便于单测精准验证 70% 水位、两级减负与协议完整性）。
     */
    public OrchestrationResult orchestrate(String systemPrompt,
                                           List<ChatMessage> messages,
                                           List<AiFunction> tools,
                                           String model,
                                           int inputBudget) {
        return orchestrateInternal(systemPrompt, messages, tools, model, inputBudget, true);
    }

    /**
     * 无日志副作用的上下文编排预览（用于会话详情加载等只读水位估算，避免重复打印折叠/压缩日志）。
     */
    public OrchestrationResult previewOrchestration(String systemPrompt,
                                                    List<ChatMessage> messages,
                                                    List<AiFunction> tools,
                                                    UserAiConfig config) {
        String model = config != null ? config.getModel() : null;
        int inputBudget = resolveInputBudget(config);
        return orchestrateInternal(systemPrompt, messages, tools, model, inputBudget, false);
    }

    private OrchestrationResult orchestrateInternal(String systemPrompt,
                                                    List<ChatMessage> messages,
                                                    List<AiFunction> tools,
                                                    String model,
                                                    int inputBudget,
                                                    boolean emitLogs) {
        List<ChatMessage> working = messages == null ? List.of() : new ArrayList<>(messages);
        int effectiveBudget = Math.max(MIN_INPUT_BUDGET, inputBudget);
        int threshold = (int) Math.floor(effectiveBudget * TRIGGER_BUDGET_RATIO);

        int originalTokens = countTotalInputTokens(systemPrompt, working, tools, model);
        if (working.isEmpty() || originalTokens < threshold) {
            return new OrchestrationResult(
                    List.copyOf(working),
                    originalTokens,
                    originalTokens,
                    effectiveBudget,
                    false,
                    0,
                    false,
                    0);
        }

        // Level 1: 折叠超 1500t 的旧 role="tool"（isError=true 严禁折叠）
        FoldPassResult foldResult = applyToolFolding(working, systemPrompt, tools, model, threshold);
        working = foldResult.messages();
        int afterFoldTokens = countTotalInputTokens(systemPrompt, working, tools, model);

        if (afterFoldTokens < threshold) {
            if (emitLogs) {
                log.info("ContextOrchestrator Level 1 折叠完成: model={}, tokens {} -> {} (budget={}, foldedTools={})",
                        model, originalTokens, afterFoldTokens, effectiveBudget, foldResult.foldedCount());
            }
            return new OrchestrationResult(
                    List.copyOf(working),
                    originalTokens,
                    afterFoldTokens,
                    effectiveBudget,
                    foldResult.foldedCount() > 0,
                    foldResult.foldedCount(),
                    false,
                    0);
        }

        // Level 2: Compaction 保留近 4 轮完整原子组，严禁腰斩 assistant.tool_calls 与 role="tool"，并保留报错轨迹
        CompactPassResult compactResult = applyCompaction(working);
        working = compactResult.messages();
        int finalTokens = countTotalInputTokens(systemPrompt, working, tools, model);

        if (emitLogs) {
            log.info("ContextOrchestrator Level 2 Compaction 完成: model={}, tokens {} -> {} -> {} (budget={}, foldedTools={}, compactedGroups={})",
                    model, originalTokens, afterFoldTokens, finalTokens, effectiveBudget,
                    foldResult.foldedCount(), compactResult.compactedGroupCount());
        }

        return new OrchestrationResult(
                List.copyOf(working),
                originalTokens,
                finalTokens,
                effectiveBudget,
                foldResult.foldedCount() > 0,
                foldResult.foldedCount(),
                compactResult.compacted(),
                compactResult.compactedGroupCount());
    }

    // ==================== KV Cache 前缀与参考数据工具 ====================

    /**
     * 拼装 KV Cache 友好的稳定系统前缀（静态指令前置、固定段落顺序，绝不混入秒级时间戳或 requestId）。
     */
    public String buildStableSystemPrompt(String baseSystemPrompt, String staticToolRules, String skillMethodology) {
        StringBuilder sb = new StringBuilder();
        if (baseSystemPrompt != null && !baseSystemPrompt.isBlank()) {
            sb.append(baseSystemPrompt.trim());
        }
        if (staticToolRules != null && !staticToolRules.isBlank()) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append(staticToolRules.trim());
        }
        if (skillMethodology != null && !skillMethodology.isBlank()) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append(skillMethodology.trim());
        }
        return sb.toString();
    }

    /**
     * 将当轮检索获得的 {@code <reference_data>} 仅尾置到发给模型的当轮 user 消息中，
     * 保持系统前缀稳定且不污染持久化到 demo_messages.content 的原始用户输入。
     */
    public String appendReferenceDataToUserMessage(String userPrompt, String referenceDataBlock) {
        String base = userPrompt != null ? userPrompt.trim() : "";
        if (referenceDataBlock == null || referenceDataBlock.isBlank()) {
            return base;
        }
        if (base.isEmpty()) {
            return referenceDataBlock.trim();
        }
        return base + "\n\n" + referenceDataBlock.trim();
    }

    /**
     * 剥离历史消息中意外残留的旧轮次 {@code <reference_data>} 与 {@code <turn_context>} 块，防止多轮累加撑爆预算。
     */
    public String stripHistoricalReferenceData(String content) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        String cleaned = content;
        boolean modified = false;
        if (cleaned.contains("<reference_data") || cleaned.contains("<REFERENCE_DATA")) {
            cleaned = REFERENCE_DATA_BLOCK_PATTERN.matcher(cleaned).replaceAll("\n");
            modified = true;
        }
        if (cleaned.contains("<turn_context") || cleaned.contains("<TURN_CONTEXT")) {
            cleaned = TURN_CONTEXT_BLOCK_PATTERN.matcher(cleaned).replaceAll("\n");
            modified = true;
        }
        return modified ? cleaned.trim() : content;
    }

    /**
     * 解析模型上下文窗口大小（Tokens）。
     */
    public int resolveContextWindow(String model) {
        if (model == null || model.isBlank()) {
            return DEFAULT_CONTEXT_WINDOW;
        }
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        if (slash >= 0 && slash < normalized.length() - 1) {
            normalized = normalized.substring(slash + 1);
        }

        if (normalized.startsWith("claude-")) {
            return 200_000;
        }
        if (normalized.startsWith("gpt-4.1") || normalized.startsWith("gpt-5")
                || normalized.startsWith("gemini-1.5") || normalized.startsWith("gemini-2")) {
            return 128_000;
        }
        if (normalized.startsWith("gpt-4o") || normalized.startsWith("gpt-4-turbo")
                || normalized.startsWith("o1") || normalized.startsWith("o3") || normalized.startsWith("o4")) {
            return 128_000;
        }
        if (normalized.contains("deepseek") || normalized.contains("qwq") || normalized.startsWith("qwen")) {
            return 64_000;
        }
        if (normalized.startsWith("gpt-3.5")) {
            return 16_385;
        }
        if (normalized.startsWith("gpt-4")) {
            return 8_192;
        }
        return DEFAULT_CONTEXT_WINDOW;
    }

    /**
     * 按模型总窗口扣减 maxOutput 预留额，计算可用 inputBudget。
     */
    public int resolveInputBudget(UserAiConfig config) {
        String model = config != null ? config.getModel() : null;
        int window = resolveContextWindow(model);
        int requestedMaxOutput = (config != null && config.getMaxTokens() != null && config.getMaxTokens() > 0)
                ? config.getMaxTokens()
                : DEFAULT_MAX_OUTPUT_RESERVE;
        int cappedReserve = Math.min(requestedMaxOutput, window / 2);
        return Math.max(MIN_INPUT_BUDGET, window - cappedReserve);
    }

    /**
     * 计算系统提示词 + 对话消息 + 工具声明的当前总输入 Token 数。
     */
    public int countTotalInputTokens(String systemPrompt,
                                     List<ChatMessage> messages,
                                     List<AiFunction> tools,
                                     String model) {
        return tokenCounterService.countMessagesTokens(systemPrompt, messages, model)
                + tokenCounterService.countToolsTokens(tools, model);
    }

    // ==================== Level 1: 超长旧 role="tool" 折叠 ====================

    private FoldPassResult applyToolFolding(List<ChatMessage> messages,
                                            String systemPrompt,
                                            List<AiFunction> tools,
                                            String model,
                                            int threshold) {
        List<AtomicUnit> units = partitionIntoAtomicUnits(messages);
        if (units.isEmpty()) {
            return new FoldPassResult(messages, 0);
        }

        // 确定最后一个原子单元在 messages 中的起始下标：优先折叠更早的历史 tool 输出，保护当轮最新结果
        int lastUnitStartIndex = 0;
        for (int u = 0; u < units.size() - 1; u++) {
            lastUnitStartIndex += units.get(u).messages().size();
        }

        List<ChatMessage> mutable = new ArrayList<>(messages);
        int foldedCount = 0;

        // Pass 1A: 优先折叠早于最后一个原子单元的旧 role="tool"（>1500t 且非报错）
        for (int i = 0; i < lastUnitStartIndex; i++) {
            ChatMessage msg = mutable.get(i);
            ChatMessage folded = tryFoldToolMessage(msg, model);
            if (folded != msg) {
                mutable.set(i, folded);
                foldedCount++;
            }
        }

        // Pass 1B: 若仍达水位，则继续对最后一个原子单元中超 1500t 的非报错 role="tool" 执行折叠
        if (countTotalInputTokens(systemPrompt, mutable, tools, model) >= threshold) {
            for (int i = lastUnitStartIndex; i < mutable.size(); i++) {
                ChatMessage msg = mutable.get(i);
                ChatMessage folded = tryFoldToolMessage(msg, model);
                if (folded != msg) {
                    mutable.set(i, folded);
                    foldedCount++;
                }
            }
        }

        return new FoldPassResult(mutable, foldedCount);
    }

    private ChatMessage tryFoldToolMessage(ChatMessage msg, String model) {
        if (msg == null || !"tool".equals(msg.role())) {
            return msg;
        }
        // 报错轨迹严禁折叠或裁剪，供模型自愈参考
        if (isProtectedErrorToolMessage(msg)) {
            return msg;
        }
        String content = msg.content();
        if (content == null || content.isEmpty()) {
            return msg;
        }
        // 已折叠过的消息不重复折叠
        if (content.contains("[中间已折叠 ") && content.contains("如需细节请调整关键词调用检索工具]")) {
            return msg;
        }
        int contentTokens = tokenCounterService.countTokens(content, model);
        if (contentTokens <= FOLD_TOOL_THRESHOLD_TOKENS) {
            return msg;
        }

        String head = tokenCounterService.truncateHeadTokens(content, FOLD_HEAD_TOKENS, model);
        String tail = tokenCounterService.truncateTailTokens(content, FOLD_TAIL_TOKENS, model);
        int omittedTokens = Math.max(1, contentTokens - FOLD_HEAD_TOKENS - FOLD_TAIL_TOKENS);

        String foldedContent = head
                + "\n\n[中间已折叠 " + omittedTokens + " tokens，如需细节请调整关键词调用检索工具]\n\n"
                + tail;
        return ChatMessage.tool(msg.toolCallId(), msg.name(), foldedContent, false);
    }

    // ==================== Level 2: 原子组保护 Compaction ====================

    private CompactPassResult applyCompaction(List<ChatMessage> messages) {
        List<AtomicUnit> units = partitionIntoAtomicUnits(messages);
        List<TurnGroup> turnGroups = groupIntoTurnGroups(units);

        // 场景 A：多轮对话（超过 4 轮用户轮次组），保留最近 4 个完整轮次组，早期压为结构化摘要
        if (turnGroups.size() > RECENT_GROUPS_TO_KEEP) {
            int splitIdx = turnGroups.size() - RECENT_GROUPS_TO_KEEP;
            List<TurnGroup> earlyGroups = turnGroups.subList(0, splitIdx);
            List<TurnGroup> recentGroups = turnGroups.subList(splitIdx, turnGroups.size());

            List<AtomicUnit> earlyUnits = new ArrayList<>();
            for (TurnGroup g : earlyGroups) {
                earlyUnits.addAll(g.units());
            }
            List<AtomicUnit> recentUnits = new ArrayList<>();
            for (TurnGroup g : recentGroups) {
                recentUnits.addAll(g.units());
            }

            List<ChatMessage> compacted = buildCompactedMultiTurnMessages(earlyUnits, recentUnits, earlyGroups.size());
            return new CompactPassResult(compacted, true, earlyGroups.size());
        }

        // 场景 B：单轮或少量用户轮次内发生大量 ReAct 工具调用（原子单元数 > 5），保留首条 user + 近 4 个完整原子单元
        if (units.size() > RECENT_GROUPS_TO_KEEP + 1) {
            int leadingKeep = (!units.isEmpty() && isUserUnit(units.get(0))) ? 1 : 0;
            int tailStart = Math.max(leadingKeep, units.size() - RECENT_GROUPS_TO_KEEP);
            if (tailStart > leadingKeep) {
                List<AtomicUnit> earlyUnits = units.subList(leadingKeep, tailStart);
                List<AtomicUnit> recentUnits = units.subList(tailStart, units.size());
                ChatMessage leadingUser = leadingKeep == 1 ? units.get(0).messages().get(0) : null;

                List<ChatMessage> compacted = buildCompactedSingleTurnMessages(leadingUser, earlyUnits, recentUnits);
                return new CompactPassResult(compacted, true, earlyUnits.size());
            }
        }

        return new CompactPassResult(messages, false, 0);
    }

    private List<ChatMessage> buildCompactedMultiTurnMessages(List<AtomicUnit> earlyUnits,
                                                              List<AtomicUnit> recentUnits,
                                                              int earlyGroupCount) {
        List<AtomicUnit> preservedErrorUnits = new ArrayList<>();
        List<AtomicUnit> compactableUnits = new ArrayList<>();
        for (AtomicUnit unit : earlyUnits) {
            if (unit.containsProtectedError()) {
                preservedErrorUnits.add(unit);
            } else {
                compactableUnits.add(unit);
            }
        }

        List<ChatMessage> result = new ArrayList<>();
        if (!compactableUnits.isEmpty()) {
            String summary = buildStructuredSummary(compactableUnits, earlyGroupCount);
            result.add(ChatMessage.user(summary));
            if (!preservedErrorUnits.isEmpty()) {
                // 早期报错原子组以 assistant(toolCalls) 起头、role="tool" 结尾，紧接 user 摘要协议完全合法
                for (AtomicUnit errUnit : preservedErrorUnits) {
                    result.addAll(errUnit.messages());
                }
            } else if (!recentUnits.isEmpty() && isUserUnit(recentUnits.get(0))) {
                // 保持严格 user -> assistant -> user 角色交替，避免严格网关拒收连续 user 消息
                result.add(ChatMessage.assistant("已了解早期对话历史摘要，我将基于上述上下文继续协助。"));
            }
        } else {
            for (AtomicUnit errUnit : preservedErrorUnits) {
                result.addAll(errUnit.messages());
            }
        }

        for (AtomicUnit recent : recentUnits) {
            result.addAll(recent.messages());
        }
        return result;
    }

    private List<ChatMessage> buildCompactedSingleTurnMessages(ChatMessage leadingUser,
                                                               List<AtomicUnit> earlyUnits,
                                                               List<AtomicUnit> recentUnits) {
        List<AtomicUnit> preservedErrorUnits = new ArrayList<>();
        List<AtomicUnit> compactableUnits = new ArrayList<>();
        for (AtomicUnit unit : earlyUnits) {
            if (unit.containsProtectedError()) {
                preservedErrorUnits.add(unit);
            } else {
                compactableUnits.add(unit);
            }
        }

        List<ChatMessage> result = new ArrayList<>();
        String summary = compactableUnits.isEmpty()
                ? null
                : buildStructuredSummary(compactableUnits, compactableUnits.size());

        if (leadingUser != null) {
            String baseContent = leadingUser.content() != null ? leadingUser.content() : "";
            String combined = summary != null ? (baseContent + "\n\n" + summary) : baseContent;
            result.add(ChatMessage.user(combined));
        } else if (summary != null) {
            result.add(ChatMessage.user(summary));
        }

        for (AtomicUnit errUnit : preservedErrorUnits) {
            result.addAll(errUnit.messages());
        }
        for (AtomicUnit recent : recentUnits) {
            result.addAll(recent.messages());
        }
        return result;
    }

    /**
     * 将消息序列切分为不可拆分的最小协议原子单元：
     * - assistant(toolCalls 非空) 及其紧随的全部 role="tool" 消息强制绑定为同一原子单元，严禁腰斩；
     * - 其余单条消息各自为一个原子单元。
     */
    List<AtomicUnit> partitionIntoAtomicUnits(List<ChatMessage> messages) {
        List<AtomicUnit> units = new ArrayList<>();
        if (messages == null || messages.isEmpty()) {
            return units;
        }
        int i = 0;
        while (i < messages.size()) {
            ChatMessage current = messages.get(i);
            if (current == null) {
                i++;
                continue;
            }
            if ("assistant".equals(current.role()) && current.hasToolCalls()) {
                List<ChatMessage> bundle = new ArrayList<>();
                bundle.add(current);
                boolean hasError = false;
                int j = i + 1;
                while (j < messages.size()) {
                    ChatMessage next = messages.get(j);
                    if (next != null && "tool".equals(next.role())) {
                        bundle.add(next);
                        if (isProtectedErrorToolMessage(next)) {
                            hasError = true;
                        }
                        j++;
                    } else {
                        break;
                    }
                }
                units.add(new AtomicUnit(List.copyOf(bundle), hasError));
                i = j;
            } else {
                boolean hasError = isProtectedErrorToolMessage(current);
                units.add(new AtomicUnit(List.of(current), hasError));
                i++;
            }
        }
        return units;
    }

    /**
     * 将原子单元按用户提问轮次聚合成完整轮次组（每组由 user 起头，包含该轮全部 assistant 与 tool 交互）。
     */
    private List<TurnGroup> groupIntoTurnGroups(List<AtomicUnit> units) {
        List<TurnGroup> groups = new ArrayList<>();
        if (units.isEmpty()) {
            return groups;
        }
        List<AtomicUnit> current = new ArrayList<>();
        for (AtomicUnit unit : units) {
            if (isUserUnit(unit) && !current.isEmpty()) {
                groups.add(new TurnGroup(List.copyOf(current)));
                current = new ArrayList<>();
            }
            current.add(unit);
        }
        if (!current.isEmpty()) {
            groups.add(new TurnGroup(List.copyOf(current)));
        }
        return groups;
    }

    private String buildStructuredSummary(List<AtomicUnit> compactableUnits, int compressedCount) {
        List<String> userPoints = new ArrayList<>();
        List<String> assistantPoints = new ArrayList<>();
        List<String> toolPoints = new ArrayList<>();

        for (AtomicUnit unit : compactableUnits) {
            for (ChatMessage msg : unit.messages()) {
                if (msg == null || msg.role() == null) {
                    continue;
                }
                switch (msg.role()) {
                    case "user" -> {
                        String clean = stripHistoricalReferenceData(msg.content());
                        if (!clean.isBlank()) {
                            userPoints.add(compactText(clean, SUMMARY_USER_PREVIEW_CHARS));
                        }
                    }
                    case "assistant" -> {
                        if (msg.hasToolCalls()) {
                            for (ToolCall tc : msg.toolCalls()) {
                                if (tc != null && tc.name() != null) {
                                    toolPoints.add(tc.name() + "(" + compactText(tc.arguments(), 80) + ")");
                                }
                            }
                        }
                        if (msg.content() != null && !msg.content().isBlank()) {
                            assistantPoints.add(compactText(msg.content(), SUMMARY_ASSISTANT_PREVIEW_CHARS));
                        }
                    }
                    case "tool" -> {
                        if (msg.content() != null && !msg.content().isBlank()) {
                            String toolLabel = (msg.name() != null && !msg.name().isBlank())
                                    ? msg.name()
                                    : (msg.toolCallId() != null ? msg.toolCallId() : "tool");
                            toolPoints.add(toolLabel + " => " + compactText(msg.content(), SUMMARY_TOOL_PREVIEW_CHARS));
                        }
                    }
                    default -> {
                    }
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("[早期对话结构化摘要（已压缩 ").append(compressedCount).append(" 组历史上下文）]\n");
        if (!userPoints.isEmpty()) {
            sb.append("### 历史用户诉求\n");
            for (int i = 0; i < userPoints.size(); i++) {
                sb.append("- 第 ").append(i + 1).append(" 轮: ").append(userPoints.get(i)).append('\n');
            }
        }
        if (!assistantPoints.isEmpty()) {
            sb.append("### 已达成结论与要点\n");
            int limit = Math.min(assistantPoints.size(), 6);
            for (int i = 0; i < limit; i++) {
                sb.append("- ").append(assistantPoints.get(i)).append('\n');
            }
        }
        if (!toolPoints.isEmpty()) {
            sb.append("### 早期工具调用记录\n");
            int limit = Math.min(toolPoints.size(), 8);
            for (int i = 0; i < limit; i++) {
                sb.append("- ").append(toolPoints.get(i)).append('\n');
            }
        }
        return sb.toString().trim();
    }

    static boolean isProtectedErrorToolMessage(ChatMessage msg) {
        if (msg == null || !"tool".equals(msg.role())) {
            return false;
        }
        if (msg.isError()) {
            return true;
        }
        String content = msg.content();
        if (content == null || content.isBlank()) {
            return false;
        }
        String trimmed = content.trim();
        return trimmed.startsWith("[ERROR]") || trimmed.startsWith("[TOOL_ERROR]");
    }

    private static boolean isUserUnit(AtomicUnit unit) {
        return unit != null
                && !unit.messages().isEmpty()
                && "user".equals(unit.messages().get(0).role());
    }

    private static String compactText(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String oneLine = raw.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= maxChars ? oneLine : oneLine.substring(0, maxChars) + "...";
    }

    // ==================== 数据载体 ====================

    record AtomicUnit(List<ChatMessage> messages, boolean containsProtectedError) {}

    private record TurnGroup(List<AtomicUnit> units) {}

    private record FoldPassResult(List<ChatMessage> messages, int foldedCount) {}

    private record CompactPassResult(List<ChatMessage> messages, boolean compacted, int compactedGroupCount) {}

    /**
     * 上下文编排结果快照。
     */
    /** 将编排结果捕获引用写入 Reactor Context，供调用方在不改变 ReActAgent 签名的前提下获取最新上下文水位与压缩状态 */
    public static reactor.util.context.Context attachCapture(
            java.util.concurrent.atomic.AtomicReference<OrchestrationResult> ref) {
        return ref != null
                ? reactor.util.context.Context.of(ORCHESTRATION_CAPTURE_CONTEXT_KEY, ref)
                : reactor.util.context.Context.empty();
    }

    @SuppressWarnings("unchecked")
    public static void recordCaptureIfPresent(reactor.util.context.ContextView ctx, OrchestrationResult result) {
        if (ctx != null && result != null && ctx.hasKey(ORCHESTRATION_CAPTURE_CONTEXT_KEY)) {
            Object raw = ctx.get(ORCHESTRATION_CAPTURE_CONTEXT_KEY);
            if (raw instanceof java.util.concurrent.atomic.AtomicReference<?> ref) {
                // 单次对话的 ReAct 多轮工具调用中，保留早期子轮已触发的折叠/压缩状态，同时更新为最后一轮的真实 finalTokens
                ((java.util.concurrent.atomic.AtomicReference<OrchestrationResult>) ref)
                        .updateAndGet(prev -> mergeCapturedOrchestration(prev, result));
            }
        }
    }

    private static OrchestrationResult mergeCapturedOrchestration(OrchestrationResult prev,
                                                                  OrchestrationResult current) {
        if (prev == null) {
            return current;
        }
        return new OrchestrationResult(
                current.messages(),
                Math.max(prev.originalTokens(), current.originalTokens()),
                current.finalTokens(),
                current.inputBudget() > 0 ? current.inputBudget() : prev.inputBudget(),
                prev.folded() || current.folded(),
                prev.foldedToolCount() + current.foldedToolCount(),
                prev.compacted() || current.compacted(),
                prev.compactedGroupCount() + current.compactedGroupCount());
    }

    public record OrchestrationResult(
            List<ChatMessage> messages,
            int originalTokens,
            int finalTokens,
            int inputBudget,
            boolean folded,
            int foldedToolCount,
            boolean compacted,
            int compactedGroupCount
    ) {}
}
