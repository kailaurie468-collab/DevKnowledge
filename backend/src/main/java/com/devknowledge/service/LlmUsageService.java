package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.mapper.LlmUsageMapper;
import com.devknowledge.model.LlmUsage;
import com.devknowledge.service.ai.LlmUsageCapture;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.ContextView;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 统一 LLM Token 用量采集与账单聚合服务。
 * 所有数据库读写均运行在 Schedulers.boundedElastic()，绝不阻塞 WebFlux EventLoop。
 */
@Service
@RequiredArgsConstructor
public class LlmUsageService {

    private static final Logger log = LoggerFactory.getLogger(LlmUsageService.class);

    public static final String MODULE_DEMO = "demo";
    public static final String MODULE_WIKI = "wiki";
    public static final String MODULE_SKILLS = "skills";
    public static final String MODULE_ROUTER = "router";

    private final LlmUsageMapper llmUsageMapper;

    /**
     * 从 Reactor Context 中的 RequestTiming 安全提取 requestId（无副作用）。
     */
    public static String extractRequestId(ContextView ctx) {
        if (ctx == null || !ctx.hasKey(RequestTiming.CONTEXT_KEY)) {
            return null;
        }
        Object raw = ctx.get(RequestTiming.CONTEXT_KEY);
        if (raw instanceof RequestTiming timing) {
            return timing.getRequestId();
        }
        return null;
    }

    /**
     * 响应式非阻塞写入 llm_usage（在 boundedElastic 执行，写入异常不中断业务主链路）。
     */
    public Mono<LlmUsage> recordUsage(UUID userId,
                                      String module,
                                      String provider,
                                      String modelName,
                                      LlmUsageCapture.UsageSnapshot usage,
                                      String requestId) {
        if (userId == null || usage == null || usage.isEmpty()) {
            return Mono.empty();
        }
        return Mono.fromCallable(() -> recordUsageSync(userId, module, provider, modelName, usage, requestId))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    log.warn("写入 llm_usage 失败（不影响主流程）: module={}, error={}",
                            module, SensitiveDataSanitizer.sanitize(e.getMessage()));
                    return Mono.empty();
                });
    }

    /**
     * 同步写入 llm_usage（仅限已在 boundedElastic 线程内的调用方使用）。
     */
    public LlmUsage recordUsageSync(UUID userId,
                                    String module,
                                    String provider,
                                    String modelName,
                                    LlmUsageCapture.UsageSnapshot usage,
                                    String requestId) {
        if (userId == null || usage == null || usage.isEmpty()) {
            return null;
        }
        int prompt = Math.max(0, usage.promptTokens());
        int completion = Math.max(0, usage.completionTokens());
        int total = usage.totalTokens() > 0 ? usage.totalTokens() : (prompt + completion);
        int cached = Math.max(0, usage.cachedTokens());

        LlmUsage entity = new LlmUsage();
        entity.setId(UUID.randomUUID());
        entity.setUserId(userId);
        entity.setModule(truncate(module != null && !module.isBlank() ? module : MODULE_DEMO, 32));
        entity.setProvider(truncate(provider, 64));
        entity.setModelName(truncate(modelName, 128));
        entity.setPromptTokens(prompt);
        entity.setCompletionTokens(completion);
        entity.setTotalTokens(total);
        entity.setCachedTokens(cached);
        entity.setEstimated(usage.estimated());
        entity.setRequestId(truncate(requestId, 64));
        entity.setCreatedAt(Instant.now());

        try {
            llmUsageMapper.insert(entity);
            log.debug("LLM Token 已落库: module={}, model={}, prompt={}, completion={}, total={}, cached={}, estimated={}",
                    entity.getModule(), entity.getModelName(), prompt, completion, total, cached, entity.getEstimated());
            return entity;
        } catch (Exception e) {
            log.warn("写入 llm_usage 失败（不影响主流程）: module={}, error={}",
                    entity.getModule(), SensitiveDataSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * 同步查询全局 LLM Token 聚合指标（单 SQL，供 AdminService.getOverview 复用，调用方需在 boundedElastic 中执行）。
     */
    public LlmUsageMapper.UsageAggregate getGlobalStatsSync() {
        return llmUsageMapper.sumGlobalStats();
    }

    /**
     * 查询全局 LLM Token 聚合账单（区分真实 vs 估算，并按 module 拆解）。
     */
    public Mono<UsageOverview> getGlobalSummary() {
        return Mono.fromCallable(() -> {
            LlmUsageMapper.UsageAggregate agg = llmUsageMapper.sumGlobalStats();
            List<LlmUsageMapper.ModuleUsageAggregate> byModule = llmUsageMapper.sumGlobalByModule();
            return toOverview(agg, byModule);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询指定用户的 LLM Token 聚合账单（区分真实 vs 估算，并按 module 拆解）。
     */
    public Mono<UsageOverview> getUserSummary(UUID userId) {
        if (userId == null) {
            return Mono.just(emptyOverview());
        }
        return Mono.fromCallable(() -> {
            LlmUsageMapper.UsageAggregate agg = llmUsageMapper.sumUserStats(userId);
            List<LlmUsageMapper.ModuleUsageAggregate> byModule = llmUsageMapper.sumUserByModule(userId);
            return toOverview(agg, byModule);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询用户近 N 天每日 LLM Token 消耗（用于设置页趋势展示，在调用方 boundedElastic 线程执行）。
     */
    public List<AiConfigResponse.TokenUsage> getUserDailyUsageSync(UUID userId, int days) {
        int safeDays = Math.max(1, Math.min(days, 90));
        ZoneId zone = ZoneId.systemDefault();
        Instant now = Instant.now();
        Instant since = now.minus(Duration.ofDays(safeDays));

        Map<String, Long> dailyUsage = new LinkedHashMap<>();
        for (int i = safeDays - 1; i >= 0; i--) {
            String date = now.minus(Duration.ofDays(i)).atZone(zone).toLocalDate().toString();
            dailyUsage.put(date, 0L);
        }

        if (userId != null) {
            boolean aggregatedViaSql = false;
            try {
                List<LlmUsageMapper.DailyTokenAggregate> rows =
                        llmUsageMapper.sumUserDailyTokens(userId, since, resolvePgZoneId(zone));
                if (rows != null) {
                    aggregatedViaSql = true;
                    for (LlmUsageMapper.DailyTokenAggregate row : rows) {
                        if (row != null && row.getDate() != null && dailyUsage.containsKey(row.getDate())) {
                            dailyUsage.merge(row.getDate(), Math.max(0L, row.getTokens()), Long::sum);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("LLM 每日用量 SQL GROUP BY 降级为列投影明细聚合: {}", e.getMessage());
            }
            if (!aggregatedViaSql) {
                List<LlmUsage> records = llmUsageMapper.selectList(
                        new QueryWrapper<LlmUsage>()
                                .select("created_at", "total_tokens")
                                .lambda()
                                .eq(LlmUsage::getUserId, userId)
                                .ge(LlmUsage::getCreatedAt, since)
                                .orderByAsc(LlmUsage::getCreatedAt));
                if (records != null) {
                    for (LlmUsage rec : records) {
                        if (rec == null || rec.getCreatedAt() == null) {
                            continue;
                        }
                        String date = rec.getCreatedAt().atZone(zone).toLocalDate().toString();
                        long tokens = rec.getTotalTokens() != null ? rec.getTotalTokens().longValue() : 0L;
                        if (dailyUsage.containsKey(date)) {
                            dailyUsage.merge(date, tokens, Long::sum);
                        }
                    }
                }
            }
        }

        return dailyUsage.entrySet().stream()
                .map(e -> new AiConfigResponse.TokenUsage(e.getKey(), e.getValue()))
                .toList();
    }

    public Mono<List<AiConfigResponse.TokenUsage>> getUserDailyUsage(UUID userId, int days) {
        return Mono.fromCallable(() -> getUserDailyUsageSync(userId, days))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询指定用户在 llm_usage 中的最早一条记录时间（用于在时间分界点之前平滑兼容存量 demos.tokens_used，避免重复计费）。
     */
    public Instant getEarliestUsageTimeSync(UUID userId) {
        if (userId == null) {
            return null;
        }
        return llmUsageMapper.findEarliestCreatedAtByUserId(userId);
    }

    private static UsageOverview toOverview(LlmUsageMapper.UsageAggregate agg,
                                            List<LlmUsageMapper.ModuleUsageAggregate> byModule) {
        List<ModuleUsageSummary> modules = (byModule == null ? List.<LlmUsageMapper.ModuleUsageAggregate>of() : byModule)
                .stream()
                .map(m -> new ModuleUsageSummary(
                        m.getModule(),
                        m.getCallCount(),
                        m.getPromptTokens(),
                        m.getCompletionTokens(),
                        m.getTotalTokens(),
                        m.getCachedTokens(),
                        m.getActualTokens(),
                        m.getEstimatedTokens()))
                .toList();

        if (agg == null) {
            return new UsageOverview(0, 0, 0, 0, 0, 0, 0, 0, 0, modules);
        }
        return new UsageOverview(
                agg.getCallCount(),
                agg.getPromptTokens(),
                agg.getCompletionTokens(),
                agg.getTotalTokens(),
                agg.getCachedTokens(),
                agg.getActualTokens(),
                agg.getEstimatedTokens(),
                agg.getActualCalls(),
                agg.getEstimatedCalls(),
                modules);
    }

    private static UsageOverview emptyOverview() {
        return new UsageOverview(0, 0, 0, 0, 0, 0, 0, 0, 0, List.of());
    }

    private static String resolvePgZoneId(ZoneId zone) {
        if (zone == null) {
            return "UTC";
        }
        String id = zone.getId();
        if ("Z".equals(id)) {
            return "UTC";
        }
        return id;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    @Data
    @AllArgsConstructor
    public static class UsageOverview {
        private long callCount;
        private long promptTokens;
        private long completionTokens;
        private long totalTokens;
        private long cachedTokens;
        private long actualTokens;
        private long estimatedTokens;
        private long actualCalls;
        private long estimatedCalls;
        private List<ModuleUsageSummary> byModule;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModuleUsageSummary {
        private String module;
        private long callCount;
        private long promptTokens;
        private long completionTokens;
        private long totalTokens;
        private long cachedTokens;
        private long actualTokens;
        private long estimatedTokens;
    }
}
