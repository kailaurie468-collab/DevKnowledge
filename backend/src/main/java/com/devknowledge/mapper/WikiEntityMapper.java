package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.WikiEntity;
import lombok.Data;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Mapper
public interface WikiEntityMapper extends BaseMapper<WikiEntity> {

    /**
     * 锁外快照读取（供 LLM 合并与 Embedding 前置准备读取既有版本内容）
     */
    @Select("""
            SELECT id, user_id AS userId, name, type, description, page_path AS pagePath,
                   doc_id AS docId, normalized_name AS normalizedName,
                   compiled_content AS compiledContent, version_tag AS versionTag,
                   status, stale, created_at AS createdAt, updated_at AS updatedAt
            FROM wiki_entities
            WHERE user_id = #{userId}::uuid
              AND normalized_name = #{normalizedName}
            LIMIT 1
            """)
    WikiEntity selectByUserAndNormalizedName(
            @Param("userId") UUID userId,
            @Param("normalizedName") String normalizedName);

    /**
     * 事务内行级悲观锁读取（严格保护同一 (user_id, normalized_name) 并发编译写入不丢更新）
     */
    @Select("""
            SELECT id, user_id AS userId, name, type, description, page_path AS pagePath,
                   doc_id AS docId, normalized_name AS normalizedName,
                   compiled_content AS compiledContent, version_tag AS versionTag,
                   status, stale, created_at AS createdAt, updated_at AS updatedAt
            FROM wiki_entities
            WHERE user_id = #{userId}::uuid
              AND normalized_name = #{normalizedName}
            FOR UPDATE
            """)
    WikiEntity selectByUserAndNormalizedNameForUpdate(
            @Param("userId") UUID userId,
            @Param("normalizedName") String normalizedName);

    /**
     * 按页面路径查询 PG 单主编译后的概念页实体
     */
    @Select("""
            SELECT id, user_id AS userId, name, type, description, page_path AS pagePath,
                   doc_id AS docId, normalized_name AS normalizedName,
                   compiled_content AS compiledContent, version_tag AS versionTag,
                   status, stale, created_at AS createdAt, updated_at AS updatedAt
            FROM wiki_entities
            WHERE user_id = #{userId}::uuid
              AND page_path = #{pagePath}
            ORDER BY updated_at DESC
            LIMIT 1
            """)
    WikiEntity selectByUserAndPagePath(
            @Param("userId") UUID userId,
            @Param("pagePath") String pagePath);

    /**
     * 写入新建编译实体（带 PG setweight A/B/C tsvector 与可选 1024 维向量，并发竞争时原子合并）
     */
    @Insert("""
            INSERT INTO wiki_entities (
                id, user_id, name, normalized_name, type, description, page_path, doc_id,
                compiled_content, version_tag, status, stale, tsv, embedding, created_at, updated_at
            ) VALUES (
                #{id}::uuid, #{userId}::uuid, #{name}, #{normalizedName}, #{type}, #{description},
                #{pagePath}, #{docId}::uuid, #{compiledContent}, #{versionTag}, #{status}, #{stale},
                setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                    || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                    || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C'),
                #{embedding}::vector, #{createdAt}, #{updatedAt}
            )
            ON CONFLICT (user_id, normalized_name) WHERE normalized_name IS NOT NULL
            DO UPDATE SET
                name = EXCLUDED.name,
                type = EXCLUDED.type,
                description = EXCLUDED.description,
                doc_id = EXCLUDED.doc_id,
                compiled_content = EXCLUDED.compiled_content,
                version_tag = EXCLUDED.version_tag,
                status = EXCLUDED.status,
                stale = FALSE,
                tsv = EXCLUDED.tsv,
                embedding = COALESCE(EXCLUDED.embedding, wiki_entities.embedding),
                updated_at = EXCLUDED.updated_at
            """)
    int upsertCompiledEntity(
            @Param("id") UUID id,
            @Param("userId") UUID userId,
            @Param("name") String name,
            @Param("normalizedName") String normalizedName,
            @Param("type") String type,
            @Param("description") String description,
            @Param("pagePath") String pagePath,
            @Param("docId") UUID docId,
            @Param("compiledContent") String compiledContent,
            @Param("versionTag") String versionTag,
            @Param("status") String status,
            @Param("stale") boolean stale,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC,
            @Param("embedding") String embeddingLiteral,
            @Param("createdAt") Instant createdAt,
            @Param("updatedAt") Instant updatedAt);

    /**
     * 在 SELECT ... FOR UPDATE 锁定既有实体行后原地更新编译内容、状态、版本标签、tsv 与向量
     */
    @Update("""
            UPDATE wiki_entities
            SET name = #{name},
                type = #{type},
                description = #{description},
                doc_id = #{docId}::uuid,
                compiled_content = #{compiledContent},
                version_tag = #{versionTag},
                status = #{status},
                stale = #{stale},
                tsv = setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                      || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                      || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C'),
                embedding = COALESCE(#{embedding}::vector, embedding),
                updated_at = #{updatedAt}
            WHERE id = #{id}::uuid
            """)
    int updateCompiledEntityById(
            @Param("id") UUID id,
            @Param("name") String name,
            @Param("type") String type,
            @Param("description") String description,
            @Param("docId") UUID docId,
            @Param("compiledContent") String compiledContent,
            @Param("versionTag") String versionTag,
            @Param("status") String status,
            @Param("stale") boolean stale,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC,
            @Param("embedding") String embeddingLiteral,
            @Param("updatedAt") Instant updatedAt);

    /**
     * 存量旧实体 compiled_content 为空时，首次懒回读旧 wiki_vault 成功后一次性回写 PG
     */
    @Update("""
            UPDATE wiki_entities
            SET compiled_content = #{compiledContent},
                tsv = setweight(to_tsvector('simple', COALESCE(#{weightA}, '')), 'A')
                      || setweight(to_tsvector('simple', COALESCE(#{weightB}, '')), 'B')
                      || setweight(to_tsvector('simple', COALESCE(#{weightC}, '')), 'C'),
                updated_at = NOW()
            WHERE id = #{id}::uuid
              AND (compiled_content IS NULL OR compiled_content = '')
            """)
    int updateLazyBackfilledContent(
            @Param("id") UUID id,
            @Param("compiledContent") String compiledContent,
            @Param("weightA") String weightA,
            @Param("weightB") String weightB,
            @Param("weightC") String weightC);

    @Update("SET LOCAL hnsw.iterative_scan = 'relaxed_order'")
    void enableHnswIterativeScan();

    @Update("SET LOCAL hnsw.max_scan_tuples = 20000")
    void setHnswMaxScanTuples();

    /**
     * Wiki PG 单主词法检索（结合 tsvector setweight 排序与实体名称/描述 ILIKE 兜底）
     */
    @Select("""
            SELECT id,
                   user_id AS userId,
                   name,
                   normalized_name AS normalizedName,
                   type,
                   description,
                   page_path AS pagePath,
                   compiled_content AS compiledContent,
                   version_tag AS versionTag,
                   status,
                   stale,
                   updated_at AS updatedAt,
                   (CASE WHEN #{tsQuery}::text IS NOT NULL AND #{tsQuery} <> '' AND tsv IS NOT NULL
                              AND tsv @@ to_tsquery('simple', #{tsQuery})
                         THEN ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', tsv, to_tsquery('simple', #{tsQuery}), 33)
                         ELSE 0.0 END
                    + CASE WHEN #{ilikePattern}::text IS NOT NULL AND name ILIKE #{ilikePattern} THEN 1.5 ELSE 0.0 END
                    + CASE WHEN #{ilikePattern}::text IS NOT NULL AND COALESCE(description, '') ILIKE #{ilikePattern} THEN 0.5 ELSE 0.0 END
                   ) AS score
            FROM wiki_entities
            WHERE user_id = #{userId}::uuid
              AND (
                  (#{tsQuery}::text IS NOT NULL AND #{tsQuery} <> '' AND tsv IS NOT NULL AND tsv @@ to_tsquery('simple', #{tsQuery}))
                  OR (#{ilikePattern}::text IS NOT NULL AND (name ILIKE #{ilikePattern} OR COALESCE(description, '') ILIKE #{ilikePattern}))
              )
            ORDER BY score DESC, updated_at DESC
            LIMIT #{topK}
            """)
    List<WikiEntitySearchHit> searchByLexical(
            @Param("userId") UUID userId,
            @Param("tsQuery") String tsQuery,
            @Param("ilikePattern") String ilikePattern,
            @Param("topK") int topK);

    /**
     * Wiki PG 单主向量余弦相似度检索
     */
    @Select("""
            SELECT id,
                   user_id AS userId,
                   name,
                   normalized_name AS normalizedName,
                   type,
                   description,
                   page_path AS pagePath,
                   compiled_content AS compiledContent,
                   version_tag AS versionTag,
                   status,
                   stale,
                   updated_at AS updatedAt,
                   (1 - (embedding <=> #{vector}::vector)) AS score
            FROM wiki_entities
            WHERE user_id = #{userId}::uuid
              AND embedding IS NOT NULL
            ORDER BY embedding <=> #{vector}::vector ASC
            LIMIT #{topK}
            """)
    List<WikiEntitySearchHit> searchByVector(
            @Param("userId") UUID userId,
            @Param("vector") String vectorLiteral,
            @Param("topK") int topK);

    /**
     * 单 SQL 执行 wiki_relations 1-Hop 图谱双向关系扩展（排除种子自身，按最高关系强度降序取 Top-6）
     */
    @SelectProvider(type = OneHopSqlProvider.class, method = "expandOneHopNeighbors")
    List<WikiNeighborHit> expandOneHopNeighbors(
            @Param("userId") UUID userId,
            @Param("seedIds") List<UUID> seedIds,
            @Param("limit") int limit);

    @Data
    class WikiEntitySearchHit {
        private UUID id;
        private UUID userId;
        private String name;
        private String normalizedName;
        private String type;
        private String description;
        private String pagePath;
        private String compiledContent;
        private String versionTag;
        private String status;
        private Boolean stale;
        private Instant updatedAt;
        private double score;
    }

    @Data
    class WikiNeighborHit {
        private UUID id;
        private UUID seedId;
        private String name;
        private String normalizedName;
        private String type;
        private String description;
        private String pagePath;
        private String compiledContent;
        private String versionTag;
        private String status;
        private Boolean stale;
        private String relation;
        private String relationDescription;
        private Double strength;
        private Instant updatedAt;
    }

    class OneHopSqlProvider {
        public static String expandOneHopNeighbors(@Param("userId") UUID userId,
                                                   @Param("seedIds") List<UUID> seedIds,
                                                   @Param("limit") int limit) {
            if (userId == null || seedIds == null || seedIds.isEmpty() || limit <= 0) {
                return "SELECT NULL::uuid AS id WHERE FALSE";
            }
            String inSeeds = IntStream.range(0, seedIds.size())
                    .mapToObj(i -> "#{seedIds[" + i + "]}::uuid")
                    .collect(Collectors.joining(", "));
            return """
                    WITH hop_edges AS (
                        SELECT CASE WHEN r.source_id IN (%s) THEN r.target_id ELSE r.source_id END AS neighbor_id,
                               CASE WHEN r.source_id IN (%s) THEN r.source_id ELSE r.target_id END AS seed_id,
                               r.relation,
                               r.description AS relation_desc,
                               COALESCE(r.strength, 0.5) AS strength,
                               ROW_NUMBER() OVER (
                                   PARTITION BY CASE WHEN r.source_id IN (%s) THEN r.target_id ELSE r.source_id END
                                   ORDER BY COALESCE(r.strength, 0.5) DESC, r.created_at DESC
                               ) AS rn
                        FROM wiki_relations r
                        WHERE r.user_id = #{userId}::uuid
                          AND (r.source_id IN (%s) OR r.target_id IN (%s))
                    )
                    SELECT e.id,
                           h.seed_id AS seedId,
                           e.name,
                           e.normalized_name AS normalizedName,
                           e.type,
                           e.description,
                           e.page_path AS pagePath,
                           e.compiled_content AS compiledContent,
                           e.version_tag AS versionTag,
                           e.status,
                           e.stale,
                           h.relation,
                           h.relation_desc AS relationDescription,
                           h.strength,
                           e.updated_at AS updatedAt
                    FROM hop_edges h
                    JOIN wiki_entities e ON e.id = h.neighbor_id
                    WHERE h.rn = 1
                      AND e.user_id = #{userId}::uuid
                      AND e.id NOT IN (%s)
                    ORDER BY h.strength DESC, e.updated_at DESC
                    LIMIT #{limit}
                    """.formatted(inSeeds, inSeeds, inSeeds, inSeeds, inSeeds, inSeeds);
        }
    }
}
