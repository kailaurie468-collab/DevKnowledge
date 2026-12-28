package com.devknowledge.service.search;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.mapper.KbChunkMapper;
import com.devknowledge.mapper.KbTermDfMapper;
import com.devknowledge.model.KbTermDf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

import java.util.*;

/**
 * 默认激活的 PostgreSQL 16 原生双通道词法检索实现（{@code @Profile("!docker-bm25")}）
 * <p>
 * 核心机制：
 * <ol>
 *     <li>通过单例 {@link UnifiedTextPreprocessor} 执行中英+代码双轨分词，构建静态锚定词与全词 OR {@code tsquery}；</li>
 *     <li>对查询词项执行单次 {@code kb_term_df} 批量点查（优先经 {@link KbTermDfMapper}，兼容 {@link KbChunkMapper}），
 *         将知识库内真实低文档频率（{@code 0 < df <= maxAnchorDf}）的稀有专词动态升格进锚定子句 {@code anchorTsQuery}；</li>
 *     <li>在外层 {@code LIMIT} 截断前走 {@code anchor_bm25(25) UNION ALL general_bm25(25)}，
 *         确保命中罕见 API / 私有类名 / 低频术语的子块绝不被高频泛词水文挤出候选池。</li>
 * </ol>
 */
@Repository
@Profile("!docker-bm25")
public class PgNativeLexicalSearchRepository implements LexicalSearchRepository {

    private static final Logger log = LoggerFactory.getLogger(PgNativeLexicalSearchRepository.class);
    public static final int DEFAULT_MAX_ANCHOR_DF = 3;
    private static final int MAX_PROMOTED_DF_ANCHORS = 4;

    private final KbChunkMapper chunkMapper;
    private final KbTermDfMapper termDfMapper;
    private final UnifiedTextPreprocessor preprocessor;
    private final int maxAnchorDf;

    @Autowired
    public PgNativeLexicalSearchRepository(
            KbChunkMapper chunkMapper,
            @Autowired(required = false) KbTermDfMapper termDfMapper,
            @Autowired(required = false) UnifiedTextPreprocessor preprocessor,
            @Value("${app.search.pg-native.max-anchor-df:3}") int maxAnchorDf) {
        this.chunkMapper = Objects.requireNonNull(chunkMapper, "chunkMapper 不能为空");
        this.termDfMapper = termDfMapper;
        this.preprocessor = preprocessor != null ? preprocessor : UnifiedTextPreprocessor.getSharedInstance();
        this.maxAnchorDf = maxAnchorDf > 0 ? maxAnchorDf : DEFAULT_MAX_ANCHOR_DF;
    }

    public PgNativeLexicalSearchRepository(KbChunkMapper chunkMapper,
                                           UnifiedTextPreprocessor preprocessor,
                                           int maxAnchorDf) {
        this(chunkMapper, null, preprocessor, maxAnchorDf);
    }

    public PgNativeLexicalSearchRepository(KbChunkMapper chunkMapper, UnifiedTextPreprocessor preprocessor) {
        this(chunkMapper, null, preprocessor, DEFAULT_MAX_ANCHOR_DF);
    }

    @Override
    public String engineName() {
        return "pg-native";
    }

    @Override
    public List<KbChunkSearchResult> search(UUID kbId, String rawQuery, int laneLimit, int topK) {
        if (kbId == null || rawQuery == null || rawQuery.isBlank() || topK <= 0) {
            return List.of();
        }
        UnifiedTextPreprocessor.TsQueryPair pair = preprocessor.buildAnchorAndOrTsQueries(rawQuery);
        if (pair.isEmpty() || pair.orTsQuery() == null || pair.orTsQuery().isBlank()) {
            return List.of();
        }

        int effectiveLaneLimit = laneLimit > 0 ? laneLimit : DEFAULT_LANE_LIMIT;
        String effectiveAnchorTsQuery = enrichAnchorTsQueryWithTermDf(kbId, pair);

        List<KbChunkSearchResult> rows;
        if (effectiveAnchorTsQuery != null
                && !effectiveAnchorTsQuery.isBlank()
                && !effectiveAnchorTsQuery.equals(pair.orTsQuery())) {
            rows = chunkMapper.searchByAnchoredBm25(
                    kbId, effectiveAnchorTsQuery, pair.orTsQuery(), effectiveLaneLimit, topK);
        } else {
            rows = chunkMapper.searchByBm25(kbId, pair.orTsQuery(), topK);
        }

        return tagBm25ChannelScores(rows);
    }

    /**
     * 点查 {@code kb_term_df} 补齐静态词典未覆盖的低 DF 稀有词到 {@code anchorTsQuery}。
     */
    String enrichAnchorTsQueryWithTermDf(UUID kbId, UnifiedTextPreprocessor.TsQueryPair pair) {
        String baseAnchor = pair.anchorTsQuery() != null ? pair.anchorTsQuery().trim() : "";
        List<String> queryTokens = pair.tokens();
        if (queryTokens == null || queryTokens.isEmpty()) {
            return baseAnchor;
        }

        Set<String> existingAnchors = new HashSet<>(
                pair.anchorTokens() != null ? pair.anchorTokens() : List.of());

        List<String> candidateTerms = queryTokens.stream()
                .filter(Objects::nonNull)
                .filter(t -> !existingAnchors.contains(t))
                .filter(t -> t.codePointCount(0, t.length()) >= 2 || preprocessor.isTechnicalTerm(t))
                .limit(16)
                .toList();

        if (candidateTerms.isEmpty()) {
            return baseAnchor;
        }

        List<String> promotedTerms = lookupLowDfTerms(kbId, candidateTerms);
        if (promotedTerms.isEmpty()) {
            return baseAnchor;
        }

        List<String> promotedClauses = new ArrayList<>();
        if (!baseAnchor.isEmpty()) {
            promotedClauses.add(baseAnchor);
        }
        for (String term : promotedTerms) {
            promotedClauses.add(UnifiedTextPreprocessor.quoteLexeme(term));
        }
        return String.join(" | ", promotedClauses);
    }

    private List<String> lookupLowDfTerms(UUID kbId, List<String> candidateTerms) {
        try {
            if (termDfMapper != null) {
                List<KbTermDf> entries = termDfMapper.findByKbIdAndTerms(kbId, candidateTerms);
                if (entries != null && !entries.isEmpty()) {
                    return entries.stream()
                            .filter(e -> e != null && e.getTerm() != null && !e.getTerm().isBlank()
                                    && e.getDf() != null && e.getDf() > 0 && e.getDf() <= maxAnchorDf)
                            .sorted(Comparator
                                    .comparingInt(KbTermDf::getDf)
                                    .thenComparing((KbTermDf e) -> e.getTerm().length(), Comparator.reverseOrder()))
                            .limit(MAX_PROMOTED_DF_ANCHORS)
                            .map(e -> e.getTerm().trim())
                            .toList();
                }
            }
            List<KbChunkMapper.TermDfRow> rows =
                    chunkMapper.selectLowDfTerms(kbId, candidateTerms, maxAnchorDf, MAX_PROMOTED_DF_ANCHORS);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            return rows.stream()
                    .filter(r -> r != null && r.term() != null && !r.term().isBlank()
                            && r.df() != null && r.df() > 0 && r.df() <= maxAnchorDf)
                    .map(r -> r.term().trim())
                    .toList();
        } catch (Exception e) {
            log.debug("kb_term_df 点查跳过（回退静态锚定规则）: {}", e.getMessage());
            return List.of();
        }
    }

    static List<KbChunkSearchResult> tagBm25ChannelScores(List<KbChunkSearchResult> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<KbChunkSearchResult> tagged = new ArrayList<>(rows.size());
        for (KbChunkSearchResult row : rows) {
            if (row == null) continue;
            if (row.getBm25Score() == null) {
                row.setBm25Score(row.getScore());
            }
            if (row.getScoreChannel() == null || row.getScoreChannel().isBlank()) {
                row.setScoreChannel("BM25");
            }
            tagged.add(row);
        }
        return tagged;
    }
}
