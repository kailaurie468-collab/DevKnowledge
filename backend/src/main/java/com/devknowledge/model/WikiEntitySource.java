package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Wiki 实体与知识库文档/章节血缘映射实体
 * 对应表：wiki_entity_sources，复合主键 (entity_id, kb_doc_id)。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("wiki_entity_sources")
public class WikiEntitySource {

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID entityId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbDocId;

    /** 可选父章节关联（关联 kb_sections.id，章节删除时自动 SET NULL） */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID sectionId;

    private Instant createdAt;
}
