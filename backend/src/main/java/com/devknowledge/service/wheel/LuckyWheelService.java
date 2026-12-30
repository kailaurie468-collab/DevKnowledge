package com.devknowledge.service.wheel;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.devknowledge.dto.LuckyWheelDtos.AdminFulfillSpinRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminImportKeyPoolRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminImportKeyPoolResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelPrizeRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelPrizeResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinPageResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinResponse;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelPrizePublicDto;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelSpinResponse;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelStatusResponse;
import com.devknowledge.mapper.LuckyWheelKeyPoolMapper;
import com.devknowledge.mapper.LuckyWheelPrizeMapper;
import com.devknowledge.mapper.LuckyWheelSpinMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.LuckyWheelKeyPool;
import com.devknowledge.model.LuckyWheelPrize;
import com.devknowledge.model.LuckyWheelSpin;
import com.devknowledge.model.PlatformAiChannel;
import com.devknowledge.model.User;
import com.devknowledge.model.UserTokenGrant;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import com.devknowledge.service.inbox.EnvelopeDeliverRequest;
import com.devknowledge.service.inbox.EnvelopeDeliveryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;

/**
 * 新人幸运大转盘核心服务：
 * <ul>
 *     <li>基于 {@link SecureRandom} 对启用且有库存的奖项执行加权随机抽奖，并通过 SQL 原子扣减库存；</li>
 *     <li>通过数据库 {@code UNIQUE(user_id)} 与事务保证每用户严格限抽 1 次，并按运行时配置校验开关、新用户门槛与 IP 每日上限；</li>
 *     <li>中奖后优先从 {@code lucky_wheel_key_pool}（{@code FOR UPDATE SKIP LOCKED}）或奖项兜底 Key 自动经站内信封发奖；无预置 Key 时落入 {@code PENDING} 待开发者信封手动发奖；</li>
 *     <li>所有阻塞 JDBC / 加解密操作统一调度在 {@code Schedulers.boundedElastic()}，严禁阻塞 Netty EventLoop。</li>
 * </ul>
 */
@Service
public class LuckyWheelService {

    private static final Logger log = LoggerFactory.getLogger(LuckyWheelService.class);

    public static final String CONFIG_KEY_ENABLED = "feature.lucky_wheel.enabled";
    public static final String CONFIG_KEY_ONLY_NEW_USERS = "lucky_wheel.only_new_users";
    public static final String CONFIG_KEY_MAX_SPINS_PER_IP = "lucky_wheel.max_spins_per_ip_per_day";

    public static final String PRIZE_TYPE_API_KEY = "API_KEY";
    public static final String PRIZE_TYPE_TOKEN_PACK = "TOKEN_PACK";
    public static final String PRIZE_TYPE_THANKS = "THANKS";

    public static final String FULFILLMENT_NONE = "NONE";
    public static final String FULFILLMENT_PENDING = "PENDING";
    public static final String FULFILLMENT_FULFILLED = "FULFILLED";

    public static final String KEY_STATUS_AVAILABLE = "AVAILABLE";

    private static final Set<String> ALLOWED_PRIZE_TYPES = Set.of(
            PRIZE_TYPE_API_KEY, PRIZE_TYPE_TOKEN_PACK, PRIZE_TYPE_THANKS);
    private static final Set<String> ALLOWED_FULFILLMENT_FILTERS = Set.of(
            "ALL", FULFILLMENT_PENDING, FULFILLMENT_FULFILLED, FULFILLMENT_NONE);

    private static final long NEW_USER_WINDOW_DAYS = 7L;
    private static final int DEFAULT_MAX_SPINS_PER_IP_PER_DAY = 10;
    private static final int MAX_KEY_IMPORT_BATCH = 500;
    private static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");

    private final LuckyWheelPrizeMapper prizeMapper;
    private final LuckyWheelKeyPoolMapper keyPoolMapper;
    private final LuckyWheelSpinMapper spinMapper;
    private final UserMapper userMapper;
    private final EncryptionService encryptionService;
    private final EnvelopeDeliveryService envelopeDeliveryService;
    private final RuntimeConfigReader runtimeConfigReader;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate nestedTransactionTemplate;
    private final Clock clock;
    private final IntUnaryOperator randomIntBound;
    private volatile PlatformTokenGrantService platformTokenGrantService;

    @Autowired
    public LuckyWheelService(
            LuckyWheelPrizeMapper prizeMapper,
            LuckyWheelKeyPoolMapper keyPoolMapper,
            LuckyWheelSpinMapper spinMapper,
            UserMapper userMapper,
            EncryptionService encryptionService,
            @Autowired(required = false) EnvelopeDeliveryService envelopeDeliveryService,
            @Autowired(required = false) RuntimeConfigReader runtimeConfigReader,
            @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this(
                prizeMapper,
                keyPoolMapper,
                spinMapper,
                userMapper,
                encryptionService,
                envelopeDeliveryService,
                runtimeConfigReader,
                transactionManager != null ? new TransactionTemplate(transactionManager) : null,
                Clock.systemUTC(),
                new SecureRandom()::nextInt
        );
    }

    LuckyWheelService(
            LuckyWheelPrizeMapper prizeMapper,
            LuckyWheelKeyPoolMapper keyPoolMapper,
            LuckyWheelSpinMapper spinMapper,
            UserMapper userMapper,
            EncryptionService encryptionService,
            EnvelopeDeliveryService envelopeDeliveryService,
            RuntimeConfigReader runtimeConfigReader,
            TransactionTemplate transactionTemplate,
            Clock clock,
            IntUnaryOperator randomIntBound) {
        this.prizeMapper = prizeMapper;
        this.keyPoolMapper = keyPoolMapper;
        this.spinMapper = spinMapper;
        this.userMapper = userMapper;
        this.encryptionService = encryptionService;
        this.envelopeDeliveryService = envelopeDeliveryService;
        this.runtimeConfigReader = runtimeConfigReader;
        this.transactionTemplate = transactionTemplate;
        if (transactionTemplate != null && transactionTemplate.getTransactionManager() != null) {
            TransactionTemplate nested = new TransactionTemplate(transactionTemplate.getTransactionManager());
            nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
            this.nestedTransactionTemplate = nested;
        } else {
            this.nestedTransactionTemplate = null;
        }
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.randomIntBound = randomIntBound != null ? randomIntBound : new SecureRandom()::nextInt;
    }

    @Autowired(required = false)
    public void setPlatformTokenGrantService(PlatformTokenGrantService platformTokenGrantService) {
        this.platformTokenGrantService = platformTokenGrantService;
    }

    // =========================================================================
    // 用户端接口
    // =========================================================================

    /**
     * 查询当前用户的大转盘参与资格、展示奖品列表与历史抽奖结果。
     */
    public Mono<LuckyWheelStatusResponse> getStatus(UUID userId) {
        return Mono.fromCallable(() -> getStatusSync(userId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 执行一次大转盘抽奖（单用户限 1 次，支持自动 Key 池/兜底 Key 发奖或落入 PENDING 待管理员发奖）。
     */
    public Mono<LuckyWheelSpinResponse> spin(UUID userId, String clientIp) {
        return Mono.fromCallable(() -> spinSync(userId, clientIp))
                .subscribeOn(Schedulers.boundedElastic());
    }

    // =========================================================================
    // 管理员接口
    // =========================================================================

    /**
     * 管理员查看全部奖项配置（含实时概率占比、Key 池数量与共享 Key 脱敏掩码）。
     */
    public Mono<List<AdminLuckyWheelPrizeResponse>> listAdminPrizes() {
        return Mono.fromCallable(this::listAdminPrizesSync)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员新增奖项。
     */
    public Mono<AdminLuckyWheelPrizeResponse> createPrize(AdminLuckyWheelPrizeRequest request) {
        return Mono.fromCallable(() -> createPrizeSync(request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员更新奖项（支持调整权重/库存/启停/更新或清空兜底共享 API Key）。
     */
    public Mono<AdminLuckyWheelPrizeResponse> updatePrize(UUID prizeId, AdminLuckyWheelPrizeRequest request) {
        return Mono.fromCallable(() -> updatePrizeSync(prizeId, request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员删除奖项（历史中奖记录快照不受影响）。
     */
    public Mono<Boolean> deletePrize(UUID prizeId) {
        return Mono.fromCallable(() -> deletePrizeSync(prizeId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员批量导入指定奖项的独立 API Key 池（逐条 AES-256-GCM 加密并存脱敏掩码）。
     */
    public Mono<AdminImportKeyPoolResponse> importKeyPool(UUID prizeId, AdminImportKeyPoolRequest request) {
        return Mono.fromCallable(() -> importKeyPoolSync(prizeId, request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员按履约状态分页查看中奖记录。
     */
    public Mono<AdminLuckyWheelSpinPageResponse> listAdminSpins(String fulfillmentStatus, int page, int size) {
        return Mono.fromCallable(() -> listAdminSpinsSync(fulfillmentStatus, page, size))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员通过站内信封向待发奖（PENDING）记录发放 API Key 并实时推送用户未读通知。
     */
    public Mono<AdminLuckyWheelSpinResponse> fulfillSpin(
            UUID adminUserId, UUID spinId, AdminFulfillSpinRequest request) {
        return Mono.fromCallable(() -> fulfillSpinSync(adminUserId, spinId, request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    // =========================================================================
    // 同步核心实现（均在 boundedElastic 中运行）
    // =========================================================================

    private LuckyWheelStatusResponse getStatusSync(UUID userId) {
        boolean enabled = isWheelEnabled();
        boolean onlyNewUsers = isOnlyNewUsers();

        List<LuckyWheelPrize> enabledPrizes = listEnabledPrizesSync();
        long totalEnabledWeight = sumPositiveWeights(enabledPrizes);
        List<LuckyWheelPrizePublicDto> publicPrizes = new ArrayList<>(enabledPrizes.size());
        boolean hasDrawablePrize = false;
        for (LuckyWheelPrize prize : enabledPrizes) {
            boolean available = isStockAvailable(prize);
            int w = safeWeight(prize);
            if (available && w > 0) {
                hasDrawablePrize = true;
            }
            publicPrizes.add(LuckyWheelPrizePublicDto.builder()
                    .id(prize.getId())
                    .name(prize.getName())
                    .prizeType(prize.getPrizeType())
                    .description(prize.getDescription())
                    .tokenAmount(safeTokenAmount(prize))
                    .weight(w)
                    .probability(calculateProbability(w, totalEnabledWeight))
                    .sortOrder(prize.getSortOrder() != null ? prize.getSortOrder() : 0)
                    .available(available)
                    .build());
        }

        LuckyWheelSpin existingSpin = spinMapper.findByUserId(userId);
        boolean hasSpun = existingSpin != null;

        boolean eligible = false;
        String ineligibleReason = null;

        if (!enabled) {
            ineligibleReason = "新人转盘活动暂未开启";
        } else if (hasSpun) {
            ineligibleReason = "您已经参与过新人转盘抽奖了";
        } else {
            User user = userMapper.selectById(userId);
            if (user == null) {
                ineligibleReason = "用户信息不存在";
            } else if (onlyNewUsers && !isWithinNewUserWindow(user)) {
                ineligibleReason = "当前活动仅限近 " + NEW_USER_WINDOW_DAYS + " 天新注册用户参与";
            } else if (!hasDrawablePrize) {
                ineligibleReason = "当前奖池已抽完，请稍后再试";
            } else {
                eligible = true;
            }
        }

        return LuckyWheelStatusResponse.builder()
                .enabled(enabled)
                .eligible(eligible)
                .hasSpun(hasSpun)
                .onlyNewUsers(onlyNewUsers)
                .ineligibleReason(ineligibleReason)
                .prizes(publicPrizes)
                .existingSpin(existingSpin != null ? toSpinResponse(existingSpin) : null)
                .build();
    }

    private LuckyWheelSpinResponse spinSync(UUID userId, String clientIp) {
        if (!isWheelEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "新人转盘活动暂未开启");
        }

        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");
        }
        if (isOnlyNewUsers() && !isWithinNewUserWindow(user)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "当前活动仅限近 " + NEW_USER_WINDOW_DAYS + " 天新注册用户参与");
        }

        if (spinMapper.findByUserId(userId) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "您已经参与过新人转盘抽奖了");
        }

        String normalizedIp = normalizeIp(clientIp);
        checkIpDailyLimit(normalizedIp);

        try {
            LuckyWheelSpin spin = executeInTx(() -> executeSpinTransactionSync(userId, normalizedIp));
            return toSpinResponse(spin);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            if (isUniqueSpinViolation(e)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "您已经参与过新人转盘抽奖了");
            }
            throw e;
        }
    }

    private LuckyWheelSpin executeSpinTransactionSync(UUID userId, String normalizedIp) {
        // 事务内二次校验用户唯一记录与 IP 日频控（对有效 IP 加事务级咨询锁防并发绕过）
        if (spinMapper.findByUserId(userId) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "您已经参与过新人转盘抽奖了");
        }
        if (transactionTemplate != null
                && normalizedIp != null
                && !normalizedIp.isBlank()
                && !"unknown".equalsIgnoreCase(normalizedIp)
                && getMaxSpinsPerIpPerDay() > 0) {
            spinMapper.acquireIpAdvisoryLock("lucky_wheel_ip:" + normalizedIp);
        }
        checkIpDailyLimit(normalizedIp);

        List<LuckyWheelPrize> enabledPrizes = listEnabledPrizesSync();
        if (enabledPrizes.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前奖池暂未配置可用奖项");
        }

        Set<UUID> exhaustedPrizeIds = new HashSet<>();
        LuckyWheelPrize selected = null;
        int maxAttempts = Math.max(1, enabledPrizes.size());

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            List<LuckyWheelPrize> candidates = new ArrayList<>();
            for (LuckyWheelPrize prize : enabledPrizes) {
                if (prize.getId() == null || exhaustedPrizeIds.contains(prize.getId())) {
                    continue;
                }
                if (Boolean.TRUE.equals(prize.getEnabled())
                        && safeWeight(prize) > 0
                        && isStockAvailable(prize)) {
                    candidates.add(prize);
                }
            }
            if (candidates.isEmpty()) {
                break;
            }

            LuckyWheelPrize candidate = pickWeightedPrize(candidates);
            if (candidate == null) {
                break;
            }
            int updated = prizeMapper.decrementStockAtomically(candidate.getId());
            if (updated > 0) {
                selected = candidate;
                break;
            }
            exhaustedPrizeIds.add(candidate.getId());
        }

        if (selected == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前奖池已抽完，请稍后再试");
        }

        Instant now = clock.instant();
        boolean isThanks = PRIZE_TYPE_THANKS.equalsIgnoreCase(selected.getPrizeType());

        LuckyWheelSpin spin = new LuckyWheelSpin();
        spin.setId(UUID.randomUUID());
        spin.setUserId(userId);
        spin.setPrizeId(selected.getId());
        spin.setPrizeName(selected.getName());
        spin.setPrizeType(selected.getPrizeType());
        spin.setTokenAmount(isThanks ? 0L : safeTokenAmount(selected));
        spin.setFulfillmentStatus(isThanks ? FULFILLMENT_NONE : FULFILLMENT_PENDING);
        spin.setClientIp(normalizedIp);
        spin.setCreatedAt(now);

        // 先落盘以立即触发 UNIQUE(user_id) 约束，避免并发双抽时提前发出信封/WS 推送
        spinMapper.insert(spin);

        if (!isThanks && envelopeDeliveryService != null) {
            tryAutoFulfillInTx(spin, selected, userId, now);
        }

        return spin;
    }

    /**
     * 尝试自动发奖：
     * 1. 若奖项绑定了启用中的平台赞助通道（channelId），优先签发平台托管 Token 额度并通过信封送达（不暴露平台主 Key）；
     * 2. 否则尝试锁定 Key 池中最早的 AVAILABLE Key；
     * 3. 其次回退奖项配置的共享兜底 Key；
     * 4. 若均未配置，则保留 PENDING 状态等待管理员在后台手动信封发奖。
     */
    private void tryAutoFulfillInTx(
            LuckyWheelSpin spin, LuckyWheelPrize prize, UUID userId, Instant now) {
        PlatformTokenGrantService grantService = this.platformTokenGrantService;
        if (prize.getChannelId() != null
                && grantService != null
                && spin.getTokenAmount() != null
                && spin.getTokenAmount() > 0) {
            try {
                // 使用 PROPAGATION_NESTED (Savepoint) 隔离托管额度自动发奖，防止内部失败将外层 PG 事务置为 aborted；
                // 内层投递开启 deferWsPush=true，仅当 Savepoint 成功提交后再在外层事务注册 afterCommit 推送，杜绝幽灵通知。
                UUID fulfilledEnvelopeId = executeInNestedTx(() -> {
                    PlatformAiChannel ch = grantService.findEnabledChannelSync(prize.getChannelId());
                    if (ch == null) {
                        return null;
                    }
                    UserTokenGrant grant = grantService.issueGrantSync(
                            userId,
                            ch.getId(),
                            "幸运转盘 · " + prize.getName(),
                            spin.getTokenAmount(),
                            PlatformTokenGrantService.SOURCE_LUCKY_WHEEL,
                            spin.getId(),
                            null,
                            null,
                            null,
                            "新人幸运大转盘自动发奖");
                    EnvelopeDeliverRequest deliverRequest = EnvelopeDeliverRequest.builder()
                            .recipientUserId(userId)
                            .senderUserId(null)
                            .senderName("DevKnowledge 活动中心")
                            .category("PRIZE")
                            .title("🎉 幸运大转盘中奖通知：" + prize.getName())
                            .body(buildManagedGrantAutoFulfillBody(prize, ch))
                            .grantId(grant.getId())
                            .provider(ch.getProvider())
                            .modelName(ch.getDefaultModel())
                            .tokenAmount(spin.getTokenAmount())
                            .deferWsPush(true)
                            .build();
                    UUID envelopeId = envelopeDeliveryService.deliverEnvelopeSync(deliverRequest);
                    spinMapper.markAutoFulfilledWithGrant(spin.getId(), envelopeId, grant.getId(), now);
                    spin.setFulfillmentStatus(FULFILLMENT_FULFILLED);
                    spin.setEnvelopeId(envelopeId);
                    spin.setGrantId(grant.getId());
                    spin.setFulfilledAt(now);
                    return envelopeId;
                });
                if (fulfilledEnvelopeId != null) {
                    envelopeDeliveryService.scheduleWsPushAfterCommit(fulfilledEnvelopeId);
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("自动发放平台托管额度失败，已回滚至 Savepoint 并回退待人工发奖: prizeId={}, channelId={}, err={}",
                        prize.getId(), prize.getChannelId(), ex.getMessage());
            }
        }

        String plainApiKey = null;
        UUID usedKeyPoolId = null;

        LuckyWheelKeyPool poolKey = keyPoolMapper.lockNextAvailableKey(prize.getId());
        if (poolKey != null && poolKey.getEncryptedApiKey() != null && !poolKey.getEncryptedApiKey().isBlank()) {
            try {
                String decrypted = encryptionService.decrypt(poolKey.getEncryptedApiKey());
                if (decrypted != null && !decrypted.isBlank()) {
                    int assigned = keyPoolMapper.markAssigned(poolKey.getId(), userId);
                    if (assigned > 0) {
                        plainApiKey = decrypted.trim();
                        usedKeyPoolId = poolKey.getId();
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("自动发奖解密 Key 池记录失败，将回退待人工发奖: prizeId={}, poolKeyId={}, err={}",
                        prize.getId(), poolKey.getId(), ex.getMessage());
            }
        }

        if (plainApiKey == null
                && prize.getEncryptedApiKey() != null
                && !prize.getEncryptedApiKey().isBlank()) {
            try {
                String decrypted = encryptionService.decrypt(prize.getEncryptedApiKey());
                if (decrypted != null && !decrypted.isBlank()) {
                    plainApiKey = decrypted.trim();
                }
            } catch (RuntimeException ex) {
                log.warn("自动发奖解密奖项兜底共享 Key 失败，将回退待人工发奖: prizeId={}, err={}",
                        prize.getId(), ex.getMessage());
            }
        }

        if (plainApiKey == null) {
            return;
        }

        EnvelopeDeliverRequest deliverRequest = EnvelopeDeliverRequest.builder()
                .recipientUserId(userId)
                .senderUserId(null)
                .senderName("DevKnowledge 活动中心")
                .category("PRIZE")
                .title("🎉 幸运大转盘中奖通知：" + prize.getName())
                .body(buildAutoFulfillBody(prize))
                .apiKey(plainApiKey)
                .provider(trimToNull(prize.getProvider()))
                .baseUrl(trimToNull(prize.getBaseUrl()))
                .modelName(trimToNull(prize.getModelName()))
                .tokenAmount(spin.getTokenAmount())
                .build();

        UUID envelopeId = envelopeDeliveryService.deliverEnvelopeSync(deliverRequest);
        spinMapper.markAutoFulfilled(spin.getId(), usedKeyPoolId, envelopeId, now);

        spin.setFulfillmentStatus(FULFILLMENT_FULFILLED);
        spin.setKeyPoolId(usedKeyPoolId);
        spin.setEnvelopeId(envelopeId);
        spin.setFulfilledAt(now);
    }

    private List<AdminLuckyWheelPrizeResponse> listAdminPrizesSync() {
        List<LuckyWheelPrize> allPrizes = listAllPrizesOrderedSync();
        Map<UUID, LuckyWheelKeyPoolMapper.PrizeKeyPoolStats> statsByPrize = loadKeyPoolStatsMap();
        long totalEnabledWeight = sumPositiveWeights(
                allPrizes.stream().filter(p -> Boolean.TRUE.equals(p.getEnabled())).toList());

        List<AdminLuckyWheelPrizeResponse> result = new ArrayList<>(allPrizes.size());
        for (LuckyWheelPrize prize : allPrizes) {
            result.add(toAdminPrizeResponse(prize, totalEnabledWeight, statsByPrize.get(prize.getId())));
        }
        return result;
    }

    private AdminLuckyWheelPrizeResponse createPrizeSync(AdminLuckyWheelPrizeRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String prizeType = normalizePrizeType(req.getPrizeType());
        validateOptionalBaseUrl(req.getBaseUrl());

        int weight = req.getWeight() != null ? req.getWeight() : 0;
        if (weight < 0) {
            throw new IllegalArgumentException("权重不能小于 0");
        }

        int totalStock = req.getTotalStock() != null ? req.getTotalStock() : -1;
        int remainingStock;
        if (totalStock < 0) {
            totalStock = -1;
            remainingStock = -1;
        } else {
            remainingStock = req.getRemainingStock() != null
                    ? Math.max(0, Math.min(req.getRemainingStock(), totalStock))
                    : totalStock;
        }

        boolean isThanks = PRIZE_TYPE_THANKS.equals(prizeType);
        long tokenAmount = isThanks ? 0L : Math.max(0L, req.getTokenAmount() != null ? req.getTokenAmount() : 0L);

        String encryptedApiKey = null;
        if (!isThanks && req.getApiKey() != null && !req.getApiKey().isBlank()) {
            encryptedApiKey = encryptionService.encrypt(req.getApiKey().trim());
        }

        Instant now = clock.instant();
        LuckyWheelPrize entity = new LuckyWheelPrize();
        entity.setId(UUID.randomUUID());
        entity.setName(req.getName().trim());
        entity.setPrizeType(prizeType);
        entity.setDescription(trimToNull(req.getDescription()));
        entity.setWeight(weight);
        entity.setTotalStock(totalStock);
        entity.setRemainingStock(remainingStock);
        entity.setProvider(isThanks ? null : trimToNull(req.getProvider()));
        entity.setBaseUrl(isThanks ? null : trimToNull(req.getBaseUrl()));
        entity.setModelName(isThanks ? null : trimToNull(req.getModelName()));
        entity.setEncryptedApiKey(encryptedApiKey);
        entity.setChannelId(isThanks ? null : req.getChannelId());
        entity.setTokenAmount(tokenAmount);
        entity.setEnabled(req.getEnabled() == null || req.getEnabled());
        entity.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        prizeMapper.insert(entity);

        long totalEnabledWeight = sumEnabledWeightsFromDb();
        return toAdminPrizeResponse(entity, totalEnabledWeight, null);
    }

    private AdminLuckyWheelPrizeResponse updatePrizeSync(UUID prizeId, AdminLuckyWheelPrizeRequest req) {
        if (prizeId == null) {
            throw new IllegalArgumentException("奖项 ID 不能为空");
        }
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }

        LuckyWheelPrize existing = prizeMapper.selectById(prizeId);
        if (existing == null) {
            throw new NoSuchElementException("奖项不存在");
        }

        String prizeType = normalizePrizeType(req.getPrizeType());
        validateOptionalBaseUrl(req.getBaseUrl());

        int weight = req.getWeight() != null ? req.getWeight() : safeWeight(existing);
        if (weight < 0) {
            throw new IllegalArgumentException("权重不能小于 0");
        }

        int oldTotal = existing.getTotalStock() != null ? existing.getTotalStock() : -1;
        int oldRemaining = existing.getRemainingStock() != null ? existing.getRemainingStock() : -1;
        int newTotal = req.getTotalStock() != null ? req.getTotalStock() : oldTotal;
        int newRemaining;
        if (newTotal < 0) {
            newTotal = -1;
            newRemaining = -1;
        } else if (req.getRemainingStock() != null) {
            newRemaining = Math.max(0, Math.min(req.getRemainingStock(), newTotal));
        } else if (oldTotal < 0) {
            newRemaining = newTotal;
        } else {
            newRemaining = Math.max(0, Math.min(oldRemaining, newTotal));
        }

        boolean isThanks = PRIZE_TYPE_THANKS.equals(prizeType);
        long newTokenAmount = isThanks
                ? 0L
                : Math.max(0L, req.getTokenAmount() != null ? req.getTokenAmount() : safeTokenAmount(existing));

        String newEncryptedApiKey = existing.getEncryptedApiKey();
        if (isThanks || Boolean.TRUE.equals(req.getClearApiKey())) {
            newEncryptedApiKey = null;
        } else if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            newEncryptedApiKey = encryptionService.encrypt(req.getApiKey().trim());
        }

        String newName = req.getName().trim();
        String newDesc = trimToNull(req.getDescription());
        String newProvider = isThanks ? null : trimToNull(req.getProvider());
        String newBaseUrl = isThanks ? null : trimToNull(req.getBaseUrl());
        String newModelName = isThanks ? null : trimToNull(req.getModelName());
        UUID newChannelId = isThanks ? null : req.getChannelId();
        boolean newEnabled = req.getEnabled() != null ? req.getEnabled() : Boolean.TRUE.equals(existing.getEnabled());
        int newSortOrder = req.getSortOrder() != null
                ? req.getSortOrder()
                : (existing.getSortOrder() != null ? existing.getSortOrder() : 0);
        Instant now = clock.instant();

        // 使用 LambdaUpdateWrapper 显式 set 可空字段，确保清空描述、通道或兜底 Key 时真实写入 NULL
        LambdaUpdateWrapper<LuckyWheelPrize> updateWrapper = new LambdaUpdateWrapper<LuckyWheelPrize>()
                .eq(LuckyWheelPrize::getId, prizeId)
                .set(LuckyWheelPrize::getName, newName)
                .set(LuckyWheelPrize::getPrizeType, prizeType)
                .set(LuckyWheelPrize::getDescription, newDesc)
                .set(LuckyWheelPrize::getWeight, weight)
                .set(LuckyWheelPrize::getTotalStock, newTotal)
                .set(LuckyWheelPrize::getRemainingStock, newRemaining)
                .set(LuckyWheelPrize::getProvider, newProvider)
                .set(LuckyWheelPrize::getBaseUrl, newBaseUrl)
                .set(LuckyWheelPrize::getModelName, newModelName)
                .set(LuckyWheelPrize::getEncryptedApiKey, newEncryptedApiKey)
                .set(LuckyWheelPrize::getChannelId, newChannelId)
                .set(LuckyWheelPrize::getTokenAmount, newTokenAmount)
                .set(LuckyWheelPrize::getEnabled, newEnabled)
                .set(LuckyWheelPrize::getSortOrder, newSortOrder)
                .set(LuckyWheelPrize::getUpdatedAt, now);

        prizeMapper.update(null, updateWrapper);

        existing.setName(newName);
        existing.setPrizeType(prizeType);
        existing.setDescription(newDesc);
        existing.setWeight(weight);
        existing.setTotalStock(newTotal);
        existing.setRemainingStock(newRemaining);
        existing.setProvider(newProvider);
        existing.setBaseUrl(newBaseUrl);
        existing.setModelName(newModelName);
        existing.setEncryptedApiKey(newEncryptedApiKey);
        existing.setChannelId(newChannelId);
        existing.setTokenAmount(newTokenAmount);
        existing.setEnabled(newEnabled);
        existing.setSortOrder(newSortOrder);
        existing.setUpdatedAt(now);

        long totalEnabledWeight = sumEnabledWeightsFromDb();
        LuckyWheelKeyPoolMapper.PrizeKeyPoolStats stats = loadKeyPoolStatsMap().get(prizeId);
        return toAdminPrizeResponse(existing, totalEnabledWeight, stats);
    }

    private boolean deletePrizeSync(UUID prizeId) {
        if (prizeId == null) {
            return false;
        }
        return prizeMapper.deleteById(prizeId) > 0;
    }

    private AdminImportKeyPoolResponse importKeyPoolSync(UUID prizeId, AdminImportKeyPoolRequest req) {
        if (prizeId == null) {
            throw new IllegalArgumentException("奖项 ID 不能为空");
        }
        if (req == null || req.getApiKeys() == null || req.getApiKeys().isEmpty()) {
            throw new IllegalArgumentException("请至少提供一个 API Key");
        }
        if (req.getApiKeys().size() > MAX_KEY_IMPORT_BATCH) {
            throw new IllegalArgumentException("单次最多导入 " + MAX_KEY_IMPORT_BATCH + " 个 API Key");
        }

        LuckyWheelPrize prize = prizeMapper.selectById(prizeId);
        if (prize == null) {
            throw new NoSuchElementException("奖项不存在");
        }
        if (PRIZE_TYPE_THANKS.equalsIgnoreCase(prize.getPrizeType())) {
            throw new IllegalArgumentException("谢谢参与奖项不支持导入 API Key 池");
        }

        Set<String> uniqueKeys = new LinkedHashSet<>();
        int skipped = 0;
        for (String raw : req.getApiKeys()) {
            if (raw == null || raw.isBlank()) {
                skipped++;
                continue;
            }
            String trimmed = raw.trim();
            if (!uniqueKeys.add(trimmed)) {
                skipped++;
            }
        }
        if (uniqueKeys.isEmpty()) {
            throw new IllegalArgumentException("未检测到有效的非空 API Key");
        }

        final int skippedCount = skipped;
        return executeInTx(() -> {
            Instant now = clock.instant();
            int imported = 0;
            for (String plainKey : uniqueKeys) {
                LuckyWheelKeyPool entry = new LuckyWheelKeyPool();
                entry.setId(UUID.randomUUID());
                entry.setPrizeId(prizeId);
                entry.setEncryptedApiKey(encryptionService.encrypt(plainKey));
                entry.setKeyMask(encryptionService.mask(plainKey));
                entry.setStatus(KEY_STATUS_AVAILABLE);
                entry.setCreatedAt(now);
                keyPoolMapper.insert(entry);
                imported++;
            }
            long availableCount = keyPoolMapper.countAvailableByPrize(prizeId);
            return AdminImportKeyPoolResponse.builder()
                    .prizeId(prizeId)
                    .importedCount(imported)
                    .skippedCount(skippedCount)
                    .availableCount(availableCount)
                    .build();
        });
    }

    private AdminLuckyWheelSpinPageResponse listAdminSpinsSync(String fulfillmentStatus, int page, int size) {
        String normalizedFilter = normalizeFulfillmentFilter(fulfillmentStatus);
        int safeSize = Math.min(Math.max(1, size), 100);
        int requestedPage = Math.max(1, page);

        long total = spinMapper.countAdminSpins(normalizedFilter);
        long pendingCount = spinMapper.countPendingSpins();
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
        int effectivePage = totalPages == 0 ? 1 : Math.min(requestedPage, totalPages);
        int offset = (effectivePage - 1) * safeSize;

        List<AdminLuckyWheelSpinResponse> items = total == 0
                ? List.of()
                : spinMapper.listAdminSpins(normalizedFilter, offset, safeSize);

        return AdminLuckyWheelSpinPageResponse.builder()
                .items(items != null ? items : List.of())
                .page(effectivePage)
                .size(safeSize)
                .total(total)
                .totalPages(totalPages)
                .hasPrevious(effectivePage > 1 && totalPages > 0)
                .hasNext(effectivePage < totalPages)
                .pendingCount(pendingCount)
                .build();
    }

    private AdminLuckyWheelSpinResponse fulfillSpinSync(
            UUID adminUserId, UUID spinId, AdminFulfillSpinRequest req) {
        if (spinId == null) {
            throw new IllegalArgumentException("中奖记录 ID 不能为空");
        }
        if (req == null) {
            throw new IllegalArgumentException("发奖请求不能为空");
        }
        String mode = (req.getFulfillMode() != null && !req.getFulfillMode().isBlank())
                ? req.getFulfillMode().trim().toUpperCase(Locale.ROOT)
                : ((req.getApiKey() != null && !req.getApiKey().isBlank()) ? "API_KEY" : "MANAGED_GRANT");

        boolean managedMode = "MANAGED_GRANT".equals(mode);
        if (!managedMode) {
            if (!"API_KEY".equals(mode)) {
                throw new IllegalArgumentException("不支持的发奖模式：" + mode);
            }
            if (req.getApiKey() == null || req.getApiKey().isBlank()) {
                throw new IllegalArgumentException("API Key 不能为空");
            }
            validateOptionalBaseUrl(req.getBaseUrl());
        } else if (this.platformTokenGrantService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台托管额度服务暂不可用");
        }

        if (envelopeDeliveryService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "站内信封投递服务暂不可用");
        }

        LuckyWheelSpin updatedSpin = executeInTx(() -> {
            LuckyWheelSpin spin = spinMapper.lockById(spinId);
            if (spin == null) {
                throw new NoSuchElementException("中奖记录不存在");
            }
            if (FULFILLMENT_FULFILLED.equalsIgnoreCase(spin.getFulfillmentStatus())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该中奖记录已完成发奖，请勿重复发放");
            }
            if (!FULFILLMENT_PENDING.equalsIgnoreCase(spin.getFulfillmentStatus())) {
                throw new IllegalArgumentException("该抽奖记录无需发放奖品");
            }

            LuckyWheelPrize prize = spin.getPrizeId() != null ? prizeMapper.selectById(spin.getPrizeId()) : null;
            Instant now = clock.instant();

            if (managedMode) {
                long effectiveTokens = (req.getTokenAmount() != null && req.getTokenAmount() > 0)
                        ? req.getTokenAmount()
                        : (spin.getTokenAmount() != null ? spin.getTokenAmount() : 0L);
                if (effectiveTokens <= 0) {
                    throw new IllegalArgumentException("发放托管额度时 Token 数量必须大于 0");
                }
                UUID targetChannelId = req.getChannelId() != null
                        ? req.getChannelId()
                        : (prize != null ? prize.getChannelId() : null);

                UserTokenGrant grant = platformTokenGrantService.issueGrantSync(
                        spin.getUserId(),
                        targetChannelId,
                        "幸运转盘 · " + spin.getPrizeName(),
                        effectiveTokens,
                        PlatformTokenGrantService.SOURCE_LUCKY_WHEEL,
                        spin.getId(),
                        null,
                        req.getExpiresInDays(),
                        adminUserId,
                        req.getCustomMessage());
                PlatformAiChannel ch = platformTokenGrantService.findEnabledChannelSync(grant.getChannelId());

                EnvelopeDeliverRequest deliverRequest = EnvelopeDeliverRequest.builder()
                        .recipientUserId(spin.getUserId())
                        .senderUserId(adminUserId)
                        .senderName("开发者")
                        .category("PRIZE")
                        .title("🎁 恭喜领取大转盘额度：" + spin.getPrizeName())
                        .body(buildManagedGrantAdminFulfillBody(spin, effectiveTokens, ch, req.getCustomMessage()))
                        .grantId(grant.getId())
                        .provider(ch != null ? ch.getProvider() : null)
                        .modelName(ch != null ? ch.getDefaultModel() : null)
                        .tokenAmount(effectiveTokens)
                        .build();

                UUID envelopeId = envelopeDeliveryService.deliverEnvelopeSync(deliverRequest);
                int affected = spinMapper.markFulfilledWithGrantIfPending(
                        spinId, envelopeId, grant.getId(), now, adminUserId);
                if (affected == 0) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "该中奖记录状态已变更，请刷新后重试");
                }

                spin.setFulfillmentStatus(FULFILLMENT_FULFILLED);
                spin.setEnvelopeId(envelopeId);
                spin.setGrantId(grant.getId());
                spin.setFulfilledAt(now);
                spin.setFulfilledBy(adminUserId);
                return spin;
            }

            String provider = firstNonBlank(req.getProvider(), prize != null ? prize.getProvider() : null);
            String baseUrl = firstNonBlank(req.getBaseUrl(), prize != null ? prize.getBaseUrl() : null);
            String modelName = firstNonBlank(req.getModelName(), prize != null ? prize.getModelName() : null);

            EnvelopeDeliverRequest deliverRequest = EnvelopeDeliverRequest.builder()
                    .recipientUserId(spin.getUserId())
                    .senderUserId(adminUserId)
                    .senderName("开发者")
                    .category("PRIZE")
                    .title("🎁 恭喜领取大转盘奖品：" + spin.getPrizeName())
                    .body(buildAdminFulfillBody(spin, req.getCustomMessage()))
                    .apiKey(req.getApiKey().trim())
                    .provider(provider)
                    .baseUrl(baseUrl)
                    .modelName(modelName)
                    .tokenAmount(spin.getTokenAmount())
                    .build();

            UUID envelopeId = envelopeDeliveryService.deliverEnvelopeSync(deliverRequest);
            int affected = spinMapper.markFulfilledIfPending(spinId, envelopeId, now, adminUserId);
            if (affected == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该中奖记录状态已变更，请刷新后重试");
            }

            spin.setFulfillmentStatus(FULFILLMENT_FULFILLED);
            spin.setEnvelopeId(envelopeId);
            spin.setFulfilledAt(now);
            spin.setFulfilledBy(adminUserId);
            return spin;
        });

        User recipient = updatedSpin.getUserId() != null ? userMapper.selectById(updatedSpin.getUserId()) : null;
        return AdminLuckyWheelSpinResponse.builder()
                .id(updatedSpin.getId())
                .userId(updatedSpin.getUserId())
                .userEmail(recipient != null ? recipient.getEmail() : null)
                .userDisplayName(recipient != null ? recipient.getDisplayName() : null)
                .prizeId(updatedSpin.getPrizeId())
                .prizeName(updatedSpin.getPrizeName())
                .prizeType(updatedSpin.getPrizeType())
                .tokenAmount(updatedSpin.getTokenAmount() != null ? updatedSpin.getTokenAmount() : 0L)
                .fulfillmentStatus(updatedSpin.getFulfillmentStatus())
                .keyPoolId(updatedSpin.getKeyPoolId())
                .envelopeId(updatedSpin.getEnvelopeId())
                .grantId(updatedSpin.getGrantId())
                .fulfilledAt(updatedSpin.getFulfilledAt())
                .fulfilledBy(updatedSpin.getFulfilledBy())
                .clientIp(updatedSpin.getClientIp())
                .createdAt(updatedSpin.getCreatedAt())
                .build();
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    LuckyWheelPrize pickWeightedPrize(List<LuckyWheelPrize> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        long totalWeight = sumPositiveWeights(candidates);
        if (totalWeight <= 0) {
            return null;
        }
        int bound = (int) Math.min(Integer.MAX_VALUE, totalWeight);
        int roll = randomIntBound.applyAsInt(bound);
        if (roll < 0) {
            roll = Math.floorMod(roll, bound);
        } else if (roll >= bound) {
            roll = roll % bound;
        }
        long cumulative = 0L;
        for (LuckyWheelPrize candidate : candidates) {
            int w = safeWeight(candidate);
            if (w <= 0) {
                continue;
            }
            cumulative += w;
            if (roll < cumulative) {
                return candidate;
            }
        }
        return candidates.get(candidates.size() - 1);
    }

    private List<LuckyWheelPrize> listEnabledPrizesSync() {
        List<LuckyWheelPrize> list = prizeMapper.selectList(
                new LambdaQueryWrapper<LuckyWheelPrize>()
                        .eq(LuckyWheelPrize::getEnabled, true)
                        .orderByAsc(LuckyWheelPrize::getSortOrder)
                        .orderByAsc(LuckyWheelPrize::getCreatedAt));
        return list != null ? list : List.of();
    }

    private List<LuckyWheelPrize> listAllPrizesOrderedSync() {
        List<LuckyWheelPrize> list = prizeMapper.selectList(
                new LambdaQueryWrapper<LuckyWheelPrize>()
                        .orderByAsc(LuckyWheelPrize::getSortOrder)
                        .orderByAsc(LuckyWheelPrize::getCreatedAt));
        return list != null ? list : List.of();
    }

    private long sumEnabledWeightsFromDb() {
        return sumPositiveWeights(listEnabledPrizesSync());
    }

    private Map<UUID, LuckyWheelKeyPoolMapper.PrizeKeyPoolStats> loadKeyPoolStatsMap() {
        List<LuckyWheelKeyPoolMapper.PrizeKeyPoolStats> statsList = keyPoolMapper.countStatsByPrize();
        Map<UUID, LuckyWheelKeyPoolMapper.PrizeKeyPoolStats> map = new HashMap<>();
        if (statsList != null) {
            for (LuckyWheelKeyPoolMapper.PrizeKeyPoolStats s : statsList) {
                if (s != null && s.getPrizeId() != null) {
                    map.put(s.getPrizeId(), s);
                }
            }
        }
        return map;
    }

    private AdminLuckyWheelPrizeResponse toAdminPrizeResponse(
            LuckyWheelPrize prize,
            long totalEnabledWeight,
            LuckyWheelKeyPoolMapper.PrizeKeyPoolStats stats) {
        boolean hasSharedKey = prize.getEncryptedApiKey() != null && !prize.getEncryptedApiKey().isBlank();
        String mask = null;
        if (hasSharedKey) {
            try {
                mask = encryptionService.mask(encryptionService.decrypt(prize.getEncryptedApiKey()));
            } catch (RuntimeException ex) {
                mask = "***";
            }
        }
        boolean enabled = Boolean.TRUE.equals(prize.getEnabled());
        int weight = safeWeight(prize);
        double probability = enabled ? calculateProbability(weight, totalEnabledWeight) : 0.0;

        return AdminLuckyWheelPrizeResponse.builder()
                .id(prize.getId())
                .name(prize.getName())
                .prizeType(prize.getPrizeType())
                .description(prize.getDescription())
                .weight(weight)
                .probability(probability)
                .totalStock(prize.getTotalStock() != null ? prize.getTotalStock() : -1)
                .remainingStock(prize.getRemainingStock() != null ? prize.getRemainingStock() : -1)
                .provider(prize.getProvider())
                .baseUrl(prize.getBaseUrl())
                .modelName(prize.getModelName())
                .hasSharedApiKey(hasSharedKey)
                .sharedApiKeyMask(mask)
                .channelId(prize.getChannelId())
                .tokenAmount(safeTokenAmount(prize))
                .enabled(enabled)
                .sortOrder(prize.getSortOrder() != null ? prize.getSortOrder() : 0)
                .poolTotalCount(stats != null ? stats.getTotalKeys() : 0L)
                .poolAvailableCount(stats != null ? stats.getAvailableKeys() : 0L)
                .poolAssignedCount(stats != null ? stats.getAssignedKeys() : 0L)
                .createdAt(prize.getCreatedAt())
                .updatedAt(prize.getUpdatedAt())
                .build();
    }

    private LuckyWheelSpinResponse toSpinResponse(LuckyWheelSpin spin) {
        boolean won = !PRIZE_TYPE_THANKS.equalsIgnoreCase(spin.getPrizeType());
        String message;
        if (!won) {
            message = "感谢参与，祝你在 DevKnowledge 使用愉快！";
        } else if (FULFILLMENT_FULFILLED.equalsIgnoreCase(spin.getFulfillmentStatus())) {
            message = spin.getGrantId() != null
                    ? "恭喜抽中 " + spin.getPrizeName() + "！站内托管额度已自动送达你的右上角信封，点击「一键领取并启用」即可使用"
                    : "恭喜抽中 " + spin.getPrizeName() + "！API Key 已自动送达你的右上角信封，请立即查收";
        } else {
            message = "恭喜抽中 " + spin.getPrizeName() + "！开发者确认后将通过右上角信封为你发放站内体验额度";
        }

        return LuckyWheelSpinResponse.builder()
                .spinId(spin.getId())
                .prizeId(spin.getPrizeId())
                .prizeName(spin.getPrizeName())
                .prizeType(spin.getPrizeType())
                .tokenAmount(spin.getTokenAmount() != null ? spin.getTokenAmount() : 0L)
                .fulfillmentStatus(spin.getFulfillmentStatus())
                .envelopeId(spin.getEnvelopeId())
                .grantId(spin.getGrantId())
                .won(won)
                .message(message)
                .createdAt(spin.getCreatedAt())
                .fulfilledAt(spin.getFulfilledAt())
                .build();
    }

    private boolean isWheelEnabled() {
        return runtimeConfigReader == null
                || runtimeConfigReader.getBoolean(CONFIG_KEY_ENABLED, true);
    }

    private boolean isOnlyNewUsers() {
        return runtimeConfigReader != null
                && runtimeConfigReader.getBoolean(CONFIG_KEY_ONLY_NEW_USERS, false);
    }

    private int getMaxSpinsPerIpPerDay() {
        return runtimeConfigReader != null
                ? runtimeConfigReader.getInt(CONFIG_KEY_MAX_SPINS_PER_IP, DEFAULT_MAX_SPINS_PER_IP_PER_DAY)
                : DEFAULT_MAX_SPINS_PER_IP_PER_DAY;
    }

    private boolean isWithinNewUserWindow(User user) {
        if (user == null || user.getCreatedAt() == null) {
            return false;
        }
        Instant cutoff = clock.instant().minus(Duration.ofDays(NEW_USER_WINDOW_DAYS));
        return !user.getCreatedAt().isBefore(cutoff);
    }

    private void checkIpDailyLimit(String normalizedIp) {
        int maxPerIp = getMaxSpinsPerIpPerDay();
        if (maxPerIp <= 0 || normalizedIp == null || normalizedIp.isBlank() || "unknown".equalsIgnoreCase(normalizedIp)) {
            return;
        }
        Instant startOfToday = LocalDate.now(clock.withZone(BIZ_ZONE))
                .atStartOfDay(BIZ_ZONE)
                .toInstant();
        long ipCount = spinMapper.countByIpSince(normalizedIp, startOfToday);
        if (ipCount >= maxPerIp) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "当前 IP 今日抽奖次数已达上限，请明天再试");
        }
    }

    private <T> T executeInTx(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private <T> T executeInNestedTx(Supplier<T> action) {
        if (nestedTransactionTemplate != null) {
            return nestedTransactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private static boolean isUniqueSpinViolation(Throwable throwable) {
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth < 10) {
            if (cursor instanceof DuplicateKeyException || cursor instanceof DataIntegrityViolationException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx && "23505".equals(sqlEx.getSQLState())) {
                return true;
            }
            String msg = cursor.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("lucky_wheel_spins_user_id_key")
                        || lower.contains("duplicate key value violates unique constraint")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private static String normalizePrizeType(String prizeType) {
        if (prizeType == null || prizeType.isBlank()) {
            throw new IllegalArgumentException("奖项类型不能为空");
        }
        String normalized = prizeType.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PRIZE_TYPES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的奖项类型：" + prizeType + "（允许值：API_KEY / TOKEN_PACK / THANKS）");
        }
        return normalized;
    }

    private static String normalizeFulfillmentFilter(String status) {
        if (status == null || status.isBlank()) {
            return "ALL";
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_FULFILLMENT_FILTERS.contains(normalized)) {
            throw new IllegalArgumentException("不支持的发奖状态筛选：" + status);
        }
        return normalized;
    }

    private static void validateOptionalBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return;
        }
        String trimmed = baseUrl.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            throw new IllegalArgumentException("Base URL 必须以 http:// 或 https:// 开头");
        }
    }

    private static boolean isStockAvailable(LuckyWheelPrize prize) {
        if (prize == null) {
            return false;
        }
        int totalStock = prize.getTotalStock() != null ? prize.getTotalStock() : -1;
        if (totalStock < 0) {
            return true;
        }
        int remaining = prize.getRemainingStock() != null ? prize.getRemainingStock() : 0;
        return remaining > 0;
    }

    private static int safeWeight(LuckyWheelPrize prize) {
        return prize != null && prize.getWeight() != null ? Math.max(0, prize.getWeight()) : 0;
    }

    private static long safeTokenAmount(LuckyWheelPrize prize) {
        return prize != null && prize.getTokenAmount() != null ? Math.max(0L, prize.getTokenAmount()) : 0L;
    }

    private static long sumPositiveWeights(List<LuckyWheelPrize> prizes) {
        long sum = 0L;
        if (prizes == null) {
            return 0L;
        }
        for (LuckyWheelPrize p : prizes) {
            sum += safeWeight(p);
        }
        return sum;
    }

    static double calculateProbability(int weight, long totalWeight) {
        if (weight <= 0 || totalWeight <= 0) {
            return 0.0;
        }
        return Math.round((weight * 10000.0) / totalWeight) / 100.0;
    }

    private static String buildManagedGrantAutoFulfillBody(LuckyWheelPrize prize, PlatformAiChannel ch) {
        StringBuilder sb = new StringBuilder();
        sb.append("恭喜你在 DevKnowledge 新人幸运大转盘中抽中「").append(prize.getName()).append("」！");
        if (prize.getTokenAmount() != null && prize.getTokenAmount() > 0) {
            sb.append("\n已为你签发 ").append(formatTokens(prize.getTokenAmount())).append(" Tokens 站内托管体验额度");
            if (ch != null && ch.getDefaultModel() != null && !ch.getDefaultModel().isBlank()) {
                sb.append("（默认模型：").append(ch.getDefaultModel()).append("）");
            }
            sb.append("。");
        }
        sb.append("\n点击下方「一键领取并启用」即可直接在工作台调用 AI，无需配置 API Key，系统将按实际消耗自动计量扣减额度。");
        return sb.toString();
    }

    private static String buildManagedGrantAdminFulfillBody(
            LuckyWheelSpin spin, long tokenAmount, PlatformAiChannel ch, String customMessage) {
        StringBuilder sb = new StringBuilder();
        sb.append("恭喜你在 DevKnowledge 新人幸运大转盘中抽中「").append(spin.getPrizeName()).append("」！");
        sb.append("\n开发者已为你签发 ").append(formatTokens(tokenAmount)).append(" Tokens 站内托管体验额度");
        if (ch != null && ch.getDefaultModel() != null && !ch.getDefaultModel().isBlank()) {
            sb.append("（默认模型：").append(ch.getDefaultModel()).append("）");
        }
        sb.append("。");
        sb.append("\n点击下方「一键领取并启用」即可在工作台直接使用，无需填写 API Key，系统将按真实调用自动计量扣减额度。");
        if (customMessage != null && !customMessage.isBlank()) {
            sb.append("\n\n开发者附言：").append(customMessage.trim());
        }
        return sb.toString();
    }

    private static String buildAutoFulfillBody(LuckyWheelPrize prize) {
        StringBuilder sb = new StringBuilder();
        sb.append("恭喜你在 DevKnowledge 新人幸运大转盘中抽中「").append(prize.getName()).append("」！");
        if (prize.getTokenAmount() != null && prize.getTokenAmount() > 0) {
            sb.append("\n赠送额度：").append(formatTokens(prize.getTokenAmount())).append(" Tokens。");
        }
        sb.append("\n专属 API Key 已附带在本封信件中，你可以一键复制或在设置页配置使用。祝探索愉快！");
        return sb.toString();
    }

    private static String buildAdminFulfillBody(LuckyWheelSpin spin, String customMessage) {
        StringBuilder sb = new StringBuilder();
        sb.append("恭喜你在 DevKnowledge 新人幸运大转盘中抽中「").append(spin.getPrizeName()).append("」！");
        if (spin.getTokenAmount() != null && spin.getTokenAmount() > 0) {
            sb.append("\n奖品额度：").append(formatTokens(spin.getTokenAmount())).append(" Tokens。");
        }
        sb.append("\n开发者已为你准备好专属 API Key，请在本封信件中查收使用。");
        if (customMessage != null && !customMessage.isBlank()) {
            sb.append("\n\n开发者附言：").append(customMessage.trim());
        }
        return sb.toString();
    }

    private static String formatTokens(long tokens) {
        if (tokens >= 100_000_000L && tokens % 100_000_000L == 0) {
            return (tokens / 100_000_000L) + " 亿";
        }
        if (tokens >= 1_000_000L && tokens % 1_000_000L == 0) {
            return (tokens / 1_000_000L) + "M";
        }
        if (tokens >= 1_000L && tokens % 1_000L == 0) {
            return (tokens / 1_000L) + "K";
        }
        return String.valueOf(tokens);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String primary, String fallback) {
        String p = trimToNull(primary);
        return p != null ? p : trimToNull(fallback);
    }

    private static String normalizeIp(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String cleaned = raw.trim().replaceAll("[^0-9a-fA-F:.]", "");
        if (cleaned.isEmpty()) {
            return "unknown";
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }
}
