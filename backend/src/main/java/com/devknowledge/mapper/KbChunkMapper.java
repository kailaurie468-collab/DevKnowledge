package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.model.KbChunk;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Mapper
public interface KbChunkMapper extends BaseMapper<KbChunk> {

    @Select("SELECT c.id, c.doc_id as docId, d.filename, c.chunk_index as chunkIndex, c.content, " +
            "1 - (c.embedding <=> #{vector}::vector) as score " +
            "FROM kb_chunks c " +
            "JOIN kb_documents d ON c.doc_id = d.id " +
            "WHERE c.kb_id = #{kbId} AND c.embedding IS NOT NULL AND d.status = 'ready' " +
            "ORDER BY c.embedding <=> #{vector}::vector " +
            "LIMIT #{topK}")
    List<KbChunkSearchResult> searchByVector(
            @Param("kbId") UUID kbId,
            @Param("vector") String vectorLiteral,
            @Param("topK") int topK);

    @Update("UPDATE kb_chunks SET embedding = #{vector}::vector WHERE id = #{id}")
    void updateVectorById(@Param("id") UUID id, @Param("vector") String vectorLiteral);

    /**
     * 单通道词法检索（保留原有签名兼容）
     * <p>
     * 配合 {@code setweight} A/B/C 三级权重（权重数组 {D=0.1, C=0.2, B=0.5, A=1.0}）与
     * {@code ts_rank_cd(..., 33)} 长度归一化排序，严格过滤 {@code d.status = 'ready'}。
     */
    @Select("SELECT c.id, c.doc_id as docId, d.filename, c.chunk_index as chunkIndex, c.content, " +
            "ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{tsQuery}), 33) as score " +
            "FROM kb_chunks c " +
            "JOIN kb_documents d ON c.doc_id = d.id " +
            "WHERE c.kb_id = #{kbId} AND d.status = 'ready' AND c.tsv @@ to_tsquery('simple', #{tsQuery}) " +
            "ORDER BY score DESC " +
            "LIMIT #{topK}")
    List<KbChunkSearchResult> searchByBm25(
            @Param("kbId") UUID kbId,
            @Param("tsQuery") String tsQuery,
            @Param("topK") int topK);

    /**
     * PG 原生双通道核心词布尔锚定 UNION 词法检索
     * <p>
     * 在外层 LIMIT 截断前分设两条 GIN 索引通道：
     * 1. {@code anchor_bm25}（lane=1）：强制匹配高区分度代码标识符/核心技术专词 {@code anchorTsQuery}，
     *    100% 防止罕见类名/函数名切片被高频泛词综述水文挤出候选池；
     * 2. {@code general_bm25}（lane=2）：对未进入锚定通道的切片按全词 OR {@code orTsQuery} 补足泛化召回；
     * 两条通道均使用 {@code setweight} 权重向量 {@code '{0.1, 0.2, 0.5, 1.0}'} + {@code ts_rank_cd(..., 33)} 归一化，
     * 且严格遵守 {@code d.status = 'ready'} 过滤护栏。
     */
    @Select("""
            WITH anchor_bm25 AS (
                SELECT c.id,
                       c.doc_id AS docId,
                       d.filename,
                       c.chunk_index AS chunkIndex,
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
            SELECT id, docId, filename, chunkIndex, content, score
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
     * 批量插入 chunk（保留原有签名兼容）
     */
    @InsertProvider(type = InsertBatchProvider.class, method = "provide")
    void insertBatchWithTsv(@Param("chunks") List<KbChunk> chunks);

    /**
     * 批量插入携带 PG setweight A/B/C 三级分词权重的 chunk
     */
    @InsertProvider(type = InsertWeightedBatchProvider.class, method = "provide")
    void insertBatchWithWeightedTsv(@Param("rows") List<WeightedChunkInsert> rows);

    /**
     * 带 A/B/C 三级分词权重的批量写入行对象
     */
    record WeightedChunkInsert(
            UUID id,
            UUID kbId,
            UUID docId,
            Integer chunkIndex,
            String content,
            String embedding,
            Instant createdAt,
            String weightATokens,
            String weightBTokens,
            String weightCTokens
    ) {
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
                            "#{rows[%d].chunkIndex}, #{rows[%d].content}, #{rows[%d].embedding}::vector, " +
                            "#{rows[%d].createdAt}, " +
                            "setweight(to_tsvector('simple', COALESCE(#{rows[%d].weightATokens}, '')), 'A') || " +
                            "setweight(to_tsvector('simple', COALESCE(#{rows[%d].weightBTokens}, '')), 'B') || " +
                            "setweight(to_tsvector('simple', COALESCE(#{rows[%d].weightCTokens}, '')), 'C'))",
                            i, i, i, i, i, i, i, i, i, i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO kb_chunks (id, kb_id, doc_id, chunk_index, content, embedding, created_at, tsv) "
                    + "VALUES " + values;
        }
    }
}
