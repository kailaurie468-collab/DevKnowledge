package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * ReAct (Reasoning + Acting) Agent 引擎
 * 纯响应式管道编排：
 * 1. 全程无 block()、无裸 subscribe()，下游 cancel 自动沿 Reactor 订阅链实时向上传播并销毁上游连接；
 * 2. 严格捕获畸形 tool_call（缺失/非法/未注册 function name 或非法 JSON 参数），显式发出 ERROR + DONE 终止流；
 * 3. 全会话参数规范化签名去重防死循环，合并单轮消息避免连续同角色消息冲突。
 */
@Component
public class ReActAgent {

    private static final Logger log = LoggerFactory.getLogger(ReActAgent.class);
    private static final int DEFAULT_MAX_ITERATIONS = 5;
    private static final int ABSOLUTE_MAX_ITERATIONS = 8;
    private static final int TOOL_RESULT_PREVIEW_LIMIT = 500;
    private static final Pattern FUNCTION_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    private final AiProviderFactory aiProviderFactory;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ReActAgent(AiProviderFactory aiProviderFactory) {
        this.aiProviderFactory = aiProviderFactory;
    }

    /**
     * 运行 ReAct 循环（使用默认最大轮数）
     */
    public Flux<AiChunk> run(String systemPrompt, String userMessage,
                              List<AiFunction> tools, Map<String, ToolHandler> handlers,
                              UserAiConfig config) {
        return run(systemPrompt, userMessage, tools, handlers, config, DEFAULT_MAX_ITERATIONS);
    }

    /**
     * 运行 ReAct 循环
     *
     * @param maxIterations 最大推理轮数（1-8，超出范围自动修正）
     */
    public Flux<AiChunk> run(String systemPrompt, String userMessage,
                              List<AiFunction> tools, Map<String, ToolHandler> handlers,
                              UserAiConfig config, int maxIterations) {
        return run(systemPrompt, userMessage, tools, handlers, config, maxIterations, null);
    }

    /**
     * 运行 ReAct 循环（支持工具调用次数追踪）
     *
     * @param maxIterations  最大推理轮数（1-8，超出范围自动修正）
     * @param toolCallCounts 工具调用次数统计 map，传 null 则不追踪
     */
    public Flux<AiChunk> run(String systemPrompt, String userMessage,
                              List<AiFunction> tools, Map<String, ToolHandler> handlers,
                              UserAiConfig config, int maxIterations,
                              Map<String, AtomicInteger> toolCallCounts) {

        int effectiveMax = Math.max(1, Math.min(maxIterations, ABSOLUTE_MAX_ITERATIONS));

        return Flux.defer(() -> {
            if (config == null) {
                return Flux.just(AiChunk.error("AI 配置不能为空"), AiChunk.done());
            }

            log.info("ReAct Agent 启动，maxIterations={}", effectiveMax);
            AiProviderAdapter adapter = aiProviderFactory.getAdapter(config.getProvider());

            List<AiProviderAdapter.ChatMessage> messages = Collections.synchronizedList(new ArrayList<>());
            messages.add(new AiProviderAdapter.ChatMessage("user", userMessage != null ? userMessage : ""));

            List<AiFunction> safeTools = tools != null ? tools : List.of();
            Map<String, ToolHandler> safeHandlers = handlers != null ? handlers : Map.of();

            // 全会话已执行工具签名集合（拦截跨轮重复与 A->B->A->B 交替死循环）
            Set<String> seenSignatures = ConcurrentHashMap.newKeySet();
            // 连续全失败轮次计数（连续 2 轮全部工具未返回有效结果则硬停止）
            AtomicInteger consecutiveAllFail = new AtomicInteger(0);

            return executeRound(
                    0,
                    effectiveMax,
                    adapter,
                    systemPrompt != null ? systemPrompt : "",
                    messages,
                    safeTools,
                    safeHandlers,
                    config,
                    seenSignatures,
                    consecutiveAllFail,
                    toolCallCounts
            );
        }).onErrorResume(e -> {
            String rawMsg = e.getMessage();
            log.error("ReAct 推理终止异常: type={}, message={}",
                    e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(rawMsg));
            String displayMsg;
            if (e instanceof ReActTerminalException) {
                displayMsg = rawMsg != null ? rawMsg : "AI 工具调用异常";
            } else {
                displayMsg = "AI 调用异常: " + (rawMsg != null ? rawMsg : e.getClass().getSimpleName());
            }
            return Flux.just(AiChunk.error(displayMsg), AiChunk.done());
        });
    }

    /**
     * 执行单轮响应式推理（流式输出 -> 边界检查 -> 非阻塞工具执行 -> 按需进入下一轮）
     */
    private Flux<AiChunk> executeRound(int currentRound,
                                        int maxIterations,
                                        AiProviderAdapter adapter,
                                        String systemPrompt,
                                        List<AiProviderAdapter.ChatMessage> messages,
                                        List<AiFunction> tools,
                                        Map<String, ToolHandler> handlers,
                                        UserAiConfig config,
                                        Set<String> seenSignatures,
                                        AtomicInteger consecutiveAllFail,
                                        Map<String, AtomicInteger> toolCallCounts) {
        return Flux.defer(() -> {
            log.info("ReAct 第 {} 轮开始，消息数: {}", currentRound + 1, messages.size());

            AtomicBoolean hasToolCall = new AtomicBoolean(false);
            List<AiChunk> toolCallChunks = Collections.synchronizedList(new ArrayList<>());
            StringBuilder roundTextCollector = new StringBuilder();

            List<AiProviderAdapter.ChatMessage> roundMessagesSnapshot = new ArrayList<>(messages);

            Flux<AiChunk> streamStep = adapter.streamWithTools(systemPrompt, roundMessagesSnapshot, tools, config)
                    .concatMap(chunk -> {
                        if (chunk == null) {
                            return Flux.empty();
                        }
                        if (chunk.getType() == AiChunkType.TOOL_CALL) {
                            hasToolCall.set(true);
                            AiChunk validated = validateAndNormalizeToolCall(chunk, handlers);
                            toolCallChunks.add(validated);
                            return Flux.just(AiChunk.toolCall(validated.getFunctionName(), validated.getArguments()));
                        }
                        if (chunk.getType() == AiChunkType.TEXT) {
                            if (chunk.getContent() != null) {
                                roundTextCollector.append(chunk.getContent());
                            }
                            return Flux.just(chunk);
                        }
                        if (chunk.getType() == AiChunkType.THOUGHT || chunk.getType() == AiChunkType.WARNING) {
                            return Flux.just(chunk);
                        }
                        if (chunk.getType() == AiChunkType.ERROR) {
                            String errMsg = chunk.getContent() != null && !chunk.getContent().isBlank()
                                    ? chunk.getContent()
                                    : "AI 流式响应错误";
                            return Flux.error(new ReActTerminalException(errMsg));
                        }
                        return Flux.empty();
                    });

            Flux<AiChunk> postRoundStep = Flux.defer(() -> {
                log.info("ReAct 第 {} 轮流式结束，hasToolCall={}，textLength={}",
                        currentRound + 1, hasToolCall.get(), roundTextCollector.length());

                // 1. 无工具调用 -> 正常完成
                if (!hasToolCall.get() || toolCallChunks.isEmpty()) {
                    log.info("本轮无工具调用，结束推理");
                    return Flux.just(AiChunk.done());
                }

                // 2. 达到最大推理轮数 -> 强制结束
                if (currentRound + 1 >= maxIterations) {
                    return Flux.just(
                            AiChunk.text("\n\n[已达到最大推理轮数 " + maxIterations + "]"),
                            AiChunk.done()
                    );
                }

                // 3. 死循环检测（对比全会话历史签名及同轮重复签名）
                List<String> roundSignatures = new ArrayList<>(toolCallChunks.size());
                Set<String> currentRoundSet = new HashSet<>();
                for (AiChunk tc : toolCallChunks) {
                    String sig = tc.getFunctionName() + ":" + normalizeArgs(tc.getArguments());
                    if (seenSignatures.contains(sig) || !currentRoundSet.add(sig)) {
                        log.warn("检测到重复工具调用死循环: function={}", tc.getFunctionName());
                        return Flux.just(
                                AiChunk.text("\n\n[检测到重复工具调用，已停止推理]"),
                                AiChunk.done()
                        );
                    }
                    roundSignatures.add(sig);
                }
                seenSignatures.addAll(roundSignatures);

                // 4. 响应式非阻塞依次执行本轮所有工具
                List<ExecutedToolOutcome> outcomes = Collections.synchronizedList(new ArrayList<>());
                AtomicBoolean anySucceeded = new AtomicBoolean(false);

                Flux<AiChunk> toolExecutionFlux = Flux.fromIterable(new ArrayList<>(toolCallChunks))
                        .concatMap(tc -> executeToolReactive(tc, handlers, toolCallCounts, outcomes, anySucceeded));

                Flux<AiChunk> nextRoundFlux = Flux.defer(() -> {
                    appendRoundConversationHistory(messages, roundTextCollector.toString().trim(), outcomes);

                    if (!anySucceeded.get()) {
                        int failCount = consecutiveAllFail.incrementAndGet();
                        log.info("本轮所有工具未返回有效结果，连续失败轮数: {}", failCount);
                        if (failCount >= 2) {
                            return Flux.just(
                                    AiChunk.text("\n\n[连续多轮工具调用失败，已停止推理]"),
                                    AiChunk.done()
                            );
                        }
                    } else {
                        consecutiveAllFail.set(0);
                    }

                    return executeRound(
                            currentRound + 1,
                            maxIterations,
                            adapter,
                            systemPrompt,
                            messages,
                            tools,
                            handlers,
                            config,
                            seenSignatures,
                            consecutiveAllFail,
                            toolCallCounts
                    );
                });

                return toolExecutionFlux.concatWith(nextRoundFlux);
            });

            return streamStep.concatWith(postRoundStep);
        });
    }

    /**
     * 严格校验并标准化 tool_call，拦截缺失/非法/未注册 function name 及损坏 JSON 参数
     */
    private AiChunk validateAndNormalizeToolCall(AiChunk toolCall, Map<String, ToolHandler> handlers) {
        String rawName = toolCall.getFunctionName();
        if (rawName == null || rawName.isBlank()) {
            throw new ReActTerminalException("AI 返回了畸形的工具调用：缺少 function name");
        }
        String fnName = rawName.trim();
        if (!FUNCTION_NAME_PATTERN.matcher(fnName).matches()) {
            throw new ReActTerminalException("AI 返回了非法的工具名称: " + fnName);
        }
        if (!handlers.containsKey(fnName) || handlers.get(fnName) == null) {
            throw new ReActTerminalException("AI 请求了未注册或非法的工具: " + fnName);
        }

        String rawArgs = toolCall.getArguments();
        String normalizedArgsJson = (rawArgs == null || rawArgs.isBlank()) ? "{}" : rawArgs.trim();
        try {
            JsonNode parsed = objectMapper.readTree(normalizedArgsJson);
            if (parsed == null || !parsed.isObject()) {
                throw new ReActTerminalException("工具 " + fnName + " 参数格式无效：必须为 JSON 对象");
            }
        } catch (JsonProcessingException e) {
            throw new ReActTerminalException("工具 " + fnName + " 参数 JSON 解析失败");
        }

        return AiChunk.toolCall(fnName, normalizedArgsJson, toolCall.getReasoningContent());
    }

    /**
     * 响应式执行单个工具，绝不调用 block()
     */
    private Flux<AiChunk> executeToolReactive(AiChunk toolCall,
                                               Map<String, ToolHandler> handlers,
                                               Map<String, AtomicInteger> toolCallCounts,
                                               List<ExecutedToolOutcome> outcomes,
                                               AtomicBoolean anySucceeded) {
        String fnName = toolCall.getFunctionName();
        String fnArgs = toolCall.getArguments();
        String reasoning = toolCall.getReasoningContent();
        ToolHandler handler = handlers.get(fnName);

        log.info("响应式执行工具: {}, argsLength={}", fnName, fnArgs != null ? fnArgs.length() : 0);

        return Mono.defer(() -> {
            Mono<String> execution = handler.execute(fnArgs);
            return execution != null ? execution : Mono.just("");
        })
        .defaultIfEmpty("")
        .map(result -> {
            log.info("工具 {} 执行完成，结果长度: {}", fnName, result.length());
            if (toolCallCounts != null) {
                toolCallCounts.computeIfAbsent(fnName, k -> new AtomicInteger(0)).incrementAndGet();
            }
            if (!result.isBlank()) {
                anySucceeded.set(true);
            }
            outcomes.add(new ExecutedToolOutcome(fnName, result, reasoning, false));
            return AiChunk.toolResult(fnName, truncatePreview(result));
        })
        .onErrorResume(e -> {
            log.error("工具 {} 执行异常: type={}, message={}",
                    fnName, e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage()));
            String errMsg = "工具 " + fnName + " 执行失败: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            outcomes.add(new ExecutedToolOutcome(fnName, errMsg, reasoning, true));
            return Mono.just(AiChunk.toolResult(fnName, errMsg));
        })
        .flux();
    }

    /**
     * 将本轮文本输出与全部工具调用合并写入对话历史（每轮仅追加 1 条 assistant + 1 条 user，杜绝连续同角色消息）
     */
    private void appendRoundConversationHistory(List<AiProviderAdapter.ChatMessage> messages,
                                                 String roundText,
                                                 List<ExecutedToolOutcome> outcomes) {
        if (outcomes.isEmpty()) {
            return;
        }
        String firstReasoning = null;
        List<String> calledNames = new ArrayList<>(outcomes.size());
        StringBuilder userFeedback = new StringBuilder();

        for (ExecutedToolOutcome outcome : outcomes) {
            calledNames.add(outcome.fnName());
            if (firstReasoning == null && outcome.reasoning() != null && !outcome.reasoning().isEmpty()) {
                firstReasoning = outcome.reasoning();
            }
            if (outcome.isError()) {
                userFeedback.append("工具 ").append(outcome.fnName()).append(" 执行错误:\n")
                        .append(outcome.content()).append("\n\n");
            } else {
                userFeedback.append("工具 ").append(outcome.fnName()).append(" 的返回结果:\n")
                        .append(outcome.content()).append("\n\n");
            }
        }
        userFeedback.append("请基于以上信息继续回答。");

        String toolSummary = "我调用了工具 " + String.join(", ", calledNames) + " 获取参考信息。";
        String assistantContent = roundText.isEmpty() ? toolSummary : (roundText + "\n" + toolSummary);

        messages.add(new AiProviderAdapter.ChatMessage("assistant", assistantContent, null, firstReasoning));
        messages.add(new AiProviderAdapter.ChatMessage("user", userFeedback.toString()));
    }

    /**
     * 基于 Jackson AST 规范化工具参数签名：
     * 按键名排序保留键值对应关系，并对字符串值做小写词项排序（使 "android viewmodel" 与 "viewmodel android" 等价）
     */
    String normalizeArgs(String args) {
        if (args == null || args.isBlank()) {
            return "{}";
        }
        try {
            JsonNode node = objectMapper.readTree(args);
            return canonicalizeNode(node);
        } catch (Exception e) {
            return args.toLowerCase(Locale.ROOT).trim();
        }
    }

    private String canonicalizeNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        if (node.isObject()) {
            TreeMap<String, String> sortedFields = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                sortedFields.put(entry.getKey(), canonicalizeNode(entry.getValue()));
            }
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, String> entry : sortedFields.entrySet()) {
                if (!first) sb.append(",");
                first = false;
                sb.append(entry.getKey()).append("=").append(entry.getValue());
            }
            sb.append("}");
            return sb.toString();
        }
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(canonicalizeNode(node.get(i)));
            }
            sb.append("]");
            return sb.toString();
        }
        if (node.isTextual()) {
            String[] tokens = node.asText().toLowerCase(Locale.ROOT).trim().split("\\s+");
            Arrays.sort(tokens);
            return "\"" + String.join(" ", tokens) + "\"";
        }
        return node.asText();
    }

    private String truncatePreview(String text) {
        if (text == null || text.isEmpty()) {
            return "（空结果）";
        }
        return text.length() <= TOOL_RESULT_PREVIEW_LIMIT
                ? text
                : text.substring(0, TOOL_RESULT_PREVIEW_LIMIT) + "...";
    }

    private record ExecutedToolOutcome(String fnName, String content, String reasoning, boolean isError) {}

    private static class ReActTerminalException extends RuntimeException {
        ReActTerminalException(String message) {
            super(message);
        }
    }
}
