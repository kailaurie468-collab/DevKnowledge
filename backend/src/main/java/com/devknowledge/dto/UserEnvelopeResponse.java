package com.devknowledge.dto;

import com.devknowledge.model.UserEnvelope;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * 开发者信封列表/详情响应 DTO（永不包含密文或明文 API Key，仅暴露 hasPayload 与脱敏 payloadPreview）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserEnvelopeResponse {

    private UUID id;
    private UUID recipientUserId;
    private String recipientEmail;
    private String recipientDisplayName;
    private UUID senderUserId;
    private String senderName;
    private String category;
    private String title;
    private String body;
    private boolean hasPayload;
    private String payloadPreview;
    private UUID grantId;
    private boolean hasGrant;
    private Long grantTotalTokens;
    private Long grantUsedTokens;
    private Long grantRemainingTokens;
    private String grantStatus;
    private Instant grantExpiresAt;
    private Boolean isRead;
    private Instant readAt;
    private Instant claimedAt;
    private Instant createdAt;

    public static UserEnvelopeResponse fromEntity(UserEnvelope entity) {
        return fromEntity(entity, null, null);
    }

    public static UserEnvelopeResponse fromEntity(
            UserEnvelope entity,
            String recipientEmail,
            String recipientDisplayName) {
        return UserEnvelopeResponse.builder()
                .id(entity.getId())
                .recipientUserId(entity.getRecipientUserId())
                .recipientEmail(recipientEmail)
                .recipientDisplayName(recipientDisplayName)
                .senderUserId(entity.getSenderUserId())
                .senderName(entity.getSenderName())
                .category(entity.getCategory())
                .title(entity.getTitle())
                .body(entity.getBody())
                .hasPayload(entity.getEncryptedPayload() != null && !entity.getEncryptedPayload().isBlank())
                .payloadPreview(entity.getPayloadPreview())
                .grantId(entity.getGrantId())
                .hasGrant(entity.getGrantId() != null)
                .isRead(Boolean.TRUE.equals(entity.getIsRead()))
                .readAt(entity.getReadAt())
                .claimedAt(entity.getClaimedAt())
                .createdAt(entity.getCreatedAt())
                .build();
    }
}
