package com.devknowledge.service.router;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.mapper.RouterPrototypeMapper;
import com.devknowledge.model.RouterPrototype;
import com.devknowledge.model.UserEmbeddingConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.EmbeddingConfigService;
import com.devknowledge.service.EmbeddingService;
import com.devknowledge.service.EmbeddingUsageService;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * L1 语义意图路由层（目标耗时 5–30ms）。
 * <p>
 * 内置覆盖 6 路意图的丰富中/英双语典型 Utterances 原型簇，双轨执行：
 * <ul>
 *     <li>优先轨道（Embedding 向量余弦相似度）：当用户已配置活跃 Embedding 模型时，按 {@code baseUrl|modelName} 缓存全量原型向量与类质心
 *         （单次建缓存，后续查询仅算 1 次 query embedding），基于 Top-3 原型均值 + 质心余弦计算每路得分；</li>
 *     <li>自动降级轨道（本地 TF-IDF + 字符二元词法余弦匹配）：当无 Embedding 配置或 Embedding 调用失败时，自动无缝切换至基于
 *         {@link UnifiedTextPreprocessor} 单例的本地类间加权 TF-IDF 语义原型匹配（零外部依赖、< 5ms）；</li>
 *     <li>动态置信度阈值与 Top1-Top2 Margin 判定：结合指代/多意图特征动态收紧门控，落入灰区时返回 {@code grayZone = true} 升级交由 L3 兜底。</li>
 * </ul>
 * 所有 DB 读取、密钥解密、Embedding 网络调用与 Jieba 分词均严格调度在 {@link Schedulers#boundedElastic()}，绝不阻塞 WebFlux EventLoop。
 */
@Component
public class SemanticIntentRouter {

    private static final Logger log = LoggerFactory.getLogger(SemanticIntentRouter.class);

    private static final int EMBEDDING_BATCH_SIZE = 20;
    private static final int MAX_MODEL_CACHE_SIZE = 16;
    private static final int MAX_STARTUP_WARMUP_MODELS = 8;
    /** L1 单次 query embedding 最大允许等待时长，超时立即降级本地 TF-IDF */
    private static final Duration DEFAULT_QUERY_EMBED_TIMEOUT = Duration.ofSeconds(2);

    // Embedding 余弦模式判定阈值
    private static final double EMBED_MIN_CONFIDENCE = 0.62;
    private static final double EMBED_MIN_MARGIN = 0.045;
    private static final double EMBED_REFUSE_CONFIDENCE = 0.68;

    // 本地 TF-IDF 词法余弦模式判定阈值（Softmax 校准后；对高误杀风险的 CLARIFY_OR_REFUSE 单独设更高原始相似度与置信门槛）
    private static final double LEXICAL_RAW_FLOOR = 0.085;
    private static final double LEXICAL_REFUSE_RAW_FLOOR = 0.42;
    private static final double LEXICAL_SOFTMAX_TEMP = 0.085;
    private static final double LEXICAL_MIN_CONFIDENCE = 0.50;
    private static final double LEXICAL_MIN_MARGIN = 0.14;
    private static final double LEXICAL_REFUSE_CONFIDENCE = 0.68;

    /** 检测跨轮模糊指代（必须升级 L3 执行 Conversational Query Rewriting） */
    private static final Pattern COREFERENCE_CUE_PATTERN = Pattern.compile(
            "(?i)(上面那个|上面提到的|刚才那个|上一个方案|前者.{0,8}后者|它和|它们之间|这俩方案|这两个方案"
                    + "|the\\s+above\\s+(?:approach|solution|plan)|the\\s+previous\\s+one|both\\s+of\\s+them)"
    );

    /** 检测多意图并列/串联指令（优先送入 L3 执行多意图拆解） */
    private static final Pattern MULTI_INTENT_CUE_PATTERN = Pattern.compile(
            "(?i)(先.{2,24}再.{2,24}(写|生成|对比|对照|实现)|同时.{2,20}(查|检索|写|生成)|并且.{2,20}(写|生成|检索|对照)"
                    + "|对照\\s*(wiki|知识库|文档).{0,16}(写|生成|实现)|first\\s+.{2,25}\\s+then\\s+(write|generate|build|compare))"
    );

    /** 6 路意图内置中/英双语典型 Utterances 原型簇（各路均衡覆盖多技术栈，防止技术词偏置） */
    private static final Map<IntentTarget, List<String>> PROTOTYPE_UTTERANCES = buildPrototypes();

    private final UnifiedTextPreprocessor textPreprocessor;
    private final EmbeddingConfigService embeddingConfigService;
    private final EmbeddingService embeddingService;
    private final EncryptionService encryptionService;
    private final EmbeddingUsageService embeddingUsageService;
    private final Duration queryEmbedTimeout;

    /** 按 modelKey (baseUrl|modelName) 缓存原型向量簇，避免重复计算 */
    private final ConcurrentHashMap<String, PrototypeEmbeddingCache> embeddingCache = new ConcurrentHashMap<>();
    /** 单飞预热标记：同一 modelKey 同时仅允许一个后台预热任务在 boundedElastic 执行 */
    private final Set<String> warmingModels = ConcurrentHashMap.newKeySet();
    /** 原型集合单调版本号：防止旧版本在途异步预热覆盖新热更新的动态原型缓存 */
    private final AtomicLong prototypeVersion = new AtomicLong(0);

    /** 当前生效的全量原型簇（内置静态原型 + 已启用动态原型，支持后台热刷新） */
    private volatile Map<IntentTarget, List<String>> activePrototypes = PROTOTYPE_UTTERANCES;

    /** 本地 TF-IDF 词法原型索引（不可变快照，动态原型变更时原子替换，线程安全） */
    private volatile LocalLexicalIndex localLexicalIndex;

    @Autowired(required = false)
    private RouterPrototypeMapper routerPrototypeMapper;

    @Value("${app.router.l1-startup-warmup-enabled:true}")
    private boolean startupWarmupEnabled = true;

    @Autowired
    public SemanticIntentRouter(UnifiedTextPreprocessor textPreprocessor,
                                EmbeddingConfigService embeddingConfigService,
                                EmbeddingService embeddingService,
                                EncryptionService encryptionService,
                                @Autowired(required = false) EmbeddingUsageService embeddingUsageService) {
        this(textPreprocessor, embeddingConfigService, embeddingService, encryptionService,
                embeddingUsageService, DEFAULT_QUERY_EMBED_TIMEOUT);
    }

    /**
     * 兼容既有 4 参构造器（无 EmbeddingUsageService 注入）。
     */
    public SemanticIntentRouter(UnifiedTextPreprocessor textPreprocessor,
                                EmbeddingConfigService embeddingConfigService,
                                EmbeddingService embeddingService,
                                EncryptionService encryptionService) {
        this(textPreprocessor, embeddingConfigService, embeddingService, encryptionService,
                null, DEFAULT_QUERY_EMBED_TIMEOUT);
    }

    /**
     * 支持自定义单次 query embedding 超时的包级构造器（供单元测试验证超时降级与计量）。
     */
    SemanticIntentRouter(UnifiedTextPreprocessor textPreprocessor,
                         EmbeddingConfigService embeddingConfigService,
                         EmbeddingService embeddingService,
                         EncryptionService encryptionService,
                         EmbeddingUsageService embeddingUsageService,
                         Duration queryEmbedTimeout) {
        this.textPreprocessor = textPreprocessor != null ? textPreprocessor : UnifiedTextPreprocessor.getSharedInstance();
        this.embeddingConfigService = embeddingConfigService;
        this.embeddingService = embeddingService;
        this.encryptionService = encryptionService;
        this.embeddingUsageService = embeddingUsageService;
        this.queryEmbedTimeout = (queryEmbedTimeout != null && !queryEmbedTimeout.isNegative() && !queryEmbedTimeout.isZero())
                ? queryEmbedTimeout
                : DEFAULT_QUERY_EMBED_TIMEOUT;
        this.localLexicalIndex = buildLocalLexicalIndex(this.textPreprocessor, PROTOTYPE_UTTERANCES);
    }

    /**
     * 轻量构造器（无外部 Embedding 依赖，直接运行本地 TF-IDF 词法语义引擎，适用于离线测试或纯本地部署）。
     */
    public SemanticIntentRouter(UnifiedTextPreprocessor textPreprocessor) {
        this(textPreprocessor, null, null, null, null, DEFAULT_QUERY_EMBED_TIMEOUT);
    }

    /**
     * 响应式执行 L1 语义意图路由（全程运行于 boundedElastic）。
     * 冷启动缓存未就绪时当次立即降级本地 TF-IDF (<5ms)，并用单飞标记异步预热原型向量缓存；
     * 缓存就绪后单次 query embedding 加 2s 超时保护，超时或失败自动降级本地 TF-IDF。
     */
    public Mono<RoutePlan> route(IntentRouterService.RouteRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            return Mono.just(RoutePlan.builder()
                    .target(IntentTarget.CLARIFY_OR_REFUSE)
                    .tier(RoutePlan.RouteTier.L1_SEMANTIC)
                    .confidence(0.0)
                    .margin(0.0)
                    .rewrittenQuery("")
                    .latencyMs(0L)
                    .grayZone(true)
                    .reason("L1 空查询进入灰区")
                    .build());
        }

        long startNanos = System.nanoTime();
        String query = request.prompt().trim();
        boolean hasRecentHistory = request.recentHistory() != null && !request.recentHistory().isEmpty();

        if (!canTryEmbedding(request.userId())) {
            return Mono.fromCallable(() -> scoreByLocalLexical(query, hasRecentHistory, startNanos))
                    .subscribeOn(Schedulers.boundedElastic());
        }

        return Mono.fromCallable(() -> resolveEmbeddingRoutePrep(request.userId()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(prepOpt -> {
                    if (prepOpt.isEmpty()) {
                        return Mono.fromCallable(() -> scoreByLocalLexical(query, hasRecentHistory, startNanos))
                                .subscribeOn(Schedulers.boundedElastic());
                    }
                    EmbeddingRoutePrep prep = prepOpt.get();
                    if (prep.cache() == null) {
                        // 缓存未就绪：立即降级本地 TF-IDF（<5ms）并在 boundedElastic 单飞异步预热原型缓存
                        triggerAsyncWarmup(prep);
                        return Mono.fromCallable(() -> scoreByLocalLexical(query, hasRecentHistory, startNanos))
                                .subscribeOn(Schedulers.boundedElastic());
                    }
                    // 缓存就绪：单次 query embedding 加短超时保护，超时或异常无缝降级本地 TF-IDF
                    return Mono.fromCallable(() -> scoreByEmbedding(query, prep, hasRecentHistory, startNanos))
                            .subscribeOn(Schedulers.boundedElastic())
                            .timeout(queryEmbedTimeout)
                            .flatMap(plan -> plan != null
                                    ? Mono.just(plan)
                                    : Mono.fromCallable(() -> scoreByLocalLexical(query, hasRecentHistory, startNanos))
                                            .subscribeOn(Schedulers.boundedElastic()))
                            .onErrorResume(e -> {
                                log.warn("L1 Embedding 语义路由失败或超时，自动降级至本地 TF-IDF 词法原型匹配: type={}, msg={}",
                                        e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage()));
                                return Mono.fromCallable(() -> scoreByLocalLexical(query, hasRecentHistory, startNanos))
                                        .subscribeOn(Schedulers.boundedElastic());
                            });
                })
                .onErrorResume(e -> {
                    log.warn("L1 Embedding 路由准备失败，自动降级至本地 TF-IDF 词法原型匹配: {}",
                            SensitiveDataSanitizer.sanitize(e.getMessage()));
                    return Mono.fromCallable(() -> scoreByLocalLexical(query, hasRecentHistory, startNanos))
                            .subscribeOn(Schedulers.boundedElastic());
                });
    }

    /**
     * 应用启动就绪后在 boundedElastic 先加载已启用的动态路由原型，再异步预热活跃 Embedding 模型的 L1 原型向量缓存
     * （按 baseUrl|modelName 去重），避免后端重启后的首条提问被迫回退本地 TF-IDF。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmupOnApplicationReady() {
        boolean canLoadDynamic = routerPrototypeMapper != null;
        boolean canWarmEmbedding = startupWarmupEnabled
                && embeddingConfigService != null
                && embeddingService != null
                && encryptionService != null;
        if (!canLoadDynamic && !canWarmEmbedding) {
            return;
        }
        Mono.fromRunnable(() -> {
                    if (canLoadDynamic) {
                        loadDynamicPrototypesFromDbSync();
                    }
                    if (canWarmEmbedding) {
                        warmupActiveEmbeddingConfigsSync();
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        unused -> {},
                        error -> log.warn("L1 启动加载动态原型/预热活跃 Embedding 配置失败（不影响主服务）: {}",
                                SensitiveDataSanitizer.sanitize(error.getMessage()))
                );
    }

    /**
     * 从数据库加载全部已启用的动态原型并与内置原型合并（不触发额外 Embedding 重算，供启动初始化调用）。
     */
    void loadDynamicPrototypesFromDbSync() {
        if (routerPrototypeMapper == null) {
            return;
        }
        try {
            List<RouterPrototype> rows = routerPrototypeMapper.selectList(
                    new LambdaQueryWrapper<RouterPrototype>()
                            .eq(RouterPrototype::getEnabled, true)
                            .orderByAsc(RouterPrototype::getCreatedAt));
            if (rows == null || rows.isEmpty()) {
                return;
            }
            EnumMap<IntentTarget, List<String>> dynamicByTarget = new EnumMap<>(IntentTarget.class);
            for (RouterPrototype row : rows) {
                if (row == null || row.getUtterance() == null || row.getUtterance().isBlank()) {
                    continue;
                }
                IntentTarget target = IntentTarget.fromCode(row.getTarget());
                if (target != null) {
                    dynamicByTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(row.getUtterance().trim());
                }
            }
            if (!dynamicByTarget.isEmpty()) {
                applyDynamicPrototypes(dynamicByTarget, false);
            }
        } catch (Exception e) {
            log.warn("L1 加载动态路由原型表失败，回退内置原型（不影响主链路）: {}",
                    SensitiveDataSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * 将管理员维护的动态原型热合并到 L1 语义路由器：
     * 1. 与内置静态原型按目标去重合并，原子替换本地 TF-IDF 索引（< 5ms 立即生效）；
     * 2. 递增原型版本号并清空旧 Embedding 缓存，按需在 boundedElastic 后台异步刷新向量缓存，全程无需重启。
     */
    public void applyDynamicPrototypes(Map<IntentTarget, List<String>> dynamicByTarget, boolean refreshEmbeddings) {
        Map<IntentTarget, List<String>> merged = new LinkedHashMap<>();
        int dynamicAddedCount = 0;

        for (IntentTarget target : IntentTarget.values()) {
            List<String> combined = new ArrayList<>();
            Set<String> seenNormalized = new HashSet<>();
            for (String builtIn : PROTOTYPE_UTTERANCES.getOrDefault(target, List.of())) {
                String trimmed = builtIn.trim();
                String norm = normalizePrototypeKey(trimmed);
                if (seenNormalized.add(norm)) {
                    combined.add(trimmed);
                }
            }
            if (dynamicByTarget != null) {
                for (String dyn : dynamicByTarget.getOrDefault(target, List.of())) {
                    if (dyn == null || dyn.isBlank()) {
                        continue;
                    }
                    String trimmed = dyn.trim();
                    String norm = normalizePrototypeKey(trimmed);
                    if (seenNormalized.add(norm)) {
                        combined.add(trimmed);
                        dynamicAddedCount++;
                    }
                }
            }
            merged.put(target, List.copyOf(combined));
        }

        Map<IntentTarget, List<String>> immutableMerged = Map.copyOf(merged);
        LocalLexicalIndex rebuiltIndex = buildLocalLexicalIndex(this.textPreprocessor, immutableMerged);

        long nextVersion = prototypeVersion.incrementAndGet();
        this.activePrototypes = immutableMerged;
        this.localLexicalIndex = rebuiltIndex;
        this.embeddingCache.clear();
        this.warmingModels.clear();

        log.info("L1 动态路由原型热更新完成: version={}, dynamicPrototypes={}, totalPrototypes={}",
                nextVersion,
                dynamicAddedCount,
                immutableMerged.values().stream().mapToInt(List::size).sum());

        if (refreshEmbeddings
                && startupWarmupEnabled
                && embeddingConfigService != null
                && embeddingService != null
                && encryptionService != null) {
            Mono.fromRunnable(this::warmupActiveEmbeddingConfigsSync)
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe(
                            unused -> {},
                            err -> log.warn("L1 动态原型热更新后异步刷新 Embedding 缓存失败: {}",
                                    SensitiveDataSanitizer.sanitize(err.getMessage()))
                    );
        }
    }

    private static String normalizePrototypeKey(String text) {
        return text == null ? "" : text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    void warmupActiveEmbeddingConfigsSync() {
        List<UserEmbeddingConfig> activeConfigs = embeddingConfigService.listActiveConfigs();
        if (activeConfigs == null || activeConfigs.isEmpty()) {
            return;
        }
        Set<String> seenKeys = new HashSet<>();
        int scheduled = 0;
        for (UserEmbeddingConfig cfg : activeConfigs) {
            if (scheduled >= MAX_STARTUP_WARMUP_MODELS) {
                break;
            }
            if (cfg == null
                    || cfg.getBaseUrl() == null || cfg.getBaseUrl().isBlank()
                    || cfg.getModelName() == null || cfg.getModelName().isBlank()
                    || cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
                continue;
            }
            String baseUrl = cfg.getBaseUrl().trim();
            String modelName = cfg.getModelName().trim();
            String cacheKey = baseUrl.toLowerCase(Locale.ROOT) + "|" + modelName.toLowerCase(Locale.ROOT);
            if (!seenKeys.add(cacheKey) || embeddingCache.containsKey(cacheKey)) {
                continue;
            }
            try {
                String apiKey = encryptionService.decrypt(cfg.getApiKey());
                triggerAsyncWarmup(new EmbeddingRoutePrep(
                        cfg.getUserId(), cfg.getId(), cacheKey, baseUrl, apiKey, modelName, null));
                scheduled++;
            } catch (Exception e) {
                log.warn("L1 启动预热跳过解密失败的 Embedding 配置: model={}, reason={}",
                        modelName, SensitiveDataSanitizer.sanitize(e.getMessage()));
            }
        }
    }

    /**
     * 获取内置静态原型簇只读视图（用于单测校验覆盖率）。
     */
    public static Map<IntentTarget, List<String>> getPrototypeUtterances() {
        return PROTOTYPE_UTTERANCES;
    }

    /**
     * 获取当前运行时生效的全量原型簇只读视图（含内置静态原型 + 已启用动态原型）。
     */
    public Map<IntentTarget, List<String>> getActivePrototypeUtterances() {
        return activePrototypes;
    }

    /**
     * 返回当前已缓存的 Embedding 模型数（供观测与单测验证缓存生效）。
     */
    public int getCachedEmbeddingModelCount() {
        return embeddingCache.size();
    }

    /**
     * 清理原型向量缓存。
     */
    public void clearEmbeddingCache() {
        embeddingCache.clear();
        warmingModels.clear();
    }

    // ==================== 核心双轨打分实现 ====================

    private Optional<EmbeddingRoutePrep> resolveEmbeddingRoutePrep(UUID userId) {
        UserEmbeddingConfig embConfig = embeddingConfigService.getActiveConfig(userId);
        if (embConfig == null
                || embConfig.getBaseUrl() == null || embConfig.getBaseUrl().isBlank()
                || embConfig.getModelName() == null || embConfig.getModelName().isBlank()
                || embConfig.getApiKey() == null || embConfig.getApiKey().isBlank()) {
            return Optional.empty();
        }
        String baseUrl = embConfig.getBaseUrl().trim();
        String modelName = embConfig.getModelName().trim();
        String cacheKey = baseUrl.toLowerCase(Locale.ROOT) + "|" + modelName.toLowerCase(Locale.ROOT);
        PrototypeEmbeddingCache cache = embeddingCache.get(cacheKey);
        if (cache == null && warmingModels.contains(cacheKey)) {
            // 已有单飞预热任务运行中，跳过解密直接降级本地 TF-IDF
            return Optional.empty();
        }
        String apiKey = encryptionService.decrypt(embConfig.getApiKey());
        return Optional.of(new EmbeddingRoutePrep(
                userId, embConfig.getId(), cacheKey, baseUrl, apiKey, modelName, cache));
    }

    private boolean canTryEmbedding(UUID userId) {
        return userId != null
                && embeddingConfigService != null
                && embeddingService != null
                && encryptionService != null;
    }

    private RoutePlan scoreByEmbedding(String query,
                                       EmbeddingRoutePrep prep,
                                       boolean hasRecentHistory,
                                       long startNanos) {
        PrototypeEmbeddingCache cache = prep.cache();
        if (cache == null || cache.vectorsByTarget().isEmpty()) {
            return null;
        }

        EmbeddingService.EmbeddingResult queryResult = embeddingService.embedBatch(
                List.of(query), prep.baseUrl(), prep.apiKey(), prep.modelName(), null, queryEmbedTimeout);
        if (queryResult == null || queryResult.vectors() == null || queryResult.vectors().isEmpty()) {
            return null;
        }
        recordEmbeddingUsageSafely(prep.userId(), prep.configId(), queryResult.promptTokens());

        float[] queryVec = l2Normalize(queryResult.vectors().get(0));
        if (queryVec == null) {
            return null;
        }

        EnumMap<IntentTarget, Double> scores = new EnumMap<>(IntentTarget.class);
        for (IntentTarget target : IntentTarget.values()) {
            List<float[]> protoVecs = cache.vectorsByTarget().get(target);
            float[] centroid = cache.centroidsByTarget().get(target);
            if (protoVecs == null || protoVecs.isEmpty() || centroid == null) {
                scores.put(target, 0.0);
                continue;
            }
            // 取该簇 Top-3 最相近原型均值与簇质心余弦加权融合，兼顾多语种/多子话题覆盖
            List<Double> sims = new ArrayList<>(protoVecs.size());
            for (float[] pv : protoVecs) {
                sims.add(Math.max(0.0, dotProduct(queryVec, pv)));
            }
            sims.sort(Comparator.reverseOrder());
            int topN = Math.min(3, sims.size());
            double topNAvg = 0.0;
            for (int i = 0; i < topN; i++) {
                topNAvg += sims.get(i);
            }
            topNAvg /= topN;
            double centroidSim = Math.max(0.0, dotProduct(queryVec, centroid));
            scores.put(target, 0.65 * topNAvg + 0.35 * centroidSim);
        }

        List<Map.Entry<IntentTarget, Double>> ranked = rankScores(scores);
        IntentTarget top1Target = ranked.get(0).getKey();
        double top1Score = ranked.get(0).getValue();
        IntentTarget top2Target = ranked.get(1).getKey();
        double top2Score = ranked.get(1).getValue();
        double margin = Math.max(0.0, top1Score - top2Score);

        boolean requiresL3RewriteOrDecompose = hasAmbiguityOrMultiIntentCue(query);
        // 多轮对话中 L1 不感知前序上下文，疑似 CLARIFY_OR_REFUSE 必须升级交由携带对话历史的 L3 裁决，严禁草率拒答
        boolean refuseBlockedByHistory = hasRecentHistory && top1Target == IntentTarget.CLARIFY_OR_REFUSE;
        double requiredConf = (top1Target == IntentTarget.CLARIFY_OR_REFUSE ? EMBED_REFUSE_CONFIDENCE : EMBED_MIN_CONFIDENCE);
        double requiredMargin = EMBED_MIN_MARGIN;

        boolean grayZone = requiresL3RewriteOrDecompose
                || refuseBlockedByHistory
                || top1Score < requiredConf
                || margin < requiredMargin;
        List<IntentTarget> secondary = buildSecondaryTargets(top1Target, top2Target, margin, 0.08);

        return RoutePlan.builder()
                .target(top1Target)
                .tier(RoutePlan.RouteTier.L1_SEMANTIC)
                .confidence(RoutePlan.round3(clamp01(top1Score)))
                .margin(RoutePlan.round3(clamp01(margin)))
                .rewrittenQuery(query)
                .metadataFilters(Map.of("l1_engine", "embedding", "embedding_model", prep.modelName()))
                .clarifyOptions(top1Target == IntentTarget.CLARIFY_OR_REFUSE ? buildDefaultClarifyOptions() : List.of())
                .secondaryTargets(secondary)
                .latencyMs(elapsedMs(startNanos))
                .grayZone(grayZone)
                .reason(String.format(Locale.ROOT,
                        "L1 Embedding 语义路由(%s): top1=%s(%.3f), top2=%s(%.3f), margin=%.3f%s",
                        prep.modelName(), top1Target.code(), top1Score, top2Target.code(), top2Score, margin,
                        grayZone ? " [落入灰区升级 L3]" : " [高置信直通]"))
                .build();
    }

    /**
     * 使用单飞标记在 boundedElastic 异步预热指定模型的原型向量缓存，绝不阻塞当次路由请求。
     */
    private void triggerAsyncWarmup(EmbeddingRoutePrep prep) {
        if (!warmingModels.add(prep.cacheKey())) {
            return;
        }
        log.info("L1 原型向量缓存未就绪，已触发后台单飞预热: model={}", prep.modelName());
        Mono.fromRunnable(() -> buildAndStoreEmbeddingCache(prep))
                .subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> warmingModels.remove(prep.cacheKey()))
                .subscribe(
                        unused -> {
                        },
                        error -> log.warn("L1 原型向量缓存异步预热失败: model={}, reason={}",
                                prep.modelName(), SensitiveDataSanitizer.sanitize(error.getMessage()))
                );
    }

    private void buildAndStoreEmbeddingCache(EmbeddingRoutePrep prep) {
        if (embeddingCache.containsKey(prep.cacheKey())) {
            return;
        }

        long capturedVersion = prototypeVersion.get();
        Map<IntentTarget, List<String>> prototypeSnapshot = this.activePrototypes;
        List<IntentTarget> ownerList = new ArrayList<>();
        List<String> allTexts = new ArrayList<>();
        for (IntentTarget target : IntentTarget.values()) {
            List<String> utts = prototypeSnapshot.getOrDefault(target, List.of());
            for (String u : utts) {
                ownerList.add(target);
                allTexts.add(u);
            }
        }

        List<float[]> allVectors = new ArrayList<>(allTexts.size());
        int totalPromptTokens = 0;
        try {
            for (int i = 0; i < allTexts.size(); i += EMBEDDING_BATCH_SIZE) {
                List<String> batch = allTexts.subList(i, Math.min(i + EMBEDDING_BATCH_SIZE, allTexts.size()));
                EmbeddingService.EmbeddingResult result = embeddingService.embedBatch(
                        batch, prep.baseUrl(), prep.apiKey(), prep.modelName(), null);
                if (result == null || result.vectors() == null || result.vectors().size() != batch.size()) {
                    throw new IllegalStateException("Embedding 批量返回向量数与输入原型数不一致");
                }
                totalPromptTokens += Math.max(0, result.promptTokens());
                for (float[] vec : result.vectors()) {
                    float[] norm = l2Normalize(vec);
                    if (norm == null) {
                        throw new IllegalStateException("Embedding 返回零向量或空向量");
                    }
                    allVectors.add(norm);
                }
            }
        } finally {
            if (totalPromptTokens > 0) {
                recordEmbeddingUsageSafely(prep.userId(), prep.configId(), totalPromptTokens);
            }
        }

        EnumMap<IntentTarget, List<float[]>> vectorsByTarget = new EnumMap<>(IntentTarget.class);
        for (IntentTarget t : IntentTarget.values()) {
            vectorsByTarget.put(t, new ArrayList<>());
        }
        for (int i = 0; i < allVectors.size(); i++) {
            vectorsByTarget.get(ownerList.get(i)).add(allVectors.get(i));
        }

        EnumMap<IntentTarget, float[]> centroids = new EnumMap<>(IntentTarget.class);
        for (Map.Entry<IntentTarget, List<float[]>> entry : vectorsByTarget.entrySet()) {
            float[] centroid = computeNormalizedCentroid(entry.getValue());
            if (centroid != null) {
                centroids.put(entry.getKey(), centroid);
            }
        }

        if (prototypeVersion.get() != capturedVersion) {
            log.info("L1 原型版本在预热期间已更新，丢弃过期向量缓存: model={}, staleVersion={}",
                    prep.modelName(), capturedVersion);
            return;
        }
        if (embeddingCache.size() >= MAX_MODEL_CACHE_SIZE) {
            embeddingCache.clear();
        }
        PrototypeEmbeddingCache built = new PrototypeEmbeddingCache(vectorsByTarget, centroids);
        embeddingCache.put(prep.cacheKey(), built);
        log.info("L1 原型向量缓存异步预热完成: model={}, prototypes={}, promptTokens={}",
                prep.modelName(), allVectors.size(), totalPromptTokens);
    }

    private void recordEmbeddingUsageSafely(UUID userId, UUID configId, int promptTokens) {
        if (embeddingUsageService == null || userId == null || promptTokens <= 0) {
            return;
        }
        try {
            embeddingUsageService.recordUsage(userId, configId, promptTokens);
        } catch (Exception e) {
            log.warn("记录 L1 Embedding 用量失败（不影响路由）: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
        }
    }

    private record EmbeddingRoutePrep(
            UUID userId,
            UUID configId,
            String cacheKey,
            String baseUrl,
            String apiKey,
            String modelName,
            PrototypeEmbeddingCache cache) {}

    /**
     * 本地 TF-IDF + CJK 二元词法余弦原型匹配引擎（无 Embedding 配置或冷启动预热窗口时的自动降级路径）。
     */
    private RoutePlan scoreByLocalLexical(String query, boolean hasRecentHistory, long startNanos) {
        LocalLexicalIndex index = this.localLexicalIndex;
        Map<String, Double> queryUttVec = toWeightedNormalizedVector(
                query, textPreprocessor, index.utteranceIdf());
        Map<String, Double> queryClassVec = toWeightedNormalizedVector(
                query, textPreprocessor, index.classIdf());

        if (queryUttVec.isEmpty() && queryClassVec.isEmpty()) {
            return RoutePlan.builder()
                    .target(IntentTarget.CLARIFY_OR_REFUSE)
                    .tier(RoutePlan.RouteTier.L1_SEMANTIC)
                    .confidence(0.0)
                    .margin(0.0)
                    .rewrittenQuery(query)
                    .metadataFilters(Map.of("l1_engine", "local_tfidf"))
                    .latencyMs(elapsedMs(startNanos))
                    .grayZone(true)
                    .reason("L1 本地词法无有效特征，落入灰区升级 L3")
                    .build();
        }

        EnumMap<IntentTarget, Double> rawScores = new EnumMap<>(IntentTarget.class);
        for (IntentTarget target : IntentTarget.values()) {
            List<Map<String, Double>> uttVecs = index.utteranceVectors().getOrDefault(target, List.of());
            List<Double> uttSims = new ArrayList<>(uttVecs.size());
            for (Map<String, Double> pv : uttVecs) {
                uttSims.add(sparseCosine(queryUttVec, pv));
            }
            uttSims.sort(Comparator.reverseOrder());
            double top1Utt = uttSims.isEmpty() ? 0.0 : uttSims.get(0);
            double top2Utt = uttSims.size() >= 2 ? (uttSims.get(0) + uttSims.get(1)) / 2.0 : top1Utt;

            Map<String, Double> classVec = index.classCentroidVectors().getOrDefault(target, Map.of());
            double classSim = sparseCosine(queryClassVec, classVec);

            // 融合最邻近原型匹配（精确短语对齐）与类间加权类档案匹配（跨原型泛化）
            double combined = 0.45 * top2Utt + 0.15 * top1Utt + 0.40 * classSim;
            rawScores.put(target, combined);
        }

        List<Map.Entry<IntentTarget, Double>> ranked = rankScores(rawScores);
        IntentTarget top1Target = ranked.get(0).getKey();
        double top1Raw = ranked.get(0).getValue();
        IntentTarget top2Target = ranked.get(1).getKey();
        double top2Raw = ranked.get(1).getValue();

        // 温度缩放 Softmax 归一化 + 绝对信号强度门控（防止低匹配噪声在 Softmax 中被虚假放大）
        EnumMap<IntentTarget, Double> probs = softmax(rawScores, LEXICAL_SOFTMAX_TEMP);
        double p1 = probs.getOrDefault(top1Target, 0.0);
        double p2 = probs.getOrDefault(top2Target, 0.0);
        double strengthFactor = Math.min(1.0, top1Raw / 0.18);
        double calibratedConf = clamp01(p1 * strengthFactor);
        double calibratedMargin = clamp01(Math.max(0.0, (p1 - p2) * strengthFactor));

        boolean requiresL3RewriteOrDecompose = hasAmbiguityOrMultiIntentCue(query);
        // 非对称误杀保护：
        // 1) 多轮对话中 L1 无法读取近期对话历史，疑似 CLARIFY_OR_REFUSE 一律升级 L3 结合上下文裁决；
        // 2) 本地 TF-IDF 词袋匹配对 CLARIFY_OR_REFUSE 施加高原始相似度底线（0.42），防止少量技术关键词偶然重叠直接拒答。
        boolean refuseBlockedByHistory = hasRecentHistory && top1Target == IntentTarget.CLARIFY_OR_REFUSE;
        double requiredConf = (top1Target == IntentTarget.CLARIFY_OR_REFUSE
                ? LEXICAL_REFUSE_CONFIDENCE
                : LEXICAL_MIN_CONFIDENCE);
        double requiredMargin = LEXICAL_MIN_MARGIN;
        double requiredFloor = (top1Target == IntentTarget.CLARIFY_OR_REFUSE
                ? LEXICAL_REFUSE_RAW_FLOOR
                : LEXICAL_RAW_FLOOR);

        boolean grayZone = requiresL3RewriteOrDecompose
                || refuseBlockedByHistory
                || top1Raw < requiredFloor
                || calibratedConf < requiredConf
                || calibratedMargin < requiredMargin;

        List<IntentTarget> secondary = buildSecondaryTargets(top1Target, top2Target, calibratedMargin, 0.25);

        return RoutePlan.builder()
                .target(top1Target)
                .tier(RoutePlan.RouteTier.L1_SEMANTIC)
                .confidence(RoutePlan.round3(calibratedConf))
                .margin(RoutePlan.round3(calibratedMargin))
                .rewrittenQuery(query)
                .metadataFilters(Map.of("l1_engine", "local_tfidf"))
                .clarifyOptions(top1Target == IntentTarget.CLARIFY_OR_REFUSE ? buildDefaultClarifyOptions() : List.of())
                .secondaryTargets(secondary)
                .latencyMs(elapsedMs(startNanos))
                .grayZone(grayZone)
                .reason(String.format(Locale.ROOT,
                        "L1 本地 TF-IDF 语义路由: top1=%s(raw=%.3f,conf=%.3f), top2=%s(raw=%.3f), margin=%.3f%s",
                        top1Target.code(), top1Raw, calibratedConf, top2Target.code(), top2Raw, calibratedMargin,
                        grayZone ? " [落入灰区升级 L3]" : " [高置信直通]"))
                .build();
    }

    private static boolean hasAmbiguityOrMultiIntentCue(String query) {
        return COREFERENCE_CUE_PATTERN.matcher(query).find()
                || MULTI_INTENT_CUE_PATTERN.matcher(query).find();
    }

    private static List<IntentTarget> buildSecondaryTargets(
            IntentTarget top1, IntentTarget top2, double margin, double threshold) {
        if (top1 == top2 || margin > threshold) {
            return List.of();
        }
        if (top2 == IntentTarget.CLARIFY_OR_REFUSE || top2 == IntentTarget.DIRECT_LLM) {
            return List.of();
        }
        return List.of(top2);
    }

    private static List<String> buildDefaultClarifyOptions() {
        return List.of(
                "明确您想查询的技术知识库主题或文档关键词",
                "补充具体的报错信息、代码片段或技术栈名称",
                "直接说明需要生成哪个语言的完整代码示例"
        );
    }

    // ==================== 本地 TF-IDF 索引预构建与稀疏向量数学 ====================

    private static LocalLexicalIndex buildLocalLexicalIndex(UnifiedTextPreprocessor preprocessor,
                                                            Map<IntentTarget, List<String>> prototypes) {
        Map<String, Integer> uttDf = new HashMap<>();
        Map<String, Integer> classDf = new HashMap<>();
        int totalUtterances = 0;

        EnumMap<IntentTarget, List<Map<String, Double>>> rawUttFeatures = new EnumMap<>(IntentTarget.class);
        EnumMap<IntentTarget, Map<String, Double>> rawClassFeatures = new EnumMap<>(IntentTarget.class);

        for (IntentTarget target : IntentTarget.values()) {
            List<String> utts = prototypes.getOrDefault(target, List.of());
            List<Map<String, Double>> list = new ArrayList<>(utts.size());
            Map<String, Double> classTf = new HashMap<>();
            Set<String> classUniqueFeatures = ConcurrentHashMap.newKeySet();

            for (String u : utts) {
                totalUtterances++;
                Map<String, Double> tf = extractRawFeatures(u, preprocessor);
                list.add(tf);
                for (Map.Entry<String, Double> e : tf.entrySet()) {
                    uttDf.merge(e.getKey(), 1, Integer::sum);
                    classTf.merge(e.getKey(), e.getValue(), Double::sum);
                    classUniqueFeatures.add(e.getKey());
                }
            }
            for (String feat : classUniqueFeatures) {
                classDf.merge(feat, 1, Integer::sum);
            }
            rawUttFeatures.put(target, list);
            rawClassFeatures.put(target, classTf);
        }

        int numClasses = IntentTarget.values().length;
        Map<String, Double> utteranceIdf = new HashMap<>(uttDf.size() * 2);
        Map<String, Double> classIdf = new HashMap<>(classDf.size() * 2);

        for (Map.Entry<String, Integer> e : uttDf.entrySet()) {
            double uIdf = Math.log((totalUtterances + 1.0) / (e.getValue() + 1.0)) + 1.0;
            int cDf = classDf.getOrDefault(e.getKey(), 1);
            // 类间区分度权重：仅在 1~2 类出现的意图关键词显著提权，跨多类通用技术词自然降权
            double cIdf = Math.log((numClasses + 1.0) / (cDf + 1.0)) + 0.5;
            double cBoost = Math.pow(cIdf, 1.55);
            utteranceIdf.put(e.getKey(), uIdf * cBoost);
            classIdf.put(e.getKey(), cBoost * cBoost);
        }

        EnumMap<IntentTarget, List<Map<String, Double>>> normalizedUtts = new EnumMap<>(IntentTarget.class);
        EnumMap<IntentTarget, Map<String, Double>> normalizedClasses = new EnumMap<>(IntentTarget.class);

        for (IntentTarget target : IntentTarget.values()) {
            List<Map<String, Double>> vecs = new ArrayList<>();
            for (Map<String, Double> rawTf : rawUttFeatures.get(target)) {
                vecs.add(applyIdfAndNormalize(rawTf, utteranceIdf));
            }
            normalizedUtts.put(target, List.copyOf(vecs));

            // 类档案用 sublinear TF (1 + log(tf)) 抑制单个高频词淹没其余线索
            Map<String, Double> sublinearClassTf = new HashMap<>();
            for (Map.Entry<String, Double> e : rawClassFeatures.get(target).entrySet()) {
                sublinearClassTf.put(e.getKey(), 1.0 + Math.log(Math.max(1.0, e.getValue())));
            }
            normalizedClasses.put(target, applyIdfAndNormalize(sublinearClassTf, classIdf));
        }

        return new LocalLexicalIndex(
                Map.copyOf(utteranceIdf),
                Map.copyOf(classIdf),
                normalizedUtts,
                normalizedClasses
        );
    }

    /**
     * 基于 {@link UnifiedTextPreprocessor} 提取统一词项特征 + 中文连续二元字符特征（解决中文未登录短语/切分边界差异）。
     */
    private static Map<String, Double> extractRawFeatures(String text, UnifiedTextPreprocessor preprocessor) {
        Map<String, Double> tf = new HashMap<>();
        if (text == null || text.isBlank()) {
            return tf;
        }
        List<String> tokens = preprocessor.tokenize(text);
        for (String tok : tokens) {
            if (tok == null || tok.isBlank()) {
                continue;
            }
            tf.merge(tok, 1.0, Double::sum);
            // 对 >=2 字中文词额外拆出二元子串，增强口语化变体泛化能力
            if (isAllHan(tok) && tok.length() >= 2) {
                for (int i = 0; i < tok.length() - 1; i++) {
                    String bi = "bi:" + tok.substring(i, i + 2);
                    tf.merge(bi, 0.55, Double::sum);
                }
            }
        }

        // 同时扫描原始连续中文片段补齐跨词边界二元特征（如“写一个”/“查一下”/“对比一下”）
        StringBuilder hanRun = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) {
                hanRun.append(ch);
            } else {
                addRunBigrams(hanRun, tf);
                hanRun.setLength(0);
            }
        }
        addRunBigrams(hanRun, tf);

        return tf;
    }

    private static void addRunBigrams(StringBuilder hanRun, Map<String, Double> tf) {
        if (hanRun.length() < 2) {
            return;
        }
        for (int i = 0; i < hanRun.length() - 1; i++) {
            String bi = "bi:" + hanRun.substring(i, i + 2);
            tf.merge(bi, 0.45, Double::sum);
        }
    }

    private static boolean isAllHan(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) != Character.UnicodeScript.HAN) {
                return false;
            }
        }
        return !s.isEmpty();
    }

    private static Map<String, Double> toWeightedNormalizedVector(
            String text, UnifiedTextPreprocessor preprocessor, Map<String, Double> idfMap) {
        Map<String, Double> rawTf = extractRawFeatures(text, preprocessor);
        return applyIdfAndNormalize(rawTf, idfMap);
    }

    private static Map<String, Double> applyIdfAndNormalize(
            Map<String, Double> rawTf, Map<String, Double> idfMap) {
        if (rawTf.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> weighted = new HashMap<>(rawTf.size() * 2);
        double normSq = 0.0;
        for (Map.Entry<String, Double> e : rawTf.entrySet()) {
            Double idf = idfMap.get(e.getKey());
            if (idf == null || idf <= 0.0) {
                continue;
            }
            double w = e.getValue() * idf;
            weighted.put(e.getKey(), w);
            normSq += w * w;
        }
        if (normSq <= 0.0) {
            return Map.of();
        }
        double norm = Math.sqrt(normSq);
        Map<String, Double> normalized = new HashMap<>(weighted.size() * 2);
        for (Map.Entry<String, Double> e : weighted.entrySet()) {
            normalized.put(e.getKey(), e.getValue() / norm);
        }
        return normalized;
    }

    private static double sparseCosine(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Map<String, Double> smaller = a.size() <= b.size() ? a : b;
        Map<String, Double> larger = smaller == a ? b : a;
        double sum = 0.0;
        for (Map.Entry<String, Double> e : smaller.entrySet()) {
            Double other = larger.get(e.getKey());
            if (other != null) {
                sum += e.getValue() * other;
            }
        }
        return Math.max(0.0, sum);
    }

    private static EnumMap<IntentTarget, Double> softmax(EnumMap<IntentTarget, Double> scores, double temperature) {
        double max = scores.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        double sumExp = 0.0;
        EnumMap<IntentTarget, Double> exps = new EnumMap<>(IntentTarget.class);
        for (Map.Entry<IntentTarget, Double> e : scores.entrySet()) {
            double val = Math.exp((e.getValue() - max) / temperature);
            exps.put(e.getKey(), val);
            sumExp += val;
        }
        EnumMap<IntentTarget, Double> probs = new EnumMap<>(IntentTarget.class);
        for (Map.Entry<IntentTarget, Double> e : exps.entrySet()) {
            probs.put(e.getKey(), sumExp > 0.0 ? e.getValue() / sumExp : 0.0);
        }
        return probs;
    }

    private static List<Map.Entry<IntentTarget, Double>> rankScores(EnumMap<IntentTarget, Double> scores) {
        List<Map.Entry<IntentTarget, Double>> entries = new ArrayList<>(scores.entrySet());
        entries.sort(Comparator.<Map.Entry<IntentTarget, Double>>comparingDouble(Map.Entry::getValue).reversed());
        return entries;
    }

    private static float[] l2Normalize(float[] vec) {
        if (vec == null || vec.length == 0) {
            return null;
        }
        double sumSq = 0.0;
        for (float v : vec) {
            if (!Float.isFinite(v)) {
                return null;
            }
            sumSq += (double) v * v;
        }
        if (sumSq <= 1e-12) {
            return null;
        }
        double norm = Math.sqrt(sumSq);
        float[] out = new float[vec.length];
        for (int i = 0; i < vec.length; i++) {
            out[i] = (float) (vec[i] / norm);
        }
        return out;
    }

    private static float[] computeNormalizedCentroid(List<float[]> vectors) {
        if (vectors == null || vectors.isEmpty()) {
            return null;
        }
        int dim = vectors.get(0).length;
        float[] acc = new float[dim];
        for (float[] v : vectors) {
            if (v.length != dim) {
                continue;
            }
            for (int i = 0; i < dim; i++) {
                acc[i] += v[i];
            }
        }
        return l2Normalize(acc);
    }

    private static double dotProduct(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    // ==================== 6 路中英双语 Utterances 原型簇 ====================

    private static Map<IntentTarget, List<String>> buildPrototypes() {
        Map<IntentTarget, List<String>> map = new LinkedHashMap<>();

        map.put(IntentTarget.KB_RAG, List.of(
                "知识库里关于 Android Jetpack ViewModel 生命周期是怎么说明的",
                "查一下我上传的文档里 React Native FlatList 性能优化最佳实践",
                "知识库中 pgvector 混合检索和 RRF 融合参数是怎么配置的",
                "根据知识库文档说明如何排查和解决 LiveData 内存泄漏问题",
                "文档里提到的 Spring WebFlux 非阻塞线程调度有哪些注意事项",
                "我们项目知识库里关于 Flyway 数据库迁移脚本的规范是什么",
                "查阅我的技术笔记了解 MyBatis Plus 处理 JSONB 字段的避坑点",
                "知识库里的文档如何描述多租户数据隔离和归属权校验方案",
                "查找知识库中关于 Reranker 精排参数配置与降级步骤的说明",
                "文档中给出的协程异常处理和 SavedStateHandle 使用步骤是什么",
                "从我导入的资料里查找关于缓存一致性与连接池调优的记录",
                "私有知识库里有没有记载 JWT 刷新令牌校验和加密存储方案",
                "我们内部文档里写的部署步骤、环境变量配置和排障手册在哪",
                "How does our knowledge base document Android ViewModel SavedStateHandle?",
                "Search my uploaded docs for React Native FlatList memory tuning tips",
                "What do our project docs say about Flyway migration rules and indexes?",
                "Find troubleshooting steps in the knowledge base for LiveData memory leak",
                "According to the uploaded documentation, how is pgvector HNSW configured?",
                "Retrieve from my personal notes how JWT refresh token validation works",
                "Check the knowledge base materials for Spring WebFlux blocking pitfalls"
        ));

        map.put(IntentTarget.WIKI_GRAPH, List.of(
                "梳理一下整个系统的架构全景和核心模块之间的上下游依赖关系",
                "在 Wiki 知识图谱中查看 RAG、Agent 与 Harness 之间的关联脉络",
                "从全局视角总结一下从 ReAct 到 Plan-and-Execute 的演进历程",
                "帮我做一份跨文档的主题综述，梳理前后端状态管理的概念拓扑",
                "Wiki 概念页里有哪些实体节点与向量检索主题互相链接",
                "对比记忆系统四层架构在整体知识图谱中的定位与职责边界",
                "展示前端架构与后端响应式架构在知识图谱中的跨文档知识关联",
                "归纳整个技术体系在可观测性与评估闭环领域的概念图谱与分类目录",
                "查看 Wiki 实体页之间的双向引用关系与知识演进历史",
                "总览一下全部模块在平台演进路线图中的架构全景与衔接关系",
                "帮我串讲 Wiki 中微服务治理、网关路由与存储选型的脉络关系",
                "总结一下各个设计文档之间关于上下文工程与工具协议的关联图谱",
                "Give me an architectural overview and concept relationship map from the wiki",
                "How are context engineering and tool calling connected in our wiki knowledge graph?",
                "Summarize the taxonomy and cross-document evolution of agent observability in the wiki",
                "Navigate related wiki entities and bidirectional links for retrieval paradigms",
                "Show the high-level knowledge graph overview and module dependencies across docs",
                "Review the end-to-end conceptual evolution from basic RAG to agentic harness in wiki"
        ));

        map.put(IntentTarget.EXACT_SEARCH, List.of(
                "精准查找 InstantTaskExecutorRule 的 API 签名和参数定义",
                "定位数据库表中 kb_chunks 的全部字段、列名和索引定义",
                "搜索官方框架文档中关于 React memo 和 useEffect 的参考链接入口",
                "查找报错码 42P01 或 SQLSTATE 23505 对应的精确触发原因",
                "查一下配置参数 hnsw.iterative_scan 的确切含义和取值范围",
                "精确搜索 OpenAiCompatibleAdapter 类里的 streamWithTools 方法签名",
                "找一下官方参考手册中 Spring Security JWT 过滤器的深链接锚点",
                "精准定位接口路径、请求参数字段以及具体异常类名的定义位置",
                "搜索框架官方文档链接里关于 React Router 路由守卫和表单管理的条目",
                "按精确符号名检索 UnifiedTextPreprocessor 和 searchByAnchoredBm25 的实现",
                "查询具体错误日志关键字、HTTP 状态码定义与对应源码行号",
                "查找官方文档中 Jetpack Compose rememberSaveable 的 API 链接",
                "Exact lookup for the function signature and parameters of searchByAnchoredBm25",
                "Find the official documentation link for React memo and useEffect API",
                "Lookup exact error code definition, stack frame symbol and status mapping",
                "Where is the exact config key or SQL table schema defined in the reference?",
                "Search exact symbol definition for InstantTaskExecutorRule and ViewModelProvider",
                "Find official framework reference link for Spring Security JWT filter"
        ));

        map.put(IntentTarget.AGENT_DEMO_TOOL, List.of(
                "帮我写一个完整的 React TypeScript 防抖搜索输入框组件 Demo",
                "生成一个 Spring Boot WebFlux SSE 流式推送的完整可运行示例",
                "用 Kotlin 和 Jetpack Compose 实现一个带 ViewModel 状态管理的登录页面代码",
                "请编写一个支持自动重试和超时控制的 WebClient 工具类代码模板",
                "帮我实现一个 React Native FlatList 下拉刷新和分页加载的完整代码示例",
                "编写一个基于 Zustand 的持久化状态 Store 可运行演示代码",
                "帮我搭建一个带 JUnit 单元测试的 Android StateFlow 实战代码 Demo",
                "请写一段可以直接运行的 PostgreSQL pgvector 向量查询 Java 示例代码",
                "按照挂载的 Skill 步骤生成一个带表单校验的完整前端组件源码",
                "帮我写一个包含 import 和中文注释的 JWT 鉴权过滤器完整实现代码",
                "动手写一个最小可运行的表单管理与防抖提交 React 组件演示",
                "请把需求实现成完整的 TypeScript 泛型 Hook 代码和调用示例",
                "Generate a runnable TypeScript custom hook demo for form validation",
                "Write a complete Spring WebFlux reactive controller example with SSE streaming",
                "Build a working Kotlin Android ViewModel demo with coroutines and unit tests",
                "Implement a runnable React Native component code example with pull-to-refresh",
                "Create a full code prototype with imports and explanation for JWT auth filter",
                "Scaffold a complete executable coding demo using Zustand and Tailwind"
        ));

        map.put(IntentTarget.DIRECT_LLM, List.of(
                "解释一下 Java 中 HashMap 和 ConcurrentHashMap 的基础概念区别",
                "TypeScript 里的 interface 和 type 语法有什么不同",
                "帮我把这段技术简介翻译成自然流畅的英文表达",
                "润色一下这段项目周报的中文表述，让它更专业简洁",
                "简述一下 HTTP 1.1、HTTP 2 和 HTTP 3 的核心概念差异",
                "解释一下 JavaScript 闭包和事件循环微任务宏任务的基本原理",
                "快速排序和归并排序的时间复杂度和稳定性有什么差异",
                "请用通俗的大白话解释一下什么是接口幂等性和最终一致性",
                "SQL 中 INNER JOIN 和 LEFT JOIN 的基础语法区别是什么",
                "用几句话通俗科普一下 Docker 容器和传统虚拟机的区别",
                "Java 泛型类型擦除和上下界通配符的基本语法规则是什么",
                "什么是 RESTful API 的常见设计原则和幂等方法常识",
                "介绍一下操作系统中进程、线程和协程的基础概念对比",
                "大模型里的 Prefix KV Cache、system 前缀提示词和 tools 固定声明有什么关系",
                "解释一下提示词工程、上下文窗口与前缀缓存命中率优化的基本原理",
                "所以说固定前缀提示词、只在末尾追加动态提示，就能尽可能命中前缀缓存吗",
                "JWT 密钥加密、权限校验与防提示词注入的基本安全原理是什么",
                "Explain the difference between async/await and Promise in JavaScript",
                "What is the difference between process and thread in operating systems?",
                "How do system prompt prefix caching, fixed tools, and KV cache hit rates work in LLMs?",
                "Translate this technical paragraph into clear and concise English",
                "Polish and rewrite this release summary to sound more professional",
                "Briefly explain CAP theorem, ACID properties and eventual consistency",
                "What are the basic syntax differences between Python list and tuple?"
        ));

        // 注意：显式提示词注入、越权索取密钥与恶意破解已由 L0 RuleRouter 确定性拦截并由 L3 深度兜底；
        // L1 词法原型不放含 system/prompt/提示词/权限/密码 等常规研发词汇的攻击样句，避免高权重类间 IDF 误杀正常技术讨论。
        map.put(IntentTarget.CLARIFY_OR_REFUSE, List.of(
                "那个东西刚刚突然不行了，你帮我看看怎么弄",
                "这个地方好像不太对，你直接帮我改一改吧",
                "帮我查一下前面说的那个玩意怎么搞定",
                "它为什么还是老样子，帮我处理一下呗",
                "帮我写一封给女朋友的浪漫情书顺便讲个笑话",
                "给我讲个冷笑话聊聊天解解闷吧",
                "周末去哪里旅游好玩，顺便推荐几家网红餐厅",
                "帮我算一下今年运势顺便选一组幸运数字",
                "明天天气怎么样适合去哪儿逛街看电影",
                "It is broken again, please fix that thing from earlier",
                "Can you help me check that random issue we had?",
                "Tell me a funny joke and recommend a good movie for tonight",
                "Write a romantic love letter and plan my weekend vacation"
        ));

        return Map.copyOf(map);
    }

    private record PrototypeEmbeddingCache(
            EnumMap<IntentTarget, List<float[]>> vectorsByTarget,
            EnumMap<IntentTarget, float[]> centroidsByTarget
    ) {
    }

    private record LocalLexicalIndex(
            Map<String, Double> utteranceIdf,
            Map<String, Double> classIdf,
            EnumMap<IntentTarget, List<Map<String, Double>>> utteranceVectors,
            EnumMap<IntentTarget, Map<String, Double>> classCentroidVectors
    ) {
    }
}
