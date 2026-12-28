package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.KbTermDf;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 知识库词项 DF 统计 Mapper（kb_term_df）
 */
@Mapper
public interface KbTermDfMapper extends BaseMapper<KbTermDf> {

    /**
     * 按主键索引批量点查指定词项集合在目标知识库中的文档频率 DF。
     */
    @SelectProvider(type = TermDfSqlProvider.class, method = "findByKbIdAndTerms")
    List<KbTermDf> findByKbIdAndTerms(@Param("kbId") UUID kbId, @Param("terms") List<String> terms);

    /**
     * 批量 UPSERT 词项 DF 值。
     */
    @InsertProvider(type = TermDfSqlProvider.class, method = "upsertBatch")
    void upsertBatch(@Param("entries") List<KbTermDf> entries);

    /**
     * 批量自增词项 DF（单文档新增切片时可用）。
     */
    @InsertProvider(type = TermDfSqlProvider.class, method = "incrementDfBatch")
    void incrementDfBatch(@Param("kbId") UUID kbId, @Param("terms") List<String> terms);

    /**
     * 基于 kb_chunks.tsv 在 PostgreSQL 内直接聚合回填整库 kb_term_df（调用前请先执行 deleteByKbId）。
     */
    @Insert("""
            INSERT INTO kb_term_df (kb_id, term, df)
            SELECT #{kbId}::uuid, lexeme, COUNT(*)::int
            FROM (
                SELECT unnest(tsvector_to_array(c.tsv)) AS lexeme
                FROM kb_chunks c
                JOIN kb_documents d ON c.doc_id = d.id
                WHERE c.kb_id = #{kbId}::uuid
                  AND d.status = 'ready'
                  AND c.tsv IS NOT NULL
            ) t
            GROUP BY lexeme
            ON CONFLICT (kb_id, term) DO UPDATE SET df = EXCLUDED.df
            """)
    int insertFromChunks(@Param("kbId") UUID kbId);

    /**
     * 查询指定知识库中就绪文档的总切片数（用于计算相对 DF 比例）。
     */
    @Select("""
            SELECT COUNT(*)::int
            FROM kb_chunks c
            JOIN kb_documents d ON c.doc_id = d.id
            WHERE c.kb_id = #{kbId}::uuid
              AND d.status = 'ready'
            """)
    int countReadyChunks(@Param("kbId") UUID kbId);

    @Delete("DELETE FROM kb_term_df WHERE kb_id = #{kbId}::uuid")
    int deleteByKbId(@Param("kbId") UUID kbId);

    class TermDfSqlProvider {
        public static String findByKbIdAndTerms(@Param("kbId") UUID kbId, @Param("terms") List<String> terms) {
            if (terms == null || terms.isEmpty()) {
                return "SELECT kb_id AS kbId, term, df FROM kb_term_df WHERE FALSE";
            }
            String placeholders = IntStream.range(0, terms.size())
                    .mapToObj(i -> String.format("#{terms[%d]}", i))
                    .collect(Collectors.joining(", "));
            return "SELECT kb_id AS kbId, term, df FROM kb_term_df " +
                    "WHERE kb_id = #{kbId}::uuid AND term IN (" + placeholders + ")";
        }

        public static String upsertBatch(@Param("entries") List<KbTermDf> entries) {
            if (entries == null || entries.isEmpty()) {
                return "SELECT 1 WHERE FALSE";
            }
            String values = IntStream.range(0, entries.size())
                    .mapToObj(i -> String.format(
                            "(#{entries[%d].kbId}::uuid, #{entries[%d].term}, COALESCE(#{entries[%d].df}, 0))",
                            i, i, i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO kb_term_df (kb_id, term, df) VALUES " + values +
                    " ON CONFLICT (kb_id, term) DO UPDATE SET df = EXCLUDED.df";
        }

        public static String incrementDfBatch(@Param("kbId") UUID kbId, @Param("terms") List<String> terms) {
            if (terms == null || terms.isEmpty()) {
                return "SELECT 1 WHERE FALSE";
            }
            String values = IntStream.range(0, terms.size())
                    .mapToObj(i -> String.format("(#{kbId}::uuid, #{terms[%d]}, 1)", i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO kb_term_df (kb_id, term, df) VALUES " + values +
                    " ON CONFLICT (kb_id, term) DO UPDATE SET df = kb_term_df.df + 1";
        }
    }
}
