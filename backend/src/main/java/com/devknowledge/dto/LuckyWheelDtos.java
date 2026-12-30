package com.devknowledge.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 新人幸运大转盘用户端与后台管理端 DTO 集合。
 */
public final class LuckyWheelDtos {

    private LuckyWheelDtos() {
    }

    /**
     * 用户端转盘状态与奖品展示响应。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LuckyWheelStatusResponse {
        private boolean enabled;
        private boolean eligible;
        private boolean hasSpun;
        private boolean onlyNewUsers;
        private String ineligibleReason;
        private List<LuckyWheelPrizePublicDto> prizes;
        private LuckyWheelSpinResponse existingSpin;
    }

    /**
     * 用户端公开可见的奖项信息（绝不暴露密钥与配置细节）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LuckyWheelPrizePublicDto {
        private UUID id;
        private String name;
        private String prizeType;
        private String description;
        private long tokenAmount;
        private int weight;
        private double probability;
        private int sortOrder;
        private boolean available;
    }

    /**
     * 用户抽奖结果响应。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LuckyWheelSpinResponse {
        private UUID spinId;
        private UUID prizeId;
        private String prizeName;
        private String prizeType;
        private long tokenAmount;
        private String fulfillmentStatus;
        private UUID envelopeId;
        private UUID grantId;
        private boolean won;
        private String message;
        private Instant createdAt;
        private Instant fulfilledAt;
    }

    /**
     * 管理员新增 / 更新奖项请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminLuckyWheelPrizeRequest {
        @NotBlank(message = "奖项名称不能为空")
        @Size(max = 100, message = "奖项名称不能超过 100 个字符")
        private String name;

        @NotBlank(message = "奖项类型不能为空")
        private String prizeType;

        @Size(max = 500, message = "奖项说明不能超过 500 个字符")
        private String description;

        @NotNull(message = "权重不能为空")
        @Min(value = 0, message = "权重不能小于 0")
        @Max(value = 100000, message = "权重不能超过 100000")
        private Integer weight;

        /** 总库存：-1 表示无限库存，>=0 表示限量 */
        private Integer totalStock;

        /** 剩余库存（限量奖项可手动修正） */
        private Integer remainingStock;

        @Size(max = 64, message = "Provider 不能超过 64 个字符")
        private String provider;

        @Size(max = 512, message = "Base URL 不能超过 512 个字符")
        private String baseUrl;

        @Size(max = 128, message = "模型名称不能超过 128 个字符")
        private String modelName;

        /** 可选兜底共享明文 API Key（提交非空值时加密覆盖；留空保持原值） */
        private String apiKey;

        /** 为 true 时显式清空已配置的兜底共享 API Key */
        private Boolean clearApiKey;

        /** 可选绑定的平台赞助通道 ID（非空时抽中自动签发平台托管额度） */
        private UUID channelId;

        @Min(value = 0, message = "Token 额度不能小于 0")
        private Long tokenAmount;

        private Boolean enabled;

        private Integer sortOrder;
    }

    /**
     * 管理员奖项详情响应（凭据仅以脱敏掩码呈现）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminLuckyWheelPrizeResponse {
        private UUID id;
        private String name;
        private String prizeType;
        private String description;
        private int weight;
        private double probability;
        private int totalStock;
        private int remainingStock;
        private String provider;
        private String baseUrl;
        private String modelName;
        private boolean hasSharedApiKey;
        private String sharedApiKeyMask;
        private UUID channelId;
        private long tokenAmount;
        private boolean enabled;
        private int sortOrder;
        private long poolTotalCount;
        private long poolAvailableCount;
        private long poolAssignedCount;
        private Instant createdAt;
        private Instant updatedAt;
    }

    /**
     * 管理员批量导入 Key 池请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminImportKeyPoolRequest {
        @NotEmpty(message = "请至少提供一个 API Key")
        @Size(max = 500, message = "单次最多导入 500 个 API Key")
        private List<String> apiKeys;
    }

    /**
     * 管理员批量导入 Key 池结果响应。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminImportKeyPoolResponse {
        private UUID prizeId;
        private int importedCount;
        private int skippedCount;
        private long availableCount;
    }

    /**
     * 管理员通过站内信封手动发奖请求（默认采用平台托管额度 MANAGED_GRANT，也兼容旧版手填独立 API Key）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminFulfillSpinRequest {
        /** 发奖模式：MANAGED_GRANT（平台托管 Token 额度，推荐） / API_KEY（手填外部独立子 Key） */
        private String fulfillMode;

        /** 平台赞助通道 ID（MANAGED_GRANT 模式可选，为空时使用默认启用通道） */
        private UUID channelId;

        /** 可选覆盖发放的 Token 额度（为空时沿用中奖记录的 tokenAmount） */
        @Min(value = 1, message = "赠送 Token 额度必须大于 0")
        private Long tokenAmount;

        /** 可选托管额度有效天数（为空表示长期有效） */
        @Min(value = 1, message = "有效天数必须大于 0")
        private Integer expiresInDays;

        @Size(max = 512, message = "API Key 长度过长")
        private String apiKey;

        @Size(max = 64, message = "Provider 不能超过 64 个字符")
        private String provider;

        @Size(max = 512, message = "Base URL 不能超过 512 个字符")
        private String baseUrl;

        @Size(max = 128, message = "模型名称不能超过 128 个字符")
        private String modelName;

        @Size(max = 2000, message = "附言不能超过 2000 个字符")
        private String customMessage;
    }

    /**
     * 管理员查看的中奖审计与履约记录项。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminLuckyWheelSpinResponse {
        private UUID id;
        private UUID userId;
        private String userEmail;
        private String userDisplayName;
        private UUID prizeId;
        private String prizeName;
        private String prizeType;
        private long tokenAmount;
        private String fulfillmentStatus;
        private UUID keyPoolId;
        private UUID envelopeId;
        private UUID grantId;
        private Instant fulfilledAt;
        private UUID fulfilledBy;
        private String clientIp;
        private Instant createdAt;
    }

    /**
     * 管理员中奖记录分页响应（结构兼容 AdminPageResponse，并附带待发奖总数）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminLuckyWheelSpinPageResponse {
        private List<AdminLuckyWheelSpinResponse> items;
        private int page;
        private int size;
        private long total;
        private int totalPages;
        private boolean hasNext;
        private boolean hasPrevious;
        private long pendingCount;
    }
}
