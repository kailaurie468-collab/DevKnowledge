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
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 交叉编码器精排服务（Qwen3-Reranker / BGE-Reranker 等 OpenAI/Cohere 兼容 /rerank 协议）
 * <p>
 * P2-T04 加固特性：
 * <ul>
 *     <li>共享单例 {@link WebClient}（2MB 缓冲），按请求动态传入完整 URI 与 Authorization Header；</li>
 *     <li>{@link OutboundUrlValidator} 在 {@code boundedElastic} 执行防 SSRF + DNS 校验；</li>
 *     <li>4s 硬超时保护（超时由上游检索链路优雅降级回退 RRF）；</li>
 *     <li>使用 {@link TokenCounterService} 对每条候选切片做 1024 BPE Tokens 护头截断（100% 保留块首章节面包屑）；</li>
 *     <li>支持挂载 {@code ReactiveCacheClient} 缓存相同 (query, documents, model, topN) 的精排结果。</li>
 * </ul>
 */
@Service
public class RerankerService {

    private static final Logger log = LoggerFactory.getLogger(RerankerService.class);
    /** 精排单次请求硬超时 4 秒，防止慢精排拖垮首字延迟 */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(4);
    /** 单条候选文档最大 Token 数（护头截断保留块首面包屑与核心代码段） */
    public static final int MAX_DOCUMENT_TOKENS = 1024;

    private static final ExchangeStrategies EXCHANGE_STRATEGIES = ExchangeStrategies.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(2 * 1024 * 1024))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OutboundUrlValidator outboundUrlValidator;
    private final TokenCounterService tokenCounterService;
    private final WebClient webClient;
    private final Duration requestTimeout;

    /** 可选插拔的精排结果缓存（由 ReactiveCacheClient 装配挂载） */
    private volatile Function<String, List<RerankResult>> rerankCacheGetter;
    private volatile BiConsumer<String, List<RerankResult>> rerankCacheSetter;

    @Autowired
    public RerankerService(OutboundUrlValidator outboundUrlValidator,
                           @Autowired(required = false) TokenCounterService tokenCounterService) {
        this(outboundUrlValidator, tokenCounterService, DEFAULT_REQUEST_TIMEOUT);
    }

    public RerankerService(OutboundUrlValidator outboundUrlValidator) {
        this(outboundUrlValidator, new TokenCounterService(), DEFAULT_REQUEST_TIMEOUT);
    }

    RerankerService(OutboundUrlValidator outboundUrlValidator,
                    TokenCounterService tokenCounterService,
                    Duration requestTimeout) {
        this.outboundUrlValidator = Objects.requireNonNull(outboundUrlValidator, "outboundUrlValidator 不能为空");
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
        this.requestTimeout = (requestTimeout != null && !requestTimeout.isNegative() && !requestTimeout.isZero())
                ? requestTimeout
                : DEFAULT_REQUEST_TIMEOUT;
        this.webClient = WebClient.builder()
                .exchangeStrategies(EXCHANGE_STRATEGIES)
                .build();
    }

    /**
     * 仅限同包单元测试直接实例化使用（默认仅放行 localhost mock server，仍拦截内网与元数据网段）。
     */
    RerankerService() {
        this(new OutboundUrlValidator("localhost"), new TokenCounterService(), DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * 注册精排结果缓存回调（供 ReactiveCacheClient 挂载 L1 Caffeine / L2 Redis 缓存）。
     */
    public void registerRerankCache(Function<String, List<RerankResult>> getter,
                                    BiConsumer<String, List<RerankResult>> setter) {
        this.rerankCacheGetter = getter;
        this.rerankCacheSetter = setter;
    }

    /**
     * 调用 Reranker API 对候选子块集进行精排（同步入口，供已在 boundedElastic 的检索链路调用）。
     */
    public List<RerankResult> rerank(String query, List<String> documents,
                                     String baseUrl, String apiKey, String model, int topN) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        if (Schedulers.isInNonBlockingThread()) {
            throw new IllegalStateException("禁止在 Netty 非阻塞线程同步调用 RerankerService.rerank");
        }
        try {
            return rerankReactive(query, documents, baseUrl, apiKey, model, topN).block();
        } catch (RuntimeException e) {
            Throwable unwrapped = Exceptions.unwrap(e);
            if (unwrapped instanceof IllegalArgumentException iae) {
                throw iae;
            }
            if (unwrapped instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Reranker 调用失败: " + SensitiveDataSanitizer.sanitize(unwrapped.getMessage()), unwrapped);
        }
    }

    /**
     * 纯响应式非阻塞精排调用：在 boundedElastic 执行 SSRF 校验与 JTokkit 1024t 护头截断，4s 超时。
     */
    public Mono<List<RerankResult>> rerankReactive(String query, List<String> documents,
                                                   String baseUrl, String apiKey, String model, int topN) {
        if (documents == null || documents.isEmpty() || topN <= 0) {
            return Mono.just(List.of());
        }
        int effectiveTopN = Math.min(topN, documents.size());

        return Mono.fromCallable(() -> {
                    // 出站请求前在 boundedElastic 强制执行 SSRF 校验（IllegalArgumentException 直接上抛映射 400）
                    outboundUrlValidator.validate(baseUrl);

                    List<String> truncatedDocs = new ArrayList<>(documents.size());
                    for (String doc : documents) {
                        String safeDoc = doc != null ? doc : "";
                        truncatedDocs.add(tokenCounterService.truncateHeadTokens(safeDoc, MAX_DOCUMENT_TOKENS, null));
                    }
                    return truncatedDocs;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(truncatedDocs -> {
                    Function<String, List<RerankResult>> getter = this.rerankCacheGetter;
                    BiConsumer<String, List<RerankResult>> setter = this.rerankCacheSetter;
                    String cacheKey = null;
                    if (getter != null || setter != null) {
                        cacheKey = buildRerankCacheKey(baseUrl, model, effectiveTopN, query, truncatedDocs);
                        if (getter != null) {
                            List<RerankResult> cached = getter.apply(cacheKey);
                            if (cached != null && !cached.isEmpty()) {
                                log.debug("命中 Reranker 缓存: model={}, size={}", model, cached.size());
                                return Mono.just(List.copyOf(cached));
                            }
                        }
                    }

                    String endpointUri = EmbeddingService.buildEndpointUri(baseUrl, "/rerank");
                    String truncatedQuery = tokenCounterService.truncateHeadTokens(
                            query != null ? query : "", MAX_DOCUMENT_TOKENS, null);

                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("model", model);
                    body.put("query", truncatedQuery);
                    body.put("documents", truncatedDocs);
                    body.put("top_n", effectiveTopN);

                    log.info("Reranker 请求: model={}, docs={}, topN={}", model, truncatedDocs.size(), effectiveTopN);
                    final String finalCacheKey = cacheKey;

                    return webClient.post()
                            .uri(endpointUri)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + (apiKey != null ? apiKey : ""))
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(body)
                            .retrieve()
                            .bodyToMono(String.class)
                            .timeout(requestTimeout)
                            .map(responseStr -> parseRerankResponse(responseStr, truncatedDocs.size()))
                            .doOnNext(parsed -> {
                                if (setter != null && finalCacheKey != null && !parsed.isEmpty()) {
                                    setter.accept(finalCacheKey, List.copyOf(parsed));
                                }
                            })
                            .onErrorMap(this::mapRerankException);
                });
    }

    private List<RerankResult> parseRerankResponse(String responseStr, int docCount) {
        final JsonNode root;
        try {
            root = objectMapper.readTree(responseStr);
        } catch (Exception e) {
            throw new RuntimeException("Reranker API 响应 JSON 解析失败", e);
        }

        JsonNode results = root != null ? root.get("results") : null;
        if (results == null || !results.isArray()) {
            log.warn("Reranker 响应缺少有效 results 数组");
            return List.of();
        }

        List<RerankResult> rerankResults = new ArrayList<>(results.size());
        for (JsonNode item : results) {
            if (item == null || !item.has("index") || !item.has("relevance_score")) {
                continue;
            }
            int index = item.get("index").asInt(-1);
            double score = item.get("relevance_score").asDouble(Double.NaN);
            if (index < 0 || index >= docCount || !Double.isFinite(score)) {
                continue;
            }
            rerankResults.add(new RerankResult(index, score));
        }

        // 确保严格按精排分数降序输出
        rerankResults.sort(Comparator.comparingDouble(RerankResult::score).reversed());
        log.info("Reranker 完成: {} 条结果", rerankResults.size());
        return rerankResults;
    }

    private Throwable mapRerankException(Throwable err) {
        Throwable u = Exceptions.unwrap(err);
        if (u instanceof IllegalArgumentException) {
            return u;
        }
        if (u instanceof WebClientResponseException wcre) {
            int status = wcre.getStatusCode().value();
            log.error("Reranker API 响应异常: status={}", status);
            if (status == 401) {
                return new RuntimeException("Reranker API Key 无效");
            }
            return new RuntimeException("Reranker 调用失败 [" + status + "]");
        }
        if (u instanceof TimeoutException) {
            log.warn("Reranker 请求达到 {}ms 超时上限", requestTimeout.toMillis());
            return new RuntimeException("Reranker 请求超时（" + requestTimeout.toMillis() + "ms）", u);
        }
        String sanitized = SensitiveDataSanitizer.sanitize(u.getMessage());
        log.error("Reranker 调用失败: {}", sanitized);
        if (sanitized.contains("401") || sanitized.contains("API Key 无效")) {
            return new RuntimeException("Reranker API Key 无效");
        }
        return new RuntimeException("Reranker 调用失败: " + sanitized, u);
    }

    static String buildRerankCacheKey(String baseUrl, String model, int topN, String query, List<String> docs) {
        StringBuilder sb = new StringBuilder();
        sb.append(baseUrl != null ? baseUrl.trim() : "").append('|')
          .append(model != null ? model.trim().toLowerCase(Locale.ROOT) : "").append('|')
          .append(topN).append('|')
          .append(query != null ? query.trim() : "");
        for (String d : docs) {
            sb.append('\u001F').append(d);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /**
     * 测试 Reranker API 连通性
     */
    public boolean testConnection(String baseUrl, String apiKey, String model) {
        try {
            rerank("test", List.of("test document"), baseUrl, apiKey, model, 1);
            return true;
        } catch (Exception e) {
            log.warn("Reranker 连通性测试失败: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
            return false;
        }
    }

    /** 精排结果：原始索引 + 相关性分数 */
    public record RerankResult(int index, double score) {}
}
