package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.KnowledgeLink;
import com.devknowledge.model.StringArrayTypeHandler;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

/**
 * 知识链接 Mapper
 * <p>
 * V24 已移除 V3 的 {@code trg_knowledge_links_search_vector}（失效的 english 分词触发器）并启用 {@code pg_trgm} 索引；
 * 所有知识链接的写入、更新、重建与检索全面切入 {@code UnifiedTextPreprocessor} + {@code simple} 配置 {@code setweight}
 * + {@code pg_trgm} 子串/拼写容错模糊兜底。
 */
@Mapper
public interface KnowledgeLinkMapper extends BaseMapper<KnowledgeLink> {

    /**
     * 基于预构建的 simple tsquery 全文搜索知识链接（保留兼容签名，已彻底移除 english 配置）
     *
     * @param tsQuery 由 UnifiedTextPreprocessor 预先安全转义构造的 simple tsquery 表达式
     * @param limit   返回条数上限
     */
    @Select("""
        SELECT id::text, framework_id::text, title, url, anchor, description, tags, popularity_score,
               ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', search_vector, to_tsquery('simple', #{query}), 33) AS relevance_score
        FROM knowledge_links
        WHERE #{query}::text IS NOT NULL
          AND #{query} <> ''
          AND search_vector @@ to_tsquery('simple', #{query})
        ORDER BY relevance_score DESC, popularity_score DESC
        LIMIT #{limit}
        """)
    @Results(id = "searchResult", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "frameworkId", column = "framework_id"),
            @Result(property = "title", column = "title"),
            @Result(property = "url", column = "url"),
            @Result(property = "anchor", column = "anchor"),
            @Result(property = "description", column = "description"),
            @Result(property = "tags", column = "tags", typeHandler = StringArrayTypeHandler.class),
            @Result(property = "popularityScore", column = "popularity_score"),
            @Result(property = "relevanceScore", column = "relevance_score")
    })
    List<KnowledgeLinkSearchResult> fullTextSearch(@Param("query") String tsQuery, @Param("limit") int limit);

    /**
     * 在指定框架范围内基于 simple tsquery 搜索知识链接（保留兼容签名）
     */
    @Select("""
        SELECT id::text, framework_id::text, title, url, anchor, description, tags, popularity_score,
               ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', search_vector, to_tsquery('simple', #{query}), 33) AS relevance_score
        FROM knowledge_links
        WHERE #{query}::text IS NOT NULL
          AND #{query} <> ''
          AND search_vector @@ to_tsquery('simple', #{query})
          AND framework_id = #{frameworkId}::uuid
        ORDER BY relevance_score DESC, popularity_score DESC
        LIMIT #{limit}
        """)
    @ResultMap("searchResult")
    List<KnowledgeLinkSearchResult> fullTextSearchByFramework(
            @Param("query") String tsQuery,
            @Param("frameworkId") String frameworkId,
            @Param("limit") int limit);

    /**
     * 混合搜索知识链接：simple setweight tsvector（核心词锚定提权 + OR 泛化）+ pg_trgm 子串与拼写容错兜底
     *
     * @param orTsQuery     UnifiedTextPreprocessor 构建的 OR tsquery（无有效词项时传 null）
     * @param anchorTsQuery UnifiedTextPreprocessor 构建的锚定 tsquery（无锚定词时传 null）
     * @param rawQuery      清洗后的原始查询词（供精确匹配提权与 pg_trgm word_similarity 计算）
     * @param likePattern   转义后的 ILIKE 模式（命中 title/description 的 gin_trgm_ops 索引）
     * @param frameworkId   可选框架 UUID 字符串过滤（不过滤时传 null）
     * @param limit         返回条数上限
     */
    @Select("""
        SELECT id::text, framework_id::text, title, url, anchor, description, tags, popularity_score,
               (
                   COALESCE(
                       CASE WHEN #{orTsQuery}::text IS NOT NULL AND search_vector @@ to_tsquery('simple', #{orTsQuery})
                            THEN ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', search_vector, to_tsquery('simple', #{orTsQuery}), 33)
                            ELSE 0.0 END,
                       0.0
                   )
                   + COALESCE(
                       CASE WHEN #{anchorTsQuery}::text IS NOT NULL AND search_vector @@ to_tsquery('simple', #{anchorTsQuery})
                            THEN 0.55 + ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', search_vector, to_tsquery('simple', #{anchorTsQuery}), 33)
                            ELSE 0.0 END,
                       0.0
                   )
                   + CASE
                       WHEN lower(title) = lower(#{rawQuery}) THEN 1.0
                       WHEN title ILIKE #{likePattern} ESCAPE '\\' THEN 0.45
                       WHEN COALESCE(description, '') ILIKE #{likePattern} ESCAPE '\\' THEN 0.25
                       ELSE 0.0
                     END
                   + CASE
                       WHEN char_length(#{rawQuery}) >= 3
                       THEN GREATEST(
                           word_similarity(#{rawQuery}, title),
                           word_similarity(#{rawQuery}, COALESCE(description, '')) * 0.5
                       ) * 0.40
                       ELSE 0.0
                     END
               ) AS relevance_score
        FROM knowledge_links
        WHERE (#{frameworkId}::text IS NULL OR framework_id = #{frameworkId}::uuid)
          AND (
              (#{orTsQuery}::text IS NOT NULL AND search_vector @@ to_tsquery('simple', #{orTsQuery}))
              OR title ILIKE #{likePattern} ESCAPE '\\'
              OR COALESCE(description, '') ILIKE #{likePattern} ESCAPE '\\'
              OR EXISTS (SELECT 1 FROM unnest(tags) AS t WHERE t ILIKE #{likePattern} ESCAPE '\\')
              OR (char_length(#{rawQuery}) >= 3 AND (
                  word_similarity(#{rawQuery}, title) >= 0.35
                  OR word_similarity(#{rawQuery}, COALESCE(description, '')) >= 0.42
              ))
          )
        ORDER BY relevance_score DESC, popularity_score DESC
        LIMIT #{limit}
        """)
    @ResultMap("searchResult")
    List<KnowledgeLinkSearchResult> hybridSearchLinks(
            @Param("orTsQuery") String orTsQuery,
            @Param("anchorTsQuery") String anchorTsQuery,
            @Param("rawQuery") String rawQuery,
            @Param("likePattern") String likePattern,
            @Param("frameworkId") String frameworkId,
            @Param("limit") int limit);

    /**
     * 兼容未安装 pg_trgm 扩展环境的降级检索（simple tsvector + ILIKE 子串兜底，不调用 word_similarity）
     */
    @Select("""
        SELECT id::text, framework_id::text, title, url, anchor, description, tags, popularity_score,
               (
                   COALESCE(
                       CASE WHEN #{orTsQuery}::text IS NOT NULL AND search_vector @@ to_tsquery('simple', #{orTsQuery})
                            THEN ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', search_vector, to_tsquery('simple', #{orTsQuery}), 33)
                            ELSE 0.0 END,
                       0.0
                   )
                   + COALESCE(
                       CASE WHEN #{anchorTsQuery}::text IS NOT NULL AND search_vector @@ to_tsquery('simple', #{anchorTsQuery})
                            THEN 0.55 + ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', search_vector, to_tsquery('simple', #{anchorTsQuery}), 33)
                            ELSE 0.0 END,
                       0.0
                   )
                   + CASE
                       WHEN lower(title) = lower(#{rawQuery}) THEN 1.0
                       WHEN title ILIKE #{likePattern} ESCAPE '\\' THEN 0.45
                       WHEN COALESCE(description, '') ILIKE #{likePattern} ESCAPE '\\' THEN 0.25
                       ELSE 0.0
                     END
               ) AS relevance_score
        FROM knowledge_links
        WHERE (#{frameworkId}::text IS NULL OR framework_id = #{frameworkId}::uuid)
          AND (
              (#{orTsQuery}::text IS NOT NULL AND search_vector @@ to_tsquery('simple', #{orTsQuery}))
              OR title ILIKE #{likePattern} ESCAPE '\\'
              OR COALESCE(description, '') ILIKE #{likePattern} ESCAPE '\\'
              OR EXISTS (SELECT 1 FROM unnest(tags) AS t WHERE t ILIKE #{likePattern} ESCAPE '\\')
          )
        ORDER BY relevance_score DESC, popularity_score DESC
        LIMIT #{limit}
        """)
    @ResultMap("searchResult")
    List<KnowledgeLinkSearchResult> ftsAndIlikeSearchLinks(
            @Param("orTsQuery") String orTsQuery,
            @Param("anchorTsQuery") String anchorTsQuery,
            @Param("rawQuery") String rawQuery,
            @Param("likePattern") String likePattern,
            @Param("frameworkId") String frameworkId,
            @Param("limit") int limit);

    /**
     * 新增知识链接并写入 UnifiedTextPreprocessor 生成的 setweight simple search_vector
     */
    @Insert("""
        INSERT INTO knowledge_links (
            id, framework_id, title, url, anchor, description, tags, popularity_score,
            search_vector, created_at, updated_at
        ) VALUES (
            #{link.id}::uuid,
            #{link.frameworkId}::uuid,
            #{link.title},
            #{link.url},
            #{link.anchor},
            #{link.description},
            #{link.tags, typeHandler=com.devknowledge.model.StringArrayTypeHandler},
            COALESCE(#{link.popularityScore}, 0),
            setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C'),
            COALESCE(#{link.createdAt}, NOW()),
            COALESCE(#{link.updatedAt}, NOW())
        )
        """)
    int insertWithSearchVector(
            @Param("link") KnowledgeLink link,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC);

    /**
     * 更新知识链接主体字段并同步刷新 setweight simple search_vector
     */
    @Update("""
        UPDATE knowledge_links
        SET framework_id = #{link.frameworkId}::uuid,
            title = #{link.title},
            url = #{link.url},
            anchor = #{link.anchor},
            description = #{link.description},
            tags = #{link.tags, typeHandler=com.devknowledge.model.StringArrayTypeHandler},
            popularity_score = COALESCE(#{link.popularityScore}, popularity_score),
            search_vector = setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                         || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                         || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C'),
            updated_at = COALESCE(#{link.updatedAt}, NOW())
        WHERE id = #{link.id}::uuid
        """)
    int updateWithSearchVector(
            @Param("link") KnowledgeLink link,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC);

    /**
     * 按 ID 重建单条知识链接的 setweight simple search_vector（用于存量 V4 种子数据从 english 平滑迁移至 simple）
     */
    @Update("""
        UPDATE knowledge_links
        SET search_vector = setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                         || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                         || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C')
        WHERE id = #{id}::uuid
        """)
    int updateSearchVectorById(
            @Param("id") UUID id,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC);

    /**
     * 全文搜索结果（具体类，便于 MyBatis 映射）
     */
    class KnowledgeLinkSearchResult {
        private String id;
        private String frameworkId;
        private String title;
        private String url;
        private String anchor;
        private String description;
        private String[] tags;
        private Integer popularityScore;
        private Double relevanceScore;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getFrameworkId() { return frameworkId; }
        public void setFrameworkId(String frameworkId) { this.frameworkId = frameworkId; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getAnchor() { return anchor; }
        public void setAnchor(String anchor) { this.anchor = anchor; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public String[] getTags() { return tags; }
        public void setTags(String[] tags) { this.tags = tags; }
        public Integer getPopularityScore() { return popularityScore; }
        public void setPopularityScore(Integer popularityScore) { this.popularityScore = popularityScore; }
        public Double getRelevanceScore() { return relevanceScore; }
        public void setRelevanceScore(Double relevanceScore) { this.relevanceScore = relevanceScore; }
    }
}
