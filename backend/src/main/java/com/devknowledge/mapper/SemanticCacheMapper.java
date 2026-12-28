package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.SemanticCacheEntry;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.UUID;

/**
 * 语义检索缓存 Mapper（semantic_cache）
 */
@Mapper
public interface SemanticCacheMapper extends BaseMapper<SemanticCacheEntry> {

    /**
     * 按用户、知识库、版本哈希、Embedding 模型、检索模式与 topK 隔离检索最相近且未过期的语义缓存。
     * 余弦相似度需 >= minSimilarity（默认 0.96）。
     */
    @Select("""
            SELECT id,
                   user_id AS userId,
                   kb_id AS kbId,
                   kb_version_hash AS kbVersionHash,
                   embedding_model AS embeddingModel,
                   retrieval_mode AS retrievalMode,
                   top_k AS topK,
                   query_text AS queryText,
                   query_embedding::text AS queryEmbedding,
                   response_payload::text AS responsePayload,
                   expires_at AS expiresAt,
                   created_at AS createdAt,
                   (1 - (query_embedding <=> #{queryEmbedding}::vector)) AS similarity
            FROM semantic_cache
            WHERE user_id = #{userId}::uuid
              AND kb_id = #{kbId}::uuid
              AND kb_version_hash = #{kbVersionHash}
              AND embedding_model = #{embeddingModel}
              AND retrieval_mode = #{retrievalMode}
              AND top_k = #{topK}
              AND expires_at > NOW()
              AND (1 - (query_embedding <=> #{queryEmbedding}::vector)) >= #{minSimilarity}
            ORDER BY query_embedding <=> #{queryEmbedding}::vector ASC
            LIMIT 1
            """)
    SemanticCacheEntry findSimilar(
            @Param("userId") UUID userId,
            @Param("kbId") UUID kbId,
            @Param("kbVersionHash") String kbVersionHash,
            @Param("embeddingModel") String embeddingModel,
            @Param("retrievalMode") String retrievalMode,
            @Param("topK") int topK,
            @Param("queryEmbedding") String queryEmbeddingLiteral,
            @Param("minSimilarity") double minSimilarity);

    /**
     * 显式写入语义缓存条目（显式 ::vector 与 ::jsonb 转换）。
     */
    @Insert("""
            INSERT INTO semantic_cache (
                id, user_id, kb_id, kb_version_hash, embedding_model, retrieval_mode,
                top_k, query_text, query_embedding, response_payload, expires_at, created_at
            ) VALUES (
                #{id}::uuid, #{userId}::uuid, #{kbId}::uuid, #{kbVersionHash}, #{embeddingModel}, #{retrievalMode},
                #{topK}, #{queryText}, #{queryEmbedding}::vector, #{responsePayload}::jsonb,
                #{expiresAt}, COALESCE(#{createdAt}, NOW())
            )
            """)
    int insertEntry(SemanticCacheEntry entry);

    @Delete("DELETE FROM semantic_cache WHERE kb_id = #{kbId}::uuid")
    int deleteByKbId(@Param("kbId") UUID kbId);

    @Delete("DELETE FROM semantic_cache WHERE expires_at <= NOW()")
    int deleteExpired();
}
