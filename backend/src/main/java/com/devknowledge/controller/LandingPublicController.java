package com.devknowledge.controller;

import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.LandingFunClickService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * 独立技术展示页公开互动接口（全站「确实好玩」总计与每日限点 1 次）。
 * 允许匿名与已登录用户访问，服务端执行 IP 滑动窗口限流。
 */
@RestController
@RequestMapping("/api/public/landing")
@RequiredArgsConstructor
public class LandingPublicController {

    private static final int MAX_GET_PER_MINUTE = 60;
    private static final int MAX_POST_PER_MINUTE = 15;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final LandingFunClickService funClickService;
    private final IpRateLimiter ipRateLimiter;

    @GetMapping("/fun-clicks")
    public Mono<LandingFunClickService.FunClickStatus> getFunClicks(ServerWebExchange exchange) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("landing:fun:get", exchange.getRequest(),
                    MAX_GET_PER_MINUTE, RATE_LIMIT_WINDOW);
            String clientIp = ipRateLimiter.extractClientIp(exchange.getRequest());
            return resolveAuthenticatedUserId()
                    .flatMap(userIdOpt -> funClickService.getStatus(userIdOpt.orElse(null), clientIp));
        });
    }

    @PostMapping("/fun-clicks")
    public Mono<LandingFunClickService.FunClickStatus> clickFun(ServerWebExchange exchange) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("landing:fun:post", exchange.getRequest(),
                    MAX_POST_PER_MINUTE, RATE_LIMIT_WINDOW);
            String clientIp = ipRateLimiter.extractClientIp(exchange.getRequest());
            return resolveAuthenticatedUserId()
                    .flatMap(userIdOpt -> funClickService.recordClick(userIdOpt.orElse(null), clientIp));
        });
    }

    private Mono<Optional<UUID>> resolveAuthenticatedUserId() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(auth -> auth != null && auth.isAuthenticated() && auth.getPrincipal() != null)
                .map(auth -> {
                    Object principal = auth.getPrincipal();
                    if (principal instanceof UUID uuid) {
                        return Optional.of(uuid);
                    }
                    if (principal instanceof String text) {
                        try {
                            return Optional.of(UUID.fromString(text));
                        } catch (IllegalArgumentException ignored) {
                            return Optional.<UUID>empty();
                        }
                    }
                    return Optional.<UUID>empty();
                })
                .defaultIfEmpty(Optional.empty());
    }
}
