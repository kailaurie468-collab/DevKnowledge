package com.devknowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * 管理员发送开发者信封请求体（支持定向发给单用户或全员广播，以及可选附带加密 API Key 配置）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AdminSendEnvelopeRequest {

    /** 目标收件人 ID（broadcastAll=false 时必填） */
    private UUID recipientUserId;

    /** 是否向全站所有已注册用户广播发送 */
    private boolean broadcastAll;

    /** 发件人展示名称（为空时默认“开发者”） */
    @Size(max = 100, message = "发件人名称不能超过 100 字符")
    private String senderName;

    /** 分类：DEVELOPER / PRIZE / SYSTEM / BROADCAST */
    private String category;

    @NotBlank(message = "信封标题不能为空")
    @Size(max = 200, message = "标题长度不能超过 200 字符")
    private String title;

    @NotBlank(message = "信封正文不能为空")
    @Size(max = 10000, message = "正文长度不能超过 10000 字符")
    private String body;

    /** 可选明文 API Key（服务端经 EncryptionService AES-256-GCM 加密后入库） */
    private String apiKey;

    /** 可选 AI 厂商标识（如 deepseek / openai / anthropic / custom） */
    private String provider;

    /** 可选自定义 Base URL */
    private String baseUrl;

    /** 可选默认模型名 */
    private String modelName;

    /** 可选赠送 Token 额度 */
    private Long tokenAmount;

    /** 是否直接签发平台托管 Token 额度（为 true 时按 tokenAmount + grantChannelId 发额度，绝不暴露平台主 Key） */
    private boolean grantManagedTokens;

    /** 可选平台赞助通道 ID（grantManagedTokens=true 时有效，为空则使用默认启用通道） */
    private UUID grantChannelId;

    /** 可选托管额度有效天数（为空或 <=0 表示长期有效） */
    private Integer grantExpiresInDays;

    /** 可选客户端幂等键（用于全员广播防双击/网络重试重复发放，最长 128 字符） */
    @Size(max = 128, message = "幂等键长度不能超过 128 字符")
    private String idempotencyKey;
}
