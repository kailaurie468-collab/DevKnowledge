package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 语义检索缓存实体
 * 对应表：semantic_cache，Phase 2 仅缓存检索精排结果载荷（JSONB 文本），
 * 严格按 (userId, kbId, kbVersionHash, embeddingModel, retrievalMode, topK) 隔离防串味。
 */
@Data
@TableName(value = "semantic_cache", autoResultMap = true)
public class SemanticCacheEntry {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbId;

    /** 写入时的知识库版本哈希（版本变更即自动失效） */
    private String kbVersionHash;

    /** 写入时使用的 Embedding 模型名 */
    private String embeddingModel;

    /** 检索模式标识（如 hybrid / rerank / vector） */
    private String retrievalMode;

    /** 检索 Top-K */
    private Integer topK;

    /** 原始查询文本 */
    private String queryText;

    /** 查询向量（"[0.1, 0.2, ...]" 格式，1024 维 pgvector） */
    @TableField(typeHandler = VectorTypeHandler.class)
    private String queryEmbedding;

    /** 缓存的检索精排结果 JSON 载荷（JSONB，使用 JSON 文本读写以兼顾自定义 SQL 与 BaseMapper） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private String responsePayload;

    private Instant expiresAt;

    private Instant createdAt;

    /** 命中时计算得到的余弦相似度（非持久化字段） */
    @TableField(exist = false)
    private Double similarity;
}
