package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.WikiEntitySource;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Wiki 实体与知识库文档/章节血缘 Mapper（wiki_entity_sources）
 */
@Mapper
public interface WikiEntitySourceMapper extends BaseMapper<WikiEntitySource> {

    /**
     * 幂等写入实体-文档血缘关系，重复编译同一文档时刷新 section_id。
     */
    @Insert("""
            INSERT INTO wiki_entity_sources (entity_id, kb_doc_id, section_id, created_at)
            VALUES (#{entityId}::uuid, #{kbDocId}::uuid, #{sectionId}::uuid, NOW())
            ON CONFLICT (entity_id, kb_doc_id)
            DO UPDATE SET section_id = COALESCE(EXCLUDED.section_id, wiki_entity_sources.section_id)
            """)
    int upsert(
            @Param("entityId") UUID entityId,
            @Param("kbDocId") UUID kbDocId,
            @Param("sectionId") UUID sectionId);

    @Select("""
            SELECT entity_id AS entityId,
                   kb_doc_id AS kbDocId,
                   section_id AS sectionId,
                   created_at AS createdAt
            FROM wiki_entity_sources
            WHERE entity_id = #{entityId}::uuid
            """)
    List<WikiEntitySource> selectByEntityId(@Param("entityId") UUID entityId);

    @SelectProvider(type = SourceSqlProvider.class, method = "selectByEntityIds")
    List<WikiEntitySource> selectByEntityIds(@Param("entityIds") List<UUID> entityIds);

    @Select("SELECT DISTINCT entity_id FROM wiki_entity_sources WHERE kb_doc_id = #{kbDocId}::uuid")
    List<UUID> selectEntityIdsByKbDocId(@Param("kbDocId") UUID kbDocId);

    @Select("""
            SELECT DISTINCT wes.entity_id
            FROM wiki_entity_sources wes
            JOIN kb_documents kd ON kd.id = wes.kb_doc_id
            WHERE kd.kb_id = #{kbId}::uuid
            """)
    List<UUID> selectEntityIdsByKbId(@Param("kbId") UUID kbId);

    /**
     * 在级联删除单个 kb_documents 前调用：将关联的所有 Wiki 实体置为 stale = TRUE。
     */
    @Update("""
            UPDATE wiki_entities
            SET stale = TRUE, updated_at = NOW()
            WHERE id IN (
                SELECT entity_id FROM wiki_entity_sources WHERE kb_doc_id = #{kbDocId}::uuid
            )
               OR doc_id = #{kbDocId}::uuid
            """)
    int markEntitiesStaleByKbDocId(@Param("kbDocId") UUID kbDocId);

    /**
     * 在级联删除整座 knowledge_bases 前调用：将关联该知识库下任意文档的 Wiki 实体置为 stale = TRUE。
     */
    @Update("""
            UPDATE wiki_entities
            SET stale = TRUE, updated_at = NOW()
            WHERE id IN (
                SELECT wes.entity_id
                FROM wiki_entity_sources wes
                JOIN kb_documents kd ON kd.id = wes.kb_doc_id
                WHERE kd.kb_id = #{kbId}::uuid
            )
               OR doc_id IN (
                SELECT id FROM kb_documents WHERE kb_id = #{kbId}::uuid
            )
            """)
    int markEntitiesStaleByKbId(@Param("kbId") UUID kbId);

    @Delete("DELETE FROM wiki_entity_sources WHERE kb_doc_id = #{kbDocId}::uuid")
    int deleteByKbDocId(@Param("kbDocId") UUID kbDocId);

    @Delete("DELETE FROM wiki_entity_sources WHERE entity_id = #{entityId}::uuid")
    int deleteByEntityId(@Param("entityId") UUID entityId);

    class SourceSqlProvider {
        public static String selectByEntityIds(@Param("entityIds") List<UUID> entityIds) {
            if (entityIds == null || entityIds.isEmpty()) {
                return "SELECT entity_id AS entityId, kb_doc_id AS kbDocId, " +
                        "section_id AS sectionId, created_at AS createdAt " +
                        "FROM wiki_entity_sources WHERE FALSE";
            }
            String placeholders = IntStream.range(0, entityIds.size())
                    .mapToObj(i -> String.format("#{entityIds[%d]}::uuid", i))
                    .collect(Collectors.joining(", "));
            return "SELECT entity_id AS entityId, kb_doc_id AS kbDocId, " +
                    "section_id AS sectionId, created_at AS createdAt " +
                    "FROM wiki_entity_sources WHERE entity_id IN (" + placeholders + ")";
        }
    }
}
