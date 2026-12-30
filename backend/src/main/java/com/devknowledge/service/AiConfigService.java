package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.AiConfigRequest;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.ProviderInfo;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.OpenAiCompatibleAdapter;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import com.devknowledge.service.redis.ReactiveCacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 配置服务
 * 负责用户 AI 服务商配置的增删改查、密钥统一解密与连通性测试（与 jwt.secret 彻底解耦）。
 * 活跃配置密文实体按 userId / configId 缓存于 ReactiveCacheClient（严禁缓存明文 API Key），增删改切时主动失效。
 */
@Service
public class AiConfigService {

    private static final Logger log = LoggerFactory.getLogger(AiConfigService.class);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CONFIG_CACHE_TTL = Duration.ofMinutes(3);
    private static final Duration CONFIG_NULL_TTL = Duration.ofSeconds(30);
    private static final Duration SYNC_CACHE_TIMEOUT = Duration.ofSeconds(3);
    private static final String ACTIVE_CONFIG_CACHE_PREFIX = "ai:config:active:";
    private static final String CONFIG_BY_ID_CACHE_PREFIX = "ai:config:id:";
    private static final int MAX_MODELS_PER_CONFIG = 50;

    public static final String SOURCE_TYPE_USER = "USER";
    public static final String SOURCE_TYPE_MANAGED_GRANT = "MANAGED_GRANT";
    private static final String MANAGED_KEY_PLACEHOLDER = "MANAGED";
    private static final String MANAGED_BASE_URL_MASK = "平台安全托管";
    private static final String MANAGED_API_KEY_MASK = "平台托管额度 · 无需填写";

    private final UserAiConfigMapper aiConfigMapper;
    private final AiProviderFactory aiProviderFactory;
    private final EncryptionService encryptionService;
    private final ReactiveCacheClient reactiveCacheClient;
    private volatile PlatformTokenGrantService platformTokenGrantService;

    /** 保留 3 参构造兼容既有单元测试 */
    public AiConfigService(UserAiConfigMapper aiConfigMapper,
                           AiProviderFactory aiProviderFactory,
                           EncryptionService encryptionService) {
        this(aiConfigMapper, aiProviderFactory, encryptionService, null);
    }

    @Autowired
    public AiConfigService(UserAiConfigMapper aiConfigMapper,
                           AiProviderFactory aiProviderFactory,
                           EncryptionService encryptionService,
                           @Autowired(required = false) ReactiveCacheClient reactiveCacheClient) {
        this.aiConfigMapper = aiConfigMapper;
        this.aiProviderFactory = aiProviderFactory;
        this.encryptionService = encryptionService;
        this.reactiveCacheClient = reactiveCacheClient;
    }

    @Autowired(required = false)
    public void setPlatformTokenGrantService(PlatformTokenGrantService platformTokenGrantService) {
        this.platformTokenGrantService = platformTokenGrantService;
    }

    static boolean isManagedGrant(UserAiConfig config) {
        return config != null && (SOURCE_TYPE_MANAGED_GRANT.equalsIgnoreCase(config.getSourceType())
                || config.getGrantId() != null);
    }

    /**
     * 会话配置元数据查找包装（不含明文 apiKey，用于零 AES 解密场景并区分真实无配置与未打桩 Mock）。
     */
    public record ConfigMetadataLookup(UserAiConfig config) {}

    // ==================== 支持的 AI 服务商列表（静态数据） ====================

    /**
     * 获取所有支持的 AI 服务商信息
     */
    public List<ProviderInfo> getProviders() {
        return List.of(
                new ProviderInfo("openai", "https://api.openai.com/v1",
                        List.of("gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "gpt-3.5-turbo")),
                new ProviderInfo("anthropic", "https://api.anthropic.com",
                        List.of("claude-sonnet-4-20250514", "claude-haiku-4-5-20251001", "claude-opus-4-7")),
                new ProviderInfo("deepseek", "https://api.deepseek.com/v1",
                        List.of("deepseek-chat", "deepseek-coder")),
                new ProviderInfo("xiaomi", "https://api.xiaomi.com/v1",
                        List.of("MiLM-6B", "MiLM-13B")),
                new ProviderInfo("custom", "", List.of())
        );
    }

    // ==================== 获取用户 AI 配置 ====================

    /**
     * 获取当前激活的 AI 配置（同步内部方法，返回数据库原始密文实体，调用方需在 boundedElastic 中执行）。
     * 优先命中 ReactiveCacheClient 密文缓存（绝不存储明文 Key）。
     */
    public UserAiConfig getActiveConfigEntity(UUID userId) {
        if (userId == null) {
            return null;
        }
        if (reactiveCacheClient == null || Schedulers.isInNonBlockingThread()) {
            return loadActiveConfigEntityFromDb(userId);
        }
        try {
            return getActiveConfigEntityReactive(userId).block(SYNC_CACHE_TIMEOUT);
        } catch (Exception e) {
            log.debug("读取激活 AI 配置缓存降级直查库: userId={}, err={}", userId, e.getMessage());
            return loadActiveConfigEntityFromDb(userId);
        }
    }

    private UserAiConfig loadActiveConfigEntityFromDb(UUID userId) {
        return aiConfigMapper.selectOne(
                new LambdaQueryWrapper<UserAiConfig>()
                        .eq(UserAiConfig::getUserId, userId)
                        .eq(UserAiConfig::getIsActive, true));
    }

    private Mono<UserAiConfig> getActiveConfigEntityReactive(UUID userId) {
        if (userId == null) {
            return Mono.empty();
        }
        if (reactiveCacheClient == null) {
            return Mono.fromCallable(() -> loadActiveConfigEntityFromDb(userId))
                    .subscribeOn(Schedulers.boundedElastic());
        }
        // 仅缓存数据库原始密文实体，绝不写入明文 API Key
        return reactiveCacheClient.getOrLoad(
                ACTIVE_CONFIG_CACHE_PREFIX + userId,
                UserAiConfig.class,
                CONFIG_CACHE_TTL,
                CONFIG_NULL_TTL,
                () -> Mono.fromCallable(() -> loadActiveConfigEntityFromDb(userId))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    private UserAiConfig getConfigEntityByIdSync(UUID configId) {
        if (configId == null) {
            return null;
        }
        if (reactiveCacheClient == null || Schedulers.isInNonBlockingThread()) {
            return aiConfigMapper.selectById(configId);
        }
        try {
            return getConfigEntityByIdReactive(configId).block(SYNC_CACHE_TIMEOUT);
        } catch (Exception e) {
            log.debug("按 ID 读取 AI 配置缓存降级直查库: configId={}, err={}", configId, e.getMessage());
            return aiConfigMapper.selectById(configId);
        }
    }

    private Mono<UserAiConfig> getConfigEntityByIdReactive(UUID configId) {
        if (configId == null) {
            return Mono.empty();
        }
        if (reactiveCacheClient == null) {
            return Mono.fromCallable(() -> aiConfigMapper.selectById(configId))
                    .subscribeOn(Schedulers.boundedElastic());
        }
        // 仅缓存数据库原始密文实体，绝不写入明文 API Key
        return reactiveCacheClient.getOrLoad(
                CONFIG_BY_ID_CACHE_PREFIX + configId,
                UserAiConfig.class,
                CONFIG_CACHE_TTL,
                CONFIG_NULL_TTL,
                () -> Mono.fromCallable(() -> aiConfigMapper.selectById(configId))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * 响应式获取当前激活并已解密 apiKey 的 AI 配置副本（查库与解密均不阻塞 EventLoop，明文仅在请求态瞬时生成）。
     * 若用户不存在激活配置则返回 Mono.empty()。
     */
    public Mono<UserAiConfig> getActiveDecryptedConfig(UUID userId) {
        if (userId == null) {
            return Mono.empty();
        }
        return getActiveConfigEntityReactive(userId)
                .flatMap(this::copyWithDecryptedKeyReactive);
    }

    /**
     * 同步获取会话生效的 AI 配置元数据（仅保留 model / maxTokens 等字段，apiKey 置为 null，零 AES 解密开销；
     * 调用方须在 boundedElastic 线程执行）。
     */
    public ConfigMetadataLookup getConfigMetadataForSessionSync(UUID userId,
                                                                UUID sessionAiConfigId,
                                                                String sessionAiModel) {
        if (userId == null) {
            return new ConfigMetadataLookup(null);
        }
        if (sessionAiConfigId != null) {
            UserAiConfig entity = getConfigEntityByIdSync(sessionAiConfigId);
            if (entity != null && userId.equals(entity.getUserId())) {
                UserAiConfig meta = copyMetadataOnly(entity);
                if (sessionAiModel != null && !sessionAiModel.isBlank()) {
                    String trimmed = sessionAiModel.trim();
                    if (resolveEffectiveModels(meta).contains(trimmed)) {
                        meta.setModel(trimmed);
                    }
                }
                return new ConfigMetadataLookup(meta);
            }
        }
        UserAiConfig fallback = getActiveConfigEntity(userId);
        return new ConfigMetadataLookup(fallback != null ? copyMetadataOnly(fallback) : null);
    }

    /**
     * 校验用户指定的会话 AI 配置归属与模型 ID 合法性（同步方法，调用方须在 boundedElastic 线程执行）。
     * 越权访问他人配置时抛出 AccessDeniedException（403），配置不存在或模型不在列表内抛出 IllegalArgumentException（400）。
     *
     * @return 归一化后的模型 ID（若未显式指定则返回 null，表示跟随该配置的默认主模型）
     */
    public String validateOwnedConfigAndModelSync(UUID userId, UUID configId, String requestedModel) {
        String trimmedModel = requestedModel != null && !requestedModel.isBlank()
                ? requestedModel.trim()
                : null;
        if (configId == null) {
            if (trimmedModel != null) {
                throw new IllegalArgumentException("指定会话模型时必须同时指定 AI 配置");
            }
            return null;
        }
        UserAiConfig target = aiConfigMapper.selectById(configId);
        if (target == null) {
            throw new IllegalArgumentException("指定的 AI 配置不存在");
        }
        if (userId == null || !userId.equals(target.getUserId())) {
            throw new AccessDeniedException("无权使用他人 AI 配置");
        }
        if (trimmedModel == null) {
            return null;
        }
        List<String> availableModels = resolveLiveModelsSync(target);
        if (!availableModels.contains(trimmedModel)) {
            throw new IllegalArgumentException("模型 ID 不在该 AI 配置的模型列表中: " + trimmedModel);
        }
        return trimmedModel;
    }

    /**
     * 响应式解析多轮对话会话最终生效并已解密 apiKey 的 AI 配置副本（绝不影响全局默认配置与其他会话）。
     * 优先使用会话绑定的 {@code sessionAiConfigId} 与 {@code sessionAiModel}；若未绑定或原配置已被删除，
     * 自动回退至当前用户在设置页激活的全局默认配置。
     */
    public Mono<UserAiConfig> getDecryptedConfigForSession(UUID userId,
                                                           UUID sessionAiConfigId,
                                                           String sessionAiModel) {
        if (userId == null) {
            return Mono.empty();
        }
        if (sessionAiConfigId == null) {
            return getActiveDecryptedConfig(userId);
        }
        return getConfigEntityByIdReactive(sessionAiConfigId)
                .filter(entity -> userId.equals(entity.getUserId()))
                .flatMap(entity -> copyWithDecryptedKeyReactive(entity).map(copy -> {
                    if (sessionAiModel != null && !sessionAiModel.isBlank()) {
                        String trimmed = sessionAiModel.trim();
                        List<String> available = isManagedGrant(entity)
                                ? resolveEffectiveModels(copy)
                                : resolveEffectiveModels(entity);
                        if (available.contains(trimmed)) {
                            copy.setModel(trimmed);
                        }
                    }
                    return copy;
                }))
                .switchIfEmpty(Mono.defer(() -> getActiveDecryptedConfig(userId)));
    }

    /**
     * 获取当前激活的 AI 配置（脱敏返回）
     */
    public Mono<AiConfigResponse> getActiveConfig(UUID userId) {
        return getActiveConfigEntityReactive(userId)
                .flatMap(entity -> isManagedGrant(entity)
                        ? Mono.fromCallable(() -> toResponseWithGrantLookup(entity))
                                .subscribeOn(Schedulers.boundedElastic())
                        : Mono.just(toResponse(entity, null)));
    }

    /**
     * 获取用户所有 AI 配置列表（脱敏返回，托管赠送额度实时拼接剩余 Token 与状态）
     */
    public Mono<List<AiConfigResponse>> getAllConfigs(UUID userId) {
        return Mono.fromCallable(() -> {
            List<UserAiConfig> configs = aiConfigMapper.selectList(
                    new LambdaQueryWrapper<UserAiConfig>()
                            .eq(UserAiConfig::getUserId, userId)
                            .orderByDesc(UserAiConfig::getUpdatedAt));
            if (configs == null || configs.isEmpty()) {
                return List.<AiConfigResponse>of();
            }
            Map<UUID, PlatformTokenGrantService.GrantDisplayMeta> metaMap = loadGrantMetaMapSync(configs);
            return configs.stream()
                    .map(cfg -> toResponse(cfg, cfg.getGrantId() != null ? metaMap.get(cfg.getGrantId()) : null))
                    .toList();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 将用户已获赠的平台托管额度幂等挂载为用户侧 AI 配置项（绝不写入平台真实 API Key，仅存 MANAGED 占位符与 grant_id）。
     * 若并发双击触发 (user_id, grant_id) 唯一约束冲突，优雅回查已挂载记录幂等返回。
     */
    public Mono<AiConfigResponse> mountManagedGrantConfig(UUID userId, UUID grantId, boolean activate, String customName) {
        return Mono.fromCallable(() -> {
            PlatformTokenGrantService grantService = this.platformTokenGrantService;
            if (grantService == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台托管额度服务暂不可用");
            }
            PlatformTokenGrantService.GrantDisplayMeta meta = grantService.getOwnedGrantDisplayMetaSync(userId, grantId);
            Instant now = Instant.now();
            List<UUID> evictIds = new ArrayList<>();

            UserAiConfig existing = aiConfigMapper.selectOne(
                    new LambdaQueryWrapper<UserAiConfig>()
                            .eq(UserAiConfig::getUserId, userId)
                            .eq(UserAiConfig::getGrantId, grantId)
                            .last("LIMIT 1"));

            UserAiConfig currentActive = loadActiveConfigEntityFromDb(userId);
            boolean shouldActivate = activate || currentActive == null;
            List<String> allowedModels = meta.allowedModels() != null && !meta.allowedModels().isEmpty()
                    ? meta.allowedModels()
                    : (meta.defaultModel() != null && !meta.defaultModel().isBlank() ? List.of(meta.defaultModel()) : List.of("gpt-4o-mini"));
            String effectiveDefaultModel = allowedModels.get(0);
            String resolvedName = (customName != null && !customName.isBlank())
                    ? customName.trim()
                    : (meta.name() != null && !meta.name().isBlank() ? meta.name() : "官方赠送额度");

            UserAiConfig saved;
            if (existing != null) {
                if (shouldActivate) {
                    evictIds.addAll(deactivateAll(userId));
                }
                if (customName != null && !customName.isBlank()) {
                    existing.setName(resolvedName);
                }
                existing.setSourceType(SOURCE_TYPE_MANAGED_GRANT);
                existing.setGrantId(grantId);
                existing.setProvider(meta.provider());
                existing.setApiKey(MANAGED_KEY_PLACEHOLDER);
                existing.setBaseUrl("");
                String keptModel = (existing.getModel() != null && allowedModels.contains(existing.getModel()))
                        ? existing.getModel()
                        : effectiveDefaultModel;
                existing.setModel(keptModel);
                existing.setModels(allowedModels);
                existing.setMaxTokens(meta.maxTokens() > 0 ? meta.maxTokens() : 8192);
                if (shouldActivate) {
                    existing.setIsActive(true);
                }
                existing.setUpdatedAt(now);
                aiConfigMapper.updateById(existing);
                saved = existing;
            } else {
                if (shouldActivate) {
                    evictIds.addAll(deactivateAll(userId));
                }
                UserAiConfig created = new UserAiConfig();
                created.setId(UUID.randomUUID());
                created.setUserId(userId);
                created.setName(resolvedName);
                created.setProvider(meta.provider());
                created.setApiKey(MANAGED_KEY_PLACEHOLDER);
                created.setBaseUrl("");
                created.setModel(effectiveDefaultModel);
                created.setModels(allowedModels);
                created.setMaxTokens(meta.maxTokens() > 0 ? meta.maxTokens() : 8192);
                created.setIsActive(shouldActivate);
                created.setSourceType(SOURCE_TYPE_MANAGED_GRANT);
                created.setGrantId(grantId);
                created.setCreatedAt(now);
                created.setUpdatedAt(now);
                try {
                    aiConfigMapper.insert(created);
                    saved = created;
                } catch (DuplicateKeyException dupEx) {
                    log.info("并发挂载托管额度命中唯一约束，回查已挂载记录幂等返回: userId={}, grantId={}", userId, grantId);
                    UserAiConfig concurrentExisting = aiConfigMapper.selectOne(
                            new LambdaQueryWrapper<UserAiConfig>()
                                    .eq(UserAiConfig::getUserId, userId)
                                    .eq(UserAiConfig::getGrantId, grantId)
                                    .last("LIMIT 1"));
                    if (concurrentExisting == null) {
                        throw dupEx;
                    }
                    if (shouldActivate && !Boolean.TRUE.equals(concurrentExisting.getIsActive())) {
                        evictIds.addAll(deactivateAll(userId));
                        Instant reactivatedAt = Instant.now();
                        UserAiConfig patch = new UserAiConfig();
                        patch.setId(concurrentExisting.getId());
                        patch.setIsActive(true);
                        patch.setUpdatedAt(reactivatedAt);
                        aiConfigMapper.updateById(patch);
                        concurrentExisting.setIsActive(true);
                        concurrentExisting.setUpdatedAt(reactivatedAt);
                    }
                    saved = concurrentExisting;
                }
            }
            evictIds.add(saved.getId());
            return new ConfigMutationResult(toResponse(saved, meta), evictIds);
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(result -> evictConfigCaches(userId, result.evictConfigIds()).thenReturn(result.response()));
    }

    // ==================== 更新用户 AI 配置 ====================

    /**
     * 创建或更新用户的 AI 配置
     */
    public Mono<AiConfigResponse> updateConfig(UUID userId, AiConfigRequest req) {
        return Mono.fromCallable(() -> {
            Instant now = Instant.now();
            UserAiConfig target = null;
            List<UUID> evictIds = new ArrayList<>();

            if (req.getConfigId() != null) {
                target = aiConfigMapper.selectById(req.getConfigId());
                if (target != null && !target.getUserId().equals(userId)) {
                    throw new AccessDeniedException("无权修改此配置");
                }
            }

            if (target != null && isManagedGrant(target)) {
                // 平台托管赠送配置禁止篡改 API Key / Base URL / Provider / 模型白名单，仅允许修改别名、选择白名单内模型与限幅 maxTokens
                PlatformTokenGrantService.GrantDisplayMeta meta = loadSingleGrantMetaSync(target.getGrantId());
                List<String> allowedModels = (meta != null && meta.allowedModels() != null && !meta.allowedModels().isEmpty())
                        ? meta.allowedModels()
                        : resolveEffectiveModels(target);
                String requestedModel = req.getModel() != null ? req.getModel().trim() : "";
                String effectiveModel = target.getModel();
                if (!requestedModel.isEmpty()) {
                    if (!allowedModels.contains(requestedModel)) {
                        throw new IllegalArgumentException("平台托管额度仅支持使用授权模型列表内的模型: " + requestedModel);
                    }
                    effectiveModel = requestedModel;
                } else if (!allowedModels.isEmpty() && !allowedModels.contains(effectiveModel)) {
                    effectiveModel = allowedModels.get(0);
                }
                int maxAllowedTokens = (meta != null && meta.maxTokens() > 0) ? meta.maxTokens() : 8192;
                int effectiveMaxTokens = (req.getMaxTokens() != null && req.getMaxTokens() > 0)
                        ? Math.min(req.getMaxTokens(), maxAllowedTokens)
                        : (target.getMaxTokens() != null ? Math.min(target.getMaxTokens(), maxAllowedTokens) : maxAllowedTokens);

                if (req.getName() != null && !req.getName().isBlank()) {
                    target.setName(req.getName().trim());
                }
                target.setApiKey(MANAGED_KEY_PLACEHOLDER);
                target.setBaseUrl("");
                target.setSourceType(SOURCE_TYPE_MANAGED_GRANT);
                target.setModel(effectiveModel);
                target.setModels(allowedModels);
                target.setMaxTokens(effectiveMaxTokens);
                target.setUpdatedAt(now);
                aiConfigMapper.updateById(target);
                evictIds.add(target.getId());
                return new ConfigMutationResult(toResponse(target, meta), evictIds);
            }

            if (req.getBaseUrl() == null || req.getBaseUrl().isBlank()) {
                throw new IllegalArgumentException("API 基础地址不能为空");
            }
            String trimmedBaseUrl = req.getBaseUrl().trim();
            NormalizedModels normalizedModels = normalizeModels(req.getModel(), req.getModels());

            if (target != null) {
                String provider = req.getProvider() != null ? req.getProvider() : "openai-compatible";
                target.setName(req.getName() != null && !req.getName().isBlank()
                        ? req.getName() : provider);
                target.setProvider(provider);
                target.setBaseUrl(trimmedBaseUrl);
                target.setModel(normalizedModels.activeModel());
                target.setModels(normalizedModels.models());
                target.setMaxTokens(req.getMaxTokens() != null ? req.getMaxTokens() : 4096);
                target.setUpdatedAt(now);

                if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
                    target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                }

                aiConfigMapper.updateById(target);
            } else {
                if (req.getApiKey() == null || req.getApiKey().isBlank()) {
                    throw new IllegalArgumentException("新建配置必须提供 API Key");
                }

                evictIds.addAll(deactivateAll(userId));

                String provider = req.getProvider() != null ? req.getProvider() : "openai-compatible";
                target = new UserAiConfig();
                target.setId(UUID.randomUUID());
                target.setUserId(userId);
                target.setName(req.getName() != null && !req.getName().isBlank()
                        ? req.getName() : provider);
                target.setProvider(provider);
                target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                target.setBaseUrl(trimmedBaseUrl);
                target.setModel(normalizedModels.activeModel());
                target.setModels(normalizedModels.models());
                target.setMaxTokens(req.getMaxTokens() != null ? req.getMaxTokens() : 4096);
                target.setIsActive(true);
                target.setSourceType(SOURCE_TYPE_USER);
                target.setGrantId(null);
                target.setCreatedAt(now);
                target.setUpdatedAt(now);

                aiConfigMapper.insert(target);
            }

            evictIds.add(target.getId());
            return new ConfigMutationResult(toResponse(target, null), evictIds);
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(result -> evictConfigCaches(userId, result.evictConfigIds()).thenReturn(result.response()));
    }

    // ==================== 切换 / 删除 ====================

    /**
     * 切换激活配置（保持该配置当前选中的模型）
     */
    public Mono<Void> switchConfig(UUID userId, UUID configId) {
        return switchConfig(userId, configId, null);
    }

    /**
     * 切换激活配置，并可选同步切换到该配置下绑定的指定模型 ID。
     */
    public Mono<Void> switchConfig(UUID userId, UUID configId, String targetModel) {
        return Mono.fromCallable(() -> {
            UserAiConfig config = aiConfigMapper.selectById(configId);
            if (config == null) {
                throw new NoSuchElementException("配置不存在");
            }
            if (!config.getUserId().equals(userId)) {
                throw new AccessDeniedException("无权操作此配置");
            }
            List<String> availableModels = resolveLiveModelsSync(config);
            String requestedModel = targetModel != null ? targetModel.trim() : null;
            if (requestedModel != null && !requestedModel.isBlank()) {
                if (!availableModels.contains(requestedModel)) {
                    throw new IllegalArgumentException("该配置下未找到模型 ID: " + requestedModel);
                }
                config.setModel(requestedModel);
                config.setModels(availableModels);
                config.setUpdatedAt(Instant.now());
            }

            List<UUID> evictIds = new ArrayList<>(deactivateAll(userId));
            UserAiConfig activate = new UserAiConfig();
            activate.setId(configId);
            activate.setIsActive(true);
            if (requestedModel != null && !requestedModel.isBlank()) {
                activate.setModel(requestedModel);
                activate.setModels(availableModels);
                activate.setUpdatedAt(config.getUpdatedAt());
            }
            aiConfigMapper.updateById(activate);
            evictIds.add(configId);
            return evictIds;
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(evictIds -> evictConfigCaches(userId, evictIds));
    }

    /**
     * 删除配置：自有配置或生效中的托管配置至少保留一个；已失效（非 ACTIVE）的唯一托管配置允许删除。
     * 删除当前激活配置时自动挑选下一个激活配置（优先自有配置按 updated_at DESC，排除已知失效托管配置）并同步驱逐缓存。
     */
    public Mono<Void> deleteConfig(UUID userId, UUID configId) {
        return Mono.fromCallable(() -> {
            UserAiConfig config = aiConfigMapper.selectById(configId);
            if (config == null) {
                throw new NoSuchElementException("配置不存在");
            }
            if (!config.getUserId().equals(userId)) {
                throw new AccessDeniedException("无权删除此配置");
            }

            long count = aiConfigMapper.selectCount(
                    new LambdaQueryWrapper<UserAiConfig>().eq(UserAiConfig::getUserId, userId));
            if (count <= 1 && !isInvalidManagedGrantSync(config)) {
                throw new IllegalArgumentException("至少保留一个 AI 配置");
            }

            List<UUID> evictIds = new ArrayList<>();
            evictIds.add(configId);

            boolean wasActive = Boolean.TRUE.equals(config.getIsActive());
            aiConfigMapper.deleteById(configId);

            if (wasActive) {
                UserAiConfig next = selectNextActiveCandidateSync(userId, configId);
                if (next != null) {
                    evictIds.addAll(activateConfig(userId, next.getId()));
                    evictIds.add(next.getId());
                }
            }
            return evictIds;
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(evictIds -> evictConfigCaches(userId, evictIds));
    }

    private boolean isInvalidManagedGrantSync(UserAiConfig config) {
        if (!isManagedGrant(config)) {
            return false;
        }
        if (config.getGrantId() == null) {
            return true;
        }
        PlatformTokenGrantService grantService = this.platformTokenGrantService;
        if (grantService == null) {
            return false;
        }
        PlatformTokenGrantService.GrantDisplayMeta meta = loadSingleGrantMetaSync(config.getGrantId());
        if (meta == null) {
            return true;
        }
        return !PlatformTokenGrantService.STATUS_ACTIVE.equalsIgnoreCase(meta.status());
    }

    private UserAiConfig selectNextActiveCandidateSync(UUID userId, UUID deletedConfigId) {
        List<UserAiConfig> remaining = aiConfigMapper.selectList(
                new LambdaQueryWrapper<UserAiConfig>()
                        .eq(UserAiConfig::getUserId, userId)
                        .orderByDesc(UserAiConfig::getUpdatedAt));
        if (remaining == null || remaining.isEmpty()) {
            return null;
        }
        List<UserAiConfig> candidates = remaining.stream()
                .filter(c -> c != null && c.getId() != null && !c.getId().equals(deletedConfigId))
                .toList();
        if (candidates.isEmpty()) {
            return null;
        }
        // 优先自有配置（已按 updated_at DESC 排序）
        for (UserAiConfig candidate : candidates) {
            if (!isManagedGrant(candidate)) {
                return candidate;
            }
        }
        // 其次挑选生效中的托管配置，排除已知失效（EXHAUSTED / EXPIRED / REVOKED）托管配置
        Map<UUID, PlatformTokenGrantService.GrantDisplayMeta> metaMap = loadGrantMetaMapSync(candidates);
        for (UserAiConfig candidate : candidates) {
            if (candidate.getGrantId() == null) {
                continue;
            }
            PlatformTokenGrantService.GrantDisplayMeta meta = metaMap.get(candidate.getGrantId());
            if (meta != null) {
                if (PlatformTokenGrantService.STATUS_ACTIVE.equalsIgnoreCase(meta.status())) {
                    return candidate;
                }
            } else if (this.platformTokenGrantService == null) {
                return candidate;
            }
        }
        return null;
    }

    private Mono<Void> evictConfigCaches(UUID userId, Collection<UUID> configIds) {
        if (reactiveCacheClient == null) {
            return Mono.empty();
        }
        List<Mono<Void>> ops = new ArrayList<>();
        if (userId != null) {
            ops.add(reactiveCacheClient.evict(ACTIVE_CONFIG_CACHE_PREFIX + userId));
        }
        if (configIds != null && !configIds.isEmpty()) {
            Set<UUID> uniqueIds = new LinkedHashSet<>();
            for (UUID id : configIds) {
                if (id != null) {
                    uniqueIds.add(id);
                }
            }
            for (UUID id : uniqueIds) {
                ops.add(reactiveCacheClient.evict(CONFIG_BY_ID_CACHE_PREFIX + id));
            }
        }
        return ops.isEmpty() ? Mono.empty() : Mono.when(ops);
    }

    private List<UUID> deactivateAll(UUID userId) {
        List<UserAiConfig> activeConfigs = aiConfigMapper.selectList(
                new LambdaQueryWrapper<UserAiConfig>()
                        .eq(UserAiConfig::getUserId, userId)
                        .eq(UserAiConfig::getIsActive, true));
        List<UUID> deactivatedIds = new ArrayList<>();
        if (activeConfigs != null) {
            for (UserAiConfig active : activeConfigs) {
                if (active != null && active.getId() != null) {
                    deactivatedIds.add(active.getId());
                }
            }
        }
        UserAiConfig deactivate = new UserAiConfig();
        deactivate.setIsActive(false);
        aiConfigMapper.update(deactivate,
                new LambdaQueryWrapper<UserAiConfig>()
                        .eq(UserAiConfig::getUserId, userId)
                        .eq(UserAiConfig::getIsActive, true));
        return deactivatedIds;
    }

    private List<UUID> activateConfig(UUID userId, UUID configId) {
        List<UUID> deactivatedIds = deactivateAll(userId);
        UserAiConfig activate = new UserAiConfig();
        activate.setId(configId);
        activate.setIsActive(true);
        aiConfigMapper.updateById(activate);
        return deactivatedIds;
    }

    private record ConfigMutationResult(AiConfigResponse response, List<UUID> evictConfigIds) {}

    // ==================== 测试连通性与 KV Cache 探测 ====================

    /**
     * 测试当前用户的激活 AI 配置是否可用（向后兼容 1 参重载）
     */
    public Mono<AiConfigResponse.TestResult> testConfig(UUID userId) {
        return testConfig(userId, null, null);
    }

    /**
     * 测试指定（或当前激活）AI 配置与指定模型的连通性，并探测上游是否返回 usage 及 KV Cache 缓存统计字段。
     */
    public Mono<AiConfigResponse.TestResult> testConfig(UUID userId, UUID configId, String targetModel) {
        Mono<UserAiConfig> configMono = configId != null
                ? getOwnedDecryptedConfig(userId, configId)
                : getActiveDecryptedConfig(userId)
                        .switchIfEmpty(Mono.error(new IllegalArgumentException("请先配置 AI 服务商")));

        return configMono
                .flatMap(config -> {
                    AiProviderAdapter adapter;
                    try {
                        adapter = aiProviderFactory.getAdapter(config.getProvider());
                    } catch (Exception e) {
                        return Mono.just(new AiConfigResponse.TestResult(false, "不支持的服务商: " + config.getProvider()));
                    }

                    String effectiveModel = (targetModel != null && !targetModel.isBlank())
                            ? targetModel.trim()
                            : config.getModel();

                    boolean managed = isManagedGrant(config);
                    if (managed) {
                        List<String> allowedModels = resolveEffectiveModels(config);
                        if (effectiveModel == null || effectiveModel.isBlank() || !allowedModels.contains(effectiveModel)) {
                            return Mono.error(new IllegalArgumentException(
                                    "平台托管额度仅支持测试授权模型列表内的模型: " + effectiveModel));
                        }
                        log.info("测试平台托管 AI 连接: provider={}, model={}, grantId={}",
                                config.getProvider(), effectiveModel, config.getGrantId());
                    } else {
                        log.info("测试 AI 连接: provider={}, model={}, baseUrl={}",
                                config.getProvider(), effectiveModel, config.getBaseUrl());
                    }

                    UserAiConfig probeConfig = new UserAiConfig();
                    probeConfig.setProvider(config.getProvider());
                    probeConfig.setBaseUrl(config.getBaseUrl());
                    probeConfig.setApiKey(config.getApiKey());
                    probeConfig.setModel(effectiveModel);
                    probeConfig.setMaxTokens(64);
                    if (managed) {
                        probeConfig.setSourceType(SOURCE_TYPE_MANAGED_GRANT);
                        probeConfig.setGrantId(config.getGrantId());
                        probeConfig.setModels(config.getModels());
                    }

                    AtomicReference<OpenAiCompatibleAdapter.UsageProbeSnapshot> usageProbeRef = new AtomicReference<>();

                    // 完整消费极短探针流以接收尾帧 usage 对象，进而准确判断是否支持 KV Cache 字段上报
                    return adapter.streamCompletion("You are a test assistant.", "Reply with: OK", probeConfig)
                            .contextWrite(OpenAiCompatibleAdapter.attachUsageProbe(usageProbeRef))
                            .filter(chunk -> chunk != null && !chunk.isEmpty())
                            .timeout(TEST_TIMEOUT)
                            .collectList()
                            .map(chunks -> {
                                OpenAiCompatibleAdapter.UsageProbeSnapshot probe = usageProbeRef.get();
                                boolean usageReported = probe != null && probe.usageReported();
                                if (chunks.isEmpty() && !usageReported) {
                                    return new AiConfigResponse.TestResult(false, "连接成功但未收到有效响应，请检查模型配置");
                                }

                                boolean kvSupported = probe != null && probe.kvCacheFieldSupported();
                                String kvField = probe != null ? probe.kvCacheFieldName() : null;
                                String kvHint;
                                if (kvSupported) {
                                    kvHint = "上游已返回 KV Cache 统计字段（" + kvField + "），多轮会话可正常统计前缀缓存命中率。";
                                } else if (usageReported) {
                                    kvHint = "未在响应 usage 中检测到缓存统计字段（如 cached_tokens / prompt_cache_hit_tokens）。该服务商或中转代理可能不支持 Prefix KV Cache 或未透传缓存字段，后续会话 KV 缓存命中率可能始终为 0%。";
                                } else {
                                    kvHint = "上游流式响应未返回 usage 用量字段，后续将使用本地 JTokkit 估算 Token，且无法观测 KV Cache 命中率。";
                                }

                                log.info("AI 连接测试成功: model={}, usageReported={}, kvCacheField={}, usageKeys={}",
                                        effectiveModel,
                                        usageReported,
                                        kvField,
                                        probe != null ? probe.usageKeys() : List.of());

                                return new AiConfigResponse.TestResult(
                                        true,
                                        "连接成功！模型 " + effectiveModel + " 响应正常",
                                        usageReported,
                                        kvSupported,
                                        kvField,
                                        kvHint);
                            })
                            .onErrorResume(e -> {
                                String msg = e.getMessage();
                                String sanitizedMsg = SensitiveDataSanitizer.sanitize(msg);
                                if (managed) {
                                    log.warn("平台托管 AI 连接测试失败: grantId={}, type={}, message={}",
                                            config.getGrantId(), e.getClass().getSimpleName(), sanitizedMsg);
                                    if (e instanceof ResponseStatusException rse) {
                                        String reason = rse.getReason();
                                        return Mono.just(new AiConfigResponse.TestResult(
                                                false,
                                                (reason != null && !reason.isBlank())
                                                        ? SensitiveDataSanitizer.sanitize(reason)
                                                        : "平台赞助通道暂不可用，请稍后重试"));
                                    }
                                    if (e instanceof TimeoutException
                                            || (msg != null && (msg.contains("timeout") || msg.contains("Timeout")))) {
                                        return Mono.just(new AiConfigResponse.TestResult(false, "平台赞助通道连接超时（30秒），请稍后重试"));
                                    }
                                    if (msg != null && msg.contains("429")) {
                                        return Mono.just(new AiConfigResponse.TestResult(false, "平台赞助通道当前请求频繁，请稍后再试"));
                                    }
                                    return Mono.just(new AiConfigResponse.TestResult(false, "平台赞助通道连接失败，请稍后重试或联系开发者"));
                                }
                                log.warn("AI 连接测试失败: type={}, message={}",
                                        e.getClass().getSimpleName(), sanitizedMsg);
                                if (e instanceof TimeoutException
                                        || (msg != null && (msg.contains("timeout") || msg.contains("Timeout")))) {
                                    return Mono.just(new AiConfigResponse.TestResult(false, "连接超时（30秒），请检查网络或 Base URL"));
                                }
                                if (msg != null && msg.contains("400")) {
                                    return Mono.just(new AiConfigResponse.TestResult(false, "请求参数错误，请检查后重新配置"));
                                }
                                if (msg != null && msg.contains("401")) {
                                    return Mono.just(new AiConfigResponse.TestResult(false, "API Key 无效，请检查后重新配置"));
                                }
                                if (msg != null && msg.contains("404")) {
                                    return Mono.just(new AiConfigResponse.TestResult(false, "模型不存在或 API 地址错误: " + effectiveModel));
                                }
                                if (msg != null && msg.contains("429")) {
                                    return Mono.just(new AiConfigResponse.TestResult(false, "请求频率过高，请稍后再试"));
                                }
                                return Mono.just(new AiConfigResponse.TestResult(false,
                                        "连接失败: " + (msg != null ? sanitizedMsg : e.getClass().getSimpleName())));
                            });
                })
                .onErrorResume(e -> {
                    if (e instanceof AccessDeniedException || e instanceof IllegalArgumentException) {
                        return Mono.error(e);
                    }
                    if (e instanceof ResponseStatusException rse) {
                        String reason = rse.getReason();
                        return Mono.just(new AiConfigResponse.TestResult(
                                false,
                                (reason != null && !reason.isBlank())
                                        ? SensitiveDataSanitizer.sanitize(reason)
                                        : "测试连接失败"));
                    }
                    return Mono.just(new AiConfigResponse.TestResult(false,
                            e.getMessage() != null ? SensitiveDataSanitizer.sanitize(e.getMessage()) : "测试连接失败"));
                });
    }

    private Mono<UserAiConfig> getOwnedDecryptedConfig(UUID userId, UUID configId) {
        return Mono.fromCallable(() -> {
            UserAiConfig entity = aiConfigMapper.selectById(configId);
            if (entity == null) {
                throw new NoSuchElementException("配置不存在");
            }
            if (!userId.equals(entity.getUserId())) {
                throw new AccessDeniedException("无权访问此配置");
            }
            return copyWithDecryptedKey(entity);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 规范化并去重模型列表：保留原顺序、最多 50 个，确保当前默认 model 一定包含在 models 中。
     */
    static NormalizedModels normalizeModels(String rawModel, List<String> rawModels) {
        Set<String> dedup = new LinkedHashSet<>();
        String trimmedActive = rawModel != null ? rawModel.trim() : "";

        if (rawModels != null) {
            for (String item : rawModels) {
                if (item == null || item.isBlank()) {
                    continue;
                }
                String cleaned = item.trim();
                if (cleaned.length() > 128) {
                    throw new IllegalArgumentException("模型 ID 长度不能超过 128 个字符: " + cleaned.substring(0, 24) + "...");
                }
                dedup.add(cleaned);
                if (dedup.size() >= MAX_MODELS_PER_CONFIG) {
                    break;
                }
            }
        }

        if (!trimmedActive.isBlank()) {
            if (trimmedActive.length() > 128) {
                throw new IllegalArgumentException("模型 ID 长度不能超过 128 个字符");
            }
            if (!dedup.contains(trimmedActive)) {
                List<String> reordered = new ArrayList<>(dedup.size() + 1);
                reordered.add(trimmedActive);
                for (String existing : dedup) {
                    if (reordered.size() >= MAX_MODELS_PER_CONFIG) {
                        break;
                    }
                    reordered.add(existing);
                }
                return new NormalizedModels(trimmedActive, List.copyOf(reordered));
            }
            return new NormalizedModels(trimmedActive, List.copyOf(dedup));
        }

        if (dedup.isEmpty()) {
            throw new IllegalArgumentException("至少需要配置一个模型 ID");
        }
        List<String> list = List.copyOf(dedup);
        return new NormalizedModels(list.get(0), list);
    }

    static List<String> resolveEffectiveModels(UserAiConfig config) {
        if (config == null) {
            return List.of();
        }
        Set<String> dedup = new LinkedHashSet<>();
        if (config.getModels() != null) {
            for (String item : config.getModels()) {
                if (item != null && !item.isBlank()) {
                    dedup.add(item.trim());
                }
            }
        }
        if (config.getModel() != null && !config.getModel().isBlank()) {
            String current = config.getModel().trim();
            if (!dedup.contains(current)) {
                List<String> list = new ArrayList<>(dedup.size() + 1);
                list.add(current);
                list.addAll(dedup);
                return List.copyOf(list);
            }
        }
        return List.copyOf(dedup);
    }

    record NormalizedModels(String activeModel, List<String> models) {}

    /**
     * 构造仅含元数据的独立副本（apiKey 恒为 null，不执行 AES 解密）
     */
    private UserAiConfig copyMetadataOnly(UserAiConfig source) {
        UserAiConfig copy = new UserAiConfig();
        copy.setId(source.getId());
        copy.setUserId(source.getUserId());
        copy.setProvider(source.getProvider());
        copy.setName(source.getName());
        copy.setIsActive(source.getIsActive());
        copy.setApiKey(null);
        copy.setBaseUrl(source.getBaseUrl());
        copy.setModel(source.getModel());
        copy.setModels(resolveEffectiveModels(source));
        copy.setMaxTokens(source.getMaxTokens());
        copy.setSourceType(source.getSourceType());
        copy.setGrantId(source.getGrantId());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());

        if (isManagedGrant(source) && source.getGrantId() != null) {
            PlatformTokenGrantService.GrantDisplayMeta meta = loadSingleGrantMetaSync(source.getGrantId());
            if (meta != null) {
                copy.setProvider(meta.provider());
                if (meta.allowedModels() != null && !meta.allowedModels().isEmpty()) {
                    copy.setModels(meta.allowedModels());
                    if (copy.getModel() == null || !meta.allowedModels().contains(copy.getModel())) {
                        copy.setModel(meta.defaultModel());
                    }
                }
                if (meta.maxTokens() > 0 && (copy.getMaxTokens() == null || copy.getMaxTokens() > meta.maxTokens())) {
                    copy.setMaxTokens(meta.maxTokens());
                }
            }
        }
        return copy;
    }

    private Mono<UserAiConfig> copyWithDecryptedKeyReactive(UserAiConfig source) {
        if (isManagedGrant(source)) {
            // 托管赠送配置需实时查库校验状态/额度/有效期并读取平台赞助通道，必须在 boundedElastic 上执行
            return Mono.fromCallable(() -> copyWithDecryptedKey(source))
                    .subscribeOn(Schedulers.boundedElastic());
        }
        return Mono.just(copyWithDecryptedKey(source));
    }

    /**
     * 构造包含已解密明文 apiKey 的独立副本，避免污染原对象。
     * 若为平台托管赠送额度，实时校验归属、有效期与剩余 Token，并动态注入平台通道凭据（绝不落库）。
     */
    private UserAiConfig copyWithDecryptedKey(UserAiConfig source) {
        if (isManagedGrant(source)) {
            PlatformTokenGrantService grantService = this.platformTokenGrantService;
            if (grantService == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台托管额度服务未初始化");
            }
            PlatformTokenGrantService.ResolvedManagedChannel resolved =
                    grantService.resolveDecryptedChannelForGrantSync(
                            source.getUserId(), source.getGrantId(), source.getModel());
            UserAiConfig copy = new UserAiConfig();
            copy.setId(source.getId());
            copy.setUserId(source.getUserId());
            copy.setName(source.getName());
            copy.setIsActive(source.getIsActive());
            copy.setSourceType(SOURCE_TYPE_MANAGED_GRANT);
            copy.setGrantId(resolved.grantId());
            copy.setProvider(resolved.provider());
            copy.setBaseUrl(resolved.baseUrl());
            copy.setApiKey(resolved.decryptedApiKey());
            copy.setModel(resolved.defaultModel());
            copy.setModels(resolved.allowedModels());
            int effectiveMaxTokens = (source.getMaxTokens() != null && source.getMaxTokens() > 0)
                    ? Math.min(source.getMaxTokens(), resolved.maxTokens())
                    : resolved.maxTokens();
            copy.setMaxTokens(effectiveMaxTokens);
            copy.setCreatedAt(source.getCreatedAt());
            copy.setUpdatedAt(source.getUpdatedAt());
            return copy;
        }

        UserAiConfig copy = new UserAiConfig();
        copy.setId(source.getId());
        copy.setUserId(source.getUserId());
        copy.setProvider(source.getProvider());
        copy.setName(source.getName());
        copy.setIsActive(source.getIsActive());
        copy.setApiKey(encryptionService.decrypt(source.getApiKey()));
        copy.setBaseUrl(source.getBaseUrl());
        copy.setModel(source.getModel());
        copy.setModels(resolveEffectiveModels(source));
        copy.setMaxTokens(source.getMaxTokens());
        copy.setSourceType(source.getSourceType() != null ? source.getSourceType() : SOURCE_TYPE_USER);
        copy.setGrantId(null);
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }

    private List<String> resolveLiveModelsSync(UserAiConfig config) {
        if (isManagedGrant(config) && config.getGrantId() != null) {
            PlatformTokenGrantService.GrantDisplayMeta meta = loadSingleGrantMetaSync(config.getGrantId());
            if (meta != null && meta.allowedModels() != null && !meta.allowedModels().isEmpty()) {
                return meta.allowedModels();
            }
        }
        return resolveEffectiveModels(config);
    }

    private Map<UUID, PlatformTokenGrantService.GrantDisplayMeta> loadGrantMetaMapSync(Collection<UserAiConfig> configs) {
        PlatformTokenGrantService grantService = this.platformTokenGrantService;
        if (grantService == null || configs == null || configs.isEmpty()) {
            return Collections.emptyMap();
        }
        List<UUID> grantIds = new ArrayList<>();
        for (UserAiConfig cfg : configs) {
            if (isManagedGrant(cfg) && cfg.getGrantId() != null) {
                grantIds.add(cfg.getGrantId());
            }
        }
        if (grantIds.isEmpty()) {
            return Collections.emptyMap();
        }
        return grantService.getGrantDisplayMetasSync(grantIds);
    }

    private PlatformTokenGrantService.GrantDisplayMeta loadSingleGrantMetaSync(UUID grantId) {
        PlatformTokenGrantService grantService = this.platformTokenGrantService;
        if (grantService == null || grantId == null) {
            return null;
        }
        return grantService.getGrantDisplayMetasSync(List.of(grantId)).get(grantId);
    }

    private AiConfigResponse toResponseWithGrantLookup(UserAiConfig config) {
        PlatformTokenGrantService.GrantDisplayMeta meta = isManagedGrant(config)
                ? loadSingleGrantMetaSync(config.getGrantId())
                : null;
        return toResponse(config, meta);
    }

    /**
     * 将数据库实体转换为脱敏响应（托管配置严禁暴露平台 Base URL 与任何真实 Key 掩码）
     */
    private AiConfigResponse toResponse(UserAiConfig config, PlatformTokenGrantService.GrantDisplayMeta meta) {
        AiConfigResponse resp = new AiConfigResponse();
        resp.setId(config.getId());
        resp.setName(config.getName());
        resp.setProvider(meta != null && meta.provider() != null ? meta.provider() : config.getProvider());
        resp.setMaxTokens(config.getMaxTokens());
        resp.setIsActive(Boolean.TRUE.equals(config.getIsActive()));

        if (isManagedGrant(config)) {
            resp.setSourceType(SOURCE_TYPE_MANAGED_GRANT);
            resp.setGrantId(config.getGrantId());
            resp.setBaseUrl(MANAGED_BASE_URL_MASK);
            resp.setApiKeyMasked(MANAGED_API_KEY_MASK);
            List<String> models = (meta != null && meta.allowedModels() != null && !meta.allowedModels().isEmpty())
                    ? meta.allowedModels()
                    : resolveEffectiveModels(config);
            String effectiveModel = (config.getModel() != null && models.contains(config.getModel()))
                    ? config.getModel()
                    : (!models.isEmpty() ? models.get(0) : config.getModel());
            resp.setModel(effectiveModel);
            resp.setModels(models);
            if (meta != null) {
                resp.setGrantTotalTokens(meta.totalTokens());
                resp.setGrantUsedTokens(meta.usedTokens());
                resp.setGrantRemainingTokens(meta.remainingTokens());
                resp.setGrantStatus(meta.status());
                resp.setGrantExpiresAt(meta.expiresAt());
            }
            return resp;
        }

        resp.setSourceType(SOURCE_TYPE_USER);
        resp.setGrantId(null);
        resp.setBaseUrl(config.getBaseUrl());
        resp.setModel(config.getModel());
        resp.setModels(resolveEffectiveModels(config));

        try {
            String plainKey = encryptionService.decrypt(config.getApiKey());
            resp.setApiKeyMasked(encryptionService.mask(plainKey));
        } catch (Exception e) {
            resp.setApiKeyMasked("****");
        }

        return resp;
    }
}
