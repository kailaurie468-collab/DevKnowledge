package com.devknowledge.controller;

import com.devknowledge.dto.CodeVerifyRequest;
import com.devknowledge.dto.CodeVerifyResponse;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.model.Demo;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.DemoService;
import com.devknowledge.service.sandbox.CodeVerificationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.UUID;

/**
 * Demo 生成与代码静态校验接口
 * 统一从 ReactiveSecurityContextHolder 读取已认证 userId（未认证返回 401），
 * 前置 AI 配置检查与代码校验均采用响应式非阻塞链路，绝不在 WebFlux 事件循环线程同步阻塞。
 */
@RestController
@RequestMapping("/api/demos")
public class DemoController {

    private static final int MAX_VERIFY_PER_MINUTE = 20;
    private static final Duration VERIFY_RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final DemoService demoService;
    private final CodeVerificationService codeVerificationService;
    private final IpRateLimiter ipRateLimiter;

    /**
     * 兼容既有仅测试 generate/CRUD 端点的单测构造器
     */
    public DemoController(DemoService demoService) {
        this(demoService, null, null);
    }

    @Autowired
    public DemoController(DemoService demoService,
                          @Autowired(required = false) CodeVerificationService codeVerificationService,
                          @Autowired(required = false) IpRateLimiter ipRateLimiter) {
        this.demoService = demoService;
        this.codeVerificationService = codeVerificationService;
        this.ipRateLimiter = ipRateLimiter;
    }

    /**
     * 流式生成 Demo（响应式前置鉴权与 AI 配置检查）
     */
    @PostMapping(value = "/generate", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> generate(@RequestBody GenerateDemoRequest req) {
        return Mono.defer(this::resolveCurrentUserId)
                .flatMap(userId -> demoService.hasAiConfig(userId)
                        .flatMap(hasConfig -> {
                            if (!Boolean.TRUE.equals(hasConfig)) {
                                return Mono.error(new IllegalArgumentException("请先在设置页配置 AI 服务商"));
                            }
                            return Mono.just(userId);
                        }))
                .flatMapMany(userId -> demoService.generateDemo(userId, req));
    }

    /**
     * 零 RCE 无外网受控静态代码校验（受 /api/** JWT 鉴权并接入 IpRateLimiter 每分钟 20 次限流）
     */
    @PostMapping("/verify")
    public Mono<ResponseEntity<CodeVerifyResponse>> verifyCode(
            ServerWebExchange exchange,
            @RequestBody(required = false) CodeVerifyRequest req) {
        return Mono.defer(this::resolveCurrentUserId)
                .flatMap(userId -> {
                    if (ipRateLimiter != null && exchange != null) {
                        ipRateLimiter.checkLimit(
                                "demos:verify",
                                exchange.getRequest(),
                                MAX_VERIFY_PER_MINUTE,
                                VERIFY_RATE_LIMIT_WINDOW);
                    }
                    if (codeVerificationService == null) {
                        return Mono.error(new ResponseStatusException(
                                HttpStatus.SERVICE_UNAVAILABLE, "代码静态校验服务暂不可用"));
                    }
                    return codeVerificationService.verify(req);
                })
                .map(ResponseEntity::ok);
    }

    @GetMapping
    public Mono<ResponseEntity<com.baomidou.mybatisplus.extension.plugins.pagination.Page<Demo>>> getDemos(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "6") int size,
            @RequestParam(required = false) String keyword) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoService.getUserDemos(userId, page, size, keyword))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/{id}")
    public Mono<ResponseEntity<Demo>> getDemo(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoService.getDemo(id, userId))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deleteDemo(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoService.deleteDemo(id, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    /**
     * 统一从 Spring Security 响应式安全上下文提取已认证 userId，未登录返回 401。
     */
    private Mono<UUID> resolveCurrentUserId() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(auth -> auth != null && auth.isAuthenticated() && auth.getPrincipal() != null)
                .mapNotNull(this::extractUuidPrincipal)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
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
