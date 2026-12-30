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
 * 用户平台托管赠送 Token 额度账本实体。
 * 对应表：user_token_grants。
 */
@Data
@TableName(value = "user_token_grants", autoResultMap = true)
public class UserTokenGrant {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID channelId;

    /** 额度展示名称（如 "官方赠送 · 1M 进阶额度"） */
    private String name;

    /** 赠送总 Token 额度 */
    private Long totalTokens;

    /** 已消耗 Token 数量（随真实/估算 usage 原子递增） */
    private Long usedTokens;

    /** 状态：ACTIVE / EXHAUSTED / REVOKED / EXPIRED */
    private String status;

    /** 来源：LUCKY_WHEEL / ADMIN_GIFT */
    private String source;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID sourceRefId;

    /** 可选限制模型子集（JSONB 数组，为空时继承通道全部允许模型） */
    @TableField(value = "allowed_models", typeHandler = PgJsonbTypeHandler.class)
    private List<String> allowedModels;

    private Instant expiresAt;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID grantedBy;

    private String note;

    private Instant createdAt;

    private Instant updatedAt;
}
