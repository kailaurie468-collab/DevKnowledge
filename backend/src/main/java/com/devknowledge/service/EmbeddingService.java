package com.devknowledge.service;

import com.devknowledge.security.OutboundUrlValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;

@Service
public class EmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingService.class);
    /** 全局统一的 Embedding 向量维度 */
    public static final int VECTOR_DIMENSION = 1024;
    /** Embedding 单条文本最大输入 Token 上限 */
    private static final int MAX_INPUT_TOKENS = 8000;
    /** 兜底字符上限（TokenCounterService 不可用时回退） */
    private static final int MAX_CHARS_PER_TEXT = MAX_INPUT_TOKENS * 2;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_RETRIES = 2;
    private static final Duration INITIAL_BACKOFF = Duration.ofMillis(300);

    private static final ExchangeStrategies EXCHANGE_STRATEGIES = ExchangeStrategies.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(2 * 1024 * 1024))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OutboundUrlValidator outboundUrlValidator;
    private final TokenCounterService tokenCounterService;
    private final WebClient webClient;
    private final Duration initialRetryBackoff;

    /** 可选插拔的 Query 单条向量缓存读取器与写入器（由 ReactiveCacheClient 在装配阶段接入） */
    private volatile Function<String, float[]> queryVectorCacheGetter;
    private volatile BiConsumer<String, float[]> queryVectorCacheSetter;

    @Autowired
    public EmbeddingService(OutboundUrlValidator outboundUrlValidator,
                            @Autowired(required = false) TokenCounterService tokenCounterService) {
        this(outboundUrlValidator, tokenCounterService, INITIAL_BACKOFF);
    }

    public EmbeddingService(OutboundUrlValidator outboundUrlValidator) {
        this(outboundUrlValidator, new TokenCounterService(), INITIAL_BACKOFF);
    }

    EmbeddingService(OutboundUrlValidator outboundUrlValidator,
                     TokenCounterService tokenCounterService,
                     Duration initialRetryBackoff) {
        this.outboundUrlValidator = Objects.requireNonNull(outboundUrlValidator, "outboundUrlValidator 不能为空");
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
        this.initialRetryBackoff = (initialRetryBackoff != null && !initialRetryBackoff.isNegative())
                ? initialRetryBackoff
                : INITIAL_BACKOFF;
        // 共享单例 WebClient：按次请求动态传入完整 URI 与 Authorization Header，避免重复构建连接与编解码器
        this.webClient = WebClient.builder()
                .exchangeStrategies(EXCHANGE_STRATEGIES)
                .build();
    }

    /**
     * 仅限同包单元测试直接实例化使用（默认仅放行 localhost mock server，仍拦截内网与元数据网段）。
     */
    EmbeddingService() {
        this(new OutboundUrlValidator("localhost"), new TokenCounterService(), Duration.ofMillis(50));
    }

    /**
     * 注册单条 Query 向量缓存回调（供 ReactiveCacheClient 挂载 L1 Caffeine / L2 Redis 缓存）。
     */
    public void registerQueryVectorCache(Function<String, float[]> getter,
                                         BiConsumer<String, float[]> setter) {
        this.queryVectorCacheGetter = getter;
        this.queryVectorCacheSetter = setter;
    }

    /**
     * 统一解析知识库入库与检索锁定的 Embedding 模型名称：
     * 优先锁定 {@code kbEmbeddingModel}；仅当知识库未绑定模型名时才回退当前激活配置 {@code activeConfigModel}；
     * 二者均存在但不一致时输出显式告警并严格使用 {@code kbEmbeddingModel}，防止异构向量空间混查。
     */
    public String resolveKbEmbeddingModel(String kbEmbeddingModel, String activeConfigModel) {
        String kbModel = kbEmbeddingModel != null ? kbEmbeddingModel.trim() : "";
        String cfgModel = activeConfigModel != null ? activeConfigModel.trim() : "";
        if (!kbModel.isEmpty()) {
            if (!cfgModel.isEmpty() && !kbModel.equalsIgnoreCase(cfgModel)) {
                log.warn("知识库锁定 Embedding 模型 [{}] 与当前激活配置模型 [{}] 不一致，已强制使用知识库锁定模型 [{}]",
                        kbModel, cfgModel, kbModel);
            }
            return kbModel;
        }
        if (!cfgModel.isEmpty()) {
            return cfgModel;
        }
        return "text-embedding-3-small";
    }

    /**
     * 判断指定模型是否属于原生支持 {@code dimensions}（Matryoshka Representation Learning）参数的白名单：
     * <ul>
     *     <li>{@code text-embedding-3-*}（OpenAI）</li>
     *     <li>{@code Qwen3-Embedding-*}（Alibaba / SiliconFlow，兼容 {@code Qwen/Qwen3-Embedding-*} 前缀）</li>
     *     <li>{@code text-embedding-v3} / {@code text-embedding-v4}（DashScope）</li>
     *     <li>{@code jina-embeddings-v3}（Jina AI，兼容 {@code jinaai/jina-embeddings-v3}）</li>
     * </ul>
     * 非白名单模型（如 {@code BAAI/bge-m3}、{@code bge-large-zh-v1.5}）不发送 {@code dimensions} 字段以避免上游 400 拒收，
     * 但在响应解析阶段仍强校验返回维度是否符合要求。
     */
    public static boolean supportsMatryoshkaDimensions(String model) {
        if (model == null || model.isBlank()) {
            return false;
        }
        String norm = model.trim().toLowerCase(Locale.ROOT);
        int slashIdx = norm.lastIndexOf('/');
        if (slashIdx >= 0 && slashIdx < norm.length() - 1) {
            norm = norm.substring(slashIdx + 1);
        }
        return norm.startsWith("text-embedding-3-")
                || norm.startsWith("qwen3-embedding-")
                || norm.equals("text-embedding-v3")
                || norm.startsWith("text-embedding-v3-")
                || norm.equals("text-embedding-v4")
                || norm.startsWith("text-embedding-v4-")
                || norm.equals("jina-embeddings-v3")
                || norm.startsWith("jina-embeddings-v3-");
    }

    /**
     * 批量 Embedding（默认 30s 超时）
     */
    public EmbeddingResult embedBatch(List<String> texts, String baseUrl, String apiKey,
                                      String model, Integer dimensions) {
        return embedBatch(texts, baseUrl, apiKey, model, dimensions, REQUEST_TIMEOUT);
    }

    /**
     * 带缓存的检索 Query 单条向量化：
     * 命中缓存时返回 0 promptTokens（不重复计入 Embedding 账单），未命中时请求上游并回填缓存。
     */
    public EmbeddingResult embedQueryCached(String query, String baseUrl, String apiKey,
                                            String model, Integer dimensions) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Embedding 查询文本不能为空");
        }
        Function<String, float[]> getter = this.queryVectorCacheGetter;
        BiConsumer<String, float[]> setter = this.queryVectorCacheSetter;
        String cacheKey = null;
        if (getter != null || setter != null) {
            cacheKey = buildQueryCacheKey(baseUrl, model, dimensions, query);
            if (getter != null) {
                float[] cached = getter.apply(cacheKey);
                if (cached != null && (dimensions == null || cached.length == dimensions)) {
                    return new EmbeddingResult(List.of(Arrays.copyOf(cached, cached.length)), 0, true);
                }
            }
        }
        EmbeddingResult fresh = embedBatch(List.of(query), baseUrl, apiKey, model, dimensions, REQUEST_TIMEOUT);
        if (setter != null && cacheKey != null && !fresh.vectors().isEmpty()) {
            float[] vec = fresh.vectors().get(0);
            setter.accept(cacheKey, Arrays.copyOf(vec, vec.length));
        }
        return fresh;
    }

    /**
     * 批量 Embedding（支持自定义单次请求超时，供 L1 语义路由等低延迟路径传入短超时）。
     * 注意：此方法为同步方法，供已在 {@code Schedulers.boundedElastic()} 线程中的调用方使用；
     * 纯响应式链路请使用 {@link #embedBatchReactive(List, String, String, String, Integer, Duration)}。
     */
    public EmbeddingResult embedBatch(List<String> texts, String baseUrl, String apiKey,
                                      String model, Integer dimensions, Duration timeout) {
        if (Schedulers.isInNonBlockingThread()) {
            throw new IllegalStateException("禁止在 Netty 非阻塞线程同步调用 EmbeddingService.embedBatch");
        }
        try {
            return embedBatchReactive(texts, baseUrl, apiKey, model, dimensions, timeout).block();
        } catch (RuntimeException e) {
            Throwable unwrapped = Exceptions.unwrap(e);
            if (unwrapped instanceof IllegalArgumentException iae) {
                throw iae;
            }
            if (unwrapped instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Embedding 调用失败: " + SensitiveDataSanitizer.sanitize(unwrapped.getMessage()), unwrapped);
        }
    }

    /**
     * 纯响应式非阻塞批量 Embedding：
     * 1) 在 {@code boundedElastic} 执行 {@link OutboundUrlValidator#validate(String)} 防范 DNS 阻塞与 SSRF；
     * 2) 仅对白名单模型发送 {@code dimensions}，仅对 429/5xx/超时/网络 IO 异常执行 {@code Retry.backoff(2, 300ms)}；
     * 3) 按 {@code data[].index} 升序重排并校验返回条数与指定维度（如 1024 维）。
     */
    public Mono<EmbeddingResult> embedBatchReactive(List<String> texts, String baseUrl, String apiKey,
                                                    String model, Integer dimensions, Duration timeout) {
        if (texts == null || texts.isEmpty()) {
            return Mono.just(new EmbeddingResult(List.of(), 0));
        }
        Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
                ? timeout
                : REQUEST_TIMEOUT;

        return Mono.fromCallable(() -> {
                    // 出站请求前在 boundedElastic 强制执行 SSRF + DNS 校验（IllegalArgumentException 直接上抛映射 HTTP 400）
                    outboundUrlValidator.validate(baseUrl);
                    List<String> truncated = new ArrayList<>(texts.size());
                    for (String text : texts) {
                        truncated.add(truncateByTokens(text, model));
                    }
                    return truncated;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(truncatedTexts -> {
                    String endpointUri = buildEndpointUri(baseUrl, "/embeddings");
                    boolean sendDimensions = dimensions != null && supportsMatryoshkaDimensions(model);

                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("model", model);
                    body.put("input", truncatedTexts.size() == 1 ? truncatedTexts.get(0) : truncatedTexts);
                    if (sendDimensions) {
                        body.put("dimensions", dimensions);
                    }

                    int maxLen = truncatedTexts.stream().mapToInt(String::length).max().orElse(0);
                    int totalLen = truncatedTexts.stream().mapToInt(String::length).sum();
                    log.info("Embedding 请求: model={}, texts={}, requestedDim={}, sendDim={}, maxLen={}, totalLen={}",
                            model, truncatedTexts.size(), dimensions, sendDimensions, maxLen, totalLen);

                    Mono<String> requestMono = Mono.defer(() -> webClient.post()
                            .uri(endpointUri)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + (apiKey != null ? apiKey : ""))
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(body)
                            .retrieve()
                            .bodyToMono(String.class)
                            .timeout(effectiveTimeout));

                    if (!initialRetryBackoff.isZero() && MAX_RETRIES > 0) {
                        requestMono = requestMono.retryWhen(
                                Retry.backoff(MAX_RETRIES, initialRetryBackoff)
                                        .filter(EmbeddingService::isRetryableFailure)
                                        .doBeforeRetry(sig -> log.warn(
                                                "Embedding 遇到瞬态故障，准备第 {} 次重试: model={}, reason={}",
                                                sig.totalRetries() + 1,
                                                model,
                                                SensitiveDataSanitizer.sanitize(sig.failure().getMessage())))
                                        .onRetryExhaustedThrow((spec, sig) -> sig.failure())
                        );
                    }

                    return requestMono
                            .map(responseStr -> parseAndValidateResponse(
                                    responseStr, truncatedTexts.size(), model, dimensions))
                            .onErrorMap(err -> mapEmbeddingException(err, model, apiKey));
                });
    }

    /**
     * 单条 Embedding（便捷方法）
     */
    public float[] embed(String text, String baseUrl, String apiKey,
                         String model, Integer dimensions) {
        return embedBatch(List.of(text), baseUrl, apiKey, model, dimensions).vectors().get(0);
    }

    private EmbeddingResult parseAndValidateResponse(String responseStr,
                                                     int expectedCount,
                                                     String model,
                                                     Integer expectedDimension) {
        final JsonNode root;
        try {
            root = objectMapper.readTree(responseStr);
        } catch (Exception e) {
            throw new RuntimeException("Embedding API 响应 JSON 解析失败", e);
        }

        JsonNode data = root != null ? root.get("data") : null;
        if (data == null || !data.isArray()) {
            String apiErr = extractApiError(responseStr);
            if (apiErr != null && !apiErr.isBlank()) {
                throw new RuntimeException("Embedding API 错误: " + SensitiveDataSanitizer.sanitize(apiErr));
            }
            throw new RuntimeException("Embedding API 响应缺少有效 data 数组");
        }

        int promptTokens = root.has("usage") && root.get("usage").has("prompt_tokens")
                ? root.get("usage").get("prompt_tokens").asInt(0)
                : 0;

        List<IndexedVector> indexedVectors = new ArrayList<>(data.size());
        int fallbackPos = 0;
        for (JsonNode item : data) {
            JsonNode embeddingNode = item != null ? item.get("embedding") : null;
            if (embeddingNode == null || !embeddingNode.isArray() || embeddingNode.isEmpty()) {
                throw new RuntimeException("Embedding API 响应条目缺少有效 embedding 向量数组");
            }
            int idx = (item.has("index") && item.get("index").canConvertToInt())
                    ? item.get("index").asInt()
                    : fallbackPos;
            fallbackPos++;

            int dim = embeddingNode.size();
            if (expectedDimension != null && dim != expectedDimension) {
                throw new IllegalArgumentException(String.format(
                        "Embedding 向量维度不匹配：模型 [%s] 返回 %d 维，当前要求 %d 维",
                        model, dim, expectedDimension));
            }

            float[] raw = new float[dim];
            for (int i = 0; i < dim; i++) {
                double val = embeddingNode.get(i).asDouble(Double.NaN);
                if (!Double.isFinite(val)) {
                    throw new RuntimeException("Embedding API 返回包含非法非有限数值（NaN/Infinity）");
                }
                raw[i] = (float) val;
            }
            indexedVectors.add(new IndexedVector(idx, raw));
        }

        if (indexedVectors.size() != expectedCount) {
            throw new RuntimeException(String.format(
                    "Embedding API 返回向量条数不匹配：请求 %d 条，实际返回 %d 条",
                    expectedCount, indexedVectors.size()));
        }

        // 严格按 data[].index 升序重排，防止上游并发网关乱序返回导致文本与向量错绑
        indexedVectors.sort(Comparator.comparingInt(IndexedVector::index));
        List<float[]> orderedVectors = new ArrayList<>(indexedVectors.size());
        for (IndexedVector iv : indexedVectors) {
            orderedVectors.add(iv.vector());
        }

        log.info("Embedding 完成: {} 个向量, promptTokens={}", orderedVectors.size(), promptTokens);
        return new EmbeddingResult(orderedVectors, promptTokens);
    }

    private static final java.util.regex.Pattern INLINE_API_TOKEN_PATTERN =
            java.util.regex.Pattern.compile("\\b(?:sk|rk|pk|jina)_[A-Za-z0-9_-]{10,}\\b|\\bsk-[A-Za-z0-9_-]{10,}\\b");

    static String sanitizeWithKeyRedaction(String raw, String apiKey) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String scrubbed = raw;
        if (apiKey != null && apiKey.trim().length() >= 6) {
            scrubbed = scrubbed.replace(apiKey.trim(), "[REDACTED]");
        }
        scrubbed = INLINE_API_TOKEN_PATTERN.matcher(scrubbed).replaceAll("[REDACTED]");
        return SensitiveDataSanitizer.sanitize(scrubbed);
    }

    private Throwable mapEmbeddingException(Throwable err, String model, String apiKey) {
        Throwable unwrapped = Exceptions.unwrap(err);
        if (unwrapped instanceof IllegalArgumentException) {
            // SSRF 拦截与显式维度不匹配保持 IllegalArgumentException 直接透传（400）
            return unwrapped;
        }
        if (unwrapped instanceof WebClientResponseException wcre) {
            int status = wcre.getStatusCode().value();
            String rawDetail = extractApiError(wcre.getResponseBodyAsString(StandardCharsets.UTF_8));
            String safeDetail = sanitizeWithKeyRedaction(rawDetail, apiKey);
            log.error("Embedding API 响应异常 [{}]: model={}, detail={}",
                    status, model, safeDetail != null ? safeDetail : "无详情");
            String msg = safeDetail != null
                    ? "Embedding API 错误 [" + status + "]: " + safeDetail
                    : "Embedding API 错误 [" + status + "]";
            return new RuntimeException(msg);
        }
        if (unwrapped instanceof TimeoutException) {
            log.error("Embedding 请求超时: model={}", model);
            return new RuntimeException("Embedding 请求超时，请稍后重试", unwrapped);
        }
        if (unwrapped instanceof RuntimeException re && re.getMessage() != null
                && (re.getMessage().startsWith("Embedding API ") || re.getMessage().startsWith("Embedding 向量维度"))) {
            return re;
        }
        String safeMsg = sanitizeWithKeyRedaction(unwrapped.getMessage(), apiKey);
        log.error("Embedding 调用失败: type={}, reason={}", unwrapped.getClass().getSimpleName(), safeMsg);
        return new RuntimeException("Embedding 调用失败: " + (safeMsg != null ? safeMsg : "未知错误"), unwrapped);
    }

    /**
     * 仅对 429 限流、5xx 服务端故障、请求超时及底层网络 IO 异常允许重试；
     * 严禁重试 400 / 401 / 403 / 404 / 422 / SSRF 拦截 / 维度不匹配。
     */
    static boolean isRetryableFailure(Throwable t) {
        Throwable u = Exceptions.unwrap(t);
        if (u instanceof IllegalArgumentException) {
            return false;
        }
        if (u instanceof WebClientResponseException wcre) {
            int code = wcre.getStatusCode().value();
            return code == 429 || code >= 500;
        }
        if (u instanceof TimeoutException || u instanceof IOException || u instanceof WebClientRequestException) {
            return true;
        }
        Throwable cause = u.getCause();
        return cause instanceof TimeoutException || cause instanceof IOException;
    }

    private String truncateByTokens(String text, String model) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        try {
            return tokenCounterService.truncateHeadTokens(text, MAX_INPUT_TOKENS, model);
        } catch (Exception ignored) {
            return text.length() > MAX_CHARS_PER_TEXT ? text.substring(0, MAX_CHARS_PER_TEXT) : text;
        }
    }

    static String buildEndpointUri(String baseUrl, String pathSuffix) {
        String trimmed = baseUrl != null ? baseUrl.trim() : "";
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + pathSuffix;
    }

    static String buildQueryCacheKey(String baseUrl, String model, Integer dim, String query) {
        String raw = (baseUrl != null ? baseUrl.trim() : "")
                + "|" + (model != null ? model.trim().toLowerCase(Locale.ROOT) : "")
                + "|" + (dim != null ? dim : 0)
                + "|" + query.trim();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    /**
     * 从 API 响应体中提取错误信息（支持 OpenAI 嵌套 error.message 与扁平 error/message 格式）
     */
    String extractApiError(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root.has("error")) {
                JsonNode error = root.get("error");
                if (error.isObject() && error.has("message") && !error.get("message").isNull()) {
                    return error.get("message").asText();
                }
                if (error.isTextual()) {
                    return error.asText();
                }
            }
            if (root.has("message") && !root.get("message").isNull()) {
                return root.get("message").asText();
            }
            if (root.has("detail") && root.get("detail").isTextual()) {
                return root.get("detail").asText();
            }
        } catch (Exception ignored) {
            // 非 JSON 错误体忽略
        }
        return null;
    }

    /**
     * 将 float[] 转为 pgvector 可接受的字符串格式: "[0.1,0.2,...]"
     */
    public static String vectorToString(float[] vector) {
        if (vector == null || vector.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * 测试 Embedding API 连通性（同时校验是否能够返回系统要求的 1024 维向量，或在默认探测时连通）
     */
    public boolean testConnection(String baseUrl, String apiKey, String model) {
        try {
            embed("test", baseUrl, apiKey, model, VECTOR_DIMENSION);
            return true;
        } catch (Exception e) {
            log.warn("Embedding 连通性测试失败: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
            return false;
        }
    }

    private record IndexedVector(int index, float[] vector) {}

    /** Embedding 结果：向量列表 + token 消耗 + 是否命中查询缓存 */
    public record EmbeddingResult(List<float[]> vectors, int promptTokens, boolean cacheHit) {
        public EmbeddingResult(List<float[]> vectors, int promptTokens) {
            this(vectors, promptTokens, false);
        }
    }
}
