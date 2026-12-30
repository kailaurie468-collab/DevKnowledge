package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.RerankerConfigRequest;
import com.devknowledge.dto.RerankerConfigResponse;
import com.devknowledge.mapper.UserRerankerConfigMapper;
import com.devknowledge.model.UserRerankerConfig;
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

/**
 * Reranker 配置管理服务
 * 复用 EmbeddingConfig 的 CRUD 模式；活跃密文配置经 ReactiveCacheClient 缓存并随变更失效（严禁缓存明文 Key）。
 */
@Service
public class RerankerConfigService {

    private static final Logger log = LoggerFactory.getLogger(RerankerConfigService.class);
    private static final Duration CONFIG_CACHE_TTL = Duration.ofMinutes(3);
    private static final Duration CONFIG_NULL_TTL = Duration.ofSeconds(30);
    private static final Duration SYNC_CACHE_TIMEOUT = Duration.ofSeconds(3);
    private static final String ACTIVE_CONFIG_CACHE_PREFIX = "rerank:config:active:";

    private final UserRerankerConfigMapper configMapper;
    private final RerankerService rerankerService;
    private final EncryptionService encryptionService;
    private final ReactiveCacheClient reactiveCacheClient;

    /** 保留 3 参构造兼容既有单元测试 */
    public RerankerConfigService(UserRerankerConfigMapper configMapper,
                                 RerankerService rerankerService,
                                 EncryptionService encryptionService) {
        this(configMapper, rerankerService, encryptionService, null);
    }

    @Autowired
    public RerankerConfigService(UserRerankerConfigMapper configMapper,
                                 RerankerService rerankerService,
                                 EncryptionService encryptionService,
                                 @Autowired(required = false) ReactiveCacheClient reactiveCacheClient) {
        this.configMapper = configMapper;
        this.rerankerService = rerankerService;
        this.encryptionService = encryptionService;
        this.reactiveCacheClient = reactiveCacheClient;
    }

    /** 获取用户当前激活的 Reranker 配置（阻塞调用，供检索流程内部使用；仅缓存密文实体，严禁缓存明文 Key） */
    public UserRerankerConfig getActiveConfig(UUID userId) {
        if (userId == null) {
            return null;
        }
        if (reactiveCacheClient == null || Schedulers.isInNonBlockingThread()) {
            return loadActiveConfigFromDb(userId);
        }
        try {
            return getActiveConfigReactive(userId).block(SYNC_CACHE_TIMEOUT);
        } catch (Exception e) {
            log.debug("读取激活 Reranker 配置缓存降级直查库: userId={}, err={}", userId, e.getMessage());
            return loadActiveConfigFromDb(userId);
        }
    }

    private UserRerankerConfig loadActiveConfigFromDb(UUID userId) {
        return configMapper.selectOne(
                new LambdaQueryWrapper<UserRerankerConfig>()
                        .eq(UserRerankerConfig::getUserId, userId)
                        .eq(UserRerankerConfig::getIsActive, true));
    }

    private Mono<UserRerankerConfig> getActiveConfigReactive(UUID userId) {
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
                UserRerankerConfig.class,
                CONFIG_CACHE_TTL,
                CONFIG_NULL_TTL,
                () -> Mono.fromCallable(() -> loadActiveConfigFromDb(userId))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    public Mono<RerankerConfigResponse> getActiveConfigResponse(UUID userId) {
        return Mono.fromCallable(() -> {
            UserRerankerConfig config = getActiveConfig(userId);
            return config != null ? toResponse(config) : null;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<List<RerankerConfigResponse>> getAllConfigs(UUID userId) {
        return Mono.fromCallable(() -> {
            List<UserRerankerConfig> configs = configMapper.selectList(
                    new LambdaQueryWrapper<UserRerankerConfig>()
                            .eq(UserRerankerConfig::getUserId, userId)
                            .orderByDesc(UserRerankerConfig::getUpdatedAt));
            return configs.stream().map(this::toResponse).toList();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<RerankerConfigResponse> updateConfig(UUID userId, RerankerConfigRequest req) {
        return Mono.fromCallable(() -> {
            Instant now = Instant.now();
            UserRerankerConfig target = null;

            if (req.getConfigId() != null) {
                target = configMapper.selectById(req.getConfigId());
                if (target != null && !userId.equals(target.getUserId())) {
                    throw new AccessDeniedException("无权修改此配置");
                }
            }

            if (target != null) {
                // 更新已有配置
                target.setName(req.getName());
                if (req.getBaseUrl() != null) target.setBaseUrl(req.getBaseUrl());
                if (req.getModel() != null) target.setModel(req.getModel());
                target.setUpdatedAt(now);
                if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
                    target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                }
                configMapper.updateById(target);
            } else {
                // 新建配置
                if (req.getApiKey() == null || req.getApiKey().isBlank()) {
                    throw new IllegalArgumentException("新建配置必须提供 API Key");
                }
                deactivateAll(userId);
                target = new UserRerankerConfig();
                target.setId(UUID.randomUUID());
                target.setUserId(userId);
                target.setName(req.getName() != null ? req.getName() : "Qwen3 Reranker");
                target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                target.setBaseUrl(req.getBaseUrl() != null ? req.getBaseUrl() : "https://api.siliconflow.cn/v1");
                target.setModel(req.getModel() != null ? req.getModel() : "Qwen/Qwen3-Reranker-0.6B");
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
            UserRerankerConfig config = configMapper.selectById(configId);
            if (config == null || !userId.equals(config.getUserId())) {
                throw new AccessDeniedException("配置不存在或无权操作");
            }
            activateConfig(userId, configId);
        }).subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> evictActiveConfigCache(userId)));
    }

    public Mono<Void> deleteConfig(UUID userId, UUID configId) {
        return Mono.fromRunnable(() -> {
            UserRerankerConfig config = configMapper.selectById(configId);
            if (config == null || !userId.equals(config.getUserId())) {
                throw new AccessDeniedException("配置不存在或无权操作");
            }
            long count = configMapper.selectCount(
                    new LambdaQueryWrapper<UserRerankerConfig>()
                            .eq(UserRerankerConfig::getUserId, userId));
            if (count <= 1) {
                throw new IllegalArgumentException("至少保留一个 Reranker 配置");
            }
            boolean wasActive = Boolean.TRUE.equals(config.getIsActive());
            configMapper.deleteById(configId);
            if (wasActive) {
                UserRerankerConfig next = configMapper.selectOne(
                        new LambdaQueryWrapper<UserRerankerConfig>()
                                .eq(UserRerankerConfig::getUserId, userId)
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

    /** 测试当前激活的 Reranker 配置连通性 */
    public Mono<RerankerConfigResponse.TestResult> testConfig(UUID userId) {
        return Mono.fromCallable(() -> {
            UserRerankerConfig config = getActiveConfig(userId);
            if (config == null) {
                throw new IllegalArgumentException("请先配置 Reranker");
            }
            String apiKey = encryptionService.decrypt(config.getApiKey());
            boolean ok = rerankerService.testConnection(config.getBaseUrl(), apiKey, config.getModel());
            return ok ? new RerankerConfigResponse.TestResult(true, "连接成功！")
                    : new RerankerConfigResponse.TestResult(false, "连接失败，请检查 API Key 和 Base URL");
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void deactivateAll(UUID userId) {
        UserRerankerConfig deactivate = new UserRerankerConfig();
        deactivate.setIsActive(false);
        configMapper.update(deactivate,
                new LambdaQueryWrapper<UserRerankerConfig>()
                        .eq(UserRerankerConfig::getUserId, userId)
                        .eq(UserRerankerConfig::getIsActive, true));
    }

    private void activateConfig(UUID userId, UUID configId) {
        // 先取消所有激活
        deactivateAll(userId);
        // 再激活目标配置
        UserRerankerConfig activate = new UserRerankerConfig();
        activate.setId(configId);
        activate.setIsActive(true);
        configMapper.updateById(activate);
    }

    private RerankerConfigResponse toResponse(UserRerankerConfig config) {
        RerankerConfigResponse resp = new RerankerConfigResponse();
        resp.setId(config.getId());
        resp.setName(config.getName());
        resp.setBaseUrl(config.getBaseUrl());
        resp.setModel(config.getModel());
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
