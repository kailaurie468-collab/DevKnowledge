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
 * 多轮对话会话实体
 * 对应表：demo_sessions，JSONB 与 UUID 列均显式绑定 TypeHandler。
 */
@Data
@TableName(value = "demo_sessions", autoResultMap = true)
public class DemoSession {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    /** 会话标题（默认“新对话”） */
    private String title;

    /** 会话状态：active / waiting_approval / archived */
    private String status;

    /** 默认编程语言 */
    private String language;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID frameworkId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID skillId;

    /** 检索 Top-K（默认 5） */
    private Integer topK;

    /** 检索来源：auto / rag / wiki / none */
    private String retrievalSource;

    /** 显式 CAG 模式开关（默认 false） */
    private Boolean cagMode;

    /** 会话独立绑定的 AI 配置 ID（为空时回退至设置页全局默认激活配置） */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID aiConfigId;

    /** 会话独立绑定的模型 ID（为空时回退至所绑 AI 配置的主模型） */
    private String aiModel;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID latestCheckpointId;

    /** 线程扩展元数据（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> threadMetadata;

    /** 累计消息条数 */
    private Integer messageCount;

    private Instant createdAt;

    private Instant updatedAt;
}
