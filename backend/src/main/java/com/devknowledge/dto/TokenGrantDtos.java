package com.devknowledge.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 平台赞助 AI 通道与用户托管赠送 Token 额度账本 DTO 集合。
 */
public final class TokenGrantDtos {

    private TokenGrantDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminPlatformChannelRequest {
        private String name;
        private String provider;
        private String baseUrl;
        /** 编辑时留空则沿用原密文 */
        private String apiKey;
        private String defaultModel;
        private List<String> models;
        private Integer maxTokens;
        private Boolean enabled;
        private Boolean isDefault;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminPlatformChannelResponse {
        private UUID id;
        private String name;
        private String provider;
        private String baseUrl;
        /** 仅返回脱敏掩码，绝不返回明文 */
        private String apiKeyMasked;
        private String defaultModel;
        private List<String> models;
        private Integer maxTokens;
        private boolean enabled;
        @JsonProperty("isDefault")
        private boolean isDefault;
        private long activeGrantCount;
        private Instant createdAt;
        private Instant updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminCreateGrantRequest {
        private UUID userId;
        /** 可选：不传则使用默认已启用的平台赞助通道 */
        private UUID channelId;
        private String name;
        private Long totalTokens;
        private List<String> allowedModels;
        /** 可选有效天数（null 或 <=0 表示长期有效） */
        private Integer expiresInDays;
        private String note;
        /** 是否同步给用户发送一封站内信封通知（默认 true） */
        private Boolean sendEnvelope;
        private String envelopeTitle;
        private String envelopeBody;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminTopUpGrantRequest {
        private Long additionalTokens;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminUpdateGrantStatusRequest {
        /** ACTIVE 或 REVOKED */
        private String status;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminTokenGrantRow {
        private UUID id;
        private UUID userId;
        private String userEmail;
        private String userDisplayName;
        private UUID channelId;
        private String channelName;
        private String channelProvider;
        private String channelDefaultModel;
        private String name;
        private long totalTokens;
        private long usedTokens;
        private String status;
        private String source;
        private UUID sourceRefId;
        private Instant expiresAt;
        private String note;
        private Instant createdAt;
        private Instant updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminTokenGrantResponse {
        private UUID id;
        private UUID userId;
        private String userEmail;
        private String userDisplayName;
        private UUID channelId;
        private String channelName;
        private String channelProvider;
        private String channelDefaultModel;
        private String name;
        private long totalTokens;
        private long usedTokens;
        private long remainingTokens;
        private String status;
        private String source;
        private UUID sourceRefId;
        private Instant expiresAt;
        private String note;
        private Instant createdAt;
        private Instant updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UserTokenGrantSummary {
        private UUID id;
        private String name;
        private String provider;
        private String defaultModel;
        private List<String> allowedModels;
        private long totalTokens;
        private long usedTokens;
        private long remainingTokens;
        private String status;
        private String source;
        private Instant expiresAt;
        private Instant createdAt;
    }
}
