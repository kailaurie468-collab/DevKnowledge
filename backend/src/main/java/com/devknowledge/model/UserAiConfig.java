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
 * 用户 AI 服务商配置实体
 * 对应表：user_ai_configs
 */
@Data
@TableName(value = "user_ai_configs", autoResultMap = true)
public class UserAiConfig {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    /** 关联用户 ID */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    /** AI 服务商类型：openai / anthropic / deepseek / custom */
    private String provider;

    /** 配置名称（用户自定义，如 "DeepSeek 主力"） */
    private String name;

    /** 是否为当前激活的配置 */
    private Boolean isActive;

    /** AES 加密后的 API Key 密文 */
    private String apiKey;

    /** API 基础地址 */
    private String baseUrl;

    /** 当前默认/生效的模型名称 */
    private String model;

    /** 该配置下绑定的全部模型 ID 列表（JSONB 数组，始终包含当前 model） */
    @TableField(value = "models", typeHandler = PgJsonbTypeHandler.class)
    private List<String> models;

    /** 单次最大输出 token 数 */
    private Integer maxTokens;

    /** 配置来源：USER（用户自有配置） / MANAGED_GRANT（平台托管赠送额度） */
    private String sourceType;

    /** 关联的平台托管赠送额度账本 ID（仅 sourceType=MANAGED_GRANT 时非空） */
    @TableField(value = "grant_id", typeHandler = UuidTypeHandler.class)
    private UUID grantId;

    private Instant createdAt;

    private Instant updatedAt;
}
