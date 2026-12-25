package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.mapper.WikiIndexMapper;
import com.devknowledge.model.WikiIndex;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wiki 检索服务
 * 基于用户隔离的 Wiki 索引提供中英文双模关键词与 Jieba 分词相关性检索（含完整空值保护与引用溯源返回）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WikiRetrievalService {

    private static final int DEFAULT_TOP_K = 5;
    private static final int MAX_PAGE_CONTENT_CHARS = 2000;
    private static final int MAX_SNIPPET_CHARS = 240;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._+#-]{1,48}");

    private final WikiIndexMapper wikiIndexMapper;
    private final WikiFileService wikiFileService;
    private final JiebaSegmenter jiebaSegmenter;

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
     * 兼容既有签名：检索用户相关 Wiki 页面上下文文本
     */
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
     * 检索当前用户的相关 Wiki 页面，同时返回组装好的上下文文本与结构化引用来源列表。
     * 无关键词命中时返回空结果（不盲目回退无关页面，避免污染 Demo 生成上下文与引用列表）。
     */
    public Mono<WikiRetrievalOutcome> retrieveSources(UUID userId, String query, int topK) {
        if (userId == null || query == null || query.isBlank()) {
            return Mono.just(WikiRetrievalOutcome.empty());
        }
        int effectiveTopK = topK > 0 ? Math.min(topK, 15) : DEFAULT_TOP_K;

        return Mono.fromCallable(() -> {
            List<WikiIndex> allIndex = wikiIndexMapper.selectList(
                    new LambdaQueryWrapper<WikiIndex>()
                            .eq(WikiIndex::getUserId, userId));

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
                                    si -> si.index.getUpdatedAt() != null ? si.index.getUpdatedAt() : java.time.Instant.EPOCH,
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
                        return wikiFileService.readPage(userId, pagePath)
                                .onErrorResume(e -> {
                                    log.warn("读取 Wiki 页面失败: path={}, reason={}", pagePath, e.getMessage());
                                    return Mono.empty();
                                })
                                .defaultIfEmpty("")
                                .map(rawContent -> {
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
                                    // 归一化到 (0, 1] 区间供前端引用分展示
                                    double normalizedScore = Math.min(1.0, Math.round((si.score / Math.max(maxScore, 1.0)) * 100.0) / 100.0);

                                    WikiSourceItem item = new WikiSourceItem(
                                            title,
                                            pagePath,
                                            idx.getCategory(),
                                            snippet,
                                            normalizedScore
                                    );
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

    /**
     * 提取中英文混合查询关键词：
     * 1. 使用 JiebaSegmenter 对中文长句切词；
     * 2. 提取英文技术标识符（含连字符如 virtual-dom / spring-boot 及其去连字符形式）；
     * 3. 过滤停用词与过短噪声词。
     */
    List<String> extractSearchKeywords(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<String> keywords = new LinkedHashSet<>();

        // 1. Jieba 中文+英文切词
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

        // 2. 补充提取英文/数字技术词（如 spring-boot, react19, c++）及去连字符变体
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

        // 3. 若未提取出任何词项（如特殊短中文词），按标点空白兜底拆分并追加中文双字滑窗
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
        if (rawToken == null) {
            return;
        }
        String token = rawToken.trim().toLowerCase(Locale.ROOT);
        if (token.length() < 2 || STOP_WORDS.contains(token)) {
            return;
        }
        target.add(token);
    }

    /**
     * 计算索引条目与查询的相关性得分（仅在实际命中标题/路径/标签/摘要时给分）
     */
    private double calculateRelevanceScore(WikiIndex idx, List<String> keywords, String queryLower) {
        double score = 0.0;
        String title = idx.getTitle() != null ? idx.getTitle().trim().toLowerCase(Locale.ROOT) : "";
        String summary = idx.getSummary() != null ? idx.getSummary().trim().toLowerCase(Locale.ROOT) : "";
        String pagePath = idx.getPagePath() != null ? idx.getPagePath().trim().toLowerCase(Locale.ROOT) : "";
        String titleCompact = title.replace("-", "");
        String[] tags = idx.getTags();

        // 1. 标题与整句查询包含关系（必须非空且长度 >= 2，避免空串误命中所有文档）
        if (title.length() >= 2 && queryLower.length() >= 2) {
            if (title.contains(queryLower) || queryLower.contains(title)) {
                score += 10.0;
            } else if (titleCompact.length() >= 2
                    && (titleCompact.contains(queryLower.replace("-", "")) || queryLower.replace("-", "").contains(titleCompact))) {
                score += 8.0;
            }
        }

        // 2. 标题与路径关键词命中
        for (String keyword : keywords) {
            if (!title.isEmpty() && (title.contains(keyword) || titleCompact.contains(keyword))) {
                score += 3.5;
            } else if (!pagePath.isEmpty() && pagePath.contains(keyword)) {
                score += 2.0;
            }
        }

        // 3. 摘要关键词命中
        if (!summary.isEmpty()) {
            for (String keyword : keywords) {
                if (summary.contains(keyword)) {
                    score += 1.5;
                }
            }
        }

        // 4. 标签关键词命中（含数组元素空保护）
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

        // 仅在已有相关性命中时给实体页微弱优先加权，防止 0 命中页面混入
        if (score > 0 && "entity".equalsIgnoreCase(idx.getCategory())) {
            score += 0.5;
        }

        return score;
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
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "...";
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
