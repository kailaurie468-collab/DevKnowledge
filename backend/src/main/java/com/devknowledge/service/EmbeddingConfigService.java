package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.EmbeddingConfigRequest;
import com.devknowledge.dto.EmbeddingConfigResponse;
import com.devknowledge.mapper.UserEmbeddingConfigMapper;
import com.devknowledge.model.UserEmbeddingConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.redis.ReactiveCacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class EmbeddingConfigService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingConfigService.class);
    private static final Duration CONFIG_CACHE_TTL = Duration.ofMinutes(3);
    private static final Duration CONFIG_NULL_TTL = Duration.ofSeconds(30);
    private static final Duration SYNC_CACHE_TIMEOUT = Duration.ofSeconds(3);
    private static final String ACTIVE_CONFIG_CACHE_PREFIX = "emb:config:active:";

    private final UserEmbeddingConfigMapper configMapper;
    private final EmbeddingService embeddingService;
    private final EmbeddingUsageService usageService;
    private final EncryptionService encryptionService;
    private final ReactiveCacheClient reactiveCacheClient;

    /** 保留 4 参构造兼容既有单元测试 */
    public EmbeddingConfigService(UserEmbeddingConfigMapper configMapper,
                                  EmbeddingService embeddingService,
                                  EmbeddingUsageService usageService,
                                  EncryptionService encryptionService) {
        this(configMapper, embeddingService, usageService, encryptionService, null);
    }

    @Autowired
    public EmbeddingConfigService(UserEmbeddingConfigMapper configMapper,
                                  EmbeddingService embeddingService,
                                  EmbeddingUsageService usageService,
                                  EncryptionService encryptionService,
                                  @Autowired(required = false) ReactiveCacheClient reactiveCacheClient) {
        this.configMapper = configMapper;
        this.embeddingService = embeddingService;
        this.usageService = usageService;
        this.encryptionService = encryptionService;
        this.reactiveCacheClient = reactiveCacheClient;
    }

    /**
     * 获取用户当前激活的 Embedding 配置（仅缓存数据库原始密文实体，绝不缓存明文 API Key）。
     */
    public UserEmbeddingConfig getActiveConfig(UUID userId) {
        if (userId == null) {
            return null;
        }
        if (reactiveCacheClient == null || Schedulers.isInNonBlockingThread()) {
            return loadActiveConfigFromDb(userId);
        }
        try {
            return getActiveConfigReactive(userId).block(SYNC_CACHE_TIMEOUT);
        } catch (Exception e) {
            log.debug("读取激活 Embedding 配置缓存降级直查库: userId={}, err={}", userId, e.getMessage());
            return loadActiveConfigFromDb(userId);
        }
    }

    private UserEmbeddingConfig loadActiveConfigFromDb(UUID userId) {
        return configMapper.selectOne(
                new LambdaQueryWrapper<UserEmbeddingConfig>()
                        .eq(UserEmbeddingConfig::getUserId, userId)
                        .eq(UserEmbeddingConfig::getIsActive, true));
    }

    private Mono<UserEmbeddingConfig> getActiveConfigReactive(UUID userId) {
        if (userId == null) {
            return Mono.empty();
        }
        if (reactiveCacheClient == null) {
            return Mono.fromCallable(() -> loadActiveConfigFromDb(userId))
                    .subscribeOn(Schedulers.boundedElastic());
        }
        // 仅缓存数据库原始密文实体，绝不写入明文 API Key
        return reactiveCacheClient.getOrLoad(
                ACTIVE_CONFIG_CACHE_PREFIX + userId,
                UserEmbeddingConfig.class,
                CONFIG_CACHE_TTL,
                CONFIG_NULL_TTL,
                () -> Mono.fromCallable(() -> loadActiveConfigFromDb(userId))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * 查询当前所有已激活的 Embedding 配置（按更新时间倒序，供 L1 原型缓存启动后台预热按模型去重使用）。
     */
    public List<UserEmbeddingConfig> listActiveConfigs() {
        List<UserEmbeddingConfig> configs = configMapper.selectList(
                new LambdaQueryWrapper<UserEmbeddingConfig>()
                        .eq(UserEmbeddingConfig::getIsActive, true)
                        .orderByDesc(UserEmbeddingConfig::getUpdatedAt));
        return configs != null ? configs : List.of();
    }

    public Mono<EmbeddingConfigResponse> getActiveConfigResponse(UUID userId) {
        return Mono.fromCallable(() -> {
            UserEmbeddingConfig config = getActiveConfig(userId);
            return config != null ? toResponse(config) : null;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<List<EmbeddingConfigResponse>> getAllConfigs(UUID userId) {
        return Mono.fromCallable(() -> {
            List<UserEmbeddingConfig> configs = configMapper.selectList(
                    new LambdaQueryWrapper<UserEmbeddingConfig>()
                            .eq(UserEmbeddingConfig::getUserId, userId)
                            .orderByDesc(UserEmbeddingConfig::getUpdatedAt));
            return configs.stream().map(this::toResponse).toList();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<EmbeddingConfigResponse> updateConfig(UUID userId, EmbeddingConfigRequest req) {
        return Mono.fromCallable(() -> {
            Instant now = Instant.now();
            UserEmbeddingConfig target = null;

            if (req.getConfigId() != null) {
                target = configMapper.selectById(req.getConfigId());
                if (target != null && !userId.equals(target.getUserId())) {
                    throw new AccessDeniedException("无权修改此配置");
                }
            }

            if (target != null) {
                target.setName(req.getName());
                target.setBaseUrl(req.getBaseUrl());
                target.setModelName(req.getModelName());
                target.setUpdatedAt(now);
                if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
                    target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                }
                configMapper.updateById(target);
            } else {
                if (req.getApiKey() == null || req.getApiKey().isBlank()) {
                    throw new IllegalArgumentException("新建配置必须提供 API Key");
                }
                deactivateAll(userId);
                target = new UserEmbeddingConfig();
                target.setId(UUID.randomUUID());
                target.setUserId(userId);
                target.setName(req.getName() != null ? req.getName() : "OpenAI Embedding");
                target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                target.setBaseUrl(req.getBaseUrl() != null ? req.getBaseUrl() : "https://api.openai.com/v1");
                target.setModelName(req.getModelName() != null ? req.getModelName() : "text-embedding-3-small");
                target.setIsActive(true);
                target.setCreatedAt(now);
                target.setUpdatedAt(now);
                configMapper.insert(target);
            }

            activateConfig(userId, target.getId());
            return toResponse(target);
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(resp -> evictActiveConfigCache(userId).thenReturn(resp));
    }

    public Mono<Void> switchConfig(UUID userId, UUID configId) {
        return Mono.fromRunnable(() -> {
            UserEmbeddingConfig config = configMapper.selectById(configId);
            if (config == null || !userId.equals(config.getUserId())) {
                throw new AccessDeniedException("配置不存在或无权操作");
            }
            activateConfig(userId, configId);
        }).subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> evictActiveConfigCache(userId)));
    }

    public Mono<Void> deleteConfig(UUID userId, UUID configId) {
        return Mono.fromRunnable(() -> {
            UserEmbeddingConfig config = configMapper.selectById(configId);
            if (config == null || !userId.equals(config.getUserId())) {
                throw new AccessDeniedException("配置不存在或无权操作");
            }
            long count = configMapper.selectCount(
                    new LambdaQueryWrapper<UserEmbeddingConfig>()
                            .eq(UserEmbeddingConfig::getUserId, userId));
            if (count <= 1) {
                throw new IllegalArgumentException("至少保留一个 Embedding 配置");
            }
            boolean wasActive = Boolean.TRUE.equals(config.getIsActive());
            configMapper.deleteById(configId);
            if (wasActive) {
                UserEmbeddingConfig next = configMapper.selectOne(
                        new LambdaQueryWrapper<UserEmbeddingConfig>()
                                .eq(UserEmbeddingConfig::getUserId, userId)
                                .last("LIMIT 1"));
                if (next != null) activateConfig(userId, next.getId());
            }
        }).subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> evictActiveConfigCache(userId)));
    }

    private Mono<Void> evictActiveConfigCache(UUID userId) {
        if (reactiveCacheClient == null || userId == null) {
            return Mono.empty();
        }
        return reactiveCacheClient.evict(ACTIVE_CONFIG_CACHE_PREFIX + userId);
    }

    public Mono<EmbeddingConfigResponse.TestResult> testConfig(UUID userId) {
        return Mono.fromCallable(() -> {
            UserEmbeddingConfig config = getActiveConfig(userId);
            if (config == null) {
                throw new IllegalArgumentException("请先配置 Embedding AI");
            }
            String apiKey = encryptionService.decrypt(config.getApiKey());
            boolean ok = embeddingService.testConnection(config.getBaseUrl(), apiKey, config.getModelName());
            return ok ? new EmbeddingConfigResponse.TestResult(true, "连接成功！")
                    : new EmbeddingConfigResponse.TestResult(false, "连接失败，请检查 API Key、Base URL、Model Name");
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<List<AiConfigResponse.TokenUsage>> getEmbeddingUsage(UUID userId) {
        return Mono.fromCallable(() -> usageService.getWeeklyUsage(userId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private void deactivateAll(UUID userId) {
        UserEmbeddingConfig deactivate = new UserEmbeddingConfig();
        deactivate.setIsActive(false);
        configMapper.update(deactivate,
                new LambdaQueryWrapper<UserEmbeddingConfig>()
                        .eq(UserEmbeddingConfig::getUserId, userId)
                        .eq(UserEmbeddingConfig::getIsActive, true));
    }

    private void activateConfig(UUID userId, UUID configId) {
        // 先取消所有激活
        deactivateAll(userId);
        // 再激活目标配置
        UserEmbeddingConfig activate = new UserEmbeddingConfig();
        activate.setId(configId);
        activate.setIsActive(true);
        configMapper.updateById(activate);
    }

    private EmbeddingConfigResponse toResponse(UserEmbeddingConfig config) {
        EmbeddingConfigResponse resp = new EmbeddingConfigResponse();
        resp.setId(config.getId());
        resp.setName(config.getName());
        resp.setBaseUrl(config.getBaseUrl());
        resp.setModelName(config.getModelName());
        resp.setIsActive(Boolean.TRUE.equals(config.getIsActive()));
        try {
            String plainKey = encryptionService.decrypt(config.getApiKey());
            resp.setApiKeyMasked(encryptionService.mask(plainKey));
        } catch (Exception e) {
            resp.setApiKeyMasked("****");
        }
        return resp;
    }
}
