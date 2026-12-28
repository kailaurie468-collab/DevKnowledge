package com.devknowledge.service.search;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.mapper.KbChunkMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 自建 Docker PG 扩展真 BM25 词法检索实现（仅在 {@code @Profile("docker-bm25")} 下激活）
 * <p>
 * 支持通过 {@code app.search.docker-bm25.engine} 切换两种开源 PostgreSQL BM25 C/Rust 扩展：
 * <ul>
 *     <li>{@code pg_textsearch}（默认，PG17+）：调用 {@code (c.content <@> query) ASC} 负分排序算子；</li>
 *     <li>{@code vchord_bm25} / {@code vectorchord}（PG16 VectorChord-BM25）：调用 {@code (c.bm25 <&> to_bm25query(...)) ASC} 负分排序算子。</li>
 * </ul>
 * 若目标数据库尚未安装对应扩展且 {@code fallbackNative=true}，可优雅回退 PG16 原生双通道词法检索。
 */
@Repository
@Profile("docker-bm25")
public class DockerBm25LexicalSearchRepository implements LexicalSearchRepository {

    private static final Logger log = LoggerFactory.getLogger(DockerBm25LexicalSearchRepository.class);
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");

    public static final String ENGINE_PG_TEXTSEARCH = "pg_textsearch";
    public static final String ENGINE_VCHORD_BM25 = "vchord_bm25";

    private final KbChunkMapper chunkMapper;
    private final UnifiedTextPreprocessor preprocessor;
    private final String engine;
    private final String indexName;
    private final boolean fallbackNative;
    private final PgNativeLexicalSearchRepository nativeFallback;

    @Autowired
    public DockerBm25LexicalSearchRepository(
            KbChunkMapper chunkMapper,
            @Autowired(required = false) UnifiedTextPreprocessor preprocessor,
            @Value("${app.search.docker-bm25.engine:pg_textsearch}") String engine,
            @Value("${app.search.docker-bm25.index-name:idx_kb_chunks_bm25}") String indexName,
            @Value("${app.search.docker-bm25.fallback-native:true}") boolean fallbackNative) {
        this.chunkMapper = Objects.requireNonNull(chunkMapper, "chunkMapper 不能为空");
        this.preprocessor = preprocessor != null ? preprocessor : UnifiedTextPreprocessor.getSharedInstance();
        this.engine = normalizeEngine(engine);
        String cleanIdx = (indexName != null && SAFE_IDENTIFIER.matcher(indexName.trim()).matches())
                ? indexName.trim()
                : "idx_kb_chunks_bm25";
        this.indexName = cleanIdx;
        this.fallbackNative = fallbackNative;
        this.nativeFallback = new PgNativeLexicalSearchRepository(this.chunkMapper, this.preprocessor);
    }

    private static String normalizeEngine(String raw) {
        if (raw == null || raw.isBlank()) {
            return ENGINE_PG_TEXTSEARCH;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("vchord") || lower.contains("vectorchord")) {
            return ENGINE_VCHORD_BM25;
        }
        return ENGINE_PG_TEXTSEARCH;
    }

    @Override
    public String engineName() {
        return engine;
    }

    public String getIndexName() {
        return indexName;
    }

    @Override
    public List<KbChunkSearchResult> search(UUID kbId, String rawQuery, int laneLimit, int topK) {
        if (kbId == null || rawQuery == null || rawQuery.isBlank() || topK <= 0) {
            return List.of();
        }
        String segmented = preprocessor.segment(rawQuery);
        if (segmented.isBlank()) {
            return List.of();
        }

        try {
            List<KbChunkSearchResult> rows;
            if (ENGINE_VCHORD_BM25.equals(engine)) {
                rows = chunkMapper.searchByVectorChordBm25(kbId, indexName, segmented, topK);
            } else {
                rows = chunkMapper.searchByPgTextsearchBm25(kbId, segmented, topK);
            }
            return PgNativeLexicalSearchRepository.tagBm25ChannelScores(rows);
        } catch (RuntimeException ex) {
            if (!fallbackNative) {
                throw ex;
            }
            log.warn("docker-bm25 扩展检索 [{}] 不可用，自动降级 PG 原生双通道检索: {}",
                    engine, ex.getMessage());
            return nativeFallback.search(kbId, rawQuery, laneLimit, topK);
        }
    }
}
