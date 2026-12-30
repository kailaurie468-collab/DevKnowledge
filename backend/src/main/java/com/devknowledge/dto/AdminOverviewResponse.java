package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 开发者后台概览指标。
 * 保留 totalTokens 作为向后兼容字段（独立统计 llm_usage，不与 embeddingTokens 混加），
 * 同时补充细分 LLM 账单与 Embedding 独立口径。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AdminOverviewResponse {

    private long totalUsers;
    /** 向后兼容字段：等于 llmTokens（纯 llm_usage 统计，不含 embedding_usage） */
    private long totalTokens;
    private long totalRequests;
    private long successfulRequests;
    private double successRate;
    private double averageLatencyMs;
    private double p95LatencyMs;
    private long errorCount;
    private long feedbackCount;

    /** 独立 LLM Token 账单细分字段 */
    private long llmTokens;
    private long llmPromptTokens;
    private long llmCompletionTokens;
    private long llmCachedTokens;
    private long llmActualTokens;
    private long llmEstimatedTokens;
    /** 独立 Embedding Token 统计（绝不混入 totalTokens） */
    private long embeddingTokens;

    public AdminOverviewResponse(
            long totalUsers,
            long totalTokens,
            long totalRequests,
            long successfulRequests,
            double successRate,
            double averageLatencyMs,
            double p95LatencyMs,
            long errorCount,
            long feedbackCount) {
        this(totalUsers, totalTokens, totalRequests, successfulRequests, successRate,
                averageLatencyMs, p95LatencyMs, errorCount, feedbackCount,
                totalTokens, 0L, 0L, 0L, 0L, 0L, 0L);
    }
}
