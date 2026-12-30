package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 新人幸运大转盘奖项实体（对应表：lucky_wheel_prizes）。
 */
@Data
@TableName(value = "lucky_wheel_prizes", autoResultMap = true)
public class LuckyWheelPrize {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    /** 奖项名称（如“100K 体验额度”“谢谢参与”） */
    private String name;

    /** 奖项类型：API_KEY / TOKEN_PACK / THANKS */
    @TableField("prize_type")
    private String prizeType;

    /** 奖项说明 */
    private String description;

    /** 抽奖权重（越大概率越高，仅对 enabled=true 且有库存奖项生效） */
    private Integer weight;

    /** 总库存（-1 表示无限库存） */
    @TableField("total_stock")
    private Integer totalStock;

    /** 剩余库存（-1 表示无限库存） */
    @TableField("remaining_stock")
    private Integer remainingStock;

    /** 可选 AI 厂商标识（用于自动或手动发奖默认预填） */
    private String provider;

    /** 可选 API Base URL */
    @TableField("base_url")
    private String baseUrl;

    /** 可选推荐模型名 */
    @TableField("model_name")
    private String modelName;

    /** 可选兜底共享 API Key（AES-256-GCM 密文，严禁明文入库） */
    @TableField("encrypted_api_key")
    private String encryptedApiKey;

    /** 可选绑定的平台赞助通道 ID（配置后抽中将自动签发平台托管 Token 额度，不暴露主 Key） */
    @TableField(value = "channel_id", typeHandler = UuidTypeHandler.class)
    private UUID channelId;

    /** 对应赠送 Token 额度（谢谢参与为 0） */
    @TableField("token_amount")
    private Long tokenAmount;

    /** 是否启用参与转盘展示与抽奖 */
    private Boolean enabled;

    /** 转盘扇区排序序号（升序排列） */
    @TableField("sort_order")
    private Integer sortOrder;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;
}
