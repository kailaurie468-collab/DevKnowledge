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
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 配置服务
 * 负责用户 AI 服务商配置的增删改查、密钥统一解密与连通性测试（与 jwt.secret 彻底解耦）
 */
@Service
@RequiredArgsConstructor
public class AiConfigService {

    private static final Logger log = LoggerFactory.getLogger(AiConfigService.class);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_MODELS_PER_CONFIG = 50;

    private final UserAiConfigMapper aiConfigMapper;
    private final AiProviderFactory aiProviderFactory;
    private final EncryptionService encryptionService;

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
     * 获取当前激活的 AI 配置（同步内部方法，返回数据库原始密文实体，调用方需在 boundedElastic 中执行）
     */
    public UserAiConfig getActiveConfigEntity(UUID userId) {
        if (userId == null) {
            return null;
        }
        return aiConfigMapper.selectOne(
                new LambdaQueryWrapper<UserAiConfig>()
                        .eq(UserAiConfig::getUserId, userId)
                        .eq(UserAiConfig::getIsActive, true));
    }

    /**
     * 响应式获取当前激活并已解密 apiKey 的 AI 配置副本（在 boundedElastic 线程查库并解密）。
     * 若用户不存在激活配置则返回 Mono.empty()。
     */
    public Mono<UserAiConfig> getActiveDecryptedConfig(UUID userId) {
        if (userId == null) {
            return Mono.empty();
        }
        return Mono.fromCallable(() -> {
            UserAiConfig entity = getActiveConfigEntity(userId);
            if (entity == null) {
                return null;
            }
            return copyWithDecryptedKey(entity);
        }).subscribeOn(Schedulers.boundedElastic());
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
        List<String> availableModels = resolveEffectiveModels(target);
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
        return Mono.fromCallable(() -> {
            UserAiConfig entity = aiConfigMapper.selectById(sessionAiConfigId);
            if (entity != null && userId.equals(entity.getUserId())) {
                UserAiConfig copy = copyWithDecryptedKey(entity);
                if (sessionAiModel != null && !sessionAiModel.isBlank()) {
                    String trimmed = sessionAiModel.trim();
                    if (resolveEffectiveModels(entity).contains(trimmed)) {
                        copy.setModel(trimmed);
                    }
                }
                return copy;
            }
            UserAiConfig fallback = getActiveConfigEntity(userId);
            return fallback != null ? copyWithDecryptedKey(fallback) : null;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取当前激活的 AI 配置（脱敏返回）
     */
    public Mono<AiConfigResponse> getActiveConfig(UUID userId) {
        return Mono.fromCallable(() -> {
            UserAiConfig config = getActiveConfigEntity(userId);
            return config != null ? toResponse(config) : null;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取用户所有 AI 配置列表（脱敏返回）
     */
    public Mono<List<AiConfigResponse>> getAllConfigs(UUID userId) {
        return Mono.fromCallable(() -> {
            List<UserAiConfig> configs = aiConfigMapper.selectList(
                    new LambdaQueryWrapper<UserAiConfig>()
                            .eq(UserAiConfig::getUserId, userId)
                            .orderByDesc(UserAiConfig::getUpdatedAt));
            return configs.stream().map(this::toResponse).toList();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ==================== 更新用户 AI 配置 ====================

    /**
     * 创建或更新用户的 AI 配置
     */
    public Mono<AiConfigResponse> updateConfig(UUID userId, AiConfigRequest req) {
        return Mono.fromCallable(() -> {
            Instant now = Instant.now();
            UserAiConfig target = null;

            if (req.getConfigId() != null) {
                target = aiConfigMapper.selectById(req.getConfigId());
                if (target != null && !target.getUserId().equals(userId)) {
                    throw new AccessDeniedException("无权修改此配置");
                }
            }

            NormalizedModels normalizedModels = normalizeModels(req.getModel(), req.getModels());

            if (target != null) {
                String provider = req.getProvider() != null ? req.getProvider() : "openai-compatible";
                target.setName(req.getName() != null && !req.getName().isBlank()
                        ? req.getName() : provider);
                target.setProvider(provider);
                target.setBaseUrl(req.getBaseUrl());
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

                deactivateAll(userId);

                String provider = req.getProvider() != null ? req.getProvider() : "openai-compatible";
                target = new UserAiConfig();
                target.setId(UUID.randomUUID());
                target.setUserId(userId);
                target.setName(req.getName() != null && !req.getName().isBlank()
                        ? req.getName() : provider);
                target.setProvider(provider);
                target.setApiKey(encryptionService.encrypt(req.getApiKey()));
                target.setBaseUrl(req.getBaseUrl());
                target.setModel(normalizedModels.activeModel());
                target.setModels(normalizedModels.models());
                target.setMaxTokens(req.getMaxTokens() != null ? req.getMaxTokens() : 4096);
                target.setIsActive(true);
                target.setCreatedAt(now);
                target.setUpdatedAt(now);

                aiConfigMapper.insert(target);
            }

            return toResponse(target);
        }).subscribeOn(Schedulers.boundedElastic());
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
        return Mono.fromRunnable(() -> {
            UserAiConfig config = aiConfigMapper.selectById(configId);
            if (config == null) {
                throw new NoSuchElementException("配置不存在");
            }
            if (!config.getUserId().equals(userId)) {
                throw new AccessDeniedException("无权操作此配置");
            }
            List<String> availableModels = resolveEffectiveModels(config);
            String requestedModel = targetModel != null ? targetModel.trim() : null;
            if (requestedModel != null && !requestedModel.isBlank()) {
                if (!availableModels.contains(requestedModel)) {
                    throw new IllegalArgumentException("该配置下未找到模型 ID: " + requestedModel);
                }
                config.setModel(requestedModel);
                config.setModels(availableModels);
                config.setUpdatedAt(Instant.now());
            }

            deactivateAll(userId);
            UserAiConfig activate = new UserAiConfig();
            activate.setId(configId);
            activate.setIsActive(true);
            if (requestedModel != null && !requestedModel.isBlank()) {
                activate.setModel(requestedModel);
                activate.setModels(availableModels);
                activate.setUpdatedAt(config.getUpdatedAt());
            }
            aiConfigMapper.updateById(activate);
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 删除配置（至少保留一个）
     */
    public Mono<Void> deleteConfig(UUID userId, UUID configId) {
        return Mono.fromRunnable(() -> {
            UserAiConfig config = aiConfigMapper.selectById(configId);
            if (config == null) {
                throw new NoSuchElementException("配置不存在");
            }
            if (!config.getUserId().equals(userId)) {
                throw new AccessDeniedException("无权删除此配置");
            }

            long count = aiConfigMapper.selectCount(
                    new LambdaQueryWrapper<UserAiConfig>().eq(UserAiConfig::getUserId, userId));
            if (count <= 1) {
                throw new IllegalArgumentException("至少保留一个 AI 配置");
            }

            boolean wasActive = Boolean.TRUE.equals(config.getIsActive());
            aiConfigMapper.deleteById(configId);

            if (wasActive) {
                UserAiConfig next = aiConfigMapper.selectOne(
                        new LambdaQueryWrapper<UserAiConfig>()
                                .eq(UserAiConfig::getUserId, userId)
                                .last("LIMIT 1"));
                if (next != null) {
                    activateConfig(userId, next.getId());
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private void deactivateAll(UUID userId) {
        UserAiConfig deactivate = new UserAiConfig();
        deactivate.setIsActive(false);
        aiConfigMapper.update(deactivate,
                new LambdaQueryWrapper<UserAiConfig>()
                        .eq(UserAiConfig::getUserId, userId)
                        .eq(UserAiConfig::getIsActive, true));
    }

    private void activateConfig(UUID userId, UUID configId) {
        deactivateAll(userId);
        UserAiConfig activate = new UserAiConfig();
        activate.setId(configId);
        activate.setIsActive(true);
        aiConfigMapper.updateById(activate);
    }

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

                    log.info("测试 AI 连接: provider={}, model={}, baseUrl={}",
                            config.getProvider(), effectiveModel, config.getBaseUrl());

                    UserAiConfig probeConfig = new UserAiConfig();
                    probeConfig.setProvider(config.getProvider());
                    probeConfig.setBaseUrl(config.getBaseUrl());
                    probeConfig.setApiKey(config.getApiKey());
                    probeConfig.setModel(effectiveModel);
                    probeConfig.setMaxTokens(64);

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
                    if (e instanceof AccessDeniedException) {
                        return Mono.error(e);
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
     * 构造包含已解密明文 apiKey 的独立副本，避免污染原对象
     */
    private UserAiConfig copyWithDecryptedKey(UserAiConfig source) {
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
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }

    /**
     * 将数据库实体转换为脱敏响应
     */
    private AiConfigResponse toResponse(UserAiConfig config) {
        AiConfigResponse resp = new AiConfigResponse();
        resp.setId(config.getId());
        resp.setName(config.getName());
        resp.setProvider(config.getProvider());
        resp.setBaseUrl(config.getBaseUrl());
        resp.setModel(config.getModel());
        resp.setModels(resolveEffectiveModels(config));
        resp.setMaxTokens(config.getMaxTokens());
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
