package com.devknowledge.security;

import com.devknowledge.service.config.RuntimeConfigReader;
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
 * 默认不信任可伪造的代理转发头，仅在静态配置或运行期动态配置 security.trust_forwarded_headers=true 时读取代理头。
 */
@Component
public class IpRateLimiter {

    private static final int CLEANUP_INTERVAL_OPS = 512;
    private static final int MAX_TRACKED_BUCKETS = 10_000;
    private static final int MAX_CLIENT_IP_LENGTH = 64;
    private static final String CONFIG_TRUST_FORWARDED_HEADERS = "security.trust_forwarded_headers";

    private final Clock clock;
    private final boolean trustForwardedHeaders;
    private volatile RuntimeConfigReader runtimeConfigReader;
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
     * 可选注入动态运行配置读取器，用于热切换 security.trust_forwarded_headers。
     */
    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader runtimeConfigReader) {
        this.runtimeConfigReader = runtimeConfigReader;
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
     * 提取客户端 IP。
     * 默认取底层连接的 RemoteAddress，防止客户端伪造代理头绕过限流；
     * 当静态配置或运行期配置 security.trust_forwarded_headers=true 时，按优先级读取：
     * CF-Connecting-IP → True-Client-IP → X-Forwarded-For（首跳）→ X-Real-IP → RemoteAddress，
     * 并清洗为安全 IP 字符且截断至 64 字符以内。
     */
    public String extractClientIp(ServerHttpRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (shouldTrustForwardedHeaders()) {
            String cfIp = sanitizeHeaderIp(request.getHeaders().getFirst("CF-Connecting-IP"));
            if (cfIp != null) {
                return cfIp;
            }
            String trueClientIp = sanitizeHeaderIp(request.getHeaders().getFirst("True-Client-IP"));
            if (trueClientIp != null) {
                return trueClientIp;
            }
            String forwardedFor = request.getHeaders().getFirst("X-Forwarded-For");
            if (forwardedFor != null && !forwardedFor.isBlank()) {
                for (String hop : forwardedFor.split(",")) {
                    String candidate = sanitizeHeaderIp(hop);
                    if (candidate != null) {
                        return candidate;
                    }
                }
            }
            String realIp = sanitizeHeaderIp(request.getHeaders().getFirst("X-Real-IP"));
            if (realIp != null) {
                return realIp;
            }
        }
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        String rawRemote = remoteAddress.getAddress() != null
                ? remoteAddress.getAddress().getHostAddress()
                : remoteAddress.getHostString();
        String sanitizedRemote = sanitizeRemoteIp(rawRemote);
        return sanitizedRemote != null ? sanitizedRemote : "unknown";
    }

    private boolean shouldTrustForwardedHeaders() {
        RuntimeConfigReader reader = this.runtimeConfigReader;
        if (reader != null) {
            return reader.getBoolean(CONFIG_TRUST_FORWARDED_HEADERS, trustForwardedHeaders);
        }
        return trustForwardedHeaders;
    }

    /**
     * 清洗代理头中的客户端 IP：剥离引号、IPv6 方括号/端口与 IPv4 端口，仅允许合法 IP 字符 [0-9a-fA-F:.] 并截断至 64 字符。
     * 包含非法字符或不含 ./: 分隔符的脏值返回 null，以便降级至下一优先级头或 RemoteAddress。
     */
    private String sanitizeHeaderIp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String candidate = raw.trim();
        if (candidate.length() >= 2 && candidate.startsWith("\"") && candidate.endsWith("\"")) {
            candidate = candidate.substring(1, candidate.length() - 1).trim();
        }
        if (candidate.startsWith("[")) {
            int closeIdx = candidate.indexOf(']');
            if (closeIdx <= 1) {
                return null;
            }
            candidate = candidate.substring(1, closeIdx).trim();
        } else if (candidate.indexOf('.') >= 0) {
            int firstColon = candidate.indexOf(':');
            if (firstColon > 0 && firstColon == candidate.lastIndexOf(':')) {
                candidate = candidate.substring(0, firstColon).trim();
            }
        }
        int zoneIdx = candidate.indexOf('%');
        if (zoneIdx > 0) {
            candidate = candidate.substring(0, zoneIdx);
        }
        if (candidate.isEmpty()) {
            return null;
        }
        boolean hasSeparator = false;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean valid = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == '.'
                    || c == ':';
            if (!valid) {
                return null;
            }
            if (c == '.' || c == ':') {
                hasSeparator = true;
            }
        }
        if (!hasSeparator) {
            return null;
        }
        return candidate.length() > MAX_CLIENT_IP_LENGTH
                ? candidate.substring(0, MAX_CLIENT_IP_LENGTH)
                : candidate;
    }

    private String sanitizeRemoteIp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String candidate = raw.trim();
        int zoneIdx = candidate.indexOf('%');
        if (zoneIdx > 0) {
            candidate = candidate.substring(0, zoneIdx);
        }
        StringBuilder sb = new StringBuilder(Math.min(candidate.length(), MAX_CLIENT_IP_LENGTH));
        for (int i = 0; i < candidate.length() && sb.length() < MAX_CLIENT_IP_LENGTH; i++) {
            char c = candidate.charAt(i);
            if ((c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || c == '.'
                    || c == ':'
                    || c == '-') {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? null : sb.toString();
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
