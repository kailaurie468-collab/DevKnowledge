package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.LlmUsageService;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.ai.AiProviderAdapter.ChatMessage;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 统一结构化 JSON 输出助手：
 * 1. 按 {@code provider|baseUrl|model} 缓存服务商结构化能力级别 10 分钟，自动三级降级：
 *    {@code json_schema(strict:true)} -> 遇 400/422 降 {@code json_object}（自动确保 Prompt 含 "JSON"）
 *    -> 遇 400/422 剥离 {@code response_format} + 安全提取清理；
 * 2. 字符串感知的安全 JSON 提取与清理：剥离 Markdown 围栏、平衡括号提取、仅删除字符串外的行首 {@code //} 注释/块注释与尾逗号，
 *    彻底废除会破坏 URL（https://）与代码单引号的全局单引号替换；
 * 3. 解析失败时至多带错重试 1 次，并全程通过 {@link LlmUsageCapture} 记录真实/兜底 Token 用量至 {@link LlmUsageService}。
 */
@Component
public class StructuredOutputHelper {

    private static final Logger log = LoggerFactory.getLogger(StructuredOutputHelper.class);

    private static final Duration DEFAULT_CAPABILITY_CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_CACHE_ENTRIES = 512;
    private static final String EVAL_CAPTURE_CONTEXT_KEY = "com.devknowledge.service.DemoService.evalCapture";

    public enum SupportLevel {
        JSON_SCHEMA,
        JSON_OBJECT,
        PROMPT_ONLY
    }

    private final AiProviderFactory aiProviderFactory;
    private final ObjectMapper objectMapper;
    private final LlmUsageService llmUsageService;
    private final TokenCounterService tokenCounterService;
    private final Duration capabilityCacheTtl;
    private final Clock clock;

    private final ConcurrentHashMap<String, CachedCapability> capabilityCache = new ConcurrentHashMap<>();

    public StructuredOutputHelper(AiProviderFactory aiProviderFactory, ObjectMapper objectMapper) {
        this(aiProviderFactory, objectMapper, null, new TokenCounterService(),
                DEFAULT_CAPABILITY_CACHE_TTL, Clock.systemUTC());
    }

    @Autowired
    public StructuredOutputHelper(AiProviderFactory aiProviderFactory,
                                  ObjectMapper objectMapper,
                                  LlmUsageService llmUsageService,
                                  TokenCounterService tokenCounterService) {
        this(aiProviderFactory, objectMapper, llmUsageService, tokenCounterService,
                DEFAULT_CAPABILITY_CACHE_TTL, Clock.systemUTC());
    }

    /**
     * 可注入 Clock 与缓存 TTL 的构造器（供单元测试精准验证 10 分钟缓存过期与降级）。
     */
    StructuredOutputHelper(AiProviderFactory aiProviderFactory,
                           ObjectMapper objectMapper,
                           LlmUsageService llmUsageService,
                           TokenCounterService tokenCounterService,
                           Duration capabilityCacheTtl,
                           Clock clock) {
        this.aiProviderFactory = Objects.requireNonNull(aiProviderFactory, "aiProviderFactory 不能为空");
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.llmUsageService = llmUsageService;
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
        this.capabilityCacheTtl = (capabilityCacheTtl != null && !capabilityCacheTtl.isNegative())
                ? capabilityCacheTtl
                : DEFAULT_CAPABILITY_CACHE_TTL;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // ==================== 公开调用入口 ====================

    /**
     * 生成并反序列化结构化对象（默认使用 config.getMaxTokens()，支持三级降级与至多 1 次带错重试）。
     */
    public <T> Mono<T> generate(UUID userId,
                                UserAiConfig config,
                                String module,
                                String systemPrompt,
                                String userPrompt,
                                Map<String, Object> jsonSchema,
                                Class<T> targetType,
                                Duration timeout) {
        return generate(userId, config, module, systemPrompt, userPrompt, jsonSchema, targetType, 0, timeout);
    }

    /**
     * 生成并反序列化结构化对象（支持显式 maxTokens 覆盖）。
     */
    public <T> Mono<T> generate(UUID userId,
                                UserAiConfig config,
                                String module,
                                String systemPrompt,
                                String userPrompt,
                                Map<String, Object> jsonSchema,
                                Class<T> targetType,
                                int maxTokens,
                                Duration timeout) {
        Objects.requireNonNull(targetType, "targetType 不能为空");
        return executeStructured(
                userId, config, module, systemPrompt, userPrompt, jsonSchema, maxTokens, timeout,
                cleanedJson -> objectMapper.readValue(cleanedJson, targetType));
    }

    /**
     * 生成并按 Jackson TypeReference 反序列化泛型结构化对象。
     */
    public <T> Mono<T> generate(UUID userId,
                                UserAiConfig config,
                                String module,
                                String systemPrompt,
                                String userPrompt,
                                Map<String, Object> jsonSchema,
                                TypeReference<T> targetType,
                                Duration timeout) {
        Objects.requireNonNull(targetType, "targetType 不能为空");
        return executeStructured(
                userId, config, module, systemPrompt, userPrompt, jsonSchema, 0, timeout,
                cleanedJson -> objectMapper.readValue(cleanedJson, targetType));
    }

    /**
     * 查询指定配置当前已缓存的结构化输出支持级别（未命中或已过期返回 null）。
     */
    public SupportLevel getCachedSupportLevel(UserAiConfig config) {
        if (config == null) {
            return null;
        }
        String key = buildCapabilityKey(config);
        CachedCapability cached = capabilityCache.get(key);
        if (cached == null) {
            return null;
        }
        if (clock.millis() >= cached.expiresAtMillis()) {
            capabilityCache.remove(key, cached);
            return null;
        }
        return cached.level();
    }

    /**
     * 清空能力级别缓存（主要用于测试隔离）。
     */
    public void clearCapabilityCache() {
        capabilityCache.clear();
    }

    // ==================== 核心三级降级与带错重试 ====================

    private <T> Mono<T> executeStructured(UUID userId,
                                          UserAiConfig config,
                                          String module,
                                          String systemPrompt,
                                          String userPrompt,
                                          Map<String, Object> jsonSchema,
                                          int maxTokens,
                                          Duration timeout,
                                          JsonParser<T> parser) {
        if (config == null) {
            return Mono.error(new IllegalArgumentException("AI 配置不能为空"));
        }

        return Mono.deferContextual(ctx -> {
            String requestId = LlmUsageService.extractRequestId(ctx);
            boolean evalMode = ctx.hasKey(EVAL_CAPTURE_CONTEXT_KEY);
            AiProviderAdapter adapter;
            try {
                adapter = aiProviderFactory.getAdapter(config.getProvider());
            } catch (Exception e) {
                return Mono.error(e);
            }

            String safeSystem = systemPrompt != null ? systemPrompt : "";
            String safeUser = userPrompt != null ? userPrompt : "";
            Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
                    ? timeout
                    : DEFAULT_TIMEOUT;
            int effectiveMaxTokens = maxTokens > 0
                    ? maxTokens
                    : (config.getMaxTokens() != null ? config.getMaxTokens() : 0);

            String cacheKey = buildCapabilityKey(config);
            SupportLevel initialLevel = resolveInitialLevel(cacheKey, jsonSchema);
            LlmUsageCapture usageCapture = new LlmUsageCapture();

            return attemptWithDegradation(
                    adapter, config, cacheKey, initialLevel,
                    safeSystem, safeUser, jsonSchema, effectiveMaxTokens, effectiveTimeout,
                    usageCapture, parser, 0, null, null)
                    .flatMap(parsed -> recordUsageIfNeeded(
                            evalMode, userId, module, config, usageCapture, safeSystem, safeUser, requestId)
                            .thenReturn(parsed))
                    .onErrorResume(err -> recordUsageIfNeeded(
                            evalMode, userId, module, config, usageCapture, safeSystem, safeUser, requestId)
                            .then(Mono.error(err)));
        });
    }

    private <T> Mono<T> attemptWithDegradation(AiProviderAdapter adapter,
                                               UserAiConfig config,
                                               String cacheKey,
                                               SupportLevel level,
                                               String systemPrompt,
                                               String userPrompt,
                                               Map<String, Object> jsonSchema,
                                               int maxTokens,
                                               Duration timeout,
                                               LlmUsageCapture usageCapture,
                                               JsonParser<T> parser,
                                               int parseRetryAttempt,
                                               String previousInvalidOutput,
                                               String previousParseError) {
        return invokeWithCapabilityDegradation(
                adapter, config, cacheKey, level,
                systemPrompt, userPrompt, jsonSchema, maxTokens, timeout,
                usageCapture, previousInvalidOutput, previousParseError)
                .flatMap(outcome -> {
                    String cleaned = extractAndCleanJson(outcome.rawOutput());
                    try {
                        if (cleaned.isEmpty()) {
                            throw new IllegalArgumentException("响应中未提取到有效 JSON 结构");
                        }
                        T parsed = parser.parse(cleaned);
                        cacheSupportLevelIfAbsentOrDegraded(cacheKey, outcome.effectiveLevel());
                        return Mono.just(parsed);
                    } catch (Exception parseEx) {
                        if (parseRetryAttempt < 1) {
                            String errHint = SensitiveDataSanitizer.sanitize(parseEx.getMessage());
                            log.warn("结构化输出 JSON 解析失败（level={}），触发 1 次带错重试: {}",
                                    outcome.effectiveLevel(), errHint);
                            return attemptWithDegradation(
                                    adapter, config, cacheKey, outcome.effectiveLevel(),
                                    systemPrompt, userPrompt, jsonSchema, maxTokens, timeout,
                                    usageCapture, parser, parseRetryAttempt + 1, outcome.rawOutput(), errHint);
                        }
                        return Mono.error(new IllegalStateException(
                                "结构化 JSON 输出解析失败（已重试一次）: "
                                        + SensitiveDataSanitizer.sanitize(parseEx.getMessage()),
                                parseEx));
                    }
                });
    }

    private Mono<CallOutcome> invokeWithCapabilityDegradation(AiProviderAdapter adapter,
                                                              UserAiConfig config,
                                                              String cacheKey,
                                                              SupportLevel level,
                                                              String systemPrompt,
                                                              String userPrompt,
                                                              Map<String, Object> jsonSchema,
                                                              int maxTokens,
                                                              Duration timeout,
                                                              LlmUsageCapture usageCapture,
                                                              String previousInvalidOutput,
                                                              String previousParseError) {
        List<ChatMessage> messages = buildMessagesForLevel(
                level, systemPrompt, userPrompt, previousInvalidOutput, previousParseError);
        Map<String, Object> responseFormat = buildResponseFormat(level, jsonSchema);

        return adapter.completeStructured(config, messages, responseFormat, maxTokens, timeout)
                .contextWrite(LlmUsageCapture.attach(usageCapture))
                .map(rawOutput -> new CallOutcome(rawOutput, level))
                .onErrorResume(error -> {
                    SupportLevel nextLevel = nextDegradedLevel(level);
                    if (nextLevel != null && isUnsupportedFormatError(error)) {
                        log.warn("结构化输出降级: key={}, {} -> {} (status={})",
                                cacheKey, level, nextLevel, extractHttpStatus(error));
                        cacheSupportLevel(cacheKey, nextLevel);
                        return invokeWithCapabilityDegradation(
                                adapter, config, cacheKey, nextLevel,
                                systemPrompt, userPrompt, jsonSchema, maxTokens, timeout,
                                usageCapture, previousInvalidOutput, previousParseError);
                    }
                    return Mono.error(error);
                });
    }

    private Mono<Void> recordUsageIfNeeded(boolean evalMode,
                                           UUID userId,
                                           String module,
                                           UserAiConfig config,
                                           LlmUsageCapture usageCapture,
                                           String systemPrompt,
                                           String userPrompt,
                                           String requestId) {
        if (evalMode || llmUsageService == null || userId == null) {
            return Mono.empty();
        }
        if (!usageCapture.hasActualUsage() && !usageCapture.hasUnreportedRounds()) {
            return Mono.empty();
        }
        LlmUsageCapture.UsageSnapshot resolved = usageCapture.resolve(
                tokenCounterService, config.getModel(), systemPrompt, userPrompt, "");
        return llmUsageService.recordUsage(
                        userId,
                        module != null && !module.isBlank() ? module : LlmUsageService.MODULE_ROUTER,
                        config.getProvider(),
                        config.getModel(),
                        resolved,
                        requestId)
                .then();
    }

    private SupportLevel resolveInitialLevel(String cacheKey, Map<String, Object> jsonSchema) {
        boolean hasSchema = jsonSchema != null && !jsonSchema.isEmpty();
        CachedCapability cached = capabilityCache.get(cacheKey);
        if (cached != null) {
            if (clock.millis() < cached.expiresAtMillis()) {
                if (!hasSchema && cached.level() == SupportLevel.JSON_SCHEMA) {
                    return SupportLevel.JSON_OBJECT;
                }
                return cached.level();
            }
            capabilityCache.remove(cacheKey, cached);
        }
        return hasSchema ? SupportLevel.JSON_SCHEMA : SupportLevel.JSON_OBJECT;
    }

    private void cacheSupportLevelIfAbsentOrDegraded(String cacheKey, SupportLevel level) {
        CachedCapability existing = capabilityCache.get(cacheKey);
        long now = clock.millis();
        if (existing != null && now < existing.expiresAtMillis() && existing.level().ordinal() >= level.ordinal()) {
            // 保持固定 10 分钟 TTL（不滑动续期），避免临时降级永久锁死在低能力级别
            return;
        }
        cacheSupportLevel(cacheKey, level);
    }

    private void cacheSupportLevel(String cacheKey, SupportLevel level) {
        if (capabilityCache.size() >= MAX_CACHE_ENTRIES) {
            long now = clock.millis();
            capabilityCache.entrySet().removeIf(e -> now >= e.getValue().expiresAtMillis());
            if (capabilityCache.size() >= MAX_CACHE_ENTRIES) {
                capabilityCache.clear();
            }
        }
        capabilityCache.put(cacheKey, new CachedCapability(level, clock.millis() + capabilityCacheTtl.toMillis()));
    }

    private static SupportLevel nextDegradedLevel(SupportLevel current) {
        return switch (current) {
            case JSON_SCHEMA -> SupportLevel.JSON_OBJECT;
            case JSON_OBJECT -> SupportLevel.PROMPT_ONLY;
            case PROMPT_ONLY -> null;
        };
    }

    private static boolean isUnsupportedFormatError(Throwable error) {
        int status = extractHttpStatus(error);
        return status == 400 || status == 422;
    }

    private static int extractHttpStatus(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth < 5) {
            if (cursor instanceof WebClientResponseException wcre) {
                return wcre.getStatusCode().value();
            }
            cursor = cursor.getCause();
            depth++;
        }
        return -1;
    }

    private List<ChatMessage> buildMessagesForLevel(SupportLevel level,
                                                    String systemPrompt,
                                                    String userPrompt,
                                                    String previousInvalidOutput,
                                                    String previousParseError) {
        String effectiveSystem = systemPrompt != null ? systemPrompt : "";
        String effectiveUser = userPrompt != null ? userPrompt : "";

        // OpenAI json_object 模式强制要求 Prompt 包含 "JSON" 关键字，否则返回 400
        if (level != SupportLevel.JSON_SCHEMA
                && !containsJsonKeyword(effectiveSystem)
                && !containsJsonKeyword(effectiveUser)) {
            effectiveSystem = effectiveSystem.isBlank()
                    ? "请严格以合法 JSON 格式输出结果，不要包含额外说明。"
                    : effectiveSystem + "\n\n请严格以合法 JSON 格式输出结果，不要包含额外说明。";
        }

        List<ChatMessage> messages = new ArrayList<>(4);
        if (!effectiveSystem.isEmpty()) {
            messages.add(ChatMessage.system(effectiveSystem));
        }
        messages.add(ChatMessage.user(effectiveUser));

        if (previousInvalidOutput != null) {
            String preview = previousInvalidOutput.length() > 1200
                    ? previousInvalidOutput.substring(0, 1200) + "..."
                    : previousInvalidOutput;
            messages.add(ChatMessage.assistant(preview));
            messages.add(ChatMessage.user(
                    "你上次的输出无法解析为合法 JSON（错误："
                            + (previousParseError != null ? previousParseError : "格式不合法")
                            + "）。请修正并仅输出一个严格合法的纯 JSON 对象，严禁包含 Markdown 代码围栏或额外说明。"));
        }
        return messages;
    }

    private Map<String, Object> buildResponseFormat(SupportLevel level, Map<String, Object> jsonSchema) {
        if (level == SupportLevel.PROMPT_ONLY) {
            return null;
        }
        if (level == SupportLevel.JSON_OBJECT) {
            Map<String, Object> rf = new LinkedHashMap<>();
            rf.put("type", "json_object");
            return rf;
        }
        if (jsonSchema == null || jsonSchema.isEmpty()) {
            Map<String, Object> rf = new LinkedHashMap<>();
            rf.put("type", "json_object");
            return rf;
        }

        Map<String, Object> jsonSchemaSpec = new LinkedHashMap<>();
        if (jsonSchema.containsKey("name") && jsonSchema.containsKey("schema")) {
            jsonSchemaSpec.put("name", String.valueOf(jsonSchema.get("name")));
            jsonSchemaSpec.put("strict", true);
            jsonSchemaSpec.put("schema", jsonSchema.get("schema"));
        } else {
            jsonSchemaSpec.put("name", "structured_output");
            jsonSchemaSpec.put("strict", true);
            jsonSchemaSpec.put("schema", jsonSchema);
        }

        Map<String, Object> rf = new LinkedHashMap<>();
        rf.put("type", "json_schema");
        rf.put("json_schema", jsonSchemaSpec);
        return rf;
    }

    private static boolean containsJsonKeyword(String text) {
        return text != null && text.toLowerCase(Locale.ROOT).contains("json");
    }

    static String buildCapabilityKey(UserAiConfig config) {
        String provider = config.getProvider() != null ? config.getProvider().trim().toLowerCase(Locale.ROOT) : "";
        String baseUrl = config.getBaseUrl() != null ? config.getBaseUrl().trim().toLowerCase(Locale.ROOT) : "";
        String model = config.getModel() != null ? config.getModel().trim().toLowerCase(Locale.ROOT) : "";
        return provider + "|" + baseUrl + "|" + model;
    }

    // ==================== 安全 JSON 提取与清理（彻底废除破坏 URL/代码的全局单引号替换） ====================

    /**
     * 安全提取并清理 LLM 输出中的 JSON 对象或数组：
     * 1. 剥离外层 Markdown 代码围栏（不破坏 JSON 字符串内部的代码围栏）；
     * 2. 字符串感知的平衡括号提取（精确匹配最外层 {...} 或 [...]）；
     * 3. 仅在字符串外部移除行首 {@code //} 注释、块注释与尾逗号（绝不破坏字符串内 https:// URL、单引号及代码）。
     */
    public static String extractAndCleanJson(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        String candidate = stripOuterMarkdownFence(rawText.trim());
        String extracted = extractBalancedJson(candidate);
        if (extracted.isEmpty()) {
            return "";
        }
        return cleanJsonOutsideStrings(extracted).trim();
    }

    private static String stripOuterMarkdownFence(String trimmed) {
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline >= 0) {
                String body = trimmed.substring(firstNewline + 1);
                String bodyTrimmed = body.trim();
                if (bodyTrimmed.endsWith("```")) {
                    return bodyTrimmed.substring(0, bodyTrimmed.length() - 3).trim();
                }
                return bodyTrimmed;
            }
        }
        int jsonFenceIdx = trimmed.toLowerCase(Locale.ROOT).indexOf("```json");
        if (jsonFenceIdx >= 0) {
            int afterFence = trimmed.indexOf('\n', jsonFenceIdx);
            if (afterFence >= 0 && afterFence + 1 < trimmed.length()) {
                return trimmed.substring(afterFence + 1).trim();
            }
            return trimmed.substring(jsonFenceIdx + 7).trim();
        }
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            int anyFenceIdx = trimmed.indexOf("```");
            if (anyFenceIdx >= 0) {
                int afterFence = trimmed.indexOf('\n', anyFenceIdx);
                if (afterFence >= 0 && afterFence + 1 < trimmed.length()) {
                    String after = trimmed.substring(afterFence + 1).trim();
                    if (after.startsWith("{") || after.startsWith("[")) {
                        return after;
                    }
                }
            }
        }
        return trimmed;
    }

    private static String extractBalancedJson(String text) {
        int objStart = text.indexOf('{');
        int arrStart = findLikelyJsonArrayStart(text);
        int start;
        char openChar;
        char closeChar;

        if (objStart < 0 && arrStart < 0) {
            return "";
        } else if (objStart >= 0 && (arrStart < 0 || objStart < arrStart)) {
            start = objStart;
            openChar = '{';
            closeChar = '}';
        } else {
            start = arrStart;
            openChar = '[';
            closeChar = ']';
        }

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == openChar) {
                depth++;
            } else if (c == closeChar) {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }

        int lastClose = text.lastIndexOf(closeChar);
        if (lastClose > start) {
            return text.substring(start, lastClose + 1);
        }
        return text.substring(start);
    }

    /**
     * 查找首个符合 JSON 数组首元语法的 '[' 位置，避免前缀说明中的 "[提示]" 等中文标注误拦截后续 JSON 对象。
     */
    private static int findLikelyJsonArrayStart(String text) {
        int idx = text.indexOf('[');
        while (idx >= 0) {
            int j = idx + 1;
            while (j < text.length() && Character.isWhitespace(text.charAt(j))) {
                j++;
            }
            if (j < text.length()) {
                char next = text.charAt(j);
                if (next == '{' || next == '[' || next == '"' || next == ']'
                        || next == '-' || (next >= '0' && next <= '9')
                        || next == 't' || next == 'f' || next == 'n') {
                    return idx;
                }
            }
            idx = text.indexOf('[', idx + 1);
        }
        return -1;
    }

    /**
     * 字符串感知的轻量安全清理：
     * - 字符串字面量内所有字符原样保留（URL 的 https://、单引号、注释样式代码均完好无损）；
     * - 字符串外仅删除行首 // 注释、/* ... *\/ 块注释与对象/数组末尾多余逗号。
     */
    private static String cleanJsonOutsideStrings(String json) {
        // 第一遍：仅移除字符串外的行首 // 注释与块注释
        StringBuilder noComments = new StringBuilder(json.length());
        boolean inString = false;
        boolean escaped = false;
        boolean atLineStart = true;

        int len = json.length();
        for (int i = 0; i < len; i++) {
            char c = json.charAt(i);
            if (inString) {
                noComments.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }

            if (c == '"') {
                inString = true;
                atLineStart = false;
                noComments.append(c);
                continue;
            }

            // 仅删除行首（缩进后）出现的 // 注释
            if (atLineStart && c == '/' && i + 1 < len && json.charAt(i + 1) == '/') {
                i += 2;
                while (i < len && json.charAt(i) != '\n') {
                    i++;
                }
                if (i < len && json.charAt(i) == '\n') {
                    noComments.append('\n');
                    atLineStart = true;
                }
                continue;
            }

            // 删除字符串外块注释 /* ... */
            if (c == '/' && i + 1 < len && json.charAt(i + 1) == '*') {
                int endIdx = json.indexOf("*/", i + 2);
                if (endIdx >= 0) {
                    i = endIdx + 1;
                    continue;
                }
            }

            noComments.append(c);
            if (c == '\n') {
                atLineStart = true;
            } else if (c != ' ' && c != '\t' && c != '\r') {
                atLineStart = false;
            }
        }

        // 第二遍：仅移除字符串外紧邻 } 或 ] 的尾逗号
        String src = noComments.toString();
        StringBuilder out = new StringBuilder(src.length());
        inString = false;
        escaped = false;
        int srcLen = src.length();
        for (int i = 0; i < srcLen; i++) {
            char c = src.charAt(i);
            if (inString) {
                out.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
                continue;
            }
            if (c == ',') {
                int j = i + 1;
                while (j < srcLen && Character.isWhitespace(src.charAt(j))) {
                    j++;
                }
                if (j < srcLen && (src.charAt(j) == '}' || src.charAt(j) == ']')) {
                    // 丢弃非法尾逗号
                    continue;
                }
            }
            out.append(c);
        }

        return out.toString();
    }

    @FunctionalInterface
    private interface JsonParser<T> {
        T parse(String json) throws Exception;
    }

    private record CachedCapability(SupportLevel level, long expiresAtMillis) {}

    private record CallOutcome(String rawOutput, SupportLevel effectiveLevel) {}
}
