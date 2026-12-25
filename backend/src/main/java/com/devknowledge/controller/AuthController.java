package com.devknowledge.controller;

import com.devknowledge.dto.*;
import com.devknowledge.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/auth/register")
    public Mono<ResponseEntity<AuthResponse>> register(@Valid @RequestBody RegisterRequest req) {
        return authService.register(req)
                .map(ResponseEntity::ok);
    }

    @PostMapping("/auth/login")
    public Mono<ResponseEntity<AuthResponse>> login(@Valid @RequestBody LoginRequest req) {
        return authService.login(req)
                .map(ResponseEntity::ok);
    }

    @PostMapping("/auth/refresh")
    public Mono<ResponseEntity<AuthResponse>> refresh(@RequestBody(required = false) Map<String, String> body) {
        String refreshToken = body != null ? body.get("refreshToken") : null;
        if (refreshToken == null || refreshToken.isBlank()) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Refresh token 不能为空"));
        }
        return authService.refresh(refreshToken)
                .map(ResponseEntity::ok);
    }

    @GetMapping("/user/profile")
    public Mono<ResponseEntity<UserResponse>> getProfile() {
        return resolveCurrentUserId()
                .flatMap(authService::getProfile)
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
