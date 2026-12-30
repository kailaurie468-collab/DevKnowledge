package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.mapper.KbSectionMapper;
import com.devknowledge.mapper.WikiEntityMapper;
import com.devknowledge.mapper.WikiEntitySourceMapper;
import com.devknowledge.mapper.WikiIndexMapper;
import com.devknowledge.model.KbSection;
import com.devknowledge.model.UserEmbeddingConfig;
import com.devknowledge.model.WikiIndex;
import com.devknowledge.model.WikiEntitySource;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wiki 知识图谱混合检索与 1-Hop 扩展服务（P2-T04 PG 单主架构）
 * <p>
 * 核心检索流水线：
 * <ol>
 *     <li>PG 词法检索（{@code wiki_entities.tsv} setweight + 名称/描述匹配）与 PG 向量检索（{@code wiki_entities.embedding} HNSW）；</li>
 *     <li>加权 RRF 融合选出 Top-3 高相关种子实体（{@code SEED_LIMIT = 3}）；</li>
 *     <li>单条 SQL 经 {@code wiki_relations} 双向 1-Hop 图谱扩展最多 Top-6 关联邻居实体（{@code ONE_HOP_LIMIT = 6}）；</li>
 *     <li>经 {@code wiki_entity_sources} 批量去重回查 {@code kb_sections} 完整父章节，附带原始知识库权威证据段落；</li>
 *     <li>对 {@code conflicting} / {@code deprecated} / {@code stale=true} 实体在上下文中显式标注警示，严格只显不藏。</li>
 * </ol>
 */
@Slf4j
@Service
public class WikiRetrievalService {

    private static final int DEFAULT_TOP_K = 5;
    public static final int SEED_TOP_K = 3;
    public static final int ONE_HOP_TOP_K = 6;
    private static final int MAX_PAGE_CONTENT_CHARS = 2000;
    private static final int MAX_SECTION_EVIDENCE_CHARS = 900;
    private static final int MAX_SNIPPET_CHARS = 240;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._+#-]{1,48}");

    private final WikiIndexMapper wikiIndexMapper;
    private final WikiFileService wikiFileService;
    private final JiebaSegmenter jiebaSegmenter;

    private WikiEntityMapper wikiEntityMapper;
    private WikiEntitySourceMapper wikiEntitySourceMapper;
    private KbSectionMapper kbSectionMapper;
    private EmbeddingConfigService embeddingConfigService;
    private EmbeddingService embeddingService;
    private EmbeddingUsageService embeddingUsageService;
    private EncryptionService encryptionService;
    private RrfRanker rrfRanker = new RrfRanker();
    private UnifiedTextPreprocessor preprocessor = UnifiedTextPreprocessor.getSharedInstance();
    private TransactionTemplate readOnlyTransactionTemplate;
    private volatile boolean hnswIterativeScanSupported = true;

    private static final Set<String> STOP_WORDS = Set.of(
            "的", "了", "是", "在", "和", "有", "不", "这", "我", "你", "他", "她", "它",
            "什么", "如何", "怎么", "为什么", "请", "帮", "帮我", "想", "要", "可以", "能",
            "实现", "使用", "编写", "代码", "示例", "一个", "需要",
            "the", "a", "an", "is", "are", "was", "were", "be", "been", "being",
            "have", "has", "had", "do", "does", "did", "will", "would", "could",
            "should", "may", "might", "can", "to", "of", "in", "for", "on", "with",
            "at", "by", "from", "as", "into", "about", "how", "what", "why", "when"
    );

    /**
     * 保留 3 参构造供既有单元测试（如 DemoAndWikiSkillLoopTest）直接构造
     */
    public WikiRetrievalService(WikiIndexMapper wikiIndexMapper,
                                WikiFileService wikiFileService,
                                JiebaSegmenter jiebaSegmenter) {
        this.wikiIndexMapper = wikiIndexMapper;
        this.wikiFileService = wikiFileService;
        this.jiebaSegmenter = jiebaSegmenter;
        if (jiebaSegmenter != null && jiebaSegmenter.getPreprocessor() != null) {
            this.preprocessor = jiebaSegmenter.getPreprocessor();
        }
    }

    @Autowired
    public WikiRetrievalService(WikiIndexMapper wikiIndexMapper,
                                WikiFileService wikiFileService,
                                JiebaSegmenter jiebaSegmenter,
                                @Autowired(required = false) WikiEntityMapper wikiEntityMapper,
                                @Autowired(required = false) WikiEntitySourceMapper wikiEntitySourceMapper,
                                @Autowired(required = false) KbSectionMapper kbSectionMapper,
                                @Autowired(required = false) EmbeddingConfigService embeddingConfigService,
                                @Autowired(required = false) EmbeddingService embeddingService,
                                @Autowired(required = false) EmbeddingUsageService embeddingUsageService,
                                @Autowired(required = false) EncryptionService encryptionService,
                                @Autowired(required = false) RrfRanker rrfRanker,
                                @Autowired(required = false) UnifiedTextPreprocessor preprocessor,
                                @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this(wikiIndexMapper, wikiFileService, jiebaSegmenter);
        this.wikiEntityMapper = wikiEntityMapper;
        this.wikiEntitySourceMapper = wikiEntitySourceMapper;
        this.kbSectionMapper = kbSectionMapper;
        this.embeddingConfigService = embeddingConfigService;
        this.embeddingService = embeddingService;
        this.embeddingUsageService = embeddingUsageService;
        this.encryptionService = encryptionService;
        if (rrfRanker != null) {
            this.rrfRanker = rrfRanker;
        }
        if (preprocessor != null) {
            this.preprocessor = preprocessor;
        }
        setTransactionManager(transactionManager);
    }

    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            TransactionTemplate ro = new TransactionTemplate(transactionManager);
            ro.setReadOnly(true);
            ro.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.readOnlyTransactionTemplate = ro;
        } else {
            this.readOnlyTransactionTemplate = null;
        }
    }

    public Mono<String> retrieveContext(UUID userId, String query) {
        return retrieveSources(userId, query, DEFAULT_TOP_K)
                .map(outcome -> {
                    if (outcome.isEmpty()) {
                        return "暂无相关 Wiki 知识库内容。";
                    }
                    return "以下是相关的 Wiki 知识库内容:\n\n" + outcome.contextText();
                });
    }

    /**
     * 执行 Wiki 知识图谱检索：
     * 优先走 PG 单主词法+向量 RRF Top-3 种子 + 单 SQL 1-Hop Top-6 扩展 + 回查 kb_sections；
     * 若在旧 3 参单测环境未注入 WikiEntityMapper（或用户仅有旧 source 摘要记录），平滑兼容 wiki_index 路径。
     */
    public Mono<WikiRetrievalOutcome> retrieveSources(UUID userId, String query, int topK) {
        if (userId == null || query == null || query.isBlank()) {
            return Mono.just(WikiRetrievalOutcome.empty());
        }
        int effectiveTopK = topK > 0 ? Math.min(topK, 15) : DEFAULT_TOP_K;

        if (wikiEntityMapper == null) {
            return retrieveFromLegacyIndex(userId, query, effectiveTopK);
        }

        String trimmedQuery = query.trim();

        // 1 & 2. 词法通道与远程 Embedding + 向量通道完全独立，在 boundedElastic 上并行执行缩短端到端延迟
        Mono<List<WikiEntityMapper.WikiEntitySearchHit>> lexicalMono = Mono.fromCallable(() -> {
            String orTsQuery = preprocessor.buildOrTsQuery(trimmedQuery);
            String ilikePattern = "%" + escapeLike(trimmedQuery.length() > 40 ? trimmedQuery.substring(0, 40) : trimmedQuery) + "%";
            return safeList(wikiEntityMapper.searchByLexical(userId, orTsQuery, ilikePattern, 15));
        }).subscribeOn(Schedulers.boundedElastic());

        Mono<List<WikiEntityMapper.WikiEntitySearchHit>> vectorMono = Mono.fromCallable(() ->
                safeList(executeEntityVectorSearchSync(userId, trimmedQuery, 15))
        ).subscribeOn(Schedulers.boundedElastic());

        return Mono.zip(lexicalMono, vectorMono)
                .flatMap(tuple -> Mono.fromCallable(() ->
                        assemblePgHybridGraphSearchSync(userId, tuple.getT1(), tuple.getT2(), effectiveTopK))
                        .subscribeOn(Schedulers.boundedElastic()))
                .flatMap(pgOutcome -> {
                    if (pgOutcome != null && !pgOutcome.isEmpty()) {
                        return Mono.just(pgOutcome);
                    }
                    return retrieveFromLegacyIndex(userId, query, effectiveTopK);
                });
    }

    // ==================== PG 单主 RRF Top-3 种子 + 单 SQL 1-Hop Top-6 + 回查 kb_sections ====================

    private WikiRetrievalOutcome assemblePgHybridGraphSearchSync(
            UUID userId,
            List<WikiEntityMapper.WikiEntitySearchHit> lexicalHits,
            List<WikiEntityMapper.WikiEntitySearchHit> vectorHits,
            int topK) {
        if (lexicalHits.isEmpty() && vectorHits.isEmpty()) {
            return WikiRetrievalOutcome.empty();
        }

        Map<UUID, WikiEntityMapper.WikiEntitySearchHit> entityById = new LinkedHashMap<>();
        for (WikiEntityMapper.WikiEntitySearchHit h : lexicalHits) {
            if (h != null && h.getId() != null) {
                entityById.putIfAbsent(h.getId(), h);
            }
        }
        for (WikiEntityMapper.WikiEntitySearchHit h : vectorHits) {
            if (h != null && h.getId() != null) {
                entityById.putIfAbsent(h.getId(), h);
            }
        }

        // 3. RRF 融合选出 Top-3 种子实体
        Map<UUID, Double> normalizedRrf = rrfRanker.computeNormalizedWeightedScores(
                lexicalHits,
                vectorHits,
                rrfRanker.getDefaultBm25Weight(),
                rrfRanker.getDefaultVectorWeight(),
                RrfRanker.DEFAULT_K,
                WikiEntityMapper.WikiEntitySearchHit::getId);

        int seedLimit = Math.min(SEED_TOP_K, topK);
        List<UUID> seedIds = normalizedRrf.keySet().stream()
                .limit(seedLimit)
                .toList();
        if (seedIds.isEmpty()) {
            return WikiRetrievalOutcome.empty();
        }

        // 4. 单 SQL 执行 wiki_relations 1-Hop 图谱关系扩展（最多 Top-6 关联邻居）
        int neighborLimit = Math.min(ONE_HOP_TOP_K, Math.max(0, Math.max(topK, SEED_TOP_K + ONE_HOP_TOP_K) - seedIds.size()));
        List<WikiEntityMapper.WikiNeighborHit> oneHopNeighbors = neighborLimit > 0
                ? safeList(wikiEntityMapper.expandOneHopNeighbors(userId, seedIds, ONE_HOP_TOP_K))
                : List.of();

        // 汇总选中的种子 + 1-Hop 邻居（总容量不超过 Math.max(topK, SEED_TOP_K + Math.min(ONE_HOP_TOP_K, topK))，按需截断至合理窗口）
        int maxTotalEntities = Math.min(SEED_TOP_K + ONE_HOP_TOP_K, Math.max(topK, SEED_TOP_K + 3));
        List<SelectedGraphNode> selectedNodes = new ArrayList<>();
        for (UUID seedId : seedIds) {
            WikiEntityMapper.WikiEntitySearchHit seed = entityById.get(seedId);
            if (seed == null) continue;
            double score = Math.max(0.15, normalizedRrf.getOrDefault(seedId, 0.5));
            selectedNodes.add(new SelectedGraphNode(
                    seed.getId(), seed.getName(), seed.getType(), seed.getDescription(),
                    seed.getPagePath(), seed.getCompiledContent(), seed.getVersionTag(),
                    seed.getStatus(), Boolean.TRUE.equals(seed.getStale()),
                    Math.round(score * 100.0) / 100.0, true, null, null));
        }

        for (WikiEntityMapper.WikiNeighborHit nb : oneHopNeighbors) {
            if (nb == null || nb.getId() == null || selectedNodes.size() >= maxTotalEntities) {
                break;
            }
            WikiEntityMapper.WikiEntitySearchHit anchorSeed = entityById.get(nb.getSeedId());
            double baseSeedScore = normalizedRrf.getOrDefault(nb.getSeedId(), 0.5);
            double edgeStrength = nb.getStrength() != null ? Math.min(1.0, Math.max(0.1, nb.getStrength())) : 0.5;
            double hopScore = Math.round(Math.min(0.89, baseSeedScore * 0.75 * edgeStrength + 0.15) * 100.0) / 100.0;
            String hopHint = (anchorSeed != null ? anchorSeed.getName() : "种子概念")
                    + " --[" + (nb.getRelation() != null ? nb.getRelation() : "related_to") + "]--> " + nb.getName();
            selectedNodes.add(new SelectedGraphNode(
                    nb.getId(), nb.getName(), nb.getType(), nb.getDescription(),
                    nb.getPagePath(), nb.getCompiledContent(), nb.getVersionTag(),
                    nb.getStatus(), Boolean.TRUE.equals(nb.getStale()),
                    hopScore, false, hopHint, nb.getRelationDescription()));
        }

        // 5. 批量回查 wiki_entity_sources -> kb_sections 完整父章节原文
        Map<UUID, List<KbSection>> sectionsByEntityId = loadLinkedSectionsBatch(
                selectedNodes.stream().map(SelectedGraphNode::id).toList());

        StringBuilder context = new StringBuilder();
        List<WikiSourceItem> sources = new ArrayList<>();
        Set<UUID> appendedSectionIds = new HashSet<>();

        for (SelectedGraphNode node : selectedNodes) {
            String resolvedBody = resolveEntityBodyWithLazyVaultFallback(userId, node);
            if (resolvedBody.isBlank()) {
                continue;
            }
            String title = (node.name() != null && !node.name().isBlank()) ? node.name() : "Wiki 实体";
            String pagePath = (node.pagePath() != null && !node.pagePath().isBlank())
                    ? node.pagePath()
                    : ("entities/" + WikiIngestService.normalizeEntityName(title) + ".md");

            context.append("## ").append(title).append(" (").append(pagePath).append(")");
            if (node.versionTag() != null && !node.versionTag().isBlank()) {
                context.append(" [").append(node.versionTag()).append("]");
            }
            context.append("\n");

            if (!node.isSeed() && node.hopRelationLabel() != null) {
                context.append("- 1-Hop 图谱关联: ").append(node.hopRelationLabel());
                if (node.hopRelationDesc() != null && !node.hopRelationDesc().isBlank()) {
                    context.append("（").append(node.hopRelationDesc()).append("）");
                }
                context.append("\n");
            }
            if ("conflicting".equalsIgnoreCase(node.status())) {
                context.append("- [状态警示: conflicting] 多源文档对该概念存在冲突定义，回答时请显式说明版本/方案差异！\n");
            } else if ("deprecated".equalsIgnoreCase(node.status())) {
                context.append("- [状态提示: deprecated] 该概念或 API 已标记为过时。\n");
            }
            if (node.stale()) {
                context.append("- [源文档状态: stale] 关联知识库源文档已变更或删除，待重新编译。\n");
            }

            context.append(truncateText(stripFrontmatter(resolvedBody), MAX_PAGE_CONTENT_CHARS)).append("\n");

            // 附带回查到的 kb_sections 原始知识库父章节依据（按 sectionId 去重防膨胀）
            List<KbSection> linkedSections = sectionsByEntityId.getOrDefault(node.id(), List.of());
            for (KbSection sec : linkedSections) {
                if (sec == null || sec.getId() == null || !appendedSectionIds.add(sec.getId())) {
                    continue;
                }
                if (sec.getContent() != null && !sec.getContent().isBlank()) {
                    context.append("\n### 关联知识库原始父章节依据（")
                            .append(sec.getHeadingPath() != null ? sec.getHeadingPath() : sec.getTitle())
                            .append("）\n")
                            .append(truncateMultiline(sec.getContent(), MAX_SECTION_EVIDENCE_CHARS))
                            .append("\n");
                }
            }
            context.append("\n");

            if (sources.size() < topK) {
                String snippetBase = (node.description() != null && !node.description().isBlank())
                        ? node.description()
                        : stripFrontmatter(resolvedBody);
                sources.add(new WikiSourceItem(
                        title,
                        pagePath,
                        node.type() != null ? node.type() : "entity",
                        truncateText(snippetBase, MAX_SNIPPET_CHARS),
                        node.score()));
            }
        }

        if (sources.isEmpty()) {
            return WikiRetrievalOutcome.empty();
        }
        return new WikiRetrievalOutcome(context.toString().trim(), sources);
    }

    private List<WikiEntityMapper.WikiEntitySearchHit> executeEntityVectorSearchSync(UUID userId, String query, int limit) {
        if (embeddingConfigService == null || embeddingService == null || encryptionService == null) {
            return List.of();
        }
        UserEmbeddingConfig embedConfig = embeddingConfigService.getActiveConfig(userId);
        if (embedConfig == null) {
            return List.of();
        }
        try {
            String apiKey = encryptionService.decrypt(embedConfig.getApiKey());
            String model = (embedConfig.getModelName() != null && !embedConfig.getModelName().isBlank())
                    ? embedConfig.getModelName().trim()
                    : "text-embedding-3-small";
            EmbeddingService.EmbeddingResult qEmb = embeddingService.embedQueryCached(
                    query, embedConfig.getBaseUrl(), apiKey, model, EmbeddingService.VECTOR_DIMENSION);
            if (qEmb.promptTokens() > 0 && embeddingUsageService != null) {
                embeddingUsageService.recordUsage(userId, embedConfig.getId(), qEmb.promptTokens());
            }
            String vecLiteral = EmbeddingService.vectorToString(qEmb.vectors().get(0));

            if (hnswIterativeScanSupported && readOnlyTransactionTemplate != null) {
                try {
                    List<WikiEntityMapper.WikiEntitySearchHit> hits = readOnlyTransactionTemplate.execute(status -> {
                        wikiEntityMapper.enableHnswIterativeScan();
                        wikiEntityMapper.setHnswMaxScanTuples();
                        return wikiEntityMapper.searchByVector(userId, vecLiteral, limit);
                    });
                    return safeList(hits);
                } catch (Exception txEx) {
                    String msg = txEx.getMessage() != null ? txEx.getMessage().toLowerCase(Locale.ROOT) : "";
                    if (msg.contains("hnsw.iterative_scan") || msg.contains("unrecognized configuration parameter")) {
                        hnswIterativeScanSupported = false;
                    }
                }
            }
            return safeList(wikiEntityMapper.searchByVector(userId, vecLiteral, limit));
        } catch (Exception e) {
            log.debug("Wiki 向量检索通道降级词法检索: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
            return List.of();
        }
    }

    private Map<UUID, List<KbSection>> loadLinkedSectionsBatch(List<UUID> entityIds) {
        if (entityIds == null || entityIds.isEmpty() || wikiEntitySourceMapper == null || kbSectionMapper == null) {
            return Map.of();
        }
        try {
            List<WikiEntitySource> links = wikiEntitySourceMapper.selectByEntityIds(entityIds);
            if (links == null || links.isEmpty()) {
                return Map.of();
            }
            List<UUID> sectionIds = links.stream()
                    .map(WikiEntitySource::getSectionId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            if (sectionIds.isEmpty()) {
                return Map.of();
            }
            List<KbSection> sections = kbSectionMapper.selectByIds(sectionIds);
            if (sections == null || sections.isEmpty()) {
                return Map.of();
            }
            Map<UUID, KbSection> sectionById = new HashMap<>();
            for (KbSection s : sections) {
                if (s != null && s.getId() != null) {
                    sectionById.put(s.getId(), s);
                }
            }
            Map<UUID, List<KbSection>> result = new HashMap<>();
            for (WikiEntitySource link : links) {
                if (link == null || link.getEntityId() == null || link.getSectionId() == null) continue;
                KbSection sec = sectionById.get(link.getSectionId());
                if (sec != null) {
                    result.computeIfAbsent(link.getEntityId(), k -> new ArrayList<>()).add(sec);
                }
            }
            return result;
        } catch (Exception e) {
            log.debug("回查 Wiki 关联 kb_sections 跳过: {}", e.getMessage());
            return Map.of();
        }
    }

    private String resolveEntityBodyWithLazyVaultFallback(UUID userId, SelectedGraphNode node) {
        if (node.compiledContent() != null && !node.compiledContent().isBlank()) {
            return node.compiledContent();
        }
        // 懒回读一次旧 wiki_vault 只读镜像（已在 boundedElastic 线程内）
        if (wikiFileService != null && node.pagePath() != null && !node.pagePath().isBlank()) {
            try {
                String legacy = wikiFileService.readPage(userId, node.pagePath()).block();
                if (legacy != null && !legacy.isBlank()) {
                    UnifiedTextPreprocessor.WeightedIndexTokens weighted =
                            preprocessor.buildWeightedIndexTokens(node.name(), legacy);
                    wikiEntityMapper.updateLazyBackfilledContent(
                            node.id(), legacy,
                            weighted.weightATokens(), weighted.weightBTokens(), weighted.weightCTokens());
                    return legacy;
                }
            } catch (Exception ignored) {
                // 忽略旧磁盘文件缺失
            }
        }
        return node.description() != null ? node.description() : "";
    }

    private record SelectedGraphNode(
            UUID id,
            String name,
            String type,
            String description,
            String pagePath,
            String compiledContent,
            String versionTag,
            String status,
            boolean stale,
            double score,
            boolean isSeed,
            String hopRelationLabel,
            String hopRelationDesc
    ) {}

    // ==================== 历史 wiki_index 兜底路径（兼容旧 3 参单测与旧 source 摘要记录） ====================

    private Mono<WikiRetrievalOutcome> retrieveFromLegacyIndex(UUID userId, String query, int effectiveTopK) {
        return Mono.fromCallable(() -> {
            if (wikiIndexMapper == null) {
                return List.<ScoredIndex>of();
            }
            List<WikiIndex> allIndex = wikiIndexMapper.selectList(
                    new LambdaQueryWrapper<WikiIndex>().eq(WikiIndex::getUserId, userId));
            if (allIndex == null || allIndex.isEmpty()) {
                return List.<ScoredIndex>of();
            }
            String queryLower = query.trim().toLowerCase(Locale.ROOT);
            List<String> keywords = extractSearchKeywords(query);
            if (keywords.isEmpty() && queryLower.isEmpty()) {
                return List.<ScoredIndex>of();
            }

            return allIndex.stream()
                    .filter(Objects::nonNull)
                    .filter(idx -> userId.equals(idx.getUserId()))
                    .filter(idx -> idx.getPagePath() != null && !idx.getPagePath().isBlank())
                    .map(idx -> new ScoredIndex(idx, calculateRelevanceScore(idx, keywords, queryLower)))
                    .filter(si -> si.score > 0)
                    .sorted(Comparator
                            .comparingDouble((ScoredIndex si) -> -si.score)
                            .thenComparing(
                                    si -> si.index.getUpdatedAt() != null ? si.index.getUpdatedAt() : Instant.EPOCH,
                                    Comparator.reverseOrder()))
                    .limit(effectiveTopK)
                    .toList();
        })
        .subscribeOn(Schedulers.boundedElastic())
        .flatMap(scoredList -> {
            if (scoredList.isEmpty()) {
                return Mono.just(WikiRetrievalOutcome.empty());
            }
            double maxScore = scoredList.stream().mapToDouble(si -> si.score).max().orElse(1.0);

            return Flux.fromIterable(scoredList)
                    .concatMap(si -> {
                        WikiIndex idx = si.index;
                        String pagePath = idx.getPagePath();
                        Mono<String> pageMono = wikiFileService != null
                                ? wikiFileService.readPage(userId, pagePath)
                                        .onErrorResume(e -> Mono.empty())
                                        .defaultIfEmpty("")
                                : Mono.just("");
                        return pageMono.map(rawContent -> {
                            String fallbackSummary = idx.getSummary() != null ? idx.getSummary().trim() : "";
                            String effectiveBody = (rawContent != null && !rawContent.isBlank())
                                    ? truncateText(rawContent.trim(), MAX_PAGE_CONTENT_CHARS)
                                    : fallbackSummary;
                            if (effectiveBody.isEmpty()) {
                                return Optional.<ResolvedWikiHit>empty();
                            }
                            String title = (idx.getTitle() != null && !idx.getTitle().isBlank())
                                    ? idx.getTitle().trim()
                                    : pagePath;
                            String snippetSource = !fallbackSummary.isEmpty() ? fallbackSummary : stripFrontmatter(effectiveBody);
                            String snippet = truncateText(snippetSource, MAX_SNIPPET_CHARS);
                            double normalizedScore = Math.min(1.0, Math.round((si.score / Math.max(maxScore, 1.0)) * 100.0) / 100.0);

                            WikiSourceItem item = new WikiSourceItem(
                                    title, pagePath, idx.getCategory(), snippet, normalizedScore);
                            String section = "## " + title + " (" + pagePath + ")\n" + effectiveBody;
                            return Optional.of(new ResolvedWikiHit(section, item));
                        });
                    })
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .collectList()
                    .map(hits -> {
                        if (hits.isEmpty()) {
                            return WikiRetrievalOutcome.empty();
                        }
                        StringBuilder context = new StringBuilder();
                        List<WikiSourceItem> sources = new ArrayList<>(hits.size());
                        for (ResolvedWikiHit hit : hits) {
                            context.append(hit.formattedSection()).append("\n\n");
                            sources.add(hit.sourceItem());
                        }
                        return new WikiRetrievalOutcome(context.toString().trim(), sources);
                    });
        });
    }

    List<String> extractSearchKeywords(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<String> keywords = new LinkedHashSet<>();
        try {
            String segmented = jiebaSegmenter != null ? jiebaSegmenter.segment(query) : "";
            if (segmented != null && !segmented.isBlank()) {
                for (String token : segmented.split("\\s+")) {
                    addCandidateKeyword(keywords, token);
                }
            }
        } catch (Exception e) {
            log.debug("Wiki 检索 Jieba 分词回退: {}", e.getMessage());
        }

        Matcher matcher = IDENTIFIER_PATTERN.matcher(query);
        while (matcher.find()) {
            String term = matcher.group();
            addCandidateKeyword(keywords, term);
            if (term.contains("-")) {
                addCandidateKeyword(keywords, term.replace("-", ""));
                for (String sub : term.split("-")) {
                    addCandidateKeyword(keywords, sub);
                }
            }
        }

        if (keywords.isEmpty()) {
            for (String raw : query.toLowerCase(Locale.ROOT).split("[\\s,;，；、。！？!?]+")) {
                String cleaned = raw.replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5+#_-]", "");
                addCandidateKeyword(keywords, cleaned);
                if (cleaned.length() >= 3 && cleaned.codePoints().allMatch(cp -> cp >= 0x4E00 && cp <= 0x9FA5)) {
                    for (int i = 0; i <= cleaned.length() - 2; i++) {
                        addCandidateKeyword(keywords, cleaned.substring(i, i + 2));
                    }
                }
            }
        }
        return new ArrayList<>(keywords);
    }

    private void addCandidateKeyword(Set<String> target, String rawToken) {
        if (rawToken == null) return;
        String token = rawToken.trim().toLowerCase(Locale.ROOT);
        if (token.length() < 2 || STOP_WORDS.contains(token)) return;
        target.add(token);
    }

    private double calculateRelevanceScore(WikiIndex idx, List<String> keywords, String queryLower) {
        double score = 0.0;
        String title = idx.getTitle() != null ? idx.getTitle().trim().toLowerCase(Locale.ROOT) : "";
        String summary = idx.getSummary() != null ? idx.getSummary().trim().toLowerCase(Locale.ROOT) : "";
        String pagePath = idx.getPagePath() != null ? idx.getPagePath().trim().toLowerCase(Locale.ROOT) : "";
        String titleCompact = title.replace("-", "");
        String[] tags = idx.getTags();

        if (title.length() >= 2 && queryLower.length() >= 2) {
            if (title.contains(queryLower) || queryLower.contains(title)) {
                score += 10.0;
            } else if (titleCompact.length() >= 2
                    && (titleCompact.contains(queryLower.replace("-", "")) || queryLower.replace("-", "").contains(titleCompact))) {
                score += 8.0;
            }
        }
        for (String keyword : keywords) {
            if (!title.isEmpty() && (title.contains(keyword) || titleCompact.contains(keyword))) {
                score += 3.5;
            } else if (!pagePath.isEmpty() && pagePath.contains(keyword)) {
                score += 2.0;
            }
        }
        if (!summary.isEmpty()) {
            for (String keyword : keywords) {
                if (summary.contains(keyword)) {
                    score += 1.5;
                }
            }
        }
        if (tags != null) {
            for (String tag : tags) {
                if (tag == null || tag.isBlank()) continue;
                String tagLower = tag.trim().toLowerCase(Locale.ROOT);
                for (String keyword : keywords) {
                    if (tagLower.contains(keyword) || keyword.contains(tagLower)) {
                        score += 2.5;
                    }
                }
            }
        }
        if (score > 0 && "entity".equalsIgnoreCase(idx.getCategory())) {
            score += 0.5;
        }
        return score;
    }

    private static <T> List<T> safeList(List<T> list) {
        return list != null ? list : List.of();
    }

    private static String escapeLike(String input) {
        return input.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String stripFrontmatter(String content) {
        if (content == null) return "";
        String trimmed = content.trim();
        if (trimmed.startsWith("---")) {
            int endIdx = trimmed.indexOf("\n---", 3);
            if (endIdx > 0) {
                return trimmed.substring(endIdx + 4).trim();
            }
        }
        return trimmed;
    }

    private static String truncateText(String text, int maxChars) {
        if (text == null || text.isEmpty()) return "";
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "...";
    }

    private static String truncateMultiline(String text, int maxChars) {
        if (text == null || text.isEmpty()) return "";
        String trimmed = text.trim();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars) + "\n...";
    }

    private record ScoredIndex(WikiIndex index, double score) {}

    private record ResolvedWikiHit(String formattedSection, WikiSourceItem sourceItem) {}

    public record WikiSourceItem(
            String title,
            String pagePath,
            String category,
            String snippet,
            double score
    ) {}

    public record WikiRetrievalOutcome(
            String contextText,
            List<WikiSourceItem> sources
    ) {
        public static WikiRetrievalOutcome empty() {
            return new WikiRetrievalOutcome("", List.of());
        }

        public boolean isEmpty() {
            return sources == null || sources.isEmpty() || contextText == null || contextText.isBlank();
        }
    }
}
