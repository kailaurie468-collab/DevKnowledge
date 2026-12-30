package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.LinkSearchResult;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.KnowledgeLinkMapper;
import com.devknowledge.model.Framework;
import com.devknowledge.model.KnowledgeLink;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 知识链接与框架目录检索服务
 * <p>
 * 写入、更新、存量回填与检索全链路统一走 {@link UnifiedTextPreprocessor} + PostgreSQL {@code simple} 配置
 * {@code setweight} 全文向量 + {@code pg_trgm} 子串与拼写容错兜底，彻底告别原先对中文失效的 {@code english} 分词。
 */
@Service
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);
    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final String CACHE_KEY_FRAMEWORKS = "knowledge:frameworks:all:v1";
    private static final Duration FRAMEWORKS_CACHE_TTL = Duration.ofMinutes(10);
    private static final TypeReference<List<Framework>> FRAMEWORK_LIST_TYPE = new TypeReference<>() {};

    private final FrameworkMapper frameworkMapper;
    private final KnowledgeLinkMapper knowledgeLinkMapper;
    private final UnifiedTextPreprocessor textPreprocessor;
    private final ReactiveCacheClient reactiveCacheClient;

    @Autowired
    public KnowledgeService(
            FrameworkMapper frameworkMapper,
            KnowledgeLinkMapper knowledgeLinkMapper,
            UnifiedTextPreprocessor textPreprocessor,
            @Autowired(required = false) ReactiveCacheClient reactiveCacheClient) {
        this.frameworkMapper = frameworkMapper;
        this.knowledgeLinkMapper = knowledgeLinkMapper;
        this.textPreprocessor = textPreprocessor != null
                ? textPreprocessor
                : UnifiedTextPreprocessor.getSharedInstance();
        this.reactiveCacheClient = reactiveCacheClient;
    }

    /** 保留 3 参构造兼容既有测试 */
    public KnowledgeService(
            FrameworkMapper frameworkMapper,
            KnowledgeLinkMapper knowledgeLinkMapper,
            UnifiedTextPreprocessor textPreprocessor) {
        this(frameworkMapper, knowledgeLinkMapper, textPreprocessor, null);
    }

    /**
     * 兼容历史双参构造
     */
    public KnowledgeService(FrameworkMapper frameworkMapper, KnowledgeLinkMapper knowledgeLinkMapper) {
        this(frameworkMapper, knowledgeLinkMapper, UnifiedTextPreprocessor.getSharedInstance(), null);
    }

    /**
     * 应用启动就绪后，在 boundedElastic 线程非阻塞刷新存量知识链接（如 V4 种子数据）的 search_vector，
     * 确保旧库由 V3 english 触发器生成的词向量自动对齐为 UnifiedTextPreprocessor + simple setweight 格式。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void refreshSearchVectorsOnReady() {
        reindexAllLinks()
                .subscribe(
                        count -> {
                            if (count > 0) {
                                log.info("知识链接 simple setweight 索引启动同步完成: {} 条", count);
                            }
                        },
                        err -> log.debug("知识链接启动索引同步跳过（空库或测试环境可忽略）: {}", err.getMessage())
                );
    }

    /**
     * 获取所有框架列表（按分类排序，低频变更静态目录通过 ReactiveCacheClient 缓存 10 分钟）
     */
    public Mono<List<Framework>> getFrameworks() {
        if (reactiveCacheClient != null) {
            return reactiveCacheClient.getOrLoad(
                    CACHE_KEY_FRAMEWORKS,
                    FRAMEWORK_LIST_TYPE,
                    FRAMEWORKS_CACHE_TTL,
                    () -> Mono.fromCallable(() ->
                            frameworkMapper.selectList(new LambdaQueryWrapper<Framework>().orderByAsc(Framework::getCategory))
                    ).subscribeOn(Schedulers.boundedElastic()));
        }
        return Mono.fromCallable(() ->
                frameworkMapper.selectList(new LambdaQueryWrapper<Framework>().orderByAsc(Framework::getCategory))
        ).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取指定框架下的所有知识链接（按热度分降序排列）
     */
    public Mono<List<KnowledgeLink>> getFrameworkLinks(String slug) {
        return Mono.fromCallable(() -> {
            Framework fw = frameworkMapper.selectOne(
                    new LambdaQueryWrapper<Framework>().eq(Framework::getSlug, slug));
            if (fw == null) {
                return Collections.<KnowledgeLink>emptyList();
            }
            return knowledgeLinkMapper.selectList(
                    new LambdaQueryWrapper<KnowledgeLink>()
                            .eq(KnowledgeLink::getFrameworkId, fw.getId())
                            .orderByDesc(KnowledgeLink::getPopularityScore));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 搜索全站知识链接（中文 + 代码标识符双轨分词 + simple setweight + pg_trgm 模糊兜底）
     */
    public Mono<List<LinkSearchResult>> searchLinks(String query) {
        return searchLinks(query, null);
    }

    /**
     * 按可选框架筛选搜索知识链接（中文 + 代码标识符双轨分词 + simple setweight + pg_trgm 模糊兜底）
     *
     * @param query         搜索关键词，如 "表单管理"、"useEffect"、"Jetpack Compose"
     * @param frameworkSlug 可选框架 slug，如 "react"、"spring-boot"
     * @return 搜索结果列表（最多 20 条）
     */
    public Mono<List<LinkSearchResult>> searchLinks(String query, String frameworkSlug) {
        if (query == null || query.isBlank()) {
            return Mono.just(Collections.emptyList());
        }
        return Mono.fromCallable(() -> {
            String trimmedQuery = query.trim();
            String frameworkIdStr = null;
            if (frameworkSlug != null && !frameworkSlug.isBlank()) {
                Framework fw = frameworkMapper.selectOne(
                        new LambdaQueryWrapper<Framework>().eq(Framework::getSlug, frameworkSlug.trim()));
                if (fw == null) {
                    return Collections.<LinkSearchResult>emptyList();
                }
                frameworkIdStr = fw.getId().toString();
            }

            UnifiedTextPreprocessor.TsQueryPair queryPair =
                    textPreprocessor.buildAnchorAndOrTsQueries(trimmedQuery);
            String orTsQuery = queryPair.isEmpty() ? null : queryPair.orTsQuery();
            String anchorTsQuery = queryPair.hasAnchor() ? queryPair.anchorTsQuery() : null;
            String likePattern = "%" + escapeLikeWildcards(trimmedQuery) + "%";

            List<KnowledgeLinkMapper.KnowledgeLinkSearchResult> results =
                    executeHybridLinkQuery(orTsQuery, anchorTsQuery, trimmedQuery, likePattern, frameworkIdStr);

            if (results == null || results.isEmpty()) {
                return Collections.<LinkSearchResult>emptyList();
            }

            List<UUID> fwUuids = results.stream()
                    .map(KnowledgeLinkMapper.KnowledgeLinkSearchResult::getFrameworkId)
                    .filter(Objects::nonNull)
                    .map(UUID::fromString)
                    .distinct()
                    .collect(Collectors.toList());

            Map<String, String> fwNameMap = new HashMap<>();
            if (!fwUuids.isEmpty()) {
                List<Framework> frameworks = frameworkMapper.selectList(
                        new LambdaQueryWrapper<Framework>().in(Framework::getId, fwUuids));
                if (frameworks != null) {
                    for (Framework fw : frameworks) {
                        if (fw != null && fw.getId() != null) {
                            fwNameMap.put(fw.getId().toString(), fw.getName());
                        }
                    }
                }
            }

            return results.stream().map(r -> {
                LinkSearchResult result = new LinkSearchResult();

                LinkSearchResult.LinkInfo link = new LinkSearchResult.LinkInfo();
                link.setId(UUID.fromString(r.getId()));
                link.setFrameworkId(UUID.fromString(r.getFrameworkId()));
                link.setTitle(r.getTitle());
                link.setUrl(r.getUrl());
                link.setAnchor(r.getAnchor());
                link.setDescription(r.getDescription());
                link.setTags(r.getTags());
                link.setPopularityScore(r.getPopularityScore());

                result.setLink(link);
                result.setFrameworkName(fwNameMap.getOrDefault(r.getFrameworkId(), "Unknown"));
                result.setRelevanceScore(r.getRelevanceScore());

                return result;
            }).collect(Collectors.toList());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 新增知识链接并同步写入 UnifiedTextPreprocessor setweight simple 搜索向量
     */
    public Mono<KnowledgeLink> createLink(KnowledgeLink link) {
        if (link == null) {
            return Mono.error(new IllegalArgumentException("知识链接不能为空"));
        }
        return Mono.fromCallable(() -> {
            if (link.getId() == null) {
                link.setId(UUID.randomUUID());
            }
            Instant now = Instant.now();
            if (link.getCreatedAt() == null) {
                link.setCreatedAt(now);
            }
            link.setUpdatedAt(now);
            if (link.getTags() == null) {
                link.setTags(new String[0]);
            }
            if (link.getPopularityScore() == null) {
                link.setPopularityScore(0);
            }
            UnifiedTextPreprocessor.WeightedIndexTokens weighted = buildLinkWeightedTokens(link);
            knowledgeLinkMapper.insertWithSearchVector(
                    link, weighted.weightATokens(), weighted.weightBTokens(), weighted.weightCTokens());
            return link;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 更新知识链接并同步刷新 UnifiedTextPreprocessor setweight simple 搜索向量
     */
    public Mono<KnowledgeLink> updateLink(KnowledgeLink link) {
        if (link == null || link.getId() == null) {
            return Mono.error(new IllegalArgumentException("知识链接及 ID 不能为空"));
        }
        return Mono.fromCallable(() -> {
            link.setUpdatedAt(Instant.now());
            if (link.getTags() == null) {
                link.setTags(new String[0]);
            }
            UnifiedTextPreprocessor.WeightedIndexTokens weighted = buildLinkWeightedTokens(link);
            knowledgeLinkMapper.updateWithSearchVector(
                    link, weighted.weightATokens(), weighted.weightBTokens(), weighted.weightCTokens());
            return link;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 重建全表知识链接的 simple setweight search_vector
     */
    public Mono<Integer> reindexAllLinks() {
        return Mono.fromCallable(() -> {
            List<KnowledgeLink> allLinks = knowledgeLinkMapper.selectList(null);
            if (allLinks == null || allLinks.isEmpty()) {
                return 0;
            }
            int updated = 0;
            for (KnowledgeLink link : allLinks) {
                if (link == null || link.getId() == null) {
                    continue;
                }
                UnifiedTextPreprocessor.WeightedIndexTokens weighted = buildLinkWeightedTokens(link);
                updated += knowledgeLinkMapper.updateSearchVectorById(
                        link.getId(),
                        weighted.weightATokens(),
                        weighted.weightBTokens(),
                        weighted.weightCTokens());
            }
            return updated;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private UnifiedTextPreprocessor.WeightedIndexTokens buildLinkWeightedTokens(KnowledgeLink link) {
        String titlePart = link.getTitle() != null ? link.getTitle() : "";
        String tagsPart = (link.getTags() != null && link.getTags().length > 0)
                ? String.join(" ", link.getTags())
                : "";
        String combinedTitleAndTags = (titlePart + " " + tagsPart).trim();
        return textPreprocessor.buildWeightedIndexTokens(combinedTitleAndTags, link.getDescription());
    }

    private List<KnowledgeLinkMapper.KnowledgeLinkSearchResult> executeHybridLinkQuery(
            String orTsQuery,
            String anchorTsQuery,
            String rawQuery,
            String likePattern,
            String frameworkIdStr) {
        try {
            return knowledgeLinkMapper.hybridSearchLinks(
                    orTsQuery, anchorTsQuery, rawQuery, likePattern, frameworkIdStr, DEFAULT_SEARCH_LIMIT);
        } catch (Exception e) {
            // 若目标测试库尚未执行 CREATE EXTENSION pg_trgm，则平滑降级到 simple FTS + ILIKE 通道
            log.warn("知识链接 pg_trgm 检索降级至 simple FTS + ILIKE: {}", e.getMessage());
            return knowledgeLinkMapper.ftsAndIlikeSearchLinks(
                    orTsQuery, anchorTsQuery, rawQuery, likePattern, frameworkIdStr, DEFAULT_SEARCH_LIMIT);
        }
    }

    private static String escapeLikeWildcards(String input) {
        return input
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
