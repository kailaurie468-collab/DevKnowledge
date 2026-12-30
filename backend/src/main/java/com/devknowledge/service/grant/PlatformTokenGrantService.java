package com.devknowledge.service.grant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminCreateGrantRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminPlatformChannelRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminPlatformChannelResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminTokenGrantResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminTokenGrantRow;
import com.devknowledge.dto.TokenGrantDtos.UserTokenGrantSummary;
import com.devknowledge.mapper.PlatformAiChannelMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.mapper.UserTokenGrantMapper;
import com.devknowledge.model.PlatformAiChannel;
import com.devknowledge.model.User;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.UserTokenGrant;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.LlmUsageCapture;
import com.devknowledge.service.ai.OpenAiCompatibleAdapter;
import com.devknowledge.service.inbox.EnvelopeDeliverRequest;
import com.devknowledge.service.inbox.EnvelopeDeliveryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 平台赞助 AI 通道与用户托管赠送 Token 额度账本服务（方案 2 核心实现）。
 * <p>
 * 安全与计费保障：
 * <ul>
 *     <li>平台真实 API Key 仅经 AES-256-GCM 加密存放在 {@code platform_ai_channels}，严禁暴露给普通用户或写入用户配置表；</li>
 *     <li>每次使用托管赠送配置调用 LLM 前实时校验归属、状态、有效期与剩余 Token，并限制单账本并发在途数防刷超；</li>
 *     <li>每轮 LLM 结算（真实 usage 或 JTokkit 兜底估算，含中途取消）原子递增 {@code used_tokens}，用尽自动置 {@code EXHAUSTED}。</li>
 * </ul>
 */
@Service
public class PlatformTokenGrantService {

    private static final Logger log = LoggerFactory.getLogger(PlatformTokenGrantService.class);

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_EXHAUSTED = "EXHAUSTED";
    public static final String STATUS_REVOKED = "REVOKED";
    public static final String STATUS_EXPIRED = "EXPIRED";

    public static final String SOURCE_LUCKY_WHEEL = "LUCKY_WHEEL";
    public static final String SOURCE_ADMIN_GIFT = "ADMIN_GIFT";

    private static final Set<String> ALLOWED_STATUS_FILTERS =
            Set.of("ALL", STATUS_ACTIVE, STATUS_EXHAUSTED, STATUS_REVOKED, STATUS_EXPIRED);
    private static final int MAX_MODELS_PER_CHANNEL = 50;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_CONCURRENT_REQUESTS_PER_GRANT = 2;
    private static final Duration CHANNEL_TEST_TIMEOUT = Duration.ofSeconds(30);

    private final PlatformAiChannelMapper channelMapper;
    private final UserTokenGrantMapper grantMapper;
    private final UserMapper userMapper;
    private final EncryptionService encryptionService;
    private final ObjectProvider<AiProviderFactory> aiProviderFactoryProvider;
    private final ObjectProvider<EnvelopeDeliveryService> envelopeDeliveryServiceProvider;

    /** 单托管额度并发在途槽计数（基于 ConcurrentHashMap.compute 原子增减并在归 0 时自动清理） */
    private final ConcurrentHashMap<UUID, Integer> inFlightByGrant = new ConcurrentHashMap<>();
    private volatile TransactionTemplate transactionTemplate;
    private volatile OutboundUrlValidator outboundUrlValidator;

    @Autowired
    public PlatformTokenGrantService(
            PlatformAiChannelMapper channelMapper,
            UserTokenGrantMapper grantMapper,
            UserMapper userMapper,
            EncryptionService encryptionService,
            ObjectProvider<AiProviderFactory> aiProviderFactoryProvider,
            ObjectProvider<EnvelopeDeliveryService> envelopeDeliveryServiceProvider) {
        this.channelMapper = channelMapper;
        this.grantMapper = grantMapper;
        this.userMapper = userMapper;
        this.encryptionService = encryptionService;
        this.aiProviderFactoryProvider = aiProviderFactoryProvider;
        this.envelopeDeliveryServiceProvider = envelopeDeliveryServiceProvider;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager != null
                ? new TransactionTemplate(transactionManager)
                : null;
    }

    @Autowired(required = false)
    public void setOutboundUrlValidator(OutboundUrlValidator outboundUrlValidator) {
        this.outboundUrlValidator = outboundUrlValidator;
    }

    /** 运行时内存瞬时解析结果（含解密后的上游真实 Key，绝不落库/不缓存/不返回前端） */
    public record ResolvedManagedChannel(
            UUID grantId,
            UUID channelId,
            String channelName,
            String provider,
            String baseUrl,
            String decryptedApiKey,
            String defaultModel,
            List<String> allowedModels,
            int maxTokens,
            long totalTokens,
            long usedTokens,
            long remainingTokens
    ) {}

    /** 用于 AiConfigResponse / UserEnvelopeResponse 拼接的脱敏额度摘要（零密钥、零真实 Base URL） */
    public record GrantDisplayMeta(
            UUID grantId,
            String name,
            String provider,
            String defaultModel,
            List<String> allowedModels,
            int maxTokens,
            long totalTokens,
            long usedTokens,
            long remainingTokens,
            String status,
            Instant expiresAt
    ) {}

    // =========================================================================
    // 1. 管理员：平台赞助 AI 通道管理
    // =========================================================================

    public Mono<List<AdminPlatformChannelResponse>> listAdminChannels() {
        return Mono.fromCallable(() -> {
            List<PlatformAiChannel> channels = channelMapper.listAllOrdered();
            if (channels == null || channels.isEmpty()) {
                return List.<AdminPlatformChannelResponse>of();
            }
            return channels.stream()
                    .map(ch -> toChannelResponse(ch, channelMapper.countActiveGrantsByChannel(ch.getId())))
                    .toList();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<AdminPlatformChannelResponse> createChannel(AdminPlatformChannelRequest req) {
        return Mono.fromCallable(() -> createChannelSync(req))
                .subscribeOn(Schedulers.boundedElastic());
    }

    AdminPlatformChannelResponse createChannelSync(AdminPlatformChannelRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("通道配置不能为空");
        }
        String name = requireTrimmed(req.getName(), "通道名称不能为空", 100);
        String provider = normalizeProvider(req.getProvider());
        String baseUrl = normalizeAndValidateBaseUrl(req.getBaseUrl());
        String apiKey = requireTrimmed(req.getApiKey(), "新建平台赞助通道必须提供 API Key", 4096);
        List<String> normalizedModels = normalizeModels(req.getDefaultModel(), req.getModels());
        String defaultModel = normalizedModels.get(0);
        int maxTokens = req.getMaxTokens() != null && req.getMaxTokens() > 0 ? req.getMaxTokens() : 8192;
        boolean enabled = req.getEnabled() == null || req.getEnabled();

        List<PlatformAiChannel> existing = channelMapper.listAllOrdered();
        boolean isDefault = Boolean.TRUE.equals(req.getIsDefault()) || existing == null || existing.isEmpty();
        if (isDefault) {
            channelMapper.clearDefaultFlag();
        }

        Instant now = Instant.now();
        PlatformAiChannel entity = new PlatformAiChannel();
        entity.setId(UUID.randomUUID());
        entity.setName(name);
        entity.setProvider(provider);
        entity.setBaseUrl(baseUrl);
        entity.setEncryptedApiKey(encryptionService.encrypt(apiKey));
        entity.setDefaultModel(defaultModel);
        entity.setModels(normalizedModels);
        entity.setMaxTokens(maxTokens);
        entity.setEnabled(enabled);
        entity.setIsDefault(isDefault);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        channelMapper.insert(entity);
        return toChannelResponse(entity, 0L);
    }

    public Mono<AdminPlatformChannelResponse> updateChannel(UUID channelId, AdminPlatformChannelRequest req) {
        return Mono.fromCallable(() -> updateChannelSync(channelId, req))
                .subscribeOn(Schedulers.boundedElastic());
    }

    AdminPlatformChannelResponse updateChannelSync(UUID channelId, AdminPlatformChannelRequest req) {
        if (channelId == null || req == null) {
            throw new IllegalArgumentException("通道参数不完整");
        }
        PlatformAiChannel existing = channelMapper.selectById(channelId);
        if (existing == null) {
            throw new NoSuchElementException("平台赞助通道不存在");
        }
        if (req.getName() != null) {
            existing.setName(requireTrimmed(req.getName(), "通道名称不能为空", 100));
        }
        if (req.getProvider() != null) {
            existing.setProvider(normalizeProvider(req.getProvider()));
        }
        if (req.getBaseUrl() != null) {
            existing.setBaseUrl(normalizeAndValidateBaseUrl(req.getBaseUrl()));
        }
        if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            existing.setEncryptedApiKey(encryptionService.encrypt(req.getApiKey().trim()));
        }
        if (req.getDefaultModel() != null || req.getModels() != null) {
            List<String> normalized = normalizeModels(
                    req.getDefaultModel() != null ? req.getDefaultModel() : existing.getDefaultModel(),
                    req.getModels() != null ? req.getModels() : existing.getModels());
            existing.setDefaultModel(normalized.get(0));
            existing.setModels(normalized);
        }
        if (req.getMaxTokens() != null && req.getMaxTokens() > 0) {
            existing.setMaxTokens(req.getMaxTokens());
        }
        if (req.getEnabled() != null) {
            existing.setEnabled(req.getEnabled());
        }
        if (Boolean.TRUE.equals(req.getIsDefault())) {
            channelMapper.clearDefaultFlag();
            existing.setIsDefault(true);
        } else if (Boolean.FALSE.equals(req.getIsDefault())) {
            existing.setIsDefault(false);
        }
        existing.setUpdatedAt(Instant.now());
        channelMapper.updateById(existing);
        return toChannelResponse(existing, channelMapper.countActiveGrantsByChannel(channelId));
    }

    public Mono<Void> deleteChannel(UUID channelId) {
        return Mono.fromRunnable(() -> {
            PlatformAiChannel existing = channelMapper.selectById(channelId);
            if (existing == null) {
                throw new NoSuchElementException("平台赞助通道不存在");
            }
            long activeCount = channelMapper.countActiveGrantsByChannel(channelId);
            if (activeCount > 0) {
                throw new IllegalArgumentException("该通道仍有 " + activeCount + " 份生效中的赠送额度，请先停用相关额度后再删除");
            }
            long totalBound = grantMapper.selectCount(
                    new LambdaQueryWrapper<UserTokenGrant>().eq(UserTokenGrant::getChannelId, channelId));
            if (totalBound > 0) {
                throw new IllegalArgumentException("该通道存在历史赠送账本记录，建议直接将其关闭（停用）而非物理删除");
            }
            channelMapper.deleteById(channelId);
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    public Mono<AiConfigResponse.TestResult> testChannel(UUID channelId, String targetModel) {
        return Mono.fromCallable(() -> {
            PlatformAiChannel ch = channelMapper.selectById(channelId);
            if (ch == null) {
                throw new NoSuchElementException("平台赞助通道不存在");
            }
            UserAiConfig probe = new UserAiConfig();
            probe.setProvider(ch.getProvider());
            probe.setBaseUrl(ch.getBaseUrl());
            probe.setApiKey(encryptionService.decrypt(ch.getEncryptedApiKey()));
            probe.setModel((targetModel != null && !targetModel.isBlank()) ? targetModel.trim() : ch.getDefaultModel());
            probe.setMaxTokens(64);
            // 故意不设置 grantId，确保探活测试不扣减任何用户额度
            return probe;
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(probe -> {
                    AiProviderFactory factory = aiProviderFactoryProvider != null
                            ? aiProviderFactoryProvider.getIfAvailable()
                            : null;
                    if (factory == null) {
                        return Mono.just(new AiConfigResponse.TestResult(false, "AI 适配器未初始化"));
                    }
                    AiProviderAdapter adapter;
                    try {
                        adapter = factory.getAdapter(probe.getProvider());
                    } catch (Exception e) {
                        return Mono.just(new AiConfigResponse.TestResult(false, "不支持的服务商: " + probe.getProvider()));
                    }
                    AtomicReference<OpenAiCompatibleAdapter.UsageProbeSnapshot> usageProbeRef = new AtomicReference<>();
                    return adapter.streamCompletion("You are a test assistant.", "Reply with: OK", probe)
                            .contextWrite(OpenAiCompatibleAdapter.attachUsageProbe(usageProbeRef))
                            .filter(chunk -> chunk != null && !chunk.isEmpty())
                            .timeout(CHANNEL_TEST_TIMEOUT)
                            .collectList()
                            .map(chunks -> {
                                OpenAiCompatibleAdapter.UsageProbeSnapshot snap = usageProbeRef.get();
                                boolean usageReported = snap != null && snap.usageReported();
                                if (chunks.isEmpty() && !usageReported) {
                                    return new AiConfigResponse.TestResult(false, "连接成功但未收到有效响应");
                                }
                                boolean kvSupported = snap != null && snap.kvCacheFieldSupported();
                                String kvField = snap != null ? snap.kvCacheFieldName() : null;
                                String hint = usageReported
                                        ? "上游已返回真实 Token 用量，可精准按真实消耗扣减用户赠送额度。"
                                        : "上游未返回 usage，扣减额度时将自动使用 JTokkit 估算兜底。";
                                return new AiConfigResponse.TestResult(
                                        true,
                                        "平台通道连接成功！模型 " + probe.getModel() + " 响应正常",
                                        usageReported,
                                        kvSupported,
                                        kvField,
                                        hint);
                            })
                            .onErrorResume(e -> {
                                String sanitized = SensitiveDataSanitizer.sanitize(e.getMessage());
                                if (e instanceof TimeoutException) {
                                    return Mono.just(new AiConfigResponse.TestResult(false, "通道连接超时（30秒）"));
                                }
                                return Mono.just(new AiConfigResponse.TestResult(
                                        false,
                                        "通道连接失败: " + (sanitized != null ? sanitized : e.getClass().getSimpleName())));
                            });
                });
    }

    // =========================================================================
    // 2. 管理员：用户赠送 Token 额度账本管理与发放
    // =========================================================================

    /**
     * 同步签发一份托管赠送 Token 额度账本（供转盘发奖、后台发信封、管理员直发共用，调用方需在 boundedElastic/事务内）。
     */
    public UserTokenGrant issueGrantSync(
            UUID userId,
            UUID channelId,
            String name,
            long totalTokens,
            String source,
            UUID sourceRefId,
            List<String> allowedModels,
            Integer expiresInDays,
            UUID grantedBy,
            String note) {
        if (userId == null) {
            throw new IllegalArgumentException("收件用户 ID 不能为空");
        }
        if (totalTokens <= 0) {
            throw new IllegalArgumentException("赠送 Token 额度必须大于 0");
        }
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new NoSuchElementException("目标用户不存在");
        }
        PlatformAiChannel channel = resolveChannelForIssuanceSync(channelId);
        return issueGrantForPreloadedChannelSync(
                userId, channel, name, totalTokens, source, sourceRefId, allowedModels, expiresInDays, grantedBy, note);
    }

    /**
     * 使用预加载的已启用赞助通道同步签发一份托管赠送 Token 额度账本（供全员广播等批量场景消除每用户 N+1 查库）。
     */
    public UserTokenGrant issueGrantForPreloadedChannelSync(
            UUID userId,
            PlatformAiChannel channel,
            String name,
            long totalTokens,
            String source,
            UUID sourceRefId,
            List<String> allowedModels,
            Integer expiresInDays,
            UUID grantedBy,
            String note) {
        if (userId == null) {
            throw new IllegalArgumentException("收件用户 ID 不能为空");
        }
        if (channel == null || channel.getId() == null) {
            throw new IllegalArgumentException("平台赞助通道不能为空");
        }
        if (!Boolean.TRUE.equals(channel.getEnabled())) {
            throw new IllegalArgumentException("指定的平台赞助通道已停用，请先启用或更换通道");
        }
        if (totalTokens <= 0) {
            throw new IllegalArgumentException("赠送 Token 额度必须大于 0");
        }
        List<String> channelModels = resolveChannelModels(channel);
        List<String> effectiveAllowed = null;
        if (allowedModels != null && !allowedModels.isEmpty()) {
            List<String> filtered = allowedModels.stream()
                    .filter(m -> m != null && !m.isBlank())
                    .map(String::trim)
                    .filter(channelModels::contains)
                    .distinct()
                    .toList();
            if (!filtered.isEmpty()) {
                effectiveAllowed = filtered;
            }
        }

        Instant now = Instant.now();
        Instant expiresAt = (expiresInDays != null && expiresInDays > 0)
                ? now.plus(Duration.ofDays(expiresInDays))
                : null;

        String safeName = (name != null && !name.isBlank())
                ? truncate(name.trim(), 120)
                : "官方赠送 · " + formatCompactTokens(totalTokens) + " 额度";
        String safeSource = (source != null && !source.isBlank()) ? source.trim().toUpperCase(Locale.ROOT) : SOURCE_ADMIN_GIFT;

        UserTokenGrant grant = new UserTokenGrant();
        grant.setId(UUID.randomUUID());
        grant.setUserId(userId);
        grant.setChannelId(channel.getId());
        grant.setName(safeName);
        grant.setTotalTokens(totalTokens);
        grant.setUsedTokens(0L);
        grant.setStatus(STATUS_ACTIVE);
        grant.setSource(safeSource);
        grant.setSourceRefId(sourceRefId);
        grant.setAllowedModels(effectiveAllowed);
        grant.setExpiresAt(expiresAt);
        grant.setGrantedBy(grantedBy);
        grant.setNote(truncate(note, 500));
        grant.setCreatedAt(now);
        grant.setUpdatedAt(now);

        grantMapper.insert(grant);
        return grant;
    }

    public PlatformAiChannel findDefaultEnabledChannelSync() {
        return channelMapper.findDefaultEnabledChannel();
    }

    public PlatformAiChannel findEnabledChannelSync(UUID channelId) {
        if (channelId == null) {
            return channelMapper.findDefaultEnabledChannel();
        }
        PlatformAiChannel ch = channelMapper.selectById(channelId);
        return (ch != null && Boolean.TRUE.equals(ch.getEnabled())) ? ch : null;
    }

    public Mono<AdminTokenGrantResponse> createGrantFromAdmin(UUID adminUserId, AdminCreateGrantRequest req) {
        return Mono.fromCallable(() -> {
            if (req == null || req.getUserId() == null) {
                throw new IllegalArgumentException("请选择目标用户");
            }
            TransactionTemplate tx = this.transactionTemplate;
            UserTokenGrant grant = tx != null
                    ? tx.execute(status -> createGrantAndDeliverEnvelopeSync(adminUserId, req))
                    : createGrantAndDeliverEnvelopeSync(adminUserId, req);
            if (grant == null) {
                throw new IllegalStateException("发放赠送额度失败");
            }

            User user = userMapper.selectById(grant.getUserId());
            PlatformAiChannel ch = channelMapper.selectById(grant.getChannelId());
            return toAdminGrantResponse(grant, user, ch);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private UserTokenGrant createGrantAndDeliverEnvelopeSync(UUID adminUserId, AdminCreateGrantRequest req) {
        long totalTokens = req.getTotalTokens() != null ? req.getTotalTokens() : 0L;
        UserTokenGrant grant = issueGrantSync(
                req.getUserId(),
                req.getChannelId(),
                req.getName(),
                totalTokens,
                SOURCE_ADMIN_GIFT,
                null,
                req.getAllowedModels(),
                req.getExpiresInDays(),
                adminUserId,
                req.getNote());

        boolean shouldSendEnvelope = req.getSendEnvelope() == null || req.getSendEnvelope();
        EnvelopeDeliveryService delivery = envelopeDeliveryServiceProvider != null
                ? envelopeDeliveryServiceProvider.getIfAvailable()
                : null;
        if (shouldSendEnvelope && delivery != null) {
            PlatformAiChannel ch = channelMapper.selectById(grant.getChannelId());
            String title = (req.getEnvelopeTitle() != null && !req.getEnvelopeTitle().isBlank())
                    ? req.getEnvelopeTitle().trim()
                    : "收到官方赠送额度：" + formatCompactTokens(grant.getTotalTokens()) + " Tokens";
            String body = (req.getEnvelopeBody() != null && !req.getEnvelopeBody().isBlank())
                    ? req.getEnvelopeBody().trim()
                    : "开发者已向你赠送 " + formatCompactTokens(grant.getTotalTokens())
                            + " Tokens 站内托管额度（模型：" + (ch != null ? ch.getDefaultModel() : "平台默认")
                            + "）。点击下方「一键领取并启用」即可在工作台直接使用，无需填写 API Key。";
            delivery.deliverEnvelopeSync(EnvelopeDeliverRequest.builder()
                    .recipientUserId(grant.getUserId())
                    .senderUserId(adminUserId)
                    .senderName("开发者")
                    .category("DEVELOPER")
                    .title(title)
                    .body(body)
                    .grantId(grant.getId())
                    .provider(ch != null ? ch.getProvider() : null)
                    .modelName(ch != null ? ch.getDefaultModel() : null)
                    .tokenAmount(grant.getTotalTokens())
                    .build());
        }
        return grant;
    }

    public Mono<AdminPageResponse<AdminTokenGrantResponse>> listAdminGrants(
            String statusFilter,
            String keyword,
            int page,
            int size) {
        String normalizedStatus = normalizeStatusFilter(statusFilter);
        String keywordPattern = buildIlikePattern(keyword);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        int offset = (safePage - 1) * safeSize;

        return Mono.fromCallable(() -> {
            List<AdminTokenGrantRow> rows = grantMapper.listAdminGrants(normalizedStatus, keywordPattern, safeSize, offset);
            long total = grantMapper.countAdminGrants(normalizedStatus, keywordPattern);
            int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
            List<AdminTokenGrantResponse> items = rows == null
                    ? List.of()
                    : rows.stream().map(this::toAdminGrantResponse).toList();
            return new AdminPageResponse<>(
                    items, safePage, safeSize, total, totalPages, safePage < totalPages, safePage > 1);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<AdminTokenGrantResponse> topUpGrant(UUID grantId, long additionalTokens) {
        if (additionalTokens <= 0) {
            return Mono.error(new IllegalArgumentException("追加的 Token 额度必须大于 0"));
        }
        return Mono.fromCallable(() -> {
            UserTokenGrant existing = grantMapper.selectById(grantId);
            if (existing == null) {
                throw new NoSuchElementException("赠送额度账本不存在");
            }
            grantMapper.topUpTokensAtomically(grantId, additionalTokens);
            UserTokenGrant updated = grantMapper.selectById(grantId);
            User user = updated != null ? userMapper.selectById(updated.getUserId()) : null;
            PlatformAiChannel ch = updated != null ? channelMapper.selectById(updated.getChannelId()) : null;
            return toAdminGrantResponse(updated != null ? updated : existing, user, ch);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<AdminTokenGrantResponse> updateGrantStatus(UUID grantId, String targetStatus) {
        String normalized = targetStatus == null ? "" : targetStatus.trim().toUpperCase(Locale.ROOT);
        if (!STATUS_ACTIVE.equals(normalized) && !STATUS_REVOKED.equals(normalized)) {
            return Mono.error(new IllegalArgumentException("仅支持切换为 ACTIVE 或 REVOKED 状态"));
        }
        return Mono.fromCallable(() -> {
            UserTokenGrant existing = grantMapper.selectById(grantId);
            if (existing == null) {
                throw new NoSuchElementException("赠送额度账本不存在");
            }
            if (STATUS_ACTIVE.equals(normalized)) {
                long used = existing.getUsedTokens() != null ? existing.getUsedTokens() : 0L;
                long total = existing.getTotalTokens() != null ? existing.getTotalTokens() : 0L;
                if (used >= total) {
                    throw new IllegalArgumentException("该额度已耗尽，请先追加额度后再恢复启用");
                }
                if (existing.getExpiresAt() != null && Instant.now().isAfter(existing.getExpiresAt())) {
                    throw new IllegalArgumentException("该额度已过期，无法恢复启用");
                }
            }
            grantMapper.updateStatus(grantId, normalized);
            existing.setStatus(normalized);
            existing.setUpdatedAt(Instant.now());
            User user = userMapper.selectById(existing.getUserId());
            PlatformAiChannel ch = channelMapper.selectById(existing.getChannelId());
            return toAdminGrantResponse(existing, user, ch);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // =========================================================================
    // 3. 用户端查询 + 运行时通道解析、并发保护与原子扣费
    // =========================================================================

    public Mono<List<UserTokenGrantSummary>> listMyGrants(UUID userId) {
        if (userId == null) {
            return Mono.just(List.of());
        }
        return Mono.fromCallable(() -> {
            List<UserTokenGrant> grants = grantMapper.selectList(
                    new LambdaQueryWrapper<UserTokenGrant>()
                            .eq(UserTokenGrant::getUserId, userId)
                            .orderByDesc(UserTokenGrant::getCreatedAt));
            if (grants == null || grants.isEmpty()) {
                return List.<UserTokenGrantSummary>of();
            }
            Map<UUID, PlatformAiChannel> channelMap = loadChannelMap(grants);
            Instant now = Instant.now();
            List<UserTokenGrantSummary> result = new ArrayList<>(grants.size());
            for (UserTokenGrant g : grants) {
                PlatformAiChannel ch = channelMap.get(g.getChannelId());
                String effectiveStatus = computeEffectiveStatus(g, now);
                long total = safeLong(g.getTotalTokens());
                long used = safeLong(g.getUsedTokens());
                long remaining = Math.max(0L, total - used);
                List<String> models = resolveGrantAllowedModels(g, ch);
                result.add(UserTokenGrantSummary.builder()
                        .id(g.getId())
                        .name(g.getName())
                        .provider(ch != null ? ch.getProvider() : "openai-compatible")
                        .defaultModel(models.isEmpty() ? (ch != null ? ch.getDefaultModel() : "") : models.get(0))
                        .allowedModels(models)
                        .totalTokens(total)
                        .usedTokens(used)
                        .remainingTokens(remaining)
                        .status(effectiveStatus)
                        .source(g.getSource())
                        .expiresAt(g.getExpiresAt())
                        .createdAt(g.getCreatedAt())
                        .build());
            }
            return result;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 批量查询多个 grantId 的脱敏展示元数据（供 AiConfigService 与 InboxService 组装前端展示进度条）。
     */
    public Map<UUID, GrantDisplayMeta> getGrantDisplayMetasSync(Collection<UUID> grantIds) {
        if (grantIds == null || grantIds.isEmpty()) {
            return Map.of();
        }
        Set<UUID> uniqueIds = new LinkedHashSet<>();
        for (UUID id : grantIds) {
            if (id != null) uniqueIds.add(id);
        }
        if (uniqueIds.isEmpty()) {
            return Map.of();
        }
        List<UserTokenGrant> grants = grantMapper.selectBatchIds(uniqueIds);
        if (grants == null || grants.isEmpty()) {
            return Map.of();
        }
        Map<UUID, PlatformAiChannel> channelMap = loadChannelMap(grants);
        Instant now = Instant.now();
        Map<UUID, GrantDisplayMeta> result = new HashMap<>();
        for (UserTokenGrant g : grants) {
            PlatformAiChannel ch = channelMap.get(g.getChannelId());
            long total = safeLong(g.getTotalTokens());
            long used = safeLong(g.getUsedTokens());
            long remaining = Math.max(0L, total - used);
            List<String> models = resolveGrantAllowedModels(g, ch);
            String defaultModel = models.isEmpty()
                    ? (ch != null ? ch.getDefaultModel() : "")
                    : models.get(0);
            result.put(g.getId(), new GrantDisplayMeta(
                    g.getId(),
                    g.getName(),
                    ch != null ? ch.getProvider() : "openai-compatible",
                    defaultModel,
                    models,
                    ch != null && ch.getMaxTokens() != null ? ch.getMaxTokens() : 8192,
                    total,
                    used,
                    remaining,
                    computeEffectiveStatus(g, now),
                    g.getExpiresAt()));
        }
        return result;
    }

    public GrantDisplayMeta getOwnedGrantDisplayMetaSync(UUID userId, UUID grantId) {
        if (userId == null || grantId == null) {
            throw new IllegalArgumentException("赠送额度参数无效");
        }
        UserTokenGrant grant = grantMapper.selectById(grantId);
        if (grant == null) {
            throw new NoSuchElementException("赠送额度账本不存在");
        }
        if (!userId.equals(grant.getUserId())) {
            throw new AccessDeniedException("无权访问他人的赠送额度");
        }
        PlatformAiChannel ch = channelMapper.selectById(grant.getChannelId());
        long total = safeLong(grant.getTotalTokens());
        long used = safeLong(grant.getUsedTokens());
        long remaining = Math.max(0L, total - used);
        List<String> models = resolveGrantAllowedModels(grant, ch);
        String defaultModel = models.isEmpty() ? (ch != null ? ch.getDefaultModel() : "") : models.get(0);
        return new GrantDisplayMeta(
                grant.getId(),
                grant.getName(),
                ch != null ? ch.getProvider() : "openai-compatible",
                defaultModel,
                models,
                ch != null && ch.getMaxTokens() != null ? ch.getMaxTokens() : 8192,
                total,
                used,
                remaining,
                computeEffectiveStatus(grant, Instant.now()),
                grant.getExpiresAt());
    }

    /**
     * 运行时解析并校验用户托管赠送额度的真实上游通道（仅返回瞬时内存对象，严禁落库或返回给前端）。
     * 校验顺序：归属 -> 状态 -> 有效期 -> 剩余额度 -> 通道启用状态 -> 解密通道 API Key。
     */
    public ResolvedManagedChannel resolveDecryptedChannelForGrantSync(UUID userId, UUID grantId, String preferredModel) {
        if (userId == null || grantId == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "托管赠送额度配置异常");
        }
        UserTokenGrant grant = grantMapper.selectById(grantId);
        if (grant == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "对应的官方赠送额度不存在，请切换或配置自有 AI 服务");
        }
        if (!userId.equals(grant.getUserId())) {
            throw new AccessDeniedException("无权使用他人的官方赠送额度");
        }
        if (STATUS_REVOKED.equalsIgnoreCase(grant.getStatus())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该官方赠送额度已被管理员停用，请切换其他配置");
        }
        Instant now = Instant.now();
        if (STATUS_EXPIRED.equalsIgnoreCase(grant.getStatus())
                || (grant.getExpiresAt() != null && now.isAfter(grant.getExpiresAt()))) {
            if (!STATUS_EXPIRED.equalsIgnoreCase(grant.getStatus())) {
                grantMapper.updateStatus(grantId, STATUS_EXPIRED);
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该官方赠送额度已过期，请切换其他模型或配置自有 API Key");
        }
        long total = safeLong(grant.getTotalTokens());
        long used = safeLong(grant.getUsedTokens());
        long remaining = Math.max(0L, total - used);
        if (STATUS_EXHAUSTED.equalsIgnoreCase(grant.getStatus()) || remaining <= 0L) {
            if (!STATUS_EXHAUSTED.equalsIgnoreCase(grant.getStatus())) {
                grantMapper.updateStatus(grantId, STATUS_EXHAUSTED);
            }
            throw new ResponseStatusException(
                    HttpStatus.PAYMENT_REQUIRED,
                    "官方赠送额度已用完（已用 " + formatCompactTokens(used) + " / 总计 "
                            + formatCompactTokens(total) + " Tokens），请切换其他模型或配置自有 API Key");
        }

        PlatformAiChannel channel = channelMapper.selectById(grant.getChannelId());
        if (channel == null || !Boolean.TRUE.equals(channel.getEnabled())) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台赞助通道暂未启用，请联系开发者或切换自有 AI 配置");
        }

        List<String> allowedModels = resolveGrantAllowedModels(grant, channel);
        String effectiveModel = channel.getDefaultModel();
        if (preferredModel != null && !preferredModel.isBlank() && allowedModels.contains(preferredModel.trim())) {
            effectiveModel = preferredModel.trim();
        } else if (!allowedModels.isEmpty() && !allowedModels.contains(effectiveModel)) {
            effectiveModel = allowedModels.get(0);
        }

        String decryptedKey = encryptionService.decrypt(channel.getEncryptedApiKey());
        if (decryptedKey == null || decryptedKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台赞助通道凭据不可用，请联系开发者");
        }

        return new ResolvedManagedChannel(
                grant.getId(),
                channel.getId(),
                channel.getName(),
                channel.getProvider(),
                channel.getBaseUrl(),
                decryptedKey,
                effectiveModel,
                allowedModels,
                channel.getMaxTokens() != null && channel.getMaxTokens() > 0 ? channel.getMaxTokens() : 8192,
                total,
                used,
                remaining);
    }

    /**
     * 单轮 LLM 发起前的实时额度复检（运行在 boundedElastic 线程）：
     * 校验账本存在、未停用、未过期且剩余额度大于 0；若过期或耗尽则懒更新状态并抛出对应 403/402，
     * 防止多轮 ReAct（最多 8 轮）在跨轮消耗殆尽或被管理员实时停用后继续透支。
     *
     * @return 实时剩余可用 Token 数（恒大于 0）
     */
    public long verifyGrantUsableBeforeRoundSync(UUID grantId) {
        if (grantId == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "托管赠送额度配置异常");
        }
        UserTokenGrant grant = grantMapper.selectById(grantId);
        if (grant == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "对应的官方赠送额度不存在，请切换或配置自有 AI 服务");
        }
        if (STATUS_REVOKED.equalsIgnoreCase(grant.getStatus())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该官方赠送额度已被管理员停用，请切换其他配置");
        }
        Instant now = Instant.now();
        if (STATUS_EXPIRED.equalsIgnoreCase(grant.getStatus())
                || (grant.getExpiresAt() != null && !now.isBefore(grant.getExpiresAt()))) {
            if (!STATUS_EXPIRED.equalsIgnoreCase(grant.getStatus())) {
                grantMapper.updateStatus(grantId, STATUS_EXPIRED);
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该官方赠送额度已过期，请切换其他模型或配置自有 API Key");
        }
        long total = safeLong(grant.getTotalTokens());
        long used = safeLong(grant.getUsedTokens());
        long remaining = Math.max(0L, total - used);
        if (STATUS_EXHAUSTED.equalsIgnoreCase(grant.getStatus()) || remaining <= 0L) {
            if (!STATUS_EXHAUSTED.equalsIgnoreCase(grant.getStatus())) {
                grantMapper.updateStatus(grantId, STATUS_EXHAUSTED);
            }
            throw new ResponseStatusException(
                    HttpStatus.PAYMENT_REQUIRED,
                    "官方赠送额度已用完（已用 " + formatCompactTokens(used) + " / 总计 "
                            + formatCompactTokens(total) + " Tokens），请切换其他模型或配置自有 API Key");
        }
        return remaining;
    }

    /**
     * 申请托管额度的并发在途槽（默认每份额度最多同时 2 个流式请求，防止多开脚本并发瞬间刷超）。
     * 基于 {@code ConcurrentHashMap.compute} 原子读写，消除释放移除与新申请间的并发竞态。
     */
    public boolean acquireInFlightSlot(UUID grantId) {
        if (grantId == null) {
            return true;
        }
        AtomicBoolean acquired = new AtomicBoolean(false);
        inFlightByGrant.compute(grantId, (key, current) -> {
            acquired.set(false);
            int count = current != null ? current : 0;
            if (count >= MAX_CONCURRENT_REQUESTS_PER_GRANT) {
                return current;
            }
            acquired.set(true);
            return count + 1;
        });
        return acquired.get();
    }

    /** 释放并发在途槽（必须成对在 doFinally 中调用；归 0 时返回 null 自动清理） */
    public void releaseInFlightSlot(UUID grantId) {
        if (grantId == null) {
            return;
        }
        inFlightByGrant.compute(grantId, (key, current) -> {
            if (current == null || current <= 1) {
                return null;
            }
            return current - 1;
        });
    }

    /** 供单测断言当前在途槽状态（包级可见） */
    int getInFlightCount(UUID grantId) {
        if (grantId == null) {
            return 0;
        }
        return inFlightByGrant.getOrDefault(grantId, 0);
    }

    boolean hasInFlightEntry(UUID grantId) {
        return grantId != null && inFlightByGrant.containsKey(grantId);
    }

    /**
     * 异步非阻塞结算并原子扣减托管赠送额度：
     * 上游未返回真实 usage 时，将 JTokkit {@link TokenCounterService} 估算全部卸载至 boundedElastic 线程执行，
     * 绝不阻塞 Netty EventLoop。
     */
    public void deductUsageOrEstimateAsync(
            UUID grantId,
            String modelName,
            LlmUsageCapture.UsageSnapshot actualUsage,
            String systemPrompt,
            List<AiProviderAdapter.ChatMessage> messages,
            String outputText,
            TokenCounterService tokenCounterService) {
        if (grantId == null) {
            return;
        }
        List<AiProviderAdapter.ChatMessage> messagesSnapshot =
                messages != null ? List.copyOf(messages) : List.of();
        Mono.fromRunnable(() -> {
                    int billable = computeBillableTokens(
                            modelName, actualUsage, systemPrompt, messagesSnapshot, outputText, tokenCounterService);
                    if (billable > 0) {
                        deductUsageSync(grantId, billable);
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        ignored -> {},
                        ex -> log.warn("异步估算或扣减托管 Token 额度失败: grantId={}, err={}",
                                grantId, SensitiveDataSanitizer.sanitize(ex.getMessage())));
    }

    static int computeBillableTokens(
            String modelName,
            LlmUsageCapture.UsageSnapshot actualUsage,
            String systemPrompt,
            List<AiProviderAdapter.ChatMessage> messages,
            String outputText,
            TokenCounterService tokenCounterService) {
        if (actualUsage != null) {
            int total = actualUsage.totalTokens() > 0
                    ? actualUsage.totalTokens()
                    : (actualUsage.promptTokens() + actualUsage.completionTokens());
            if (total > 0) {
                return total;
            }
        }
        if (tokenCounterService != null) {
            int promptEst = tokenCounterService.countMessagesTokens(systemPrompt, messages, modelName);
            int completionEst = tokenCounterService.countTokens(outputText, modelName);
            return Math.max(0, promptEst + completionEst);
        }
        long chars = (systemPrompt != null ? systemPrompt.length() : 0L)
                + (outputText != null ? outputText.length() : 0L);
        if (messages != null) {
            for (AiProviderAdapter.ChatMessage m : messages) {
                if (m != null && m.content() != null) {
                    chars += m.content().length();
                }
            }
        }
        return chars > 0 ? (int) Math.min(Integer.MAX_VALUE, (chars + 2L) / 3L) : 0;
    }

    /**
     * 异步非阻塞原子扣减托管赠送额度（在 boundedElastic 执行，异常只记警告绝不打断主链路）。
     */
    public void deductUsageAsync(UUID grantId, int totalTokens) {
        if (grantId == null || totalTokens <= 0) {
            return;
        }
        Mono.fromRunnable(() -> deductUsageSync(grantId, totalTokens))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        ignored -> {},
                        ex -> log.warn("扣减托管 Token 额度失败: grantId={}, tokens={}, err={}",
                                grantId, totalTokens, SensitiveDataSanitizer.sanitize(ex.getMessage())));
    }

    public int deductUsageSync(UUID grantId, long totalTokens) {
        if (grantId == null || totalTokens <= 0) {
            return 0;
        }
        int updated = grantMapper.deductTokensAtomically(grantId, totalTokens);
        if (updated == 0) {
            log.warn("托管 Token 额度原子扣减未命中记录（账本可能已不存在）: grantId={}, delta={}", grantId, totalTokens);
        } else {
            log.debug("托管 Token 额度已原子扣减: grantId={}, delta={}, updated={}", grantId, totalTokens, updated);
        }
        return updated;
    }

    // =========================================================================
    // 辅助工具
    // =========================================================================

    private String normalizeAndValidateBaseUrl(String rawBaseUrl) {
        String normalized = requireTrimmed(rawBaseUrl, "API 基础地址不能为空", 512);
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        // 规范化剥离末尾多余的 /chat/completions（兼容直接粘贴完整接口路径）
        while (normalized.toLowerCase(Locale.ROOT).endsWith("/chat/completions")) {
            normalized = normalized.substring(0, normalized.length() - "/chat/completions".length());
            while (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
        }
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("API 基础地址格式无效");
        }
        OutboundUrlValidator validator = this.outboundUrlValidator;
        if (validator != null) {
            validator.validate(normalized);
        }
        return normalized;
    }

    private PlatformAiChannel resolveChannelForIssuanceSync(UUID channelId) {
        PlatformAiChannel channel;
        if (channelId != null) {
            channel = channelMapper.selectById(channelId);
            if (channel == null) {
                throw new NoSuchElementException("指定的平台赞助通道不存在");
            }
            if (!Boolean.TRUE.equals(channel.getEnabled())) {
                throw new IllegalArgumentException("指定的平台赞助通道已停用，请先启用或更换通道");
            }
        } else {
            channel = channelMapper.findDefaultEnabledChannel();
            if (channel == null) {
                throw new IllegalArgumentException("请先在后台「赞助通道与额度账本」中创建并启用至少一个平台赞助通道");
            }
        }
        return channel;
    }

    private Map<UUID, PlatformAiChannel> loadChannelMap(List<UserTokenGrant> grants) {
        Set<UUID> channelIds = new LinkedHashSet<>();
        for (UserTokenGrant g : grants) {
            if (g.getChannelId() != null) {
                channelIds.add(g.getChannelId());
            }
        }
        if (channelIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<PlatformAiChannel> channels = channelMapper.selectBatchIds(channelIds);
        if (channels == null || channels.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<UUID, PlatformAiChannel> map = new HashMap<>();
        for (PlatformAiChannel ch : channels) {
            map.put(ch.getId(), ch);
        }
        return map;
    }

    private List<String> resolveChannelModels(PlatformAiChannel channel) {
        if (channel == null) {
            return List.of();
        }
        Set<String> dedup = new LinkedHashSet<>();
        if (channel.getDefaultModel() != null && !channel.getDefaultModel().isBlank()) {
            dedup.add(channel.getDefaultModel().trim());
        }
        if (channel.getModels() != null) {
            for (String m : channel.getModels()) {
                if (m != null && !m.isBlank()) {
                    dedup.add(m.trim());
                }
            }
        }
        return List.copyOf(dedup);
    }

    private List<String> resolveGrantAllowedModels(UserTokenGrant grant, PlatformAiChannel channel) {
        List<String> channelModels = resolveChannelModels(channel);
        if (grant.getAllowedModels() == null || grant.getAllowedModels().isEmpty()) {
            return channelModels;
        }
        if (channelModels.isEmpty()) {
            return grant.getAllowedModels().stream()
                    .filter(m -> m != null && !m.isBlank())
                    .map(String::trim)
                    .distinct()
                    .toList();
        }
        List<String> intersection = grant.getAllowedModels().stream()
                .filter(m -> m != null && !m.isBlank())
                .map(String::trim)
                .filter(channelModels::contains)
                .distinct()
                .toList();
        return intersection.isEmpty() ? channelModels : intersection;
    }

    private String computeEffectiveStatus(UserTokenGrant grant, Instant now) {
        String raw = grant.getStatus() != null ? grant.getStatus().toUpperCase(Locale.ROOT) : STATUS_ACTIVE;
        if (STATUS_REVOKED.equals(raw) || STATUS_EXPIRED.equals(raw) || STATUS_EXHAUSTED.equals(raw)) {
            return raw;
        }
        if (grant.getExpiresAt() != null && now.isAfter(grant.getExpiresAt())) {
            return STATUS_EXPIRED;
        }
        if (safeLong(grant.getUsedTokens()) >= safeLong(grant.getTotalTokens())) {
            return STATUS_EXHAUSTED;
        }
        return STATUS_ACTIVE;
    }

    private AdminPlatformChannelResponse toChannelResponse(PlatformAiChannel ch, long activeGrantCount) {
        String masked = "****";
        try {
            masked = encryptionService.mask(encryptionService.decrypt(ch.getEncryptedApiKey()));
        } catch (Exception ignored) {
            // 解密失败时保持脱敏兜底
        }
        return AdminPlatformChannelResponse.builder()
                .id(ch.getId())
                .name(ch.getName())
                .provider(ch.getProvider())
                .baseUrl(ch.getBaseUrl())
                .apiKeyMasked(masked)
                .defaultModel(ch.getDefaultModel())
                .models(resolveChannelModels(ch))
                .maxTokens(ch.getMaxTokens() != null ? ch.getMaxTokens() : 8192)
                .enabled(Boolean.TRUE.equals(ch.getEnabled()))
                .isDefault(Boolean.TRUE.equals(ch.getIsDefault()))
                .activeGrantCount(Math.max(0L, activeGrantCount))
                .createdAt(ch.getCreatedAt())
                .updatedAt(ch.getUpdatedAt())
                .build();
    }

    private AdminTokenGrantResponse toAdminGrantResponse(AdminTokenGrantRow row) {
        long total = Math.max(0L, row.getTotalTokens());
        long used = Math.max(0L, row.getUsedTokens());
        long remaining = Math.max(0L, total - used);
        String status = row.getStatus();
        if (STATUS_ACTIVE.equalsIgnoreCase(status)) {
            if (row.getExpiresAt() != null && Instant.now().isAfter(row.getExpiresAt())) {
                status = STATUS_EXPIRED;
            } else if (used >= total) {
                status = STATUS_EXHAUSTED;
            }
        }
        return AdminTokenGrantResponse.builder()
                .id(row.getId())
                .userId(row.getUserId())
                .userEmail(row.getUserEmail())
                .userDisplayName(row.getUserDisplayName())
                .channelId(row.getChannelId())
                .channelName(row.getChannelName())
                .channelProvider(row.getChannelProvider())
                .channelDefaultModel(row.getChannelDefaultModel())
                .name(row.getName())
                .totalTokens(total)
                .usedTokens(used)
                .remainingTokens(remaining)
                .status(status)
                .source(row.getSource())
                .sourceRefId(row.getSourceRefId())
                .expiresAt(row.getExpiresAt())
                .note(row.getNote())
                .createdAt(row.getCreatedAt())
                .updatedAt(row.getUpdatedAt())
                .build();
    }

    private AdminTokenGrantResponse toAdminGrantResponse(UserTokenGrant g, User user, PlatformAiChannel ch) {
        long total = safeLong(g.getTotalTokens());
        long used = safeLong(g.getUsedTokens());
        long remaining = Math.max(0L, total - used);
        return AdminTokenGrantResponse.builder()
                .id(g.getId())
                .userId(g.getUserId())
                .userEmail(user != null ? user.getEmail() : null)
                .userDisplayName(user != null ? user.getDisplayName() : null)
                .channelId(g.getChannelId())
                .channelName(ch != null ? ch.getName() : null)
                .channelProvider(ch != null ? ch.getProvider() : null)
                .channelDefaultModel(ch != null ? ch.getDefaultModel() : null)
                .name(g.getName())
                .totalTokens(total)
                .usedTokens(used)
                .remainingTokens(remaining)
                .status(computeEffectiveStatus(g, Instant.now()))
                .source(g.getSource())
                .sourceRefId(g.getSourceRefId())
                .expiresAt(g.getExpiresAt())
                .note(g.getNote())
                .createdAt(g.getCreatedAt())
                .updatedAt(g.getUpdatedAt())
                .build();
    }

    private static List<String> normalizeModels(String rawDefault, List<String> rawModels) {
        Set<String> dedup = new LinkedHashSet<>();
        if (rawDefault != null && !rawDefault.isBlank()) {
            dedup.add(rawDefault.trim());
        }
        if (rawModels != null) {
            for (String m : rawModels) {
                if (m != null && !m.isBlank()) {
                    dedup.add(m.trim());
                    if (dedup.size() >= MAX_MODELS_PER_CHANNEL) {
                        break;
                    }
                }
            }
        }
        if (dedup.isEmpty()) {
            throw new IllegalArgumentException("至少需要配置一个可用模型 ID");
        }
        return List.copyOf(dedup);
    }

    private static String normalizeProvider(String raw) {
        if (raw == null || raw.isBlank()) {
            return "openai-compatible";
        }
        return truncate(raw.trim().toLowerCase(Locale.ROOT), 64);
    }

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ALL";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return ALLOWED_STATUS_FILTERS.contains(upper) ? upper : "ALL";
    }

    private static String buildIlikePattern(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String escaped = keyword.trim()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static String requireTrimmed(String raw, String message, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        String trimmed = raw.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static String truncate(String raw, int maxLen) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static long safeLong(Long val) {
        return val != null && val > 0 ? val : 0L;
    }

    public static String formatCompactTokens(long tokens) {
        if (tokens >= 100_000_000L) {
            return (tokens % 100_000_000L == 0 ? (tokens / 100_000_000L) : String.format(Locale.ROOT, "%.1f", tokens / 100_000_000.0)) + "亿";
        }
        if (tokens >= 1_000_000L) {
            return (tokens % 1_000_000L == 0 ? (tokens / 1_000_000L) : String.format(Locale.ROOT, "%.1f", tokens / 1_000_000.0)) + "M";
        }
        if (tokens >= 1_000L) {
            return (tokens % 1_000L == 0 ? (tokens / 1_000L) : String.format(Locale.ROOT, "%.1f", tokens / 1_000.0)) + "K";
        }
        return String.valueOf(Math.max(0L, tokens));
    }
}
