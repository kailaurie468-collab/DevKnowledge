package com.devknowledge.service.ws;

import com.devknowledge.service.redis.ReactiveCacheClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 实时通信 WebSocket 处理器（挂载于 {@code /api/ws/connect}）。
 * <p>
 * 安全与稳定性保障：
 * <ol>
 *     <li>CSWSH 防护：握手入口校验 {@code Origin} 白名单（与 {@code app.cors.allowed-origins} 保持一致，同时允许严格同源反代访问）；</li>
 *     <li>短命一次性 Ticket 鉴权：从 {@code ?ticket=...} 提取随机票据并通过 {@link ReactiveCacheClient} 原子消费后立即删除，
 *         非法、缺失或重复使用统一关闭码 {@code 4001}；</li>
 *     <li>心跳保活：响应客户端应用层 {@code ping -> pong}（兼容 Cloudflare Tunnel 100s 空闲断连保护）；</li>
 *     <li>全程非阻塞：所有会话收发和注册注销均在 Reactor 链完成，严禁阻塞 Netty EventLoop。</li>
 * </ol>
 */
@Component
public class AppWebSocketHandler implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(AppWebSocketHandler.class);

    public static final String TICKET_CACHE_PREFIX = "ws:ticket:";
    public static final String TICKET_LOCK_PREFIX = "ws:ticket:used:";
    public static final CloseStatus CLOSE_UNAUTHORIZED = new CloseStatus(4001, "Unauthorized");
    public static final int HEARTBEAT_INTERVAL_SECONDS = 25;
    private static final int MAX_INBOUND_TEXT_BYTES = 16 * 1024;
    private static final Duration TICKET_REPLAY_LOCK_TTL = Duration.ofSeconds(35);
    private static final String DEFAULT_ORIGIN = "http://localhost:5173";

    private final WsSessionRegistry sessionRegistry;
    private final ReactiveCacheClient reactiveCacheClient;
    private final ObjectMapper objectMapper;
    private final List<String> allowedOrigins;

    @Autowired
    public AppWebSocketHandler(
            WsSessionRegistry sessionRegistry,
            ReactiveCacheClient reactiveCacheClient,
            ObjectMapper objectMapper,
            @Value("${app.cors.allowed-origins:" + DEFAULT_ORIGIN + "}") String allowedOriginsConfig) {
        this(sessionRegistry, reactiveCacheClient, objectMapper, parseAllowedOrigins(allowedOriginsConfig));
    }

    public AppWebSocketHandler(
            WsSessionRegistry sessionRegistry,
            ReactiveCacheClient reactiveCacheClient,
            ObjectMapper objectMapper,
            List<String> allowedOrigins) {
        this.sessionRegistry = sessionRegistry;
        this.reactiveCacheClient = reactiveCacheClient;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.allowedOrigins = (allowedOrigins == null || allowedOrigins.isEmpty())
                ? List.of(DEFAULT_ORIGIN)
                : allowedOrigins.stream()
                        .map(AppWebSocketHandler::normalizeOrigin)
                        .filter(s -> !s.isEmpty())
                        .toList();
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        HttpHeaders headers = session.getHandshakeInfo().getHeaders();
        URI requestUri = session.getHandshakeInfo().getUri();
        String origin = headers.getOrigin();

        if (!isOriginAllowed(origin, requestUri, headers)) {
            log.warn("拒绝非法 Origin 的 WebSocket 握手: origin={}, uri={}", origin, requestUri.getPath());
            return session.close(CLOSE_UNAUTHORIZED);
        }

        String ticket = extractTicket(requestUri);
        if (ticket == null || ticket.isBlank() || ticket.length() > 128) {
            log.debug("WebSocket 握手缺少合法 ticket");
            return session.close(CLOSE_UNAUTHORIZED);
        }

        return consumeTicketAtomically(ticket, session.getId())
                .flatMap(principal -> bindAuthenticatedSession(session, principal))
                .switchIfEmpty(Mono.defer(() -> {
                    log.debug("WebSocket ticket 无效、已过期或已被消费: sessionId={}", session.getId());
                    return session.close(CLOSE_UNAUTHORIZED);
                }));
    }

    /**
     * 通过分布式/本地互斥锁 + 读取后立即淘汰，实现 30s Ticket 严格一次性原子消费（杜绝并发重放）。
     */
    Mono<TicketPrincipal> consumeTicketAtomically(String ticket, String sessionId) {
        String cacheKey = TICKET_CACHE_PREFIX + ticket;
        String lockKey = TICKET_LOCK_PREFIX + ticket;
        return reactiveCacheClient.tryLock(lockKey, sessionId, TICKET_REPLAY_LOCK_TTL)
                .flatMap(acquired -> {
                    if (!Boolean.TRUE.equals(acquired)) {
                        return Mono.empty();
                    }
                    return reactiveCacheClient.get(cacheKey, TicketPrincipal.class)
                            .flatMap(principal -> reactiveCacheClient.evict(cacheKey).thenReturn(principal))
                            .switchIfEmpty(reactiveCacheClient.evict(cacheKey).then(Mono.empty()));
                });
    }

    private Mono<Void> bindAuthenticatedSession(WebSocketSession session, TicketPrincipal principal) {
        WsSessionRegistry.SessionHandle handle =
                sessionRegistry.register(principal.userId(), session.getId(), principal.admin());

        // 握手建连后立即下发 connected 确认帧，便于前端切换在线状态与启动心跳
        sessionRegistry.sendToSession(handle, "connected", Map.of(
                "userId", principal.userId().toString(),
                "admin", principal.admin(),
                "heartbeatIntervalSeconds", HEARTBEAT_INTERVAL_SECONDS
        ));

        Mono<Void> outbound = session.send(
                handle.sink().asFlux().map(session::textMessage)
        );

        Mono<Void> inbound = session.receive()
                .doOnNext(message -> handleInboundFrame(handle, message))
                .then();

        return Mono.firstWithSignal(inbound, outbound)
                .doFinally(signalType -> sessionRegistry.unregister(principal.userId(), session.getId()));
    }

    private void handleInboundFrame(WsSessionRegistry.SessionHandle handle, WebSocketMessage message) {
        if (message.getType() != WebSocketMessage.Type.TEXT) {
            return;
        }
        String payloadText = message.getPayloadAsText();
        if (payloadText == null || payloadText.isBlank() || payloadText.length() > MAX_INBOUND_TEXT_BYTES) {
            return;
        }
        String trimmed = payloadText.trim();
        if ("ping".equalsIgnoreCase(trimmed)) {
            sessionRegistry.sendToSession(handle, "pong", Map.of());
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(trimmed);
            String type = root.path("type").asText("");
            if ("ping".equalsIgnoreCase(type)) {
                sessionRegistry.sendToSession(handle, "pong", Map.of());
            }
        } catch (Exception ignored) {
            // 忽略畸形客户端帧，避免中断正常长连接
        }
    }

    public boolean isOriginAllowed(String rawOrigin, URI requestUri, HttpHeaders headers) {
        // 本端点不依赖浏览器自动附带的 Cookie，而是依赖 30s 一次性随机 Ticket 鉴权：
        // 若反向代理（如 Caddy / Cloudflare Tunnel）剥离了 Origin 头，放行交由后续 Ticket 强校验；
        // 一旦携带 Origin（浏览器跨站请求必带），则严格校验白名单或同源，阻断 CSWSH。
        if (rawOrigin == null || rawOrigin.isBlank()) {
            return true;
        }
        String normalized = normalizeOrigin(rawOrigin);
        if (normalized.isEmpty()) {
            return true;
        }
        for (String allowed : allowedOrigins) {
            if ("*".equals(allowed) || allowed.equalsIgnoreCase(normalized)) {
                return true;
            }
        }
        // 兼容反向代理（Caddy / Cloudflare）同源部署场景：当 Origin 与请求 Host / X-Forwarded-Host 严格同主域时放行
        return isSameHostOrigin(normalized, requestUri, headers);
    }

    private boolean isSameHostOrigin(String normalizedOrigin, URI requestUri, HttpHeaders headers) {
        try {
            URI originUri = URI.create(normalizedOrigin);
            String originHost = originUri.getHost();
            String originScheme = originUri.getScheme();
            if (originHost == null || originScheme == null) {
                return false;
            }
            int originPort = normalizePort(originScheme, originUri.getPort());

            String forwardedProto = headers != null ? headers.getFirst("X-Forwarded-Proto") : null;
            String effectiveScheme = (forwardedProto != null && !forwardedProto.isBlank())
                    ? forwardedProto.split(",")[0].trim().toLowerCase(Locale.ROOT)
                    : (requestUri != null && requestUri.getScheme() != null ? requestUri.getScheme() : "http");

            // 依次尝试 X-Forwarded-Host（反代透传的公网域名）、Host 头与 requestUri.getHost()
            String forwardedHost = headers != null ? headers.getFirst("X-Forwarded-Host") : null;
            if (matchesAuthority(originHost, originPort, forwardedHost, effectiveScheme)) {
                return true;
            }
            String hostHeader = headers != null ? headers.getFirst(HttpHeaders.HOST) : null;
            if (matchesAuthority(originHost, originPort, hostHeader, effectiveScheme)) {
                return true;
            }
            if (requestUri != null && requestUri.getHost() != null) {
                int reqPort = normalizePort(effectiveScheme, requestUri.getPort());
                return originHost.equalsIgnoreCase(requestUri.getHost()) && originPort == reqPort;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean matchesAuthority(String originHost, int originPort, String rawAuthority, String effectiveScheme) {
        if (rawAuthority == null || rawAuthority.isBlank()) {
            return false;
        }
        String firstAuthority = rawAuthority.split(",")[0].trim();
        if (firstAuthority.isEmpty()) {
            return false;
        }
        try {
            URI parsed = URI.create("http://" + firstAuthority);
            if (parsed.getHost() == null) {
                return false;
            }
            int reqPort = parsed.getPort() != -1
                    ? parsed.getPort()
                    : normalizePort(effectiveScheme, -1);
            return originHost.equalsIgnoreCase(parsed.getHost()) && originPort == reqPort;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int normalizePort(String scheme, int port) {
        if (port > 0) {
            return port;
        }
        if (scheme == null) {
            return -1;
        }
        return switch (scheme.toLowerCase(Locale.ROOT)) {
            case "https", "wss" -> 443;
            case "http", "ws" -> 80;
            default -> -1;
        };
    }

    private static String extractTicket(URI uri) {
        if (uri == null) {
            return null;
        }
        MultiValueMap<String, String> queryParams = UriComponentsBuilder.fromUri(uri).build().getQueryParams();
        String ticket = queryParams.getFirst("ticket");
        return ticket != null ? ticket.trim() : null;
    }

    private static List<String> parseAllowedOrigins(String rawConfig) {
        if (rawConfig == null || rawConfig.isBlank()) {
            return List.of(DEFAULT_ORIGIN);
        }
        List<String> parsed = Arrays.stream(rawConfig.split(","))
                .map(AppWebSocketHandler::normalizeOrigin)
                .filter(origin -> !origin.isEmpty())
                .toList();
        return parsed.isEmpty() ? List.of(DEFAULT_ORIGIN) : parsed;
    }

    private static String normalizeOrigin(String origin) {
        if (origin == null) {
            return "";
        }
        String trimmed = origin.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * 短期 WebSocket 票据携带的用户身份载荷（序列化存入 ReactiveCacheClient）。
     */
    public record TicketPrincipal(UUID userId, boolean admin) {
    }
}
