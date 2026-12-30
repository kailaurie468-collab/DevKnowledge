package com.devknowledge.service.redis;

import com.devknowledge.service.SensitiveDataSanitizer;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 响应式两级缓存与分布式锁客户端：
 * <ul>
 *     <li>L1：本地 Caffeine {@link AsyncCache}（单飞防缓存击穿 + 空值短 TTL 防缓存穿透 + 按条自定义 TTL）；</li>
 *     <li>L2：可选 Lettuce {@link ReactiveStringRedisTemplate} 非阻塞 JSON 缓存与原子 Lua 分布式锁；</li>
 *     <li>降级保障：当 {@code app.redis.enabled=false} 或 Redis 暂不可达时，零异常自动退化为纯本地 Caffeine + 本地原子锁。</li>
 * </ul>
 */
@Service
public class ReactiveCacheClient {

    private static final Logger log = LoggerFactory.getLogger(ReactiveCacheClient.class);

    private static final long DEFAULT_MAX_ENTRIES = 10_000L;
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(10);
    private static final Duration DEFAULT_L2_BACKFILL_TTL = Duration.ofSeconds(30);
    private static final Duration DEFAULT_NULL_TTL = Duration.ofSeconds(30);
    private static final String REDIS_KEY_PREFIX = "dk:cache:";
    private static final String REDIS_LOCK_PREFIX = "dk:lock:";
    private static final String NULL_SENTINEL = "__DK_CACHE_NULL__";

    /**
     * 原子释放分布式锁 Lua 脚本：仅当锁持有者 token 匹配时删除键，防止误删他人已续期/重获的锁。
     */
    private static final DefaultRedisScript<Long> UNLOCK_LUA_SCRIPT = createUnlockScript();

    private volatile ReactiveStringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Duration defaultNullTtl;
    private final AsyncCache<String, CacheEnvelope> l1Cache;
    private final ConcurrentHashMap<String, LocalLockEntry> localLocks = new ConcurrentHashMap<>();

    @Autowired
    public ReactiveCacheClient(
            ObjectProvider<ReactiveStringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                objectMapper,
                DEFAULT_MAX_ENTRIES,
                DEFAULT_NULL_TTL);
    }

    public ReactiveCacheClient(ReactiveStringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, DEFAULT_MAX_ENTRIES, DEFAULT_NULL_TTL);
    }

    public ReactiveCacheClient(
            ReactiveStringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            long maxEntries,
            Duration defaultNullTtl) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.defaultNullTtl = (defaultNullTtl != null && !defaultNullTtl.isNegative() && !defaultNullTtl.isZero())
                ? defaultNullTtl
                : DEFAULT_NULL_TTL;
        this.l1Cache = Caffeine.newBuilder()
                .maximumSize(Math.max(100L, maxEntries))
                .expireAfter(new EnvelopeExpiry())
                .buildAsync();
    }

    public boolean isRedisEnabled() {
        return this.redisTemplate != null;
    }

    /**
     * 运行期热切换 L2 Redis 客户端（传 {@code null} 即刻回退至纯本地 Caffeine 与本地锁）。
     * 客户端实例发生变更时立即清空 L1 本地缓存，防止残留旧实例/切换窗口脏数据。
     */
    public void updateRedisTemplate(ReactiveStringRedisTemplate redisTemplate) {
        ReactiveStringRedisTemplate previous = this.redisTemplate;
        this.redisTemplate = redisTemplate;
        if (previous != redisTemplate) {
            l1Cache.synchronous().invalidateAll();
        }
    }

    // ==================== 缓存读写 API ====================

    public <T> Mono<T> get(String key, Class<T> type) {
        Objects.requireNonNull(type, "type must not be null");
        return getByJavaType(key, objectMapper.constructType(type));
    }

    public <T> Mono<T> get(String key, TypeReference<T> typeRef) {
        Objects.requireNonNull(typeRef, "typeRef must not be null");
        return getByJavaType(key, objectMapper.constructType(typeRef));
    }

    public Mono<Void> put(String key, Object value, Duration ttl) {
        if (key == null || key.isBlank()) {
            return Mono.empty();
        }
        Duration effectiveTtl = normalizeTtl(ttl, value == null ? defaultNullTtl : DEFAULT_TTL);
        CacheEnvelope envelope = value == null
                ? CacheEnvelope.absent(effectiveTtl.toNanos())
                : CacheEnvelope.present(value, effectiveTtl.toNanos());
        l1Cache.put(key, CompletableFuture.completedFuture(envelope));
        return writeToL2(key, value, effectiveTtl);
    }

    public <T> Mono<T> getOrLoad(String key, Class<T> type, Duration ttl, Supplier<Mono<T>> loader) {
        return getOrLoad(key, type, ttl, defaultNullTtl, loader);
    }

    public <T> Mono<T> getOrLoad(
            String key,
            Class<T> type,
            Duration ttl,
            Duration nullTtl,
            Supplier<Mono<T>> loader) {
        Objects.requireNonNull(type, "type must not be null");
        return getOrLoadByJavaType(key, objectMapper.constructType(type), ttl, nullTtl, loader);
    }

    public <T> Mono<T> getOrLoad(String key, TypeReference<T> typeRef, Duration ttl, Supplier<Mono<T>> loader) {
        return getOrLoad(key, typeRef, ttl, defaultNullTtl, loader);
    }

    public <T> Mono<T> getOrLoad(
            String key,
            TypeReference<T> typeRef,
            Duration ttl,
            Duration nullTtl,
            Supplier<Mono<T>> loader) {
        Objects.requireNonNull(typeRef, "typeRef must not be null");
        return getOrLoadByJavaType(key, objectMapper.constructType(typeRef), ttl, nullTtl, loader);
    }

    public Mono<Void> evict(String key) {
        if (key == null || key.isBlank()) {
            return Mono.empty();
        }
        l1Cache.synchronous().invalidate(key);
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        return tpl.delete(redisCacheKey(key))
                .onErrorResume(ex -> {
                    log.warn("L2 Redis 缓存删除失败(已降级忽略): key={}, err={}",
                            key, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.just(0L);
                })
                .then();
    }

    /**
     * 按前缀批量失效本地 L1 与可选 L2 Redis 缓存（L2 使用非阻塞 SCAN，严禁 KEYS 阻塞）。
     */
    public Mono<Void> evictByPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return Mono.empty();
        }
        List<String> matchingL1Keys = l1Cache.asMap().keySet().stream()
                .filter(k -> k.startsWith(prefix))
                .toList();
        if (!matchingL1Keys.isEmpty()) {
            l1Cache.synchronous().invalidateAll(matchingL1Keys);
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        String pattern = redisCacheKey(prefix) + "*";
        ScanOptions scanOptions = ScanOptions.scanOptions().match(pattern).count(200).build();
        return tpl.scan(scanOptions)
                .buffer(100)
                .concatMap(batch -> tpl.delete(batch.toArray(String[]::new)))
                .onErrorResume(ex -> {
                    log.warn("L2 Redis 按前缀清理缓存失败(已降级忽略): prefix={}, err={}",
                            prefix, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.just(0L);
                })
                .then();
    }

    // ==================== 分布式互斥锁（Lua 原子释放 + 本地锁降级） ====================

    /**
     * 尝试获取互斥锁：
     * - 启用 Redis 时执行单命令原子 {@code SET key ownerToken PX ttlMs NX}；
     * - 未启用或 Redis 异常时退化为本地原子 {@link ConcurrentHashMap} 带过期锁。
     */
    public Mono<Boolean> tryLock(String lockKey, String ownerToken, Duration ttl) {
        if (lockKey == null || lockKey.isBlank() || ownerToken == null || ownerToken.isBlank()) {
            return Mono.just(false);
        }
        Duration effectiveTtl = normalizeTtl(ttl, Duration.ofSeconds(30));
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.fromSupplier(() -> tryLocalLock(lockKey, ownerToken, effectiveTtl));
        }
        String fullKey = redisLockKey(lockKey);
        return tpl.opsForValue()
                .setIfAbsent(fullKey, ownerToken, effectiveTtl)
                .map(Boolean.TRUE::equals)
                .onErrorResume(ex -> {
                    log.warn("Redis tryLock 失败，自动退化为本地锁: key={}, err={}",
                            lockKey, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.just(tryLocalLock(lockKey, ownerToken, effectiveTtl));
                });
    }

    /**
     * 便捷加锁：自动生成随机 ownerToken，成功返回 token，竞争失败返回 {@link Mono#empty()}。
     */
    public Mono<String> acquireLock(String lockKey, Duration ttl) {
        String token = UUID.randomUUID().toString();
        return tryLock(lockKey, token, ttl)
                .flatMap(acquired -> Boolean.TRUE.equals(acquired) ? Mono.just(token) : Mono.empty());
    }

    /**
     * 原子释放互斥锁：仅当持有者 token 匹配时释放。
     */
    public Mono<Boolean> unlock(String lockKey, String ownerToken) {
        if (lockKey == null || lockKey.isBlank() || ownerToken == null || ownerToken.isBlank()) {
            return Mono.just(false);
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.fromSupplier(() -> unlockLocal(lockKey, ownerToken));
        }
        String fullKey = redisLockKey(lockKey);
        return tpl.execute(UNLOCK_LUA_SCRIPT, List.of(fullKey), List.of(ownerToken))
                .next()
                .map(deleted -> deleted != null && deleted > 0L)
                .defaultIfEmpty(false)
                // 热切换窗口内可能存在“本地加锁、Redis 解锁”的跨界锁：Redis 未命中时兜底清理本地锁
                .map(releasedInRedis -> Boolean.TRUE.equals(releasedInRedis) || unlockLocal(lockKey, ownerToken))
                .onErrorResume(ex -> {
                    log.warn("Redis unlock 失败，回退清理本地锁: key={}, err={}",
                            lockKey, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.just(unlockLocal(lockKey, ownerToken));
                });
    }

    // ==================== 内部实现 ====================

    private <T> Mono<T> getByJavaType(String key, JavaType javaType) {
        if (key == null || key.isBlank()) {
            return Mono.empty();
        }
        CompletableFuture<CacheEnvelope> l1Future = l1Cache.getIfPresent(key);
        if (l1Future != null) {
            return Mono.fromFuture(() -> l1Future.thenApply(Function.identity()))
                    .flatMap(env -> unwrapEnvelope(env, javaType));
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        return readFromL2(key, javaType)
                .flatMap(l2Hit -> {
                    Duration capTtl = l2Hit.absent() ? defaultNullTtl : DEFAULT_L2_BACKFILL_TTL;
                    return resolveL2BackfillTtl(tpl, redisCacheKey(key), capTtl)
                            .flatMap(backfillTtl -> {
                                if (l2Hit.absent()) {
                                    l1Cache.put(key, CompletableFuture.completedFuture(
                                            CacheEnvelope.absent(backfillTtl.toNanos())));
                                    return Mono.empty();
                                }
                                l1Cache.put(key, CompletableFuture.completedFuture(
                                        CacheEnvelope.present(l2Hit.value(), backfillTtl.toNanos())));
                                return Mono.justOrEmpty(this.<T>convertValue(l2Hit.value(), javaType));
                            });
                });
    }

    private <T> Mono<T> getOrLoadByJavaType(
            String key,
            JavaType javaType,
            Duration ttl,
            Duration nullTtl,
            Supplier<Mono<T>> loader) {
        Objects.requireNonNull(loader, "loader must not be null");
        if (key == null || key.isBlank()) {
            return Mono.defer(loader);
        }
        Duration effectiveTtl = normalizeTtl(ttl, DEFAULT_TTL);
        Duration effectiveNullTtl = normalizeTtl(nullTtl, defaultNullTtl);

        return Mono.defer(() -> {
            // Caffeine AsyncCache.get 对同 key 并发请求天然单飞（仅执行一次 loader）
            CompletableFuture<CacheEnvelope> sharedFuture = l1Cache.get(key, (k, executor) ->
                    loadThroughL2AndSource(k, javaType, effectiveTtl, effectiveNullTtl, loader).toFuture()
            );
            // 派生独立阶段，防止单个下游订阅者取消连带取消所有单飞等待者的 sharedFuture
            return Mono.fromFuture(() -> sharedFuture.thenApply(Function.identity()))
                    .flatMap(env -> unwrapEnvelope(env, javaType));
        });
    }

    private <T> Mono<CacheEnvelope> loadThroughL2AndSource(
            String key,
            JavaType javaType,
            Duration ttl,
            Duration nullTtl,
            Supplier<Mono<T>> loader) {

        Mono<CacheEnvelope> fromSource = Mono.defer(loader)
                .flatMap(value -> writeToL2(key, value, ttl)
                        .thenReturn(CacheEnvelope.present(value, ttl.toNanos())))
                .switchIfEmpty(Mono.defer(() -> writeToL2(key, null, nullTtl)
                        .thenReturn(CacheEnvelope.absent(nullTtl.toNanos()))));

        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return fromSource;
        }

        return readFromL2(key, javaType)
                .flatMap(hit -> {
                    Duration capTtl = hit.absent() ? nullTtl : ttl;
                    return resolveL2BackfillTtl(tpl, redisCacheKey(key), capTtl)
                            .map(backfillTtl -> hit.absent()
                                    ? CacheEnvelope.absent(backfillTtl.toNanos())
                                    : CacheEnvelope.present(hit.value(), backfillTtl.toNanos()));
                })
                .switchIfEmpty(fromSource);
    }

    /**
     * 读取 Redis 键剩余 TTL 以限制 L1 回填生存时间，避免回填超过 L2 剩余有效期或退化为过长默认 TTL。
     */
    private Mono<Duration> resolveL2BackfillTtl(
            ReactiveStringRedisTemplate tpl,
            String redisKey,
            Duration capTtl) {
        Duration fallbackCap = normalizeTtl(capTtl, DEFAULT_L2_BACKFILL_TTL);
        if (tpl == null) {
            return Mono.just(fallbackCap);
        }
        Mono<Duration> expireMono;
        try {
            expireMono = tpl.getExpire(redisKey);
        } catch (RuntimeException ex) {
            return Mono.just(fallbackCap);
        }
        if (expireMono == null) {
            return Mono.just(fallbackCap);
        }
        return expireMono
                .map(remaining -> {
                    if (remaining == null || remaining.isZero() || remaining.isNegative()) {
                        return fallbackCap;
                    }
                    return remaining.compareTo(fallbackCap) < 0 ? remaining : fallbackCap;
                })
                .defaultIfEmpty(fallbackCap)
                .onErrorReturn(fallbackCap);
    }

    private Mono<L2LookupResult> readFromL2(String key, JavaType javaType) {
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        return tpl.opsForValue().get(redisCacheKey(key))
                .flatMap(rawJson -> {
                    if (rawJson == null) {
                        return Mono.empty();
                    }
                    if (NULL_SENTINEL.equals(rawJson)) {
                        return Mono.just(L2LookupResult.absentHit());
                    }
                    try {
                        Object deserialized = objectMapper.readValue(rawJson, javaType);
                        return deserialized == null
                                ? Mono.just(L2LookupResult.absentHit())
                                : Mono.just(L2LookupResult.presentHit(deserialized));
                    } catch (Exception ex) {
                        log.warn("L2 Redis 缓存反序列化失败，回源重算: key={}, err={}",
                                key, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                        return Mono.empty();
                    }
                })
                .onErrorResume(ex -> {
                    log.warn("L2 Redis 读取失败，自动回退本地/回源: key={}, err={}",
                            key, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.empty();
                });
    }

    private Mono<Void> writeToL2(String key, Object value, Duration ttl) {
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        String payload;
        if (value == null) {
            payload = NULL_SENTINEL;
        } else {
            try {
                payload = objectMapper.writeValueAsString(value);
            } catch (Exception ex) {
                log.warn("L2 Redis 缓存序列化失败(仅保留 L1): key={}, err={}",
                        key, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                return Mono.empty();
            }
        }
        return tpl.opsForValue().set(redisCacheKey(key), payload, ttl)
                .onErrorResume(ex -> {
                    log.warn("L2 Redis 写入失败(仅保留 L1): key={}, err={}",
                            key, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.just(false);
                })
                .then();
    }

    private <T> Mono<T> unwrapEnvelope(CacheEnvelope env, JavaType javaType) {
        if (env == null || env.absent() || env.value() == null) {
            return Mono.empty();
        }
        return Mono.justOrEmpty(this.<T>convertValue(env.value(), javaType));
    }

    @SuppressWarnings("unchecked")
    private <T> T convertValue(Object raw, JavaType javaType) {
        if (raw == null) {
            return null;
        }
        Class<?> rawClass = javaType.getRawClass();
        if (rawClass != null && rawClass.isInstance(raw) && !javaType.hasGenericTypes()) {
            return (T) raw;
        }
        return (T) objectMapper.convertValue(raw, javaType);
    }

    private boolean tryLocalLock(String lockKey, String ownerToken, Duration ttl) {
        long now = System.nanoTime();
        long expiresAt = now + ttl.toNanos();
        AtomicBoolean acquired = new AtomicBoolean(false);
        localLocks.compute(lockKey, (k, existing) -> {
            if (existing == null || existing.isExpired(now)) {
                acquired.set(true);
                return new LocalLockEntry(ownerToken, expiresAt);
            }
            return existing;
        });
        return acquired.get();
    }

    private boolean unlockLocal(String lockKey, String ownerToken) {
        AtomicBoolean released = new AtomicBoolean(false);
        localLocks.compute(lockKey, (k, existing) -> {
            if (existing == null) {
                return null;
            }
            if (existing.ownerToken().equals(ownerToken)) {
                released.set(true);
                return null;
            }
            if (existing.isExpired(System.nanoTime())) {
                return null;
            }
            return existing;
        });
        return released.get();
    }

    private static Duration normalizeTtl(Duration ttl, Duration fallback) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            return fallback;
        }
        return ttl;
    }

    private static String redisCacheKey(String key) {
        return REDIS_KEY_PREFIX + key;
    }

    private static String redisLockKey(String lockKey) {
        return REDIS_LOCK_PREFIX + lockKey;
    }

    private static DefaultRedisScript<Long> createUnlockScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] then " +
                "return redis.call('del', KEYS[1]) " +
                "else return 0 end");
        script.setResultType(Long.class);
        return script;
    }

    // ==================== 内部值对象 ====================

    private record CacheEnvelope(Object value, boolean absent, long ttlNanos) {
        static CacheEnvelope present(Object value, long ttlNanos) {
            return new CacheEnvelope(value, false, ttlNanos);
        }

        static CacheEnvelope absent(long ttlNanos) {
            return new CacheEnvelope(null, true, ttlNanos);
        }
    }

    private record L2LookupResult(Object value, boolean absent) {
        static L2LookupResult presentHit(Object value) {
            return new L2LookupResult(value, false);
        }

        static L2LookupResult absentHit() {
            return new L2LookupResult(null, true);
        }
    }

    private record LocalLockEntry(String ownerToken, long expiresAtNanos) {
        boolean isExpired(long nowNanos) {
            return nowNanos >= expiresAtNanos;
        }
    }

    private static final class EnvelopeExpiry implements Expiry<String, CacheEnvelope> {
        @Override
        public long expireAfterCreate(String key, CacheEnvelope value, long currentTime) {
            return value == null ? DEFAULT_NULL_TTL.toNanos() : Math.max(1L, value.ttlNanos());
        }

        @Override
        public long expireAfterUpdate(String key, CacheEnvelope value, long currentTime, long currentDuration) {
            return value == null ? DEFAULT_NULL_TTL.toNanos() : Math.max(1L, value.ttlNanos());
        }

        @Override
        public long expireAfterRead(String key, CacheEnvelope value, long currentTime, long currentDuration) {
            return currentDuration;
        }
    }
}
