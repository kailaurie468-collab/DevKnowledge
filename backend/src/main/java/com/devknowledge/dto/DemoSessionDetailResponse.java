package com.devknowledge.dto;

import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.DemoSession;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 多轮对话会话详情响应体（包含会话元数据、按时间正序的历史消息、当前上下文占用及会话缓存效率快照）
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DemoSessionDetailResponse {

    private DemoSession session;

    private List<DemoMessage> messages;

    private ContextUsageSummary contextUsage;

    private CacheEfficiencySummary cacheEfficiency;

    public DemoSessionDetailResponse(DemoSession session, List<DemoMessage> messages) {
        this(session, messages, null, null);
    }

    public DemoSessionDetailResponse(DemoSession session, List<DemoMessage> messages, ContextUsageSummary contextUsage) {
        this(session, messages, contextUsage, null);
    }

    /**
     * 当前多轮会话的上下文窗口占用摘要（基于 JTokkit 与 ContextOrchestrator 计算）
     */
    public record ContextUsageSummary(
            int usedTokens,
            int inputBudget,
            int contextWindow,
            double usageRatio,
            double warningThreshold,
            String modelName,
            boolean folded,
            int foldedToolCount,
            boolean compacted,
            int compactedGroupCount
    ) {
    }

    /**
     * 当前多轮会话的缓存效率摘要：
     * 1) LLM Prefix KV Cache（整会话累计命中率 + 剔除首轮冷写后的热轮次命中率）；
     * 2) 检索层缓存（Query Embedding 缓存 + PG semantic_cache 语义缓存）。
     */
    public record CacheEfficiencySummary(
            long totalPromptTokens,
            long totalCachedTokens,
            double kvCacheHitRate,
            long warmPromptTokens,
            long warmCachedTokens,
            double warmKvCacheHitRate,
            int measuredTurns,
            int warmTurns,
            int embeddingCalls,
            int embeddingCacheHits,
            double embeddingCacheHitRate,
            int semanticRetrievalCalls,
            int semanticCacheHits,
            double semanticCacheHitRate
    ) {
    }
}
