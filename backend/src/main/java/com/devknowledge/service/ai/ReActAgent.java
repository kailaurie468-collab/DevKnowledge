package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.TokenCounterService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.regex.Pattern;

/**
 * ReAct (Reasoning + Acting) Agent 引擎
 * 纯响应式管道编排：
 * 1. 全程无 block()、无裸 subscribe()，下游 cancel 自动沿 Reactor 订阅链实时向上传播并销毁上游连接；
 * 2. 严格遵循标准 OpenAI tool_calls / role="tool" 协议，单轮多工具支持并发非阻塞执行（concurrency=4，单工具 15s 超时）；
 *    结果落预分配槽 outcomes[seq]，全部完成后严格按 0..N-1 原序回注 1 assistant(toolCalls) + N role="tool"；
 * 3. 运行期异常/超时经 onErrorResume 转 isError=true role="tool" 回注自愈（受 consecutiveAllFail < 2 兜底）；
 *    缺失/非法/未注册函数名及坏 JSON 维持既定 ERROR + DONE 终止流；
 * 4. 集成 ContextOrchestrator 预算编排与全会话参数规范化签名去重（拦截 A->B->A->B 死循环）。
 */
@Component
public class ReActAgent {

    private static final Logger log = LoggerFactory.getLogger(ReActAgent.class);
    /** Reactor Context key：记录流式阶段捕获到的托管额度/业务状态异常（402/403/429/503），供上游免记 AI_ERROR 与弱信号 */
    public static final String BUSINESS_STATUS_ERROR_CONTEXT_KEY =
            ReActAgent.class.getName() + ".businessStatusError";

    public static Context attachBusinessStatusErrorRef(AtomicReference<ResponseStatusException> ref) {
        return ref != null
                ? Context.of(BUSINESS_STATUS_ERROR_CONTEXT_KEY, ref)
                : Context.empty();
    }

    private static final int DEFAULT_MAX_ITERATIONS = 5;
    private static final int ABSOLUTE_MAX_ITERATIONS = 8;
    private static final int TOOL_RESULT_PREVIEW_LIMIT = 500;
    private static final int TOOL_EXECUTION_CONCURRENCY = 4;
    private static final Duration DEFAULT_TOOL_EXECUTION_TIMEOUT = Duration.ofSeconds(15);
    private static final Pattern FUNCTION_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    private final AiProviderFactory aiProviderFactory;
    private final ContextOrchestrator contextOrchestrator;
    private final Duration toolExecutionTimeout;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ReActAgent(AiProviderFactory aiProviderFactory) {
        this(aiProviderFactory, new ContextOrchestrator(new TokenCounterService()), DEFAULT_TOOL_EXECUTION_TIMEOUT);
    }

    @Autowired
    public ReActAgent(AiProviderFactory aiProviderFactory, ContextOrchestrator contextOrchestrator) {
        this(aiProviderFactory, contextOrchestrator, DEFAULT_TOOL_EXECUTION_TIMEOUT);
    }

    /**
     * 可指定单工具超时时间的构造器（便于单元测试快速覆盖超时自愈场景）。
     */
    public ReActAgent(AiProviderFactory aiProviderFactory,
                      ContextOrchestrator contextOrchestrator,
                      Duration toolExecutionTimeout) {
        this.aiProviderFactory = aiProviderFactory;
        this.contextOrchestrator = contextOrchestrator != null
                ? contextOrchestrator
                : new ContextOrchestrator(new TokenCounterService());
        this.toolExecutionTimeout = (toolExecutionTimeout != null
                && !toolExecutionTimeout.isNegative()
                && !toolExecutionTimeout.isZero())
                ? toolExecutionTimeout
                : DEFAULT_TOOL_EXECUTION_TIMEOUT;
    }

    // ==================== 单轮兼容入口（零破坏既有调用方） ====================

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
        return runWithHistory(
                config,
                systemPrompt,
                List.of(),
                userMessage != null ? userMessage : "",
                tools,
                handlers,
                maxIterations,
                toolCallCounts,
                this.contextOrchestrator
        );
    }

    // ==================== 多轮历史标准入口 ====================

    /**
     * 带多轮对话历史的 ReAct 推理入口（使用默认 ContextOrchestrator）。
     */
    public Flux<AiChunk> runWithHistory(UserAiConfig config,
                                        String systemPrompt,
                                        List<AiProviderAdapter.ChatMessage> history,
                                        String userMessage,
                                        List<AiFunction> tools,
                                        Map<String, ToolHandler> handlers,
                                        int maxRounds) {
        return runWithHistory(
                config, systemPrompt, history, userMessage, tools, handlers, maxRounds, null, this.contextOrchestrator);
    }

    /**
     * 带多轮对话历史与工具调用次数追踪的 ReAct 推理入口（使用默认 ContextOrchestrator）。
     */
    public Flux<AiChunk> runWithHistory(UserAiConfig config,
                                        String systemPrompt,
                                        List<AiProviderAdapter.ChatMessage> history,
                                        String userMessage,
                                        List<AiFunction> tools,
                                        Map<String, ToolHandler> handlers,
                                        int maxRounds,
                                        Map<String, AtomicInteger> toolCallCounts) {
        return runWithHistory(
                config, systemPrompt, history, userMessage, tools, handlers, maxRounds, toolCallCounts, this.contextOrchestrator);
    }

    /**
     * 带多轮对话历史、工具调用统计与自定义 ContextOrchestrator 的 ReAct 推理核心入口。
     */
    public Flux<AiChunk> runWithHistory(UserAiConfig config,
                                        String systemPrompt,
                                        List<AiProviderAdapter.ChatMessage> history,
                                        String userMessage,
                                        List<AiFunction> tools,
                                        Map<String, ToolHandler> handlers,
                                        int maxRounds,
                                        Map<String, AtomicInteger> toolCallCounts,
                                        ContextOrchestrator orchestrator) {
        return runWithHistory(
                config, systemPrompt, history, userMessage, tools, handlers,
                maxRounds, toolCallCounts, orchestrator, null);
    }

    /**
     * 带多轮对话历史、工具调用统计、自定义 ContextOrchestrator 及编排结果观测器的 ReAct 推理核心入口。
     */
    public Flux<AiChunk> runWithHistory(UserAiConfig config,
                                        String systemPrompt,
                                        List<AiProviderAdapter.ChatMessage> history,
                                        String userMessage,
                                        List<AiFunction> tools,
                                        Map<String, ToolHandler> handlers,
                                        int maxRounds,
                                        Map<String, AtomicInteger> toolCallCounts,
                                        ContextOrchestrator orchestrator,
                                        AtomicReference<ContextOrchestrator.OrchestrationResult> lastOrchestrationRef) {

        int effectiveMax = Math.max(1, Math.min(maxRounds, ABSOLUTE_MAX_ITERATIONS));
        ContextOrchestrator effectiveOrchestrator = orchestrator != null ? orchestrator : this.contextOrchestrator;

        return Flux.deferContextual(ctx -> {
            if (config == null) {
                return Flux.just(AiChunk.error("AI 配置不能为空"), AiChunk.done());
            }

            AtomicInteger currentRoundRef = new AtomicInteger(0);
            AtomicBoolean hasEmittedOutput = new AtomicBoolean(false);

            return Flux.defer(() -> {
                log.info("ReAct Agent 启动，maxRounds={}, historySize={}",
                        effectiveMax, history != null ? history.size() : 0);
                AiProviderAdapter adapter = aiProviderFactory.getAdapter(config.getProvider());

                List<AiProviderAdapter.ChatMessage> messages = Collections.synchronizedList(new ArrayList<>());
                if (history != null && !history.isEmpty()) {
                    for (AiProviderAdapter.ChatMessage h : history) {
                        if (h != null) {
                            messages.add(h);
                        }
                    }
                }
                if (userMessage != null) {
                    messages.add(AiProviderAdapter.ChatMessage.user(userMessage));
                } else if (messages.isEmpty()) {
                    messages.add(AiProviderAdapter.ChatMessage.user(""));
                }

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
                        toolCallCounts,
                        effectiveOrchestrator,
                        lastOrchestrationRef,
                        currentRoundRef,
                        hasEmittedOutput
                );
            }).onErrorResume(e -> {
                boolean canPropagateStatusError = currentRoundRef.get() == 0 && !hasEmittedOutput.get();
                if (e instanceof ResponseStatusException rse) {
                    if (canPropagateStatusError) {
                        log.warn("ReAct 推理前置状态异常直接透传: status={}, reason={}",
                                rse.getStatusCode().value(),
                                SensitiveDataSanitizer.sanitize(rse.getReason()));
                        return Flux.error(rse);
                    }
                    int statusCode = rse.getStatusCode().value();
                    if ((statusCode == 402 || statusCode == 403 || statusCode == 429 || statusCode == 503)
                            && ctx.hasKey(BUSINESS_STATUS_ERROR_CONTEXT_KEY)) {
                        AtomicReference<ResponseStatusException> ref = ctx.get(BUSINESS_STATUS_ERROR_CONTEXT_KEY);
                        if (ref != null) {
                            ref.set(rse);
                        }
                    }
                    String rawReason = rse.getReason();
                    String cleanReason = (rawReason != null && !rawReason.isBlank())
                            ? SensitiveDataSanitizer.sanitize(rawReason)
                            : defaultStatusReason(statusCode);
                    log.warn("ReAct 流式阶段状态异常: status={}, reason={}", statusCode, cleanReason);
                    return Flux.just(AiChunk.error(cleanReason), AiChunk.done());
                }
                if (e instanceof AccessDeniedException ade) {
                    if (canPropagateStatusError) {
                        log.warn("ReAct 推理前置权限异常直接透传: message={}",
                                SensitiveDataSanitizer.sanitize(ade.getMessage()));
                        return Flux.error(ade);
                    }
                    String cleanMsg = (ade.getMessage() != null && !ade.getMessage().isBlank())
                            ? SensitiveDataSanitizer.sanitize(ade.getMessage())
                            : "无权访问该资源";
                    log.warn("ReAct 流式阶段权限异常: message={}", cleanMsg);
                    return Flux.just(AiChunk.error(cleanMsg), AiChunk.done());
                }

                String rawMsg = e.getMessage();
                String sanitizedMsg = (rawMsg != null && !rawMsg.isBlank())
                        ? SensitiveDataSanitizer.sanitize(rawMsg)
                        : null;
                log.error("ReAct 推理终止异常: type={}, message={}",
                        e.getClass().getSimpleName(), sanitizedMsg != null ? sanitizedMsg : "未知错误");
                String displayMsg;
                if (e instanceof ReActTerminalException) {
                    displayMsg = sanitizedMsg != null ? sanitizedMsg : "AI 工具调用异常";
                } else {
                    displayMsg = "AI 调用异常: " + (sanitizedMsg != null ? sanitizedMsg : e.getClass().getSimpleName());
                }
                return Flux.just(AiChunk.error(displayMsg), AiChunk.done());
            });
        });
    }

    /**
     * 执行单轮响应式推理（上下文编排 -> 流式输出 -> 边界检查 -> 并发非阻塞工具执行 -> 原序回注 -> 下一轮）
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
                                       Map<String, AtomicInteger> toolCallCounts,
                                       ContextOrchestrator orchestrator,
                                       AtomicReference<ContextOrchestrator.OrchestrationResult> lastOrchestrationRef,
                                       AtomicInteger currentRoundRef,
                                       AtomicBoolean hasEmittedOutput) {
        return Flux.deferContextual(ctx -> {
            currentRoundRef.set(currentRound);
            // 每轮调用前经 ContextOrchestrator 检查预算，未达 70% 水位保持 Append-Only 原样不改写
            List<AiProviderAdapter.ChatMessage> rawSnapshot;
            synchronized (messages) {
                rawSnapshot = new ArrayList<>(messages);
            }
            ContextOrchestrator.OrchestrationResult orchestrated = orchestrator.orchestrate(
                    systemPrompt, rawSnapshot, tools, config);
            if (lastOrchestrationRef != null) {
                lastOrchestrationRef.set(orchestrated);
            }
            ContextOrchestrator.recordCaptureIfPresent(ctx, orchestrated);
            List<AiProviderAdapter.ChatMessage> roundMessagesSnapshot = orchestrated.messages();
            if (orchestrated.folded() || orchestrated.compacted()) {
                synchronized (messages) {
                    messages.clear();
                    messages.addAll(roundMessagesSnapshot);
                }
            }

            log.info("ReAct 第 {} 轮开始，消息数: {}", currentRound + 1, roundMessagesSnapshot.size());

            AtomicBoolean hasToolCall = new AtomicBoolean(false);
            AtomicBoolean sawThought = new AtomicBoolean(false);
            AtomicInteger toolIndexCounter = new AtomicInteger(0);
            List<AiChunk> toolCallChunks = Collections.synchronizedList(new ArrayList<>());
            StringBuilder roundTextCollector = new StringBuilder();
            StringBuilder roundThoughtCollector = new StringBuilder();

            Flux<AiChunk> streamStep = adapter.streamWithTools(systemPrompt, roundMessagesSnapshot, tools, config)
                    .handle((chunk, sink) -> {
                        if (chunk == null) {
                            return;
                        }
                        if (chunk.getType() == AiChunkType.TOOL_CALL) {
                            hasToolCall.set(true);
                            int idx = toolIndexCounter.getAndIncrement();
                            String fallbackThought = sawThought.get() ? roundThoughtCollector.toString() : null;
                            AiChunk validated = validateAndNormalizeToolCall(
                                    chunk, handlers, currentRound, idx, fallbackThought);
                            toolCallChunks.add(validated);
                            hasEmittedOutput.set(true);
                            // 下发携带 toolCallId 的标准 tool_call 事件供 SSE 与前端精确配对
                            sink.next(AiChunk.toolCall(
                                    validated.getToolCallId(),
                                    validated.getFunctionName(),
                                    validated.getArguments(),
                                    null));
                            return;
                        }
                        if (chunk.getType() == AiChunkType.TEXT) {
                            if (chunk.getContent() != null && !chunk.getContent().isEmpty()) {
                                roundTextCollector.append(chunk.getContent());
                                hasEmittedOutput.set(true);
                            }
                            sink.next(chunk);
                            return;
                        }
                        if (chunk.getType() == AiChunkType.THOUGHT) {
                            sawThought.set(true);
                            if (chunk.getContent() != null && !chunk.getContent().isEmpty()) {
                                roundThoughtCollector.append(chunk.getContent());
                                hasEmittedOutput.set(true);
                            }
                            sink.next(chunk);
                            return;
                        }
                        if (chunk.getType() == AiChunkType.WARNING) {
                            hasEmittedOutput.set(true);
                            sink.next(chunk);
                            return;
                        }
                        if (chunk.getType() == AiChunkType.ERROR) {
                            String errMsg = chunk.getContent() != null && !chunk.getContent().isBlank()
                                    ? SensitiveDataSanitizer.sanitize(chunk.getContent())
                                    : "AI 流式响应错误";
                            sink.error(new ReActTerminalException(errMsg));
                        }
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

                List<AiChunk> validatedBatch;
                synchronized (toolCallChunks) {
                    validatedBatch = new ArrayList<>(toolCallChunks);
                }

                // 3. 死循环检测（对比全会话历史签名及同轮重复签名，拦截 A->B->A->B）
                List<String> roundSignatures = new ArrayList<>(validatedBatch.size());
                Set<String> currentRoundSet = new HashSet<>();
                for (AiChunk tc : validatedBatch) {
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

                // 4. 为本轮工具调用编排 seq，并发非阻塞执行（concurrency=4，单工具 15s 超时），结果落预分配槽 outcomes[seq]
                List<IndexedToolCall> indexed = new ArrayList<>(validatedBatch.size());
                for (int seq = 0; seq < validatedBatch.size(); seq++) {
                    indexed.add(new IndexedToolCall(seq, validatedBatch.get(seq)));
                }
                AtomicReferenceArray<ExecutedToolOutcome> outcomes = new AtomicReferenceArray<>(indexed.size());
                AtomicBoolean anySucceeded = new AtomicBoolean(false);

                Flux<AiChunk> toolExecutionFlux = Flux.fromIterable(indexed)
                        .flatMap(ic -> executeToolReactive(ic, handlers, toolCallCounts, outcomes, anySucceeded),
                                TOOL_EXECUTION_CONCURRENCY);

                Flux<AiChunk> nextRoundFlux = Flux.defer(() -> {
                    // 全部工具完成后严格按 0..N-1 原序回注 1 assistant(toolCalls) + N role="tool"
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
                            toolCallCounts,
                            orchestrator,
                            lastOrchestrationRef,
                            currentRoundRef,
                            hasEmittedOutput
                    );
                });

                return toolExecutionFlux.concatWith(nextRoundFlux);
            });

            return streamStep.concatWith(postRoundStep);
        });
    }

    /**
     * 严格校验并标准化 tool_call：
     * 缺失/非法/未注册 function name 及损坏 JSON 参数维持 P0-T06 既定 ERROR + DONE 终止策略；
     * 缺失 toolCallId 时自动合成 call_{round}_{idx}。
     */
    private AiChunk validateAndNormalizeToolCall(AiChunk toolCall,
                                                 Map<String, ToolHandler> handlers,
                                                 int currentRound,
                                                 int indexInRound,
                                                 String fallbackThought) {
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

        String callId = (toolCall.getToolCallId() != null && !toolCall.getToolCallId().isBlank())
                ? toolCall.getToolCallId().trim()
                : ("call_" + currentRound + "_" + indexInRound);
        String effectiveReasoning = toolCall.getReasoningContent() != null
                ? toolCall.getReasoningContent()
                : fallbackThought;

        return AiChunk.toolCall(callId, fnName, normalizedArgsJson, effectiveReasoning);
    }

    /**
     * 响应式非阻塞执行单个工具（带 15s 超时保护与 onErrorResume 自愈转 isError=true），绝不调用 block()。
     */
    private Mono<AiChunk> executeToolReactive(IndexedToolCall indexedCall,
                                              Map<String, ToolHandler> handlers,
                                              Map<String, AtomicInteger> toolCallCounts,
                                              AtomicReferenceArray<ExecutedToolOutcome> outcomes,
                                              AtomicBoolean anySucceeded) {
        AiChunk toolCall = indexedCall.toolCall();
        String callId = toolCall.getToolCallId();
        String fnName = toolCall.getFunctionName();
        String fnArgs = toolCall.getArguments();
        String reasoning = toolCall.getReasoningContent();
        ToolHandler handler = handlers.get(fnName);

        log.info("响应式并发执行工具 [seq={}, id={}]: {}, argsLength={}",
                indexedCall.seq(), callId, fnName, fnArgs != null ? fnArgs.length() : 0);

        return Mono.defer(() -> {
                    Mono<String> execution = handler.execute(fnArgs);
                    return execution != null ? execution : Mono.just("");
                })
                .timeout(toolExecutionTimeout)
                .defaultIfEmpty("")
                .map(result -> {
                    log.info("工具 {} [{}] 执行完成，结果长度: {}", fnName, callId, result.length());
                    if (toolCallCounts != null) {
                        toolCallCounts.computeIfAbsent(fnName, k -> new AtomicInteger(0)).incrementAndGet();
                    }
                    if (!result.isBlank()) {
                        anySucceeded.set(true);
                    }
                    outcomes.set(indexedCall.seq(),
                            new ExecutedToolOutcome(callId, fnName, fnArgs, result, reasoning, false));
                    return AiChunk.toolResult(callId, fnName, truncatePreview(result), false);
                })
                .onErrorResume(e -> {
                    boolean timedOut = e instanceof TimeoutException;
                    log.error("工具 {} [{}] 执行{}: type={}, message={}",
                            fnName, callId, timedOut ? "超时" : "异常",
                            e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage()));
                    String errMsg = timedOut
                            ? "工具 " + fnName + " 执行超时（超过 "
                            + Math.max(1L, toolExecutionTimeout.toSeconds()) + " 秒），请调整参数或换用其他方式重试"
                            : "工具 " + fnName + " 执行失败: "
                            + (e.getMessage() != null
                            ? SensitiveDataSanitizer.sanitize(e.getMessage())
                            : e.getClass().getSimpleName());
                    outcomes.set(indexedCall.seq(),
                            new ExecutedToolOutcome(callId, fnName, fnArgs, errMsg, reasoning, true));
                    return Mono.just(AiChunk.toolResult(callId, fnName, errMsg, true));
                });
    }

    /**
     * 按标准 OpenAI 工具协议严格以 0..N-1 原序回注本轮历史：
     * 追加 1 条 assistant(toolCalls, reasoningContent) + N 条 role="tool"(toolCallId, content, isError)。
     */
    private void appendRoundConversationHistory(List<AiProviderAdapter.ChatMessage> messages,
                                                String roundText,
                                                AtomicReferenceArray<ExecutedToolOutcome> outcomes) {
        int len = outcomes.length();
        if (len == 0) {
            return;
        }
        String roundReasoning = null;
        List<ToolCall> toolCalls = new ArrayList<>(len);
        List<AiProviderAdapter.ChatMessage> toolMessages = new ArrayList<>(len);

        for (int i = 0; i < len; i++) {
            ExecutedToolOutcome outcome = outcomes.get(i);
            if (outcome == null) {
                continue;
            }
            if (outcome.reasoning() != null) {
                if (roundReasoning == null || (roundReasoning.isEmpty() && !outcome.reasoning().isEmpty())) {
                    roundReasoning = outcome.reasoning();
                }
            }
            toolCalls.add(new ToolCall(outcome.toolCallId(), outcome.fnName(), outcome.fnArgs()));
            toolMessages.add(AiProviderAdapter.ChatMessage.tool(
                    outcome.toolCallId(),
                    outcome.fnName(),
                    outcome.content() != null ? outcome.content() : "",
                    outcome.isError()));
        }

        if (toolCalls.isEmpty()) {
            return;
        }

        synchronized (messages) {
            messages.add(AiProviderAdapter.ChatMessage.assistant(
                    roundText != null ? roundText : "",
                    roundReasoning,
                    toolCalls));
            messages.addAll(toolMessages);
        }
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

    private static String defaultStatusReason(int statusCode) {
        return switch (statusCode) {
            case 402 -> "可用额度已用尽，请切换其他 AI 配置";
            case 403 -> "当前 AI 配置权限受限或已过期，请切换其他配置";
            case 429 -> "当前请求过于频繁或并发已达上限，请稍后再试";
            case 503 -> "AI 服务通道暂不可用，请稍后再试或切换其他配置";
            default -> "AI 请求受限，请稍后再试";
        };
    }

    private record IndexedToolCall(int seq, AiChunk toolCall) {}

    private record ExecutedToolOutcome(
            String toolCallId,
            String fnName,
            String fnArgs,
            String content,
            String reasoning,
            boolean isError) {}

    private static class ReActTerminalException extends RuntimeException {
        ReActTerminalException(String message) {
            super(message);
        }
    }
}
