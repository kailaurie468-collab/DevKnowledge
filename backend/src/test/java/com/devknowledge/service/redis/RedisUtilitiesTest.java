package com.devknowledge.service.redis;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReactiveStreamCommands;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.ReactiveRedisCallback;
import org.springframework.data.redis.core.ReactiveStreamOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("RedisUtilitiesTest - Caffeine L1 / 可选 Redis L2 / 分布式锁 / Stream 队列与降级")
class RedisUtilitiesTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final List<Disposable> disposables = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Disposable d : disposables) {
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
        }
        disposables.clear();
    }

    // ==================== 1. Spring 自动装配隔离验证 ====================

    @Nested
    @DisplayName("RedisInfraConfig 开关隔离")
    class SpringContextWiringTests {

        private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
                .withUserConfiguration(RedisInfraConfig.class, ReactiveCacheClient.class, RedisStreamQueue.class)
                .withBean(ObjectMapper.class, ObjectMapper::new);

        @Test
        @DisplayName("app.redis.enabled=false（默认）时不注册任何 Redis Bean、零 6379 连接且本地客户端就绪")
        void disabledByDefaultRegistersNoRedisBeans() {
            contextRunner
                    .withPropertyValues("app.redis.enabled=false")
                    .run(ctx -> {
                        assertThat(ctx).doesNotHaveBean(ReactiveRedisConnectionFactory.class);
                        assertThat(ctx).doesNotHaveBean(ReactiveStringRedisTemplate.class);
                        assertThat(ctx).hasSingleBean(ReactiveCacheClient.class);
                        assertThat(ctx).hasSingleBean(RedisStreamQueue.class);

                        ReactiveCacheClient cache = ctx.getBean(ReactiveCacheClient.class);
                        RedisStreamQueue queue = ctx.getBean(RedisStreamQueue.class);
                        assertThat(cache.isRedisEnabled()).isFalse();
                        assertThat(queue.isRedisEnabled()).isFalse();
                    });
        }
    }

    // ==================== 2. ReactiveCacheClient 本地 L1 + 分布式锁测试 ====================

    @Nested
    @DisplayName("ReactiveCacheClient 本地 Caffeine L1 与本地锁")
    class ReactiveCacheLocalTests {

        @Test
        @DisplayName("put/get/evict/evictByPrefix 读写与类型反序列化正常")
        void basicPutGetAndEvict() {
            ReactiveCacheClient cache = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper);

            cache.put("embed:q1", List.of(0.1, 0.2, 0.3), Duration.ofMinutes(5)).block();
            cache.put("embed:q2", List.of(0.4, 0.5, 0.6), Duration.ofMinutes(5)).block();
            cache.put("cag:kb1:v1", "STATIC_KB_PREFIX", Duration.ofMinutes(5)).block();

            List<Double> vec = cache.get("embed:q1", new TypeReference<List<Double>>() {}).block();
            assertThat(vec).containsExactly(0.1, 0.2, 0.3);
            assertThat(cache.get("cag:kb1:v1", String.class).block()).isEqualTo("STATIC_KB_PREFIX");

            cache.evict("cag:kb1:v1").block();
            assertThat(cache.get("cag:kb1:v1", String.class).block()).isNull();

            cache.evictByPrefix("embed:").block();
            assertThat(cache.get("embed:q1", new TypeReference<List<Double>>() {}).block()).isNull();
            assertThat(cache.get("embed:q2", new TypeReference<List<Double>>() {}).block()).isNull();
        }

        @Test
        @DisplayName("Caffeine AsyncCache 单飞防击穿：12 并发请求同 key 仅回源加载一次")
        void singleFlightLoadsOnceUnderConcurrency() {
            ReactiveCacheClient cache = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper);
            AtomicInteger loadCount = new AtomicInteger(0);

            List<Mono<String>> concurrentCalls = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                concurrentCalls.add(cache.getOrLoad(
                        "hot-key",
                        String.class,
                        Duration.ofMinutes(5),
                        () -> Mono.delay(Duration.ofMillis(60))
                                .map(tick -> "value-" + loadCount.incrementAndGet())
                ));
            }

            List<String> results = Flux.merge(concurrentCalls).collectList().block(Duration.ofSeconds(5));
            assertThat(results).hasSize(12);
            assertThat(results).containsOnly("value-1");
            assertThat(loadCount.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("空值短 TTL 防缓存穿透，且回源异常绝不被缓存")
        void nullShortTtlPreventsPenetrationAndErrorsAreNotCached() throws Exception {
            ReactiveCacheClient cache = new ReactiveCacheClient(null, objectMapper, 500, Duration.ofMillis(120));
            AtomicInteger missLoads = new AtomicInteger(0);

            String first = cache.getOrLoad("absent-key", String.class, Duration.ofMinutes(5),
                    Duration.ofMillis(120), () -> {
                        missLoads.incrementAndGet();
                        return Mono.empty();
                    }).block();
            String second = cache.getOrLoad("absent-key", String.class, Duration.ofMinutes(5),
                    Duration.ofMillis(120), () -> {
                        missLoads.incrementAndGet();
                        return Mono.empty();
                    }).block();

            assertThat(first).isNull();
            assertThat(second).isNull();
            assertThat(missLoads.get()).as("短 TTL 内空值应命中防穿透哨兵，仅回源 1 次").isEqualTo(1);

            Thread.sleep(160);
            String afterExpiry = cache.getOrLoad("absent-key", String.class, Duration.ofMinutes(5),
                    Duration.ofMillis(120), () -> {
                        missLoads.incrementAndGet();
                        return Mono.just("now-present");
                    }).block();
            assertThat(afterExpiry).isEqualTo("now-present");
            assertThat(missLoads.get()).isEqualTo(2);

            // 异常绝不缓存
            AtomicInteger errLoads = new AtomicInteger(0);
            assertThatThrownBy(() -> cache.getOrLoad("flaky-key", String.class, Duration.ofMinutes(5),
                    () -> {
                        errLoads.incrementAndGet();
                        return Mono.error(new RuntimeException("transient failure"));
                    }).block())
                    .hasMessageContaining("transient failure");

            String recovered = cache.getOrLoad("flaky-key", String.class, Duration.ofMinutes(5),
                    () -> {
                        errLoads.incrementAndGet();
                        return Mono.just("ok");
                    }).block();
            assertThat(recovered).isEqualTo("ok");
            assertThat(errLoads.get()).isEqualTo(2);
        }

        @Test
        @DisplayName("本地互斥锁支持互斥竞争、ownerToken 强校验释放与 TTL 自动过期")
        void localDistributedLockSemantics() throws Exception {
            ReactiveCacheClient cache = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper);

            assertThat(cache.tryLock("session:1", "owner-A", Duration.ofSeconds(5)).block()).isTrue();
            assertThat(cache.tryLock("session:1", "owner-B", Duration.ofSeconds(5)).block()).isFalse();

            // 错误 ownerToken 不能释放锁
            assertThat(cache.unlock("session:1", "owner-B").block()).isFalse();
            assertThat(cache.tryLock("session:1", "owner-B", Duration.ofSeconds(5)).block()).isFalse();

            // 正确 ownerToken 成功释放
            assertThat(cache.unlock("session:1", "owner-A").block()).isTrue();
            assertThat(cache.tryLock("session:1", "owner-B", Duration.ofMillis(80)).block()).isTrue();

            // 等待 TTL 过期后可被新持有者获取
            Thread.sleep(110);
            String token = cache.acquireLock("session:1", Duration.ofSeconds(5)).block();
            assertThat(token).isNotBlank();
            assertThat(cache.unlock("session:1", token).block()).isTrue();
        }
    }

    // ==================== 3. ReactiveCacheClient L2 Mock Redis 测试 ====================

    @Nested
    @DisplayName("ReactiveCacheClient L2 Redis 读写、Lua 锁与异常降级")
    class ReactiveCacheRedisMockTests {

        @Test
        @SuppressWarnings("unchecked")
        void l2HitSkipsLoaderAndLuaUnlockVerifiesOwner() {
            ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
            ReactiveValueOperations<String, String> valueOps = mock(ReactiveValueOperations.class);
            when(redis.opsForValue()).thenReturn(valueOps);
            when(valueOps.get("dk:cache:k-hit")).thenReturn(Mono.just("{\"score\":0.92}"));

            ReactiveCacheClient cache = new ReactiveCacheClient(redis, objectMapper);
            assertThat(cache.isRedisEnabled()).isTrue();

            AtomicInteger loaderCalls = new AtomicInteger(0);
            Map<String, Object> hit = cache.getOrLoad("k-hit", new TypeReference<Map<String, Object>>() {},
                    Duration.ofMinutes(5), () -> {
                        loaderCalls.incrementAndGet();
                        return Mono.just(Map.of("score", 0.1));
                    }).block();

            assertThat(hit).containsEntry("score", 0.92);
            assertThat(loaderCalls.get()).isZero();

            // 原子 Lua 锁：SET NX PX + Lua GET==ARGV[1] DEL
            when(valueOps.setIfAbsent(eq("dk:lock:sess-9"), eq("tok-1"), eq(Duration.ofSeconds(30))))
                    .thenReturn(Mono.just(true));
            when(redis.execute(any(RedisScript.class), eq(List.of("dk:lock:sess-9")), eq(List.of("tok-1"))))
                    .thenReturn(Flux.just(1L));
            when(redis.execute(any(RedisScript.class), eq(List.of("dk:lock:sess-9")), eq(List.of("wrong-tok"))))
                    .thenReturn(Flux.just(0L));

            assertThat(cache.tryLock("sess-9", "tok-1", Duration.ofSeconds(30)).block()).isTrue();
            assertThat(cache.unlock("sess-9", "wrong-tok").block()).isFalse();
            assertThat(cache.unlock("sess-9", "tok-1").block()).isTrue();
        }

        @Test
        @SuppressWarnings("unchecked")
        void redisFailureGracefullyDegradesToSourceAndLocalLock() {
            ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
            ReactiveValueOperations<String, String> valueOps = mock(ReactiveValueOperations.class);
            when(redis.opsForValue()).thenReturn(valueOps);
            when(valueOps.get(anyString())).thenReturn(Mono.error(new RuntimeException("Redis down")));
            when(valueOps.set(anyString(), anyString(), any(Duration.class)))
                    .thenReturn(Mono.error(new RuntimeException("Redis down")));
            when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                    .thenReturn(Mono.error(new RuntimeException("Redis down")));
            when(redis.execute(any(RedisScript.class), anyList(), anyList()))
                    .thenReturn(Flux.error(new RuntimeException("Redis down")));

            ReactiveCacheClient cache = new ReactiveCacheClient(redis, objectMapper);

            String val = cache.getOrLoad("degrade-key", String.class, Duration.ofMinutes(1),
                    () -> Mono.just("fallback-val")).block();
            assertThat(val).isEqualTo("fallback-val");

            // 降级本地锁正常工作
            assertThat(cache.tryLock("degrade-lock", "t1", Duration.ofSeconds(5)).block()).isTrue();
            assertThat(cache.tryLock("degrade-lock", "t2", Duration.ofSeconds(5)).block()).isFalse();
            assertThat(cache.unlock("degrade-lock", "t1").block()).isTrue();
        }
    }

    // ==================== 4. RedisStreamQueue 本地降级与 Redis 模式测试 ====================

    @Nested
    @DisplayName("RedisStreamQueue（LocalBoundedStreamQueue 降级 + Mock Redis Streams）")
    class StreamQueueTests {

        @Test
        @DisplayName("无 Redis 时自动降级 LocalBoundedStreamQueue：boundedElastic 消费、手动 ACK 与有界背压")
        void localBoundedStreamConsumeManualAckAndCapacityBound() throws Exception {
            LocalBoundedStreamQueue bounded = new LocalBoundedStreamQueue(2, 16);
            RedisStreamQueue queue = new RedisStreamQueue(null, objectMapper, bounded);
            assertThat(queue.isRedisEnabled()).isFalse();

            // 有界容量保护：无消费者时塞满 2 条，第 3 条返回背压异常
            queue.publish("cap-stream", Map.of("n", "1")).block();
            queue.publish("cap-stream", Map.of("n", "2")).block();
            assertThatThrownBy(() -> queue.publish("cap-stream", Map.of("n", "3")).block())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("已满");

            // 手动 ACK 模式 + 验证执行线程为 boundedElastic
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<String> receivedId = new AtomicReference<>();
            AtomicReference<String> workerThread = new AtomicReference<>();

            RedisStreamQueue.ConsumerOptions manualOpts = new RedisStreamQueue.ConsumerOptions(
                    Duration.ofMillis(20), 4, Duration.ofSeconds(60), Duration.ofSeconds(60),
                    3, Duration.ofMillis(20), false);

            Disposable sub = queue.registerConsumer("work-stream", "g1", "c1", manualOpts, msg -> {
                receivedId.set(msg.id());
                workerThread.set(Thread.currentThread().getName());
                latch.countDown();
                return Mono.empty();
            });
            disposables.add(sub);

            String msgId = queue.publish("work-stream", Map.of("docId", "doc-100")).block();
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(receivedId.get()).isEqualTo(msgId);
            assertThat(workerThread.get()).contains("boundedElastic");

            // 未手动 ACK 前 pending 为 1，手动 ACK 后归零
            assertThat(bounded.getPendingCount("work-stream", "g1")).isEqualTo(1);
            assertThat(queue.ack("work-stream", "g1", msgId).block()).isEqualTo(1L);
            assertThat(bounded.getPendingCount("work-stream", "g1")).isZero();
        }

        @Test
        @DisplayName("本地队列超 3 次退避重试后自动进入 {stream}:dlq 并可观测")
        void localRetryExceedsThreeMovesToDlq() throws Exception {
            RedisStreamQueue queue = new RedisStreamQueue((ReactiveStringRedisTemplate) null, objectMapper);
            List<Integer> deliveryCounts = new CopyOnWriteArrayList<>();
            CountDownLatch dlqDone = new CountDownLatch(4);

            RedisStreamQueue.ConsumerOptions fastOpts = new RedisStreamQueue.ConsumerOptions(
                    Duration.ofMillis(15), 4, Duration.ofSeconds(60), Duration.ofSeconds(60),
                    3, Duration.ofMillis(15), true);

            Disposable sub = queue.registerConsumer("wiki-compile", "workers", "w1", fastOpts, msg -> {
                deliveryCounts.add(msg.deliveryCount());
                dlqDone.countDown();
                return Mono.error(new IllegalStateException("LLM 503 unavailable"));
            });
            disposables.add(sub);

            String originId = queue.publish("wiki-compile", Map.of("kbDocId", "doc-999")).block();
            assertThat(dlqDone.await(5, TimeUnit.SECONDS)).isTrue();

            // 等待最终入 DLQ + ACK 完成
            long deadline = System.currentTimeMillis() + 2000;
            while (queue.getDlqSize("wiki-compile").block() == 0L && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertThat(deliveryCounts).containsExactly(1, 2, 3, 4);
            assertThat(queue.getDlqSize("wiki-compile").block()).isEqualTo(1L);
            assertThat(queue.getLocalFallback().getPendingCount("wiki-compile", "workers")).isZero();

            List<RedisStreamQueue.StreamMessage> dlqMessages = queue.readDlq("wiki-compile", 10).block();
            assertThat(dlqMessages).hasSize(1);
            Map<String, String> payload = dlqMessages.get(0).payload();
            assertThat(payload)
                    .containsEntry("kbDocId", "doc-999")
                    .containsEntry("_dlq_origin_stream", "wiki-compile")
                    .containsEntry("_dlq_origin_id", originId)
                    .containsEntry("_dlq_attempts", "4");
            assertThat(payload.get("_dlq_error")).contains("LLM 503 unavailable");
        }

        @Test
        @DisplayName("本地队列支持超时 Pending 认领（autoClaimOnce 等价 XAUTOCLAIM）")
        void localIdlePendingAutoReclaim() throws Exception {
            LocalBoundedStreamQueue bounded = new LocalBoundedStreamQueue(16, 16);
            RedisStreamQueue queue = new RedisStreamQueue(null, objectMapper, bounded);

            CountDownLatch firstDelivered = new CountDownLatch(1);
            RedisStreamQueue.ConsumerOptions manualOpts = new RedisStreamQueue.ConsumerOptions(
                    Duration.ofMillis(15), 4, Duration.ofMillis(40), Duration.ofSeconds(60),
                    3, Duration.ofMillis(10), false);

            // 模拟消费者拿到消息后未 ACK（例如崩溃卡死）
            Disposable sub = queue.registerConsumer("reclaim-stream", "g1", "c-dead", manualOpts, msg -> {
                firstDelivered.countDown();
                return Mono.empty();
            });
            disposables.add(sub);

            queue.publish("reclaim-stream", Map.of("job", "reindex")).block();
            assertThat(firstDelivered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(bounded.getPendingCount("reclaim-stream", "g1")).isEqualTo(1);

            // 等待超过 autoClaimIdleTime(40ms) 后由新消费者 c-live 认领并成功 ACK
            Thread.sleep(60);
            RedisStreamQueue.ConsumerOptions autoAckOpts = new RedisStreamQueue.ConsumerOptions(
                    Duration.ofMillis(15), 4, Duration.ofMillis(40), Duration.ofSeconds(60),
                    3, Duration.ofMillis(10), true);
            AtomicReference<Integer> reclaimedDeliveryCount = new AtomicReference<>(0);

            Integer claimed = queue.autoClaimOnce("reclaim-stream", "g1", "c-live", autoAckOpts, msg -> {
                reclaimedDeliveryCount.set(msg.deliveryCount());
                return Mono.empty();
            }).block();

            assertThat(claimed).isEqualTo(1);
            assertThat(reclaimedDeliveryCount.get()).isEqualTo(2);
            assertThat(bounded.getPendingCount("reclaim-stream", "g1")).isZero();
        }

        @Test
        @DisplayName("Mock Redis 模式验证 XGROUP MKSTREAM（幂等忽略 BUSYGROUP）、XACK、XAUTOCLAIM 与 DLQ 观测")
        @SuppressWarnings("unchecked")
        void mockedRedisStreamCommands() {
            ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
            ReactiveStreamOperations<String, Object, Object> streamOps = mock(ReactiveStreamOperations.class);
            when(redis.opsForStream()).thenReturn(streamOps);

            // 1) XGROUP MKSTREAM（包含 BUSYGROUP 幂等忽略）
            ReactiveRedisConnection conn = mock(ReactiveRedisConnection.class);
            ReactiveStreamCommands streamCmds = mock(ReactiveStreamCommands.class);
            when(conn.streamCommands()).thenReturn(streamCmds);
            when(streamCmds.xGroupCreate(any(ByteBuffer.class), eq("g-rag"), any(ReadOffset.class), eq(true)))
                    .thenReturn(Mono.error(new RuntimeException("BUSYGROUP Consumer Group name already exists")));
            when(redis.execute(any(ReactiveRedisCallback.class)))
                    .thenAnswer(inv -> {
                        ReactiveRedisCallback<?> cb = inv.getArgument(0);
                        return Flux.from(cb.doInRedis(conn));
                    });

            RedisStreamQueue queue = new RedisStreamQueue(redis, objectMapper);
            assertThat(queue.isRedisEnabled()).isTrue();
            queue.ensureConsumerGroup("kb-events", "g-rag").block();
            verify(streamCmds, times(1))
                    .xGroupCreate(any(ByteBuffer.class), eq("g-rag"), any(ReadOffset.class), eq(true));

            // 2) publish (XADD) & ack (XACK)
            when(streamOps.add(any())).thenReturn(Mono.just(RecordId.of("1700000000000-0")));
            when(streamOps.acknowledge("kb-events", "g-rag", "1700000000000-0")).thenReturn(Mono.just(1L));

            assertThat(queue.publish("kb-events", Map.of("docId", "d1")).block()).isEqualTo("1700000000000-0");
            assertThat(queue.ack("kb-events", "g-rag", "1700000000000-0").block()).isEqualTo(1L);

            // 3) XAUTOCLAIM 认领成功并自动 XACK
            String claimJson = "[\"0-0\", [[\"1700000000001-0\", [\"kbDocId\", \"d2\"]]], []]";
            when(redis.execute(any(RedisScript.class), eq(List.of("kb-events")), anyList()))
                    .thenReturn(Flux.just(claimJson));
            when(streamOps.pending(eq("kb-events"), eq("g-rag"), any(Range.class), anyLong()))
                    .thenReturn(Mono.just(new PendingMessages("g-rag", List.of())));
            when(streamOps.acknowledge("kb-events", "g-rag", "1700000000001-0")).thenReturn(Mono.just(1L));

            AtomicReference<String> claimedDocId = new AtomicReference<>();
            Integer claimedCount = queue.autoClaimOnce(
                    "kb-events", "g-rag", "c-recover",
                    RedisStreamQueue.ConsumerOptions.defaults(),
                    msg -> {
                        claimedDocId.set(msg.payload().get("kbDocId"));
                        return Mono.empty();
                    }).block();

            assertThat(claimedCount).isEqualTo(1);
            assertThat(claimedDocId.get()).isEqualTo("d2");
            verify(streamOps, times(1)).acknowledge("kb-events", "g-rag", "1700000000001-0");

            // 4) DLQ 观测
            MapRecord<String, Object, Object> dlqRec = StreamRecords.mapBacked(Map.<Object, Object>of(
                    "kbDocId", "d3", "_dlq_attempts", "4", "_dlq_error", "timeout"))
                    .withStreamKey("kb-events:dlq")
                    .withId(RecordId.of("1700000000002-0"));
            when(streamOps.size("kb-events:dlq")).thenReturn(Mono.just(1L));
            when(streamOps.reverseRange(eq("kb-events:dlq"), any(Range.class), any(Limit.class)))
                    .thenReturn(Flux.just(dlqRec));

            assertThat(queue.getDlqSize("kb-events").block()).isEqualTo(1L);
            List<RedisStreamQueue.StreamMessage> dlq = queue.readDlq("kb-events", 5).block();
            assertThat(dlq).hasSize(1);
            assertThat(dlq.get(0).payload()).containsEntry("kbDocId", "d3").containsEntry("_dlq_error", "timeout");
        }
    }
}
