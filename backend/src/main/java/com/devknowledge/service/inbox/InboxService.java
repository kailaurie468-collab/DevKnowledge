package com.devknowledge.service.inbox;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AdminSendEnvelopeRequest;
import com.devknowledge.dto.AiConfigRequest;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.EnvelopeRevealResponse;
import com.devknowledge.dto.ProviderInfo;
import com.devknowledge.dto.UserEnvelopeResponse;
import com.devknowledge.mapper.UserEnvelopeMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.PlatformAiChannel;
import com.devknowledge.model.User;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.UserEnvelope;
import com.devknowledge.model.UserTokenGrant;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.ws.RealtimeEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 开发者信封 / 站内收件箱服务，实现跨模块契约 {@link EnvelopeDeliveryService}。
 * <p>
 * 安全基线：
 * <ul>
 *     <li>任何附带 API Key 的信封载荷必须经 {@link EncryptionService} AES-256-GCM 加密后落库；</li>
 *     <li>列表查询（用户收件箱与后台发件记录）严禁解密 {@code encrypted_payload}，仅暴露 {@code hasPayload} 与脱敏 {@code payloadPreview}；</li>
 *     <li>查看完整 API Key 与一键导入 AI 配置前严格校验收件人归属（404 / 403），绝不将明文写入日志。</li>
 * </ul>
 */
@Service
public class InboxService implements EnvelopeDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(InboxService.class);

    private static final Set<String> ALLOWED_CATEGORIES = Set.of("DEVELOPER", "PRIZE", "SYSTEM", "BROADCAST");
    private static final String DEFAULT_SENDER_NAME = "开发者";
    private static final String DEFAULT_CATEGORY = "DEVELOPER";
    private static final String DEFAULT_PROVIDER = "openai-compatible";
    private static final String FALLBACK_BASE_URL = "https://api.openai.com/v1";
    private static final String FALLBACK_MODEL = "gpt-4o-mini";
    private static final int MAX_PAGE_SIZE = 100;
    private static final int BROADCAST_BATCH_SIZE = 100;
    private static final Duration BROADCAST_IDEMPOTENCY_TTL = Duration.ofMinutes(10);
    private static final Duration BROADCAST_DEDUP_TTL = Duration.ofSeconds(120);

    private final UserEnvelopeMapper envelopeMapper;
    private final UserMapper userMapper;
    private final EncryptionService encryptionService;
    private final AiConfigService aiConfigService;
    private final RealtimeEventPublisher realtimeEventPublisher;
    private final ObjectMapper objectMapper;
    private volatile PlatformTokenGrantService platformTokenGrantService;
    private volatile TransactionTemplate transactionTemplate;
    private volatile TransactionTemplate nestedTransactionTemplate;
    private volatile ReactiveCacheClient reactiveCacheClient;

    public InboxService(
            UserEnvelopeMapper envelopeMapper,
            UserMapper userMapper,
            EncryptionService encryptionService,
            AiConfigService aiConfigService,
            RealtimeEventPublisher realtimeEventPublisher,
            ObjectMapper objectMapper) {
        this.envelopeMapper = envelopeMapper;
        this.userMapper = userMapper;
        this.encryptionService = encryptionService;
        this.aiConfigService = aiConfigService;
        this.realtimeEventPublisher = realtimeEventPublisher;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
    }

    @Autowired(required = false)
    public void setPlatformTokenGrantService(PlatformTokenGrantService platformTokenGrantService) {
        this.platformTokenGrantService = platformTokenGrantService;
    }

    /**
     * 可选注入事务管理器，确保托管额度签发与信封投递同事务提交（保留 6 参构造兼容单测）。
     */
    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            this.transactionTemplate = new TransactionTemplate(transactionManager);
            TransactionTemplate nested = new TransactionTemplate(transactionManager);
            nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
            this.nestedTransactionTemplate = nested;
        } else {
            this.transactionTemplate = null;
            this.nestedTransactionTemplate = null;
        }
    }

    /**
     * 可选注入响应式缓存/分布式锁客户端，用于全员广播跨请求幂等与短窗口去重防护。
     */
    @Autowired(required = false)
    public void setReactiveCacheClient(ReactiveCacheClient reactiveCacheClient) {
        this.reactiveCacheClient = reactiveCacheClient;
    }

    // ==================== 跨模块信封投递契约实现 ====================

    /**
     * 同步落库一封站内信封（在调用方所在 boundedElastic 或 JDBC 事务内执行），
     * 并向在线目标用户实时推送 {@code inbox.new} WebSocket 事件。
     */
    @Override
    public UUID deliverEnvelopeSync(EnvelopeDeliverRequest request) {
        if (request == null || request.getRecipientUserId() == null) {
            throw new IllegalArgumentException("收件人用户 ID 不能为空");
        }
        String title = requireTrimmed(request.getTitle(), "信封标题不能为空", 200);
        String body = requireTrimmed(request.getBody(), "信封正文不能为空", 10000);

        UserEnvelope envelope = buildEnvelopeEntity(
                request.getRecipientUserId(),
                request.getSenderUserId(),
                request.getSenderName(),
                request.getCategory(),
                title,
                body,
                request.getApiKey(),
                request.getProvider(),
                request.getBaseUrl(),
                request.getModelName(),
                request.getTokenAmount(),
                request.getGrantId());

        envelopeMapper.insert(envelope);
        if (!request.isDeferWsPush()) {
            pushInboxNewEventSafely(envelope);
        }
        return envelope.getId();
    }

    @Override
    public void scheduleWsPushAfterCommit(UUID envelopeId) {
        if (envelopeId == null) {
            return;
        }
        UserEnvelope envelope = envelopeMapper.selectById(envelopeId);
        if (envelope == null) {
            log.warn("延迟调度信封 WS 推送跳过（未找到已落库信封）: envelopeId={}", envelopeId);
            return;
        }
        pushInboxNewEventSafely(envelope);
    }

    // ==================== 用户收件箱 API ====================

    /**
     * 分页列出用户信封（严禁调用解密，仅返回脱敏 payloadPreview、hasPayload 与托管额度实时余额）。
     */
    public Mono<AdminPageResponse<UserEnvelopeResponse>> listEnvelopes(UUID userId, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        int offset = (safePage - 1) * safeSize;

        return Mono.fromCallable(() -> {
            List<UserEnvelopeResponse> items = envelopeMapper.listUserEnvelopes(userId, safeSize, offset);
            List<UserEnvelopeResponse> safeItems = items != null ? items : List.of();
            enrichGrantMetadataSync(safeItems);
            long total = envelopeMapper.countUserEnvelopes(userId);
            int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
            return new AdminPageResponse<>(
                    safeItems,
                    safePage,
                    safeSize,
                    total,
                    totalPages,
                    safePage < totalPages,
                    safePage > 1);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Long> getUnreadCount(UUID userId) {
        return Mono.fromCallable(() -> envelopeMapper.countUserUnread(userId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<UserEnvelopeResponse> markRead(UUID userId, UUID envelopeId) {
        return Mono.fromCallable(() -> {
            UserEnvelope envelope = loadOwnedEnvelopeSync(userId, envelopeId);
            if (!Boolean.TRUE.equals(envelope.getIsRead())) {
                Instant now = Instant.now();
                envelope.setIsRead(true);
                envelope.setReadAt(now);
                UserEnvelope patch = new UserEnvelope();
                patch.setId(envelope.getId());
                patch.setIsRead(true);
                patch.setReadAt(now);
                envelopeMapper.updateById(patch);
            }
            UserEnvelopeResponse resp = UserEnvelopeResponse.fromEntity(envelope);
            enrichGrantMetadataSync(List.of(resp));
            return resp;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Integer> markAllRead(UUID userId) {
        return Mono.fromCallable(() -> envelopeMapper.markAllReadByRecipient(userId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 用户删除自己收件箱中的单封已读信封（仅软删用户侧，不影响后台发件审计；双方均已删除时自动物理清理）。
     */
    public Mono<Void> deleteUserEnvelope(UUID userId, UUID envelopeId) {
        return Mono.fromRunnable(() -> {
            UserEnvelope envelope = loadOwnedEnvelopeSync(userId, envelopeId);
            if (!Boolean.TRUE.equals(envelope.getIsRead())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "仅支持删除已读信封，请先阅读后再删除");
            }
            executeInTx(() -> {
                int updated = envelopeMapper.softDeleteByUser(envelopeId, userId);
                if (updated <= 0) {
                    throw new NoSuchElementException("信封不存在或已被删除");
                }
                envelopeMapper.purgeMutuallyDeletedById(envelopeId);
                return null;
            });
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 用户一键清空收件箱中全部已读信封（仅软删用户侧，并物理清理双方均已删除的记录）。
     */
    public Mono<Integer> deleteAllReadUserEnvelopes(UUID userId) {
        return Mono.fromCallable(() -> executeInTx(() -> {
            int deleted = envelopeMapper.softDeleteAllReadByUser(userId);
            envelopeMapper.purgeMutuallyDeletedByRecipient(userId);
            return deleted;
        })).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 显式查看加密 API Key 载荷：校验归属后单次解密返回，不写任何明文日志。
     * 托管额度信封不含外部 API Key，显式引导用户点击「一键领取并启用」。
     */
    public Mono<EnvelopeRevealResponse> revealPayload(UUID userId, UUID envelopeId) {
        return Mono.fromCallable(() -> {
            UserEnvelope envelope = loadOwnedEnvelopeSync(userId, envelopeId);
            if (envelope.getGrantId() != null
                    && (envelope.getEncryptedPayload() == null || envelope.getEncryptedPayload().isBlank())) {
                throw new IllegalArgumentException("该奖励为平台托管赠送额度，无需查看 API Key，点击「一键领取并启用」即可直接使用");
            }
            if (envelope.getEncryptedPayload() == null || envelope.getEncryptedPayload().isBlank()) {
                throw new IllegalArgumentException("该信封不包含可查看的 API Key 凭据");
            }
            markReadIfNeededSync(envelope);
            SecretPayloadData payload = decryptPayloadSync(envelope.getEncryptedPayload());
            return EnvelopeRevealResponse.builder()
                    .envelopeId(envelope.getId())
                    .apiKey(payload.getApiKey())
                    .provider(payload.getProvider())
                    .baseUrl(payload.getBaseUrl())
                    .modelName(payload.getModelName())
                    .tokenAmount(payload.getTokenAmount())
                    .payloadPreview(envelope.getPayloadPreview())
                    .claimedAt(envelope.getClaimedAt())
                    .build();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 将信封中的托管赠送额度或加密 API Key 一键导入/挂载为用户 AI 配置，
     * 导入成功后记录 {@code claimed_at = NOW()}。
     */
    public Mono<ImportAiConfigResult> importPayloadToAiConfig(
            UUID userId,
            UUID envelopeId,
            boolean activate,
            String customName) {
        return Mono.fromCallable(() -> {
            UserEnvelope envelope = loadOwnedEnvelopeSync(userId, envelopeId);
            if (envelope.getGrantId() != null) {
                return new PreparedImport(envelope, null, null, envelope.getGrantId());
            }
            if (envelope.getEncryptedPayload() == null || envelope.getEncryptedPayload().isBlank()) {
                throw new IllegalArgumentException("该信封不包含可导入的 API Key 凭据");
            }
            SecretPayloadData payload = decryptPayloadSync(envelope.getEncryptedPayload());
            if (payload.getApiKey() == null || payload.getApiKey().isBlank()) {
                throw new IllegalArgumentException("信封内 API Key 凭据为空，无法导入");
            }

            UserAiConfig previousActive = aiConfigService.getActiveConfigEntity(userId);
            AiConfigRequest aiConfigRequest = buildAiConfigRequest(envelope, payload, customName);
            return new PreparedImport(envelope, aiConfigRequest, previousActive != null ? previousActive.getId() : null, null);
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(prepared -> {
                    Mono<AiConfigResponse> configMono;
                    if (prepared.grantId() != null) {
                        configMono = aiConfigService.mountManagedGrantConfig(
                                userId, prepared.grantId(), activate, customName);
                    } else {
                        configMono = aiConfigService.updateConfig(userId, prepared.request())
                                .flatMap(createdConfig -> {
                                    // 若用户已有激活配置且不希望立即切换，则通过 AiConfigService 恢复原激活配置，保持缓存一致
                                    if (!activate && prepared.previousActiveConfigId() != null) {
                                        return aiConfigService.switchConfig(userId, prepared.previousActiveConfigId())
                                                .then(Mono.fromSupplier(() -> {
                                                    createdConfig.setIsActive(false);
                                                    return createdConfig;
                                                }));
                                    }
                                    return Mono.just(createdConfig);
                                });
                    }
                    return configMono.flatMap(finalConfig -> Mono.fromCallable(() -> {
                        Instant now = Instant.now();
                        UserEnvelope patch = new UserEnvelope();
                        patch.setId(prepared.envelope().getId());
                        patch.setClaimedAt(now);
                        if (!Boolean.TRUE.equals(prepared.envelope().getIsRead())) {
                            patch.setIsRead(true);
                            patch.setReadAt(now);
                        }
                        envelopeMapper.updateById(patch);
                        return new ImportAiConfigResult(
                                prepared.envelope().getId(),
                                finalConfig,
                                now);
                    }).subscribeOn(Schedulers.boundedElastic()));
                });
    }

    // ==================== 管理员发信 API ====================

    /**
     * 管理员定向发送或全员广播开发者信封（支持附带平台托管 Token 额度或外部加密 API Key 附件）。
     * 全员广播具备跨请求幂等（idempotencyKey 10 分钟锁 + 确定性 batchId）与无 key 120s 内容去重锁保护。
     */
    public Mono<AdminSendResult> sendFromAdmin(UUID adminUserId, AdminSendEnvelopeRequest request) {
        if (request == null) {
            return Mono.error(new IllegalArgumentException("发送请求不能为空"));
        }
        String title;
        String body;
        String trimmedIdempotencyKey;
        try {
            title = requireTrimmed(request.getTitle(), "信封标题不能为空", 200);
            body = requireTrimmed(request.getBody(), "信封正文不能为空", 10000);
            trimmedIdempotencyKey = trimOrNull(request.getIdempotencyKey());
            if (trimmedIdempotencyKey != null && trimmedIdempotencyKey.length() > 128) {
                throw new IllegalArgumentException("幂等键长度不能超过 128 字符");
            }
            if (request.isGrantManagedTokens()) {
                if (this.platformTokenGrantService == null) {
                    throw new IllegalStateException("平台托管额度服务未初始化");
                }
                if (request.getTokenAmount() == null || request.getTokenAmount() <= 0) {
                    throw new IllegalArgumentException("赠送托管额度时必须指定大于 0 的 Token 数量");
                }
            }
        } catch (RuntimeException ex) {
            return Mono.error(ex);
        }

        // 先校验赞助通道（boundedElastic），校验通过后再申请全员广播幂等/防重锁，避免非法请求误占锁
        Mono<Optional<PlatformAiChannel>> channelMono = request.isGrantManagedTokens()
                ? Mono.fromCallable(() -> {
                    PlatformAiChannel ch = platformTokenGrantService.findEnabledChannelSync(request.getGrantChannelId());
                    if (ch == null) {
                        throw new IllegalArgumentException("未找到可用的平台赞助通道，请先在「赞助通道与额度账本」中创建并启用通道");
                    }
                    return Optional.of(ch);
                }).subscribeOn(Schedulers.boundedElastic())
                : Mono.just(Optional.empty());

        return channelMono.flatMap(channelOpt -> {
            PlatformAiChannel resolvedChannel = channelOpt.orElse(null);
            if (request.isBroadcastAll()) {
                return executeBroadcastWithIdempotency(
                        adminUserId, request, title, body, trimmedIdempotencyKey, resolvedChannel);
            }
            return Mono.fromCallable(() -> executeSingleUserSendSync(
                            adminUserId, request, title, body, resolvedChannel))
                    .subscribeOn(Schedulers.boundedElastic());
        });
    }

    private Mono<AdminSendResult> executeBroadcastWithIdempotency(
            UUID adminUserId,
            AdminSendEnvelopeRequest request,
            String title,
            String body,
            String trimmedIdempotencyKey,
            PlatformAiChannel resolvedChannel) {
        String category = normalizeCategory(request.getCategory(), "BROADCAST");
        UUID batchId;
        String lockKey;
        Duration lockTtl;

        if (trimmedIdempotencyKey != null) {
            batchId = parseOrDeriveBatchUuid(trimmedIdempotencyKey);
            lockKey = "inbox:broadcast:idem:" + adminUserId + ":" + batchId;
            lockTtl = BROADCAST_IDEMPOTENCY_TTL;
        } else {
            batchId = request.isGrantManagedTokens() ? UUID.randomUUID() : null;
            String dedupHash = computeBroadcastDedupHash(adminUserId, category, title, body, request);
            lockKey = "inbox:broadcast:dedup:" + dedupHash;
            lockTtl = BROADCAST_DEDUP_TTL;
        }

        ReactiveCacheClient cacheClient = this.reactiveCacheClient;
        String lockOwner = UUID.randomUUID().toString();
        Mono<Boolean> acquireMono = cacheClient != null
                ? cacheClient.tryLock(lockKey, lockOwner, lockTtl)
                : Mono.just(true);

        return acquireMono.flatMap(acquired -> {
            if (!Boolean.TRUE.equals(acquired)) {
                return Mono.error(new ResponseStatusException(
                        HttpStatus.CONFLICT, "该全员广播已提交或正在发送中，请勿重复操作"));
            }

            AtomicBoolean persistenceStarted = new AtomicBoolean(false);
            return Mono.fromCallable(() -> executeBroadcastBatchesSync(
                            adminUserId, request, category, title, body, batchId, resolvedChannel, persistenceStarted))
                    .subscribeOn(Schedulers.boundedElastic())
                    .onErrorResume(err -> {
                        if (!persistenceStarted.get() && cacheClient != null) {
                            return cacheClient.unlock(lockKey, lockOwner)
                                    .onErrorReturn(false)
                                    .then(Mono.error(err));
                        }
                        return Mono.error(err);
                    });
        });
    }

    private AdminSendResult executeBroadcastBatchesSync(
            UUID adminUserId,
            AdminSendEnvelopeRequest request,
            String category,
            String title,
            String body,
            UUID batchId,
            PlatformAiChannel resolvedChannel,
            AtomicBoolean persistenceStarted) {
        List<User> allUsers = userMapper.selectList(
                new QueryWrapper<User>().select("id"));
        if (allUsers == null || allUsers.isEmpty()) {
            return new AdminSendResult(0, true, null);
        }
        int sent = 0;
        for (int start = 0; start < allUsers.size(); start += BROADCAST_BATCH_SIZE) {
            int end = Math.min(start + BROADCAST_BATCH_SIZE, allUsers.size());
            List<User> batch = allUsers.subList(start, end);
            List<UserEnvelope> batchDelivered = executeInTx(() -> {
                List<UserEnvelope> delivered = new ArrayList<>(batch.size());
                for (User recipient : batch) {
                    if (recipient == null || recipient.getId() == null) {
                        continue;
                    }
                    try {
                        UserEnvelope env = executeInNestedTx(() -> {
                            persistenceStarted.set(true);
                            UUID issuedGrantId = null;
                            String apiKey = request.getApiKey();
                            String provider = request.getProvider();
                            String baseUrl = request.getBaseUrl();
                            String modelName = request.getModelName();
                            if (request.isGrantManagedTokens() && resolvedChannel != null) {
                                UserTokenGrant grant = platformTokenGrantService.issueGrantForPreloadedChannelSync(
                                        recipient.getId(),
                                        resolvedChannel,
                                        title,
                                        request.getTokenAmount(),
                                        PlatformTokenGrantService.SOURCE_ADMIN_GIFT,
                                        batchId,
                                        null,
                                        request.getGrantExpiresInDays(),
                                        adminUserId,
                                        "管理员信封广播赠送");
                                issuedGrantId = grant.getId();
                                apiKey = null;
                                provider = resolvedChannel.getProvider();
                                baseUrl = null;
                                modelName = resolvedChannel.getDefaultModel();
                            }
                            UserEnvelope created = buildEnvelopeEntity(
                                    recipient.getId(),
                                    adminUserId,
                                    request.getSenderName(),
                                    category,
                                    title,
                                    body,
                                    apiKey,
                                    provider,
                                    baseUrl,
                                    modelName,
                                    request.getTokenAmount(),
                                    issuedGrantId);
                            envelopeMapper.insert(created);
                            return created;
                        });
                        delivered.add(env);
                    } catch (RuntimeException ex) {
                        log.warn("全员广播单用户信封投递失败，已跳过继续其余用户: recipientUserId={}, batchId={}, err={}",
                                recipient.getId(), batchId, ex.getMessage());
                    }
                }
                return delivered;
            });
            if (batchDelivered != null) {
                sent += batchDelivered.size();
                for (UserEnvelope env : batchDelivered) {
                    if (realtimeEventPublisher.isUserOnline(env.getRecipientUserId())) {
                        pushInboxNewEventSafely(env);
                    }
                }
            }
        }
        return new AdminSendResult(sent, true, null);
    }

    private AdminSendResult executeSingleUserSendSync(
            UUID adminUserId,
            AdminSendEnvelopeRequest request,
            String title,
            String body,
            PlatformAiChannel resolvedChannel) {
        if (request.getRecipientUserId() == null) {
            throw new IllegalArgumentException("请选择收件用户或勾选全员广播");
        }
        User targetUser = userMapper.selectById(request.getRecipientUserId());
        if (targetUser == null) {
            throw new NoSuchElementException("目标用户不存在");
        }

        UUID envelopeId = executeInTx(() -> {
            UUID issuedGrantId = null;
            String apiKey = request.getApiKey();
            String provider = request.getProvider();
            String baseUrl = request.getBaseUrl();
            String modelName = request.getModelName();
            if (request.isGrantManagedTokens() && resolvedChannel != null) {
                UserTokenGrant grant = platformTokenGrantService.issueGrantSync(
                        request.getRecipientUserId(),
                        resolvedChannel.getId(),
                        title,
                        request.getTokenAmount(),
                        PlatformTokenGrantService.SOURCE_ADMIN_GIFT,
                        null,
                        null,
                        request.getGrantExpiresInDays(),
                        adminUserId,
                        "管理员信封定向赠送");
                issuedGrantId = grant.getId();
                apiKey = null;
                provider = resolvedChannel.getProvider();
                baseUrl = null;
                modelName = resolvedChannel.getDefaultModel();
            }

            return deliverEnvelopeSync(EnvelopeDeliverRequest.builder()
                    .recipientUserId(request.getRecipientUserId())
                    .senderUserId(adminUserId)
                    .senderName(request.getSenderName())
                    .category(normalizeCategory(request.getCategory(), DEFAULT_CATEGORY))
                    .title(title)
                    .body(body)
                    .apiKey(apiKey)
                    .provider(provider)
                    .baseUrl(baseUrl)
                    .modelName(modelName)
                    .tokenAmount(request.getTokenAmount())
                    .grantId(issuedGrantId)
                    .build());
        });
        return new AdminSendResult(1, false, envelopeId);
    }

    private static UUID parseOrDeriveBatchUuid(String key) {
        try {
            return UUID.fromString(key);
        } catch (IllegalArgumentException ignored) {
            return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String computeBroadcastDedupHash(
            UUID adminUserId,
            String category,
            String title,
            String body,
            AdminSendEnvelopeRequest request) {
        boolean attachSecret = trimOrNull(request.getApiKey()) != null;
        String seed = (adminUserId != null ? adminUserId.toString() : "")
                + "|" + (category != null ? category : "")
                + "|" + title
                + "|" + body
                + "|" + request.isGrantManagedTokens()
                + "|" + (request.getGrantChannelId() != null ? request.getGrantChannelId().toString() : "")
                + "|" + (request.getTokenAmount() != null ? request.getTokenAmount().toString() : "")
                + "|" + (request.getGrantExpiresInDays() != null ? request.getGrantExpiresInDays().toString() : "")
                + "|" + attachSecret;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 算法不可用", ex);
        }
    }

    /**
     * 管理员查看近期已发送信封记录（严禁返回明文密钥）。
     */
    public Mono<AdminPageResponse<UserEnvelopeResponse>> listSentEnvelopes(int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        int offset = (safePage - 1) * safeSize;

        return Mono.fromCallable(() -> {
            List<UserEnvelopeResponse> items = envelopeMapper.listSentEnvelopes(safeSize, offset);
            List<UserEnvelopeResponse> safeItems = items != null ? items : List.of();
            enrichGrantMetadataSync(safeItems);
            long total = envelopeMapper.countAllEnvelopes();
            int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
            return new AdminPageResponse<>(
                    safeItems,
                    safePage,
                    safeSize,
                    total,
                    totalPages,
                    safePage < totalPages,
                    safePage > 1);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员删除单条已被收件人阅读的后台发件记录（仅软删管理侧，不影响用户收件箱与已发放/未领取额度或密钥；
     * 若用户侧也已删除则自动物理清理）。
     */
    public Mono<Void> deleteAdminSentEnvelope(UUID envelopeId) {
        return Mono.fromRunnable(() -> {
            UserEnvelope envelope = envelopeMapper.selectById(envelopeId);
            if (envelope == null || envelope.getAdminDeletedAt() != null) {
                throw new NoSuchElementException("发件记录不存在");
            }
            if (!Boolean.TRUE.equals(envelope.getIsRead())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "收件人尚未阅读该信封，暂不可删除");
            }
            executeInTx(() -> {
                int updated = envelopeMapper.softDeleteByAdmin(envelopeId);
                if (updated <= 0) {
                    throw new NoSuchElementException("发件记录不存在或已被删除");
                }
                envelopeMapper.purgeMutuallyDeletedById(envelopeId);
                return null;
            });
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 管理员一键清空全部已被收件人阅读的后台发件记录（仅软删管理侧，并物理清理双方均已删除的记录）。
     */
    public Mono<Integer> deleteAllReadAdminSentEnvelopes() {
        return Mono.fromCallable(() -> executeInTx(() -> {
            int deleted = envelopeMapper.softDeleteAllReadByAdmin();
            envelopeMapper.purgeMutuallyDeletedAll();
            return deleted;
        })).subscribeOn(Schedulers.boundedElastic());
    }

    // ==================== 内部工具方法 ====================

    private UserEnvelope buildEnvelopeEntity(
            UUID recipientUserId,
            UUID senderUserId,
            String rawSenderName,
            String rawCategory,
            String title,
            String body,
            String rawApiKey,
            String rawProvider,
            String rawBaseUrl,
            String rawModelName,
            Long tokenAmount,
            UUID grantId) {
        Instant now = Instant.now();
        String senderName = (rawSenderName != null && !rawSenderName.isBlank())
                ? trimToMax(rawSenderName.trim(), 100)
                : DEFAULT_SENDER_NAME;
        String category = normalizeCategory(rawCategory, DEFAULT_CATEGORY);

        String encryptedPayload = null;
        String payloadPreview = null;

        String apiKey = rawApiKey != null ? rawApiKey.trim() : null;
        String provider = trimOrNull(rawProvider);
        String baseUrl = trimOrNull(rawBaseUrl);
        String modelName = trimOrNull(rawModelName);

        if (grantId != null) {
            // 托管赠送额度信封严禁写入任何密文 API Key，只展示额度与模型预览
            List<String> parts = new ArrayList<>(3);
            parts.add("官方托管额度");
            if (tokenAmount != null && tokenAmount > 0) {
                parts.add(formatTokenAmount(tokenAmount) + " Token");
            }
            if (modelName != null && !modelName.isBlank()) {
                parts.add(modelName);
            } else if (provider != null && !provider.isBlank()) {
                parts.add(provider);
            }
            payloadPreview = trimToMax(String.join(" · ", parts), 255);
        } else if (apiKey != null && !apiKey.isEmpty()) {
            SecretPayloadData secretData = new SecretPayloadData(apiKey, provider, baseUrl, modelName, tokenAmount);
            try {
                String json = objectMapper.writeValueAsString(secretData);
                encryptedPayload = encryptionService.encrypt(json);
            } catch (Exception ex) {
                throw new IllegalStateException("加密信封凭据失败", ex);
            }
            payloadPreview = buildPayloadPreview(apiKey, provider, tokenAmount);
        } else if (tokenAmount != null && tokenAmount > 0) {
            payloadPreview = formatTokenAmount(tokenAmount) + " Token";
        }

        UserEnvelope envelope = new UserEnvelope();
        envelope.setId(UUID.randomUUID());
        envelope.setRecipientUserId(recipientUserId);
        envelope.setSenderUserId(senderUserId);
        envelope.setSenderName(senderName);
        envelope.setCategory(category);
        envelope.setTitle(title);
        envelope.setBody(body);
        envelope.setEncryptedPayload(encryptedPayload);
        envelope.setPayloadPreview(payloadPreview);
        envelope.setGrantId(grantId);
        envelope.setIsRead(false);
        envelope.setCreatedAt(now);
        return envelope;
    }

    private void enrichGrantMetadataSync(List<UserEnvelopeResponse> items) {
        PlatformTokenGrantService grantService = this.platformTokenGrantService;
        if (grantService == null || items == null || items.isEmpty()) {
            return;
        }
        List<UUID> grantIds = new ArrayList<>();
        for (UserEnvelopeResponse item : items) {
            if (item != null && item.getGrantId() != null) {
                grantIds.add(item.getGrantId());
            }
        }
        if (grantIds.isEmpty()) {
            return;
        }
        Map<UUID, PlatformTokenGrantService.GrantDisplayMeta> metaMap = grantService.getGrantDisplayMetasSync(grantIds);
        for (UserEnvelopeResponse item : items) {
            if (item == null || item.getGrantId() == null) {
                continue;
            }
            item.setHasGrant(true);
            PlatformTokenGrantService.GrantDisplayMeta meta = metaMap.get(item.getGrantId());
            if (meta != null) {
                item.setGrantTotalTokens(meta.totalTokens());
                item.setGrantUsedTokens(meta.usedTokens());
                item.setGrantRemainingTokens(meta.remainingTokens());
                item.setGrantStatus(meta.status());
                item.setGrantExpiresAt(meta.expiresAt());
            }
        }
    }

    private UserEnvelope loadOwnedEnvelopeSync(UUID userId, UUID envelopeId) {
        UserEnvelope envelope = envelopeMapper.selectById(envelopeId);
        if (envelope == null || envelope.getUserDeletedAt() != null) {
            throw new NoSuchElementException("信封不存在");
        }
        if (userId == null || !userId.equals(envelope.getRecipientUserId())) {
            throw new AccessDeniedException("无权访问他人的信封");
        }
        return envelope;
    }

    private void markReadIfNeededSync(UserEnvelope envelope) {
        if (Boolean.TRUE.equals(envelope.getIsRead())) {
            return;
        }
        Instant now = Instant.now();
        envelope.setIsRead(true);
        envelope.setReadAt(now);
        UserEnvelope patch = new UserEnvelope();
        patch.setId(envelope.getId());
        patch.setIsRead(true);
        patch.setReadAt(now);
        envelopeMapper.updateById(patch);
    }

    private SecretPayloadData decryptPayloadSync(String encryptedPayload) {
        try {
            String plainJson = encryptionService.decrypt(encryptedPayload);
            return objectMapper.readValue(plainJson, SecretPayloadData.class);
        } catch (Exception ex) {
            throw new IllegalStateException("解密信封凭据失败", ex);
        }
    }

    private AiConfigRequest buildAiConfigRequest(
            UserEnvelope envelope,
            SecretPayloadData payload,
            String customName) {
        String provider = (payload.getProvider() != null && !payload.getProvider().isBlank())
                ? payload.getProvider().trim()
                : DEFAULT_PROVIDER;

        ProviderInfo matchedProvider = findProviderInfo(provider);
        String baseUrl = (payload.getBaseUrl() != null && !payload.getBaseUrl().isBlank())
                ? payload.getBaseUrl().trim()
                : (matchedProvider != null && matchedProvider.getDefaultBaseUrl() != null
                        && !matchedProvider.getDefaultBaseUrl().isBlank()
                        ? matchedProvider.getDefaultBaseUrl()
                        : FALLBACK_BASE_URL);

        String model = (payload.getModelName() != null && !payload.getModelName().isBlank())
                ? payload.getModelName().trim()
                : (matchedProvider != null && matchedProvider.getModels() != null
                        && !matchedProvider.getModels().isEmpty()
                        ? matchedProvider.getModels().get(0)
                        : FALLBACK_MODEL);

        String name = (customName != null && !customName.isBlank())
                ? customName.trim()
                : (envelope.getTitle() != null && !envelope.getTitle().isBlank()
                        ? trimToMax(envelope.getTitle().trim(), 60)
                        : "信封导入 · " + provider);

        AiConfigRequest req = new AiConfigRequest();
        req.setName(name);
        req.setProvider(provider);
        req.setApiKey(payload.getApiKey());
        req.setBaseUrl(baseUrl);
        req.setModel(model);
        req.setModels(List.of(model));
        req.setMaxTokens(4096);
        return req;
    }

    private ProviderInfo findProviderInfo(String providerName) {
        if (providerName == null || providerName.isBlank()) {
            return null;
        }
        List<ProviderInfo> providers = aiConfigService.getProviders();
        if (providers == null) {
            return null;
        }
        for (ProviderInfo info : providers) {
            if (info != null && providerName.equalsIgnoreCase(info.getName())) {
                return info;
            }
        }
        return null;
    }

    String buildPayloadPreview(String apiKey, String provider, Long tokenAmount) {
        List<String> parts = new ArrayList<>(3);
        if (tokenAmount != null && tokenAmount > 0) {
            parts.add(formatTokenAmount(tokenAmount) + " Token");
        }
        if (provider != null && !provider.isBlank()) {
            parts.add(provider.trim());
        }
        parts.add(encryptionService.mask(apiKey));
        return trimToMax(String.join(" · ", parts), 255);
    }

    static String formatTokenAmount(long amount) {
        if (amount >= 100_000_000L && amount % 100_000_000L == 0) {
            return (amount / 100_000_000L) + "亿";
        }
        if (amount >= 1_000_000L && amount % 1_000_000L == 0) {
            return (amount / 1_000_000L) + "M";
        }
        if (amount >= 1_000L && amount % 1_000L == 0) {
            return (amount / 1_000L) + "K";
        }
        return String.valueOf(amount);
    }

    private <T> T executeInTx(Supplier<T> action) {
        TransactionTemplate tx = this.transactionTemplate;
        if (tx != null) {
            return tx.execute(status -> action.get());
        }
        return action.get();
    }

    private <T> T executeInNestedTx(Supplier<T> action) {
        TransactionTemplate nested = this.nestedTransactionTemplate;
        if (nested != null) {
            return nested.execute(status -> action.get());
        }
        return action.get();
    }

    private void pushInboxNewEventSafely(UserEnvelope envelope) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    doPushInboxNewEvent(envelope);
                }
            });
            return;
        }
        doPushInboxNewEvent(envelope);
    }

    private void doPushInboxNewEvent(UserEnvelope envelope) {
        try {
            UserEnvelopeResponse resp = UserEnvelopeResponse.fromEntity(envelope);
            enrichGrantMetadataSync(List.of(resp));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("envelope", resp);
            realtimeEventPublisher.pushToUser(envelope.getRecipientUserId(), "inbox.new", payload);
        } catch (Exception ex) {
            log.warn("信封 WS 通知推送失败(已忽略，信封已落库): envelopeId={}, err={}",
                    envelope.getId(), ex.getMessage());
        }
    }

    private static String normalizeCategory(String rawCategory, String fallback) {
        if (rawCategory == null || rawCategory.isBlank()) {
            return fallback;
        }
        String upper = rawCategory.trim().toUpperCase(Locale.ROOT);
        return ALLOWED_CATEGORIES.contains(upper) ? upper : fallback;
    }

    private static String requireTrimmed(String value, String message, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException("内容长度不能超过 " + maxLen + " 字符");
        }
        return trimmed;
    }

    private static String trimOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String trimToMax(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    // ==================== 内部记录与返回结构 ====================

    private record PreparedImport(
            UserEnvelope envelope,
            AiConfigRequest request,
            UUID previousActiveConfigId,
            UUID grantId) {
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class SecretPayloadData {
        private String apiKey;
        private String provider;
        private String baseUrl;
        private String modelName;
        private Long tokenAmount;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ImportAiConfigResult {
        private UUID envelopeId;
        private AiConfigResponse aiConfig;
        private Instant claimedAt;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdminSendResult {
        private int sentCount;
        private boolean broadcast;
        private UUID envelopeId;
    }
}
