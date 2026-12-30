package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.devknowledge.dto.CreateDemoSessionRequest;
import com.devknowledge.dto.DemoSessionDetailResponse;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.SendSessionMessageRequest;
import com.devknowledge.dto.UpdateDemoSessionRequest;
import com.devknowledge.mapper.DemoSessionMapper;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.mapper.RagMetricMapper;
import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.DemoSession;
import com.devknowledge.model.Framework;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.model.RagMetric;
import com.devknowledge.model.Skill;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.AiChunkType;
import com.devknowledge.service.ai.AiFunction;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.ContextOrchestrator;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.LlmUsageCapture;
import com.devknowledge.service.ai.ReActAgent;
import com.devknowledge.service.ai.ToolHandler;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.router.IntentRouterService;
import com.devknowledge.service.router.IntentTarget;
import com.devknowledge.service.router.RoutePlan;
import com.devknowledge.service.search.UnifiedRetrievalService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.DoubleSummaryStatistics;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 多轮对话会话管理与流式编排服务（P2-T02）。
 * <p>
 * 核心保障：
 * 1. 全量数据库 IO 运行于 {@link Schedulers#boundedElastic()}，Netty 事件循环线程零 {@code .block()}；
 * 2. 严格用户归属校验（未登录 401，越权访问他人会话/KB/Skill 抛 403，会话或消息不存在抛 404）；
 * 3. 同 {@code sessionId} 基于 {@code ConcurrentHashMap<UUID, AtomicBoolean>} 实现单飞互斥锁（并发冲突返回 409，{@code doFinally} 可靠释放）；
 * 4. 串联 {@link QueryRewriterService}、{@link IntentRouterService}、{@link UnifiedRetrievalService}、
 *    {@link ContextOrchestrator} 与 {@link ReActAgent#runWithHistory}：当轮 {@code <reference_data>} 仅尾置到发给模型的当轮 user 消息，
 *    绝不写入 {@code demo_messages.content}，且历史组装不重复携带旧检索块；
 * 5. 防丢原回答的 {@code regenerate}：先基于目标消息前的历史流式生成，仅在正常完成时于事务内原子替换目标助手消息与关联 {@code demos}。
 */
@Service
public class DemoSessionService {

    private static final Logger log = LoggerFactory.getLogger(DemoSessionService.class);

    public static final int MIN_REPAIR_ROUND = 0;
    public static final int MAX_REPAIR_ROUND = 2;
    private static final int DEFAULT_TOP_K = 5;
    private static final int MAX_TOP_K = 20;
    private static final int MAX_TITLE_LENGTH = 300;
    private static final Set<String> VALID_RETRIEVAL_SOURCES = Set.of("auto", "rag", "wiki", "none");
    private static final Set<String> VALID_SESSION_STATUSES = Set.of("active", "waiting_approval", "archived");

    private final DemoSessionMapper demoSessionMapper;
    private final DemoMessageService demoMessageService;
    private final QueryRewriterService queryRewriterService;
    private final DemoService demoService;
    private final ReActAgent reactAgent;
    private final ContextOrchestrator contextOrchestrator;
    private final AiConfigService aiConfigService;
    private final FrameworkMapper frameworkMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final DemoToolProvider toolProvider;
    private final KbService kbService;
    private final WikiRetrievalService wikiRetrievalService;
    private final SkillService skillService;
    private final IntentRouterService intentRouterService;
    private final UnifiedRetrievalService unifiedRetrievalService;
    private final RagMetricMapper ragMetricMapper;
    private final LlmUsageService llmUsageService;
    private final TokenCounterService tokenCounterService;
    private final ObjectMapper objectMapper;

    /** 同 sessionId 单飞生成互斥锁：本地镜像（兼容同步状态观测与无 ReactiveCacheClient 回退） */
    private final ConcurrentHashMap<UUID, AtomicBoolean> sessionGenerationLocks = new ConcurrentHashMap<>();
    private static final Duration SESSION_LOCK_TTL = Duration.ofMinutes(5);
    private volatile ReactiveCacheClient reactiveCacheClient;

    @Autowired(required = false)
    public void setReactiveCacheClient(ReactiveCacheClient reactiveCacheClient) {
        this.reactiveCacheClient = reactiveCacheClient;
    }

    @Autowired
    public DemoSessionService(DemoSessionMapper demoSessionMapper,
                              DemoMessageService demoMessageService,
                              QueryRewriterService queryRewriterService,
                              DemoService demoService,
                              ReActAgent reactAgent,
                              ContextOrchestrator contextOrchestrator,
                              AiConfigService aiConfigService,
                              FrameworkMapper frameworkMapper,
                              @Autowired(required = false) KnowledgeBaseMapper knowledgeBaseMapper,
                              DemoToolProvider toolProvider,
                              KbService kbService,
                              WikiRetrievalService wikiRetrievalService,
                              SkillService skillService,
                              @Autowired(required = false) IntentRouterService intentRouterService,
                              @Autowired(required = false) UnifiedRetrievalService unifiedRetrievalService,
                              RagMetricMapper ragMetricMapper,
                              @Autowired(required = false) LlmUsageService llmUsageService,
                              TokenCounterService tokenCounterService,
                              ObjectMapper objectMapper) {
        this.demoSessionMapper = demoSessionMapper;
        this.demoMessageService = demoMessageService;
        this.queryRewriterService = queryRewriterService;
        this.demoService = demoService;
        this.reactAgent = reactAgent;
        this.contextOrchestrator = contextOrchestrator != null
                ? contextOrchestrator
                : new ContextOrchestrator(tokenCounterService);
        this.aiConfigService = aiConfigService;
        this.frameworkMapper = frameworkMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.toolProvider = toolProvider;
        this.kbService = kbService;
        this.wikiRetrievalService = wikiRetrievalService;
        this.skillService = skillService;
        this.intentRouterService = intentRouterService;
        this.unifiedRetrievalService = unifiedRetrievalService;
        this.ragMetricMapper = ragMetricMapper;
        this.llmUsageService = llmUsageService;
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    // ==================== 会话 CRUD ====================

    /**
     * 创建多轮对话会话。
     */
    public Mono<DemoSession> createSession(UUID userId, CreateDemoSessionRequest req) {
        if (userId == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
        }
        CreateDemoSessionRequest safeReq = req != null ? req : new CreateDemoSessionRequest();
        String retrievalSource;
        try {
            retrievalSource = validateAndNormalizeRetrievalSource(safeReq.getRetrievalSource(), "auto");
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }

        Mono<Void> skillOwnershipCheck = safeReq.getSkillId() == null
                ? Mono.empty()
                : skillService.getOwnedSkillForPrompt(safeReq.getSkillId(), userId).then();

        return skillOwnershipCheck.then(Mono.fromCallable(() -> {
            verifyKbOwnershipIfPresentSync(userId, safeReq.getKbId());
            UUID aiConfigId = safeReq.getAiConfigId();
            String normalizedAiModel = null;
            if (aiConfigId != null || (safeReq.getAiModel() != null && !safeReq.getAiModel().isBlank())) {
                normalizedAiModel = aiConfigService.validateOwnedConfigAndModelSync(
                        userId, aiConfigId, safeReq.getAiModel());
            }

            Instant now = Instant.now();
            DemoSession session = new DemoSession();
            session.setId(UUID.randomUUID());
            session.setUserId(userId);
            session.setTitle(normalizeTitle(safeReq.getTitle(), "新对话"));
            session.setStatus("active");
            session.setLanguage(safeReq.getLanguage() != null && !safeReq.getLanguage().isBlank()
                    ? safeReq.getLanguage().trim()
                    : null);
            session.setFrameworkId(safeReq.getFrameworkId());
            session.setKbId(safeReq.getKbId());
            session.setSkillId(safeReq.getSkillId());
            session.setTopK(normalizeTopK(safeReq.getTopK()));
            session.setRetrievalSource(retrievalSource);
            session.setCagMode(Boolean.TRUE.equals(safeReq.getCagMode()));
            session.setAiConfigId(aiConfigId);
            session.setAiModel(normalizedAiModel);
            session.setThreadMetadata(Map.of());
            session.setMessageCount(0);
            session.setCreatedAt(now);
            session.setUpdatedAt(now);

            demoSessionMapper.insert(session);
            log.info("多轮对话会话已创建: sessionId={}, userId={}, retrievalSource={}",
                    session.getId(), userId, retrievalSource);
            return session;
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * 分页查询当前用户的会话列表（按 updated_at DESC 排序，支持标题关键词检索）。
     */
    public Mono<Page<DemoSession>> listSessions(UUID userId, int page, int size, String keyword) {
        if (userId == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 100));

        return Mono.fromCallable(() -> {
            Page<DemoSession> pageParam = new Page<>(safePage, safeSize);
            LambdaQueryWrapper<DemoSession> wrapper = new LambdaQueryWrapper<DemoSession>()
                    .eq(DemoSession::getUserId, userId)
                    .orderByDesc(DemoSession::getUpdatedAt);
            if (keyword != null && !keyword.isBlank()) {
                wrapper.like(DemoSession::getTitle, keyword.trim());
            }
            return demoSessionMapper.selectPage(pageParam, wrapper);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取会话详情及其完整历史消息列表（含严格归属校验：不存在 404，跨用户 403）。
     * 会话、历史消息与配置元数据（零 AES 解密）在单次 boundedElastic 块内完成加载。
     */
    public Mono<DemoSessionDetailResponse> getSessionDetail(UUID userId, UUID sessionId) {
        if (userId == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
        }
        if (sessionId == null) {
            return Mono.error(new IllegalArgumentException("会话 ID 不能为空"));
        }
        return Mono.fromCallable(() -> {
                    DemoSession session = loadOwnedSessionSync(userId, sessionId);
                    List<DemoMessage> messages = demoMessageService.listMessagesBySessionSync(sessionId);
                    DemoSessionDetailResponse detail = new DemoSessionDetailResponse(session, messages);

                    AiConfigService.ConfigMetadataLookup metaLookup = aiConfigService != null
                            ? aiConfigService.getConfigMetadataForSessionSync(
                                    userId, session.getAiConfigId(), session.getAiModel())
                            : new AiConfigService.ConfigMetadataLookup(null);
                    if (metaLookup != null) {
                        detail.setContextUsage(estimateSessionContextUsage(messages, metaLookup.config(), null));
                        detail.setCacheEfficiency(computeSessionCacheEfficiency(messages, null, null));
                        return new LoadedSessionDetail(detail, true);
                    }
                    return new LoadedSessionDetail(detail, false);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(loaded -> {
                    if (loaded.metadataResolved()) {
                        return Mono.just(loaded.detail());
                    }
                    // 仅兼容单测未打桩 getConfigMetadataForSessionSync 的 Mock 场景
                    return resolveSessionConfigQuietly(userId, loaded.detail().getSession())
                            .map(Optional::of)
                            .defaultIfEmpty(Optional.empty())
                            .map(cfgOpt -> {
                                loaded.detail().setContextUsage(estimateSessionContextUsage(
                                        loaded.detail().getMessages(), cfgOpt.orElse(null), null));
                                loaded.detail().setCacheEfficiency(computeSessionCacheEfficiency(
                                        loaded.detail().getMessages(), null, null));
                                return loaded.detail();
                            });
                });
    }

    private record LoadedSessionDetail(DemoSessionDetailResponse detail, boolean metadataResolved) {}

    /**
     * 增量更新会话标题、状态或检索配置（支持 PATCH 将 kbId / frameworkId / skillId / language 显式置为 null）。
     */
    public Mono<DemoSession> updateSession(UUID userId, UUID sessionId, UpdateDemoSessionRequest req) {
        if (userId == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
        }
        if (sessionId == null) {
            return Mono.error(new IllegalArgumentException("会话 ID 不能为空"));
        }
        UpdateDemoSessionRequest safeReq = req != null ? req : new UpdateDemoSessionRequest();

        if (safeReq.getTitle() != null && safeReq.getTitle().isBlank()) {
            return Mono.error(new IllegalArgumentException("会话标题不能为空"));
        }
        String normalizedRetrievalSource;
        try {
            normalizedRetrievalSource = safeReq.getRetrievalSource() != null
                    ? validateAndNormalizeRetrievalSource(safeReq.getRetrievalSource(), null)
                    : null;
            if (safeReq.getStatus() != null) {
                validateSessionStatus(safeReq.getStatus());
            }
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }

        Mono<Void> skillOwnershipCheck = (safeReq.isSkillIdPresent() && safeReq.getSkillId() != null)
                ? skillService.getOwnedSkillForPrompt(safeReq.getSkillId(), userId).then()
                : Mono.empty();

        return skillOwnershipCheck.then(Mono.fromCallable(() -> {
            DemoSession session = loadOwnedSessionSync(userId, sessionId);
            if (safeReq.isKbIdPresent() && safeReq.getKbId() != null) {
                verifyKbOwnershipIfPresentSync(userId, safeReq.getKbId());
            }

            Instant now = Instant.now();
            LambdaUpdateWrapper<DemoSession> updateWrapper = new LambdaUpdateWrapper<DemoSession>()
                    .eq(DemoSession::getId, sessionId)
                    .set(DemoSession::getUpdatedAt, now);
            session.setUpdatedAt(now);

            if (safeReq.getTitle() != null) {
                String cleanTitle = normalizeTitle(safeReq.getTitle(), session.getTitle());
                session.setTitle(cleanTitle);
                updateWrapper.set(DemoSession::getTitle, cleanTitle);
            }
            if (safeReq.getStatus() != null) {
                String cleanStatus = safeReq.getStatus().trim().toLowerCase(Locale.ROOT);
                session.setStatus(cleanStatus);
                updateWrapper.set(DemoSession::getStatus, cleanStatus);
            }
            if (safeReq.isLanguagePresent()) {
                String cleanLang = (safeReq.getLanguage() != null && !safeReq.getLanguage().isBlank())
                        ? safeReq.getLanguage().trim()
                        : null;
                session.setLanguage(cleanLang);
                updateWrapper.set(DemoSession::getLanguage, cleanLang);
            }
            if (safeReq.isFrameworkIdPresent()) {
                session.setFrameworkId(safeReq.getFrameworkId());
                updateWrapper.set(DemoSession::getFrameworkId, safeReq.getFrameworkId());
            }
            if (safeReq.isKbIdPresent()) {
                session.setKbId(safeReq.getKbId());
                updateWrapper.set(DemoSession::getKbId, safeReq.getKbId());
            }
            if (safeReq.isSkillIdPresent()) {
                session.setSkillId(safeReq.getSkillId());
                updateWrapper.set(DemoSession::getSkillId, safeReq.getSkillId());
            }
            if (safeReq.getTopK() != null) {
                int cleanTopK = normalizeTopK(safeReq.getTopK());
                session.setTopK(cleanTopK);
                updateWrapper.set(DemoSession::getTopK, cleanTopK);
            }
            if (normalizedRetrievalSource != null) {
                session.setRetrievalSource(normalizedRetrievalSource);
                updateWrapper.set(DemoSession::getRetrievalSource, normalizedRetrievalSource);
            }
            if (safeReq.getCagMode() != null) {
                session.setCagMode(safeReq.getCagMode());
                updateWrapper.set(DemoSession::getCagMode, safeReq.getCagMode());
            }
            if (safeReq.isAiConfigIdPresent() || safeReq.isAiModelPresent()) {
                UUID nextAiConfigId = safeReq.isAiConfigIdPresent()
                        ? safeReq.getAiConfigId()
                        : session.getAiConfigId();
                if (nextAiConfigId == null) {
                    if (safeReq.isAiModelPresent()
                            && safeReq.getAiModel() != null
                            && !safeReq.getAiModel().isBlank()) {
                        throw new IllegalArgumentException("指定会话模型时必须同时指定 AI 配置");
                    }
                    session.setAiConfigId(null);
                    session.setAiModel(null);
                    updateWrapper.set(DemoSession::getAiConfigId, null)
                            .set(DemoSession::getAiModel, null);
                } else {
                    boolean configChanged = safeReq.isAiConfigIdPresent()
                            && !nextAiConfigId.equals(session.getAiConfigId());
                    String candidateModel = safeReq.isAiModelPresent()
                            ? safeReq.getAiModel()
                            : (configChanged ? null : session.getAiModel());
                    String normalizedModel = aiConfigService.validateOwnedConfigAndModelSync(
                            userId, nextAiConfigId, candidateModel);
                    session.setAiConfigId(nextAiConfigId);
                    session.setAiModel(normalizedModel);
                    updateWrapper.set(DemoSession::getAiConfigId, nextAiConfigId)
                            .set(DemoSession::getAiModel, normalizedModel);
                }
            }

            demoSessionMapper.update(null, updateWrapper);
            return session;
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * 删除会话（级联删除关联消息并将关联 demos.session_id/message_id 置空）。
     */
    public Mono<Void> deleteSession(UUID userId, UUID sessionId) {
        if (userId == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
        }
        if (sessionId == null) {
            return Mono.error(new IllegalArgumentException("会话 ID 不能为空"));
        }
        return Mono.fromRunnable(() -> {
            loadOwnedSessionSync(userId, sessionId);
            demoSessionMapper.deleteById(sessionId);
            sessionGenerationLocks.remove(sessionId);
            log.info("多轮对话会话已删除: sessionId={}, userId={}", sessionId, userId);
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    // ==================== 多轮 SSE 发送消息与原子重新生成 ====================

    /**
     * 在指定会话中流式发送新消息。
     */
    public Flux<ServerSentEvent<String>> sendMessage(UUID userId, UUID sessionId, SendSessionMessageRequest req) {
        return Flux.deferContextual(ctx -> {
            if (userId == null) {
                return Flux.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
            }
            if (sessionId == null) {
                return Flux.error(new IllegalArgumentException("会话 ID 不能为空"));
            }
            if (req == null || req.getPrompt() == null || req.getPrompt().isBlank()) {
                return Flux.error(new IllegalArgumentException("请输入提问内容"));
            }
            int repairRound;
            String requestedSourceOverride;
            try {
                repairRound = validateRepairRound(req.getRepairRound());
                requestedSourceOverride = req.getRetrievalSource() != null && !req.getRetrievalSource().isBlank()
                        ? validateAndNormalizeRetrievalSource(req.getRetrievalSource(), null)
                        : null;
            } catch (IllegalArgumentException e) {
                return Flux.error(e);
            }

            RequestTiming timing = ctx.getOrDefault(RequestTiming.CONTEXT_KEY, null);

            // 1. 先在 boundedElastic 校验会话存在性（404）、归属权（403）与当轮模型覆盖合法性，防止跨用户探测并发锁状态
            return Mono.fromCallable(() -> {
                        DemoSession session = loadOwnedSessionSync(userId, sessionId);
                        if (req.getAiConfigId() != null
                                || (req.getAiModel() != null && !req.getAiModel().isBlank())) {
                            UUID effectiveConfigId = req.getAiConfigId() != null
                                    ? req.getAiConfigId()
                                    : session.getAiConfigId();
                            aiConfigService.validateOwnedConfigAndModelSync(
                                    userId, effectiveConfigId, req.getAiModel());
                        }
                        return session;
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(session -> withSingleFlightSessionLock(sessionId, () ->
                            Mono.fromCallable(() -> demoMessageService.listMessagesBySessionSync(sessionId))
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .flatMapMany(history -> {
                                        TurnExecutionSpec spec = buildTurnSpecForSend(
                                                userId, session, history, req, requestedSourceOverride, repairRound);
                                        return executeTurnPipeline(spec, timing);
                                    })
                    ));
        });
    }

    /**
     * 重新生成指定会话中的某条助手消息：
     * 先基于 {@code messageId} 之前的历史流式生成新回答，仅在正常完成时于 {@code boundedElastic} 事务内原子替换该消息；
     * 客户端中途取消或流式报错时绝不删除或覆盖原有成功回答。
     */
    public Flux<ServerSentEvent<String>> regenerateMessage(UUID userId, UUID sessionId, UUID messageId) {
        return Flux.deferContextual(ctx -> {
            if (userId == null) {
                return Flux.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"));
            }
            if (sessionId == null || messageId == null) {
                return Flux.error(new IllegalArgumentException("会话 ID 与消息 ID 不能为空"));
            }

            RequestTiming timing = ctx.getOrDefault(RequestTiming.CONTEXT_KEY, null);

            return Mono.fromCallable(() -> {
                        DemoSession session = loadOwnedSessionSync(userId, sessionId);
                        DemoMessageService.RegenerateContext regenCtx =
                                demoMessageService.resolveRegenerateContextSync(sessionId, messageId);
                        return new LoadedRegenerateSession(session, regenCtx);
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(loaded -> withSingleFlightSessionLock(sessionId, () -> {
                        TurnExecutionSpec spec = buildTurnSpecForRegenerate(
                                userId, loaded.session(), loaded.regenContext());
                        return executeTurnPipeline(spec, timing);
                    }));
        });
    }

    /**
     * 查询会话当前是否持有活跃生成锁（供单元测试验证并发互斥与 doFinally 释放）。
     */
    public boolean isSessionLocked(UUID sessionId) {
        if (sessionId == null) {
            return false;
        }
        AtomicBoolean lock = sessionGenerationLocks.get(sessionId);
        return lock != null && lock.get();
    }

    // ==================== 单飞锁与核心多轮推理流水线 ====================

    private Flux<ServerSentEvent<String>> withSingleFlightSessionLock(
            UUID sessionId,
            java.util.function.Supplier<Flux<ServerSentEvent<String>>> protectedStreamSupplier) {
        return Flux.defer(() -> {
            ReactiveCacheClient cacheClient = this.reactiveCacheClient;
            if (cacheClient != null) {
                String lockKey = "demo:session:" + sessionId;
                String ownerToken = UUID.randomUUID().toString();
                return cacheClient.tryLock(lockKey, ownerToken, SESSION_LOCK_TTL)
                        .flatMapMany(acquired -> {
                            if (!Boolean.TRUE.equals(acquired)) {
                                return Flux.error(new ResponseStatusException(
                                        HttpStatus.CONFLICT, "当前会话正在生成回答，请等待完成或停止后再试"));
                            }
                            AtomicBoolean localMirror = sessionGenerationLocks
                                    .computeIfAbsent(sessionId, k -> new AtomicBoolean(false));
                            if (!localMirror.compareAndSet(false, true)) {
                                return cacheClient.unlock(lockKey, ownerToken)
                                        .thenMany(Flux.error(new ResponseStatusException(
                                                HttpStatus.CONFLICT, "当前会话正在生成回答，请等待完成或停止后再试")));
                            }
                            AtomicBoolean released = new AtomicBoolean(false);
                            Mono<ServerSentEvent<String>> releaseBeforeComplete = Mono.defer(() -> {
                                if (released.compareAndSet(false, true)) {
                                    releaseSessionLock(sessionId);
                                    return cacheClient.unlock(lockKey, ownerToken)
                                            .onErrorResume(err -> Mono.just(false))
                                            .then(Mono.empty());
                                }
                                return Mono.empty();
                            });
                            try {
                                return protectedStreamSupplier.get()
                                        .concatWith(releaseBeforeComplete)
                                        .doFinally(signal -> {
                                            if (released.compareAndSet(false, true)) {
                                                releaseSessionLock(sessionId);
                                                cacheClient.unlock(lockKey, ownerToken)
                                                        .subscribe(v -> {}, err -> log.debug(
                                                                "释放会话分布式锁异常: {}", err.getMessage()));
                                            }
                                        });
                            } catch (Throwable t) {
                                if (released.compareAndSet(false, true)) {
                                    releaseSessionLock(sessionId);
                                    cacheClient.unlock(lockKey, ownerToken).subscribe(v -> {}, err -> {});
                                }
                                return Flux.error(t);
                            }
                        });
            }

            AtomicBoolean lock = sessionGenerationLocks.computeIfAbsent(sessionId, k -> new AtomicBoolean(false));
            if (!lock.compareAndSet(false, true)) {
                return Flux.error(new ResponseStatusException(
                        HttpStatus.CONFLICT, "当前会话正在生成回答，请等待完成或停止后再试"));
            }
            try {
                return protectedStreamSupplier.get()
                        .doFinally(signal -> releaseSessionLock(sessionId));
            } catch (Throwable t) {
                releaseSessionLock(sessionId);
                return Flux.error(t);
            }
        });
    }

    private void releaseSessionLock(UUID sessionId) {
        AtomicBoolean lock = sessionGenerationLocks.get(sessionId);
        if (lock != null) {
            lock.set(false);
        }
    }

    private Flux<ServerSentEvent<String>> executeTurnPipeline(TurnExecutionSpec spec, RequestTiming timing) {
        long turnStartNanos = System.nanoTime();
        Instant turnStartedAt = Instant.now();

        // 1. 前置加载已解密 AI 配置（优先会话独立绑定，缺省回退设置页全局默认）、框架、自有 Skill 并校验归属（越权直接透传 403）
        Mono<PreloadedTurnContext> preloadMono = Mono.defer(() -> {
            RequestTiming.Stage cfgStage = timing == null ? null : timing.startStage("ai_config");
            Mono<UserAiConfig> configMono = spec.aiConfigId() != null
                    ? aiConfigService.getDecryptedConfigForSession(
                            spec.userId(), spec.aiConfigId(), spec.aiModel())
                    : aiConfigService.getActiveDecryptedConfig(spec.userId());
            return configMono
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("请先在设置页配置 AI 服务商")))
                    .doFinally(sig -> finishStage(cfgStage, sig.name()));
        }).flatMap(config -> {
            Mono<Void> kbCheckMono = spec.kbId() == null
                    ? Mono.empty()
                    : Mono.fromRunnable(() -> verifyKbOwnershipIfPresentSync(spec.userId(), spec.kbId()))
                            .subscribeOn(Schedulers.boundedElastic())
                            .then();

            Mono<Optional<Framework>> fwMono = spec.frameworkId() == null
                    ? Mono.just(Optional.empty())
                    : Mono.fromCallable(() -> Optional.ofNullable(frameworkMapper.selectById(spec.frameworkId())))
                            .subscribeOn(Schedulers.boundedElastic());

            Mono<SkillMountOutcome> skillMono = spec.skillId() == null
                    ? Mono.just(new SkillMountOutcome(null, null))
                    : skillService.getOwnedSkillForPrompt(spec.skillId(), spec.userId())
                            .map(s -> new SkillMountOutcome(s, null))
                            .defaultIfEmpty(new SkillMountOutcome(null, "所选 Skill 不存在或已删除，已跳过挂载"));

            return kbCheckMono.then(Mono.zip(fwMono, skillMono))
                    .map(tuple -> new PreloadedTurnContext(
                            config,
                            tuple.getT1().orElse(null),
                            tuple.getT2().skill(),
                            tuple.getT2().warning()));
        });

        AtomicBoolean errorWeakSignalReported = new AtomicBoolean(false);
        AtomicBoolean emittedAnySseEvent = new AtomicBoolean(false);

        // 注意：preloadMono 的校验错误（400 无 AI 配置 / 402 额度用尽 / 403 跨用户或已过期 / 503 通道停用）绝不拦截成 SSE 200 error 帧，
        // 交由 GlobalExceptionHandler 精确返回对应 HTTP 状态码。
        return preloadMono.flatMapMany(preloaded -> {
            boolean useExplicitCag = spec.cagMode()
                    && !"none".equals(spec.retrievalSource())
                    && !"wiki".equals(spec.retrievalSource());
            Mono<QueryRewriterService.RewriteResult> rewriteMono = useExplicitCag
                    ? Mono.just(QueryRewriterService.RewriteResult.unchanged(spec.rawPrompt()))
                    : queryRewriterService.rewriteIfNeeded(
                            spec.userId(),
                            spec.rawPrompt(),
                            spec.historyMessages(),
                            spec.retrievalSource(),
                            preloaded.config());
            return rewriteMono
                        .flatMapMany(rewriteResult -> dispatchTurnWithRewrite(
                                spec,
                                preloaded,
                                rewriteResult,
                                turnStartNanos,
                                turnStartedAt,
                                timing,
                                errorWeakSignalReported)
                                .doOnNext(evt -> emittedAnySseEvent.set(true))
                                .doOnError(e -> {
                                    if (!(e instanceof AccessDeniedException) && !(e instanceof ResponseStatusException)) {
                                        if (errorWeakSignalReported.compareAndSet(false, true)) {
                                            demoService.captureWeakSignalSafely(demoService.buildWeakSignalCommand(
                                                    spec.userId(),
                                                    toSyntheticDemoRequest(spec),
                                                    null,
                                                    timing != null ? timing.getRequestId() : null,
                                                    null, null, null, null, List.of(), List.of(), true));
                                        }
                                    }
                                })
                                .onErrorResume(e -> {
                                    if (e instanceof AccessDeniedException) {
                                        return Flux.error(e);
                                    }
                                    if (e instanceof ResponseStatusException rse) {
                                        if (DemoService.isManagedQuotaOrStatusException(rse)) {
                                            if (emittedAnySseEvent.get()) {
                                                return Flux.just(
                                                        ServerSentEvent.<String>builder()
                                                                .event("error")
                                                                .data(DemoService.extractCleanStatusReason(rse))
                                                                .build(),
                                                        ServerSentEvent.<String>builder()
                                                                .event("done")
                                                                .data("[DONE]")
                                                                .build());
                                            }
                                            return Flux.error(rse);
                                        }
                                        if (timing != null && rse.getStatusCode().is5xxServerError()) {
                                            timing.markError(rse);
                                        }
                                        return Flux.error(rse);
                                    }
                                    if (timing != null) {
                                        timing.markError(e);
                                        timing.markFirstEvent();
                                    }
                                    String msg = SensitiveDataSanitizer.sanitize(e.getMessage());
                                    if ("未知错误".equals(msg)) {
                                        msg = "生成失败";
                                    }
                                    if (!msg.startsWith("[ERROR]")) {
                                        msg = "[ERROR]" + msg;
                                    }
                                    return Flux.just(ServerSentEvent.<String>builder()
                                            .event("error")
                                            .data(msg)
                                            .build());
                                }));
        });
    }

    private Flux<ServerSentEvent<String>> dispatchTurnWithRewrite(
            TurnExecutionSpec spec,
            PreloadedTurnContext preloaded,
            QueryRewriterService.RewriteResult rewriteResult,
            long turnStartNanos,
            Instant turnStartedAt,
            RequestTiming timing,
            AtomicBoolean errorWeakSignalReported) {

        String effectiveSearchQuery = (rewriteResult != null
                && rewriteResult.effectiveQuery() != null
                && !rewriteResult.effectiveQuery().isBlank())
                ? rewriteResult.effectiveQuery().trim()
                : spec.rawPrompt();
        String displayedRewrittenQuery = (rewriteResult != null
                && rewriteResult.rewritten()
                && !effectiveSearchQuery.equals(spec.rawPrompt()))
                ? effectiveSearchQuery
                : null;

        List<String> warnings = new ArrayList<>();
        if (preloaded.skillWarning() != null) {
            warnings.add(preloaded.skillWarning());
        }

        UUID demoId = UUID.randomUUID();
        GenerateDemoRequest synthReq = toSyntheticDemoRequest(spec);
        String mode = spec.retrievalSource();
        // 全会话恒定静态系统前缀（经 ContextOrchestrator.buildStableSystemPrompt 组装），
        // 跨路由分支与跨检索模式逐字节不变，保障上游 Prefix KV Cache 连续高命中
        String stableSessionSystemPrompt = demoService.buildStableSessionSystemPrompt(
                synthReq, preloaded.framework(), preloaded.mountedSkill(), contextOrchestrator);

        // 0. 显式手动全库精读 CAG 分支：确定性拼接全库全文前置到稳定 systemPrompt，跳过意图路由与切片检索
        if (spec.cagMode() && !"none".equals(mode) && !"wiki".equals(mode)) {
            SessionToolBundle cagBundle = assembleStableSessionTools(spec, true, false);
            return kbService.loadCagCorpus(spec.userId(), spec.kbId())
                    .flatMapMany(cagCorpus -> {
                        String staticCagSystemPrompt = stableSessionSystemPrompt + cagCorpus.staticReferencePrefix();
                        return runMultiTurnAgent(
                                spec, preloaded, synthReq, staticCagSystemPrompt, null,
                                null, cagBundle, null, warnings,
                                cagCorpus.sourcesJson(), cagCorpus.docSummaries(), null, null, spec.maxIterations(),
                                true, demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
                    });
        }

        // 1. AUTO 多级意图路由分支
        if ("auto".equals(mode) && intentRouterService != null) {
            String fwSlug = preloaded.framework() != null ? preloaded.framework().getSlug() : null;
            List<String> recentHistoryLines = buildRouterHistoryLines(spec.historyMessages(), 4);
            IntentRouterService.RouteRequest routeReq = new IntentRouterService.RouteRequest(
                    spec.userId(),
                    effectiveSearchQuery,
                    "auto",
                    spec.kbId(),
                    spec.frameworkId(),
                    fwSlug,
                    spec.language(),
                    spec.skillId(),
                    preloaded.config(),
                    recentHistoryLines);

            RequestTiming.Stage routeStage = timing == null ? null : timing.startStage("intent_routing");
            return intentRouterService.route(routeReq)
                    .doFinally(sig -> finishStage(routeStage, sig.name()))
                    .flatMapMany(routePlan -> dispatchAutoRoutedSessionTurn(
                            spec, preloaded, synthReq, stableSessionSystemPrompt, routePlan,
                            effectiveSearchQuery, displayedRewrittenQuery,
                            warnings, demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported));
        }

        // 未注入 IntentRouterService 时向后兼容降级
        if ("auto".equals(mode)) {
            mode = spec.kbId() != null ? "rag" : "none";
        }

        boolean useRag = "rag".equals(mode) && spec.kbId() != null;
        boolean useWiki = "wiki".equals(mode);
        boolean allowExternalTools = !"none".equals(mode);
        SessionToolBundle toolBundle = assembleStableSessionTools(spec, allowExternalTools, useRag);
        String stableSystemPrompt = stableSessionSystemPrompt;

        // 2. 显式 RAG 知识库检索分支（<reference_data> 仅尾置到当轮 user 消息，不污染 systemPrompt 与数据库；跳过冗余前置查库）
        if (useRag) {
            RagMetric ragMetric = new RagMetric();
            ragMetric.setId(UUID.randomUUID());
            ragMetric.setUserId(spec.userId());
            ragMetric.setKbId(spec.kbId());
            ragMetric.setTopK(spec.topK());
            ragMetric.setToolCallCount(0);
            ragMetric.setDemoId(demoId);
            ragMetric.setCreatedAt(Instant.now());

            long ragStart = System.nanoTime();
            return kbService.searchKbVectorWithStats(spec.userId(), spec.kbId(), effectiveSearchQuery, spec.topK())
                    .map(outcome -> {
                        if (Boolean.FALSE.equals(outcome.embeddingConfigured())) {
                            warnings.add("未配置 Embedding AI，当前使用关键词搜索，检索效果可能较差。建议在设置页配置 Embedding 以获得更好的语义检索效果。");
                        }
                        List<KbChunkSearchResult> chunks = outcome.results();
                        long retrievalMs = elapsedMillis(ragStart);
                        String referenceBlock = null;
                        String sourcesJson = null;
                        List<Map<String, Object>> retrievedSummaries = List.of();

                        if (chunks != null && !chunks.isEmpty()) {
                            referenceBlock = demoService.buildRagContext(chunks);
                            sourcesJson = demoService.buildRagSourcesJson(chunks);
                            retrievedSummaries = DemoService.summarizeKbChunks(chunks);

                            ragMetric.setRagUsed(true);
                            ragMetric.setChunkCount(chunks.size());
                            DoubleSummaryStatistics vecStats = chunks.stream()
                                    .map(KbChunkSearchResult::getVectorScore)
                                    .filter(v -> v != null && Double.isFinite(v))
                                    .mapToDouble(Double::doubleValue)
                                    .summaryStatistics();
                            if (outcome.avgVectorSimilarity() != null) {
                                ragMetric.setAvgSimilarity(outcome.avgVectorSimilarity());
                                ragMetric.setMaxSimilarity(outcome.maxVectorSimilarity());
                                ragMetric.setMinSimilarity(outcome.minVectorSimilarity());
                            } else if (vecStats.getCount() > 0) {
                                ragMetric.setAvgSimilarity(vecStats.getAverage());
                                ragMetric.setMaxSimilarity(vecStats.getMax());
                                ragMetric.setMinSimilarity(vecStats.getMin());
                            }
                            if (outcome.maxRerankScore() != null) {
                                ragMetric.setMaxRerankScore(outcome.maxRerankScore());
                            } else {
                                chunks.stream()
                                        .map(KbChunkSearchResult::getRerankScore)
                                        .filter(v -> v != null && Double.isFinite(v))
                                        .mapToDouble(Double::doubleValue)
                                        .max()
                                        .ifPresent(ragMetric::setMaxRerankScore);
                            }
                        } else {
                            ragMetric.setRagUsed(false);
                        }
                        ragMetric.setRetrievalMs((int) retrievalMs);
                        ragMetric.setBm25Count(outcome.bm25Count());
                        ragMetric.setVectorCount(outcome.vectorCount());
                        ragMetric.setMergedCount(outcome.mergedCount());
                        ragMetric.setRerankUsed(outcome.rerankUsed());

                        Boolean embCacheHit = outcome.embeddingQueried() ? outcome.embeddingCacheHit() : null;
                        Boolean semCacheHit = outcome.embeddingQueried() ? outcome.semanticCacheHit() : null;
                        return new TurnRetrievalOutcome(
                                referenceBlock, sourcesJson, retrievedSummaries, ragMetric,
                                new RetrievalCacheSignal(embCacheHit, semCacheHit));
                    })
                    .onErrorResume(e -> {
                        if (e instanceof AccessDeniedException || e instanceof ResponseStatusException) {
                            return Mono.error(e);
                        }
                        log.error("多轮对话 RAG 检索失败，降级继续生成: {}",
                                SensitiveDataSanitizer.sanitize(e.getMessage()));
                        ragMetric.setRagUsed(false);
                        return Mono.just(new TurnRetrievalOutcome(null, null, List.of(), ragMetric));
                    })
                    .flatMapMany(ret -> runMultiTurnAgent(
                            spec, preloaded, synthReq, stableSystemPrompt, ret.referenceDataBlock(),
                            displayedRewrittenQuery, toolBundle, ret.ragMetric(), warnings,
                            ret.sourcesJson(), ret.retrievedSummaries(), null, null, spec.maxIterations(),
                            false, ret.cacheSignal(), demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported));
        }

        // 3. 显式 Wiki 知识图谱检索分支
        if (useWiki) {
            RequestTiming.Stage wikiStage = timing == null ? null : timing.startStage("wiki_retrieval");
            return wikiRetrievalService.retrieveSources(spec.userId(), effectiveSearchQuery, spec.topK())
                    .doFinally(sig -> finishStage(wikiStage, sig.name()))
                    .map(outcome -> {
                        if (outcome == null || outcome.isEmpty()) {
                            return new TurnRetrievalOutcome(null, null, List.of(), null);
                        }
                        String referenceBlock = demoService.buildWikiContext(outcome);
                        String sourcesJson = demoService.buildWikiSourcesJson(outcome.sources());
                        List<Map<String, Object>> summaries = DemoService.summarizeWikiSources(outcome.sources());
                        return new TurnRetrievalOutcome(referenceBlock, sourcesJson, summaries, null);
                    })
                    .onErrorResume(e -> {
                        log.warn("多轮对话 Wiki 检索失败，降级继续生成: {}",
                                SensitiveDataSanitizer.sanitize(e.getMessage()));
                        return Mono.just(new TurnRetrievalOutcome(null, null, List.of(), null));
                    })
                    .flatMapMany(ret -> runMultiTurnAgent(
                            spec, preloaded, synthReq, stableSystemPrompt, ret.referenceDataBlock(),
                            displayedRewrittenQuery, toolBundle, null, warnings,
                            ret.sourcesJson(), ret.retrievedSummaries(), null, null, spec.maxIterations(),
                            demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported));
        }

        // 4. 无外部检索分支（none：保持恒定系统前缀与固定工具声明，通过受控无 IO Handler 零外呼护航 KV Cache）
        int directMaxIter = Math.min(spec.maxIterations(), 2);
        return runMultiTurnAgent(
                spec, preloaded, synthReq, stableSystemPrompt, null,
                displayedRewrittenQuery, toolBundle, null, warnings,
                null, List.of(), null, null, directMaxIter,
                demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
    }

    /**
     * AUTO 智能分流多轮调度（所有分支复用同一份静态系统前缀与固定工具声明，避免路由切换破坏上游 KV Cache）。
     */
    private Flux<ServerSentEvent<String>> dispatchAutoRoutedSessionTurn(
            TurnExecutionSpec spec,
            PreloadedTurnContext preloaded,
            GenerateDemoRequest synthReq,
            String stableSessionSystemPrompt,
            RoutePlan routePlan,
            String effectiveSearchQuery,
            String displayedRewrittenQuery,
            List<String> warnings,
            UUID demoId,
            long turnStartNanos,
            Instant turnStartedAt,
            RequestTiming timing,
            AtomicBoolean errorWeakSignalReported) {

        IntentTarget target = (routePlan != null && routePlan.getTarget() != null)
                ? routePlan.getTarget()
                : IntentTarget.AGENT_DEMO_TOOL;
        String routedQuery = routePlan != null
                ? routePlan.effectiveQuery(effectiveSearchQuery)
                : effectiveSearchQuery;
        String effectiveDisplayedRewrite = displayedRewrittenQuery != null
                ? displayedRewrittenQuery
                : (!routedQuery.equals(spec.rawPrompt()) ? routedQuery : null);

        ServerSentEvent<String> routeEvent = demoService.buildRouteSseEvent(routePlan);
        Map<String, Object> routeInfoMap = routePlan != null ? routePlan.toSsePayload() : Map.of();

        // 1. clarify_or_refuse：返回澄清建议、记录会话消息上下文，并异步脱敏记入评测收件箱供管理员审阅原型
        if (target == IntentTarget.CLARIFY_OR_REFUSE) {
            String clarifyAnswer = demoService.buildClarifyOrRefuseMessage(routePlan);
            long durationMs = elapsedMillis(turnStartNanos);
            if (demoService.shouldCaptureClarifyRefuse(spec.rawPrompt(), routePlan)) {
                demoService.captureWeakSignalSafely(demoService.buildWeakSignalCommand(
                        spec.userId(),
                        synthReq,
                        null,
                        timing != null ? timing.getRequestId() : null,
                        clarifyAnswer,
                        null,
                        null,
                        routePlan,
                        List.of(),
                        List.of(),
                        false));
            }

            return Mono.fromCallable(() -> {
                        DemoMessageService.TurnPersistCommand persistCmd = new DemoMessageService.TurnPersistCommand(
                                spec.userId(),
                                spec.session(),
                                spec.userMessageId(),
                                spec.assistantMessageId(),
                                null,
                                false,
                                spec.rawPrompt(),
                                effectiveDisplayedRewrite,
                                clarifyAnswer,
                                spec.language(),
                                spec.frameworkId(),
                                preloaded.config().getModel(),
                                0,
                                0,
                                spec.repairRound(),
                                durationMs,
                                new String[0],
                                List.of(),
                                List.of(),
                                routeInfoMap,
                                turnStartedAt);
                        if (spec.regenerateMode()) {
                            demoMessageService.replaceRegeneratedTurnSync(
                                    spec.triggerUserMessage(), spec.targetAssistantMessage(), persistCmd);
                        } else {
                            demoMessageService.persistCompletedTurnSync(persistCmd);
                        }
                        DemoSessionDetailResponse.ContextUsageSummary contextUsage =
                                estimatePostTurnContextUsage(
                                        spec.historyMessages(),
                                        spec.rawPrompt(),
                                        clarifyAnswer,
                                        preloaded.config(),
                                        null);
                        return buildMetadataSseEvent(
                                spec.session().getId(),
                                spec.assistantMessageId(),
                                spec.userMessageId(),
                                null,
                                effectiveDisplayedRewrite,
                                preloaded.config().getModel(),
                                0,
                                0,
                                spec.repairRound(),
                                durationMs,
                                contextUsage);
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(metadataEvent -> {
                        List<ServerSentEvent<String>> events = new ArrayList<>();
                        for (String w : warnings) {
                            if (w != null && !w.isBlank()) {
                                events.add(ServerSentEvent.<String>builder().event("warning").data(w).build());
                            }
                        }
                        if (routeEvent != null) {
                            events.add(routeEvent);
                        }
                        events.add(ServerSentEvent.<String>builder().event("text").data(clarifyAnswer).build());
                        events.add(metadataEvent);
                        events.add(ServerSentEvent.<String>builder().event("done").data("[DONE]").build());
                        return Flux.fromIterable(events);
                    });
        }

        // 2. direct_llm：零预检索直答（保持与其余分支完全一致的静态系统前缀与固定工具声明，通过受控无 IO Handler 零外呼护航 KV Cache）
        if (target == IntentTarget.DIRECT_LLM) {
            SessionToolBundle directBundle = assembleStableSessionTools(spec, false, false);
            int directMaxIter = Math.min(spec.maxIterations(), 2);
            return runMultiTurnAgent(
                    spec, preloaded, synthReq, stableSessionSystemPrompt, null,
                    effectiveDisplayedRewrite, directBundle, null, warnings,
                    null, List.of(), routeEvent, routePlan, directMaxIter,
                    demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
        }

        // 3. agent_demo_tool / kb_rag / wiki_graph / exact_search（统一使用固定工具声明与静态系统前缀，仅按策略切换运行时 Handler）
        boolean hasKb = spec.kbId() != null;

        UnifiedRetrievalService.RetrievalMode unifiedMode;
        if (target == IntentTarget.AGENT_DEMO_TOOL) {
            SessionToolBundle agentBundle = assembleStableSessionTools(spec, true, hasKb);
            boolean needsPreRetrieval = unifiedRetrievalService != null
                    && (hasKb || (routePlan != null && !routePlan.safeSecondaryTargets().isEmpty()));
            if (!needsPreRetrieval) {
                return runMultiTurnAgent(
                        spec, preloaded, synthReq, stableSessionSystemPrompt, null,
                        effectiveDisplayedRewrite, agentBundle, null, warnings,
                        null, List.of(), routeEvent, routePlan, spec.maxIterations(),
                        demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
            }
            unifiedMode = UnifiedRetrievalService.RetrievalMode.HYBRID_AUTO;
        } else {
            unifiedMode = demoService.resolveUnifiedRetrievalMode(target, routePlan, synthReq, warnings);
        }

        boolean allowKbExecution = hasKb && (target == IntentTarget.AGENT_DEMO_TOOL
                || target == IntentTarget.KB_RAG
                || target == IntentTarget.EXACT_SEARCH
                || unifiedMode == UnifiedRetrievalService.RetrievalMode.HYBRID_AUTO);
        SessionToolBundle routedBundle = assembleStableSessionTools(spec, true, allowKbExecution);

        boolean trackRagMetric = hasKb && (target == IntentTarget.KB_RAG
                || unifiedMode == UnifiedRetrievalService.RetrievalMode.HYBRID_AUTO);
        String stableSysPrompt = stableSessionSystemPrompt;

        if (unifiedRetrievalService == null) {
            return runMultiTurnAgent(
                    spec, preloaded, synthReq, stableSysPrompt, null,
                    effectiveDisplayedRewrite, routedBundle, null, warnings,
                    null, List.of(), routeEvent, routePlan, spec.maxIterations(),
                    demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
        }

        String frameworkSlug = demoService.resolveFrameworkSlugFromRoute(routePlan, preloaded.framework());
        RequestTiming.Stage retStage = timing == null ? null : timing.startStage("unified_retrieval");

        return unifiedRetrievalService.retrieve(
                        unifiedMode, spec.userId(), spec.kbId(), frameworkSlug, routedQuery, spec.topK())
                .doFinally(sig -> finishStage(retStage, sig.name()))
                .onErrorResume(e -> {
                    if (e instanceof AccessDeniedException || e instanceof ResponseStatusException) {
                        return Mono.error(e);
                    }
                    String sanitized = SensitiveDataSanitizer.sanitize(e.getMessage());
                    log.warn("多轮对话统一检索降级: mode={}, msg={}", unifiedMode, sanitized);
                    return Mono.just(UnifiedRetrievalService.UnifiedRetrievalOutcome.emptyWithWarning(
                            unifiedMode, "统一检索通道降级: " + sanitized));
                })
                .flatMapMany(outcome -> {
                    List<String> mergedWarnings = new ArrayList<>(warnings);
                    if (outcome.warnings() != null && !outcome.warnings().isEmpty()) {
                        mergedWarnings.addAll(outcome.warnings());
                    }

                    StringBuilder refBuilder = new StringBuilder();
                    if (outcome.formattedContext() != null && !outcome.formattedContext().isBlank()) {
                        refBuilder.append(outcome.formattedContext().trim());
                    }
                    if (outcome.isLowConfidence()) {
                        if (!refBuilder.isEmpty()) {
                            refBuilder.append("\n");
                        }
                        refBuilder.append("检索置信度提示：首轮预检索未命中高置信度资料；如需确认细节可按需调用已挂载工具补查，若最终仍无依据请诚实说明知识库未覆盖，切勿编造内部 API 或数据。");
                    }

                    String sourcesJson = demoService.buildUnifiedSourcesJson(outcome.items());
                    List<Map<String, Object>> retrievedSummaries = DemoService.summarizeUnifiedItems(outcome.items());
                    RagMetric ragMetric = trackRagMetric
                            ? demoService.buildRagMetricFromOutcome(spec.userId(), spec.kbId(), spec.topK(), demoId, outcome)
                            : null;

                    int effectiveMaxIter = spec.maxIterations();
                    if (routePlan != null && routePlan.getTarget() != IntentTarget.AGENT_DEMO_TOOL) {
                        effectiveMaxIter = outcome.confidenceLevel() == UnifiedRetrievalService.ConfidenceLevel.HIGH
                                ? Math.min(spec.maxIterations(), 2)
                                : Math.min(spec.maxIterations(), Math.max(2, outcome.recommendedToolRounds() + 1));
                    }

                    RetrievalCacheSignal cacheSignal = outcome.embeddingQueried()
                            ? new RetrievalCacheSignal(outcome.embeddingCacheHit(), outcome.semanticCacheHit())
                            : null;

                    return runMultiTurnAgent(
                            spec, preloaded, synthReq, stableSysPrompt,
                            refBuilder.isEmpty() ? null : refBuilder.toString(),
                            effectiveDisplayedRewrite, routedBundle, ragMetric, mergedWarnings,
                            sourcesJson, retrievedSummaries, routeEvent, routePlan, effectiveMaxIter,
                            false, cacheSignal, demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
                });
    }

    private Flux<ServerSentEvent<String>> runMultiTurnAgent(
            TurnExecutionSpec spec,
            PreloadedTurnContext preloaded,
            GenerateDemoRequest synthReq,
            String stableSystemPrompt,
            String referenceDataBlock,
            String displayedRewrittenQuery,
            SessionToolBundle toolBundle,
            RagMetric finalRagMetric,
            List<String> warnings,
            String sourcesJson,
            List<Map<String, Object>> retrievedChunkSummaries,
            ServerSentEvent<String> routeEvent,
            RoutePlan routePlan,
            int maxIterations,
            UUID demoId,
            long turnStartNanos,
            Instant turnStartedAt,
            RequestTiming timing,
            AtomicBoolean errorWeakSignalReported) {
        return runMultiTurnAgent(
                spec, preloaded, synthReq, stableSystemPrompt, referenceDataBlock,
                displayedRewrittenQuery, toolBundle, finalRagMetric, warnings,
                sourcesJson, retrievedChunkSummaries, routeEvent, routePlan, maxIterations,
                false, null, demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
    }

    private Flux<ServerSentEvent<String>> runMultiTurnAgent(
            TurnExecutionSpec spec,
            PreloadedTurnContext preloaded,
            GenerateDemoRequest synthReq,
            String stableSystemPrompt,
            String referenceDataBlock,
            String displayedRewrittenQuery,
            SessionToolBundle toolBundle,
            RagMetric finalRagMetric,
            List<String> warnings,
            String sourcesJson,
            List<Map<String, Object>> retrievedChunkSummaries,
            ServerSentEvent<String> routeEvent,
            RoutePlan routePlan,
            int maxIterations,
            boolean cagModeActive,
            UUID demoId,
            long turnStartNanos,
            Instant turnStartedAt,
            RequestTiming timing,
            AtomicBoolean errorWeakSignalReported) {
        return runMultiTurnAgent(
                spec, preloaded, synthReq, stableSystemPrompt, referenceDataBlock,
                displayedRewrittenQuery, toolBundle, finalRagMetric, warnings,
                sourcesJson, retrievedChunkSummaries, routeEvent, routePlan, maxIterations,
                cagModeActive, null, demoId, turnStartNanos, turnStartedAt, timing, errorWeakSignalReported);
    }

    private Flux<ServerSentEvent<String>> runMultiTurnAgent(
            TurnExecutionSpec spec,
            PreloadedTurnContext preloaded,
            GenerateDemoRequest synthReq,
            String stableSystemPrompt,
            String referenceDataBlock,
            String displayedRewrittenQuery,
            SessionToolBundle toolBundle,
            RagMetric finalRagMetric,
            List<String> warnings,
            String sourcesJson,
            List<Map<String, Object>> retrievedChunkSummaries,
            ServerSentEvent<String> routeEvent,
            RoutePlan routePlan,
            int maxIterations,
            boolean cagModeActive,
            RetrievalCacheSignal retrievalCacheSignal,
            UUID demoId,
            long turnStartNanos,
            Instant turnStartedAt,
            RequestTiming timing,
            AtomicBoolean errorWeakSignalReported) {

        UserAiConfig config = preloaded.config();
        List<AiFunction> tools = toolBundle != null ? toolBundle.tools() : List.of();
        Map<String, ToolHandler> handlers = toolBundle != null ? toolBundle.handlers() : Map.of();
        boolean allowLinksExecution = toolBundle != null && toolBundle.allowLinksExecution();
        boolean allowKbExecution = toolBundle != null && toolBundle.allowKbExecution();
        Map<String, AtomicInteger> toolCallCounts = new ConcurrentHashMap<>();
        StringBuffer outputCollector = new StringBuffer();
        StringBuffer currentThoughtSegment = new StringBuffer();

        // 供 EvalBadcaseService 弱信号使用的工具轨迹
        List<Map<String, Object>> evalToolTrajectory = Collections.synchronizedList(new ArrayList<>());
        // 供前端历史重放 ReActTrace 展示的完整推理轨迹（含合并后的 thought 与配对 toolCallId 的工具调用）
        List<Map<String, Object>> persistedTrace = Collections.synchronizedList(new ArrayList<>());

        AtomicInteger toolRoundsCounter = new AtomicInteger(0);
        AtomicBoolean hasError = new AtomicBoolean(false);
        AtomicBoolean usageRecorded = new AtomicBoolean(false);
        AtomicReference<ContextOrchestrator.OrchestrationResult> lastOrchestrationRef = new AtomicReference<>();
        AtomicReference<ResponseStatusException> businessStatusErrorRef = new AtomicReference<>();
        LlmUsageCapture usageCapture = new LlmUsageCapture();
        String requestId = timing != null ? timing.getRequestId() : null;

        // 纯净历史：绝不携带旧轮次的 <reference_data> 与 <turn_context>
        List<AiProviderAdapter.ChatMessage> chatHistory = demoMessageService.toChatHistory(spec.historyMessages());

        // 当轮发给模型的 user 消息：仅在此处尾置 <reference_data> 与临时 <turn_context> 调度提示（不改静态 systemPrompt，不落库）
        String basePromptForModel = buildModelUserPromptWithRepairHint(spec.rawPrompt(), spec.repairRound());
        String userWithReference = contextOrchestrator.appendReferenceDataToUserMessage(
                basePromptForModel, referenceDataBlock);
        boolean hasReferenceData = referenceDataBlock != null && referenceDataBlock.contains("<reference_data");
        String turnContextHint = buildTurnContextHint(
                allowLinksExecution, allowKbExecution, cagModeActive, hasReferenceData);
        String modelUserMessage = appendTurnContextHint(userWithReference, turnContextHint);

        // 无来源时避免 Flux.empty().concatWith(...) 触发 Reactor FluxConcatArray 空源切换并发竞态（reactor-core #4442）
        Flux<AiChunk> coreAiFlux = Flux.defer(() -> {
            RequestTiming.Stage llmStage = timing == null ? null : timing.startStage("llm_generation");
            return reactAgent.runWithHistory(
                            config,
                            stableSystemPrompt,
                            chatHistory,
                            modelUserMessage,
                            tools,
                            handlers,
                            maxIterations,
                            toolCallCounts,
                            contextOrchestrator)
                    .contextWrite(LlmUsageCapture.attach(usageCapture))
                    .contextWrite(ContextOrchestrator.attachCapture(lastOrchestrationRef))
                    .contextWrite(ReActAgent.attachBusinessStatusErrorRef(businessStatusErrorRef))
                    .doFinally(sig -> finishStage(llmStage, sig.name()));
        });
        Flux<AiChunk> aiFlux = sourcesJson != null
                ? Flux.concat(Flux.just(AiChunk.sources(sourcesJson)), coreAiFlux)
                : coreAiFlux;

        Flux<ServerSentEvent<String>> streamFlux = aiFlux
                .concatMap(chunk -> {
                    if (chunk.getType() == AiChunkType.THOUGHT && chunk.getContent() != null) {
                        currentThoughtSegment.append(chunk.getContent());
                    } else if (currentThoughtSegment.length() > 0
                            && (chunk.getType() == AiChunkType.TOOL_CALL
                            || chunk.getType() == AiChunkType.TEXT
                            || chunk.getType() == AiChunkType.DONE)) {
                        flushThoughtSegment(persistedTrace, currentThoughtSegment);
                    }

                    if (chunk.getType() == AiChunkType.TEXT && chunk.getContent() != null) {
                        outputCollector.append(chunk.getContent());
                    }
                    if (chunk.getType() == AiChunkType.TOOL_CALL) {
                        toolRoundsCounter.incrementAndGet();
                        DemoService.recordToolCallStep(
                                evalToolTrajectory,
                                chunk.getToolCallId(),
                                chunk.getFunctionName(),
                                chunk.getArguments());
                        recordPersistedToolCall(persistedTrace, chunk);
                    }
                    if (chunk.getType() == AiChunkType.TOOL_RESULT) {
                        DemoService.attachToolResultStep(
                                evalToolTrajectory,
                                chunk.getToolCallId(),
                                chunk.getFunctionName(),
                                chunk.getContent(),
                                chunk.isError());
                        attachPersistedToolResult(persistedTrace, chunk);
                    }
                    if (chunk.getType() == AiChunkType.ERROR) {
                        hasError.set(true);
                        boolean isBusinessQuotaError =
                                DemoService.isManagedQuotaOrStatusException(businessStatusErrorRef.get());
                        if (!isBusinessQuotaError && timing != null) {
                            String sanitizedErr = SensitiveDataSanitizer.sanitize(chunk.getContent());
                            timing.markLogicalError("AI_ERROR", sanitizedErr, sanitizedErr);
                        }
                    }

                    if (chunk.getType() == AiChunkType.DONE) {
                        flushThoughtSegment(persistedTrace, currentThoughtSegment);
                        String fullOutput = outputCollector.toString();
                        List<Map<String, Object>> evalTrajSnap = DemoService.snapshotToolTrajectory(evalToolTrajectory);
                        boolean shouldPersist = !hasError.get() && !fullOutput.isEmpty() && spec.userId() != null;

                        if (!shouldPersist) {
                            boolean isBusinessQuotaError =
                                    DemoService.isManagedQuotaOrStatusException(businessStatusErrorRef.get());
                            if (hasError.get() && !isBusinessQuotaError && errorWeakSignalReported.compareAndSet(false, true)) {
                                demoService.captureWeakSignalSafely(demoService.buildWeakSignalCommand(
                                        spec.userId(), synthReq, demoId, requestId, fullOutput,
                                        finalRagMetric, toolCallCounts, routePlan,
                                        retrievedChunkSummaries, evalTrajSnap, true));
                            }
                            if (spec.userId() != null && llmUsageService != null
                                    && (usageCapture.hasActualUsage() || !fullOutput.isEmpty())
                                    && usageRecorded.compareAndSet(false, true)) {
                                LlmUsageCapture.UsageSnapshot partialUsage = usageCapture.resolve(
                                        tokenCounterService, config.getModel(),
                                        stableSystemPrompt, modelUserMessage, fullOutput);
                                return llmUsageService.recordUsage(
                                                spec.userId(), LlmUsageService.MODULE_DEMO,
                                                config.getProvider(), config.getModel(), partialUsage, requestId)
                                        .thenReturn(demoService.toSseEvent(chunk))
                                        .flux();
                            }
                            return Flux.just(demoService.toSseEvent(chunk));
                        }

                        LlmUsageCapture.UsageSnapshot resolvedUsage = usageCapture.resolve(
                                tokenCounterService, config.getModel(),
                                stableSystemPrompt, modelUserMessage, fullOutput);
                        boolean shouldRecordUsage = usageRecorded.compareAndSet(false, true);
                        int totalTokens = resolvedUsage != null ? resolvedUsage.totalTokens() : 0;
                        int promptTokens = resolvedUsage != null ? Math.max(0, resolvedUsage.promptTokens()) : 0;
                        int completionTokens = resolvedUsage != null ? Math.max(0, resolvedUsage.completionTokens()) : 0;
                        int cachedTokens = resolvedUsage != null
                                ? Math.min(promptTokens, Math.max(0, resolvedUsage.cachedTokens()))
                                : 0;
                        boolean usageEstimated = resolvedUsage == null || resolvedUsage.estimated();
                        Double turnKvCacheHitRate = (!usageEstimated && promptTokens > 0)
                                ? roundRatio((double) cachedTokens / promptTokens)
                                : null;
                        Boolean embeddingCacheHit = retrievalCacheSignal != null
                                ? retrievalCacheSignal.embeddingCacheHit()
                                : null;
                        Boolean semanticCacheHit = retrievalCacheSignal != null
                                ? retrievalCacheSignal.semanticCacheHit()
                                : null;
                        int reactRounds = Math.max(1, toolRoundsCounter.get() > 0 ? 2 : 1);
                        long durationMs = elapsedMillis(turnStartNanos);

                        List<Map<String, Object>> parsedSources = parseSourcesJsonToList(sourcesJson);
                        List<Map<String, Object>> persistedTraceSnap = DemoService.snapshotToolTrajectory(persistedTrace);
                        Map<String, Object> routeInfoMap = routePlan != null ? routePlan.toSsePayload() : Map.of();
                        DemoSessionDetailResponse.ContextUsageSummary contextUsage =
                                estimatePostTurnContextUsage(
                                        spec.historyMessages(),
                                        spec.rawPrompt(),
                                        fullOutput,
                                        config,
                                        lastOrchestrationRef.get());

                        Map<String, Object> currentTurnCacheMeta = new LinkedHashMap<>();
                        if (promptTokens > 0 || completionTokens > 0 || cachedTokens > 0) {
                            currentTurnCacheMeta.put("promptTokens", promptTokens);
                            currentTurnCacheMeta.put("completionTokens", completionTokens);
                            currentTurnCacheMeta.put("cachedTokens", cachedTokens);
                            currentTurnCacheMeta.put("usageEstimated", usageEstimated);
                        }
                        if (embeddingCacheHit != null) {
                            currentTurnCacheMeta.put("embeddingCacheHit", embeddingCacheHit);
                        }
                        if (semanticCacheHit != null) {
                            currentTurnCacheMeta.put("semanticCacheHit", semanticCacheHit);
                        }
                        DemoSessionDetailResponse.CacheEfficiencySummary cacheEfficiency =
                                computeSessionCacheEfficiency(
                                        spec.historyMessages(),
                                        spec.regenerateMode() ? spec.targetAssistantMessage() : null,
                                        currentTurnCacheMeta);

                        ServerSentEvent<String> metadataEvent = buildMetadataSseEvent(
                                spec.session().getId(),
                                spec.assistantMessageId(),
                                spec.userMessageId(),
                                demoId,
                                displayedRewrittenQuery,
                                config.getModel(),
                                totalTokens,
                                reactRounds,
                                spec.repairRound(),
                                durationMs,
                                contextUsage,
                                promptTokens,
                                completionTokens,
                                cachedTokens,
                                usageEstimated,
                                turnKvCacheHitRate,
                                embeddingCacheHit,
                                semanticCacheHit,
                                cacheEfficiency);

                        List<ServerSentEvent<String>> tailEvents = new ArrayList<>(3);
                        if (cagModeActive && (resolvedUsage == null || resolvedUsage.cachedTokens() <= 0)) {
                            tailEvents.add(ServerSentEvent.<String>builder()
                                    .event("warning")
                                    .data("全库精读 CAG 首次冷写提示：本次上游返回 cachedTokens=0，整库静态前缀已按标准输入计费写入缓存，后续多轮追问将复用前缀降本。")
                                    .build());
                        }
                        tailEvents.add(metadataEvent);
                        tailEvents.add(demoService.toSseEvent(chunk));

                        return Mono.fromRunnable(() -> persistCompletedSessionTurnSync(
                                        spec, config, synthReq, fullOutput, displayedRewrittenQuery,
                                        demoId, totalTokens, reactRounds, durationMs,
                                        parsedSources, persistedTraceSnap, routeInfoMap,
                                        finalRagMetric, toolCallCounts, routePlan,
                                        retrievedChunkSummaries, evalTrajSnap,
                                        resolvedUsage, shouldRecordUsage, requestId, turnStartedAt,
                                        retrievalCacheSignal))
                                .subscribeOn(Schedulers.boundedElastic())
                                .thenMany(Flux.fromIterable(tailEvents));
                    }

                    return Flux.just(demoService.toSseEvent(chunk));
                })
                .doOnCancel(() -> {
                    // 客户端取消时：绝不保存半成品消息，regenerate 模式下原助手消息与旧 Demo 完好无损；仅异步补记已消耗 Token
                    String partialOutput = outputCollector.toString();
                    if (spec.userId() != null && llmUsageService != null
                            && (!partialOutput.isEmpty() || usageCapture.hasActualUsage())
                            && usageRecorded.compareAndSet(false, true)) {
                        LlmUsageCapture.UsageSnapshot cancelUsage = usageCapture.resolve(
                                tokenCounterService, config.getModel(),
                                stableSystemPrompt, modelUserMessage, partialOutput);
                        if (cancelUsage != null && !cancelUsage.isEmpty()) {
                            llmUsageService.recordUsage(
                                            spec.userId(),
                                            LlmUsageService.MODULE_DEMO,
                                            config.getProvider(),
                                            config.getModel(),
                                            cancelUsage,
                                            requestId)
                                    .subscribe(
                                            saved -> {},
                                            err -> log.warn("多轮对话取消补记 llm_usage 失败: {}",
                                                    SensitiveDataSanitizer.sanitize(err.getMessage())));
                        }
                    }
                })
                .doOnError(e -> {
                    String partialOutput = outputCollector.toString();
                    if (spec.userId() != null && llmUsageService != null
                            && (!partialOutput.isEmpty() || usageCapture.hasActualUsage())
                            && usageRecorded.compareAndSet(false, true)) {
                        LlmUsageCapture.UsageSnapshot errUsage = usageCapture.resolve(
                                tokenCounterService, config.getModel(),
                                stableSystemPrompt, modelUserMessage, partialOutput);
                        if (errUsage != null && !errUsage.isEmpty()) {
                            llmUsageService.recordUsage(
                                            spec.userId(),
                                            LlmUsageService.MODULE_DEMO,
                                            config.getProvider(),
                                            config.getModel(),
                                            errUsage,
                                            requestId)
                                    .subscribe(
                                            saved -> {},
                                            err -> log.warn("多轮对话异常补记 llm_usage 失败: {}",
                                                    SensitiveDataSanitizer.sanitize(err.getMessage())));
                        }
                    }
                    if (!(e instanceof AccessDeniedException) && !(e instanceof ResponseStatusException)) {
                        if (errorWeakSignalReported.compareAndSet(false, true)) {
                            demoService.captureWeakSignalSafely(demoService.buildWeakSignalCommand(
                                    spec.userId(), synthReq, demoId, requestId, partialOutput,
                                    finalRagMetric, toolCallCounts, routePlan,
                                    retrievedChunkSummaries, DemoService.snapshotToolTrajectory(evalToolTrajectory), true));
                        }
                    }
                });

        List<ServerSentEvent<String>> leadingEvents = new ArrayList<>();
        if (warnings != null) {
            for (String w : warnings) {
                if (w != null && !w.isBlank()) {
                    leadingEvents.add(ServerSentEvent.<String>builder().event("warning").data(w).build());
                }
            }
        }
        if (routeEvent != null) {
            leadingEvents.add(routeEvent);
        }
        if (!leadingEvents.isEmpty()) {
            streamFlux = Flux.fromIterable(leadingEvents).concatWith(streamFlux);
        }

        Flux<ServerSentEvent<String>> trackedFlux = streamFlux.doOnNext(evt -> {
            if (timing == null) {
                return;
            }
            timing.markFirstEvent();
            if ("text".equals(evt.event())) {
                timing.markFirstText();
            }
        });
        return DemoService.withSseHeartbeat(trackedFlux, DemoService.SSE_HEARTBEAT_INTERVAL);
    }

    private void persistCompletedSessionTurnSync(
            TurnExecutionSpec spec,
            UserAiConfig config,
            GenerateDemoRequest synthReq,
            String fullOutput,
            String rewrittenQuery,
            UUID demoId,
            int totalTokens,
            int reactRounds,
            long durationMs,
            List<Map<String, Object>> parsedSources,
            List<Map<String, Object>> persistedTrace,
            Map<String, Object> routeInfoMap,
            RagMetric finalRagMetric,
            Map<String, AtomicInteger> toolCallCounts,
            RoutePlan routePlan,
            List<Map<String, Object>> retrievedChunkSummaries,
            List<Map<String, Object>> evalToolTrajectory,
            LlmUsageCapture.UsageSnapshot resolvedUsage,
            boolean shouldRecordUsage,
            String requestId,
            Instant turnStartedAt,
            RetrievalCacheSignal retrievalCacheSignal) {

        String titleSeed = DemoMessageService.buildAutoSessionTitle(spec.rawPrompt());
        String[] tags = demoService.extractKeywords(spec.rawPrompt(), titleSeed);
        int promptTokens = resolvedUsage != null ? Math.max(0, resolvedUsage.promptTokens()) : 0;
        int completionTokens = resolvedUsage != null ? Math.max(0, resolvedUsage.completionTokens()) : 0;
        int cachedTokens = resolvedUsage != null
                ? Math.min(promptTokens, Math.max(0, resolvedUsage.cachedTokens()))
                : 0;
        boolean usageEstimated = resolvedUsage == null || resolvedUsage.estimated();

        DemoMessageService.TurnPersistCommand cmd = new DemoMessageService.TurnPersistCommand(
                spec.userId(),
                spec.session(),
                spec.userMessageId(),
                spec.assistantMessageId(),
                demoId,
                true,
                spec.rawPrompt(),
                rewrittenQuery,
                fullOutput,
                spec.language(),
                spec.frameworkId(),
                config != null ? config.getModel() : null,
                totalTokens,
                reactRounds,
                spec.repairRound(),
                durationMs,
                tags,
                parsedSources,
                persistedTrace,
                routeInfoMap,
                turnStartedAt,
                promptTokens,
                completionTokens,
                cachedTokens,
                usageEstimated,
                retrievalCacheSignal != null ? retrievalCacheSignal.embeddingCacheHit() : null,
                retrievalCacheSignal != null ? retrievalCacheSignal.semanticCacheHit() : null);

        if (spec.regenerateMode()) {
            demoMessageService.replaceRegeneratedTurnSync(
                    spec.triggerUserMessage(), spec.targetAssistantMessage(), cmd);
        } else {
            demoMessageService.persistCompletedTurnSync(cmd);
        }

        if (shouldRecordUsage && llmUsageService != null && resolvedUsage != null && !resolvedUsage.isEmpty()) {
            llmUsageService.recordUsageSync(
                    spec.userId(),
                    LlmUsageService.MODULE_DEMO,
                    config != null ? config.getProvider() : null,
                    config != null ? config.getModel() : null,
                    resolvedUsage,
                    requestId);
        }

        if (finalRagMetric != null && ragMetricMapper != null) {
            try {
                AtomicInteger kbCalls = toolCallCounts != null ? toolCallCounts.get("search_kb") : null;
                finalRagMetric.setToolCallCount(kbCalls != null ? kbCalls.get() : 0);
                ragMetricMapper.insert(finalRagMetric);
            } catch (Exception e) {
                log.warn("保存多轮对话 RAG 指标失败: {}", e.getMessage());
            }
        }

        demoService.captureWeakSignalSafely(demoService.buildWeakSignalCommand(
                spec.userId(), synthReq, demoId, requestId, fullOutput,
                finalRagMetric, toolCallCounts, routePlan, retrievedChunkSummaries, evalToolTrajectory, false));
    }

    // ==================== 辅助构建与参数校验 ====================

    private DemoSession loadOwnedSessionSync(UUID userId, UUID sessionId) {
        DemoSession session = demoSessionMapper.selectById(sessionId);
        if (session == null) {
            throw new NoSuchElementException("会话不存在");
        }
        if (!userId.equals(session.getUserId())) {
            throw new AccessDeniedException("无权访问此会话");
        }
        return session;
    }

    private void verifyKbOwnershipIfPresentSync(UUID userId, UUID kbId) {
        if (kbId == null || knowledgeBaseMapper == null) {
            return;
        }
        KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
        if (kb == null) {
            throw new NoSuchElementException("关联知识库不存在");
        }
        if (!userId.equals(kb.getUserId())) {
            throw new AccessDeniedException("无权访问他人知识库");
        }
    }

    private TurnExecutionSpec buildTurnSpecForSend(UUID userId,
                                                   DemoSession session,
                                                   List<DemoMessage> history,
                                                   SendSessionMessageRequest req,
                                                   String requestedSourceOverride,
                                                   int repairRound) {
        String rawPrompt = req.getPrompt().trim();
        String lang = nonBlankOr(req.getLanguage(), nonBlankOr(session.getLanguage(), null));
        UUID fwId = req.getFrameworkId() != null ? req.getFrameworkId() : session.getFrameworkId();
        UUID kbId = req.getKbId() != null ? req.getKbId() : session.getKbId();
        UUID skillId = req.getSkillId() != null ? req.getSkillId() : session.getSkillId();
        int topK = normalizeTopK(req.getTopK() != null ? req.getTopK() : session.getTopK());
        String source = requestedSourceOverride != null
                ? requestedSourceOverride
                : validateAndNormalizeRetrievalSource(session.getRetrievalSource(), "auto");
        boolean cagMode = req.getCagMode() != null ? req.getCagMode() : Boolean.TRUE.equals(session.getCagMode());
        UUID aiConfigId = req.getAiConfigId() != null ? req.getAiConfigId() : session.getAiConfigId();
        boolean configOverridden = req.getAiConfigId() != null
                && !req.getAiConfigId().equals(session.getAiConfigId());
        String aiModel = (req.getAiModel() != null && !req.getAiModel().isBlank())
                ? req.getAiModel().trim()
                : (configOverridden ? null : session.getAiModel());
        int maxIter = req.getMaxIterations() != null ? Math.max(1, Math.min(req.getMaxIterations(), 8)) : 5;

        return new TurnExecutionSpec(
                userId,
                session,
                history != null ? history : List.of(),
                rawPrompt,
                lang,
                fwId,
                kbId,
                skillId,
                topK,
                source,
                cagMode,
                aiConfigId,
                aiModel,
                repairRound,
                maxIter,
                UUID.randomUUID(),
                UUID.randomUUID(),
                false,
                null,
                null);
    }

    private TurnExecutionSpec buildTurnSpecForRegenerate(UUID userId,
                                                         DemoSession session,
                                                         DemoMessageService.RegenerateContext regenCtx) {
        DemoMessage triggerUser = regenCtx.triggerUserMessage();
        DemoMessage targetAssistant = regenCtx.targetAssistantMessage();
        String rawPrompt = DemoMessageService.stripReferenceData(triggerUser.getContent()).trim();
        String lang = nonBlankOr(session.getLanguage(), null);
        int topK = normalizeTopK(session.getTopK());
        String source = validateAndNormalizeRetrievalSource(session.getRetrievalSource(), "auto");
        boolean cagMode = Boolean.TRUE.equals(session.getCagMode());

        return new TurnExecutionSpec(
                userId,
                session,
                regenCtx.historyBeforeTurn(),
                rawPrompt,
                lang,
                session.getFrameworkId(),
                session.getKbId(),
                session.getSkillId(),
                topK,
                source,
                cagMode,
                session.getAiConfigId(),
                session.getAiModel(),
                0,
                5,
                triggerUser.getId(),
                targetAssistant.getId(),
                true,
                triggerUser,
                targetAssistant);
    }

    private GenerateDemoRequest toSyntheticDemoRequest(TurnExecutionSpec spec) {
        GenerateDemoRequest req = new GenerateDemoRequest();
        req.setPrompt(spec.rawPrompt());
        req.setLanguage(spec.language());
        req.setFrameworkId(spec.frameworkId());
        req.setKbId(spec.kbId());
        req.setSkillId(spec.skillId());
        req.setTopK(spec.topK());
        req.setRetrievalSource(spec.retrievalSource());
        req.setCagMode(spec.cagMode());
        req.setMaxIterations(spec.maxIterations());
        return req;
    }

    private ServerSentEvent<String> buildMetadataSseEvent(UUID sessionId,
                                                          UUID messageId,
                                                          UUID userMessageId,
                                                          UUID demoId,
                                                          String rewrittenQuery,
                                                          String modelName,
                                                          int tokensUsed,
                                                          int reactRounds,
                                                          int repairRound,
                                                          long durationMs,
                                                          DemoSessionDetailResponse.ContextUsageSummary contextUsage) {
        return buildMetadataSseEvent(
                sessionId, messageId, userMessageId, demoId, rewrittenQuery, modelName,
                tokensUsed, reactRounds, repairRound, durationMs, contextUsage,
                0, 0, 0, true, null, null, null, null);
    }

    private ServerSentEvent<String> buildMetadataSseEvent(UUID sessionId,
                                                          UUID messageId,
                                                          UUID userMessageId,
                                                          UUID demoId,
                                                          String rewrittenQuery,
                                                          String modelName,
                                                          int tokensUsed,
                                                          int reactRounds,
                                                          int repairRound,
                                                          long durationMs,
                                                          DemoSessionDetailResponse.ContextUsageSummary contextUsage,
                                                          int promptTokens,
                                                          int completionTokens,
                                                          int cachedTokens,
                                                          boolean usageEstimated,
                                                          Double kvCacheHitRate,
                                                          Boolean embeddingCacheHit,
                                                          Boolean semanticCacheHit,
                                                          DemoSessionDetailResponse.CacheEfficiencySummary cacheEfficiency) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId.toString());
        payload.put("messageId", messageId.toString());
        if (userMessageId != null) {
            payload.put("userMessageId", userMessageId.toString());
        }
        if (demoId != null) {
            payload.put("demoId", demoId.toString());
        }
        if (rewrittenQuery != null && !rewrittenQuery.isBlank()) {
            payload.put("rewrittenQuery", rewrittenQuery);
        }
        if (modelName != null && !modelName.isBlank()) {
            payload.put("model", modelName);
        }
        payload.put("tokensUsed", Math.max(0, tokensUsed));
        if (promptTokens > 0 || completionTokens > 0 || cachedTokens > 0) {
            payload.put("promptTokens", Math.max(0, promptTokens));
            payload.put("completionTokens", Math.max(0, completionTokens));
            payload.put("cachedTokens", Math.max(0, cachedTokens));
            payload.put("usageEstimated", usageEstimated);
        }
        if (kvCacheHitRate != null) {
            payload.put("kvCacheHitRate", kvCacheHitRate);
        }
        if (embeddingCacheHit != null) {
            payload.put("embeddingCacheHit", embeddingCacheHit);
        }
        if (semanticCacheHit != null) {
            payload.put("semanticCacheHit", semanticCacheHit);
        }
        payload.put("reactRounds", Math.max(0, reactRounds));
        payload.put("repairRound", Math.max(0, repairRound));
        payload.put("durationMs", Math.max(0L, durationMs));
        if (contextUsage != null) {
            payload.put("contextUsage", contextUsage);
        }
        if (cacheEfficiency != null) {
            payload.put("cacheEfficiency", cacheEfficiency);
        }

        try {
            return ServerSentEvent.<String>builder()
                    .event("metadata")
                    .data(objectMapper.writeValueAsString(payload))
                    .build();
        } catch (Exception e) {
            return ServerSentEvent.<String>builder()
                    .event("metadata")
                    .data("{\"sessionId\":\"" + sessionId + "\",\"messageId\":\"" + messageId + "\"}")
                    .build();
        }
    }

    /**
     * 汇总多轮会话的真实缓存效率（LLM Prefix KV Cache 累计/热轮次命中率 + 检索层 Embedding / semantic_cache 命中率）。
     */
    static DemoSessionDetailResponse.CacheEfficiencySummary computeSessionCacheEfficiency(
            List<DemoMessage> messages,
            DemoMessage excludedAssistantMsg,
            Map<String, Object> extraAssistantMeta) {
        List<Map<String, Object>> metas = new ArrayList<>();
        if (messages != null) {
            UUID excludedId = excludedAssistantMsg != null ? excludedAssistantMsg.getId() : null;
            for (DemoMessage msg : messages) {
                if (msg == null || !"assistant".equalsIgnoreCase(msg.getRole())) {
                    continue;
                }
                if (excludedId != null && excludedId.equals(msg.getId())) {
                    continue;
                }
                if (msg.getMetadata() != null && !msg.getMetadata().isEmpty()) {
                    metas.add(msg.getMetadata());
                }
            }
        }
        if (extraAssistantMeta != null && !extraAssistantMeta.isEmpty()) {
            metas.add(extraAssistantMeta);
        }

        long totalPrompt = 0L;
        long totalCached = 0L;
        long warmPrompt = 0L;
        long warmCached = 0L;
        int measuredTurns = 0;
        int warmTurns = 0;
        int embeddingCalls = 0;
        int embeddingHits = 0;
        int semanticCalls = 0;
        int semanticHits = 0;

        for (Map<String, Object> meta : metas) {
            int prompt = readIntMeta(meta, "promptTokens");
            int cached = readIntMeta(meta, "cachedTokens");
            boolean estimated = readBooleanMeta(meta, "usageEstimated", false);
            if (!estimated && prompt > 0) {
                int clampedCached = Math.min(prompt, Math.max(0, cached));
                measuredTurns++;
                totalPrompt += prompt;
                totalCached += clampedCached;
                if (measuredTurns >= 2) {
                    warmTurns++;
                    warmPrompt += prompt;
                    warmCached += clampedCached;
                }
            }

            Boolean embHit = readNullableBooleanMeta(meta, "embeddingCacheHit");
            if (embHit != null) {
                embeddingCalls++;
                if (embHit) {
                    embeddingHits++;
                }
            }
            Boolean semHit = readNullableBooleanMeta(meta, "semanticCacheHit");
            if (semHit != null) {
                semanticCalls++;
                if (semHit) {
                    semanticHits++;
                }
            }
        }

        if (measuredTurns == 0 && embeddingCalls == 0 && semanticCalls == 0) {
            return null;
        }

        double kvRate = totalPrompt > 0 ? roundRatio((double) totalCached / totalPrompt) : 0.0;
        double warmKvRate = warmPrompt > 0 ? roundRatio((double) warmCached / warmPrompt) : 0.0;
        double embRate = embeddingCalls > 0 ? roundRatio((double) embeddingHits / embeddingCalls) : 0.0;
        double semRate = semanticCalls > 0 ? roundRatio((double) semanticHits / semanticCalls) : 0.0;

        return new DemoSessionDetailResponse.CacheEfficiencySummary(
                totalPrompt,
                totalCached,
                kvRate,
                warmPrompt,
                warmCached,
                warmKvRate,
                measuredTurns,
                warmTurns,
                embeddingCalls,
                embeddingHits,
                embRate,
                semanticCalls,
                semanticHits,
                semRate
        );
    }

    private static int readIntMeta(Map<String, Object> meta, String key) {
        if (meta == null) {
            return 0;
        }
        Object val = meta.get(key);
        if (val instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Math.max(0, Integer.parseInt(s.trim()));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static boolean readBooleanMeta(Map<String, Object> meta, String key, boolean defaultValue) {
        Boolean val = readNullableBooleanMeta(meta, key);
        return val != null ? val : defaultValue;
    }

    private static Boolean readNullableBooleanMeta(Map<String, Object> meta, String key) {
        if (meta == null || !meta.containsKey(key) || meta.get(key) == null) {
            return null;
        }
        Object val = meta.get(key);
        if (val instanceof Boolean b) {
            return b;
        }
        if (val instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(s.trim())) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static double roundRatio(double ratio) {
        if (!Double.isFinite(ratio)) {
            return 0.0;
        }
        double clamped = Math.max(0.0, Math.min(1.0, ratio));
        return Math.round(clamped * 10000.0) / 10000.0;
    }

    private Mono<UserAiConfig> resolveSessionConfigQuietly(UUID userId, DemoSession session) {
        if (aiConfigService == null || userId == null) {
            return Mono.empty();
        }
        if (session != null && session.getAiConfigId() != null) {
            return aiConfigService.getDecryptedConfigForSession(
                            userId, session.getAiConfigId(), session.getAiModel())
                    .onErrorResume(e -> Mono.empty());
        }
        return aiConfigService.getActiveDecryptedConfig(userId)
                .onErrorResume(e -> Mono.empty());
    }

    DemoSessionDetailResponse.ContextUsageSummary estimatePostTurnContextUsage(
            List<DemoMessage> historyBeforeTurn,
            String rawUserPrompt,
            String assistantOutput,
            UserAiConfig config,
            ContextOrchestrator.OrchestrationResult roundOrchestration) {
        List<AiProviderAdapter.ChatMessage> nextHistory = new ArrayList<>();
        if (historyBeforeTurn != null && !historyBeforeTurn.isEmpty()) {
            nextHistory.addAll(demoMessageService.toChatHistory(historyBeforeTurn));
        }
        if (rawUserPrompt != null && !rawUserPrompt.isBlank()) {
            nextHistory.add(AiProviderAdapter.ChatMessage.user(rawUserPrompt));
        }
        if (assistantOutput != null && !assistantOutput.isBlank()) {
            nextHistory.add(AiProviderAdapter.ChatMessage.assistant(assistantOutput));
        }
        return buildContextUsageSummary(nextHistory, config, roundOrchestration);
    }

    DemoSessionDetailResponse.ContextUsageSummary estimateSessionContextUsage(
            List<DemoMessage> messages,
            UserAiConfig config,
            ContextOrchestrator.OrchestrationResult roundOrchestration) {
        List<AiProviderAdapter.ChatMessage> chatHistory =
                messages != null ? demoMessageService.toChatHistory(messages) : List.of();
        return buildContextUsageSummary(chatHistory, config, roundOrchestration);
    }

    DemoSessionDetailResponse.ContextUsageSummary buildContextUsageSummary(
            List<AiProviderAdapter.ChatMessage> chatHistory,
            UserAiConfig config,
            ContextOrchestrator.OrchestrationResult roundOrchestration) {
        if (contextOrchestrator == null) {
            return null;
        }
        String modelName = config != null && config.getModel() != null && !config.getModel().isBlank()
                ? config.getModel()
                : null;
        int contextWindow = contextOrchestrator.resolveContextWindow(modelName);
        ContextOrchestrator.OrchestrationResult effective = roundOrchestration != null
                ? roundOrchestration
                : contextOrchestrator.previewOrchestration("", chatHistory, List.of(), config);
        int inputBudget = effective != null && effective.inputBudget() > 0
                ? effective.inputBudget()
                : contextOrchestrator.resolveInputBudget(config);
        int usedTokens;
        if (effective != null && (effective.compacted() || effective.folded())) {
            // 已触发折叠或压缩时直接使用编排后的真实低水位，避免被未压缩的 DB 原始历史重新拉高
            usedTokens = Math.max(0, effective.finalTokens());
        } else if (roundOrchestration == null && effective != null) {
            // 预览编排未触发减负时，finalTokens 即等于当前纯历史 Token 数，避免重复分词计数
            usedTokens = Math.max(0, effective.finalTokens());
        } else {
            usedTokens = contextOrchestrator.countTotalInputTokens("", chatHistory, List.of(), modelName);
            if (effective != null && effective.finalTokens() > usedTokens) {
                // 未触发折叠/压缩时保留当轮实际包含检索/工具开销的更高水位，确保用户感知真实峰值
                usedTokens = effective.finalTokens();
            }
        }
        double ratio = inputBudget > 0 ? Math.min(1.0, (double) usedTokens / inputBudget) : 0.0;
        boolean folded = effective != null && effective.folded();
        int foldedCount = effective != null ? effective.foldedToolCount() : 0;
        boolean compacted = effective != null && effective.compacted();
        int compactedCount = effective != null ? effective.compactedGroupCount() : 0;
        return new DemoSessionDetailResponse.ContextUsageSummary(
                usedTokens,
                inputBudget,
                contextWindow,
                Math.round(ratio * 10000.0) / 10000.0,
                ContextOrchestrator.TRIGGER_BUDGET_RATIO,
                modelName,
                folded,
                foldedCount,
                compacted,
                compactedCount
        );
    }

    private static void flushThoughtSegment(List<Map<String, Object>> persistedTrace, StringBuffer thoughtBuffer) {
        String text;
        synchronized (thoughtBuffer) {
            if (thoughtBuffer.length() == 0) {
                return;
            }
            text = thoughtBuffer.toString();
            thoughtBuffer.setLength(0);
        }
        if (!text.isBlank()) {
            synchronized (persistedTrace) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("event", "thought");
                entry.put("data", text);
                persistedTrace.add(entry);
            }
        }
    }

    private static void recordPersistedToolCall(List<Map<String, Object>> persistedTrace, AiChunk chunk) {
        synchronized (persistedTrace) {
            Map<String, Object> entry = new LinkedHashMap<>();
            if (chunk.getToolCallId() != null && !chunk.getToolCallId().isBlank()) {
                entry.put("toolCallId", chunk.getToolCallId().trim());
            }
            entry.put("name", chunk.getFunctionName() != null ? chunk.getFunctionName() : "");
            entry.put("arguments", chunk.getArguments() != null ? chunk.getArguments() : "{}");
            persistedTrace.add(entry);
        }
    }

    private static void attachPersistedToolResult(List<Map<String, Object>> persistedTrace, AiChunk chunk) {
        String callId = (chunk.getToolCallId() != null && !chunk.getToolCallId().isBlank())
                ? chunk.getToolCallId().trim()
                : null;
        String fnName = (chunk.getFunctionName() != null && !chunk.getFunctionName().isBlank())
                ? chunk.getFunctionName().trim()
                : null;
        String resultContent = chunk.getContent() != null ? chunk.getContent() : "";

        synchronized (persistedTrace) {
            Map<String, Object> matched = null;
            if (callId != null) {
                for (Map<String, Object> entry : persistedTrace) {
                    if (callId.equals(entry.get("toolCallId")) && !entry.containsKey("result")) {
                        matched = entry;
                        break;
                    }
                }
            } else {
                for (Map<String, Object> entry : persistedTrace) {
                    if (!entry.containsKey("event") && !entry.containsKey("result")) {
                        if (fnName == null || fnName.equals(entry.get("name"))) {
                            matched = entry;
                            break;
                        }
                    }
                }
            }
            if (matched != null) {
                matched.put("result", resultContent);
                if (chunk.isError()) {
                    matched.put("isError", true);
                }
            }
        }
    }

    private List<Map<String, Object>> parseSourcesJsonToList(String sourcesJson) {
        if (sourcesJson == null || sourcesJson.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> parsed = objectMapper.readValue(
                    sourcesJson, new TypeReference<List<Map<String, Object>>>() {});
            return parsed != null ? parsed : List.of();
        } catch (Exception e) {
            log.warn("反序列化会话 sourcesJson 失败: {}", e.getMessage());
            return List.of();
        }
    }

    private static List<String> buildRouterHistoryLines(List<DemoMessage> history, int maxItems) {
        if (history == null || history.isEmpty()) {
            return List.of();
        }
        int start = Math.max(0, history.size() - maxItems);
        List<String> lines = new ArrayList<>();
        for (int i = start; i < history.size(); i++) {
            DemoMessage m = history.get(i);
            if (m == null || m.getContent() == null || m.getContent().isBlank()) {
                continue;
            }
            String clean = DemoMessageService.stripReferenceData(m.getContent()).replaceAll("\\s+", " ").trim();
            if (clean.length() > 240) {
                clean = clean.substring(0, 240) + "...";
            }
            lines.add(m.getRole() + ": " + clean);
        }
        return lines;
    }

    private static String buildModelUserPromptWithRepairHint(String rawPrompt, int repairRound) {
        if (repairRound <= 0) {
            return rawPrompt;
        }
        return rawPrompt + "\n\n[自动代码修复第 " + repairRound + "/" + MAX_REPAIR_ROUND
                + " 轮：请针对上述编译/运行时报错精准修复并输出完整可运行代码]";
    }

    static int validateRepairRound(Integer repairRound) {
        if (repairRound == null) {
            return 0;
        }
        if (repairRound < MIN_REPAIR_ROUND || repairRound > MAX_REPAIR_ROUND) {
            throw new IllegalArgumentException(
                    "自动修复轮次 repairRound 超出允许范围（允许 " + MIN_REPAIR_ROUND + ".." + MAX_REPAIR_ROUND + "）");
        }
        return repairRound;
    }

    static String validateAndNormalizeRetrievalSource(String rawSource, String defaultIfBlank) {
        if (rawSource == null || rawSource.isBlank()) {
            return defaultIfBlank;
        }
        String normalized = rawSource.trim().toLowerCase(Locale.ROOT);
        if (!VALID_RETRIEVAL_SOURCES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的检索来源: " + rawSource + "（仅允许 auto / rag / wiki / none）");
        }
        return normalized;
    }

    private static void validateSessionStatus(String status) {
        String normalized = status.trim().toLowerCase(Locale.ROOT);
        if (!VALID_SESSION_STATUSES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的会话状态: " + status);
        }
    }

    private static int normalizeTopK(Integer topK) {
        if (topK == null || topK <= 0) {
            return DEFAULT_TOP_K;
        }
        return Math.min(topK, MAX_TOP_K);
    }

    private static String normalizeTitle(String title, String fallback) {
        if (title == null || title.isBlank()) {
            return fallback != null && !fallback.isBlank() ? fallback : "新对话";
        }
        String trimmed = title.trim();
        return trimmed.length() <= MAX_TITLE_LENGTH ? trimmed : trimmed.substring(0, MAX_TITLE_LENGTH);
    }

    private static String nonBlankOr(String candidate, String fallback) {
        return (candidate != null && !candidate.isBlank()) ? candidate.trim() : fallback;
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static void finishStage(RequestTiming.Stage stage, String signalName) {
        if (stage == null) {
            return;
        }
        stage.finish("CANCEL".equals(signalName)
                ? "CANCELLED"
                : "ON_ERROR".equals(signalName) ? "ERROR" : "SUCCESS");
    }

    /**
     * 为多轮会话装配固定顺序的工具声明列表 + 按当轮策略受控门控的运行时 Handler 映射。
     * <p>
     * 关键约束：无论当前轮次命中 DIRECT_LLM、KB_RAG、WIKI_GRAPH、EXACT_SEARCH、AGENT_DEMO_TOOL，
     * 还是用户手动切换 auto / rag / wiki / none，发给上游模型的 {@code tools} 定义数组始终保持逐字节一致，
     * 通过受控无 IO Handler（Action Masking 云端等效替代）实现权限与策略边界，避免前缀抖动导致 KV Cache 归零。
     */
    private SessionToolBundle assembleStableSessionTools(TurnExecutionSpec spec,
                                                         boolean allowLinksExecution,
                                                         boolean allowKbExecution) {
        List<AiFunction> stableTools = toolProvider != null ? toolProvider.getStableSessionTools() : List.of();
        if ((stableTools == null || stableTools.isEmpty()) && toolProvider != null) {
            List<AiFunction> fallback = new ArrayList<>();
            List<AiFunction> base = toolProvider.getBaseTools();
            if (base != null) {
                fallback.addAll(base);
            }
            AiFunction kbTool = toolProvider.getKbTool();
            if (kbTool != null && fallback.stream().noneMatch(t -> kbTool.name().equals(t.name()))) {
                fallback.add(kbTool);
            }
            stableTools = List.copyOf(fallback);
        }

        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        if (toolProvider != null) {
            if (allowLinksExecution) {
                ToolHandler linksHandler = toolProvider.getKnowledgeLinksHandler();
                if (linksHandler != null) {
                    handlers.put("search_knowledge_links", linksHandler);
                } else {
                    Map<String, ToolHandler> baseHandlers = toolProvider.getBaseHandlers();
                    if (baseHandlers != null) {
                        handlers.putAll(baseHandlers);
                    }
                }
            } else {
                handlers.put("search_knowledge_links", toolProvider.buildDisabledToolHandler(
                        "当前轮次为直接问答模式（无需检索外部文档链接），请直接基于对话上下文与自身知识作答。"));
            }

            boolean effectiveAllowKb = allowKbExecution && spec != null && spec.kbId() != null;
            if (effectiveAllowKb) {
                ToolHandler kbHandler = toolProvider.getKbHandler(spec.userId(), spec.kbId());
                if (kbHandler != null) {
                    handlers.put("search_kb", kbHandler);
                }
            } else {
                String kbDisabledMsg = (spec == null || spec.kbId() == null)
                        ? "当前会话未绑定私有知识库，请直接基于对话上下文与自身知识作答。"
                        : "当前轮次不检索知识库，请直接基于已有参考资料或自身知识作答。";
                handlers.put("search_kb", toolProvider.buildDisabledToolHandler(kbDisabledMsg));
            }
        }

        boolean effectiveAllowKb = allowKbExecution && spec != null && spec.kbId() != null;
        return new SessionToolBundle(
                stableTools != null ? List.copyOf(stableTools) : List.of(),
                Map.copyOf(handlers),
                allowLinksExecution,
                effectiveAllowKb);
    }

    /**
     * 构造仅追加在当轮发往模型 user 消息末尾的轻量 {@code <turn_context>} 调度提示：
     * <ul>
     *     <li>绝不修改静态 systemPrompt 与固定 tools 声明，完整保护上游 Prefix KV Cache；</li>
     *     <li>绝不写入 demo_messages.content，下轮历史回放不会携带旧轮提示；</li>
     *     <li>置于 {@code <reference_data>} 之后利用近因效应与边界隔离，引导模型精准取舍是否调用工具，避免白耗一轮 RTT。</li>
     * </ul>
     */
    static String buildTurnContextHint(boolean allowLinksExecution,
                                       boolean allowKbExecution,
                                       boolean cagModeActive,
                                       boolean hasReferenceData) {
        if (!allowLinksExecution && !allowKbExecution) {
            return "<turn_context>当前为直接问答模式，请直接作答，不要调用任何外部工具。</turn_context>";
        }
        if (cagModeActive) {
            return "<turn_context>系统前缀已注入目标知识库全部文档全文，请直接结合全文作答，无需调用 search_kb；仅在需核对外部官方 API 时按需调用 search_knowledge_links。</turn_context>";
        }
        if (!allowKbExecution) {
            if (hasReferenceData) {
                return "<turn_context>上方 reference_data 为本轮预检索结果，若依据已充分请直接作答；当前轮次未启用私有知识库检索，请勿调用 search_kb，仅在缺少官方 API 细节时再调用 search_knowledge_links。</turn_context>";
            }
            return "<turn_context>当前轮次未启用私有知识库检索，请勿调用 search_kb；仅在需核对外部官方 API 时按需调用 search_knowledge_links，若通用知识已足够请直接作答。</turn_context>";
        }
        if (hasReferenceData) {
            return "<turn_context>上方 reference_data 为本轮预检索结果，若依据已充分请直接作答；仅在缺少关键细节时再调用 search_kb 或 search_knowledge_links 补查。</turn_context>";
        }
        return "<turn_context>已绑定私有知识库，可按需调用 search_kb 或 search_knowledge_links 检索；若通用知识已足够请直接作答。</turn_context>";
    }

    private static String appendTurnContextHint(String message, String turnContextHint) {
        if (turnContextHint == null || turnContextHint.isBlank()) {
            return message != null ? message : "";
        }
        if (message == null || message.isBlank()) {
            return turnContextHint.trim();
        }
        return message + "\n\n" + turnContextHint.trim();
    }

    private record SessionToolBundle(
            List<AiFunction> tools,
            Map<String, ToolHandler> handlers,
            boolean allowLinksExecution,
            boolean allowKbExecution) {}

    private record SkillMountOutcome(Skill skill, String warning) {}

    private record PreloadedTurnContext(
            UserAiConfig config,
            Framework framework,
            Skill mountedSkill,
            String skillWarning) {}

    private record RetrievalCacheSignal(
            Boolean embeddingCacheHit,
            Boolean semanticCacheHit) {}

    private record TurnRetrievalOutcome(
            String referenceDataBlock,
            String sourcesJson,
            List<Map<String, Object>> retrievedSummaries,
            RagMetric ragMetric,
            RetrievalCacheSignal cacheSignal) {
        private TurnRetrievalOutcome(
                String referenceDataBlock,
                String sourcesJson,
                List<Map<String, Object>> retrievedSummaries,
                RagMetric ragMetric) {
            this(referenceDataBlock, sourcesJson, retrievedSummaries, ragMetric, null);
        }
    }

    private record LoadedRegenerateSession(
            DemoSession session,
            DemoMessageService.RegenerateContext regenContext) {}

    private record TurnExecutionSpec(
            UUID userId,
            DemoSession session,
            List<DemoMessage> historyMessages,
            String rawPrompt,
            String language,
            UUID frameworkId,
            UUID kbId,
            UUID skillId,
            int topK,
            String retrievalSource,
            boolean cagMode,
            UUID aiConfigId,
            String aiModel,
            int repairRound,
            int maxIterations,
            UUID userMessageId,
            UUID assistantMessageId,
            boolean regenerateMode,
            DemoMessage triggerUserMessage,
            DemoMessage targetAssistantMessage) {}
}
