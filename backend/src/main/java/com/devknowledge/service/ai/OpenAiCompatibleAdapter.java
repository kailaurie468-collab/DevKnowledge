package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * OpenAI 兼容格式适配器
 * 支持所有兼容 OpenAI API 格式的服务商：OpenAI、DeepSeek、小米、自定义。
 * 特性：
 * 1. 全链路使用 LinkedHashMap 固定 JSON 键序，保障 KV Cache 前缀命中率；
 * 2. 标准 OpenAI tool_calls / role=tool(tool_call_id) 协议与流式 index 增量聚合；
 * 3. 精准保真 DeepSeek 等思考模型的 reasoning_content（同轮必带含空串、跨轮剥离、非思考模型省略防 OpenAI 400）；
 * 4. 流式取消态 doOnCancel 补记已累积 content + reasoning 至 LlmUsageCapture（AtomicBoolean 防重）；
 * 5. 提供非流式 completeStructured 供 StructuredOutputHelper 三级降级复用。
 */
@Component
public class OpenAiCompatibleAdapter implements AiProviderAdapter {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleAdapter.class);
    /** 连接测试时通过 Reactor Context 透传的原始 usage 与 KV Cache 字段探测捕获键 */
    public static final String USAGE_PROBE_CONTEXT_KEY = "devknowledge.aiUsageProbeCapture";

    /** 上游 usage 与 KV Cache 缓存字段探测快照（仅供连接测试诊断，不含任何密钥或文本内容） */
    public record UsageProbeSnapshot(
            boolean usageReported,
            boolean kvCacheFieldSupported,
            String kvCacheFieldName,
            List<String> usageKeys
    ) {}

    public static java.util.function.Function<reactor.util.context.Context, reactor.util.context.Context> attachUsageProbe(
            AtomicReference<UsageProbeSnapshot> holder) {
        return ctx -> holder != null ? ctx.put(USAGE_PROBE_CONTEXT_KEY, holder) : ctx;
    }

    /** 流式 SSE 有效数据帧间最大允许静默等待时间，防止代理/上游 TCP 半开或持续空心跳导致连接无限挂死 */
    private static final Duration DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT = Duration.ofSeconds(45);
    /** 上游 TCP 建连超时 */
    private static final int CONNECT_TIMEOUT_MILLIS = 15_000;
    /** 上游响应头首包超时（仅作用于 HTTP 响应头，不限制长流式响应体时长） */
    private static final Duration RESPONSE_HEADER_TIMEOUT = Duration.ofSeconds(60);
    /** 非流式结构化调用默认超时 */
    private static final Duration DEFAULT_STRUCTURED_TIMEOUT = Duration.ofSeconds(30);
    /** 提升单响应块缓冲上限至 2MB，避免大 JSON 响应触发 256KB DataBufferLimitException */
    private static final int MAX_IN_MEMORY_SIZE = 2 * 1024 * 1024;
    /** 共享编解码策略，避免每次请求重建 ExchangeStrategies */
    private static final ExchangeStrategies EXCHANGE_STRATEGIES = ExchangeStrategies.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(MAX_IN_MEMORY_SIZE))
            .build();
    /** 匹配 r1 独立词段（避免误匹配 router1 等非推理模型名） */
    private static final Pattern R1_TOKEN_PATTERN = Pattern.compile("(?:^|[-/_:.])r1(?:$|[-/_:.])");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OutboundUrlValidator outboundUrlValidator;
    private final Duration baseStreamChunkIdleTimeout;
    private volatile Duration streamChunkIdleTimeout;
    private volatile RuntimeConfigReader configReader;
    private volatile PlatformTokenGrantService platformTokenGrantService;
    private volatile TokenCounterService tokenCounterService;
    private final ReactorClientHttpConnector clientHttpConnector;
    /** 共享单例 WebClient：按次请求动态传入完整 URI 与 Authorization Header，避免重复构建编解码与客户端实例 */
    private final WebClient webClient;

    public OpenAiCompatibleAdapter(OutboundUrlValidator outboundUrlValidator) {
        this(outboundUrlValidator, DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT);
    }

    @Autowired
    public OpenAiCompatibleAdapter(
            OutboundUrlValidator outboundUrlValidator,
            @Value("${app.ai.stream-idle-timeout-seconds:45}") long streamIdleTimeoutSeconds) {
        this(outboundUrlValidator,
                streamIdleTimeoutSeconds > 0
                        ? Duration.ofSeconds(streamIdleTimeoutSeconds)
                        : DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT);
    }

    /**
     * 可指定流式单帧空闲超时的构造器（便于单元测试快速覆盖超时场景）。
     */
    public OpenAiCompatibleAdapter(OutboundUrlValidator outboundUrlValidator, Duration streamChunkIdleTimeout) {
        this.outboundUrlValidator = Objects.requireNonNull(outboundUrlValidator, "outboundUrlValidator 不能为空");
        Duration resolvedBase = (streamChunkIdleTimeout != null && !streamChunkIdleTimeout.isNegative()
                && !streamChunkIdleTimeout.isZero())
                ? streamChunkIdleTimeout
                : DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT;
        this.baseStreamChunkIdleTimeout = resolvedBase;
        this.streamChunkIdleTimeout = resolvedBase;
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MILLIS)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .responseTimeout(RESPONSE_HEADER_TIMEOUT);
        this.clientHttpConnector = new ReactorClientHttpConnector(httpClient);
        this.webClient = WebClient.builder()
                .clientConnector(this.clientHttpConnector)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .exchangeStrategies(EXCHANGE_STRATEGIES)
                .build();
    }

    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader configReader) {
        this.configReader = configReader;
        if (configReader != null) {
            refreshFromConfig();
            configReader.registerListener("ai.", this::refreshFromConfig);
        }
    }

    @Autowired(required = false)
    public void setPlatformTokenGrantService(PlatformTokenGrantService platformTokenGrantService) {
        this.platformTokenGrantService = platformTokenGrantService;
    }

    @Autowired(required = false)
    public void setTokenCounterService(TokenCounterService tokenCounterService) {
        this.tokenCounterService = tokenCounterService;
    }

    /**
     * 从动态运行配置中心刷新 AI 流式空闲超时时间。
     */
    public void refreshFromConfig() {
        RuntimeConfigReader reader = this.configReader;
        if (reader == null) {
            return;
        }
        long fallbackSeconds = Math.max(1L, baseStreamChunkIdleTimeout.toSeconds());
        long configuredSeconds = reader.getLong("ai.stream_idle_timeout_seconds", fallbackSeconds);
        this.streamChunkIdleTimeout = configuredSeconds > 0
                ? Duration.ofSeconds(configuredSeconds)
                : baseStreamChunkIdleTimeout;
    }

    public Duration getStreamChunkIdleTimeout() {
        return this.streamChunkIdleTimeout;
    }

    @Override
    public String getProviderName() {
        return "openai-compatible";
    }

    @Override
    public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig config) {
        return streamCompletion(systemPrompt, userMessage, config, null);
    }

    /**
     * 支持真实 usage 回调与取消态用量补记的流式对话：
     * 请求默认携带 stream_options.include_usage=true；若上游返回 400 且报错包含 stream_options，
     * 自动去掉 stream_options 重试一次。上游返回 usage 时触发 onUsage 与 Reactor Context 中的 LlmUsageCapture；
     * 下游取消时通过 doOnCancel（AtomicBoolean 防重）将已累积 content + reasoning 补记入 LlmUsageCapture。
     */
    public Flux<String> streamCompletion(String systemPrompt,
                                         String userMessage,
                                         UserAiConfig config,
                                         Consumer<LlmUsageCapture.UsageSnapshot> onUsage) {
        return Flux.deferContextual(ctx ->
                Mono.fromCallable(() -> validateConfigAndOutboundUrl(config))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMapMany(remainingGrantOpt -> {
                            URI completionsUri = resolveChatCompletionsUri(config);
                            String authHeader = buildAuthHeader(config);
                            LlmUsageCapture contextCapture = LlmUsageCapture.fromContext(ctx);
                            @SuppressWarnings("unchecked")
                            AtomicReference<UsageProbeSnapshot> usageProbeRef =
                                    ctx.getOrDefault(USAGE_PROBE_CONTEXT_KEY, null);

                            String safeSystem = systemPrompt != null ? systemPrompt : "";
                            String safeUser = userMessage != null ? userMessage : "";

                            List<Map<String, Object>> msgList = new ArrayList<>(2);
                            msgList.add(orderedMessage("system", safeSystem));
                            msgList.add(orderedMessage("user", safeUser));

                            Map<String, Object> body = new LinkedHashMap<>();
                            body.put("model", config.getModel());
                            body.put("messages", msgList);
                            Integer effectiveMaxTokens = resolveEffectiveMaxTokens(
                                    config, null, remainingGrantOpt.orElse(null));
                            if (effectiveMaxTokens != null) {
                                body.put("max_tokens", effectiveMaxTokens);
                            }
                            body.put("stream", true);
                            body.put("stream_options", orderedStreamOptions());

                            AtomicReference<LlmUsageCapture.UsageSnapshot> latestUsage = new AtomicReference<>();
                            AtomicBoolean reported = new AtomicBoolean(false);
                            StringBuffer outputCollector = new StringBuffer();
                            StringBuffer reasoningCollector = new StringBuffer();
                            List<ChatMessage> userMessages = List.of(ChatMessage.user(safeUser));

                            UUID grantId = config.getGrantId();
                            PlatformTokenGrantService grantService = this.platformTokenGrantService;
                            AtomicBoolean slotAcquired = new AtomicBoolean(false);
                            if (grantId != null && grantService != null) {
                                if (!grantService.acquireInFlightSlot(grantId)) {
                                    return Flux.error(new ResponseStatusException(
                                            HttpStatus.TOO_MANY_REQUESTS,
                                            "该官方赠送额度当前并发请求已达上限，请稍后再试"));
                                }
                                slotAcquired.set(true);
                            }

                            Runnable releaseSlot = () -> {
                                if (slotAcquired.compareAndSet(true, false) && grantService != null) {
                                    grantService.releaseInFlightSlot(grantId);
                                }
                            };

                            try {
                                Flux<String> stream = postStreamWithUsageFallback(completionsUri, authHeader, body)
                                        .doOnNext(chunk -> {
                                            log.debug("AI 流式补全响应块已接收");
                                            captureUsageFromChunk(chunk, latestUsage, usageProbeRef);
                                            JsonNode delta = extractDelta(chunk);
                                            if (delta != null && delta.has("reasoning_content")
                                                    && !delta.get("reasoning_content").isNull()) {
                                                String r = delta.get("reasoning_content").asText();
                                                if (!r.isEmpty()) {
                                                    reasoningCollector.append(r);
                                                }
                                            }
                                        })
                                        .handle((JsonNode chunk, reactor.core.publisher.SynchronousSink<String> sink) -> {
                                            String text = extractContentText(chunk);
                                            if (text != null && !text.isEmpty()) {
                                                outputCollector.append(text);
                                                sink.next(text);
                                            }
                                        })
                                        .doOnComplete(() -> {
                                            if (reported.compareAndSet(false, true)) {
                                                reportRoundUsage(
                                                        config,
                                                        latestUsage.get(),
                                                        onUsage,
                                                        contextCapture,
                                                        safeSystem,
                                                        userMessages,
                                                        combineOutputAndReasoning(
                                                                outputCollector.toString(),
                                                                reasoningCollector.toString()));
                                            }
                                        })
                                        .doOnError(err -> {
                                            String partial = combineOutputAndReasoning(
                                                    outputCollector.toString(),
                                                    reasoningCollector.toString());
                                            boolean shouldCharge = latestUsage.get() != null
                                                    || !partial.isEmpty()
                                                    || (grantId != null && !isNonBillableUpstreamError(err));
                                            if (shouldCharge && reported.compareAndSet(false, true)) {
                                                reportRoundUsage(
                                                        config,
                                                        latestUsage.get(),
                                                        onUsage,
                                                        contextCapture,
                                                        safeSystem,
                                                        userMessages,
                                                        partial);
                                            }
                                        })
                                        .doOnCancel(() -> {
                                            if (reported.compareAndSet(false, true)) {
                                                String partial = combineOutputAndReasoning(
                                                        outputCollector.toString(),
                                                        reasoningCollector.toString());
                                                if (grantId != null || latestUsage.get() != null || !partial.isEmpty()) {
                                                    reportRoundUsage(
                                                            config,
                                                            latestUsage.get(),
                                                            onUsage,
                                                            contextCapture,
                                                            safeSystem,
                                                            userMessages,
                                                            partial);
                                                }
                                            }
                                        });

                                if (isManagedGrant(config)) {
                                    stream = stream.onErrorMap(err -> sanitizeManagedGrantError(config, err));
                                }

                                return stream
                                        .doOnTerminate(releaseSlot)
                                        .doFinally(signal -> releaseSlot.run());
                            } catch (Throwable ex) {
                                releaseSlot.run();
                                return Flux.error(ex);
                            }
                        }));
    }

    @Override
    public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                         List<AiFunction> tools, UserAiConfig config) {
        return streamWithTools(systemPrompt, messages, tools, config, null);
    }

    /**
     * 支持标准 OpenAI Function Calling、reasoning_content 精准保真、取消态用量补记与真实 usage 回调的流式对话。
     */
    public Flux<AiChunk> streamWithTools(String systemPrompt,
                                         List<ChatMessage> messages,
                                         List<AiFunction> tools,
                                         UserAiConfig config,
                                         Consumer<LlmUsageCapture.UsageSnapshot> onUsage) {
        return Flux.deferContextual(ctx ->
                Mono.fromCallable(() -> validateConfigAndOutboundUrl(config))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMapMany(remainingGrantOpt -> {
                            URI completionsUri = resolveChatCompletionsUri(config);
                            String authHeader = buildAuthHeader(config);
                            LlmUsageCapture contextCapture = LlmUsageCapture.fromContext(ctx);
                            @SuppressWarnings("unchecked")
                            AtomicReference<UsageProbeSnapshot> usageProbeRef =
                                    ctx.getOrDefault(USAGE_PROBE_CONTEXT_KEY, null);

                            String safeSystem = systemPrompt != null ? systemPrompt : "";
                            List<ChatMessage> safeMessages = messages != null ? List.copyOf(messages) : List.of();
                            String modelName = config.getModel();

                            List<Map<String, Object>> msgList = serializeMessages(safeSystem, safeMessages, modelName);
                            List<Map<String, Object>> toolList = serializeTools(tools);

                            Map<String, Object> body = new LinkedHashMap<>();
                            body.put("model", modelName);
                            body.put("messages", msgList);
                            // 仅在存在工具定义时才发送 tools 字段，避免空数组触发严格 OpenAI 兼容网关 400
                            if (!toolList.isEmpty()) {
                                body.put("tools", toolList);
                            }
                            Integer effectiveMaxTokens = resolveEffectiveMaxTokens(
                                    config, null, remainingGrantOpt.orElse(null));
                            if (effectiveMaxTokens != null) {
                                body.put("max_tokens", effectiveMaxTokens);
                            }
                            body.put("stream", true);
                            body.put("stream_options", orderedStreamOptions());

                            log.info("调用 AI (tools): provider={}, model={}, tools={}",
                                    config.getProvider(), modelName, toolList.size());

                            // 每次订阅独立维护工具调用、思考、截断原因与 usage 状态，使用线程安全容器兼容取消回调
                            StringBuffer reasoningBuilder = new StringBuffer();
                            StringBuffer contentBuilder = new StringBuffer();
                            AtomicBoolean sawReasoningField = new AtomicBoolean(false);
                            TreeMap<Integer, ToolCallAccumulator> toolAcc = new TreeMap<>();
                            AtomicReference<LlmUsageCapture.UsageSnapshot> latestUsage = new AtomicReference<>();
                            AtomicReference<String> finishReasonRef = new AtomicReference<>();
                            AtomicBoolean reported = new AtomicBoolean(false);
                            int syntheticRound = countAssistantToolTurns(safeMessages);

                            UUID grantId = config.getGrantId();
                            PlatformTokenGrantService grantService = this.platformTokenGrantService;
                            AtomicBoolean slotAcquired = new AtomicBoolean(false);
                            if (grantId != null && grantService != null) {
                                if (!grantService.acquireInFlightSlot(grantId)) {
                                    return Flux.error(new ResponseStatusException(
                                            HttpStatus.TOO_MANY_REQUESTS,
                                            "该官方赠送额度当前并发请求已达上限，请稍后再试"));
                                }
                                slotAcquired.set(true);
                            }

                            Runnable releaseSlot = () -> {
                                if (slotAcquired.compareAndSet(true, false) && grantService != null) {
                                    grantService.releaseInFlightSlot(grantId);
                                }
                            };

                            try {
                                Flux<AiChunk> stream = postStreamWithUsageFallback(completionsUri, authHeader, body)
                                        .doOnNext(chunk -> {
                                            log.debug("AI 流式响应块已接收");
                                            captureUsageFromChunk(chunk, latestUsage, usageProbeRef);
                                            String fr = extractFinishReason(chunk);
                                            if (fr != null && !fr.isBlank()) {
                                                finishReasonRef.set(fr);
                                            }
                                        })
                                        .doOnError(e -> {
                                            if (grantId != null && (e instanceof WebClientResponseException || e instanceof WebClientRequestException)) {
                                                log.error("托管 AI 流式调用错误: grantId={}, type={}",
                                                        grantId, e.getClass().getSimpleName());
                                            } else {
                                                log.error("AI 流式调用错误: type={}, message={}",
                                                        e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage()));
                                            }
                                        })
                                        .doOnComplete(() -> log.info("AI 流式调用完成"))
                                        .flatMapIterable(chunk -> {
                                            JsonNode delta = extractDelta(chunk);
                                            if (delta == null) {
                                                return handleNonDeltaMessageChunk(
                                                        chunk, reasoningBuilder, contentBuilder, sawReasoningField, toolAcc);
                                            }

                                            List<AiChunk> emitted = new ArrayList<>(2);

                                            // 1. 记录上游是否出现 reasoning_content 字段，并实时发射非空思考片段
                                            if (delta.has("reasoning_content") && !delta.get("reasoning_content").isNull()) {
                                                sawReasoningField.set(true);
                                                String r = delta.get("reasoning_content").asText();
                                                if (!r.isEmpty()) {
                                                    reasoningBuilder.append(r);
                                                    emitted.add(AiChunk.thought(r));
                                                }
                                            }

                                            // 2. 按 index 聚合工具调用分片（id 仅非空首次写入不覆盖，流结束后统一发出）
                                            JsonNode toolCalls = delta.get("tool_calls");
                                            if (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()) {
                                                accumulateToolCallDeltas(toolCalls, toolAcc);
                                            }

                                            // 3. 实时发送文本增量（打字机效果，不因同帧含 tool_calls 而丢文本）
                                            if (delta.has("content") && !delta.get("content").isNull()) {
                                                String c = delta.get("content").asText();
                                                if (!c.isEmpty()) {
                                                    contentBuilder.append(c);
                                                    emitted.add(AiChunk.text(c));
                                                }
                                            }

                                            return emitted;
                                        })
                                        .concatWith(Flux.defer(() -> {
                                            String reasoningText = reasoningBuilder.toString();
                                            // 命中上游 reasoning_content 或推理模型时保留非 null（含空串），否则为 null 防 OpenAI 400
                                            String chunkReasoning = (sawReasoningField.get() || isReasoningModel(modelName))
                                                    ? reasoningText
                                                    : null;

                                            log.info("AI 输出汇总 - reasoning长度: {}, toolCall数量: {}",
                                                    reasoningText.length(), toolAcc.size());

                                            List<AiChunk> result = new ArrayList<>();
                                            StringBuilder fallbackOutput = new StringBuilder(
                                                    combineOutputAndReasoning(contentBuilder.toString(), reasoningText));

                                            for (Map.Entry<Integer, ToolCallAccumulator> entry : toolAcc.entrySet()) {
                                                int idx = entry.getKey();
                                                ToolCallAccumulator acc = entry.getValue();
                                                String callId = !acc.id.isEmpty()
                                                        ? acc.id
                                                        : ("call_" + syntheticRound + "_" + idx);
                                                String fnName = acc.name;
                                                String fnArgs = acc.arguments.toString();
                                                if (!fnName.isEmpty() && fnArgs.isEmpty()) {
                                                    fnArgs = "{}";
                                                }
                                                log.info("AI 请求调用工具 [{}]: id={}, name={}, argsLength={}",
                                                        idx, callId, fnName, fnArgs.length());
                                                if (!fallbackOutput.isEmpty()) {
                                                    fallbackOutput.append('\n');
                                                }
                                                fallbackOutput.append(fnName).append(' ').append(fnArgs);
                                                result.add(AiChunk.toolCall(callId, fnName, fnArgs, chunkReasoning));
                                            }

                                            if ("length".equalsIgnoreCase(finishReasonRef.get())) {
                                                log.warn("AI 单次流式输出触发长度上限截断: provider={}, model={}, maxTokens={}",
                                                        config.getProvider(), modelName, effectiveMaxTokens);
                                                result.add(AiChunk.warning(
                                                        "模型单次输出已达到长度上限（finish_reason=length），末尾内容可能未完整生成。可在 AI 设置调大 max_tokens 或拆分需求分段生成。"));
                                            }

                                            if (reported.compareAndSet(false, true)) {
                                                reportRoundUsage(
                                                        config,
                                                        latestUsage.get(),
                                                        onUsage,
                                                        contextCapture,
                                                        safeSystem,
                                                        safeMessages,
                                                        fallbackOutput.toString());
                                            }

                                            return Flux.fromIterable(result);
                                        }))
                                        .doOnError(err -> {
                                            String partial = combineOutputAndReasoning(
                                                    contentBuilder.toString(),
                                                    reasoningBuilder.toString());
                                            boolean shouldCharge = latestUsage.get() != null
                                                    || !partial.isEmpty()
                                                    || (grantId != null && !isNonBillableUpstreamError(err));
                                            if (shouldCharge && reported.compareAndSet(false, true)) {
                                                reportRoundUsage(
                                                        config,
                                                        latestUsage.get(),
                                                        onUsage,
                                                        contextCapture,
                                                        safeSystem,
                                                        safeMessages,
                                                        partial);
                                            }
                                        })
                                        .doOnCancel(() -> {
                                            if (reported.compareAndSet(false, true)) {
                                                String partial = combineOutputAndReasoning(
                                                        contentBuilder.toString(),
                                                        reasoningBuilder.toString());
                                                if (grantId != null || latestUsage.get() != null || !partial.isEmpty()) {
                                                    reportRoundUsage(
                                                            config,
                                                            latestUsage.get(),
                                                            onUsage,
                                                            contextCapture,
                                                            safeSystem,
                                                            safeMessages,
                                                            partial);
                                                }
                                            }
                                        });

                                if (isManagedGrant(config)) {
                                    stream = stream.onErrorMap(err -> sanitizeManagedGrantError(config, err));
                                }

                                return stream
                                        .doOnTerminate(releaseSlot)
                                        .doFinally(signal -> releaseSlot.run());
                            } catch (Throwable ex) {
                                releaseSlot.run();
                                return Flux.error(ex);
                            }
                        }));
    }

    /**
     * 非流式结构化输出调用（复用 OutboundUrlValidator 切 boundedElastic + 2MB 缓冲 + LlmUsageCapture）。
     */
    @Override
    public Mono<String> completeStructured(UserAiConfig config,
                                           List<ChatMessage> messages,
                                           Map<String, Object> responseFormat,
                                           int maxTokens,
                                           Duration timeout) {
        return Mono.deferContextual(ctx ->
                Mono.fromCallable(() -> validateConfigAndOutboundUrl(config))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMap(remainingGrantOpt -> {
                            URI completionsUri = resolveChatCompletionsUri(config);
                            String authHeader = buildAuthHeader(config);
                            LlmUsageCapture contextCapture = LlmUsageCapture.fromContext(ctx);
                            List<ChatMessage> safeMessages = messages != null ? List.copyOf(messages) : List.of();
                            String modelName = config.getModel();

                            Map<String, Object> body = new LinkedHashMap<>();
                            body.put("model", modelName);
                            body.put("messages", serializeMessages(null, safeMessages, modelName));
                            if (responseFormat != null && !responseFormat.isEmpty()) {
                                body.put("response_format", responseFormat);
                            }
                            Integer requestedMaxTokens = maxTokens > 0 ? maxTokens : config.getMaxTokens();
                            Integer effectiveMaxTokens = resolveEffectiveMaxTokens(
                                    config, requestedMaxTokens, remainingGrantOpt.orElse(null));
                            if (effectiveMaxTokens != null && effectiveMaxTokens > 0) {
                                body.put("max_tokens", effectiveMaxTokens);
                            }
                            body.put("stream", false);

                            Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
                                    ? timeout
                                    : DEFAULT_STRUCTURED_TIMEOUT;

                            UUID grantId = config.getGrantId();
                            PlatformTokenGrantService grantService = this.platformTokenGrantService;
                            AtomicBoolean slotAcquired = new AtomicBoolean(false);
                            AtomicBoolean reported = new AtomicBoolean(false);
                            if (grantId != null && grantService != null) {
                                if (!grantService.acquireInFlightSlot(grantId)) {
                                    return Mono.error(new ResponseStatusException(
                                            HttpStatus.TOO_MANY_REQUESTS,
                                            "该官方赠送额度当前并发请求已达上限，请稍后再试"));
                                }
                                slotAcquired.set(true);
                            }

                            Runnable releaseSlot = () -> {
                                if (slotAcquired.compareAndSet(true, false) && grantService != null) {
                                    grantService.releaseInFlightSlot(grantId);
                                }
                            };

                            try {
                                Mono<String> call = webClient.post()
                                        .uri(completionsUri)
                                        .header(HttpHeaders.AUTHORIZATION, authHeader)
                                        .accept(MediaType.APPLICATION_JSON)
                                        .bodyValue(body)
                                        .retrieve()
                                        .bodyToMono(String.class)
                                        .timeout(effectiveTimeout)
                                        .flatMap(rawResponse -> {
                                            JsonNode root = tryParseTree(rawResponse);
                                            if (root == null) {
                                                return Mono.error(new IllegalStateException("AI 结构化调用返回了非 JSON 响应体"));
                                            }
                                            String upstreamError = extractUpstreamErrorMessage(root);
                                            if (upstreamError != null) {
                                                return Mono.error(new UpstreamBodyErrorException(
                                                        "上游 AI 返回错误: " + SensitiveDataSanitizer.sanitize(upstreamError)));
                                            }
                                            String content = extractMessageContent(root);
                                            String safeContent = content != null ? content : "";
                                            LlmUsageCapture.UsageSnapshot usage = extractUsageSnapshot(root);
                                            if (reported.compareAndSet(false, true)) {
                                                reportRoundUsage(config, usage, null, contextCapture, "", safeMessages, safeContent);
                                            }
                                            return Mono.just(safeContent);
                                        })
                                        .doOnError(err -> {
                                            if (grantId != null
                                                    && !isNonBillableUpstreamError(err)
                                                    && reported.compareAndSet(false, true)) {
                                                reportRoundUsage(config, null, null, contextCapture, "", safeMessages, "");
                                            }
                                        })
                                        .doOnCancel(() -> {
                                            if (grantId != null && reported.compareAndSet(false, true)) {
                                                reportRoundUsage(config, null, null, contextCapture, "", safeMessages, "");
                                            }
                                        });

                                if (isManagedGrant(config)) {
                                    call = call.onErrorMap(err -> sanitizeManagedGrantError(config, err));
                                }

                                return call
                                        .doOnTerminate(releaseSlot)
                                        .doFinally(signal -> releaseSlot.run());
                            } catch (Throwable ex) {
                                releaseSlot.run();
                                return Mono.error(ex);
                            }
                        }));
    }

    // ==================== 协议序列化与推理模型识别 ====================

    /**
     * 判断模型名是否为需要 reasoning_content 严格回传的思考模型（deepseek-reasoner / qwq / r1 / thinking）。
     */
    static boolean isReasoningModel(String model) {
        if (model == null || model.isBlank()) {
            return false;
        }
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("deepseek-reasoner")
                || normalized.contains("qwq")
                || normalized.contains("thinking")) {
            return true;
        }
        return R1_TOKEN_PATTERN.matcher(normalized).find();
    }

    /**
     * 按固定键序将对话消息序列化为标准 OpenAI 协议 JSON 结构（LinkedHashMap 利好 KV Cache）：
     * - assistant 含 toolCalls 时必发 tool_calls[i].type="function"，无文本发 content:""；
     * - role="tool" 仅发标准三键 {role, tool_call_id, content}；
     * - 同 user turn 内命中 reasoning_content 或推理模型时 assistant 必带 reasoning_content 键（含空串）；
     * - 开启新 user turn 时自动剥离历史轮次 assistant 的 reasoning_content；未命中时绝不发该键。
     */
    List<Map<String, Object>> serializeMessages(String systemPrompt, List<ChatMessage> messages, String modelName) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (systemPrompt != null) {
            result.add(orderedMessage("system", systemPrompt));
        }
        if (messages == null || messages.isEmpty()) {
            return result;
        }

        int lastUserIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (m != null && "user".equals(m.role())) {
                lastUserIndex = i;
            }
        }

        boolean modelRequiresReasoning = isReasoningModel(modelName);
        boolean currentTurnSawReasoning = false;
        for (int i = lastUserIndex + 1; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (m != null && "assistant".equals(m.role()) && m.reasoningContent() != null) {
                currentTurnSawReasoning = true;
                break;
            }
        }
        boolean includeReasoningInCurrentTurn = modelRequiresReasoning || currentTurnSawReasoning;

        for (int i = 0; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);
            if (msg == null || msg.role() == null) {
                continue;
            }
            String role = msg.role();
            if ("tool".equals(role)) {
                // 标准 OpenAI tool 消息仅发三键：{role, tool_call_id, content}，省略 name 防严格网关 400
                Map<String, Object> toolMsg = new LinkedHashMap<>();
                toolMsg.put("role", "tool");
                toolMsg.put("tool_call_id", msg.toolCallId() != null ? msg.toolCallId() : "");
                toolMsg.put("content", msg.content() != null ? msg.content() : "");
                result.add(toolMsg);
                continue;
            }

            if ("assistant".equals(role)) {
                Map<String, Object> asstMsg = new LinkedHashMap<>();
                asstMsg.put("role", "assistant");
                // 无文本时发空串 ""，避免部分中转网关拒收 content: null
                asstMsg.put("content", msg.content() != null ? msg.content() : "");

                // 仅在当前 user turn 内且命中推理模式/上游字段时携带 reasoning_content（含空串）；历史轮次剥离
                if (i > lastUserIndex && includeReasoningInCurrentTurn) {
                    asstMsg.put("reasoning_content", msg.reasoningContent() != null ? msg.reasoningContent() : "");
                }

                if (msg.hasToolCalls()) {
                    List<Map<String, Object>> serializedToolCalls = new ArrayList<>(msg.toolCalls().size());
                    for (ToolCall tc : msg.toolCalls()) {
                        if (tc == null) {
                            continue;
                        }
                        Map<String, Object> tcMap = new LinkedHashMap<>();
                        tcMap.put("id", tc.id() != null ? tc.id() : "");
                        tcMap.put("type", "function");
                        Map<String, Object> fnMap = new LinkedHashMap<>();
                        fnMap.put("name", tc.name() != null ? tc.name() : "");
                        fnMap.put("arguments", tc.arguments() != null ? tc.arguments() : "{}");
                        tcMap.put("function", fnMap);
                        serializedToolCalls.add(tcMap);
                    }
                    if (!serializedToolCalls.isEmpty()) {
                        asstMsg.put("tool_calls", serializedToolCalls);
                    }
                }
                result.add(asstMsg);
                continue;
            }

            result.add(orderedMessage(role, msg.content() != null ? msg.content() : ""));
        }

        return result;
    }

    private List<Map<String, Object>> serializeTools(List<AiFunction> tools) {
        List<Map<String, Object>> toolList = new ArrayList<>();
        if (tools == null || tools.isEmpty()) {
            return toolList;
        }
        for (AiFunction fn : tools) {
            if (fn == null) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("type", "function");
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", fn.name());
            function.put("description", fn.description());
            try {
                function.put("parameters", objectMapper.readTree(fn.parametersJson()));
            } catch (JsonProcessingException e) {
                Map<String, Object> emptyParams = new LinkedHashMap<>();
                emptyParams.put("type", "object");
                emptyParams.put("properties", new LinkedHashMap<>());
                function.put("parameters", emptyParams);
            }
            tool.put("function", function);
            toolList.add(tool);
        }
        return toolList;
    }

    private static Map<String, Object> orderedMessage(String role, String content) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("role", role);
        map.put("content", content != null ? content : "");
        return map;
    }

    private static Map<String, Object> orderedStreamOptions() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("include_usage", true);
        return map;
    }

    private static int countAssistantToolTurns(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (ChatMessage msg : messages) {
            if (msg != null && "assistant".equals(msg.role()) && msg.hasToolCalls()) {
                count++;
            }
        }
        return count;
    }

    private static String combineOutputAndReasoning(String content, String reasoning) {
        boolean hasContent = content != null && !content.isEmpty();
        boolean hasReasoning = reasoning != null && !reasoning.isEmpty();
        if (hasContent && hasReasoning) {
            return content + "\n" + reasoning;
        }
        if (hasContent) {
            return content;
        }
        return hasReasoning ? reasoning : "";
    }

    private List<AiChunk> handleNonDeltaMessageChunk(JsonNode chunk,
                                                     StringBuffer reasoningBuilder,
                                                     StringBuffer contentBuilder,
                                                     AtomicBoolean sawReasoningField,
                                                     TreeMap<Integer, ToolCallAccumulator> toolAcc) {
        JsonNode message = extractMessageNode(chunk);
        if (message == null) {
            return List.of();
        }
        List<AiChunk> emitted = new ArrayList<>(2);
        if (message.has("reasoning_content") && !message.get("reasoning_content").isNull()) {
            sawReasoningField.set(true);
            String r = message.get("reasoning_content").asText();
            if (!r.isEmpty()) {
                reasoningBuilder.append(r);
                emitted.add(AiChunk.thought(r));
            }
        }
        JsonNode toolCalls = message.get("tool_calls");
        if (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()) {
            accumulateToolCallDeltas(toolCalls, toolAcc);
        }
        if (message.has("content") && !message.get("content").isNull()) {
            String c = message.get("content").asText();
            if (!c.isEmpty()) {
                contentBuilder.append(c);
                emitted.add(AiChunk.text(c));
            }
        }
        return emitted;
    }

    private void accumulateToolCallDeltas(JsonNode toolCalls, TreeMap<Integer, ToolCallAccumulator> toolAcc) {
        int fallbackIdx = 0;
        for (JsonNode tc : toolCalls) {
            int index = (tc.has("index") && !tc.get("index").isNull())
                    ? tc.get("index").asInt()
                    : fallbackIdx;
            fallbackIdx++;

            ToolCallAccumulator slot = toolAcc.computeIfAbsent(index, k -> new ToolCallAccumulator());
            // id 仅在非空且尚未设置时写入，防止后续增量分片空 id 覆盖首帧 id
            if (tc.has("id") && !tc.get("id").isNull()) {
                String incomingId = tc.get("id").asText();
                if (!incomingId.isEmpty() && slot.id.isEmpty()) {
                    slot.id = incomingId;
                }
            }
            JsonNode fnNode = tc.get("function");
            if (fnNode == null || fnNode.isNull()) {
                continue;
            }
            if (fnNode.has("name") && !fnNode.get("name").isNull()) {
                String incomingName = fnNode.get("name").asText();
                if (!incomingName.isEmpty()) {
                    if (slot.name.isEmpty()) {
                        slot.name = incomingName;
                    } else if (!slot.name.equals(incomingName)) {
                        slot.name += incomingName;
                    }
                }
            }
            if (fnNode.has("arguments") && !fnNode.get("arguments").isNull()) {
                String incomingArgs = fnNode.get("arguments").asText();
                if (!incomingArgs.isEmpty()) {
                    slot.arguments.append(incomingArgs);
                }
            }
        }
    }

    // ==================== 内部 HTTP 与解析方法 ====================

    private Optional<Long> validateConfigAndOutboundUrl(UserAiConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("AI 配置不能为空");
        }
        UUID grantId = config.getGrantId();
        PlatformTokenGrantService grantService = this.platformTokenGrantService;
        Long remaining = null;
        if (grantId != null && grantService != null) {
            // 每轮 LLM 发起前实时复检额度余额与状态，防止 ReAct 多轮跨零点大额透支
            remaining = grantService.verifyGrantUsableBeforeRoundSync(grantId);
        }
        // 每次发起外部请求前强制执行出站 SSRF 安全校验
        try {
            outboundUrlValidator.validate(config.getBaseUrl());
        } catch (IllegalArgumentException e) {
            if (grantId != null) {
                log.warn("托管赞助通道出站 URL 校验未通过: grantId={}, err={}",
                        grantId, SensitiveDataSanitizer.sanitize(e.getMessage()));
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台赞助通道地址暂不可用，请联系开发者处理");
            }
            throw e;
        }
        return Optional.ofNullable(remaining);
    }

    private static Integer resolveEffectiveMaxTokens(UserAiConfig config, Integer requestedMaxTokens, Long remainingGrantTokens) {
        Integer base = (requestedMaxTokens != null && requestedMaxTokens > 0)
                ? requestedMaxTokens
                : config.getMaxTokens();
        if (remainingGrantTokens == null) {
            return base;
        }
        int grantCap = (int) Math.min(Integer.MAX_VALUE, Math.max(64L, remainingGrantTokens));
        if (base == null || base <= 0) {
            return grantCap;
        }
        return Math.min(base, grantCap);
    }

    private static boolean isManagedGrant(UserAiConfig config) {
        return config != null && (config.getGrantId() != null
                || "MANAGED_GRANT".equalsIgnoreCase(config.getSourceType()));
    }

    /**
     * 判断错误是否属于「请求未送达上游或被上游直接业务拒收」的不可计费异常（R2）：
     * - WebClientResponseException：上游 HTTP 4xx/5xx 握手拒收
     * - WebClientRequestException：建连拒绝、DNS 失败等未送达上游的网络异常
     * - UpstreamBodyErrorException：上游 HTTP 200 响应体直接返回 {"error": ...} 业务错误（0 输出场景）
     */
    private static boolean isNonBillableUpstreamError(Throwable err) {
        return err instanceof WebClientResponseException
                || err instanceof WebClientRequestException
                || err instanceof UpstreamBodyErrorException;
    }

    /**
     * 托管配置上游网络/HTTP/响应体异常脱敏映射：
     * 剥离上游 URI/Host、org-ID 与掩码 Key，透传业务 ResponseStatusException。
     */
    private Throwable sanitizeManagedGrantError(UserAiConfig config, Throwable err) {
        if (err == null || err instanceof ResponseStatusException) {
            return err;
        }
        if (err instanceof WebClientResponseException wcre) {
            int status = wcre.getStatusCode().value();
            log.warn("平台赞助通道上游返回 HTTP 异常: grantId={}, status={}", config.getGrantId(), status);
            if (status == 429) {
                return new IllegalStateException("平台赞助通道当前请求过于频繁，请稍后再试");
            }
            if (status == 401 || status == 403) {
                return new IllegalStateException("平台赞助通道凭据暂不可用，请联系开发者检查通道配置");
            }
            if (status == 404) {
                return new IllegalStateException("平台赞助通道当前所选模型暂不可用，请切换模型或联系开发者");
            }
            if (status == 400 || status == 422) {
                return new IllegalStateException("平台赞助通道请求参数不被上游接受（HTTP " + status + "），请切换模型或调整内容后重试");
            }
            if (status >= 500) {
                return new IllegalStateException("平台赞助通道上游服务暂时不可用（HTTP " + status + "），请稍后重试");
            }
            return new IllegalStateException("平台赞助通道调用失败（HTTP " + status + "），请稍后重试");
        }
        if (err instanceof WebClientRequestException wcreq) {
            Throwable root = wcreq.getMostSpecificCause();
            log.warn("平台赞助通道网络请求异常: grantId={}, cause={}",
                    config.getGrantId(), root != null ? root.getClass().getSimpleName() : "unknown");
            return new IllegalStateException("平台赞助通道网络连接异常，请稍后重试");
        }
        if (err instanceof UpstreamBodyErrorException
                || (err instanceof IllegalStateException && err.getMessage() != null
                        && err.getMessage().startsWith("上游 AI 返回错误"))) {
            log.warn("平台赞助通道上游返回业务错误: grantId={}, detail={}",
                    config.getGrantId(), SensitiveDataSanitizer.sanitize(err.getMessage()));
            return new IllegalStateException("平台赞助通道上游服务返回错误，请稍后重试或联系开发者");
        }
        return err;
    }

    private static URI resolveChatCompletionsUri(UserAiConfig config) {
        String base = config.getBaseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + "/chat/completions");
    }

    private static String buildAuthHeader(UserAiConfig config) {
        return "Bearer " + (config.getApiKey() != null ? config.getApiKey() : "");
    }

    private Flux<JsonNode> postStreamWithUsageFallback(URI completionsUri, String authHeader, Map<String, Object> body) {
        return postStream(completionsUri, authHeader, body)
                .onErrorResume(e -> {
                    if (body.containsKey("stream_options") && isStreamOptionsUnsupportedError(e)) {
                        log.warn("上游服务商不支持 stream_options（HTTP 400），移除该字段后自动重试一次");
                        Map<String, Object> fallbackBody = new LinkedHashMap<>(body);
                        fallbackBody.remove("stream_options");
                        return postStream(completionsUri, authHeader, fallbackBody);
                    }
                    return Flux.error(e);
                });
    }

    private boolean isStreamOptionsUnsupportedError(Throwable error) {
        if (error instanceof WebClientResponseException wcre) {
            if (wcre.getStatusCode().value() != 400) {
                return false;
            }
            String responseBody = wcre.getResponseBodyAsString();
            String msg = wcre.getMessage();
            return (responseBody != null && responseBody.toLowerCase(Locale.ROOT).contains("stream_options"))
                    || (msg != null && msg.toLowerCase(Locale.ROOT).contains("stream_options"));
        }
        return false;
    }

    private Flux<JsonNode> postStream(URI completionsUri, String authHeader, Map<String, Object> body) {
        Duration effectiveIdleTimeout = this.streamChunkIdleTimeout;
        return webClient.post()
                .uri(completionsUri)
                .header(HttpHeaders.AUTHORIZATION, authHeader)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToFlux(String.class)
                .takeUntil(OpenAiCompatibleAdapter::containsDoneMarker)
                // 使用同步 flatMapIterable + 有效 JSON 后置 timeout，避免 : keep-alive 注释行无限续命并消除多层 concatMap 状态机
                .flatMapIterable(this::parseJsonNodeList)
                .timeout(effectiveIdleTimeout)
                .<JsonNode>handle((node, sink) -> {
                    String upstreamError = extractUpstreamErrorMessage(node);
                    if (upstreamError != null) {
                        sink.error(new UpstreamBodyErrorException(
                                "上游 AI 返回错误: " + SensitiveDataSanitizer.sanitize(upstreamError)));
                        return;
                    }
                    sink.next(node);
                })
                .onErrorMap(TimeoutException.class, e -> new IllegalStateException(
                        "AI 流式响应空闲超时（超过 " + Math.max(1L, effectiveIdleTimeout.toSeconds())
                                + " 秒未收到新数据），连接可能已被上游或代理静默中断，请重试。", e));
    }

    /**
     * 识别部分 OpenAI 兼容中转网关在 HTTP 200 响应体中返回的 {"error": ...} 结构，防止静默返回空回复。
     */
    private String extractUpstreamErrorMessage(JsonNode node) {
        if (node == null || !node.has("error") || node.get("error").isNull()) {
            return null;
        }
        JsonNode err = node.get("error");
        if (err.isBoolean() && !err.asBoolean()) {
            return null;
        }
        if (err.isObject()) {
            if (err.has("message") && !err.get("message").isNull() && !err.get("message").asText().isBlank()) {
                return err.get("message").asText().trim();
            }
            if (err.has("code") && !err.get("code").isNull() && !err.get("code").asText().isBlank()) {
                return err.get("code").asText().trim();
            }
            return err.toString();
        }
        if (err.isTextual()) {
            return err.asText().isBlank() ? null : err.asText().trim();
        }
        return err.toString();
    }

    /**
     * 精准检测 SSE 终止帧（data: [DONE] 或剥离前缀后的 [DONE]），避免模型正文出现 "[DONE]" 文本时误中断。
     */
    static boolean containsDoneMarker(String rawChunk) {
        if (rawChunk == null || rawChunk.isBlank()) {
            return false;
        }
        String trimmed = rawChunk.trim();
        if ("[DONE]".equals(trimmed)) {
            return true;
        }
        for (String rawLine : trimmed.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.startsWith("data:")) {
                line = line.substring(5).trim();
            }
            if ("[DONE]".equals(line)) {
                return true;
            }
        }
        return false;
    }

    private void captureUsageFromChunk(JsonNode chunk, AtomicReference<LlmUsageCapture.UsageSnapshot> latestUsage) {
        captureUsageFromChunk(chunk, latestUsage, null);
    }

    private void captureUsageFromChunk(JsonNode chunk,
                                       AtomicReference<LlmUsageCapture.UsageSnapshot> latestUsage,
                                       AtomicReference<UsageProbeSnapshot> usageProbeRef) {
        if (usageProbeRef != null) {
            UsageProbeSnapshot probe = inspectUsageMetadata(chunk);
            if (probe != null) {
                usageProbeRef.set(probe);
            }
        }
        LlmUsageCapture.UsageSnapshot snapshot = extractUsageSnapshot(chunk);
        if (snapshot != null) {
            latestUsage.set(snapshot);
        }
    }

    /**
     * 探测上游响应块是否携带 usage 对象及任一 KV Cache 统计字段（即便本次缓存值为 0，只要字段存在即判定上游支持上报）。
     */
    static UsageProbeSnapshot inspectUsageMetadata(JsonNode chunk) {
        if (chunk == null || !chunk.has("usage") || chunk.get("usage").isNull() || !chunk.get("usage").isObject()) {
            return null;
        }
        JsonNode usage = chunk.get("usage");
        List<String> keys = new ArrayList<>();
        usage.fieldNames().forEachRemaining(keys::add);

        String detectedField = detectKvCacheFieldName(usage);
        return new UsageProbeSnapshot(true, detectedField != null, detectedField, List.copyOf(keys));
    }

    private static String detectKvCacheFieldName(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return null;
        }
        JsonNode promptDetails = usage.get("prompt_tokens_details");
        if (promptDetails != null && promptDetails.isObject()) {
            for (String key : List.of(
                    "cached_tokens",
                    "cache_read_input_tokens",
                    "cached_content_token_count",
                    "cachedContentTokenCount")) {
                if (promptDetails.has(key) && !promptDetails.get(key).isNull()) {
                    return "prompt_tokens_details." + key;
                }
            }
        }
        for (String topKey : List.of(
                "prompt_cache_hit_tokens",
                "cache_read_input_tokens",
                "cached_tokens",
                "cached_content_token_count",
                "cachedContentTokenCount")) {
            if (usage.has(topKey) && !usage.get(topKey).isNull()) {
                return topKey;
            }
        }
        return null;
    }

    private LlmUsageCapture.UsageSnapshot extractUsageSnapshot(JsonNode chunk) {
        if (chunk == null || !chunk.has("usage") || chunk.get("usage").isNull() || !chunk.get("usage").isObject()) {
            return null;
        }
        JsonNode usage = chunk.get("usage");
        int promptTokens = readNonNegativeInt(usage, "prompt_tokens");
        int completionTokens = readNonNegativeInt(usage, "completion_tokens");
        int totalTokens = readNonNegativeInt(usage, "total_tokens");
        if (totalTokens <= 0 && (promptTokens > 0 || completionTokens > 0)) {
            totalTokens = promptTokens + completionTokens;
        }
        if (promptTokens <= 0 && completionTokens <= 0 && totalTokens <= 0) {
            return null;
        }

        int cachedTokens = 0;
        boolean cachedFromAnthropicField = false;
        JsonNode promptDetails = usage.get("prompt_tokens_details");
        if (promptDetails != null && promptDetails.isObject()) {
            cachedTokens = readNonNegativeInt(promptDetails, "cached_tokens");
            if (cachedTokens == 0) {
                cachedTokens = readNonNegativeInt(promptDetails, "cache_read_input_tokens");
            }
            if (cachedTokens == 0) {
                cachedTokens = readNonNegativeInt(promptDetails, "cached_content_token_count");
            }
            if (cachedTokens == 0) {
                cachedTokens = readNonNegativeInt(promptDetails, "cachedContentTokenCount");
            }
        }
        if (cachedTokens == 0) {
            // 兼容 DeepSeek 等返回 prompt_cache_hit_tokens 的服务商
            cachedTokens = readNonNegativeInt(usage, "prompt_cache_hit_tokens");
        }
        if (cachedTokens == 0) {
            // 兼容部分中转网关直接透传 Anthropic cache_read_input_tokens
            cachedTokens = readNonNegativeInt(usage, "cache_read_input_tokens");
            cachedFromAnthropicField = cachedTokens > 0;
        }
        if (cachedTokens == 0) {
            // 兼容部分中转反代在 usage 顶层直接返回 cached_tokens 或 Gemini 风格 cached_content_token_count
            cachedTokens = readNonNegativeInt(usage, "cached_tokens");
        }
        if (cachedTokens == 0) {
            cachedTokens = readNonNegativeInt(usage, "cached_content_token_count");
        }
        if (cachedTokens == 0) {
            cachedTokens = readNonNegativeInt(usage, "cachedContentTokenCount");
        }
        // 部分 Anthropic 透传网关的 prompt_tokens 未包含 cache_read_input_tokens，避免 cached > prompt 导致命中率超 100%
        if (cachedFromAnthropicField && cachedTokens > promptTokens) {
            promptTokens = promptTokens + cachedTokens;
            if (totalTokens < promptTokens + completionTokens) {
                totalTokens = promptTokens + completionTokens;
            }
        } else if (promptTokens > 0 && cachedTokens > promptTokens) {
            cachedTokens = promptTokens;
        }

        return new LlmUsageCapture.UsageSnapshot(promptTokens, completionTokens, totalTokens, cachedTokens, false);
    }

    private static int readNonNegativeInt(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return 0;
        }
        int value = node.get(field).asInt(0);
        return Math.max(0, value);
    }

    private void reportRoundUsage(UserAiConfig config,
                                  LlmUsageCapture.UsageSnapshot actualUsage,
                                  Consumer<LlmUsageCapture.UsageSnapshot> onUsage,
                                  LlmUsageCapture contextCapture,
                                  String systemPrompt,
                                  List<ChatMessage> messages,
                                  String outputText) {
        if (actualUsage != null) {
            if (onUsage != null) {
                try {
                    onUsage.accept(actualUsage);
                } catch (Exception e) {
                    log.warn("Token usage 回调执行异常: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
                }
            }
            if (contextCapture != null) {
                contextCapture.recordActual(actualUsage);
            }
        } else if (contextCapture != null) {
            contextCapture.recordUnreportedRound(systemPrompt, messages, outputText);
        }

        // 托管赠送额度自动结算扣费：全量卸载至 boundedElastic 线程执行真实扣费或 JTokkit 估算，绝不阻塞 EventLoop
        if (config != null && config.getGrantId() != null) {
            PlatformTokenGrantService grantService = this.platformTokenGrantService;
            if (grantService != null) {
                grantService.deductUsageOrEstimateAsync(
                        config.getGrantId(),
                        config.getModel(),
                        actualUsage,
                        systemPrompt,
                        messages,
                        outputText,
                        this.tokenCounterService);
            }
        }
    }

    /**
     * 兼容标准 text/event-stream（已被解码器剥离 data: 前缀）及原始 SSE / NDJSON / 单块 JSON 响应。
     */
    private List<JsonNode> parseJsonNodeList(String rawChunk) {
        if (rawChunk == null || rawChunk.isBlank()) {
            return List.of();
        }
        String trimmed = rawChunk.trim();
        if ("[DONE]".equals(trimmed)) {
            return List.of();
        }

        if (trimmed.startsWith("{") && trimmed.indexOf('\n') < 0) {
            JsonNode single = tryParseTree(trimmed);
            return single != null ? List.of(single) : List.of();
        }

        if (trimmed.startsWith("{") && !trimmed.contains("data:")) {
            String[] rawLines = trimmed.split("\\r?\\n");
            boolean looksLikeNdjson = true;
            for (String rawLine : rawLines) {
                String lt = rawLine.trim();
                if (!lt.isEmpty() && !lt.startsWith("{") && !"[DONE]".equals(lt)) {
                    looksLikeNdjson = false;
                    break;
                }
            }
            if (!looksLikeNdjson) {
                JsonNode singleObject = tryParseTree(trimmed);
                if (singleObject != null) {
                    return List.of(singleObject);
                }
            }
        }

        List<JsonNode> nodes = new ArrayList<>();
        for (String rawLine : trimmed.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith(":")) {
                continue;
            }
            if (line.startsWith("data:")) {
                line = line.substring(5).trim();
            }
            if (line.isEmpty() || "[DONE]".equals(line)) {
                continue;
            }
            JsonNode node = tryParseTree(line);
            if (node != null) {
                nodes.add(node);
            }
        }
        return nodes;
    }

    private JsonNode tryParseTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            log.debug("解析 AI 响应块失败: length={}", json != null ? json.length() : 0);
            return null;
        }
    }

    private String extractContentText(JsonNode chunk) {
        JsonNode delta = extractDelta(chunk);
        if (delta != null) {
            if (delta.has("content") && !delta.get("content").isNull()) {
                return delta.get("content").asText();
            }
            return null;
        }
        return extractMessageContent(chunk);
    }

    private JsonNode extractMessageNode(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode choices = node.get("choices");
        if (choices != null && choices.isArray() && !choices.isEmpty()) {
            JsonNode first = choices.get(0);
            if (first != null && first.has("message") && !first.get("message").isNull()) {
                return first.get("message");
            }
        }
        return null;
    }

    private String extractMessageContent(JsonNode node) {
        JsonNode message = extractMessageNode(node);
        if (message != null && message.has("content") && !message.get("content").isNull()) {
            return message.get("content").asText();
        }
        return null;
    }

    private JsonNode extractDelta(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode choices = node.get("choices");
        if (choices != null && choices.isArray() && !choices.isEmpty()) {
            JsonNode first = choices.get(0);
            if (first != null && first.has("delta") && !first.get("delta").isNull()) {
                return first.get("delta");
            }
        }
        return null;
    }

    private String extractFinishReason(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode choices = node.get("choices");
        if (choices != null && choices.isArray() && !choices.isEmpty()) {
            JsonNode first = choices.get(0);
            if (first != null && first.has("finish_reason") && !first.get("finish_reason").isNull()) {
                String reason = first.get("finish_reason").asText();
                return reason != null && !reason.isBlank() ? reason.trim() : null;
            }
        }
        return null;
    }

    private static final class ToolCallAccumulator {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }

    /**
     * 标记上游在 HTTP 200 响应体中返回的业务错误（如 {"error": ...}）。
     * 继承 IllegalStateException 以兼容非托管配置既有契约，同时支持托管通道 R1 脱敏与 R2 零输出免扣费判定。
     */
    private static final class UpstreamBodyErrorException extends IllegalStateException {
        private UpstreamBodyErrorException(String message) {
            super(message);
        }
    }
}
