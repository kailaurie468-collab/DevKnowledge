package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 新人幸运大转盘抽奖记录实体（对应表：lucky_wheel_spins，每用户严格受 UNIQUE(user_id) 约束）。
 */
@Data
@TableName(value = "lucky_wheel_spins", autoResultMap = true)
public class LuckyWheelSpin {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    /** 抽奖用户 ID（数据库级 UNIQUE 唯一约束，确保单用户限抽 1 次） */
    @TableField(value = "user_id", typeHandler = UuidTypeHandler.class)
    private UUID userId;

    /** 命中的奖项 ID（奖项被删除后自动置空，保留中奖快照） */
    @TableField(value = "prize_id", typeHandler = UuidTypeHandler.class)
    private UUID prizeId;

    /** 奖项名称快照 */
    @TableField("prize_name")
    private String prizeName;

    /** 奖项类型快照：API_KEY / TOKEN_PACK / THANKS */
    @TableField("prize_type")
    private String prizeType;

    /** 中奖 Token 额度快照 */
    @TableField("token_amount")
    private Long tokenAmount;

    /** 发奖履约状态：NONE（谢谢参与）/ PENDING（待开发者信封发奖）/ FULFILLED（已发放） */
    @TableField("fulfillment_status")
    private String fulfillmentStatus;

    /** 自动派发时消耗的 Key 池记录 ID */
    @TableField(value = "key_pool_id", typeHandler = UuidTypeHandler.class)
    private UUID keyPoolId;

    /** 关联投递的站内信封 ID */
    @TableField(value = "envelope_id", typeHandler = UuidTypeHandler.class)
    private UUID envelopeId;

    /** 关联签发的平台托管赠送额度账本 ID（方案 2） */
    @TableField(value = "grant_id", typeHandler = UuidTypeHandler.class)
    private UUID grantId;

    /** 发奖完成时间 */
    @TableField("fulfilled_at")
    private Instant fulfilledAt;

    /** 手动发奖的管理员用户 ID（自动发奖时为空） */
    @TableField(value = "fulfilled_by", typeHandler = UuidTypeHandler.class)
    private UUID fulfilledBy;

    /** 抽奖时客户端 IP（用于按 IP 每日频控与审计） */
    @TableField("client_ip")
    private String clientIp;

    @TableField("created_at")
    private Instant createdAt;
}
