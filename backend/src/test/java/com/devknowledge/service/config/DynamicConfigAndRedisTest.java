package com.devknowledge.service.config;

import com.devknowledge.controller.AdminConfigController;
import com.devknowledge.controller.RuntimeFeatureController;
import com.devknowledge.dto.PublicFeatureFlagsResponse;
import com.devknowledge.dto.RedisRuntimeStatusResponse;
import com.devknowledge.dto.RedisTestRequest;
import com.devknowledge.dto.RuntimeConfigItemResponse;
import com.devknowledge.dto.RuntimeConfigUpdateRequest;
import com.devknowledge.dto.RuntimeConfigUpdateRequest.ConfigUpdateEntry;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.EvalBadcaseInboxMapper;
import com.devknowledge.mapper.RuntimeConfigMapper;
import com.devknowledge.model.RuntimeConfig;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.AdminHousekeepingService;
import com.devknowledge.service.EvalBadcaseService;
import com.devknowledge.service.QueryRewriterService;
import com.devknowledge.service.RrfRanker;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.ai.OpenAiCompatibleAdapter;
import com.devknowledge.service.redis.DynamicRedisManager;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.redis.RedisStreamQueue;
import com.devknowledge.service.router.LlmStructuredRouter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DynamicConfigAndRedisTest - 动态运行配置中心、黑名单加密、服务热刷新与 Redis 热切换")
class DynamicConfigAndRedisTest {

    private static final String TEST_AES_KEY = "unit-test-aes-master-key-32chars!!";

    private RuntimeConfigMapper runtimeConfigMapper;
    private Map<String, RuntimeConfig> inMemoryTable;
    private EncryptionService encryptionService;
    private MockEnvironment environment;
    private DynamicConfigService configService;
    private UUID adminId;

    @BeforeEach
    void setUp() {
        inMemoryTable = new ConcurrentHashMap<>();
        runtimeConfigMapper = mock(RuntimeConfigMapper.class);
        when(runtimeConfigMapper.selectList(null)).thenAnswer(inv -> new ArrayList<>(inMemoryTable.values()));
        when(runtimeConfigMapper.selectById(any(String.class))).thenAnswer(inv -> inMemoryTable.get(inv.getArgument(0)));
        when(runtimeConfigMapper.insert(any(RuntimeConfig.class))).thenAnswer(inv -> {
            RuntimeConfig entity = inv.getArgument(0);
            inMemoryTable.put(entity.getConfigKey(), entity);
            return 1;
        });
        when(runtimeConfigMapper.updateById(any(RuntimeConfig.class))).thenAnswer(inv -> {
            RuntimeConfig entity = inv.getArgument(0);
            inMemoryTable.put(entity.getConfigKey(), entity);
            return 1;
        });

        encryptionService = new EncryptionService(TEST_AES_KEY);
        environment = new MockEnvironment()
                .withProperty("DB_PASSWORD", "env-db-pass")
                .withProperty("JWT_SECRET", "env-jwt-secret")
                .withProperty("AES_MASTER_KEY", TEST_AES_KEY)
                .withProperty("DEVKNOWLEDGE_ADMIN_EMAILS", "admin@example.com");
        configService = new DynamicConfigService(runtimeConfigMapper, encryptionService, environment);
        adminId = UUID.randomUUID();
    }

    // ==================== 1. 黑名单、加解密脱敏与配置热生效 ====================

    @Nested
    @DisplayName("DynamicConfigService 安全黑名单、密文存储与监听通知")
    class DynamicConfigServiceTests {

        @Test
        @DisplayName("硬编码核心密钥黑名单拦截 jwt.secret / aes_master_key / db_password / spring.datasource.*")
        void blacklistRejectsCoreSecrets() {
            List<String> forbiddenKeys = List.of(
                    "jwt.secret",
                    "JWT_SECRET",
                    "aes_master_key",
                    "app.security.aes-master-key",
                    "db_password",
                    "spring.datasource.url",
                    "spring.datasource.password",
                    "spring.flyway.clean-disabled"
            );

            for (String forbidden : forbiddenKeys) {
                assertThat(DynamicConfigService.isBlacklistedKey(forbidden))
                        .as("黑名单应识别: %s", forbidden)
                        .isTrue();
                assertThatThrownBy(() -> configService.updateConfigs(
                        List.of(new ConfigUpdateEntry(forbidden, "hacked")), adminId).block())
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("禁止");
            }
            verify(runtimeConfigMapper, never()).insert(any(RuntimeConfig.class));
            verify(runtimeConfigMapper, never()).updateById(any(RuntimeConfig.class));
        }

        @Test
        @DisplayName("敏感配置（redis.password）AES-256-GCM 密文落库、列表脱敏、留空保留原密码、显式清空可清除")
        void secretConfigEncryptsMasksPreservesAndClears() {
            // 1. 首次写入明文密码 -> DB 存密文、内部解密一致、后台列表仅见掩码
            configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("redis.password", "s3cr3t-redis-pass-2026")), adminId).block();

            RuntimeConfig stored = inMemoryTable.get("redis.password");
            assertThat(stored).isNotNull();
            assertThat(stored.getConfigValue()).isNotEqualTo("s3cr3t-redis-pass-2026");
            assertThat(encryptionService.decrypt(stored.getConfigValue())).isEqualTo("s3cr3t-redis-pass-2026");
            assertThat(configService.getDecryptedSecret("redis.password")).isEqualTo("s3cr3t-redis-pass-2026");

            RuntimeConfigItemResponse item = configService.listAdminConfigs().stream()
                    .filter(i -> "redis.password".equals(i.getConfigKey()))
                    .findFirst().orElseThrow();
            assertThat(item.isSecret()).isTrue();
            assertThat(item.isHasValue()).isTrue();
            assertThat(item.getValue()).isEqualTo(encryptionService.mask("s3cr3t-redis-pass-2026"));
            assertThat(item.getValue()).doesNotContain("s3cr3t-redis-pass-2026");

            // 2. 留空或传掩码保存 -> 保留已有密文不被覆盖
            String oldCipher = stored.getConfigValue();
            configService.updateConfigs(List.of(
                    new ConfigUpdateEntry("redis.password", ""),
                    new ConfigUpdateEntry("redis.host", "10.0.0.8")
            ), adminId).block();
            assertThat(inMemoryTable.get("redis.password").getConfigValue()).isEqualTo(oldCipher);
            assertThat(configService.getString("redis.host", "")).isEqualTo("10.0.0.8");

            // 3. clearSecret=true -> 显式清空密码
            configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("redis.password", null, true)), adminId).block();
            assertThat(inMemoryTable.get("redis.password").getConfigValue()).isNull();
            assertThat(configService.getDecryptedSecret("redis.password")).isEmpty();
        }

        @Test
        @DisplayName("启动加载 DB 覆盖并尊重未修改 V31 种子下的显式环境变量，管理员保存后 DB 覆盖生效")
        void startupReloadAndEnvFallbackPrecedence() {
            environment.withProperty("OUTBOUND_ALLOW_FAKE_IP", "true");

            RuntimeConfig seedRow = new RuntimeConfig();
            seedRow.setConfigKey("security.outbound_allow_fake_ip");
            seedRow.setCategory("security");
            seedRow.setValueType("BOOLEAN");
            seedRow.setConfigValue("false");
            seedRow.setIsSecret(false);
            seedRow.setUpdatedBy(null);
            seedRow.setUpdatedAt(Instant.now());
            inMemoryTable.put(seedRow.getConfigKey(), seedRow);

            // 未经管理员编辑的种子行不覆盖显式环境变量
            configService.reloadFromDatabase().block();
            assertThat(configService.getBoolean("security.outbound_allow_fake_ip", false)).isTrue();

            // 管理员显式修改保存后，DB 值优先于环境变量
            configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("security.outbound_allow_fake_ip", "false")), adminId).block();
            assertThat(configService.getBoolean("security.outbound_allow_fake_ip", true)).isFalse();

            // B4: security.trust_forwarded_headers 默认值应为 false，与 application.yml 保持一致
            assertThat(configService.getBoolean("security.trust_forwarded_headers", true)).isFalse();
        }

        @Test
        @DisplayName("参数范围校验与前缀监听器精准触发，且 envSecurity 摘要不暴露密钥明文")
        void validationAndTargetedListenerNotification() {
            AtomicInteger aiHits = new AtomicInteger(0);
            AtomicInteger ragHits = new AtomicInteger(0);
            configService.registerListener("ai.", aiHits::incrementAndGet);
            configService.registerListener("rag.", ragHits::incrementAndGet);

            // 非法值整批拦截
            assertThatThrownBy(() -> configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("redis.port", "70000")), adminId).block())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("redis.host", "bad host/path")), adminId).block())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("rag.bm25_weight", "-0.5")), adminId).block())
                    .isInstanceOf(IllegalArgumentException.class);

            // 仅更新 ai.* -> 仅触发 ai. 监听器
            Set<String> updated = configService.updateConfigs(
                    List.of(new ConfigUpdateEntry("ai.stream_idle_timeout_seconds", "90")), adminId).block();
            assertThat(updated).containsExactly("ai.stream_idle_timeout_seconds");
            assertThat(aiHits.get()).isEqualTo(1);
            assertThat(ragHits.get()).isZero();

            // envSecurity 仅含布尔配置状态，不含真实凭据值
            List<DynamicConfigService.EnvSecuritySummaryItem> summary = configService.getEnvSecuritySummary();
            assertThat(summary).hasSize(4);
            assertThat(summary).allSatisfy(item -> {
                assertThat(item.configured()).isTrue();
                assertThat(item.reason()).doesNotContain("env-db-pass").doesNotContain("env-jwt-secret");
            });
        }
    }

    // ==================== 2. 7 个业务服务的热配置接线验证 ====================

    @Nested
    @DisplayName("业务服务动态配置热刷新（保留原构造器兼容）")
    class WiredServicesHotReloadTests {

        @Test
        @DisplayName("7 个接线服务在运行时配置更新后立即生效，且无 configReader 时保持原有默认行为")
        void allSevenServicesRefreshDynamicallyOnUpdate() {
            OutboundUrlValidator validator = new OutboundUrlValidator("", false);
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(validator, 45L);
            LlmStructuredRouter router = new LlmStructuredRouter(
                    null, null, null, new TokenCounterService(), new ObjectMapper(), "", 30000L);
            QueryRewriterService rewriter = new QueryRewriterService(
                    null, null, new TokenCounterService(), "");
            EvalBadcaseService evalService = new EvalBadcaseService(
                    mock(EvalBadcaseInboxMapper.class), mock(DemoMapper.class), true);
            AdminHousekeepingService.HousekeepingMapper hkMapper = mock(AdminHousekeepingService.HousekeepingMapper.class);
            AdminHousekeepingService housekeeping = new AdminHousekeepingService(hkMapper);
            RrfRanker rrfRanker = new RrfRanker(1.0, 1.0);

            // 未注入 configReader 时均按默认构造参数工作
            assertThat(validator.isAllowFakeIp()).isFalse();
            assertThat(adapter.getStreamChunkIdleTimeout()).isEqualTo(Duration.ofSeconds(45));
            assertThat(housekeeping.getEffectiveRetentionDays()).isEqualTo(14);

            // 注入动态配置中心
            validator.setRuntimeConfigReader(configService);
            adapter.setRuntimeConfigReader(configService);
            router.setRuntimeConfigReader(configService);
            rewriter.setRuntimeConfigReader(configService);
            evalService.setRuntimeConfigReader(configService);
            housekeeping.setRuntimeConfigReader(configService);
            rrfRanker.setRuntimeConfigReader(configService);

            // 批量热更新全部 7 组参数
            configService.updateConfigs(List.of(
                    new ConfigUpdateEntry("security.outbound_allow_fake_ip", "true"),
                    new ConfigUpdateEntry("security.outbound_allowed_hosts", "ollama.local,127.0.0.1"),
                    new ConfigUpdateEntry("ai.stream_idle_timeout_seconds", "120"),
                    new ConfigUpdateEntry("router.fast_model", "deepseek-chat"),
                    new ConfigUpdateEntry("router.llm_timeout_ms", "6500"),
                    new ConfigUpdateEntry("eval.weak_signal_capture_enabled", "false"),
                    new ConfigUpdateEntry("observability.trace_retention_days", "30"),
                    new ConfigUpdateEntry("rag.bm25_weight", "1.6"),
                    new ConfigUpdateEntry("rag.vector_weight", "0.8")
            ), adminId).block();

            assertThat(validator.isAllowFakeIp()).isTrue();
            assertThat(validator.getAllowedHosts()).containsExactlyInAnyOrder("ollama.local", "127.0.0.1");
            assertThat(adapter.getStreamChunkIdleTimeout()).isEqualTo(Duration.ofSeconds(120));
            assertThat(router.getFastModel()).isEqualTo("deepseek-chat");
            assertThat(router.getLlmTimeoutMs()).isEqualTo(6500L);
            assertThat(rewriter.getFastModel()).isEqualTo("deepseek-chat");
            assertThat(rewriter.getRewriteTimeout()).isEqualTo(Duration.ofMillis(6500));
            assertThat(evalService.isWeakSignalCaptureEnabled()).isFalse();
            assertThat(housekeeping.getEffectiveRetentionDays()).isEqualTo(30);
            assertThat(rrfRanker.getDefaultBm25Weight()).isEqualTo(1.6);
            assertThat(rrfRanker.getDefaultVectorWeight()).isEqualTo(0.8);

            // 验证 housekeeping 执行清理时使用热更新后的 30 天
            housekeeping.cleanupExpiredTraces();
            verify(hkMapper, times(1)).deleteExpiredTraces(30);
            verify(hkMapper, times(1)).deleteExpiredSpans(30);
        }
    }

    // ==================== 3. DynamicRedisManager 热启停、重连与锁跨界兜底 ====================

    @Nested
    @DisplayName("DynamicRedisManager 热切换、PING 探活销毁与 ReactiveCacheClient 跨界锁释放")
    class DynamicRedisHotSwitchTests {

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("支持热开启 -> 热重配（销毁旧工厂）-> 跨界本地锁释放 -> 热关闭回退本地降级")
        void hotEnableReconfigureUnlockFallbackAndDisable() {
            ObjectMapper om = new ObjectMapper().findAndRegisterModules();
            ReactiveCacheClient cacheClient = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, om);
            RedisStreamQueue streamQueue = new RedisStreamQueue((ReactiveStringRedisTemplate) null, om);

            List<LettuceConnectionFactory> createdFactories = new ArrayList<>();
            List<ReactiveStringRedisTemplate> createdTemplates = new ArrayList<>();

            DynamicRedisManager manager = DynamicRedisManager.createForTest(
                    cacheClient,
                    streamQueue,
                    configService,
                    null,
                    null,
                    spec -> {
                        LettuceConnectionFactory f = mock(LettuceConnectionFactory.class);
                        createdFactories.add(f);
                        return f;
                    },
                    (factory, timeout) -> Mono.just("PONG"),
                    factory -> {
                        ReactiveStringRedisTemplate tpl = mock(ReactiveStringRedisTemplate.class);
                        when(tpl.execute(any(RedisScript.class), anyList(), anyList())).thenReturn(Flux.just(0L));
                        createdTemplates.add(tpl);
                        return tpl;
                    }
            );

            // 初始本地降级模式，先在本地获取一把锁
            assertThat(manager.getStatus().isActive()).isFalse();
            assertThat(manager.getStatus().getMode()).isEqualTo(DynamicRedisManager.MODE_LOCAL_FALLBACK);
            assertThat(cacheClient.isRedisEnabled()).isFalse();
            assertThat(streamQueue.isRedisEnabled()).isFalse();
            assertThat(cacheClient.tryLock("hot-switch-lock", "owner-local", Duration.ofSeconds(30)).block()).isTrue();

            // 1. 热开启 Redis
            configService.updateConfigs(List.of(
                    new ConfigUpdateEntry("redis.enabled", "true"),
                    new ConfigUpdateEntry("redis.host", "127.0.0.1"),
                    new ConfigUpdateEntry("redis.port", "6379")
            ), adminId).block();
            RedisRuntimeStatusResponse statusOn = manager.awaitPendingSwitch().block();

            assertThat(statusOn).isNotNull();
            assertThat(statusOn.isActive()).isTrue();
            assertThat(statusOn.getMode()).isEqualTo(DynamicRedisManager.MODE_REDIS);
            assertThat(statusOn.getLastError()).isNull();
            assertThat(cacheClient.isRedisEnabled()).isTrue();
            assertThat(streamQueue.isRedisEnabled()).isTrue();
            assertThat(createdFactories).hasSize(1);

            // 热切换后释放先前在本地获得的锁：Redis 返回 0L 时兜底清理本地锁并返回 true
            assertThat(cacheClient.unlock("hot-switch-lock", "owner-local").block()).isTrue();
            assertThat(cacheClient.unlock("hot-switch-lock", "owner-local").block()).isFalse();

            // 2. 修改 Redis 端口触发热重连 -> 创建新工厂并销毁旧工厂
            configService.updateConfigs(List.of(
                    new ConfigUpdateEntry("redis.port", "6380")
            ), adminId).block();
            RedisRuntimeStatusResponse statusReconfigured = manager.awaitPendingSwitch().block();

            assertThat(statusReconfigured.isActive()).isTrue();
            assertThat(statusReconfigured.getPort()).isEqualTo(6380);
            assertThat(createdFactories).hasSize(2);
            verify(createdFactories.get(0), times(1)).destroy();
            verify(createdFactories.get(1), never()).destroy();

            // 3. 热关闭 Redis -> 回退本地降级并销毁当前自有工厂
            configService.updateConfigs(List.of(
                    new ConfigUpdateEntry("redis.enabled", "false")
            ), adminId).block();
            RedisRuntimeStatusResponse statusOff = manager.awaitPendingSwitch().block();

            assertThat(statusOff.isActive()).isFalse();
            assertThat(statusOff.getMode()).isEqualTo(DynamicRedisManager.MODE_LOCAL_FALLBACK);
            assertThat(cacheClient.isRedisEnabled()).isFalse();
            assertThat(streamQueue.isRedisEnabled()).isFalse();
            verify(createdFactories.get(1), times(1)).destroy();
        }

        @Test
        @DisplayName("热启用 PING 失败时销毁临时工厂、保持本地降级并记录脱敏错误；testConnection 用完即毁")
        void pingFailureCleansUpAndTestConnectionAlwaysDestroys() {
            ObjectMapper om = new ObjectMapper().findAndRegisterModules();
            ReactiveCacheClient cacheClient = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, om);
            RedisStreamQueue streamQueue = new RedisStreamQueue((ReactiveStringRedisTemplate) null, om);

            List<LettuceConnectionFactory> created = new ArrayList<>();
            DynamicRedisManager manager = DynamicRedisManager.createForTest(
                    cacheClient,
                    streamQueue,
                    configService,
                    null,
                    null,
                    spec -> {
                        LettuceConnectionFactory f = mock(LettuceConnectionFactory.class);
                        created.add(f);
                        return f;
                    },
                    (factory, timeout) -> Mono.error(new RuntimeException("Connection refused: 127.0.0.1:6399")),
                    factory -> mock(ReactiveStringRedisTemplate.class)
            );

            // testConnection 失败仍必调 destroy()
            DynamicRedisManager.RedisTestResult testRes =
                    manager.testConnection("127.0.0.1", 6399, "pwd", 0, 1500).block();
            assertThat(testRes).isNotNull();
            assertThat(testRes.success()).isFalse();
            assertThat(testRes.message()).contains("Connection refused");
            assertThat(created).hasSize(1);
            verify(created.get(0), times(1)).destroy();

            // 热启用连接失败：保持 LOCAL_FALLBACK、记录 lastError 且销毁新工厂
            configService.updateConfigs(List.of(
                    new ConfigUpdateEntry("redis.enabled", "true"),
                    new ConfigUpdateEntry("redis.port", "6399")
            ), adminId).block();
            RedisRuntimeStatusResponse status = manager.awaitPendingSwitch().block();
            assertThat(status.isActive()).isFalse();
            assertThat(status.getMode()).isEqualTo(DynamicRedisManager.MODE_LOCAL_FALLBACK);
            assertThat(status.getLastError()).contains("Connection refused");
            assertThat(cacheClient.isRedisEnabled()).isFalse();
            assertThat(created).hasSize(2);
            verify(created.get(1), times(1)).destroy();
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("B9：updateRedisTemplate 切换清空 L1 缓存；get L2 命中回填 L1 按 Redis getExpire 限幅 TTL")
        void updateRedisTemplateInvalidatesL1AndL2BackfillRespectsRemainingTtl() throws Exception {
            ObjectMapper om = new ObjectMapper().findAndRegisterModules();
            ReactiveCacheClient cacheClient = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, om);

            // 1. 本地写入 L1 后切换 Redis 模板 -> 立即清空 L1 防残留旧数据
            cacheClient.put("k-stale", "local-val", Duration.ofMinutes(5)).block();
            assertThat(cacheClient.get("k-stale", String.class).block()).isEqualTo("local-val");

            ReactiveStringRedisTemplate redis1 = mock(ReactiveStringRedisTemplate.class);
            ReactiveValueOperations<String, String> valueOps1 = mock(ReactiveValueOperations.class);
            when(redis1.opsForValue()).thenReturn(valueOps1);
            when(valueOps1.get("dk:cache:k-stale")).thenReturn(Mono.empty());

            cacheClient.updateRedisTemplate(redis1);
            assertThat(cacheClient.get("k-stale", String.class).block()).isNull();

            // 2. L2 命中时通过 getExpire 限制 L1 回填 TTL 不超过剩余生存时间（120ms）
            when(valueOps1.get("dk:cache:short-ticket"))
                    .thenReturn(Mono.just("\"ticket-payload\""))
                    .thenReturn(Mono.empty());
            when(redis1.getExpire("dk:cache:short-ticket"))
                    .thenReturn(Mono.just(Duration.ofMillis(120)));

            String firstRead = cacheClient.get("short-ticket", String.class).block();
            assertThat(firstRead).isEqualTo("ticket-payload");
            // 立即再读命中 L1，不触发第二次 Redis 读取
            String immediateRead = cacheClient.get("short-ticket", String.class).block();
            assertThat(immediateRead).isEqualTo("ticket-payload");
            verify(valueOps1, times(1)).get("dk:cache:short-ticket");

            // 超过 120ms 后 L1 过期，再次读取回查 L2（而非停留 10 分钟）
            Thread.sleep(170);
            String afterExpiry = cacheClient.get("short-ticket", String.class).block();
            assertThat(afterExpiry).isNull();
            verify(valueOps1, times(2)).get("dk:cache:short-ticket");

            // 3. 切回 null 时同样立即清空 L1
            when(valueOps1.set(any(), any(), any(Duration.class))).thenReturn(Mono.just(true));
            cacheClient.put("k-redis", "v", Duration.ofMinutes(5)).block();
            cacheClient.updateRedisTemplate(null);
            assertThat(cacheClient.get("k-redis", String.class).block()).isNull();
        }
    }

    // ==================== 4. Controller 鉴权与功能开关接口 ====================

    @Nested
    @DisplayName("AdminConfigController 与 RuntimeFeatureController 契约")
    class ControllerTests {

        @Test
        @DisplayName("AdminConfigController 强校验管理员权限，RuntimeFeatureController 实时反映功能开关")
        void adminGuardAndPublicFeatures() {
            AdminAccessService adminAccess = mock(AdminAccessService.class);
            when(adminAccess.isAdmin("Bearer admin-token")).thenReturn(true);
            when(adminAccess.isAdmin("Bearer user-token")).thenReturn(false);

            ObjectMapper om = new ObjectMapper().findAndRegisterModules();
            DynamicRedisManager redisManager = DynamicRedisManager.createForTest(
                    new ReactiveCacheClient((ReactiveStringRedisTemplate) null, om),
                    new RedisStreamQueue((ReactiveStringRedisTemplate) null, om),
                    configService,
                    null,
                    null,
                    spec -> mock(LettuceConnectionFactory.class),
                    (f, t) -> Mono.just("PONG"),
                    f -> mock(ReactiveStringRedisTemplate.class)
            );

            AdminConfigController adminController = new AdminConfigController(adminAccess, configService, redisManager);
            RuntimeFeatureController featureController = new RuntimeFeatureController(configService);

            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(adminId, null, List.of());

            // 未登录 -> 401
            assertThatThrownBy(() -> adminController.listConfigs(null).block())
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);

            // 非管理员 -> 403
            assertThatThrownBy(() -> adminController.listConfigs("Bearer user-token")
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block())
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);

            // 管理员 PUT 更新功能开关 -> RuntimeFeatureController 即时生效
            RuntimeConfigUpdateRequest updateReq = new RuntimeConfigUpdateRequest(List.of(
                    new ConfigUpdateEntry("feature.support_chat.enabled", "false"),
                    new ConfigUpdateEntry("lucky_wheel.only_new_users", "true")
            ));
            ResponseEntity<AdminConfigController.AdminConfigOverviewResponse> putRes = adminController
                    .updateConfigs("Bearer admin-token", updateReq)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block();
            assertThat(putRes).isNotNull();
            assertThat(putRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(putRes.getBody()).isNotNull();
            assertThat(putRes.getBody().items()).hasSize(21);
            assertThat(putRes.getBody().grouped()).containsKeys("redis", "security", "ai", "router", "rag", "observability", "feature");

            ResponseEntity<PublicFeatureFlagsResponse> flagsRes = featureController.getFeatureFlags().block();
            assertThat(flagsRes).isNotNull();
            assertThat(flagsRes.getBody()).isNotNull();
            assertThat(flagsRes.getBody().isSupportChatEnabled()).isFalse();
            assertThat(flagsRes.getBody().isInboxEnabled()).isTrue();
            assertThat(flagsRes.getBody().isLuckyWheelEnabled()).isTrue();
            assertThat(flagsRes.getBody().isLuckyWheelOnlyNewUsers()).isTrue();

            // 管理员测试 Redis 连通性接口
            RedisTestRequest testReq = new RedisTestRequest("127.0.0.1", 6379, "", true, 0, 2000);
            ResponseEntity<DynamicRedisManager.RedisTestResult> testRes = adminController
                    .testRedisConnection("Bearer admin-token", testReq)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block();
            assertThat(testRes).isNotNull();
            assertThat(testRes.getBody()).isNotNull();
            assertThat(testRes.getBody().success()).isTrue();

            // 黑名单键映射到 400 Bad Request
            RuntimeConfigUpdateRequest badReq = new RuntimeConfigUpdateRequest(List.of(
                    new ConfigUpdateEntry("jwt.secret", "compromised")
            ));
            assertThatThrownBy(() -> adminController.updateConfigs("Bearer admin-token", badReq)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block())
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }
}
