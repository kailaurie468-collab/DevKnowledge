package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

@Data
@TableName("knowledge_bases")
public class KnowledgeBase {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    private String name;
    private String description;

    private Instant createdAt;
    private Instant updatedAt;
    /** Embedding 模型名（创建时锁定） */
    private String embeddingModel;

    /** 排序顺序（用户自定义拖拽排序） */
    private Integer sortOrder;

    /** 知识库内容版本哈希（文档就绪/删文/重建 BM25/改模型时原子刷新，用于 CAG 与语义缓存失效） */
    private String versionHash;

    /** 知识库就绪文档累计 Token 总数（列表/详情聚合填充，非物理表列） */
    @TableField(exist = false)
    private Integer totalTokens;
}
