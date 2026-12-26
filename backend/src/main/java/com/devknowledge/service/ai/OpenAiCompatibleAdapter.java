package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * OpenAI 兼容格式适配器
 * 支持所有兼容 OpenAI API 格式的服务商：OpenAI、DeepSeek、小米、自定义
 */
@Component
public class OpenAiCompatibleAdapter implements AiProviderAdapter {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleAdapter.class);
    /** 流式 SSE 单帧间最大允许静默等待时间，防止代理/上游 TCP 半开导致连接无限挂死 */
    private static final Duration DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT = Duration.ofSeconds(90);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OutboundUrlValidator outboundUrlValidator;
    private final Duration streamChunkIdleTimeout;

    @Autowired
    public OpenAiCompatibleAdapter(OutboundUrlValidator outboundUrlValidator) {
        this(outboundUrlValidator, DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT);
    }

    /**
     * 可指定流式单帧空闲超时的构造器（便于单元测试快速覆盖超时场景）。
     */
    public OpenAiCompatibleAdapter(OutboundUrlValidator outboundUrlValidator, Duration streamChunkIdleTimeout) {
        this.outboundUrlValidator = Objects.requireNonNull(outboundUrlValidator, "outboundUrlValidator 不能为空");
        this.streamChunkIdleTimeout = (streamChunkIdleTimeout != null && !streamChunkIdleTimeout.isNegative()
                && !streamChunkIdleTimeout.isZero())
                ? streamChunkIdleTimeout
                : DEFAULT_STREAM_CHUNK_IDLE_TIMEOUT;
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
     * 支持真实 usage 回调的流式对话：
     * 请求默认携带 stream_options.include_usage=true；若上游返回 400 且报错包含 stream_options，
     * 自动去掉 stream_options 重试一次。上游返回 usage 时触发 onUsage 与 Reactor Context 中的 LlmUsageCapture。
     */
    public Flux<String> streamCompletion(String systemPrompt,
                                         String userMessage,
                                         UserAiConfig config,
                                         Consumer<LlmUsageCapture.UsageSnapshot> onUsage) {
        return Flux.deferContextual(ctx -> {
            validateConfigAndOutboundUrl(config);
            WebClient client = buildClient(config);
            LlmUsageCapture contextCapture = LlmUsageCapture.fromContext(ctx);

            String safeSystem = systemPrompt != null ? systemPrompt : "";
            String safeUser = userMessage != null ? userMessage : "";

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", config.getModel());
            body.put("messages", List.of(
                    Map.of("role", "system", "content", safeSystem),
                    Map.of("role", "user", "content", safeUser)
            ));
            if (config.getMaxTokens() != null) {
                body.put("max_tokens", config.getMaxTokens());
            }
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));

            AtomicReference<LlmUsageCapture.UsageSnapshot> latestUsage = new AtomicReference<>();
            StringBuilder outputCollector = new StringBuilder();

            return postStreamWithUsageFallback(client, body)
                    .doOnNext(chunk -> {
                        log.debug("AI 流式补全响应块已接收");
                        captureUsageFromChunk(chunk, latestUsage);
                    })
                    .handle((JsonNode chunk, reactor.core.publisher.SynchronousSink<String> sink) -> {
                        String text = extractContentText(chunk);
                        if (text != null && !text.isEmpty()) {
                            outputCollector.append(text);
                            sink.next(text);
                        }
                    })
                    .doOnComplete(() -> reportRoundUsage(
                            latestUsage.get(),
                            onUsage,
                            contextCapture,
                            safeSystem,
                            List.of(new ChatMessage("user", safeUser, null, null)),
                            outputCollector.toString()));
        });
    }

    @Override
    public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                          List<AiFunction> tools, UserAiConfig config) {
        return streamWithTools(systemPrompt, messages, tools, config, null);
    }

    /**
     * 支持 Function Calling 与真实 usage 回调的流式对话。
     */
    public Flux<AiChunk> streamWithTools(String systemPrompt,
                                         List<ChatMessage> messages,
                                         List<AiFunction> tools,
                                         UserAiConfig config,
                                         Consumer<LlmUsageCapture.UsageSnapshot> onUsage) {
        return Flux.deferContextual(ctx -> {
            validateConfigAndOutboundUrl(config);
            WebClient client = buildClient(config);
            LlmUsageCapture contextCapture = LlmUsageCapture.fromContext(ctx);

            String safeSystem = systemPrompt != null ? systemPrompt : "";
            List<ChatMessage> safeMessages = messages != null ? List.copyOf(messages) : List.of();

            List<Map<String, String>> msgList = new ArrayList<>();
            msgList.add(Map.of("role", "system", "content", safeSystem));
            for (ChatMessage msg : safeMessages) {
                Map<String, String> msgMap = new LinkedHashMap<>();
                msgMap.put("role", msg.role());
                msgMap.put("content", msg.content() != null ? msg.content() : "");
                if (msg.name() != null) {
                    msgMap.put("name", msg.name());
                }
                if (msg.reasoningContent() != null && !msg.reasoningContent().isEmpty()) {
                    msgMap.put("reasoning_content", msg.reasoningContent());
                }
                msgList.add(msgMap);
            }

            List<Map<String, Object>> toolList = new ArrayList<>();
            if (tools != null) {
                for (AiFunction fn : tools) {
                    Map<String, Object> tool = new LinkedHashMap<>();
                    tool.put("type", "function");
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", fn.name());
                    function.put("description", fn.description());
                    try {
                        function.put("parameters", objectMapper.readTree(fn.parametersJson()));
                    } catch (JsonProcessingException e) {
                        function.put("parameters", Map.of("type", "object", "properties", Map.of()));
                    }
                    tool.put("function", function);
                    toolList.add(tool);
                }
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", config.getModel());
            body.put("messages", msgList);
            // 仅在存在工具定义时才发送 tools 字段，避免空数组触发严格 OpenAI 兼容网关 400
            if (!toolList.isEmpty()) {
                body.put("tools", toolList);
            }
            if (config.getMaxTokens() != null) {
                body.put("max_tokens", config.getMaxTokens());
            }
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));

            log.info("调用 AI (tools): provider={}, model={}, tools={}",
                    config.getProvider(), config.getModel(), toolList.size());

            // 每次订阅独立维护工具调用、思考、截断原因与 usage 状态，避免并发订阅串台
            StringBuilder reasoningBuilder = new StringBuilder();
            StringBuilder contentBuilder = new StringBuilder();
            LinkedHashMap<Integer, String[]> toolAcc = new LinkedHashMap<>();
            AtomicReference<LlmUsageCapture.UsageSnapshot> latestUsage = new AtomicReference<>();
            AtomicReference<String> finishReasonRef = new AtomicReference<>();

            return postStreamWithUsageFallback(client, body)
                    .doOnNext(chunk -> {
                        log.debug("AI 流式响应块已接收");
                        captureUsageFromChunk(chunk, latestUsage);
                        String fr = extractFinishReason(chunk);
                        if (fr != null && !fr.isBlank()) {
                            finishReasonRef.set(fr);
                        }
                    })
                    .doOnError(e -> log.error("AI 流式调用错误: type={}, message={}",
                            e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage())))
                    .doOnComplete(() -> log.info("AI 流式调用完成"))
                    .concatMap(chunk -> {
                        JsonNode delta = extractDelta(chunk);
                        if (delta == null) {
                            String fallbackText = extractMessageContent(chunk);
                            if (fallbackText != null && !fallbackText.isEmpty()) {
                                contentBuilder.append(fallbackText);
                                return Flux.just(AiChunk.text(fallbackText));
                            }
                            return Flux.empty();
                        }

                        // 累积 reasoning_content
                        if (delta.has("reasoning_content") && !delta.get("reasoning_content").isNull()) {
                            String r = delta.get("reasoning_content").asText();
                            if (!r.isEmpty()) {
                                reasoningBuilder.append(r);
                            }
                        }

                        // 收集工具调用分片（流结束后统一发出；若缺失 function.name 也保留空槽位交由下游判定畸形调用）
                        JsonNode toolCalls = delta.get("tool_calls");
                        if (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()) {
                            for (JsonNode tc : toolCalls) {
                                int index = tc.has("index") ? tc.get("index").asInt() : 0;
                                String[] slot = toolAcc.computeIfAbsent(index, k -> new String[]{"", ""});
                                JsonNode fnNode = tc.get("function");
                                if (fnNode == null || fnNode.isNull()) {
                                    continue;
                                }
                                if (fnNode.has("name") && !fnNode.get("name").isNull()
                                        && !fnNode.get("name").asText().isEmpty()) {
                                    slot[0] = fnNode.get("name").asText();
                                }
                                if (fnNode.has("arguments") && !fnNode.get("arguments").isNull()
                                        && !fnNode.get("arguments").asText().isEmpty()) {
                                    slot[1] += fnNode.get("arguments").asText();
                                }
                            }
                            return Flux.empty();
                        }

                        // 实时发送文本增量（打字机效果）
                        if (delta.has("content") && !delta.get("content").isNull()) {
                            String c = delta.get("content").asText();
                            if (!c.isEmpty()) {
                                contentBuilder.append(c);
                                return Flux.just(AiChunk.text(c));
                            }
                        }

                        return Flux.empty();
                    })
                    .concatWith(Flux.defer(() -> {
                        String reasoning = reasoningBuilder.toString();
                        log.info("AI 输出汇总 - reasoning长度: {}, toolCall数量: {}", reasoning.length(), toolAcc.size());

                        List<AiChunk> result = new ArrayList<>();
                        StringBuilder fallbackOutput = new StringBuilder(contentBuilder);
                        if (!reasoning.isEmpty()) {
                            fallbackOutput.append('\n').append(reasoning);
                        }
                        for (Map.Entry<Integer, String[]> entry : toolAcc.entrySet()) {
                            String fnName = entry.getValue()[0];
                            String fnArgs = entry.getValue()[1];
                            if (!fnName.isEmpty() && fnArgs.isEmpty()) {
                                fnArgs = "{}";
                            }
                            log.info("AI 请求调用工具 [{}]: name={}, argsLength={}",
                                    entry.getKey(), fnName, fnArgs.length());
                            fallbackOutput.append('\n').append(fnName).append(' ').append(fnArgs);
                            result.add(AiChunk.toolCall(fnName, fnArgs, reasoning));
                        }

                        if ("length".equalsIgnoreCase(finishReasonRef.get())) {
                            log.warn("AI 单次流式输出触发长度上限截断: provider={}, model={}, maxTokens={}",
                                    config.getProvider(), config.getModel(), config.getMaxTokens());
                            result.add(AiChunk.warning(
                                    "模型单次输出已达到长度上限（finish_reason=length），末尾内容可能未完整生成。可在 AI 设置调大 max_tokens 或拆分需求分段生成。"));
                        }

                        reportRoundUsage(
                                latestUsage.get(),
                                onUsage,
                                contextCapture,
                                safeSystem,
                                safeMessages,
                                fallbackOutput.toString());

                        return Flux.fromIterable(result);
                    }));
        });
    }

    // ==================== 内部方法 ====================

    private void validateConfigAndOutboundUrl(UserAiConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("AI 配置不能为空");
        }
        // 每次发起外部请求前强制执行出站 SSRF 安全校验
        outboundUrlValidator.validate(config.getBaseUrl());
    }

    private WebClient buildClient(UserAiConfig config) {
        return WebClient.builder()
                .baseUrl(config.getBaseUrl().trim())
                .defaultHeader("Authorization", "Bearer " + (config.getApiKey() != null ? config.getApiKey() : ""))
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    private Flux<JsonNode> postStreamWithUsageFallback(WebClient client, Map<String, Object> body) {
        return postStream(client, body)
                .onErrorResume(e -> {
                    if (body.containsKey("stream_options") && isStreamOptionsUnsupportedError(e)) {
                        log.warn("上游服务商不支持 stream_options（HTTP 400），移除该字段后自动重试一次");
                        Map<String, Object> fallbackBody = new LinkedHashMap<>(body);
                        fallbackBody.remove("stream_options");
                        return postStream(client, fallbackBody);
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

    private Flux<JsonNode> postStream(WebClient client, Map<String, Object> body) {
        return client.post()
                .uri("/chat/completions")
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToFlux(String.class)
                .timeout(streamChunkIdleTimeout)
                .takeUntil(OpenAiCompatibleAdapter::containsDoneMarker)
                .concatMap(this::parseJsonNodes)
                .onErrorMap(TimeoutException.class, e -> new IllegalStateException(
                        "AI 流式响应空闲超时（超过 " + Math.max(1L, streamChunkIdleTimeout.toSeconds())
                                + " 秒未收到新数据），连接可能已被上游或代理静默中断，请重试。", e));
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
        LlmUsageCapture.UsageSnapshot snapshot = extractUsageSnapshot(chunk);
        if (snapshot != null) {
            latestUsage.set(snapshot);
        }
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
        JsonNode promptDetails = usage.get("prompt_tokens_details");
        if (promptDetails != null && promptDetails.isObject()) {
            cachedTokens = readNonNegativeInt(promptDetails, "cached_tokens");
        }
        if (cachedTokens == 0) {
            // 兼容 DeepSeek 等返回 prompt_cache_hit_tokens 的服务商
            cachedTokens = readNonNegativeInt(usage, "prompt_cache_hit_tokens");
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

    private void reportRoundUsage(LlmUsageCapture.UsageSnapshot actualUsage,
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
    }

    /**
     * 兼容标准 text/event-stream（已被解码器剥离 data: 前缀）及原始 SSE / NDJSON / 单块 JSON 响应。
     */
    private Flux<JsonNode> parseJsonNodes(String rawChunk) {
        if (rawChunk == null || rawChunk.isBlank()) {
            return Flux.empty();
        }
        String trimmed = rawChunk.trim();
        if ("[DONE]".equals(trimmed)) {
            return Flux.empty();
        }

        // 单行纯 JSON 快速路径
        if (trimmed.startsWith("{") && trimmed.indexOf('\n') < 0) {
            JsonNode single = tryParseTree(trimmed);
            return single != null ? Flux.just(single) : Flux.empty();
        }

        // 非 SSE 格式化多行完整 JSON 对象（非 NDJSON、无 data: 前缀）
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
                    return Flux.just(singleObject);
                }
            }
        }

        // 逐行解析 SSE (data: {...}) 或 NDJSON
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
        return Flux.fromIterable(nodes);
    }

    private JsonNode tryParseTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            log.debug("解析 AI 响应块失败: length={}", json.length());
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

    private String extractMessageContent(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode choices = node.get("choices");
        if (choices != null && choices.isArray() && !choices.isEmpty()) {
            JsonNode message = choices.get(0).get("message");
            if (message != null && message.has("content") && !message.get("content").isNull()) {
                return message.get("content").asText();
            }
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

    /**
     * 提取 choices[0].finish_reason（如 stop / length / tool_calls），用于识别模型单次输出截断。
     */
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
}
