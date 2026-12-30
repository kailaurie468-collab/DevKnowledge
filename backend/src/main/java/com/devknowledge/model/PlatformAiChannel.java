package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 平台赞助上游 AI 通道实体（仅开发者后台维护，真实 API Key 经 AES-256-GCM 加密存库且绝不下发普通用户）。
 * 对应表：platform_ai_channels。
 */
@Data
@TableName(value = "platform_ai_channels", autoResultMap = true)
public class PlatformAiChannel {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    /** 通道展示名称（如 "DeepSeek 官方赞助通道"） */
    private String name;

    /** 服务商标识：openai / deepseek / anthropic / custom 等 */
    private String provider;

    /** 上游 Base URL */
    private String baseUrl;

    /** AES-256-GCM 加密后的上游 API Key 密文 */
    private String encryptedApiKey;

    /** 默认主模型 */
    private String defaultModel;

    /** 通道允许调用的模型列表（JSONB 数组） */
    @TableField(value = "models", typeHandler = PgJsonbTypeHandler.class)
    private List<String> models;

    /** 单次最大输出 token 限制 */
    private Integer maxTokens;

    /** 是否启用 */
    private Boolean enabled;

    /** 是否为默认赞助通道 */
    private Boolean isDefault;

    private Instant createdAt;

    private Instant updatedAt;
}
