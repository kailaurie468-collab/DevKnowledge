package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

@Data
@TableName("wiki_entities")
public class WikiEntity {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    private String name;
    private String type;
    private String description;
    private String pagePath;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID docId;

    /** 规范化实体名（lower(btrim(name))，用于同用户幂等去重与行锁合并） */
    private String normalizedName;

    /** PG 单主编译后的完整 Markdown 概念页正文 */
    private String compiledContent;

    /** 版本标签（如 v1 / 2026.05 / 等） */
    private String versionTag;

    /** 实体状态：active / deprecated / conflicting（前端只显不藏） */
    private String status;

    /** 源文档变更或删除后置为 true，提醒用户重编 */
    private Boolean stale;

    /** 实体词法检索分词串（非持久化列，由 Mapper SQL 显式调用 to_tsvector 写入） */
    @TableField(exist = false)
    private String tsv;

    /** 实体语义向量（"[0.1, 0.2, ...]" 格式，1024 维 pgvector，默认不参与普通查询列投影） */
    @TableField(select = false, typeHandler = VectorTypeHandler.class)
    private String embedding;

    private Instant createdAt;
    private Instant updatedAt;
}
