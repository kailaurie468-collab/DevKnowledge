package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 意图路由动态原型语料实体（对应 router_prototypes 表）。
 * 由管理员在评测收件箱采纳误判样本或手工补充，运行时与内置静态原型合并并热生效。
 */
@Data
@TableName(value = "router_prototypes", autoResultMap = true)
public class RouterPrototype {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    /** 路由目标编码：kb_rag / wiki_graph / exact_search / agent_demo_tool / direct_llm / clarify_or_refuse */
    private String target;

    /** 原始原型语料文本（已脱敏） */
    private String utterance;

    /** 归一化去重键（lowercase + 折叠空白） */
    @TableField("normalized_utterance")
    private String normalizedUtterance;

    /** 是否启用参与 L1 语义路由 */
    private Boolean enabled;

    /** 来源评测收件箱记录 ID（手工新增时为空） */
    @TableField(value = "source_inbox_id", typeHandler = UuidTypeHandler.class)
    private UUID sourceInboxId;

    /** 管理员备注（可选） */
    private String note;

    /** 创建管理员 ID */
    @TableField(value = "created_by", typeHandler = UuidTypeHandler.class)
    private UUID createdBy;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;
}
