package com.devknowledge.service.redis;

import com.devknowledge.service.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 无 Redis 时的有界本地流队列降级实现（有界容量 + {@link Schedulers#boundedElastic()} 执行 +
 * 手动 ACK / 超时 Pending 认领 / 退避重试 / 死信队列 {@code {stream}:dlq} 观测）。
 */
public class LocalBoundedStreamQueue {

    private static final Logger log = LoggerFactory.getLogger(LocalBoundedStreamQueue.class);

    public static final int DEFAULT_CAPACITY = 1024;
    public static final int DEFAULT_DLQ_CAPACITY = 512;

    private final int queueCapacity;
    private final int dlqCapacity;
    private final AtomicLong idSeq = new AtomicLong(0);

    private final ConcurrentHashMap<String, ArrayBlockingQueue<RedisStreamQueue.StreamMessage>> streams =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, PendingEntry>> pendingByGroup =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<RedisStreamQueue.StreamMessage>> dlqByStream =
            new ConcurrentHashMap<>();

    public LocalBoundedStreamQueue() {
        this(DEFAULT_CAPACITY, DEFAULT_DLQ_CAPACITY);
    }

    public LocalBoundedStreamQueue(int queueCapacity, int dlqCapacity) {
        this.queueCapacity = Math.max(1, queueCapacity);
        this.dlqCapacity = Math.max(1, dlqCapacity);
    }

    /**
     * 投递消息至有界内存队列；队列满时拒绝写入返回错误（提供明确背压保护，防止 OOM）。
     */
    public Mono<String> publish(String stream, Map<String, String> payload) {
        if (stream == null || stream.isBlank()) {
            return Mono.error(new IllegalArgumentException("stream name must not be blank"));
        }
        return Mono.fromCallable(() -> {
            ArrayBlockingQueue<RedisStreamQueue.StreamMessage> queue =
                    streams.computeIfAbsent(stream, k -> new ArrayBlockingQueue<>(queueCapacity));
            String id = System.currentTimeMillis() + "-" + idSeq.incrementAndGet();
            Map<String, String> copy = payload == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
            RedisStreamQueue.StreamMessage msg = new RedisStreamQueue.StreamMessage(id, stream, copy, 0, Instant.now());
            if (!queue.offer(msg)) {
                throw new IllegalStateException("LocalBoundedStreamQueue 已满(capacity=" + queueCapacity + "): stream=" + stream);
            }
            return id;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 在 {@link Schedulers#boundedElastic()} 上注册本地消费者，支持手动 ACK、退避重试、DLQ 与超时认领。
     */
    public Disposable registerConsumer(
            String stream,
            String group,
            String consumerName,
            RedisStreamQueue.ConsumerOptions options,
            RedisStreamQueue.StreamMessageHandler handler) {

        RedisStreamQueue.ConsumerOptions opts = options != null ? options : RedisStreamQueue.ConsumerOptions.defaults();
        String groupKey = groupKey(stream, group);
        pendingByGroup.computeIfAbsent(groupKey, k -> new ConcurrentHashMap<>());
        streams.computeIfAbsent(stream, k -> new ArrayBlockingQueue<>(queueCapacity));

        Disposable.Composite composite = Disposables.composite();

        // 1. 消费拉取循环（基于 repeatWhen + delayElements 串行节流，杜绝 Flux.interval 背压溢出）
        Disposable pollSub = Mono.defer(() -> drainAndProcessBatch(stream, group, consumerName, opts, handler)
                        .onErrorResume(err -> {
                            log.warn("LocalBoundedStreamQueue 消费循环异常: stream={}, err={}",
                                    stream, SensitiveDataSanitizer.sanitize(err.getMessage()));
                            return Mono.empty();
                        }))
                .repeatWhen(completed -> completed.delayElements(opts.pollInterval(), Schedulers.boundedElastic()))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
        composite.add(pollSub);

        // 2. 定时 Pending 超时认领循环（等价于 Redis XAUTOCLAIM(60s)，无背压溢出风险）
        Disposable reclaimSub = Mono.delay(opts.autoClaimCheckInterval(), Schedulers.boundedElastic())
                .then(Mono.defer(() -> reclaimIdlePending(stream, group, consumerName, opts, handler)
                        .onErrorResume(err -> {
                            log.warn("LocalBoundedStreamQueue 认领循环异常: stream={}, err={}",
                                    stream, SensitiveDataSanitizer.sanitize(err.getMessage()));
                            return Mono.just(0);
                        })))
                .repeat()
                .subscribe();
        composite.add(reclaimSub);

        return composite;
    }

    public Mono<Long> ack(String stream, String group, String messageId) {
        if (stream == null || group == null || messageId == null) {
            return Mono.just(0L);
        }
        return Mono.fromSupplier(() -> {
            ConcurrentHashMap<String, PendingEntry> pending = pendingByGroup.get(groupKey(stream, group));
            if (pending == null) {
                return 0L;
            }
            return pending.remove(messageId) != null ? 1L : 0L;
        });
    }

    public Mono<Integer> reclaimIdlePending(
            String stream,
            String group,
            String consumerName,
            RedisStreamQueue.ConsumerOptions options,
            RedisStreamQueue.StreamMessageHandler handler) {

        RedisStreamQueue.ConsumerOptions opts = options != null ? options : RedisStreamQueue.ConsumerOptions.defaults();
        ConcurrentHashMap<String, PendingEntry> pending = pendingByGroup.get(groupKey(stream, group));
        if (pending == null || pending.isEmpty()) {
            return Mono.just(0);
        }

        long now = System.currentTimeMillis();
        long minIdleMs = opts.autoClaimIdleTime().toMillis();
        List<PendingEntry> dueEntries = new ArrayList<>();

        for (PendingEntry entry : pending.values()) {
            if (dueEntries.size() >= opts.batchSize()) {
                break;
            }
            if (!entry.inFlight && (now - entry.lastDeliveredAtMillis) >= minIdleMs) {
                if (pending.computeIfPresent(entry.message.id(), (id, cur) -> {
                    if (!cur.inFlight && (now - cur.lastDeliveredAtMillis) >= minIdleMs) {
                        cur.inFlight = true;
                        cur.deliveryCount++;
                        cur.lastDeliveredAtMillis = now;
                        cur.consumerName = consumerName;
                        return cur;
                    }
                    return cur;
                }) != null && entry.inFlight) {
                    dueEntries.add(entry);
                }
            }
        }

        if (dueEntries.isEmpty()) {
            return Mono.just(0);
        }

        return Flux.fromIterable(dueEntries)
                .concatMap(entry -> {
                    if (entry.deliveryCount > opts.maxRetries()) {
                        pushToDlq(stream, entry.message, "Exceeded max delivery attempts on auto-claim", entry.deliveryCount);
                        pending.remove(entry.message.id());
                        return Mono.just(1);
                    }
                    RedisStreamQueue.StreamMessage redelivered = new RedisStreamQueue.StreamMessage(
                            entry.message.id(),
                            entry.message.stream(),
                            entry.message.payload(),
                            entry.deliveryCount,
                            Instant.now());
                    return executeWithRetryAndDlq(stream, group, entry, redelivered, opts, handler).thenReturn(1);
                })
                .reduce(0, Integer::sum);
    }

    public Mono<List<RedisStreamQueue.StreamMessage>> readDlq(String stream, int limit) {
        if (stream == null || stream.isBlank() || limit <= 0) {
            return Mono.just(List.of());
        }
        return Mono.fromSupplier(() -> {
            Deque<RedisStreamQueue.StreamMessage> dlq = dlqByStream.get(RedisStreamQueue.dlqStreamName(stream));
            if (dlq == null || dlq.isEmpty()) {
                return List.<RedisStreamQueue.StreamMessage>of();
            }
            List<RedisStreamQueue.StreamMessage> out = new ArrayList<>(Math.min(limit, dlq.size()));
            for (RedisStreamQueue.StreamMessage m : dlq) {
                if (out.size() >= limit) {
                    break;
                }
                out.add(m);
            }
            return out;
        });
    }

    public Mono<Long> getDlqSize(String stream) {
        if (stream == null || stream.isBlank()) {
            return Mono.just(0L);
        }
        return Mono.fromSupplier(() -> {
            Deque<RedisStreamQueue.StreamMessage> dlq = dlqByStream.get(RedisStreamQueue.dlqStreamName(stream));
            return dlq == null ? 0L : (long) dlq.size();
        });
    }

    public int getPendingCount(String stream, String group) {
        ConcurrentHashMap<String, PendingEntry> pending = pendingByGroup.get(groupKey(stream, group));
        return pending == null ? 0 : pending.size();
    }

    public int getQueuedCount(String stream) {
        ArrayBlockingQueue<RedisStreamQueue.StreamMessage> queue = streams.get(stream);
        return queue == null ? 0 : queue.size();
    }

    // ==================== 内部执行流水线 ====================

    private Mono<Void> drainAndProcessBatch(
            String stream,
            String group,
            String consumerName,
            RedisStreamQueue.ConsumerOptions opts,
            RedisStreamQueue.StreamMessageHandler handler) {

        ArrayBlockingQueue<RedisStreamQueue.StreamMessage> queue = streams.get(stream);
        if (queue == null || queue.isEmpty()) {
            return Mono.empty();
        }
        List<RedisStreamQueue.StreamMessage> batch = new ArrayList<>(opts.batchSize());
        queue.drainTo(batch, opts.batchSize());
        if (batch.isEmpty()) {
            return Mono.empty();
        }

        ConcurrentHashMap<String, PendingEntry> pending =
                pendingByGroup.computeIfAbsent(groupKey(stream, group), k -> new ConcurrentHashMap<>());

        return Flux.fromIterable(batch)
                .concatMap(rawMsg -> {
                    RedisStreamQueue.StreamMessage delivered = new RedisStreamQueue.StreamMessage(
                            rawMsg.id(), rawMsg.stream(), rawMsg.payload(), 1, Instant.now());
                    PendingEntry entry = new PendingEntry(delivered, consumerName, 1, System.currentTimeMillis(), true);
                    pending.put(delivered.id(), entry);
                    return executeWithRetryAndDlq(stream, group, entry, delivered, opts, handler);
                })
                .then();
    }

    private Mono<Void> executeWithRetryAndDlq(
            String stream,
            String group,
            PendingEntry entry,
            RedisStreamQueue.StreamMessage initialMessage,
            RedisStreamQueue.ConsumerOptions opts,
            RedisStreamQueue.StreamMessageHandler handler) {

        return attemptRecursive(stream, group, entry, initialMessage, 0, opts, handler);
    }

    private Mono<Void> attemptRecursive(
            String stream,
            String group,
            PendingEntry entry,
            RedisStreamQueue.StreamMessage currentMsg,
            int retriesDone,
            RedisStreamQueue.ConsumerOptions opts,
            RedisStreamQueue.StreamMessageHandler handler) {

        return Mono.defer(() -> handler.handle(currentMsg))
                .subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> {
                    entry.inFlight = false;
                    if (opts.autoAckOnSuccess()) {
                        return ack(stream, group, currentMsg.id()).then();
                    }
                    return Mono.empty();
                }))
                .onErrorResume(err -> {
                    if (retriesDone < opts.maxRetries()) {
                        int nextRetry = retriesDone + 1;
                        long delayMs = opts.retryBaseDelay().toMillis() * (1L << Math.min(retriesDone, 10));
                        entry.deliveryCount++;
                        entry.lastDeliveredAtMillis = System.currentTimeMillis();
                        RedisStreamQueue.StreamMessage nextMsg = new RedisStreamQueue.StreamMessage(
                                currentMsg.id(),
                                currentMsg.stream(),
                                currentMsg.payload(),
                                entry.deliveryCount,
                                Instant.now());
                        return Mono.delay(Duration.ofMillis(Math.max(1L, delayMs)), Schedulers.boundedElastic())
                                .then(attemptRecursive(stream, group, entry, nextMsg, nextRetry, opts, handler));
                    }

                    // 超过最大重试次数（默认 3 次）：写入 {stream}:dlq 并 ACK 原消息
                    String errMsg = SensitiveDataSanitizer.sanitize(
                            err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName());
                    pushToDlq(stream, currentMsg, errMsg, entry.deliveryCount);
                    entry.inFlight = false;
                    return ack(stream, group, currentMsg.id()).then();
                });
    }

    void pushToDlq(String stream, RedisStreamQueue.StreamMessage original, String errorReason, int attempts) {
        String dlqName = RedisStreamQueue.dlqStreamName(stream);
        Deque<RedisStreamQueue.StreamMessage> dlq = dlqByStream.computeIfAbsent(dlqName, k -> new ConcurrentLinkedDeque<>());

        Map<String, String> enriched = new LinkedHashMap<>(original.payload());
        enriched.put("_dlq_origin_stream", stream);
        enriched.put("_dlq_origin_id", original.id());
        enriched.put("_dlq_error", errorReason == null ? "unknown" : errorReason);
        enriched.put("_dlq_attempts", String.valueOf(attempts));
        enriched.put("_dlq_at", Instant.now().toString());

        String dlqId = System.currentTimeMillis() + "-" + idSeq.incrementAndGet();
        dlq.addFirst(new RedisStreamQueue.StreamMessage(
                dlqId, dlqName, Collections.unmodifiableMap(enriched), attempts, Instant.now()));
        while (dlq.size() > dlqCapacity) {
            dlq.pollLast();
        }
    }

    private static String groupKey(String stream, String group) {
        return stream + "::" + group;
    }

    private static final class PendingEntry {
        final RedisStreamQueue.StreamMessage message;
        volatile String consumerName;
        volatile int deliveryCount;
        volatile long lastDeliveredAtMillis;
        volatile boolean inFlight;

        PendingEntry(
                RedisStreamQueue.StreamMessage message,
                String consumerName,
                int deliveryCount,
                long lastDeliveredAtMillis,
                boolean inFlight) {
            this.message = message;
            this.consumerName = consumerName;
            this.deliveryCount = deliveryCount;
            this.lastDeliveredAtMillis = lastDeliveredAtMillis;
            this.inFlight = inFlight;
        }
    }
}
