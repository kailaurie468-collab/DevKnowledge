package com.devknowledge.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 轻量内存 IP 滑动窗口限流器，用于保护公开接口（联网搜索、未登录错误上报、用户反馈等）。
 * 默认不信任可伪造的 X-Forwarded-For 请求头，仅在显式配置 app.security.trust-forwarded-headers=true 时读取代理头。
 */
@Component
public class IpRateLimiter {

    private static final int CLEANUP_INTERVAL_OPS = 512;
    private static final int MAX_TRACKED_BUCKETS = 10_000;

    private final Clock clock;
    private final boolean trustForwardedHeaders;
    private final ConcurrentHashMap<String, WindowBucket> buckets = new ConcurrentHashMap<>();
    private final AtomicInteger opCounter = new AtomicInteger(0);

    @Autowired
    public IpRateLimiter(
            @Value("${app.security.trust-forwarded-headers:false}") boolean trustForwardedHeaders) {
        this(Clock.systemUTC(), trustForwardedHeaders);
    }

    public IpRateLimiter(Clock clock, boolean trustForwardedHeaders) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    /**
     * 尝试为指定 key 申请一次配额；窗口内超过 maxRequests 返回 false。
     */
    public boolean tryAcquire(String key, int maxRequests, Duration window) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("限流 key 不能为空");
        }
        if (maxRequests <= 0) {
            throw new IllegalArgumentException("maxRequests 必须大于 0");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window 必须大于 0");
        }

        long now = clock.millis();
        long windowMs = window.toMillis();
        long cutoff = now - windowMs;

        if (opCounter.incrementAndGet() % CLEANUP_INTERVAL_OPS == 0 || buckets.size() > MAX_TRACKED_BUCKETS) {
            cleanupExpiredBuckets(now);
        }

        WindowBucket bucket = buckets.computeIfAbsent(key, k -> new WindowBucket(windowMs));
        synchronized (bucket) {
            bucket.windowMs = windowMs;
            bucket.lastSeenMs = now;
            while (!bucket.timestamps.isEmpty() && bucket.timestamps.peekFirst() <= cutoff) {
                bucket.timestamps.pollFirst();
            }
            if (bucket.timestamps.size() >= maxRequests) {
                return false;
            }
            bucket.timestamps.addLast(now);
            return true;
        }
    }

    /**
     * 按业务桶名 + 客户端 IP 尝试申请一次配额。
     */
    public boolean tryAcquire(String bucketName, String clientIp, int maxRequests, Duration window) {
        String safeBucket = (bucketName == null || bucketName.isBlank()) ? "default" : bucketName.trim();
        String safeIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        return tryAcquire(safeBucket + ":" + safeIp, maxRequests, window);
    }

    /**
     * 校验请求是否超出限流阈值，超限时抛出 HTTP 429 ResponseStatusException。
     */
    public void checkLimit(String bucketName, ServerHttpRequest request, int maxRequests, Duration window) {
        String clientIp = extractClientIp(request);
        if (!tryAcquire(bucketName, clientIp, maxRequests, window)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试");
        }
    }

    /**
     * 提取客户端 IP。默认取底层连接的 RemoteAddress，防止客户端伪造 X-Forwarded-For 绕过限流。
     */
    public String extractClientIp(ServerHttpRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (trustForwardedHeaders) {
            String forwardedFor = request.getHeaders().getFirst("X-Forwarded-For");
            if (forwardedFor != null && !forwardedFor.isBlank()) {
                String firstIp = forwardedFor.split(",")[0].trim();
                if (!firstIp.isEmpty()) {
                    return firstIp;
                }
            }
            String realIp = request.getHeaders().getFirst("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        if (remoteAddress.getAddress() != null) {
            return remoteAddress.getAddress().getHostAddress();
        }
        return remoteAddress.getHostString() != null ? remoteAddress.getHostString() : "unknown";
    }

    int trackedBucketCount() {
        return buckets.size();
    }

    private void cleanupExpiredBuckets(long now) {
        buckets.entrySet().removeIf(entry -> {
            WindowBucket bucket = entry.getValue();
            synchronized (bucket) {
                long cutoff = now - bucket.windowMs;
                while (!bucket.timestamps.isEmpty() && bucket.timestamps.peekFirst() <= cutoff) {
                    bucket.timestamps.pollFirst();
                }
                return bucket.timestamps.isEmpty() && (now - bucket.lastSeenMs) >= bucket.windowMs;
            }
        });
    }

    private static final class WindowBucket {
        private final Deque<Long> timestamps = new ArrayDeque<>();
        private long windowMs;
        private long lastSeenMs;

        private WindowBucket(long windowMs) {
            this.windowMs = windowMs;
        }
    }
}
