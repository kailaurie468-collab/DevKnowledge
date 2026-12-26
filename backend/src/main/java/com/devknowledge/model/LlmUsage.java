package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 统一 LLM Token 用量账单实体
 * 对应表：llm_usage，覆盖 demo / wiki / skills / router 全模块调用。
 */
@Data
@TableName(value = "llm_usage", autoResultMap = true)
public class LlmUsage {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    /** 所属业务模块：demo / wiki / skills / router */
    private String module;

    /** AI 服务商标识 */
    private String provider;

    /** 模型名称 */
    private String modelName;

    /** 输入 Prompt Token 数 */
    private Integer promptTokens;

    /** 输出 Completion Token 数 */
    private Integer completionTokens;

    /** 总 Token 数 */
    private Integer totalTokens;

    /** 命中提示缓存的 Token 数 */
    private Integer cachedTokens;

    /** 是否为 JTokkit 估算兜底（false 表示上游真实 usage，true 表示本地估算） */
    private Boolean estimated;

    /** 关联链路请求 ID（X-Request-Id） */
    private String requestId;

    private Instant createdAt;
}
