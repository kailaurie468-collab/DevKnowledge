package com.devknowledge.service;

import com.devknowledge.dto.AdminErrorResponse;
import com.devknowledge.dto.AdminFeedbackResponse;
import com.devknowledge.dto.AdminOverviewResponse;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AdminRequestTraceResponse;
import com.devknowledge.dto.AdminTraceDetailResponse;
import com.devknowledge.dto.AdminUserResponse;
import com.devknowledge.dto.BatchArchiveErrorsRequest;
import com.devknowledge.mapper.AdminMapper;
import com.devknowledge.mapper.LlmUsageMapper;
import com.devknowledge.service.redis.ReactiveCacheClient;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 开发者后台查询服务。
 * 所有查询均在 boundedElastic 执行，避免阻塞 WebFlux EventLoop。
 */
@Service
public class AdminService {

    private static final Duration OVERVIEW_CACHE_TTL = Duration.ofSeconds(15);
    private static final String CACHE_KEY_OVERVIEW = "admin:overview:v1";
    private static final String CACHE_KEY_TOKEN_USAGE = "admin:token-usage:v1";

    private final AdminMapper adminMapper;
    private final LlmUsageService llmUsageService;
    private final LlmUsageMapper llmUsageMapper;
    private final ReactiveCacheClient reactiveCacheClient;

    public AdminService(AdminMapper adminMapper) {
        this(adminMapper, null, null, null);
    }

    public AdminService(AdminMapper adminMapper, LlmUsageService llmUsageService) {
        this(adminMapper, llmUsageService, null, null);
    }

    @Autowired
    public AdminService(
            AdminMapper adminMapper,
            @Autowired(required = false) LlmUsageService llmUsageService,
            @Autowired(required = false) LlmUsageMapper llmUsageMapper,
            @Autowired(required = false) ReactiveCacheClient reactiveCacheClient) {
        this.adminMapper = adminMapper;
        this.llmUsageService = llmUsageService;
        this.llmUsageMapper = llmUsageMapper;
        this.reactiveCacheClient = reactiveCacheClient;
    }

    public Mono<AdminOverviewResponse> getOverview() {
        if (reactiveCacheClient != null) {
            return reactiveCacheClient.getOrLoad(
                    CACHE_KEY_OVERVIEW,
                    AdminOverviewResponse.class,
                    OVERVIEW_CACHE_TTL,
                    this::loadOverviewFresh);
        }
        return loadOverviewFresh();
    }

    /**
     * 将原先 15 条串行 SQL 合并为 3 条聚合 SQL（request_traces 单次聚合 + llm_usage 单次聚合 + 标量计数单次汇总）。
     * 当单测仅打桩旧单列查询方法导致新聚合方法返回 null 时，自动回退旧方法保持完全向后兼容。
     */
    private Mono<AdminOverviewResponse> loadOverviewFresh() {
        return Mono.fromCallable(() -> {
            AdminMapper.TraceOverviewAggregate traceAgg = adminMapper.aggregateTraceOverview();
            long totalRequests;
            long successfulRequests;
            double avgLatencyMs;
            double p95LatencyMs;
            if (traceAgg != null) {
                totalRequests = traceAgg.getTotalRequests();
                successfulRequests = traceAgg.getSuccessfulRequests();
                avgLatencyMs = traceAgg.getAverageLatencyMs();
                p95LatencyMs = traceAgg.getP95LatencyMs();
            } else {
                totalRequests = adminMapper.countRequests();
                successfulRequests = adminMapper.countSuccessfulRequests();
                avgLatencyMs = adminMapper.averageLatencyMs();
                p95LatencyMs = adminMapper.p95LatencyMs();
            }
            double successRate = totalRequests == 0
                    ? 0
                    : (double) successfulRequests / totalRequests * 100;

            LlmUsageMapper.UsageAggregate llmAgg = fetchGlobalLlmStatsSync();
            long llmTotalTokens;
            long llmPromptTokens;
            long llmCompletionTokens;
            long llmCachedTokens;
            long llmActualTokens;
            long llmEstimatedTokens;
            if (llmAgg != null) {
                llmTotalTokens = llmAgg.getTotalTokens();
                llmPromptTokens = llmAgg.getPromptTokens();
                llmCompletionTokens = llmAgg.getCompletionTokens();
                llmCachedTokens = llmAgg.getCachedTokens();
                llmActualTokens = llmAgg.getActualTokens();
                llmEstimatedTokens = llmAgg.getEstimatedTokens();
            } else {
                llmTotalTokens = adminMapper.sumTokens();
                llmPromptTokens = adminMapper.sumLlmPromptTokens();
                llmCompletionTokens = adminMapper.sumLlmCompletionTokens();
                llmCachedTokens = adminMapper.sumLlmCachedTokens();
                llmActualTokens = adminMapper.sumActualLlmTokens();
                llmEstimatedTokens = adminMapper.sumEstimatedLlmTokens();
            }

            AdminMapper.OverviewCountsAggregate counts = adminMapper.aggregateOverviewCounts();
            long totalUsers;
            long errorCount;
            long feedbackCount;
            long embeddingTokens;
            if (counts != null) {
                totalUsers = counts.getTotalUsers();
                errorCount = counts.getErrorCount();
                feedbackCount = counts.getFeedbackCount();
                embeddingTokens = counts.getEmbeddingTokens();
            } else {
                totalUsers = adminMapper.countUsers();
                errorCount = adminMapper.countErrors();
                feedbackCount = adminMapper.countFeedback();
                embeddingTokens = adminMapper.sumEmbeddingTokens();
            }

            return new AdminOverviewResponse(
                    totalUsers,
                    llmTotalTokens,
                    totalRequests,
                    successfulRequests,
                    successRate,
                    avgLatencyMs,
                    p95LatencyMs,
                    errorCount,
                    feedbackCount,
                    llmTotalTokens,
                    llmPromptTokens,
                    llmCompletionTokens,
                    llmCachedTokens,
                    llmActualTokens,
                    llmEstimatedTokens,
                    embeddingTokens);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private LlmUsageMapper.UsageAggregate fetchGlobalLlmStatsSync() {
        if (llmUsageMapper != null) {
            return llmUsageMapper.sumGlobalStats();
        }
        if (llmUsageService != null) {
            return llmUsageService.getGlobalStatsSync();
        }
        return null;
    }

    /**
     * 获取独立拆解的 LLM 与 Embedding Token 账单统计（区分真实 vs 估算、按 module 拆解）。
     */
    public Mono<AdminTokenUsageResponse> getTokenUsageSummary() {
        if (reactiveCacheClient != null) {
            return reactiveCacheClient.getOrLoad(
                    CACHE_KEY_TOKEN_USAGE,
                    AdminTokenUsageResponse.class,
                    OVERVIEW_CACHE_TTL,
                    this::loadTokenUsageSummaryFresh);
        }
        return loadTokenUsageSummaryFresh();
    }

    private Mono<AdminTokenUsageResponse> loadTokenUsageSummaryFresh() {
        Mono<LlmUsageService.UsageOverview> llmMono = llmUsageService != null
                ? llmUsageService.getGlobalSummary()
                : Mono.fromCallable(() -> {
                    LlmUsageMapper.UsageAggregate agg = llmUsageMapper != null
                            ? llmUsageMapper.sumGlobalStats()
                            : null;
                    if (agg != null) {
                        return new LlmUsageService.UsageOverview(
                                agg.getCallCount(),
                                agg.getPromptTokens(),
                                agg.getCompletionTokens(),
                                agg.getTotalTokens(),
                                agg.getCachedTokens(),
                                agg.getActualTokens(),
                                agg.getEstimatedTokens(),
                                agg.getActualCalls(),
                                agg.getEstimatedCalls(),
                                List.of());
                    }
                    return new LlmUsageService.UsageOverview(
                            0L,
                            adminMapper.sumLlmPromptTokens(),
                            adminMapper.sumLlmCompletionTokens(),
                            adminMapper.sumTokens(),
                            adminMapper.sumLlmCachedTokens(),
                            adminMapper.sumActualLlmTokens(),
                            adminMapper.sumEstimatedLlmTokens(),
                            0L,
                            0L,
                            List.of());
                }).subscribeOn(Schedulers.boundedElastic());

        Mono<Long> embeddingMono = Mono.fromCallable(adminMapper::sumEmbeddingTokens)
                .subscribeOn(Schedulers.boundedElastic());

        return Mono.zip(llmMono, embeddingMono)
                .map(tuple -> {
                    LlmUsageService.UsageOverview llm = tuple.getT1();
                    long embeddingTokens = tuple.getT2();
                    return new AdminTokenUsageResponse(
                            llm.getTotalTokens(),
                            llm.getTotalTokens(),
                            llm.getPromptTokens(),
                            llm.getCompletionTokens(),
                            llm.getCachedTokens(),
                            llm.getActualTokens(),
                            llm.getEstimatedTokens(),
                            llm.getCallCount(),
                            llm.getActualCalls(),
                            llm.getEstimatedCalls(),
                            embeddingTokens,
                            llm.getByModule());
                });
    }

    public Mono<List<AdminErrorResponse>> listErrors(int limit) {
        return Mono.fromCallable(() -> adminMapper.listErrors(normalizeLimit(limit)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 按可选归档状态返回最近错误列表（向后兼容 GET /api/admin/errors） */
    public Mono<List<AdminErrorResponse>> listErrors(int limit, String archivedStatus) {
        int safeLimit = normalizeLimit(limit);
        String normalizedArchived = normalizeArchivedStatus(archivedStatus);
        if ("active".equals(normalizedArchived)) {
            return listErrors(safeLimit);
        }
        return Mono.fromCallable(() -> adminMapper.listErrorsFiltered(
                        normalizedArchived, null, null, null, null, safeLimit, 0))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 分页 + 多条件筛选错误列表（默认仅展示待处理 archived=false 错误） */
    public Mono<AdminPageResponse<AdminErrorResponse>> getErrorsPage(
            String archivedStatus,
            String source,
            String errorType,
            String keyword,
            String requestId,
            int page,
            int size) {
        return Mono.fromCallable(() -> {
            int normalizedSize = normalizePageSize(size);
            int requestedPage = Math.max(page, 1);
            String normalizedArchived = normalizeArchivedStatus(archivedStatus);
            String normalizedSource = normalizeErrorSource(source);
            String normalizedErrorType = normalizeBlankToNull(errorType);
            String normalizedRequestId = normalizeBlankToNull(requestId);
            String keywordPattern = buildIlikePattern(keyword);

            long total = adminMapper.countErrorsFiltered(
                    normalizedArchived, normalizedSource, normalizedErrorType, keywordPattern, normalizedRequestId);
            int totalPages = total == 0
                    ? 0
                    : (int) ((total + normalizedSize - 1) / normalizedSize);
            int actualPage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
            int offset = (actualPage - 1) * normalizedSize;
            List<AdminErrorResponse> items = adminMapper.listErrorsFiltered(
                    normalizedArchived,
                    normalizedSource,
                    normalizedErrorType,
                    keywordPattern,
                    normalizedRequestId,
                    normalizedSize,
                    offset);
            return new AdminPageResponse<>(
                    items,
                    actualPage,
                    normalizedSize,
                    total,
                    totalPages,
                    totalPages > 0 && actualPage < totalPages,
                    actualPage > 1);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 单条错误归档或恢复为待处理，成功后立即失效概览缓存以刷新待处理错误计数 */
    public Mono<AdminErrorResponse> archiveError(UUID id, boolean archived, UUID adminUserId, String note) {
        if (id == null) {
            return Mono.error(new IllegalArgumentException("错误记录 ID 不能为空"));
        }
        String safeNote = archived ? sanitizeArchiveNote(note) : null;
        String adminIdStr = adminUserId != null ? adminUserId.toString() : null;
        return Mono.fromCallable(() -> {
                    int updated = adminMapper.archiveErrorById(id.toString(), archived, adminIdStr, safeNote);
                    if (updated <= 0) {
                        return null;
                    }
                    AdminErrorResponse refreshed = adminMapper.findErrorById(id.toString());
                    if (refreshed != null) {
                        return refreshed;
                    }
                    AdminErrorResponse fallback = new AdminErrorResponse();
                    fallback.setId(id);
                    fallback.setArchived(archived);
                    fallback.setArchivedBy(archived ? adminUserId : null);
                    fallback.setArchiveNote(safeNote);
                    return fallback;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(resp -> evictOverviewCache().thenReturn(resp));
    }

    /** 批量归档未处理错误（支持勾选 ids 或按 before + source 一键归档），成功后失效概览缓存 */
    public Mono<Integer> batchArchiveErrors(BatchArchiveErrorsRequest req, UUID adminUserId) {
        if (req == null) {
            return Mono.error(new IllegalArgumentException("批量归档参数不能为空"));
        }
        List<String> idStrings = req.getIds() == null
                ? List.of()
                : req.getIds().stream()
                        .filter(Objects::nonNull)
                        .map(UUID::toString)
                        .distinct()
                        .limit(200)
                        .toList();
        Instant before = req.getBefore();
        if (idStrings.isEmpty() && before == null) {
            return Mono.error(new IllegalArgumentException("请至少指定要归档的错误 ID 列表或时间阈值 before"));
        }
        String normalizedSource = normalizeErrorSource(req.getSource());
        String safeNote = sanitizeArchiveNote(req.getNote());
        String adminIdStr = adminUserId != null ? adminUserId.toString() : null;
        return Mono.fromCallable(() -> adminMapper.batchArchiveErrors(
                        idStrings.isEmpty() ? null : idStrings,
                        before,
                        normalizedSource,
                        adminIdStr,
                        safeNote))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(count -> {
                    int safeCount = count != null ? count : 0;
                    return safeCount > 0
                            ? evictOverviewCache().thenReturn(safeCount)
                            : Mono.just(0);
                });
    }

    private Mono<Void> evictOverviewCache() {
        if (reactiveCacheClient == null) {
            return Mono.empty();
        }
        Mono<Void> evictMono = reactiveCacheClient.evict(CACHE_KEY_OVERVIEW);
        return evictMono != null ? evictMono.onErrorResume(ex -> Mono.empty()) : Mono.empty();
    }

    private String normalizeArchivedStatus(String status) {
        if (status == null || status.isBlank()) {
            return "active";
        }
        return switch (status.trim().toLowerCase()) {
            case "archived", "true" -> "archived";
            case "all" -> "all";
            case "active", "false" -> "active";
            default -> "active";
        };
    }

    private String normalizeErrorSource(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        String trimmed = source.trim().toUpperCase();
        if ("ALL".equals(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private String normalizeBlankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private String sanitizeArchiveNote(String note) {
        if (note == null || note.isBlank()) {
            return null;
        }
        String trimmed = note.trim();
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    public Mono<AdminPageResponse<AdminRequestTraceResponse>> listTraces(int page, int size) {
        return listTraces(page, size, null, null, 1000);
    }

    /**
     * 支持按异常/慢请求/AI核心接口及关键词过滤的请求追踪分页查询。
     */
    public Mono<AdminPageResponse<AdminRequestTraceResponse>> listTraces(
            int page, int size, String filter, String keyword, int slowThresholdMs) {
        return Mono.fromCallable(() -> {
            int normalizedSize = normalizePageSize(size);
            int requestedPage = Math.max(page, 1);
            String normalizedFilter = normalizeTraceFilter(filter);
            String keywordPattern = buildIlikePattern(keyword);
            int safeSlowMs = Math.max(100, Math.min(slowThresholdMs, 600_000));

            boolean unfiltered = normalizedFilter == null && keywordPattern == null;
            long total = unfiltered
                    ? adminMapper.countTraces()
                    : adminMapper.countTracesFiltered(normalizedFilter, safeSlowMs, keywordPattern);
            int totalPages = total == 0
                    ? 0
                    : (int) ((total + normalizedSize - 1) / normalizedSize);
            int actualPage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
            int offset = (actualPage - 1) * normalizedSize;
            List<AdminRequestTraceResponse> items = unfiltered
                    ? adminMapper.listTraces(offset, normalizedSize)
                    : adminMapper.listTracesFiltered(
                            normalizedFilter, safeSlowMs, keywordPattern, offset, normalizedSize);
            return new AdminPageResponse<>(
                    items,
                    actualPage,
                    normalizedSize,
                    total,
                    totalPages,
                    totalPages > 0 && actualPage < totalPages,
                    actualPage > 1);
        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String normalizeTraceFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return null;
        }
        String normalized = filter.trim().toLowerCase();
        return switch (normalized) {
            case "issues", "error", "slow", "ai" -> normalized;
            default -> null;
        };
    }

    private String buildIlikePattern(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String escaped = keyword.trim()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    /** 错误详情（含完整堆栈） */
    public Mono<AdminErrorResponse> getError(String id) {
        return Mono.fromCallable(() -> adminMapper.findErrorById(id))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 按 requestId 过滤错误列表 */
    public Mono<List<AdminErrorResponse>> listErrorsByRequestId(String requestId) {
        return Mono.fromCallable(() -> adminMapper.listErrorsByRequestId(requestId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** requestId 对应的请求链路（trace + spans） */
    public Mono<AdminTraceDetailResponse> getTraceDetail(String requestId) {
        return Mono.fromCallable(() -> {
                    AdminTraceDetailResponse detail = new AdminTraceDetailResponse();
                    detail.setTrace(adminMapper.findTraceByRequestId(requestId));
                    detail.setSpans(adminMapper.listSpansByRequestId(requestId));
                    return detail;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 用户列表（分页，含活跃时间与用量聚合） */
    public Mono<AdminPageResponse<AdminUserResponse>> listUsers(int page, int size) {
        return listUsers(page, size, null);
    }

    /** 用户列表（分页 + 可选邮箱/昵称/ID 关键词筛选，含活跃时间与用量聚合） */
    public Mono<AdminPageResponse<AdminUserResponse>> listUsers(int page, int size, String keyword) {
        return Mono.fromCallable(() -> {
                    int normalizedSize = normalizePageSize(size);
                    int requestedPage = Math.max(page, 1);
                    String keywordPattern = buildIlikePattern(keyword);
                    boolean unfiltered = keywordPattern == null;
                    long total = unfiltered
                            ? adminMapper.countUsersForPage()
                            : adminMapper.countUsersFiltered(keywordPattern);
                    int totalPages = total == 0
                            ? 0
                            : (int) ((total + normalizedSize - 1) / normalizedSize);
                    int actualPage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
                    int offset = (actualPage - 1) * normalizedSize;
                    List<AdminUserResponse> items = unfiltered
                            ? adminMapper.listUsers(offset, normalizedSize)
                            : adminMapper.listUsersFiltered(keywordPattern, offset, normalizedSize);
                    return new AdminPageResponse<>(
                            items,
                            actualPage,
                            normalizedSize,
                            total,
                            totalPages,
                            totalPages > 0 && actualPage < totalPages,
                            actualPage > 1);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 反馈分页；status 传 null 或空 = 不筛选 */
    public Mono<AdminPageResponse<AdminFeedbackResponse>> listFeedbackPage(int page, int size, String status) {
        return Mono.fromCallable(() -> {
                    String normalizedStatus = (status == null || status.isBlank()) ? null : status;
                    int normalizedSize = normalizePageSize(size);
                    int requestedPage = Math.max(page, 1);
                    long total = adminMapper.countFeedbackByStatus(normalizedStatus);
                    int totalPages = total == 0
                            ? 0
                            : (int) ((total + normalizedSize - 1) / normalizedSize);
                    int actualPage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
                    int offset = (actualPage - 1) * normalizedSize;
                    return new AdminPageResponse<>(
                            adminMapper.listFeedbackPage(normalizedStatus, offset, normalizedSize),
                            actualPage,
                            normalizedSize,
                            total,
                            totalPages,
                            totalPages > 0 && actualPage < totalPages,
                            actualPage > 1);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 反馈状态流转；返回更新行数（0 = 反馈不存在） */
    public Mono<Integer> updateFeedbackStatus(String id, String status) {
        return Mono.fromCallable(() -> adminMapper.updateFeedbackStatus(id, status))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private int normalizeLimit(int limit) {
        return Math.max(1, Math.min(limit, 200));
    }

    private int normalizePageSize(int size) {
        return Math.max(1, Math.min(size, 100));
    }

    /**
     * 开发者后台 Token 账单拆解响应（LLM 与 Embedding 彻底分离，保留 totalTokens 兼容字段）。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminTokenUsageResponse {
        private long totalTokens;
        private long llmTokens;
        private long promptTokens;
        private long completionTokens;
        private long cachedTokens;
        private long actualTokens;
        private long estimatedTokens;
        private long callCount;
        private long actualCalls;
        private long estimatedCalls;
        private long embeddingTokens;
        private List<LlmUsageService.ModuleUsageSummary> byModule;
    }
}
