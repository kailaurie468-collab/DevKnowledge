package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * 将文档切分成的段落chunk
 */
@Data
@TableName(value = "kb_chunks", autoResultMap = true)
public class KbChunk {
    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbId;
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID docId;

    /** 所属父章节 ID（关联 kb_sections.id，存量未重切切片允许为 null） */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID sectionId;

    private Integer chunkIndex;
    private String content;

    /** 完整标题面包屑路径（如 文档名 > H1 > H2 > H3） */
    private String headingPath;

    /** 子块 Token 数（JTokkit 计数） */
    private Integer tokenCount;

    /** 结构化元数据（JSONB，如 nodeId / hasCode / hasTable / chunkType） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> metadata;

    /** 向量："[0.1, 0.2, ...]" 格式，通过 VectorTypeHandler 与 pgvector vector(1024) 互转 */
    @TableField(typeHandler = VectorTypeHandler.class)
    private String embedding;
    private Instant createdAt;

    /** Jieba 分词后的空格分隔词项，用于 BM25 tsvector 检索（非持久化字段，由 mapper 自行处理 ::tsvector 转换） */
    @TableField(exist = false)
    private String tsv;
}
