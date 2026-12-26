package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 线上 Bad Case 脱敏评测收件箱实体
 * 对应表：eval_badcase_inbox，JSONB 列均显式绑定 PgJsonbTypeHandler。
 */
@Data
@TableName(value = "eval_badcase_inbox", autoResultMap = true)
public class EvalBadcaseInbox {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID demoId;

    private String requestId;

    /** 来源类型（如 user_thumbs_down / low_rerank / zero_bm25 / tool_loop / route_fallback） */
    private String sourceType;

    /** 脱敏后的用户提问 */
    private String anonymizedQuery;

    /** 脱敏后的模型回答 */
    private String anonymizedAnswer;

    /** 检索范围元数据（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> kbScopeJson;

    /** 命中片段摘要列表（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<Object> retrievedChunksJson;

    /** 工具调用轨迹（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<Object> toolTrajectoryJson;

    /** 检索与生成指标快照（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> metricsJson;

    /** 用户点踩原因标签 */
    private String userReason;

    /** 人工/自动归因标签（chunking / tokenization / rerank / routing / prompt / missing_doc） */
    private String attributionTag;

    /** 标注的期望证据来源（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<Object> expectedSourcesJson;

    /** 标注的参考答案 */
    private String referenceAnswer;

    /** 用户是否授权匿名用于系统评测改进 */
    private Boolean consentForEval;

    /** 流转状态：pending / triaged / exported / dismissed */
    private String status;

    private Instant createdAt;

    private Instant updatedAt;
}
