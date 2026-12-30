package com.devknowledge.service.config;

import com.devknowledge.dto.RuntimeConfigItemResponse;
import com.devknowledge.dto.RuntimeConfigUpdateRequest;
import com.devknowledge.mapper.RuntimeConfigMapper;
import com.devknowledge.model.RuntimeConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 动态运行配置中心核心服务：
 * <ul>
 *     <li>实现跨模块只读契约 {@link RuntimeConfigReader}，读路径纯内存零阻塞；</li>
 *     <li>应用启动完成（Flyway 迁移后）通过 {@link ApplicationReadyEvent} 在 {@code boundedElastic} 加载数据库覆盖项，
 *         缺失时平滑回退至 Spring {@link Environment} / {@code application.yml} 默认值；</li>
 *     <li>硬编码安全黑名单，严禁写入或覆盖 {@code jwt.secret}、{@code aes_master_key}、{@code db_password}、{@code spring.datasource.*} 等引导/加密核心凭据；</li>
 *     <li>对 {@code is_secret=true} 配置项强制通过 {@link EncryptionService} AES-256-GCM 加密落库，管理后台仅返回脱敏掩码；</li>
 *     <li>保存后立即刷新内存缓存并通知匹配前缀的运行时监听器实现零重启热生效。</li>
 * </ul>
 */
@Service
public class DynamicConfigService implements RuntimeConfigReader {

    private static final Logger log = LoggerFactory.getLogger(DynamicConfigService.class);

    /** Redis 主机名/IP 格式校验（允许域名、IPv4、IPv6 与 Docker 服务名，严禁空白或控制字符） */
    public static final Pattern SAFE_HOST_PATTERN = Pattern.compile("^[a-zA-Z0-9._:\\-\\[\\]]{1,253}$");

    private static final List<String> CATEGORY_ORDER = List.of(
            "redis", "security", "ai", "router", "rag", "observability", "feature"
    );

    /**
     * 硬编码核心密钥与数据源黑名单（统一规范化为点分隔小写后比对）。
     * 即使被恶意构造为下划线/短横线或大小写变体也一律拦截。
     */
    private static final Set<String> BLACKLISTED_EXACT_KEYS = Set.of(
            "jwt.secret",
            "aes.master.key",
            "aes.legacy.key",
            "app.security.aes.master.key",
            "app.security.aes.legacy.key",
            "db.password",
            "db.url",
            "db.username",
            "eval.internal.token",
            "app.eval.internal.token",
            "admin.emails",
            "app.admin.emails",
            "devknowledge.admin.emails"
    );

    private static final List<String> BLACKLISTED_PREFIXES = List.of(
            "spring.datasource.",
            "spring.flyway.",
            "jwt.",
            "app.security.aes."
    );

    private static final Map<String, ConfigDefinition> DEFINITIONS = buildDefinitions();

    private final RuntimeConfigMapper runtimeConfigMapper;
    private final EncryptionService encryptionService;
    private final Environment environment;

    /** 数据库持久化行缓存（敏感项此处仍保持密文存储，避免常驻明文快照） */
    private final ConcurrentHashMap<String, RuntimeConfig> dbCache = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<PrefixListener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean loadedFromDb = new AtomicBoolean(false);

    @Autowired
    public DynamicConfigService(
            RuntimeConfigMapper runtimeConfigMapper,
            EncryptionService encryptionService,
            Environment environment) {
        this.runtimeConfigMapper = runtimeConfigMapper;
        this.encryptionService = encryptionService;
        this.environment = environment;
    }

    // ==================== 启动加载与强制重载 ====================

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        reloadFromDatabase()
                .doOnError(ex -> log.warn("启动加载动态配置表失败，将使用环境变量/默认配置运行: {}",
                        SensitiveDataSanitizer.sanitize(ex.getMessage())))
                .onErrorComplete()
                .subscribe();
    }

    /**
     * 从数据库重载全部动态配置并触发已注册的变更监听器（在 boundedElastic 执行）。
     */
    public Mono<Void> reloadFromDatabase() {
        return Mono.<Void>fromRunnable(this::reloadFromDatabaseSync)
                .subscribeOn(Schedulers.boundedElastic());
    }

    void reloadFromDatabaseSync() {
        if (runtimeConfigMapper == null) {
            return;
        }
        List<RuntimeConfig> rows = runtimeConfigMapper.selectList(null);
        Set<String> freshKeys = new LinkedHashSet<>();
        if (rows != null) {
            for (RuntimeConfig row : rows) {
                if (row == null || row.getConfigKey() == null || row.getConfigKey().isBlank()) {
                    continue;
                }
                String key = row.getConfigKey().trim();
                if (isBlacklistedKey(key)) {
                    log.warn("忽略数据库中的黑名单配置键: {}", key);
                    continue;
                }
                dbCache.put(key, row);
                freshKeys.add(key);
            }
        }
        // 移除数据库中已被删除的旧键，避免重建期间出现瞬时全空状态
        dbCache.keySet().removeIf(existingKey -> !freshKeys.contains(existingKey));
        loadedFromDb.set(true);
        log.info("已从数据库加载 {} 条动态运行配置", freshKeys.size());
        notifyListeners(null);
    }

    // ==================== RuntimeConfigReader 实现 ====================

    @Override
    public boolean getBoolean(String key, boolean defaultValue) {
        String raw = resolvePlainValue(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(trimmed)) {
            return true;
        }
        if ("false".equals(trimmed)) {
            return false;
        }
        return defaultValue;
    }

    @Override
    public int getInt(String key, int defaultValue) {
        String raw = resolvePlainValue(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    @Override
    public long getLong(String key, long defaultValue) {
        String raw = resolvePlainValue(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    @Override
    public double getDouble(String key, double defaultValue) {
        String raw = resolvePlainValue(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            double parsed = Double.parseDouble(raw.trim());
            return Double.isFinite(parsed) ? parsed : defaultValue;
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    @Override
    public String getString(String key, String defaultValue) {
        String raw = resolvePlainValue(key);
        return raw != null ? raw : defaultValue;
    }

    @Override
    public void registerListener(String prefix, Runnable onChange) {
        if (onChange == null) {
            return;
        }
        String normalizedPrefix = prefix == null ? "" : prefix.trim();
        listeners.add(new PrefixListener(normalizedPrefix, onChange));
    }

    // ==================== 管理后台读写与校验 API ====================

    /**
     * 批量保存动态配置项（全量前置校验 + 敏感项加密 + 立即刷新缓存与监听器）。
     *
     * @return 本次实际变更/写入的配置键集合
     */
    public Mono<Set<String>> updateConfigs(List<RuntimeConfigUpdateRequest.ConfigUpdateEntry> entries, UUID adminUserId) {
        return Mono.fromCallable(() -> updateConfigsSync(entries, adminUserId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    Set<String> updateConfigsSync(List<RuntimeConfigUpdateRequest.ConfigUpdateEntry> entries, UUID adminUserId) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("待更新配置列表不能为空");
        }

        // 1. 全量前置校验（确保非法参数或黑名单键不会产生部分写入）
        List<ValidatedUpdate> validated = new ArrayList<>(entries.size());
        for (RuntimeConfigUpdateRequest.ConfigUpdateEntry entry : entries) {
            if (entry == null || entry.getConfigKey() == null || entry.getConfigKey().isBlank()) {
                throw new IllegalArgumentException("配置键不能为空");
            }
            String key = entry.getConfigKey().trim();
            if (isBlacklistedKey(key)) {
                throw new IllegalArgumentException("禁止通过运行配置中心修改核心密钥或数据源配置: " + key);
            }
            ConfigDefinition def = DEFINITIONS.get(key);
            RuntimeConfig existing = dbCache.get(key);
            if (def == null && existing == null) {
                throw new IllegalArgumentException("不支持的动态运行配置项: " + key);
            }

            boolean isSecret = (def != null && def.secret())
                    || (existing != null && Boolean.TRUE.equals(existing.getIsSecret()));
            String valueType = def != null ? def.valueType()
                    : (existing != null && existing.getValueType() != null ? existing.getValueType() : "STRING");

            if (isSecret) {
                if (Boolean.TRUE.equals(entry.getClearSecret())) {
                    validated.add(new ValidatedUpdate(key, def, existing, true, true, null));
                } else if (entry.getValue() == null || entry.getValue().isBlank()
                        || isUnchangedMaskedSecret(key, entry.getValue())) {
                    // 敏感项未输入新值且未请求清空：保留原已加密凭据
                    continue;
                } else {
                    if (encryptionService == null) {
                        throw new IllegalStateException("EncryptionService 未就绪，无法加密敏感配置: " + key);
                    }
                    String encrypted = encryptionService.encrypt(entry.getValue());
                    validated.add(new ValidatedUpdate(key, def, existing, true, false, encrypted));
                }
            } else {
                String normalizedValue = validateAndNormalizeValue(key, valueType, entry.getValue());
                validated.add(new ValidatedUpdate(key, def, existing, false, false, normalizedValue));
            }
        }

        // 2. 落库并同步更新内存缓存
        Instant now = Instant.now();
        Set<String> updatedKeys = new LinkedHashSet<>();
        for (ValidatedUpdate item : validated) {
            RuntimeConfig entity = new RuntimeConfig();
            entity.setConfigKey(item.key());
            entity.setCategory(item.def() != null ? item.def().category()
                    : (item.existing() != null ? item.existing().getCategory() : "feature"));
            entity.setValueType(item.def() != null ? item.def().valueType()
                    : (item.existing() != null ? item.existing().getValueType() : "STRING"));
            entity.setConfigValue(item.storageValue());
            entity.setIsSecret(item.secret());
            entity.setDescription(item.def() != null ? item.def().description()
                    : (item.existing() != null ? item.existing().getDescription() : ""));
            entity.setUpdatedBy(adminUserId);
            entity.setUpdatedAt(now);

            if (runtimeConfigMapper != null) {
                RuntimeConfig currentInDb = runtimeConfigMapper.selectById(item.key());
                if (currentInDb == null) {
                    runtimeConfigMapper.insert(entity);
                } else {
                    runtimeConfigMapper.updateById(entity);
                }
            }
            dbCache.put(item.key(), entity);
            updatedKeys.add(item.key());
        }

        // 3. 通知匹配前缀监听器立即热生效
        if (!updatedKeys.isEmpty()) {
            notifyListeners(updatedKeys);
        }
        return updatedKeys;
    }

    /**
     * 获取管理后台展示用的配置平铺列表（敏感项已脱敏，绝不返回明文/密文）。
     */
    public List<RuntimeConfigItemResponse> listAdminConfigs() {
        List<RuntimeConfigItemResponse> result = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();

        for (ConfigDefinition def : DEFINITIONS.values()) {
            visited.add(def.key());
            result.add(buildItemResponse(def.key(), def));
        }

        for (String extraKey : dbCache.keySet()) {
            if (!visited.contains(extraKey) && !isBlacklistedKey(extraKey)) {
                result.add(buildItemResponse(extraKey, null));
            }
        }

        return result;
    }

    /**
     * 按预设分类顺序分组返回配置列表。
     */
    public Map<String, List<RuntimeConfigItemResponse>> groupAdminConfigs(List<RuntimeConfigItemResponse> items) {
        Map<String, List<RuntimeConfigItemResponse>> grouped = new LinkedHashMap<>();
        for (String cat : CATEGORY_ORDER) {
            grouped.put(cat, new ArrayList<>());
        }
        for (RuntimeConfigItemResponse item : items) {
            String cat = item.getCategory() != null ? item.getCategory() : "feature";
            grouped.computeIfAbsent(cat, k -> new ArrayList<>()).add(item);
        }
        grouped.entrySet().removeIf(e -> e.getValue().isEmpty());
        return grouped;
    }

    /**
     * 返回核心 .env 只读安全摘要（仅告知是否已配置及禁止热改原因，绝不泄露任何密钥内容）。
     */
    public List<EnvSecuritySummaryItem> getEnvSecuritySummary() {
        boolean dbConfigured = hasEnvValue("spring.datasource.password", "DB_PASSWORD");
        boolean jwtConfigured = hasEnvValue("jwt.secret", "JWT_SECRET");
        boolean aesConfigured = hasEnvValue("app.security.aes-master-key", "AES_MASTER_KEY");
        boolean adminEmailsConfigured = hasEnvValue("app.admin.emails", "DEVKNOWLEDGE_ADMIN_EMAILS");

        return List.of(
                new EnvSecuritySummaryItem(
                        "DB_URL / DB_PASSWORD",
                        "PostgreSQL 数据源凭据",
                        dbConfigured,
                        "应用启动引导与 Flyway 持久化底座，仅支持通过 .env / 环境变量注入，禁止运行期篡改"
                ),
                new EnvSecuritySummaryItem(
                        "JWT_SECRET",
                        "JWT 会话签名密钥",
                        jwtConfigured,
                        "签发与校验全站用户登录凭证，变更会导致所有在线会话失效，严格锁定在服务器环境变量"
                ),
                new EnvSecuritySummaryItem(
                        "AES_MASTER_KEY",
                        "AES-256-GCM 主加密密钥",
                        aesConfigured,
                        "用于加密存储用户 API Key、信封载荷与 Redis 密码，严禁写入数据库或通过后台接口暴露"
                ),
                new EnvSecuritySummaryItem(
                        "DEVKNOWLEDGE_ADMIN_EMAILS",
                        "管理员邮箱白名单",
                        adminEmailsConfigured,
                        "控制开发者后台最高权限准入，强制锁定于服务器环境变量以防范越权提权"
                )
        );
    }

    /**
     * 供内部安全服务（如 Redis 连通性测试复用已存密码）读取解密后的敏感值。
     */
    public String getDecryptedSecret(String key) {
        String plain = resolvePlainValue(key);
        return plain != null ? plain : "";
    }

    /**
     * 判断键名是否命中硬编码安全黑名单（不区分大小写，兼容 _ / - / . 分隔符变体）。
     */
    public static boolean isBlacklistedKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return false;
        }
        String trimmed = rawKey.trim().toLowerCase(Locale.ROOT);
        String dotNormalized = trimmed.replace('_', '.').replace('-', '.');
        if (BLACKLISTED_EXACT_KEYS.contains(trimmed) || BLACKLISTED_EXACT_KEYS.contains(dotNormalized)) {
            return true;
        }
        for (String prefix : BLACKLISTED_PREFIXES) {
            if (trimmed.startsWith(prefix) || dotNormalized.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // ==================== 内部解析、校验与通知 ====================

    private RuntimeConfigItemResponse buildItemResponse(String key, ConfigDefinition def) {
        ResolvedValue resolved = resolveDetailed(key, def);
        RuntimeConfig row = resolved.row();
        boolean isSecret = (def != null && def.secret()) || (row != null && Boolean.TRUE.equals(row.getIsSecret()));

        String displayValue;
        boolean hasValue;
        if (isSecret) {
            if (resolved.plainValue() != null && !resolved.plainValue().isBlank()) {
                displayValue = encryptionService != null ? encryptionService.mask(resolved.plainValue()) : "****";
                hasValue = true;
            } else {
                displayValue = "";
                hasValue = false;
            }
        } else {
            displayValue = resolved.plainValue() != null ? resolved.plainValue() : "";
            hasValue = !displayValue.isBlank();
        }

        return RuntimeConfigItemResponse.builder()
                .configKey(key)
                .category(def != null ? def.category() : (row != null ? row.getCategory() : "feature"))
                .valueType(def != null ? def.valueType() : (row != null ? row.getValueType() : "STRING"))
                .value(displayValue)
                .secret(isSecret)
                .hasValue(hasValue)
                .description(row != null && row.getDescription() != null && !row.getDescription().isBlank()
                        ? row.getDescription()
                        : (def != null ? def.description() : ""))
                .defaultValue(isSecret ? "" : (def != null ? def.seedDefault() : ""))
                .source(resolved.source())
                .updatedBy(row != null ? row.getUpdatedBy() : null)
                .updatedAt(row != null ? row.getUpdatedAt() : null)
                .build();
    }

    private String resolvePlainValue(String key) {
        if (key == null || key.isBlank() || isBlacklistedKey(key)) {
            return null;
        }
        String trimmedKey = key.trim();
        return resolveDetailed(trimmedKey, DEFINITIONS.get(trimmedKey)).plainValue();
    }

    private ResolvedValue resolveDetailed(String key, ConfigDefinition def) {
        RuntimeConfig row = dbCache.get(key);
        boolean isSecret = (def != null && def.secret()) || (row != null && Boolean.TRUE.equals(row.getIsSecret()));

        if (row != null && row.getConfigValue() != null) {
            if (isSecret) {
                if (!row.getConfigValue().isBlank()) {
                    String decrypted = decryptSafely(key, row.getConfigValue());
                    if (decrypted != null) {
                        return new ResolvedValue(decrypted, "DB", row);
                    }
                }
            } else {
                // 若数据库行仅为 V31 初始种子（updated_by 为空且值等于种子默认），而部署环境变量显式设置了覆盖值，则尊重环境变量以免升级 V31 覆盖现有 .env
                if (row.getUpdatedBy() == null && def != null
                        && Objects.equals(row.getConfigValue(), def.seedDefault())) {
                    String explicitEnv = readExplicitEnvVar(def.envVarName());
                    if (explicitEnv != null) {
                        return new ResolvedValue(explicitEnv, "ENV", row);
                    }
                }
                String source = (row.getUpdatedBy() != null
                        || (def != null && !Objects.equals(row.getConfigValue(), def.seedDefault())))
                        ? "DB"
                        : "DEFAULT";
                return new ResolvedValue(row.getConfigValue(), source, row);
            }
        }

        // 回退至 Spring Environment / .env
        if (def != null) {
            String explicitEnv = readExplicitEnvVar(def.envVarName());
            if (explicitEnv != null) {
                return new ResolvedValue(explicitEnv, "ENV", row);
            }
            if (environment != null && def.envProperty() != null && !def.envProperty().isBlank()) {
                String propVal = environment.getProperty(def.envProperty());
                if (propVal != null && (!isSecret || !propVal.isBlank())) {
                    String source = isSecret
                            ? "ENV"
                            : (!Objects.equals(propVal, def.seedDefault()) ? "ENV" : "DEFAULT");
                    return new ResolvedValue(propVal, source, row);
                }
            }
            return new ResolvedValue(isSecret ? null : def.seedDefault(), "DEFAULT", row);
        }

        if (environment != null) {
            String directProp = environment.getProperty(key);
            if (directProp != null) {
                return new ResolvedValue(directProp, "ENV", row);
            }
        }
        return new ResolvedValue(null, "DEFAULT", row);
    }

    private String readExplicitEnvVar(String envVarName) {
        if (environment == null || envVarName == null || envVarName.isBlank()) {
            return null;
        }
        String val = environment.getProperty(envVarName);
        return (val != null && !val.isBlank()) ? val.trim() : null;
    }

    private boolean hasEnvValue(String springProp, String envVarName) {
        if (environment == null) {
            return false;
        }
        String v1 = environment.getProperty(springProp);
        if (v1 != null && !v1.isBlank()) {
            return true;
        }
        String v2 = environment.getProperty(envVarName);
        return v2 != null && !v2.isBlank();
    }

    private String decryptSafely(String key, String cipherText) {
        if (encryptionService == null) {
            log.warn("无法解密敏感配置（EncryptionService 不可用）: key={}", key);
            return null;
        }
        try {
            return encryptionService.decrypt(cipherText);
        } catch (RuntimeException ex) {
            log.warn("敏感配置解密失败，已忽略密文并回退默认: key={}, err={}",
                    key, SensitiveDataSanitizer.sanitize(ex.getMessage()));
            return null;
        }
    }

    private boolean isUnchangedMaskedSecret(String key, String incomingValue) {
        if (incomingValue == null || !incomingValue.contains("****")) {
            return false;
        }
        String currentPlain = resolvePlainValue(key);
        if (currentPlain == null || currentPlain.isBlank() || encryptionService == null) {
            return "****".equals(incomingValue.trim());
        }
        return incomingValue.trim().equals(encryptionService.mask(currentPlain));
    }

    private String validateAndNormalizeValue(String key, String valueType, String rawValue) {
        String safe = rawValue == null ? "" : rawValue.trim();
        String type = valueType == null ? "STRING" : valueType.trim().toUpperCase(Locale.ROOT);

        return switch (type) {
            case "BOOLEAN" -> {
                if (!"true".equalsIgnoreCase(safe) && !"false".equalsIgnoreCase(safe)) {
                    throw new IllegalArgumentException("配置项 " + key + " 须为布尔值 true 或 false");
                }
                yield safe.toLowerCase(Locale.ROOT);
            }
            case "INT" -> {
                int parsed;
                try {
                    parsed = Integer.parseInt(safe);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("配置项 " + key + " 须为合法整数");
                }
                validateIntRange(key, parsed);
                yield String.valueOf(parsed);
            }
            case "LONG" -> {
                long parsed;
                try {
                    parsed = Long.parseLong(safe);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("配置项 " + key + " 须为合法长整数");
                }
                yield String.valueOf(parsed);
            }
            case "DOUBLE" -> {
                double parsed;
                try {
                    parsed = Double.parseDouble(safe);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("配置项 " + key + " 须为合法浮点数");
                }
                if (!Double.isFinite(parsed)) {
                    throw new IllegalArgumentException("配置项 " + key + " 须为有限数值");
                }
                if (("rag.bm25_weight".equals(key) || "rag.vector_weight".equals(key))
                        && (parsed < 0.0 || parsed > 10.0)) {
                    throw new IllegalArgumentException("配置项 " + key + " 须在 0.0 至 10.0 之间");
                }
                yield String.valueOf(parsed);
            }
            default -> {
                if ("redis.host".equals(key)) {
                    if (safe.isEmpty() || !SAFE_HOST_PATTERN.matcher(safe).matches()) {
                        throw new IllegalArgumentException("Redis 主机地址格式无效，仅允许域名、IPv4 或 IPv6 地址");
                    }
                }
                if (safe.length() > 2000) {
                    throw new IllegalArgumentException("配置项 " + key + " 长度不能超过 2000 字符");
                }
                yield safe;
            }
        };
    }

    private void validateIntRange(String key, int value) {
        switch (key) {
            case "redis.port" -> requireRange(key, value, 1, 65535);
            case "redis.database" -> requireRange(key, value, 0, 15);
            case "redis.timeout_ms" -> requireRange(key, value, 200, 30000);
            case "ai.stream_idle_timeout_seconds" -> requireRange(key, value, 5, 600);
            case "router.llm_timeout_ms" -> requireRange(key, value, 500, 120000);
            case "observability.trace_retention_days" -> requireRange(key, value, 1, 365);
            case "lucky_wheel.max_spins_per_ip_per_day" -> requireRange(key, value, 1, 1000);
            default -> {
                // 其他整型项不设额外边界
            }
        }
    }

    private static void requireRange(String key, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException("配置项 " + key + " 须在 " + min + " 至 " + max + " 之间");
        }
    }

    private void notifyListeners(Set<String> updatedKeys) {
        Set<Runnable> invoked = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (PrefixListener listener : listeners) {
            if (!matchesAny(listener.prefix(), updatedKeys)) {
                continue;
            }
            if (!invoked.add(listener.onChange())) {
                continue;
            }
            try {
                listener.onChange().run();
            } catch (Exception ex) {
                log.warn("触发动态配置变更监听器失败: prefix={}, err={}",
                        listener.prefix(), SensitiveDataSanitizer.sanitize(ex.getMessage()));
            }
        }
    }

    private static boolean matchesAny(String prefix, Set<String> updatedKeys) {
        if (updatedKeys == null || prefix == null || prefix.isEmpty()) {
            return true;
        }
        for (String key : updatedKeys) {
            if (key != null && key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // ==================== 静态配置目录与值对象 ====================

    public record EnvSecuritySummaryItem(
            String key,
            String label,
            boolean configured,
            String reason
    ) {
    }

    private record PrefixListener(String prefix, Runnable onChange) {
    }

    private record ResolvedValue(String plainValue, String source, RuntimeConfig row) {
    }

    private record ValidatedUpdate(
            String key,
            ConfigDefinition def,
            RuntimeConfig existing,
            boolean secret,
            boolean cleared,
            String storageValue
    ) {
    }

    private record ConfigDefinition(
            String key,
            String category,
            String valueType,
            boolean secret,
            String envProperty,
            String envVarName,
            String seedDefault,
            String description
    ) {
    }

    private static Map<String, ConfigDefinition> buildDefinitions() {
        Map<String, ConfigDefinition> map = new LinkedHashMap<>();
        register(map, "redis.enabled", "redis", "BOOLEAN", false,
                "app.redis.enabled", "REDIS_ENABLED", "false",
                "是否启用 Redis L2 缓存与分布式锁（支持后台热切换）");
        register(map, "redis.host", "redis", "STRING", false,
                "app.redis.host", "REDIS_HOST", "127.0.0.1",
                "Redis 服务主机地址");
        register(map, "redis.port", "redis", "INT", false,
                "app.redis.port", "REDIS_PORT", "6379",
                "Redis 服务端口");
        register(map, "redis.password", "redis", "STRING", true,
                "app.redis.password", "REDIS_PASSWORD", "",
                "Redis 认证密码（AES-256-GCM 密文存储）");
        register(map, "redis.database", "redis", "INT", false,
                "app.redis.database", "REDIS_DATABASE", "0",
                "Redis 逻辑库编号");
        register(map, "redis.timeout_ms", "redis", "INT", false,
                "app.redis.timeout-ms", "REDIS_TIMEOUT_MS", "2000",
                "Redis 命令超时时间（毫秒）");

        register(map, "security.trust_forwarded_headers", "security", "BOOLEAN", false,
                "app.security.trust-forwarded-headers", "TRUST_FORWARDED_HEADERS", "false",
                "是否信任反向代理透传的客户端 IP 请求头");
        register(map, "security.outbound_allow_fake_ip", "security", "BOOLEAN", false,
                "app.security.outbound-allow-fake-ip", "OUTBOUND_ALLOW_FAKE_IP", "false",
                "出站 URL 校验是否放行本地代理 Fake-IP 网段（198.18.0.0/15）");
        register(map, "security.outbound_allowed_hosts", "security", "STRING", false,
                "app.security.outbound-allowed-hosts", "OUTBOUND_ALLOWED_HOSTS", "",
                "出站 URL 额外白名单主机（逗号分隔）");

        register(map, "ai.stream_idle_timeout_seconds", "ai", "INT", false,
                "app.ai.stream-idle-timeout-seconds", "AI_STREAM_IDLE_TIMEOUT_SECONDS", "45",
                "AI 流式输出空闲超时时间（秒）");

        register(map, "router.fast_model", "router", "STRING", false,
                "app.router.fast-model", "ROUTER_FAST_MODEL", "",
                "意图路由 L3 快速模型覆盖名（留空使用默认）");
        register(map, "router.llm_timeout_ms", "router", "INT", false,
                "app.router.llm-timeout-ms", "ROUTER_LLM_TIMEOUT_MS", "8000",
                "意图路由与查询改写 LLM 超时时间（毫秒）");

        register(map, "rag.bm25_weight", "rag", "DOUBLE", false,
                "app.rag.rrf.bm25-weight", "RAG_RRF_BM25_WEIGHT", "1.0",
                "混合检索 RRF 中 BM25 通道权重");
        register(map, "rag.vector_weight", "rag", "DOUBLE", false,
                "app.rag.rrf.vector-weight", "RAG_RRF_VECTOR_WEIGHT", "1.0",
                "混合检索 RRF 中向量通道权重");

        register(map, "observability.trace_retention_days", "observability", "INT", false,
                "observability.trace-retention-days", "OBSERVABILITY_TRACE_RETENTION_DAYS", "14",
                "请求链路追踪保留天数");
        register(map, "eval.weak_signal_capture_enabled", "observability", "BOOLEAN", false,
                "app.eval.weak-signal-capture-enabled", "EVAL_WEAK_SIGNAL_CAPTURE_ENABLED", "true",
                "是否自动采集线上弱信号进入评测收件箱");

        register(map, "feature.support_chat.enabled", "feature", "BOOLEAN", false,
                "app.feature.support-chat.enabled", "FEATURE_SUPPORT_CHAT_ENABLED", "true",
                "是否开启站内开发者实时聊天入口");
        register(map, "feature.inbox.enabled", "feature", "BOOLEAN", false,
                "app.feature.inbox.enabled", "FEATURE_INBOX_ENABLED", "true",
                "是否开启开发者信封收件箱");
        register(map, "feature.lucky_wheel.enabled", "feature", "BOOLEAN", false,
                "app.feature.lucky-wheel.enabled", "FEATURE_LUCKY_WHEEL_ENABLED", "true",
                "是否开启新人幸运大转盘活动");
        register(map, "lucky_wheel.only_new_users", "feature", "BOOLEAN", false,
                "app.lucky-wheel.only-new-users", "LUCKY_WHEEL_ONLY_NEW_USERS", "false",
                "是否仅限新注册用户参与幸运大转盘");
        register(map, "lucky_wheel.max_spins_per_ip_per_day", "feature", "INT", false,
                "app.lucky-wheel.max-spins-per-ip-per-day", "LUCKY_WHEEL_MAX_SPINS_PER_IP_PER_DAY", "10",
                "单个 IP 每日允许的最大抽奖次数");

        return Collections.unmodifiableMap(map);
    }

    private static void register(
            Map<String, ConfigDefinition> map,
            String key,
            String category,
            String valueType,
            boolean secret,
            String envProperty,
            String envVarName,
            String seedDefault,
            String description) {
        map.put(key, new ConfigDefinition(key, category, valueType, secret, envProperty, envVarName, seedDefault, description));
    }
}
