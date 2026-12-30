package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 返回给前端的 AI 配置（API Key 脱敏）
 */
@Data
public class AiConfigResponse {

    /** 配置 ID */
    private UUID id;

    /** 配置名称 */
    private String name;

    /** AI 服务商类型 */
    private String provider;

    /** 脱敏后的 API Key，如 sk-1234****abcd */
    private String apiKeyMasked;

    /** API 基础地址 */
    private String baseUrl;

    /** 当前激活/默认模型名称 */
    private String model;

    /** 该配置下全部可用模型 ID 列表（始终包含当前 model） */
    private List<String> models;

    /** 最大输出 token 数 */
    private Integer maxTokens;

    /** 是否为当前激活配置 */
    private Boolean isActive;

    /** 配置来源：USER（用户自有） / MANAGED_GRANT（平台托管赠送额度） */
    private String sourceType;

    /** 关联的托管额度账本 ID（仅 MANAGED_GRANT 非空） */
    private UUID grantId;

    /** 赠送总 Token 额度 */
    private Long grantTotalTokens;

    /** 已消耗 Token 额度 */
    private Long grantUsedTokens;

    /** 剩余可用 Token 额度 */
    private Long grantRemainingTokens;

    /** 额度状态：ACTIVE / EXHAUSTED / REVOKED / EXPIRED */
    private String grantStatus;

    /** 额度过期时间（为空表示长期有效） */
    private Instant grantExpiresAt;

    /**
     * 连通性测试结果（含上游 usage 与 KV Cache 缓存字段探测结果）
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TestResult {
        private boolean success;
        private String message;
        /** 上游是否返回了 usage 统计对象 */
        private Boolean usageReported;
        /** 上游 usage 中是否检测到 KV Cache 缓存字段（如 prompt_tokens_details.cached_tokens / prompt_cache_hit_tokens） */
        private Boolean kvCacheFieldSupported;
        /** 命中的缓存统计字段名（未命中时为 null） */
        private String kvCacheFieldName;
        /** 面向用户的 KV Cache 观测提示语 */
        private String kvCacheHint;

        public TestResult(boolean success, String message) {
            this(success, message, null, null, null, null);
        }
    }

    /**
     * Token 消耗统计（单日）
     */
    @Data
    @AllArgsConstructor
    public static class TokenUsage {
        private String date;
        private long tokens;
    }
}
