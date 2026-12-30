package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 新人幸运大转盘一客一码独立 API Key 奖池实体（对应表：lucky_wheel_key_pool）。
 */
@Data
@TableName(value = "lucky_wheel_key_pool", autoResultMap = true)
public class LuckyWheelKeyPool {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    /** 所属奖项 ID */
    @TableField(value = "prize_id", typeHandler = UuidTypeHandler.class)
    private UUID prizeId;

    /** AES-256-GCM 加密后的 API Key 密文 */
    @TableField("encrypted_api_key")
    private String encryptedApiKey;

    /** 脱敏展示掩码（如 sk-****1234） */
    @TableField("key_mask")
    private String keyMask;

    /** 池中状态：AVAILABLE / ASSIGNED / REVOKED */
    private String status;

    /** 获赠用户 ID */
    @TableField(value = "assigned_user_id", typeHandler = UuidTypeHandler.class)
    private UUID assignedUserId;

    /** 发放时间 */
    @TableField("assigned_at")
    private Instant assignedAt;

    @TableField("created_at")
    private Instant createdAt;
}
