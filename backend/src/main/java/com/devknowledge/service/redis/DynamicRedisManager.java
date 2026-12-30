package com.devknowledge.service.redis;

import com.devknowledge.dto.RedisRuntimeStatusResponse;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.config.DynamicConfigService;
import com.devknowledge.service.config.RuntimeConfigReader;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 动态 Redis 生命周期与热切换管理器：
 * <ul>
 *     <li>通过 {@link AtomicReference} 持有当前 {@link RedisHandle}，支持运行期在 {@code REDIS} 与 {@code LOCAL_FALLBACK} 之间无缝切换；</li>
 *     <li>按需在 {@code Schedulers.boundedElastic()} 中构造 {@link LettuceConnectionFactory}（{@code setValidateConnection(false)} + 显式 {@code afterPropertiesSet()}），
 *         PING 校验通过后热注入 {@link ReactiveCacheClient} 与 {@link RedisStreamQueue}，并优雅销毁旧自有连接工厂；</li>
 *     <li>提供独立的 {@link #testConnection} 实时探活接口（临时工厂 + 2s PING + {@code destroy()} 零泄漏）；</li>
 *     <li>严格遵守非阻塞原则，全部切换操作通过无锁 FIFO 链串行化，避免并发重配竞态。</li>
 * </ul>
 */
@Service
public class DynamicRedisManager {

    private static final Logger log = LoggerFactory.getLogger(DynamicRedisManager.class);

    public static final String MODE_REDIS = "REDIS";
    public static final String MODE_LOCAL_FALLBACK = "LOCAL_FALLBACK";

    private static final String DEFAULT_HOST = "127.0.0.1";
    private static final int DEFAULT_PORT = 6379;
    private static final int DEFAULT_DATABASE = 0;
    private static final int DEFAULT_TIMEOUT_MS = 2000;
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofMillis(100L);

    @FunctionalInterface
    public interface ConnectionFactoryCreator {
        LettuceConnectionFactory create(RedisSpec spec);
    }

    @FunctionalInterface
    public interface RedisPingProbe {
        Mono<String> ping(LettuceConnectionFactory factory, Duration timeout);
    }

    public record RedisTestResult(
            boolean success,
            long latencyMs,
            String message
    ) {
    }

    public record RedisSpec(
            boolean enabled,
            String host,
            int port,
            String password,
            int database,
            int timeoutMs
    ) {
    }

    record RedisHandle(
            LettuceConnectionFactory factory,
            ReactiveStringRedisTemplate template,
            boolean owned,
            boolean active,
            String mode,
            String host,
            int port,
            int database,
            RedisSpec spec,
            Instant lastSwitchedAt,
            String lastError
    ) {
        static RedisHandle localFallback(String host, int port, int database, Instant switchedAt, String lastError) {
            return new RedisHandle(
                    null, null, false, false, MODE_LOCAL_FALLBACK,
                    host, port, database, null, switchedAt, lastError);
        }
    }

    private final ReactiveCacheClient reactiveCacheClient;
    private final RedisStreamQueue redisStreamQueue;
    private final RuntimeConfigReader configReader;
    private final ConnectionFactoryCreator factoryCreator;
    private final RedisPingProbe pingProbe;
    private final Function<LettuceConnectionFactory, ReactiveStringRedisTemplate> templateCreator;

    private final AtomicReference<RedisHandle> handleRef;
    /** 无锁 FIFO 串行链：保证并发触发 applyFromConfig 按序执行，杜绝双建连接工厂泄漏 */
    private final AtomicReference<CompletableFuture<Void>> switchQueueTail =
            new AtomicReference<>(CompletableFuture.completedFuture(null));

    @Autowired
    public DynamicRedisManager(
            ReactiveCacheClient reactiveCacheClient,
            RedisStreamQueue redisStreamQueue,
            RuntimeConfigReader configReader,
            ObjectProvider<ReactiveStringRedisTemplate> initialTemplateProvider,
            ObjectProvider<RedisInfraConfig.RedisInfraProperties> initialPropertiesProvider) {
        this(
                reactiveCacheClient,
                redisStreamQueue,
                configReader,
                initialTemplateProvider != null ? initialTemplateProvider.getIfAvailable() : null,
                initialPropertiesProvider != null ? initialPropertiesProvider.getIfAvailable() : null,
                DynamicRedisManager::buildAndInitLettuceFactory,
                DynamicRedisManager::defaultPing,
                ReactiveStringRedisTemplate::new
        );
    }

    /**
     * 测试专用工厂方法：允许单元测试注入可控的 LettuceConnectionFactory 构造器与 PING 探针。
     */
    public static DynamicRedisManager createForTest(
            ReactiveCacheClient reactiveCacheClient,
            RedisStreamQueue redisStreamQueue,
            RuntimeConfigReader configReader,
            ReactiveStringRedisTemplate initialTemplate,
            RedisInfraConfig.RedisInfraProperties initialProperties,
            ConnectionFactoryCreator factoryCreator,
            RedisPingProbe pingProbe,
            Function<LettuceConnectionFactory, ReactiveStringRedisTemplate> templateCreator) {
        return new DynamicRedisManager(
                reactiveCacheClient,
                redisStreamQueue,
                configReader,
                initialTemplate,
                initialProperties,
                factoryCreator,
                pingProbe,
                templateCreator);
    }

    DynamicRedisManager(
            ReactiveCacheClient reactiveCacheClient,
            RedisStreamQueue redisStreamQueue,
            RuntimeConfigReader configReader,
            ReactiveStringRedisTemplate initialTemplate,
            RedisInfraConfig.RedisInfraProperties initialProperties,
            ConnectionFactoryCreator factoryCreator,
            RedisPingProbe pingProbe,
            Function<LettuceConnectionFactory, ReactiveStringRedisTemplate> templateCreator) {
        this.reactiveCacheClient = Objects.requireNonNull(reactiveCacheClient, "reactiveCacheClient must not be null");
        this.redisStreamQueue = Objects.requireNonNull(redisStreamQueue, "redisStreamQueue must not be null");
        this.configReader = configReader;
        this.factoryCreator = Objects.requireNonNull(factoryCreator, "factoryCreator must not be null");
        this.pingProbe = Objects.requireNonNull(pingProbe, "pingProbe must not be null");
        this.templateCreator = Objects.requireNonNull(templateCreator, "templateCreator must not be null");

        String initHost = initialProperties != null && initialProperties.getHost() != null
                ? initialProperties.getHost() : DEFAULT_HOST;
        int initPort = initialProperties != null ? initialProperties.getPort() : DEFAULT_PORT;
        int initDb = initialProperties != null ? initialProperties.getDatabase() : DEFAULT_DATABASE;
        String initPwd = initialProperties != null && initialProperties.getPassword() != null
                ? initialProperties.getPassword() : "";
        int initTimeout = initialProperties != null
                ? clampTimeoutMs((int) initialProperties.getTimeoutMs())
                : DEFAULT_TIMEOUT_MS;

        if (initialTemplate != null) {
            RedisSpec initSpec = new RedisSpec(true, initHost, initPort, initPwd, initDb, initTimeout);
            this.handleRef = new AtomicReference<>(new RedisHandle(
                    null, initialTemplate, false, true, MODE_REDIS,
                    initHost, initPort, initDb, initSpec, Instant.now(), null));
        } else {
            this.handleRef = new AtomicReference<>(
                    RedisHandle.localFallback(initHost, initPort, initDb, null, null));
        }

        if (this.configReader != null) {
            this.configReader.registerListener("redis.", () ->
                    applyFromConfig()
                            .doOnError(ex -> log.warn("响应 redis.* 动态配置热切换失败: {}",
                                    SensitiveDataSanitizer.sanitize(ex.getMessage())))
                            .onErrorComplete()
                            .subscribe());
        }
    }

    /**
     * 读取当前实时 Redis 运行状态（纯内存无阻塞）。
     */
    public RedisRuntimeStatusResponse getStatus() {
        RedisHandle handle = handleRef.get();
        if (handle == null) {
            return RedisRuntimeStatusResponse.builder()
                    .active(false)
                    .mode(MODE_LOCAL_FALLBACK)
                    .host(DEFAULT_HOST)
                    .port(DEFAULT_PORT)
                    .database(DEFAULT_DATABASE)
                    .build();
        }
        return RedisRuntimeStatusResponse.builder()
                .active(handle.active())
                .mode(handle.mode())
                .host(handle.host())
                .port(handle.port())
                .database(handle.database())
                .lastSwitchedAt(handle.lastSwitchedAt())
                .lastError(handle.lastError())
                .build();
    }

    /**
     * 按当前 {@link RuntimeConfigReader} 中的 {@code redis.*} 参数执行串行化热切换。
     */
    public Mono<RedisRuntimeStatusResponse> applyFromConfig() {
        return Mono.defer(() -> {
            CompletableFuture<Void> myDone = new CompletableFuture<>();
            CompletableFuture<Void> prev = switchQueueTail.getAndSet(myDone);
            return Mono.fromFuture(prev.exceptionally(ex -> null))
                    .then(Mono.defer(this::doApplyFromConfig))
                    .doFinally(sig -> myDone.complete(null));
        });
    }

    /**
     * 非阻塞等待队列中已排队的 Redis 热切换完成并返回最新实时状态，避免管理接口触发重复建连探测。
     */
    public Mono<RedisRuntimeStatusResponse> awaitPendingSwitch() {
        return Mono.defer(() -> {
            CompletableFuture<Void> tail = switchQueueTail.get();
            return Mono.fromFuture(tail.exceptionally(ex -> null))
                    .then(Mono.fromSupplier(this::getStatus));
        });
    }

    /**
     * 使用临时 {@link LettuceConnectionFactory} 对目标 Redis 执行 2s 超时 PING 探活，
     * 无论成功、失败或下游取消均保证在 {@code boundedElastic} 中调用 {@code destroy()} 防止资源泄漏。
     */
    public Mono<RedisTestResult> testConnection(
            String host,
            int port,
            String password,
            int database,
            int timeoutMs) {
        String normalizedHost = host == null ? "" : host.trim();
        if (normalizedHost.isEmpty() || !DynamicConfigService.SAFE_HOST_PATTERN.matcher(normalizedHost).matches()) {
            return Mono.just(new RedisTestResult(false, 0L, "Redis 主机地址格式无效"));
        }
        if (port < 1 || port > 65535) {
            return Mono.just(new RedisTestResult(false, 0L, "Redis 端口须在 1-65535 之间"));
        }
        if (database < 0 || database > 15) {
            return Mono.just(new RedisTestResult(false, 0L, "Redis 数据库编号须在 0-15 之间"));
        }

        int effectiveTimeoutMs = clampTestTimeoutMs(timeoutMs);
        Duration pingTimeout = Duration.ofMillis(effectiveTimeoutMs);
        RedisSpec spec = new RedisSpec(true, normalizedHost, port, password == null ? "" : password, database, effectiveTimeoutMs);

        return Mono.fromCallable(() -> factoryCreator.create(spec))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(tempFactory -> {
                    AtomicBoolean destroyed = new AtomicBoolean(false);
                    Runnable destroyOnce = () -> {
                        if (destroyed.compareAndSet(false, true)) {
                            destroyQuietly(tempFactory);
                        }
                    };

                    long startNanos = System.nanoTime();
                    return pingProbe.ping(tempFactory, pingTimeout)
                            .map(pong -> {
                                long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                                boolean ok = "PONG".equalsIgnoreCase(pong);
                                return new RedisTestResult(
                                        ok,
                                        latencyMs,
                                        ok ? "连接成功（PONG）" : "收到异常响应: " + pong
                                );
                            })
                            .onErrorResume(ex -> {
                                long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                                return Mono.just(new RedisTestResult(
                                        false,
                                        latencyMs,
                                        "连接失败: " + SensitiveDataSanitizer.sanitize(extractRootMessage(ex))
                                ));
                            })
                            .flatMap(result -> Mono.fromRunnable(destroyOnce)
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .thenReturn(result))
                            .doOnCancel(() -> Mono.fromRunnable(destroyOnce)
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .subscribe());
                })
                .onErrorResume(ex -> Mono.just(new RedisTestResult(
                        false,
                        0L,
                        "初始化连接失败: " + SensitiveDataSanitizer.sanitize(extractRootMessage(ex))
                )));
    }

    @PreDestroy
    public void shutdown() {
        reactiveCacheClient.updateRedisTemplate(null);
        redisStreamQueue.updateRedisTemplate(null);
        RedisHandle old = handleRef.getAndSet(
                RedisHandle.localFallback(DEFAULT_HOST, DEFAULT_PORT, DEFAULT_DATABASE, Instant.now(), null));
        if (old != null && old.owned() && old.factory() != null) {
            destroyQuietly(old.factory());
        }
    }

    // ==================== 内部热切换流程 ====================

    private Mono<RedisRuntimeStatusResponse> doApplyFromConfig() {
        RedisSpec desired = readDesiredSpec();
        if (!desired.enabled()) {
            return switchToLocalFallback(desired.host(), desired.port(), desired.database(), null);
        }

        if (desired.host().isEmpty() || !DynamicConfigService.SAFE_HOST_PATTERN.matcher(desired.host()).matches()) {
            return switchToLocalFallback(desired.host(), desired.port(), desired.database(),
                    "Redis 主机地址格式无效，已保持本地降级模式");
        }
        if (desired.port() < 1 || desired.port() > 65535) {
            return switchToLocalFallback(desired.host(), desired.port(), desired.database(),
                    "Redis 端口无效，已保持本地降级模式");
        }
        if (desired.database() < 0 || desired.database() > 15) {
            return switchToLocalFallback(desired.host(), desired.port(), desired.database(),
                    "Redis 逻辑库编号无效，已保持本地降级模式");
        }

        RedisHandle current = handleRef.get();
        if (current != null && current.active() && desired.equals(current.spec()) && current.template() != null) {
            // 配置未变且当前连接处于激活态，幂等保活无需重建工厂
            reactiveCacheClient.updateRedisTemplate(current.template());
            redisStreamQueue.updateRedisTemplate(current.template());
            return Mono.just(getStatus());
        }

        Duration pingTimeout = Duration.ofMillis(Math.min(desired.timeoutMs(), 2000));
        return Mono.fromCallable(() -> factoryCreator.create(desired))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(newFactory -> pingProbe.ping(newFactory, pingTimeout)
                        .flatMap(pong -> {
                            if (!"PONG".equalsIgnoreCase(pong)) {
                                return Mono.error(new IllegalStateException("Redis PING 返回异常响应: " + pong));
                            }
                            ReactiveStringRedisTemplate newTemplate = templateCreator.apply(newFactory);
                            reactiveCacheClient.updateRedisTemplate(newTemplate);
                            redisStreamQueue.updateRedisTemplate(newTemplate);

                            RedisHandle nextHandle = new RedisHandle(
                                    newFactory,
                                    newTemplate,
                                    true,
                                    true,
                                    MODE_REDIS,
                                    desired.host(),
                                    desired.port(),
                                    desired.database(),
                                    desired,
                                    Instant.now(),
                                    null
                            );
                            RedisHandle old = handleRef.getAndSet(nextHandle);
                            log.info("Redis L2 热切换成功并已激活: {}:{}/db{}",
                                    desired.host(), desired.port(), desired.database());
                            return destroyOldHandleIfOwned(old, newFactory).thenReturn(getStatus());
                        })
                        .onErrorResume(ex -> {
                            String errMsg = "连接 Redis 失败，已保持本地降级: "
                                    + SensitiveDataSanitizer.sanitize(extractRootMessage(ex));
                            log.warn("Redis L2 热切换失败（已回退本地降级）: {}:{}/db{}, err={}",
                                    desired.host(), desired.port(), desired.database(), errMsg);
                            return Mono.fromRunnable(() -> destroyQuietly(newFactory))
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .then(switchToLocalFallback(desired.host(), desired.port(), desired.database(), errMsg));
                        }))
                .onErrorResume(ex -> {
                    String errMsg = "初始化 Redis 连接工厂失败，已保持本地降级: "
                            + SensitiveDataSanitizer.sanitize(extractRootMessage(ex));
                    log.warn("Redis L2 连接工厂初始化失败: {}", errMsg);
                    return switchToLocalFallback(desired.host(), desired.port(), desired.database(), errMsg);
                });
    }

    private Mono<RedisRuntimeStatusResponse> switchToLocalFallback(
            String host,
            int port,
            int database,
            String errorMessage) {
        reactiveCacheClient.updateRedisTemplate(null);
        redisStreamQueue.updateRedisTemplate(null);

        RedisHandle old = handleRef.getAndSet(
                RedisHandle.localFallback(host, port, database, Instant.now(), errorMessage));
        if (old != null && old.active()) {
            log.info("Redis L2 已热切换关闭，回退至本地 Caffeine 缓存与本地锁");
        }
        return destroyOldHandleIfOwned(old, null).thenReturn(getStatus());
    }

    private Mono<Void> destroyOldHandleIfOwned(RedisHandle old, LettuceConnectionFactory keepFactory) {
        if (old == null || !old.owned() || old.factory() == null || old.factory() == keepFactory) {
            return Mono.empty();
        }
        return Mono.<Void>fromRunnable(() -> destroyQuietly(old.factory()))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private RedisSpec readDesiredSpec() {
        if (configReader == null) {
            return new RedisSpec(false, DEFAULT_HOST, DEFAULT_PORT, "", DEFAULT_DATABASE, DEFAULT_TIMEOUT_MS);
        }
        boolean enabled = configReader.getBoolean("redis.enabled", false);
        String host = configReader.getString("redis.host", DEFAULT_HOST);
        host = host != null ? host.trim() : DEFAULT_HOST;
        int port = configReader.getInt("redis.port", DEFAULT_PORT);
        String password = configReader.getString("redis.password", "");
        password = password != null ? password : "";
        int database = configReader.getInt("redis.database", DEFAULT_DATABASE);
        int timeoutMs = clampTimeoutMs(configReader.getInt("redis.timeout_ms", DEFAULT_TIMEOUT_MS));
        return new RedisSpec(enabled, host, port, password, database, timeoutMs);
    }

    private static LettuceConnectionFactory buildAndInitLettuceFactory(RedisSpec spec) {
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(spec.host(), spec.port());
        standalone.setDatabase(spec.database());
        if (spec.password() != null && !spec.password().isBlank()) {
            standalone.setPassword(RedisPassword.of(spec.password()));
        }

        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(spec.timeoutMs()))
                .shutdownTimeout(SHUTDOWN_TIMEOUT)
                .build();

        LettuceConnectionFactory factory = new LettuceConnectionFactory(standalone, clientConfig);
        // 避免构造函数阶段隐式阻塞建连；随后显式调用 afterPropertiesSet() 完成脱离 Spring 生命周期的初始化
        factory.setValidateConnection(false);
        factory.afterPropertiesSet();
        return factory;
    }

    private static Mono<String> defaultPing(LettuceConnectionFactory factory, Duration timeout) {
        ReactiveRedisConnectionFactory reactiveFactory = factory;
        return Mono.usingWhen(
                Mono.fromSupplier(reactiveFactory::getReactiveConnection),
                conn -> conn.ping().timeout(timeout),
                ReactiveRedisConnection::closeLater
        );
    }

    private static void destroyQuietly(LettuceConnectionFactory factory) {
        if (factory == null) {
            return;
        }
        try {
            factory.destroy();
        } catch (Exception ex) {
            log.debug("销毁旧 LettuceConnectionFactory 时忽略异常: {}",
                    SensitiveDataSanitizer.sanitize(ex.getMessage()));
        }
    }

    private static int clampTimeoutMs(int timeoutMs) {
        if (timeoutMs < 200) {
            return 200;
        }
        return Math.min(timeoutMs, 30000);
    }

    private static int clampTestTimeoutMs(int timeoutMs) {
        if (timeoutMs <= 0) {
            return DEFAULT_TIMEOUT_MS;
        }
        if (timeoutMs < 200) {
            return 200;
        }
        return Math.min(timeoutMs, 5000);
    }

    private static String extractRootMessage(Throwable ex) {
        if (ex == null) {
            return "未知错误";
        }
        Throwable cursor = ex;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String msg = cursor.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : cursor.getClass().getSimpleName();
    }
}
