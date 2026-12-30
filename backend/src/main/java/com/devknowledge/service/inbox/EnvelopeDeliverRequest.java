package com.devknowledge.service.inbox;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * 开发者信封/奖品投递请求 DTO（跨模块共享契约）。
 * <p>
 * 若携带明文 {@code apiKey}，由 {@link EnvelopeDeliveryService} 实现方在落库前统一通过
 * {@code EncryptionService} 进行 AES-256-GCM 加密与脱敏预览生成，严禁明文入库。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EnvelopeDeliverRequest {

    /** 收件人用户 ID（必填） */
    private UUID recipientUserId;

    /** 发件人用户 ID（系统/自动发奖时可为空） */
    private UUID senderUserId;

    /** 发件人展示名称（为空时默认“开发者”） */
    private String senderName;

    /** 信封分类（DEVELOPER / PRIZE / SYSTEM / BROADCAST） */
    private String category;

    /** 信封标题 */
    private String title;

    /** 信封正文 */
    private String body;

    /** 可选明文 API Key，由投递服务加密存储 */
    private String apiKey;

    /** 可选 AI 厂商标识 */
    private String provider;

    /** 可选自定义 Base URL */
    private String baseUrl;

    /** 可选默认模型名 */
    private String modelName;

    /** 可选赠送 Token 额度 */
    private Long tokenAmount;

    /** 可选关联的平台托管赠送额度账本 ID（设置后严禁再落盘明文/密文 API Key） */
    private UUID grantId;

    /**
     * 是否延迟 WS 实时通知推送（默认 false）。
     * 在 PROPAGATION_NESTED Savepoint 内投递信封时设为 true（仅落库不注册内层 afterCommit），
     * 待 Savepoint 成功提交后再在外层事务调用 {@link EnvelopeDeliveryService#scheduleWsPushAfterCommit(UUID)}，
     * 防止 Savepoint 回滚而外层事务提交时发出幽灵 inbox.new 通知。
     */
    @Builder.Default
    private boolean deferWsPush = false;
}
