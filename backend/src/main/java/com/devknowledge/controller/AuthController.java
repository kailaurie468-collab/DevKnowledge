package com.devknowledge.controller;

import com.devknowledge.dto.*;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class AuthController {

    private static final int MAX_REGISTER_PER_MINUTE = 5;
    private static final int MAX_LOGIN_PER_MINUTE = 10;
    private static final int MAX_REFRESH_PER_MINUTE = 20;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final AuthService authService;
    private final IpRateLimiter ipRateLimiter;

    @PostMapping("/auth/register")
    public Mono<ResponseEntity<AuthResponse>> register(
            ServerWebExchange exchange,
            @Valid @RequestBody RegisterRequest req) {
        return Mono.defer(() -> {
            ServerHttpRequest request = exchange != null ? exchange.getRequest() : null;
            ipRateLimiter.checkLimit("auth:register", request, MAX_REGISTER_PER_MINUTE, RATE_LIMIT_WINDOW);
            String clientIp = ipRateLimiter.extractClientIp(request);
            Mono<AuthResponse> result = authService.register(req, clientIp);
            if (result == null) {
                result = authService.register(req);
            }
            return result.map(ResponseEntity::ok);
        });
    }

    @PostMapping("/auth/login")
    public Mono<ResponseEntity<AuthResponse>> login(
            ServerWebExchange exchange,
            @Valid @RequestBody LoginRequest req) {
        return Mono.defer(() -> {
            ServerHttpRequest request = exchange != null ? exchange.getRequest() : null;
            ipRateLimiter.checkLimit("auth:login", request, MAX_LOGIN_PER_MINUTE, RATE_LIMIT_WINDOW);
            String clientIp = ipRateLimiter.extractClientIp(request);
            Mono<AuthResponse> result = authService.login(req, clientIp);
            if (result == null) {
                result = authService.login(req);
            }
            return result.map(ResponseEntity::ok);
        });
    }

    @PostMapping("/auth/refresh")
    public Mono<ResponseEntity<AuthResponse>> refresh(
            ServerWebExchange exchange,
            @RequestBody(required = false) Map<String, String> body) {
        return Mono.defer(() -> {
            ServerHttpRequest request = exchange != null ? exchange.getRequest() : null;
            ipRateLimiter.checkLimit("auth:refresh", request, MAX_REFRESH_PER_MINUTE, RATE_LIMIT_WINDOW);
            String refreshToken = body != null ? body.get("refreshToken") : null;
            if (refreshToken == null || refreshToken.isBlank()) {
                return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Refresh token 不能为空"));
            }
            String clientIp = ipRateLimiter.extractClientIp(request);
            Mono<AuthResponse> result = authService.refresh(refreshToken, clientIp);
            if (result == null) {
                result = authService.refresh(refreshToken);
            }
            return result.map(ResponseEntity::ok);
        });
    }

    /** 保留无参重载以兼容既有单元测试直接调用 */
    public Mono<ResponseEntity<UserResponse>> getProfile() {
        return getProfile(null);
    }

    @GetMapping("/user/profile")
    public Mono<ResponseEntity<UserResponse>> getProfile(ServerWebExchange exchange) {
        String clientIp = exchange != null
                ? ipRateLimiter.extractClientIp(exchange.getRequest())
                : null;
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    if (clientIp == null) {
                        return authService.getProfile(userId);
                    }
                    Mono<UserResponse> result = authService.getProfile(userId, clientIp);
                    return result != null ? result : authService.getProfile(userId);
                })
                .map(ResponseEntity::ok);
    }

    /**
     * 统一从 Spring Security 响应式安全上下文提取已认证 userId，未登录返回 401。
     */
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
