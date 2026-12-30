package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.KbDocument;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Mapper
public interface KbDocumentMapper extends BaseMapper<KbDocument> {

    /**
     * 按知识库分组汇总已就绪文档的 total_tokens，并统计尚未写入 total_tokens 的存量老文档数，
     * 避免列表查询拉取全量 content BLOB 触发 PG TOAST 解压。
     */
    @SelectProvider(type = KbDocumentSqlProvider.class, method = "sumReadyTokensByKbIds")
    List<KbTokenSummary> sumReadyTokensByKbIds(@Param("kbIds") List<UUID> kbIds);

    /**
     * 知识库关键词搜索预览：数据库侧直接 LEFT(content, 500) 截断正文，且剔除 toc_tree 大字段。
     */
    @Select("""
            SELECT id,
                   kb_id AS kbId,
                   filename,
                   file_type AS fileType,
                   file_size AS fileSize,
                   LEFT(content, 500) AS content,
                   status,
                   error_message AS errorMessage,
                   warning_message AS warningMessage,
                   chunk_count AS chunkCount,
                   total_tokens AS totalTokens,
                   created_at AS createdAt
            FROM kb_documents
            WHERE kb_id = #{kbId}::uuid
              AND status = 'ready'
              AND content LIKE #{likePattern} ESCAPE '\\'
            LIMIT #{limit}
            """)
    List<KbDocument> searchReadyDocumentsPreview(
            @Param("kbId") UUID kbId,
            @Param("likePattern") String likePattern,
            @Param("limit") int limit);

    @Data
    class KbTokenSummary {
        private UUID kbId;
        private long totalTokens;
        private long legacyCount;
    }

    class KbDocumentSqlProvider {
        public static String sumReadyTokensByKbIds(@Param("kbIds") List<UUID> kbIds) {
            if (kbIds == null || kbIds.isEmpty()) {
                return "SELECT NULL::uuid AS kbId, 0::bigint AS totalTokens, 0::bigint AS legacyCount WHERE FALSE";
            }
            String inClause = IntStream.range(0, kbIds.size())
                    .mapToObj(i -> String.format("#{kbIds[%d]}::uuid", i))
                    .collect(Collectors.joining(", "));
            return "SELECT kb_id AS kbId, " +
                    "COALESCE(SUM(CASE WHEN total_tokens > 0 THEN total_tokens ELSE 0 END), 0) AS totalTokens, " +
                    "COUNT(*) FILTER (WHERE total_tokens IS NULL OR total_tokens <= 0) AS legacyCount " +
                    "FROM kb_documents " +
                    "WHERE kb_id IN (" + inClause + ") AND status = 'ready' " +
                    "GROUP BY kb_id";
        }
    }
}
