package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 开发者信封 / 站内通知 / 奖品派发实体。
 * 对应表：user_envelopes。
 * 若携带 API Key 等敏感凭据，{@code encryptedPayload} 必须经 {@code EncryptionService} AES-256-GCM 加密。
 */
@Data
@TableName(value = "user_envelopes", autoResultMap = true)
public class UserEnvelope {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID recipientUserId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID senderUserId;

    private String senderName;

    /** 信封分类：DEVELOPER / PRIZE / SYSTEM / BROADCAST */
    private String category;

    private String title;

    private String body;

    /** AES-256-GCM 密文 JSON，列表接口严禁解密 */
    private String encryptedPayload;

    /** 脱敏预览文本（如 "deepseek · sk-****1234" 或 "官方托管额度 · 1M Token"） */
    private String payloadPreview;

    /** 关联的平台托管赠送额度账本 ID（方案 2） */
    @TableField(value = "grant_id", typeHandler = UuidTypeHandler.class)
    private UUID grantId;

    private Boolean isRead;

    private Instant readAt;

    private Instant claimedAt;

    private Instant userDeletedAt;

    private Instant adminDeletedAt;

    private Instant createdAt;
}
