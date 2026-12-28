package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.KbSection;
import org.apache.ibatis.annotations.Delete;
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
 * 知识库文档父章节 Mapper（kb_sections）
 */
@Mapper
public interface KbSectionMapper extends BaseMapper<KbSection> {

    @InsertProvider(type = SectionSqlProvider.class, method = "insertBatch")
    void insertBatch(@Param("sections") List<KbSection> sections);

    @Select("""
            SELECT id,
                   kb_id AS kbId,
                   doc_id AS docId,
                   node_id AS nodeId,
                   parent_node_id AS parentNodeId,
                   heading_level AS headingLevel,
                   title,
                   heading_path AS headingPath,
                   section_order AS sectionOrder,
                   token_count AS tokenCount,
                   has_code AS hasCode,
                   content,
                   created_at AS createdAt
            FROM kb_sections
            WHERE doc_id = #{docId}::uuid
            ORDER BY section_order ASC
            """)
    List<KbSection> selectByDocIdOrderBySectionOrder(@Param("docId") UUID docId);

    @Select("""
            SELECT id,
                   kb_id AS kbId,
                   doc_id AS docId,
                   node_id AS nodeId,
                   parent_node_id AS parentNodeId,
                   heading_level AS headingLevel,
                   title,
                   heading_path AS headingPath,
                   section_order AS sectionOrder,
                   token_count AS tokenCount,
                   has_code AS hasCode,
                   content,
                   created_at AS createdAt
            FROM kb_sections
            WHERE doc_id = #{docId}::uuid
              AND node_id = #{nodeId}
            LIMIT 1
            """)
    KbSection selectByDocIdAndNodeId(@Param("docId") UUID docId, @Param("nodeId") String nodeId);

    @SelectProvider(type = SectionSqlProvider.class, method = "selectByIds")
    List<KbSection> selectByIds(@Param("ids") List<UUID> ids);

    @Delete("DELETE FROM kb_sections WHERE doc_id = #{docId}::uuid")
    int deleteByDocId(@Param("docId") UUID docId);

    @Delete("DELETE FROM kb_sections WHERE kb_id = #{kbId}::uuid")
    int deleteByKbId(@Param("kbId") UUID kbId);

    class SectionSqlProvider {
        public static String insertBatch(@Param("sections") List<KbSection> sections) {
            if (sections == null || sections.isEmpty()) {
                return "SELECT 1 WHERE FALSE";
            }
            String values = IntStream.range(0, sections.size())
                    .mapToObj(i -> String.format(
                            "(#{sections[%d].id}::uuid, #{sections[%d].kbId}::uuid, #{sections[%d].docId}::uuid, " +
                            "#{sections[%d].nodeId}, #{sections[%d].parentNodeId}, " +
                            "COALESCE(#{sections[%d].headingLevel}, 1), #{sections[%d].title}, #{sections[%d].headingPath}, " +
                            "COALESCE(#{sections[%d].sectionOrder}, 0), COALESCE(#{sections[%d].tokenCount}, 0), " +
                            "COALESCE(#{sections[%d].hasCode}, FALSE), #{sections[%d].content}, " +
                            "COALESCE(#{sections[%d].createdAt}, NOW()))",
                            i, i, i, i, i, i, i, i, i, i, i, i, i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO kb_sections (id, kb_id, doc_id, node_id, parent_node_id, heading_level, " +
                    "title, heading_path, section_order, token_count, has_code, content, created_at) VALUES " + values;
        }

        public static String selectByIds(@Param("ids") List<UUID> ids) {
            if (ids == null || ids.isEmpty()) {
                return "SELECT id, kb_id AS kbId, doc_id AS docId, node_id AS nodeId, " +
                        "parent_node_id AS parentNodeId, heading_level AS headingLevel, title, " +
                        "heading_path AS headingPath, section_order AS sectionOrder, token_count AS tokenCount, " +
                        "has_code AS hasCode, content, created_at AS createdAt " +
                        "FROM kb_sections WHERE FALSE";
            }
            String placeholders = IntStream.range(0, ids.size())
                    .mapToObj(i -> String.format("#{ids[%d]}::uuid", i))
                    .collect(Collectors.joining(", "));
            return "SELECT id, kb_id AS kbId, doc_id AS docId, node_id AS nodeId, " +
                    "parent_node_id AS parentNodeId, heading_level AS headingLevel, title, " +
                    "heading_path AS headingPath, section_order AS sectionOrder, token_count AS tokenCount, " +
                    "has_code AS hasCode, content, created_at AS createdAt " +
                    "FROM kb_sections WHERE id IN (" + placeholders + ")";
        }
    }
}
