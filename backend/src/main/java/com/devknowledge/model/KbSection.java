package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 知识库文档父章节实体
 * 对应表：kb_sections，存储 AST 切分产出的 1024–1536t 完整父章节上下文与目录树节点。
 */
@Data
@TableName("kb_sections")
public class KbSection {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID docId;

    /** 文档内唯一节点标识（与 kb_documents.toc_tree 中节点 ID 对应） */
    private String nodeId;

    /** 父级章节 node_id（根节点为 null） */
    private String parentNodeId;

    /** 标题层级（1..6） */
    private Integer headingLevel;

    /** 章节标题文本 */
    private String title;

    /** 完整面包屑路径（文档名 > H1 > H2 > H3） */
    private String headingPath;

    /** 文档内顺序号（从 0 递增） */
    private Integer sectionOrder;

    /** 父章节 Token 数（JTokkit 计数） */
    private Integer tokenCount;

    /** 是否包含代码块 */
    private Boolean hasCode;

    /** 父章节完整原文 */
    private String content;

    private Instant createdAt;
}
