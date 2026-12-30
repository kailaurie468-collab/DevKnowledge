package com.devknowledge.controller;

import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.ws.AppWebSocketHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * WebSocket 短期一次性票据签发接口。
 * 避免在 WS 握手 URL 中直接暴露长效 JWT（防止进入反向代理/Cloudflare 访问日志）。
 */
@RestController
@RequestMapping("/api/ws")
@RequiredArgsConstructor
public class WsTicketController {

    private static final int TICKET_BYTES = 32;
    private static final Duration TICKET_TTL = Duration.ofSeconds(30);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ReactiveCacheClient reactiveCacheClient;
    private final AdminAccessService adminAccessService;

    @PostMapping("/ticket")
    public Mono<ResponseEntity<Map<String, Object>>> issueTicket(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    boolean isAdmin = adminAccessService.isAdmin(authorization);
                    String ticket = generateSecureTicket();
                    AppWebSocketHandler.TicketPrincipal principal =
                            new AppWebSocketHandler.TicketPrincipal(userId, isAdmin);
                    String cacheKey = AppWebSocketHandler.TICKET_CACHE_PREFIX + ticket;
                    return reactiveCacheClient.put(cacheKey, principal, TICKET_TTL)
                            .thenReturn(ResponseEntity.ok()
                                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                                    .body(Map.<String, Object>of(
                                            "ticket", ticket,
                                            "expiresInSeconds", TICKET_TTL.toSeconds()
                                    )));
                });
    }

    private String generateSecureTicket() {
        byte[] bytes = new byte[TICKET_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Mono<UUID> resolveCurrentUserId() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(auth -> auth != null && auth.isAuthenticated() && auth.getPrincipal() != null)
                .mapNotNull(this::extractUuidPrincipal)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期")));
    }

    private UUID extractUuidPrincipal(Authentication authentication) {
        Object principal = authentication.getPrincipal();
        if (principal instanceof UUID uuid) {
            return uuid;
        }
        if (principal instanceof String text) {
            try {
                return UUID.fromString(text);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }
}
