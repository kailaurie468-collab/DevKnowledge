package com.devknowledge.service;

import com.devknowledge.dto.AdminErrorResponse;
import com.devknowledge.dto.AdminFeedbackResponse;
import com.devknowledge.dto.AdminOverviewResponse;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AdminRequestTraceResponse;
import com.devknowledge.dto.AdminTraceDetailResponse;
import com.devknowledge.dto.AdminUserResponse;
import com.devknowledge.mapper.AdminMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/**
 * 开发者后台查询服务。
 * 所有查询均在 boundedElastic 执行，避免阻塞 WebFlux EventLoop。
 */
@Service
public class AdminService {

    private final AdminMapper adminMapper;
    private final LlmUsageService llmUsageService;

    public AdminService(AdminMapper adminMapper) {
        this(adminMapper, null);
    }

    @Autowired
    public AdminService(AdminMapper adminMapper, LlmUsageService llmUsageService) {
        this.adminMapper = adminMapper;
        this.llmUsageService = llmUsageService;
    }

    public Mono<AdminOverviewResponse> getOverview() {
        return Mono.fromCallable(() -> {
            long totalRequests = adminMapper.countRequests();
            long successfulRequests = adminMapper.countSuccessfulRequests();
            double successRate = totalRequests == 0
                    ? 0
                    : (double) successfulRequests / totalRequests * 100;

            long llmTotalTokens = adminMapper.sumTokens();
            long llmPromptTokens = adminMapper.sumLlmPromptTokens();
            long llmCompletionTokens = adminMapper.sumLlmCompletionTokens();
            long llmCachedTokens = adminMapper.sumLlmCachedTokens();
            long llmActualTokens = adminMapper.sumActualLlmTokens();
            long llmEstimatedTokens = adminMapper.sumEstimatedLlmTokens();
            long embeddingTokens = adminMapper.sumEmbeddingTokens();

            return new AdminOverviewResponse(
                    adminMapper.countUsers(),
                    llmTotalTokens,
                    totalRequests,
                    successfulRequests,
                    successRate,
                    adminMapper.averageLatencyMs(),
                    adminMapper.p95LatencyMs(),
                    adminMapper.countErrors(),
                    adminMapper.countFeedback(),
                    llmTotalTokens,
                    llmPromptTokens,
                    llmCompletionTokens,
                    llmCachedTokens,
                    llmActualTokens,
                    llmEstimatedTokens,
                    embeddingTokens);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取独立拆解的 LLM 与 Embedding Token 账单统计（区分真实 vs 估算、按 module 拆解）。
     */
    public Mono<AdminTokenUsageResponse> getTokenUsageSummary() {
        Mono<LlmUsageService.UsageOverview> llmMono = llmUsageService != null
                ? llmUsageService.getGlobalSummary()
                : Mono.fromCallable(() -> new LlmUsageService.UsageOverview(
                        0L,
                        adminMapper.sumLlmPromptTokens(),
                        adminMapper.sumLlmCompletionTokens(),
                        adminMapper.sumTokens(),
                        adminMapper.sumLlmCachedTokens(),
                        adminMapper.sumActualLlmTokens(),
                        adminMapper.sumEstimatedLlmTokens(),
                        0L,
                        0L,
                        List.of())).subscribeOn(Schedulers.boundedElastic());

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
        return Mono.fromCallable(() -> {
                    int normalizedSize = normalizePageSize(size);
                    int requestedPage = Math.max(page, 1);
                    long total = adminMapper.countUsersForPage();
                    int totalPages = total == 0
                            ? 0
                            : (int) ((total + normalizedSize - 1) / normalizedSize);
                    int actualPage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
                    int offset = (actualPage - 1) * normalizedSize;
                    return new AdminPageResponse<>(
                            adminMapper.listUsers(offset, normalizedSize),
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
