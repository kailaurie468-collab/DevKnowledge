package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 动态运行配置实体，对应表：runtime_configs。
 */
@Data
@TableName(value = "runtime_configs", autoResultMap = true)
public class RuntimeConfig {

    /** 配置主键（如 redis.enabled、ai.stream_idle_timeout_seconds） */
    @TableId(value = "config_key", type = IdType.INPUT)
    private String configKey;

    /** 分类：redis / security / ai / router / rag / observability / feature */
    private String category;

    /** 值类型：BOOLEAN / INT / LONG / DOUBLE / STRING / JSON */
    private String valueType;

    /** 配置值（isSecret=true 时存储 EncryptionService AES-256-GCM 密文） */
    private String configValue;

    /** 是否为敏感凭据（列表返回脱敏掩码，存储时强制加密） */
    private Boolean isSecret;

    /** 中文配置说明 */
    private String description;

    /** 最近修改人（管理员用户 ID） */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID updatedBy;

    /** 最近更新时间 */
    private Instant updatedAt;
}
