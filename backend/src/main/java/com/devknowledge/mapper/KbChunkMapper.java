package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.model.KbChunk;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.UpdateProvider;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Mapper
public interface KbChunkMapper extends BaseMapper<KbChunk> {

    /**
     * pgvector 0.8+ HNSW 迭代扫描（必须在同一连接只读事务内紧邻向量检索前执行 SET LOCAL）
     */
    @Update("SET LOCAL hnsw.iterative_scan = 'relaxed_order'")
    void enableHnswIterativeScan();

    @Update("SET LOCAL hnsw.max_scan_tuples = 20000")
    void setHnswMaxScanTuples();

    /**
     * 子块级 pgvector 余弦相似度检索（返回真实 vectorScore 与可选父块外键 sectionId / headingPath）
     */
    @Select("""
            SELECT c.id,
                   c.doc_id AS docId,
                   d.filename,
                   c.chunk_index AS chunkIndex,
                   c.section_id AS sectionId,
                   c.heading_path AS headingPath,
                   c.content,
                   1 - (c.embedding <=> #{vector}::vector) AS vectorScore,
                   1 - (c.embedding <=> #{vector}::vector) AS score
            FROM kb_chunks c
            JOIN kb_documents d ON c.doc_id = d.id
            WHERE c.kb_id = #{kbId}
              AND c.embedding IS NOT NULL
              AND d.status = 'ready'
            ORDER BY c.embedding <=> #{vector}::vector
            LIMIT #{topK}
            """)
    List<KbChunkSearchResult> searchByVector(
            @Param("kbId") UUID kbId,
            @Param("vector") String vectorLiteral,
            @Param("topK") int topK);

    @Update("UPDATE kb_chunks SET embedding = #{vector}::vector WHERE id = #{id}")
    void updateVectorById(@Param("id") UUID id, @Param("vector") String vectorLiteral);

    /**
     * 单通道词法检索（PG16 setweight A/B/C + ts_rank_cd 长度归一化）
     */
    @Select("""
            SELECT c.id,
                   c.doc_id AS docId,
                   d.filename,
                   c.chunk_index AS chunkIndex,
                   c.section_id AS sectionId,
                   c.heading_path AS headingPath,
                   c.content,
                   ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{tsQuery}), 33) AS bm25Score,
                   ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{tsQuery}), 33) AS score
            FROM kb_chunks c
            JOIN kb_documents d ON c.doc_id = d.id
            WHERE c.kb_id = #{kbId}
              AND d.status = 'ready'
              AND c.tsv @@ to_tsquery('simple', #{tsQuery})
            ORDER BY bm25Score DESC
            LIMIT #{topK}
            """)
    List<KbChunkSearchResult> searchByBm25(
            @Param("kbId") UUID kbId,
            @Param("tsQuery") String tsQuery,
            @Param("topK") int topK);

    /**
     * PG16 原生双通道核心词布尔锚定 UNION ALL 词法检索（外层 LIMIT 前 anchor_bm25(25) + general_bm25(25)）
     */
    @Select("""
            WITH anchor_bm25 AS (
                SELECT c.id,
                       c.doc_id AS docId,
                       d.filename,
                       c.chunk_index AS chunkIndex,
                       c.section_id AS sectionId,
                       c.heading_path AS headingPath,
                       c.content,
                       (ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{anchorTsQuery}), 33) * 2.0
                        + ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{orTsQuery}), 33)) AS score,
                       1 AS lane
                FROM kb_chunks c
                JOIN kb_documents d ON c.doc_id = d.id
                WHERE c.kb_id = #{kbId}
                  AND d.status = 'ready'
                  AND #{anchorTsQuery}::text IS NOT NULL
                  AND c.tsv @@ to_tsquery('simple', #{anchorTsQuery})
                ORDER BY score DESC
                LIMIT #{laneLimit}
            ),
            general_bm25 AS (
                SELECT c.id,
                       c.doc_id AS docId,
                       d.filename,
                       c.chunk_index AS chunkIndex,
                       c.section_id AS sectionId,
                       c.heading_path AS headingPath,
                       c.content,
                       ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{orTsQuery}), 33) AS score,
                       2 AS lane
                FROM kb_chunks c
                JOIN kb_documents d ON c.doc_id = d.id
                WHERE c.kb_id = #{kbId}
                  AND d.status = 'ready'
                  AND #{orTsQuery}::text IS NOT NULL
                  AND c.tsv @@ to_tsquery('simple', #{orTsQuery})
                  AND NOT EXISTS (SELECT 1 FROM anchor_bm25 a WHERE a.id = c.id)
                ORDER BY score DESC
                LIMIT #{laneLimit}
            )
            SELECT id, docId, filename, chunkIndex, sectionId, headingPath, content, score AS bm25Score, score
            FROM (
                SELECT * FROM anchor_bm25
                UNION ALL
                SELECT * FROM general_bm25
            ) u
            ORDER BY lane ASC, score DESC
            LIMIT #{topK}
            """)
    List<KbChunkSearchResult> searchByAnchoredBm25(
            @Param("kbId") UUID kbId,
            @Param("anchorTsQuery") String anchorTsQuery,
            @Param("orTsQuery") String orTsQuery,
            @Param("laneLimit") int laneLimit,
            @Param("topK") int topK);

    /**
     * docker-bm25 Profile 专用：PG17+ pg_textsearch 扩展真 BM25 索引检索（{@code <@>} 返回负 BM25 分，按 ASC 升序取最优）
     */
    @Select("""
            SELECT c.id,
                   c.doc_id AS docId,
                   d.filename,
                   c.chunk_index AS chunkIndex,
                   c.section_id AS sectionId,
                   c.heading_path AS headingPath,
                   c.content,
                   -(c.content <@> #{queryText}) AS bm25Score,
                   -(c.content <@> #{queryText}) AS score
            FROM kb_chunks c
            JOIN kb_documents d ON c.doc_id = d.id
            WHERE c.kb_id = #{kbId}
              AND d.status = 'ready'
            ORDER BY (c.content <@> #{queryText}) ASC
            LIMIT #{topK}
            """)
    List<KbChunkSearchResult> searchByPgTextsearchBm25(
            @Param("kbId") UUID kbId,
            @Param("queryText") String queryText,
            @Param("topK") int topK);

    /**
     * docker-bm25 Profile 专用：PG16 VectorChord-BM25 扩展真 BM25 索引检索（{@code <&>} 返回负 BM25 分，按 ASC 升序取最优）
     */
    @Select("""
            SELECT c.id,
                   c.doc_id AS docId,
                   d.filename,
                   c.chunk_index AS chunkIndex,
                   c.section_id AS sectionId,
                   c.heading_path AS headingPath,
                   c.content,
                   -(c.bm25 <&> to_bm25query(#{indexName}, #{segmentedQuery}::bm25vector)) AS bm25Score,
                   -(c.bm25 <&> to_bm25query(#{indexName}, #{segmentedQuery}::bm25vector)) AS score
            FROM kb_chunks c
            JOIN kb_documents d ON c.doc_id = d.id
            WHERE c.kb_id = #{kbId}
              AND d.status = 'ready'
            ORDER BY (c.bm25 <&> to_bm25query(#{indexName}, #{segmentedQuery}::bm25vector)) ASC
            LIMIT #{topK}
            """)
    List<KbChunkSearchResult> searchByVectorChordBm25(
            @Param("kbId") UUID kbId,
            @Param("indexName") String indexName,
            @Param("segmentedQuery") String segmentedQuery,
            @Param("topK") int topK);

    /**
     * 点查知识库词项文档频率表 kb_term_df，筛选当前查询中的低 DF 高区分度稀有锚定词
     */
    @SelectProvider(type = SelectLowDfTermsProvider.class, method = "provide")
    List<TermDfRow> selectLowDfTerms(
            @Param("kbId") UUID kbId,
            @Param("terms") List<String> terms,
            @Param("maxDf") int maxDf,
            @Param("limit") int limit);

    /**
     * 重建单个 chunk 的普通 tsv（保留向后兼容签名）
     */
    @Update("UPDATE kb_chunks SET tsv = to_tsvector('simple', COALESCE(#{tsv}, '')) WHERE id = #{id}")
    void updateTsvById(@Param("id") UUID id, @Param("tsv") String tsv);

    /**
     * 按 PG 原生 setweight 三级权重（A=标题与代码符号，B=领域技术词，C=正文词）重建单个 chunk 的 tsv
     */
    @Update("""
            UPDATE kb_chunks
            SET tsv = setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                   || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                   || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C')
            WHERE id = #{id}
            """)
    void updateWeightedTsvById(
            @Param("id") UUID id,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC);

    /**
     * 按 PostgreSQL UPDATE ... FROM (VALUES ...) 单 SQL 批量更新 chunk 的 setweight A/B/C tsv，
     * 消除 reindexBm25 事务内逐行循环 UPDATE 往返。
     */
    @UpdateProvider(type = UpdateWeightedTsvBatchProvider.class, method = "provide")
    int updateWeightedTsvBatch(@Param("rows") List<WeightedTsvUpdate> rows);

    /**
     * 批量插入 chunk（保留原有签名兼容）
     */
    @InsertProvider(type = InsertBatchProvider.class, method = "provide")
    void insertBatchWithTsv(@Param("chunks") List<KbChunk> chunks);

    /**
     * 批量插入携带 PG setweight A/B/C 三级分词权重及可选父章节层级元数据的 chunk
     */
    @InsertProvider(type = InsertWeightedBatchProvider.class, method = "provide")
    void insertBatchWithWeightedTsv(@Param("rows") List<WeightedChunkInsert> rows);

    record TermDfRow(String term, Integer df) {}

    record WeightedTsvUpdate(
            UUID id,
            String weightATokens,
            String weightBTokens,
            String weightCTokens
    ) {}

    /**
     * 带 A/B/C 三级分词权重与 V26 层级字段的批量写入行对象（同时保留 10 参构造向后兼容）
     */
    record WeightedChunkInsert(
            UUID id,
            UUID kbId,
            UUID docId,
            UUID sectionId,
            Integer chunkIndex,
            String headingPath,
            Integer tokenCount,
            String metadataJson,
            String content,
            String embedding,
            Instant createdAt,
            String weightATokens,
            String weightBTokens,
            String weightCTokens
    ) {
        public WeightedChunkInsert(
                UUID id,
                UUID kbId,
                UUID docId,
                Integer chunkIndex,
                String content,
                String embedding,
                Instant createdAt,
                String weightATokens,
                String weightBTokens,
                String weightCTokens) {
            this(id, kbId, docId, null, chunkIndex, null, null, "{}",
                    content, embedding, createdAt, weightATokens, weightBTokens, weightCTokens);
        }
    }

    class SelectLowDfTermsProvider {
        public static String provide(@Param("kbId") UUID kbId,
                                     @Param("terms") List<String> terms,
                                     @Param("maxDf") int maxDf,
                                     @Param("limit") int limit) {
            if (kbId == null || terms == null || terms.isEmpty()) {
                return "SELECT '' AS term, 0 AS df WHERE FALSE";
            }
            String inClause = IntStream.range(0, terms.size())
                    .mapToObj(i -> "#{terms[" + i + "]}")
                    .collect(Collectors.joining(", "));
            return "SELECT term, df FROM kb_term_df "
                    + "WHERE kb_id = #{kbId}::uuid AND df > 0 AND df <= #{maxDf} "
                    + "AND term IN (" + inClause + ") "
                    + "ORDER BY df ASC, length(term) DESC "
                    + "LIMIT #{limit}";
        }
    }

    class InsertBatchProvider {
        public static String provide(@Param("chunks") List<KbChunk> chunks) {
            if (chunks == null || chunks.isEmpty()) {
                return "SELECT 1 WHERE FALSE";
            }
            String values = IntStream.range(0, chunks.size())
                    .mapToObj(i -> String.format(
                            "(#{chunks[%d].id}::uuid, #{chunks[%d].kbId}::uuid, #{chunks[%d].docId}::uuid, " +
                            "#{chunks[%d].chunkIndex}, #{chunks[%d].content}, #{chunks[%d].embedding}::vector, " +
                            "#{chunks[%d].createdAt}, to_tsvector('simple', COALESCE(#{chunks[%d].tsv}, '')))",
                            i, i, i, i, i, i, i, i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO kb_chunks (id, kb_id, doc_id, chunk_index, content, embedding, created_at, tsv) "
                    + "VALUES " + values;
        }
    }

    class InsertWeightedBatchProvider {
        public static String provide(@Param("rows") List<WeightedChunkInsert> rows) {
            if (rows == null || rows.isEmpty()) {
                return "SELECT 1 WHERE FALSE";
            }
            String values = IntStream.range(0, rows.size())
                    .mapToObj(i -> String.format(
                            "(#{rows[%d].id}::uuid, #{rows[%d].kbId}::uuid, #{rows[%d].docId}::uuid, " +
                            "#{rows[%d].sectionId}::uuid, #{rows[%d].chunkIndex}, #{rows[%d].headingPath}, " +
                            "#{rows[%d].tokenCount}, COALESCE(#{rows[%d].metadataJson}, '{}')::jsonb, " +
                            "#{rows[%d].content}, #{rows[%d].embedding}::vector, #{rows[%d].createdAt}, " +
                            "setweight(to_tsvector('simple', COALESCE(#{rows[%d].weightATokens}, '')), 'A') || " +
                            "setweight(to_tsvector('simple', COALESCE(#{rows[%d].weightBTokens}, '')), 'B') || " +
                            "setweight(to_tsvector('simple', COALESCE(#{rows[%d].weightCTokens}, '')), 'C'))",
                            i, i, i, i, i, i, i, i, i, i, i, i, i, i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO kb_chunks ("
                    + "id, kb_id, doc_id, section_id, chunk_index, heading_path, token_count, metadata, "
                    + "content, embedding, created_at, tsv) VALUES " + values;
        }
    }

    class UpdateWeightedTsvBatchProvider {
        public static String provide(@Param("rows") List<WeightedTsvUpdate> rows) {
            if (rows == null || rows.isEmpty()) {
                return "UPDATE kb_chunks SET tsv = tsv WHERE FALSE";
            }
            String values = IntStream.range(0, rows.size())
                    .mapToObj(i -> String.format(
                            "(#{rows[%d].id}::uuid, #{rows[%d].weightATokens}::text, " +
                            "#{rows[%d].weightBTokens}::text, #{rows[%d].weightCTokens}::text)",
                            i, i, i, i))
                    .collect(Collectors.joining(", "));
            return "UPDATE kb_chunks AS c SET tsv = "
                    + "setweight(to_tsvector('simple', COALESCE(v.weight_a, '')), 'A') || "
                    + "setweight(to_tsvector('simple', COALESCE(v.weight_b, '')), 'B') || "
                    + "setweight(to_tsvector('simple', COALESCE(v.weight_c, '')), 'C') "
                    + "FROM (VALUES " + values + ") AS v(id, weight_a, weight_b, weight_c) "
                    + "WHERE c.id = v.id";
        }
    }
}
