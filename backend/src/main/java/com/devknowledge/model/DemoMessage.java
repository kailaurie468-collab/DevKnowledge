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
 * 多轮对话消息实体
 * 对应表：demo_messages。content 仅存储用户原始输入或助手回答，绝不写入 <reference_data>。
 */
@Data
@TableName(value = "demo_messages", autoResultMap = true)
public class DemoMessage {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID sessionId;

    /** 消息角色：user / assistant / system */
    private String role;

    /** 消息正文（仅存用户原文或助手最终回答，不含外部检索 <reference_data> 块） */
    private String content;

    /** 指代消解改写后的独立查询（无改写或与原文相同时可为空） */
    private String rewrittenQuery;

    /** 内容格式：默认 markdown */
    private String contentType;

    /** 引用来源列表（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<Map<String, Object>> sources;

    /** 工具调用与推理轨迹（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<Map<String, Object>> toolTrajectory;

    /** 多级意图路由决策快照（JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> routeInfo;

    /** 消息扩展元数据（含 demoId / tokensUsed / model / reactRounds / repairRound / durationMs 等，JSONB） */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> metadata;

    private Instant createdAt;
}
