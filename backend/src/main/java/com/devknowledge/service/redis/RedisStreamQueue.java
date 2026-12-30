package com.devknowledge.service.redis;

import com.devknowledge.service.SensitiveDataSanitizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 响应式 Redis Streams 可靠消息队列封装：
 * <ul>
 *     <li>启用 Redis 时：支持 {@code XGROUP CREATE ... MKSTREAM}、{@code XREADGROUP}、手动 {@code XACK}、
 *         定时 {@code XAUTOCLAIM(60s)} 认领僵死 Pending 消息、以及超 3 次指数退避重试自动转入 {@code {stream}:dlq}；</li>
 *     <li>未启用 Redis（{@code app.redis.enabled=false}）时：零 Redis 连接，自动无缝降级为
 *         {@link LocalBoundedStreamQueue}（有界队列 + {@code boundedElastic} + 同等 ACK / 认领 / 重试 / DLQ 语义）。</li>
 * </ul>
 */
@Service
public class RedisStreamQueue {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamQueue.class);

    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final Duration DEFAULT_AUTO_CLAIM_IDLE = Duration.ofSeconds(60);

    /**
     * 使用 Redis 6.2+ 原生 XAUTOCLAIM 命令的 Lua 封装，一次 RTT 返回认领结果 JSON。
     */
    private static final DefaultRedisScript<String> XAUTOCLAIM_LUA_SCRIPT = createAutoClaimScript();

    private volatile ReactiveStringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final LocalBoundedStreamQueue localFallback;
    private final Disposable.Composite activeSubscriptions = Disposables.composite();

    @Autowired
    public RedisStreamQueue(
            ObjectProvider<ReactiveStringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                objectMapper,
                new LocalBoundedStreamQueue());
    }

    public RedisStreamQueue(ReactiveStringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, new LocalBoundedStreamQueue());
    }

    public RedisStreamQueue(
            ReactiveStringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            LocalBoundedStreamQueue localFallback) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.localFallback = localFallback != null ? localFallback : new LocalBoundedStreamQueue();
    }

    // ==================== 公开数据模型与选项 ====================

    public record StreamMessage(
            String id,
            String stream,
            Map<String, String> payload,
            int deliveryCount,
            Instant receivedAt
    ) {
    }

    public record ConsumerOptions(
            Duration pollInterval,
            int batchSize,
            Duration autoClaimIdleTime,
            Duration autoClaimCheckInterval,
            int maxRetries,
            Duration retryBaseDelay,
            boolean autoAckOnSuccess
    ) {
        public static ConsumerOptions defaults() {
            return new ConsumerOptions(
                    Duration.ofMillis(200),
                    16,
                    DEFAULT_AUTO_CLAIM_IDLE,
                    DEFAULT_AUTO_CLAIM_IDLE,
                    DEFAULT_MAX_RETRIES,
                    Duration.ofMillis(500),
                    true
            );
        }
    }

    @FunctionalInterface
    public interface StreamMessageHandler {
        Mono<Void> handle(StreamMessage message);
    }

    // ==================== 公开队列 API ====================

    public boolean isRedisEnabled() {
        return this.redisTemplate != null;
    }

    /**
     * 运行期热切换 Redis Streams 客户端（传 {@code null} 时自动退化为本地有界内存队列）。
     */
    public void updateRedisTemplate(ReactiveStringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public LocalBoundedStreamQueue getLocalFallback() {
        return localFallback;
    }

    public static String dlqStreamName(String stream) {
        return stream + ":dlq";
    }

    /**
     * 向指定 Stream 投递消息（Redis 走 XADD，本地降级走有界内存队列）。
     */
    public Mono<String> publish(String stream, Map<String, String> payload) {
        if (stream == null || stream.isBlank()) {
            return Mono.error(new IllegalArgumentException("stream name must not be blank"));
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return localFallback.publish(stream, payload);
        }
        Map<String, String> safePayload = payload == null ? Map.of() : payload;
        return tpl.opsForStream()
                .add(StreamRecords.string(safePayload).withStreamKey(stream))
                .map(RecordId::getValue);
    }

    /**
     * 幂等创建消费组（{@code XGROUP CREATE <stream> <group> 0-0 MKSTREAM}），组已存在（BUSYGROUP）时静默忽略。
     */
    public Mono<Void> ensureConsumerGroup(String stream, String group) {
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        ByteBuffer keyBuf = ByteBuffer.wrap(stream.getBytes(StandardCharsets.UTF_8));
        return tpl.execute(connection ->
                        connection.streamCommands().xGroupCreate(keyBuf, group, ReadOffset.from("0-0"), true))
                .then()
                .onErrorResume(ex -> {
                    if (isBusyGroupError(ex)) {
                        return Mono.empty();
                    }
                    return Mono.error(ex);
                });
    }

    /**
     * 使用默认配置（60s XAUTOCLAIM、超 3 次退避入 DLQ、手动 XACK）注册流消费者。
     */
    public Disposable registerConsumer(
            String stream,
            String group,
            String consumerName,
            StreamMessageHandler handler) {
        return registerConsumer(stream, group, consumerName, ConsumerOptions.defaults(), handler);
    }

    /**
     * 注册流消费者并返回可取消句柄 {@link Disposable}。
     */
    public Disposable registerConsumer(
            String stream,
            String group,
            String consumerName,
            ConsumerOptions options,
            StreamMessageHandler handler) {
        Objects.requireNonNull(handler, "handler must not be null");
        ConsumerOptions opts = options != null ? options : ConsumerOptions.defaults();

        if (this.redisTemplate == null) {
            Disposable localSub = localFallback.registerConsumer(stream, group, consumerName, opts, handler);
            activeSubscriptions.add(localSub);
            return localSub;
        }

        Disposable.Composite consumerSub = Disposables.composite();

        // 先幂等执行 XGROUP MKSTREAM，再启动 XREADGROUP 消费循环与 60s 定时 XAUTOCLAIM 认领循环
        // 使用 repeatWhen + delayElements 替代 Flux.interval，避免单批处理/退避重试慢于轮询间隔时触发 OverflowException
        Disposable mainFlow = ensureConsumerGroup(stream, group)
                .thenMany(Mono.defer(() -> readGroupBatch(stream, group, consumerName, opts, handler)
                                .onErrorResume(err -> {
                                    log.warn("RedisStreamQueue 消费异常: stream={}, group={}, err={}",
                                            stream, group, SensitiveDataSanitizer.sanitize(err.getMessage()));
                                    return Mono.empty();
                                }))
                        .repeatWhen(completed -> completed.delayElements(opts.pollInterval(), Schedulers.parallel())))
                .subscribe();
        consumerSub.add(mainFlow);

        Disposable claimFlow = ensureConsumerGroup(stream, group)
                .thenMany(Mono.delay(opts.autoClaimCheckInterval(), Schedulers.parallel())
                        .then(Mono.defer(() -> autoClaimOnce(stream, group, consumerName, opts, handler)
                                .onErrorResume(err -> {
                                    log.warn("RedisStreamQueue XAUTOCLAIM 异常: stream={}, group={}, err={}",
                                            stream, group, SensitiveDataSanitizer.sanitize(err.getMessage()));
                                    return Mono.just(0);
                                })))
                        .repeat())
                .subscribe();
        consumerSub.add(claimFlow);

        activeSubscriptions.add(consumerSub);
        return consumerSub;
    }

    /**
     * 手动 ACK 指定消息（Redis 走 XACK，本地降级清理 Pending 集合）。
     */
    public Mono<Long> ack(String stream, String group, String messageId) {
        if (stream == null || group == null || messageId == null) {
            return Mono.just(0L);
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return localFallback.ack(stream, group, messageId);
        }
        return tpl.opsForStream()
                .acknowledge(stream, group, messageId)
                .defaultIfEmpty(0L);
    }

    /**
     * 执行单轮 {@code XAUTOCLAIM} 认领超时未 ACK 消息（默认最小空闲 60s）。
     * Redis 6.2+ 优先执行原生 XAUTOCLAIM，低版本自动降级为 XPENDING + XCLAIM；
     * 无 Redis 时委托 {@link LocalBoundedStreamQueue#reclaimIdlePending}。
     */
    public Mono<Integer> autoClaimOnce(
            String stream,
            String group,
            String consumerName,
            ConsumerOptions options,
            StreamMessageHandler handler) {
        ConsumerOptions opts = options != null ? options : ConsumerOptions.defaults();
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return localFallback.reclaimIdlePending(stream, group, consumerName, opts, handler);
        }

        List<String> args = List.of(
                group,
                consumerName,
                String.valueOf(opts.autoClaimIdleTime().toMillis()),
                "0-0",
                String.valueOf(opts.batchSize())
        );

        return tpl.execute(XAUTOCLAIM_LUA_SCRIPT, List.of(stream), args)
                .next()
                .flatMap(rawJson -> {
                    List<StreamMessage> claimed = parseAutoClaimJson(stream, rawJson);
                    if (claimed.isEmpty()) {
                        return Mono.just(0);
                    }
                    return processClaimedRedisMessages(stream, group, claimed, opts, handler);
                })
                .defaultIfEmpty(0)
                .onErrorResume(ex -> {
                    if (isUnknownAutoClaimCommand(ex)) {
                        return fallbackPendingClaim(stream, group, consumerName, opts, handler);
                    }
                    log.warn("XAUTOCLAIM 执行失败: stream={}, group={}, err={}",
                            stream, group, SensitiveDataSanitizer.sanitize(ex.getMessage()));
                    return Mono.just(0);
                });
    }

    /**
     * 观测指定 Stream 对应的死信队列 {@code {stream}:dlq} 最新消息（倒序返回最多 limit 条）。
     */
    public Mono<List<StreamMessage>> readDlq(String stream, int limit) {
        if (stream == null || stream.isBlank() || limit <= 0) {
            return Mono.just(List.of());
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return localFallback.readDlq(stream, limit);
        }
        String dlq = dlqStreamName(stream);
        return tpl.opsForStream()
                .reverseRange(dlq, Range.unbounded(), Limit.limit().count(limit))
                .map(record -> toStreamMessage(dlq, record, parseIntOrDefault(record.getValue().get("_dlq_attempts"), 1)))
                .collectList();
    }

    /**
     * 观测指定 Stream 对应的死信队列 {@code {stream}:dlq} 当前堆积条数。
     */
    public Mono<Long> getDlqSize(String stream) {
        if (stream == null || stream.isBlank()) {
            return Mono.just(0L);
        }
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return localFallback.getDlqSize(stream);
        }
        return tpl.opsForStream()
                .size(dlqStreamName(stream))
                .defaultIfEmpty(0L);
    }

    @PreDestroy
    public void shutdown() {
        activeSubscriptions.dispose();
    }

    // ==================== Redis Streams 内部拉取、重试与 DLQ ====================

    @SuppressWarnings("unchecked")
    private Mono<Void> readGroupBatch(
            String stream,
            String group,
            String consumerName,
            ConsumerOptions opts,
            StreamMessageHandler handler) {
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        StreamReadOptions readOptions = StreamReadOptions.empty().count(opts.batchSize());
        return tpl.opsForStream()
                .read(Consumer.from(group, consumerName), readOptions, StreamOffset.create(stream, ReadOffset.lastConsumed()))
                .concatMap(record -> {
                    StreamMessage msg = toStreamMessage(stream, record, 1);
                    return executeRedisMessageWithRetry(stream, group, msg, opts, handler);
                })
                .then();
    }

    private Mono<Integer> processClaimedRedisMessages(
            String stream,
            String group,
            List<StreamMessage> claimed,
            ConsumerOptions opts,
            StreamMessageHandler handler) {
        return Flux.fromIterable(claimed)
                .concatMap(msg -> lookupDeliveryCount(stream, group, msg.id())
                        .flatMap(deliveryCount -> {
                            int effectiveDeliveries = Math.max(2, deliveryCount);
                            StreamMessage updated = new StreamMessage(
                                    msg.id(), msg.stream(), msg.payload(), effectiveDeliveries, Instant.now());
                            if (effectiveDeliveries > opts.maxRetries()) {
                                return sendToRedisDlqAndAck(stream, group, updated,
                                        "Exceeded max retries via XAUTOCLAIM", effectiveDeliveries)
                                        .thenReturn(1);
                            }
                            return executeRedisMessageWithRetry(stream, group, updated, opts, handler)
                                    .thenReturn(1);
                        }))
                .reduce(0, Integer::sum);
    }

    private Mono<Integer> fallbackPendingClaim(
            String stream,
            String group,
            String consumerName,
            ConsumerOptions opts,
            StreamMessageHandler handler) {
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.just(0);
        }
        return tpl.opsForStream()
                .pending(stream, group, Range.unbounded(), opts.batchSize())
                .flatMap(pendingMessages -> {
                    List<RecordId> idleIds = new ArrayList<>();
                    for (PendingMessage pm : pendingMessages) {
                        if (pm.getElapsedTimeSinceLastDelivery().compareTo(opts.autoClaimIdleTime()) >= 0) {
                            idleIds.add(pm.getId());
                        }
                    }
                    if (idleIds.isEmpty()) {
                        return Mono.just(0);
                    }
                    return tpl.opsForStream()
                            .claim(stream, group, consumerName, opts.autoClaimIdleTime(), idleIds.toArray(RecordId[]::new))
                            .map(record -> toStreamMessage(stream, record, 2))
                            .collectList()
                            .flatMap(claimed -> processClaimedRedisMessages(stream, group, claimed, opts, handler));
                })
                .defaultIfEmpty(0);
    }

    private Mono<Integer> lookupDeliveryCount(String stream, String group, String messageId) {
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.just(1);
        }
        return tpl.opsForStream()
                .pending(stream, group, Range.closed(messageId, messageId), 1L)
                .map(pending -> {
                    for (PendingMessage pm : pending) {
                        if (messageId.equals(pm.getIdAsString())) {
                            return (int) pm.getTotalDeliveryCount();
                        }
                    }
                    return 1;
                })
                .onErrorReturn(1);
    }

    private Mono<Void> executeRedisMessageWithRetry(
            String stream,
            String group,
            StreamMessage initialMsg,
            ConsumerOptions opts,
            StreamMessageHandler handler) {
        return attemptRedisRecursive(stream, group, initialMsg, 0, opts, handler);
    }

    private Mono<Void> attemptRedisRecursive(
            String stream,
            String group,
            StreamMessage currentMsg,
            int retriesDone,
            ConsumerOptions opts,
            StreamMessageHandler handler) {
        return Mono.defer(() -> handler.handle(currentMsg))
                .then(Mono.defer(() -> opts.autoAckOnSuccess()
                        ? ack(stream, group, currentMsg.id()).then()
                        : Mono.empty()))
                .onErrorResume(err -> {
                    if (retriesDone < opts.maxRetries()) {
                        int nextRetry = retriesDone + 1;
                        long delayMs = opts.retryBaseDelay().toMillis() * (1L << Math.min(retriesDone, 10));
                        StreamMessage nextMsg = new StreamMessage(
                                currentMsg.id(),
                                currentMsg.stream(),
                                currentMsg.payload(),
                                currentMsg.deliveryCount() + 1,
                                Instant.now());
                        return Mono.delay(Duration.ofMillis(Math.max(1L, delayMs)), Schedulers.parallel())
                                .then(attemptRedisRecursive(stream, group, nextMsg, nextRetry, opts, handler));
                    }
                    String errReason = SensitiveDataSanitizer.sanitize(
                            err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName());
                    return sendToRedisDlqAndAck(stream, group, currentMsg, errReason, currentMsg.deliveryCount());
                });
    }

    private Mono<Void> sendToRedisDlqAndAck(
            String stream,
            String group,
            StreamMessage msg,
            String errorReason,
            int attempts) {
        Map<String, String> dlqPayload = new LinkedHashMap<>(msg.payload());
        dlqPayload.put("_dlq_origin_stream", stream);
        dlqPayload.put("_dlq_origin_id", msg.id());
        dlqPayload.put("_dlq_error", errorReason == null ? "unknown" : errorReason);
        dlqPayload.put("_dlq_attempts", String.valueOf(attempts));
        dlqPayload.put("_dlq_at", Instant.now().toString());

        String dlqStream = dlqStreamName(stream);
        ReactiveStringRedisTemplate tpl = this.redisTemplate;
        if (tpl == null) {
            return Mono.empty();
        }
        return tpl.opsForStream()
                .add(StreamRecords.string(dlqPayload).withStreamKey(dlqStream))
                .then(ack(stream, group, msg.id()))
                .then();
    }

    private List<StreamMessage> parseAutoClaimJson(String stream, String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            if (!root.isArray() || root.size() < 2) {
                return List.of();
            }
            JsonNode entriesNode = root.get(1);
            if (entriesNode == null || !entriesNode.isArray()) {
                return List.of();
            }
            List<StreamMessage> result = new ArrayList<>(entriesNode.size());
            for (JsonNode entry : entriesNode) {
                if (!entry.isArray() || entry.size() < 2) {
                    continue;
                }
                String id = entry.get(0).asText("");
                JsonNode kvNode = entry.get(1);
                if (id.isEmpty() || kvNode == null || !kvNode.isArray()) {
                    continue;
                }
                Map<String, String> payload = new LinkedHashMap<>();
                for (int i = 0; i + 1 < kvNode.size(); i += 2) {
                    payload.put(kvNode.get(i).asText(""), kvNode.get(i + 1).asText(""));
                }
                result.add(new StreamMessage(id, stream, Collections.unmodifiableMap(payload), 2, Instant.now()));
            }
            return result;
        } catch (Exception ex) {
            log.warn("解析 XAUTOCLAIM 响应失败: stream={}, err={}",
                    stream, SensitiveDataSanitizer.sanitize(ex.getMessage()));
            return List.of();
        }
    }

    private static StreamMessage toStreamMessage(
            String stream,
            MapRecord<String, Object, Object> record,
            int deliveryCount) {
        Map<String, String> payload = new LinkedHashMap<>();
        if (record.getValue() != null) {
            record.getValue().forEach((k, v) -> {
                if (k != null) {
                    payload.put(k.toString(), v != null ? v.toString() : "");
                }
            });
        }
        return new StreamMessage(
                record.getId().getValue(),
                stream,
                Collections.unmodifiableMap(payload),
                deliveryCount,
                Instant.now());
    }

    private static boolean isBusyGroupError(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String msg = cursor.getMessage();
            if (msg != null && msg.contains("BUSYGROUP")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isUnknownAutoClaimCommand(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String msg = cursor.getMessage();
            if (msg != null && (msg.contains("unknown command") || msg.contains("XAUTOCLAIM"))) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static int parseIntOrDefault(Object raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static DefaultRedisScript<String> createAutoClaimScript() {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setScriptText(
                "local res = redis.call('XAUTOCLAIM', KEYS[1], ARGV[1], ARGV[2], tonumber(ARGV[3]), ARGV[4], 'COUNT', tonumber(ARGV[5])) " +
                "return cjson.encode(res)");
        script.setResultType(String.class);
        return script;
    }
}
