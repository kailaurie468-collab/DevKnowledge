package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.EvalFeedbackRequest;
import com.devknowledge.dto.EvalInboxPageResponse;
import com.devknowledge.dto.EvalInboxTriageRequest;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.EvalBadcaseInboxMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.EvalBadcaseInbox;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 线上评测反馈、弱信号脱敏入箱与 Admin 评测收件箱流转/JSONL 导出服务。
 * 所有 MyBatis Plus 数据库操作均包装在 Schedulers.boundedElastic()，严禁阻塞 Netty EventLoop。
 */
@Service
public class EvalBadcaseService {

    private static final Logger log = LoggerFactory.getLogger(EvalBadcaseService.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().findAndRegisterModules();

    public static final double LOW_RERANK_THRESHOLD = 0.25;
    public static final double LOW_AVG_SIMILARITY_THRESHOLD = 0.40;
    public static final int HIGH_TOOL_CALL_THRESHOLD = 3;
    private static final long CLARIFY_REFUSE_DEDUP_WINDOW_SECONDS = 600L;

    private static final int MAX_QUERY_LENGTH = 4000;
    private static final int MAX_ANSWER_LENGTH = 16000;
    private static final int MAX_REFERENCE_ANSWER_LENGTH = 8000;
    private static final int MAX_SHORT_TEXT_LENGTH = 1000;

    private static final String SOURCE_USER_THUMBS_UP = "user_thumbs_up";
    private static final Set<String> ALLOWED_RATINGS = Set.of("thumbs_up", "thumbs_down");
    private static final Set<String> ALLOWED_USER_REASONS = Set.of("missed_doc", "hallucination", "code_error", "other");
    private static final Set<String> ALLOWED_ATTRIBUTION_TAGS = Set.of(
            "chunking", "tokenization", "rerank", "routing", "prompt", "missing_doc", "other"
    );
    private static final Set<String> ALLOWED_STATUSES = Set.of("pending", "triaged", "exported", "dismissed");
    private static final Set<String> ALLOWED_TRIAGE_STATUSES = Set.of("pending", "triaged", "dismissed");

    // 在复用 SensitiveDataSanitizer 的基础上补充 API Key、邮箱、手机号与内网 IP 脱敏
    private static final Pattern API_KEY_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_-])("
                    + "sk-[A-Za-z0-9_-]{16,}"
                    + "|AKIA[0-9A-Z]{16}"
                    + "|gh[pousr]_[A-Za-z0-9]{20,}"
                    + "|AIza[0-9A-Za-z_-]{20,}"
                    + "|xox[baprs]-[A-Za-z0-9-]{16,}"
                    + ")"
    );
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(?![A-Za-z0-9-])"
    );
    private static final Pattern CN_PHONE_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_-])(?:\\+?86[-\\s]?)?1[3-9]\\d[-\\s]?\\d{4}[-\\s]?\\d{4}(?!\\d)"
    );
    private static final Pattern INTL_PHONE_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_-])\\+(?!86(?:[-\\s]|$))\\d{1,3}[-\\s]?\\d{2,4}[-\\s]?\\d{3,4}[-\\s]?\\d{3,4}(?!\\d)"
    );
    private static final Pattern PRIVATE_IP_PATTERN = Pattern.compile(
            "(?<![\\d.])(?:"
                    + "10(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}"
                    + "|127(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}"
                    + "|192\\.168(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){2}"
                    + "|172\\.(?:1[6-9]|2\\d|3[0-1])(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){2}"
                    + ")(?::\\d{1,5})?(?![\\d.])"
    );

    private final EvalBadcaseInboxMapper inboxMapper;
    private final DemoMapper demoMapper;
    private final boolean baseWeakSignalCaptureEnabled;
    private volatile boolean weakSignalCaptureEnabled;
    private volatile RuntimeConfigReader configReader;

    @Autowired
    public EvalBadcaseService(
            EvalBadcaseInboxMapper inboxMapper,
            DemoMapper demoMapper,
            @Value("${app.eval.weak-signal-capture-enabled:true}") boolean weakSignalCaptureEnabled) {
        this.inboxMapper = inboxMapper;
        this.demoMapper = demoMapper;
        this.baseWeakSignalCaptureEnabled = weakSignalCaptureEnabled;
        this.weakSignalCaptureEnabled = weakSignalCaptureEnabled;
    }

    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader configReader) {
        this.configReader = configReader;
        if (configReader != null) {
            refreshFromConfig();
            configReader.registerListener("eval.", this::refreshFromConfig);
        }
    }

    /**
     * 从动态运行配置中心刷新线上弱信号采集开关。
     */
    public void refreshFromConfig() {
        RuntimeConfigReader reader = this.configReader;
        if (reader == null) {
            return;
        }
        this.weakSignalCaptureEnabled = reader.getBoolean(
                "eval.weak_signal_capture_enabled", this.baseWeakSignalCaptureEnabled);
    }

    public boolean isWeakSignalCaptureEnabled() {
        return this.weakSignalCaptureEnabled;
    }

    /**
     * 提交登录用户对本人 Demo 的点赞/点踩评测反馈。
     * 强制校验 demo.userId == currentUserId，并将 query / answer / comment 全面脱敏后入箱。
     */
    public Mono<EvalBadcaseInbox> submitUserFeedback(UUID userId, EvalFeedbackRequest req) {
        return Mono.fromCallable(() -> submitUserFeedbackSync(userId, req))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private EvalBadcaseInbox submitUserFeedbackSync(UUID userId, EvalFeedbackRequest req) {
        if (userId == null) {
            throw new AccessDeniedException("未登录或登录已过期");
        }
        if (req == null || req.getDemoId() == null) {
            throw new IllegalArgumentException("demoId 不能为空");
        }
        String rating = normalizeLower(req.getRating());
        if (rating == null || !ALLOWED_RATINGS.contains(rating)) {
            throw new IllegalArgumentException("rating 仅允许 thumbs_up / thumbs_down");
        }
        String reasonTag = normalizeLower(req.getReasonTag());
        if (reasonTag != null && !ALLOWED_USER_REASONS.contains(reasonTag)) {
            throw new IllegalArgumentException("reasonTag 仅允许 missed_doc / hallucination / code_error / other");
        }

        Demo demo = demoMapper.selectById(req.getDemoId());
        if (demo == null) {
            throw new NoSuchElementException("Demo 不存在");
        }
        // 多租户隔离：严格禁止对他人 Demo 或无归属 Demo 提交反馈
        if (demo.getUserId() == null || !demo.getUserId().equals(userId)) {
            throw new AccessDeniedException("无权对该 Demo 提交评测反馈");
        }

        String rawAnswer = combineDemoAnswer(demo);
        Map<String, Object> kbScope = new LinkedHashMap<>();
        kbScope.put("docs", List.of());
        kbScope.put("language", normalizeScopeLanguage(demo.getLanguage()));

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("rating", rating);
        if (demo.getTokensUsed() != null) {
            metrics.put("tokensUsed", demo.getTokensUsed());
        }
        if (demo.getModelVersion() != null && !demo.getModelVersion().isBlank()) {
            metrics.put("modelVersion", demo.getModelVersion());
        }
        if (req.getComment() != null && !req.getComment().isBlank()) {
            metrics.put("userComment", sanitizeForEval(req.getComment(), MAX_SHORT_TEXT_LENGTH));
        }

        Instant now = Instant.now();
        EvalBadcaseInbox record = new EvalBadcaseInbox();
        record.setId(UUID.randomUUID());
        record.setUserId(userId);
        record.setKbId(req.getKbId());
        record.setDemoId(demo.getId());
        record.setRequestId(trimToMax(req.getRequestId(), 64));
        record.setSourceType("thumbs_up".equals(rating) ? "user_thumbs_up" : "user_thumbs_down");
        record.setAnonymizedQuery(nonBlankOrDefault(sanitizeForEval(demo.getPrompt(), MAX_QUERY_LENGTH), "[REDACTED_QUERY]"));
        record.setAnonymizedAnswer(sanitizeForEval(rawAnswer, MAX_ANSWER_LENGTH));
        record.setKbScopeJson(kbScope);
        record.setRetrievedChunksJson(new ArrayList<>());
        record.setToolTrajectoryJson(new ArrayList<>());
        record.setMetricsJson(metrics);
        record.setUserReason(reasonTag);
        record.setExpectedSourcesJson(new ArrayList<>());
        record.setConsentForEval(Boolean.TRUE.equals(req.getConsentForEval()));
        record.setStatus("pending");
        record.setCreatedAt(now);
        record.setUpdatedAt(now);

        inboxMapper.insert(record);
        return record;
    }

    /**
     * 异步非阻塞检测并捕获线上弱信号，异常静默兜底绝不影响主链路。
     */
    public void captureWeakSignalAsync(WeakSignalCommand cmd) {
        if (!weakSignalCaptureEnabled || cmd == null || cmd.getUserId() == null) {
            return;
        }
        List<String> triggered = detectWeakSignals(cmd);
        if (triggered.isEmpty()) {
            return;
        }
        Mono.fromRunnable(() -> persistWeakSignalSync(cmd, triggered))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    log.warn("弱信号评测入箱失败（已静默降级）: source={}, err={}", triggered.get(0), e.getMessage());
                    return Mono.empty();
                })
                .subscribe();
    }

    /**
     * 检测 6 类线上弱信号并返回命中的信号名列表（按严重度排序，首位作为 source_type）。
     */
    public List<String> detectWeakSignals(WeakSignalCommand cmd) {
        List<String> signals = new ArrayList<>();
        if (cmd == null) {
            return signals;
        }
        if (Boolean.TRUE.equals(cmd.getErrorTerminated())) {
            signals.add("error_terminated");
        }
        if (Boolean.TRUE.equals(cmd.getRouterClarifyRefuse())) {
            signals.add("route_clarify_refuse");
        }
        if (Boolean.TRUE.equals(cmd.getRerankUsed())
                && cmd.getMaxRerankScore() != null
                && cmd.getMaxRerankScore() < LOW_RERANK_THRESHOLD) {
            signals.add("low_rerank");
        }
        if (cmd.getBm25Count() != null
                && cmd.getBm25Count() == 0
                && cmd.getAvgSimilarity() != null
                && cmd.getAvgSimilarity() < LOW_AVG_SIMILARITY_THRESHOLD) {
            signals.add("zero_bm25");
        }
        if (cmd.getToolCallCount() != null && cmd.getToolCallCount() >= HIGH_TOOL_CALL_THRESHOLD) {
            signals.add("tool_loop");
        }
        if (Boolean.TRUE.equals(cmd.getRouterGrayZone())) {
            signals.add("route_fallback");
        }
        return signals;
    }

    private void persistWeakSignalSync(WeakSignalCommand cmd, List<String> triggeredSignals) {
        String sourceType = triggeredSignals.get(0);
        String anonymizedQuery = nonBlankOrDefault(sanitizeForEval(cmd.getQuery(), MAX_QUERY_LENGTH), "[REDACTED_QUERY]");

        // 路由澄清/拒答短窗去重：同用户 10 分钟内重复试探同一句仅记 1 条，避免刷屏
        if ("route_clarify_refuse".equals(sourceType) && cmd.getUserId() != null) {
            Instant windowStart = Instant.now().minusSeconds(CLARIFY_REFUSE_DEDUP_WINDOW_SECONDS);
            Long existing = inboxMapper.selectCount(new LambdaQueryWrapper<EvalBadcaseInbox>()
                    .eq(EvalBadcaseInbox::getUserId, cmd.getUserId())
                    .eq(EvalBadcaseInbox::getSourceType, "route_clarify_refuse")
                    .eq(EvalBadcaseInbox::getAnonymizedQuery, anonymizedQuery)
                    .ge(EvalBadcaseInbox::getCreatedAt, windowStart));
            if (existing != null && existing > 0) {
                log.debug("跳过短窗重复 route_clarify_refuse 入箱: userId={}", cmd.getUserId());
                return;
            }
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        if (cmd.getExtraMetrics() != null) {
            metrics.putAll(sanitizeMap(cmd.getExtraMetrics()));
        }
        metrics.put("triggeredSignals", triggeredSignals);
        if (cmd.getRerankUsed() != null) {
            metrics.put("rerankUsed", cmd.getRerankUsed());
        }
        if (cmd.getMaxRerankScore() != null) {
            metrics.put("maxRerankScore", cmd.getMaxRerankScore());
        }
        if (cmd.getBm25Count() != null) {
            metrics.put("bm25Count", cmd.getBm25Count());
        }
        if (cmd.getAvgSimilarity() != null) {
            metrics.put("avgSimilarity", cmd.getAvgSimilarity());
        }
        if (cmd.getToolCallCount() != null) {
            metrics.put("toolCallCount", cmd.getToolCallCount());
        }
        if (cmd.getRouterGrayZone() != null) {
            metrics.put("routerGrayZone", cmd.getRouterGrayZone());
        }
        if (cmd.getRouterClarifyRefuse() != null) {
            metrics.put("routerClarifyRefuse", cmd.getRouterClarifyRefuse());
        }
        if (cmd.getErrorTerminated() != null) {
            metrics.put("errorTerminated", cmd.getErrorTerminated());
        }

        Instant now = Instant.now();
        EvalBadcaseInbox record = new EvalBadcaseInbox();
        record.setId(UUID.randomUUID());
        record.setUserId(cmd.getUserId());
        record.setKbId(cmd.getKbId());
        record.setDemoId(cmd.getDemoId());
        record.setRequestId(trimToMax(cmd.getRequestId(), 64));
        record.setSourceType(sourceType);
        record.setAnonymizedQuery(anonymizedQuery);
        record.setAnonymizedAnswer(sanitizeForEval(cmd.getAnswer(), MAX_ANSWER_LENGTH));
        record.setKbScopeJson(cmd.getKbScope() != null ? sanitizeMap(cmd.getKbScope()) : new LinkedHashMap<>());
        record.setRetrievedChunksJson(cmd.getRetrievedChunks() != null ? sanitizeList(cmd.getRetrievedChunks()) : new ArrayList<>());
        record.setToolTrajectoryJson(cmd.getToolTrajectory() != null ? sanitizeList(cmd.getToolTrajectory()) : new ArrayList<>());
        record.setMetricsJson(metrics);
        record.setExpectedSourcesJson(new ArrayList<>());
        // 自动采集弱信号默认未获用户公开授权，导出前必须经管理员显式归因脱敏
        record.setConsentForEval(false);
        record.setStatus("pending");
        record.setCreatedAt(now);
        record.setUpdatedAt(now);

        inboxMapper.insert(record);
    }

    /**
     * 分页查询评测收件箱（支持按 status / sourceType 筛选）。
     */
    public Mono<EvalInboxPageResponse> listInbox(String status, String sourceType, int page, int size) {
        return listInbox(status, sourceType, false, page, size);
    }

    /**
     * 分页查询评测收件箱（支持按 status / sourceType / excludePositive 筛选）。
     * 当 {@code excludePositive} 为 true 且未显式指定 {@code sourceType=user_thumbs_up} 时，
     * 自动排除用户正向点赞记录，避免污染异常待归因队列。
     */
    public Mono<EvalInboxPageResponse> listInbox(String status, String sourceType, boolean excludePositive, int page, int size) {
        return Mono.fromCallable(() -> {
            String normalizedStatus = normalizeLower(status);
            if (normalizedStatus != null && !ALLOWED_STATUSES.contains(normalizedStatus)) {
                throw new IllegalArgumentException("status 仅允许 pending / triaged / exported / dismissed");
            }
            String normalizedSource = trimToNull(sourceType);

            int normalizedSize = Math.max(1, Math.min(size, 100));
            int requestedPage = Math.max(page, 1);

            LambdaQueryWrapper<EvalBadcaseInbox> countWrapper = buildListWrapper(normalizedStatus, normalizedSource, excludePositive);
            long total = inboxMapper.selectCount(countWrapper);
            int totalPages = total == 0 ? 0 : (int) ((total + normalizedSize - 1) / normalizedSize);
            int actualPage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
            int offset = (actualPage - 1) * normalizedSize;

            LambdaQueryWrapper<EvalBadcaseInbox> pageWrapper = buildListWrapper(normalizedStatus, normalizedSource, excludePositive)
                    .orderByDesc(EvalBadcaseInbox::getCreatedAt)
                    .last("LIMIT " + normalizedSize + " OFFSET " + offset);
            List<EvalBadcaseInbox> items = inboxMapper.selectList(pageWrapper);

            return new EvalInboxPageResponse(
                    items != null ? items : List.of(),
                    actualPage,
                    normalizedSize,
                    total,
                    totalPages,
                    totalPages > 0 && actualPage < totalPages,
                    actualPage > 1
            );
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员归因打标并更新 expected_sources_json / reference_answer / status。
     */
    public Mono<EvalBadcaseInbox> triageItem(UUID id, EvalInboxTriageRequest req) {
        return Mono.fromCallable(() -> {
            if (id == null) {
                throw new IllegalArgumentException("id 不能为空");
            }
            if (req == null) {
                throw new IllegalArgumentException("请求体不能为空");
            }
            EvalBadcaseInbox existing = inboxMapper.selectById(id);
            if (existing == null) {
                throw new NoSuchElementException("评测收件箱记录不存在");
            }

            if (SOURCE_USER_THUMBS_UP.equalsIgnoreCase(existing.getSourceType())) {
                // 正向点赞样本不涉及故障归因，清空可能遗留的故障归因标签
                existing.setAttributionTag(null);
            } else if (req.getAttributionTag() != null) {
                String tag = normalizeLower(req.getAttributionTag());
                if (tag != null && !ALLOWED_ATTRIBUTION_TAGS.contains(tag)) {
                    throw new IllegalArgumentException(
                            "attributionTag 仅允许 chunking / tokenization / rerank / routing / prompt / missing_doc / other");
                }
                existing.setAttributionTag(tag);
            }
            if (req.getExpectedSources() != null) {
                existing.setExpectedSourcesJson(new ArrayList<>(normalizeExpectedSources(req.getExpectedSources())));
            }
            if (req.getReferenceAnswer() != null) {
                existing.setReferenceAnswer(sanitizeForEval(req.getReferenceAnswer(), MAX_REFERENCE_ANSWER_LENGTH));
            }
            if (req.getStatus() != null) {
                String status = normalizeLower(req.getStatus());
                if (status != null && !ALLOWED_TRIAGE_STATUSES.contains(status)) {
                    throw new IllegalArgumentException("status 仅允许 pending / triaged / dismissed");
                }
                if (status != null) {
                    existing.setStatus(status);
                }
            }

            // 归因保存时再次确保查询与回答均已脱敏
            existing.setAnonymizedQuery(nonBlankOrDefault(
                    sanitizeForEval(existing.getAnonymizedQuery(), MAX_QUERY_LENGTH), "[REDACTED_QUERY]"));
            existing.setAnonymizedAnswer(sanitizeForEval(existing.getAnonymizedAnswer(), MAX_ANSWER_LENGTH));
            existing.setUpdatedAt(Instant.now());

            inboxMapper.updateById(existing);
            return existing;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 删除指定收件箱记录，返回是否实际删除。
     */
    public Mono<Boolean> deleteItem(UUID id) {
        return Mono.fromCallable(() -> {
            if (id == null) {
                throw new IllegalArgumentException("id 不能为空");
            }
            return inboxMapper.deleteById(id) > 0;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 将指定 ID（或全部 triaged 记录）导出为严格符合 eval-sample.schema.json 的 JSONL 字符串，
     * 并将其状态更新为 exported。
     * 隐私护栏：仅当 consentForEval == true 或管理员已显式归因（status == triaged 且 attributionTag 非空）时才允许导出。
     */
    public Mono<String> exportAsGoldenJsonl(List<UUID> ids) {
        return Mono.fromCallable(() -> {
            List<EvalBadcaseInbox> targets;
            boolean explicitSelection = ids != null && !ids.isEmpty();
            if (explicitSelection) {
                LambdaQueryWrapper<EvalBadcaseInbox> wrapper = new LambdaQueryWrapper<EvalBadcaseInbox>()
                        .in(EvalBadcaseInbox::getId, ids)
                        .orderByAsc(EvalBadcaseInbox::getCreatedAt);
                targets = inboxMapper.selectList(wrapper);
                if (targets == null || targets.isEmpty()) {
                    throw new NoSuchElementException("未找到指定的评测收件箱记录");
                }
                for (EvalBadcaseInbox item : targets) {
                    if (!isEligibleForExport(item)) {
                        throw new IllegalArgumentException(
                                "记录未获得用户评测授权且未经管理员归因脱敏，禁止导出: " + item.getId());
                    }
                }
            } else {
                LambdaQueryWrapper<EvalBadcaseInbox> wrapper = new LambdaQueryWrapper<EvalBadcaseInbox>()
                        .eq(EvalBadcaseInbox::getStatus, "triaged")
                        .orderByAsc(EvalBadcaseInbox::getCreatedAt);
                List<EvalBadcaseInbox> triaged = inboxMapper.selectList(wrapper);
                targets = new ArrayList<>();
                if (triaged != null) {
                    for (EvalBadcaseInbox item : triaged) {
                        if (isEligibleForExport(item)) {
                            targets.add(item);
                        }
                    }
                }
            }

            if (targets.isEmpty()) {
                return "";
            }

            StringBuilder jsonl = new StringBuilder();
            Instant now = Instant.now();
            for (EvalBadcaseInbox item : targets) {
                Map<String, Object> sample = toGoldenSample(item);
                try {
                    if (!jsonl.isEmpty()) {
                        jsonl.append('\n');
                    }
                    jsonl.append(OBJECT_MAPPER.writeValueAsString(sample));
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("导出评测样本 JSON 序列化失败: " + item.getId(), e);
                }
                item.setStatus("exported");
                item.setUpdatedAt(now);
                inboxMapper.updateById(item);
            }
            return jsonl.toString();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 综合脱敏：先复用 SensitiveDataSanitizer 剥离 Bearer 与 key/value 密钥，
     * 再补充独立 API Key、邮箱、手机号与内网 IP 脱敏。
     */
    public static String sanitizeForEval(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String sanitized = SensitiveDataSanitizer.sanitizeDetail(value);
        if (sanitized == null || sanitized.isBlank()) {
            return null;
        }
        sanitized = API_KEY_PATTERN.matcher(sanitized).replaceAll("[REDACTED_KEY]");
        sanitized = EMAIL_PATTERN.matcher(sanitized).replaceAll("[REDACTED_EMAIL]");
        sanitized = CN_PHONE_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PHONE]");
        sanitized = INTL_PHONE_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PHONE]");
        sanitized = PRIVATE_IP_PATTERN.matcher(sanitized).replaceAll("[REDACTED_IP]");
        sanitized = sanitized.trim();
        return sanitized.length() <= maxLength
                ? sanitized
                : sanitized.substring(0, maxLength) + "...";
    }

    private boolean isEligibleForExport(EvalBadcaseInbox item) {
        if (item == null || "dismissed".equalsIgnoreCase(item.getStatus())) {
            return false;
        }
        if (Boolean.TRUE.equals(item.getConsentForEval())) {
            return true;
        }
        boolean triagedOrExported = "triaged".equalsIgnoreCase(item.getStatus())
                || "exported".equalsIgnoreCase(item.getStatus());
        if (!triagedOrExported) {
            return false;
        }
        // 正向点赞样本本身并非故障，无需故障归因标签，经管理员确认收编（triaged/exported）后即可导出
        if (SOURCE_USER_THUMBS_UP.equalsIgnoreCase(item.getSourceType())) {
            return true;
        }
        return item.getAttributionTag() != null
                && !item.getAttributionTag().isBlank();
    }

    private Map<String, Object> toGoldenSample(EvalBadcaseInbox item) {
        List<Map<String, Object>> expectedSources = normalizeExpectedSources(item.getExpectedSourcesJson());
        boolean shouldAbstain = "missing_doc".equalsIgnoreCase(item.getAttributionTag()) || expectedSources.isEmpty();
        if (shouldAbstain) {
            expectedSources = List.of();
        }

        String scopeLanguage = resolveScopeLanguage(item.getKbScopeJson());
        String category = resolveCategory(item, shouldAbstain);
        String difficulty = resolveDifficulty(item);
        String sanitizedQuery = nonBlankOrDefault(
                sanitizeForEval(item.getAnonymizedQuery(), MAX_QUERY_LENGTH), "[REDACTED_QUERY]");
        String referenceAnswer = resolveReferenceAnswer(item, shouldAbstain);

        Map<String, Object> kbScope = new LinkedHashMap<>();
        kbScope.put("docs", resolveScopeDocs(item.getKbScopeJson(), expectedSources));
        kbScope.put("language", scopeLanguage);
        String framework = extractOptionalString(item.getKbScopeJson(), "framework");
        if (framework != null) {
            kbScope.put("framework", framework);
        }

        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("turn_index", 1);
        turn.put("user_query", sanitizedQuery);

        Map<String, Object> groundTruth = new LinkedHashMap<>();
        groundTruth.put("should_abstain", shouldAbstain);
        groundTruth.put("expected_sources", expectedSources);
        groundTruth.put("reference_answer", referenceAnswer);
        if ("code_generation".equals(category)) {
            String codeLang = mapToCodeExpectationLanguage(scopeLanguage);
            Map<String, Object> codeExpectations = new LinkedHashMap<>();
            codeExpectations.put("language", codeLang);
            codeExpectations.put("must_compile_or_parse", !"none".equals(codeLang));
            groundTruth.put("code_expectations", codeExpectations);
        }

        List<String> tags = buildSampleTags(item);
        String notes = buildSampleNotes(item);

        // 严格遵守 eval-sample.schema.json 的 additionalProperties: false
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("sample_id", buildSampleId(item.getId()));
        sample.put("version", "1.0");
        sample.put("category", category);
        sample.put("difficulty", difficulty);
        sample.put("source", "prod_badcase");
        sample.put("kb_scope", kbScope);
        sample.put("turns", List.of(turn));
        sample.put("ground_truth", groundTruth);
        sample.put("tags", tags);
        if (notes != null) {
            sample.put("notes", notes);
        }
        sample.put("created_by", "prod-eval-inbox");
        boolean triagedOrExported = "triaged".equalsIgnoreCase(item.getStatus())
                || "exported".equalsIgnoreCase(item.getStatus());
        boolean isPositive = SOURCE_USER_THUMBS_UP.equalsIgnoreCase(item.getSourceType());
        boolean adminTriaged = triagedOrExported
                && item.getAttributionTag() != null && !item.getAttributionTag().isBlank();
        String verifiedBy = isPositive && triagedOrExported
                ? "admin-curated-positive"
                : (adminTriaged ? "admin-triaged" : "user-consented");
        sample.put("verified_by", verifiedBy);
        return sample;
    }

    private String buildSampleId(UUID id) {
        String compact = (id != null ? id : UUID.randomUUID())
                .toString()
                .replace("-", "")
                .substring(0, 12)
                .toLowerCase(Locale.ROOT);
        return "dk-prod-" + compact;
    }

    private String resolveCategory(EvalBadcaseInbox item, boolean shouldAbstain) {
        if (shouldAbstain) {
            return "negative_abstention";
        }
        if ("code_error".equalsIgnoreCase(item.getUserReason())) {
            return "code_generation";
        }
        if ("tool_loop".equalsIgnoreCase(item.getSourceType())
                || (item.getToolTrajectoryJson() != null && item.getToolTrajectoryJson().size() >= 2)) {
            return "multi_turn_agentic";
        }
        return "single_hop_fact";
    }

    private String resolveDifficulty(EvalBadcaseInbox item) {
        if ("error_terminated".equalsIgnoreCase(item.getSourceType())
                || "tool_loop".equalsIgnoreCase(item.getSourceType())) {
            return "hard";
        }
        return "medium";
    }

    private String resolveReferenceAnswer(EvalBadcaseInbox item, boolean shouldAbstain) {
        String ref = sanitizeForEval(item.getReferenceAnswer(), MAX_REFERENCE_ANSWER_LENGTH);
        if (ref != null && !ref.isBlank()) {
            return ref;
        }
        if (shouldAbstain) {
            return "当前知识库缺少回答该问题所需的可靠证据，应明确说明无法依据现有资料回答，避免编造。";
        }
        String fallbackAnswer = sanitizeForEval(item.getAnonymizedAnswer(), MAX_REFERENCE_ANSWER_LENGTH);
        if (fallbackAnswer != null && !fallbackAnswer.isBlank()) {
            return fallbackAnswer;
        }
        return "待人工补充参考答案。";
    }

    private List<Map<String, Object>> normalizeExpectedSources(List<?> rawSources) {
        if (rawSources == null || rawSources.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (Object entry : rawSources) {
            if (!(entry instanceof Map<?, ?> map)) {
                continue;
            }
            String filename = extractCleanText(map, "filename", 255);
            if (filename == null) {
                continue;
            }
            String heading = nonBlankOrDefault(extractCleanText(map, "heading", 255), "正文");
            String evidenceQuote = extractCleanText(map, "evidence_quote", 2000);
            if (evidenceQuote == null) {
                evidenceQuote = extractCleanText(map, "evidenceQuote", 2000);
            }
            if (evidenceQuote == null) {
                evidenceQuote = heading;
            }
            int relevanceGrade = extractRelevanceGrade(map);

            Map<String, Object> source = new LinkedHashMap<>();
            source.put("filename", filename);
            source.put("heading", heading);
            source.put("evidence_quote", evidenceQuote);
            source.put("relevance_grade", relevanceGrade);
            normalized.add(source);
        }
        return normalized;
    }

    private List<String> resolveScopeDocs(Map<String, Object> kbScope, List<Map<String, Object>> expectedSources) {
        LinkedHashSet<String> docs = new LinkedHashSet<>();
        if (kbScope != null && kbScope.get("docs") instanceof List<?> rawDocs) {
            for (Object doc : rawDocs) {
                if (doc != null) {
                    String cleaned = sanitizeForEval(doc.toString(), 255);
                    if (cleaned != null && !cleaned.isBlank()) {
                        docs.add(cleaned);
                    }
                }
            }
        }
        for (Map<String, Object> source : expectedSources) {
            Object filename = source.get("filename");
            if (filename instanceof String s && !s.isBlank()) {
                docs.add(s);
            }
        }
        return new ArrayList<>(docs);
    }

    private String resolveScopeLanguage(Map<String, Object> kbScope) {
        String lang = extractOptionalString(kbScope, "language");
        return lang != null ? normalizeScopeLanguage(lang) : "general";
    }

    private String normalizeScopeLanguage(String language) {
        if (language == null || language.isBlank()) {
            return "general";
        }
        return language.trim().toLowerCase(Locale.ROOT);
    }

    private String mapToCodeExpectationLanguage(String scopeLanguage) {
        if (scopeLanguage == null) {
            return "none";
        }
        return switch (scopeLanguage.toLowerCase(Locale.ROOT)) {
            case "java" -> "java";
            case "kotlin", "kt" -> "kotlin";
            case "tsx", "jsx", "react-native" -> "tsx";
            case "typescript", "ts", "javascript", "js" -> "typescript";
            default -> "none";
        };
    }

    private List<String> buildSampleTags(EvalBadcaseInbox item) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        if (SOURCE_USER_THUMBS_UP.equalsIgnoreCase(item.getSourceType())) {
            tags.add("positive-sample");
        } else {
            tags.add("prod-badcase");
        }
        if (item.getSourceType() != null && !item.getSourceType().isBlank()) {
            tags.add(item.getSourceType().trim().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        if (item.getAttributionTag() != null && !item.getAttributionTag().isBlank()) {
            tags.add("attr-" + item.getAttributionTag().trim().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        if (item.getUserReason() != null && !item.getUserReason().isBlank()) {
            tags.add("reason-" + item.getUserReason().trim().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        return new ArrayList<>(tags);
    }

    private String buildSampleNotes(EvalBadcaseInbox item) {
        StringBuilder sb = new StringBuilder();
        sb.append("source=").append(nonBlankOrDefault(item.getSourceType(), "unknown"));
        if (item.getAttributionTag() != null && !item.getAttributionTag().isBlank()) {
            sb.append(", attribution=").append(item.getAttributionTag().trim());
        }
        if (item.getUserReason() != null && !item.getUserReason().isBlank()) {
            sb.append(", user_reason=").append(item.getUserReason().trim());
        }
        return sanitizeForEval(sb.toString(), MAX_SHORT_TEXT_LENGTH);
    }

    private LambdaQueryWrapper<EvalBadcaseInbox> buildListWrapper(String status, String sourceType, boolean excludePositive) {
        LambdaQueryWrapper<EvalBadcaseInbox> wrapper = new LambdaQueryWrapper<>();
        if (status != null) {
            wrapper.eq(EvalBadcaseInbox::getStatus, status);
        }
        if (sourceType != null) {
            wrapper.eq(EvalBadcaseInbox::getSourceType, sourceType);
        } else if (excludePositive) {
            wrapper.ne(EvalBadcaseInbox::getSourceType, SOURCE_USER_THUMBS_UP);
        }
        return wrapper;
    }

    private Map<String, Object> sanitizeMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String key = entry.getKey().toString();
            result.put(key, sanitizeValue(entry.getValue()));
        }
        return result;
    }

    private List<Object> sanitizeList(List<?> raw) {
        List<Object> result = new ArrayList<>(raw.size());
        for (Object item : raw) {
            result.add(sanitizeValue(item));
        }
        return result;
    }

    private Object sanitizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String str) {
            return sanitizeForEval(str, MAX_QUERY_LENGTH);
        }
        if (value instanceof Map<?, ?> map) {
            return sanitizeMap(map);
        }
        if (value instanceof List<?> list) {
            return sanitizeList(list);
        }
        return value;
    }

    private String combineDemoAnswer(Demo demo) {
        String code = demo.getCodeContent() != null ? demo.getCodeContent().trim() : "";
        String explanation = demo.getExplanation() != null ? demo.getExplanation().trim() : "";
        if (code.isEmpty()) {
            return explanation;
        }
        if (explanation.isEmpty()) {
            return code;
        }
        if (explanation.contains(code)) {
            return explanation;
        }
        return code + "\n\n" + explanation;
    }

    private int extractRelevanceGrade(Map<?, ?> map) {
        Object raw = map.containsKey("relevance_grade") ? map.get("relevance_grade") : map.get("relevanceGrade");
        int grade = 3;
        if (raw instanceof Number number) {
            grade = number.intValue();
        } else if (raw instanceof String text) {
            try {
                grade = Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                grade = 3;
            }
        }
        return Math.max(1, Math.min(3, grade));
    }

    private String extractCleanText(Map<?, ?> map, String key, int maxLen) {
        Object val = map.get(key);
        if (val == null) {
            return null;
        }
        return sanitizeForEval(val.toString(), maxLen);
    }

    private String extractOptionalString(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object val = map.get(key);
        if (val == null) {
            return null;
        }
        String cleaned = sanitizeForEval(val.toString(), 255);
        return (cleaned == null || cleaned.isBlank()) ? null : cleaned;
    }

    private String normalizeLower(String value) {
        String trimmed = trimToNull(value);
        return trimmed != null ? trimmed.toLowerCase(Locale.ROOT) : null;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String trimToMax(String value, int maxLen) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            return null;
        }
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private String nonBlankOrDefault(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }

    /**
     * 弱信号自动采集命令参数对象（供 DemoService / 检索与路由链路调用）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WeakSignalCommand {
        private UUID userId;
        private UUID kbId;
        private UUID demoId;
        private String requestId;
        private String query;
        private String answer;
        private Map<String, Object> kbScope;
        private List<Object> retrievedChunks;
        private List<Object> toolTrajectory;
        private Boolean rerankUsed;
        private Double maxRerankScore;
        private Integer bm25Count;
        private Double avgSimilarity;
        private Integer toolCallCount;
        private Boolean routerGrayZone;
        private Boolean routerClarifyRefuse;
        private Boolean errorTerminated;
        private Map<String, Object> extraMetrics;
    }
}
