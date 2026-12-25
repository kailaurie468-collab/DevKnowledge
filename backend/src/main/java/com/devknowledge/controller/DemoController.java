package com.devknowledge.controller;

import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.model.Demo;
import com.devknowledge.service.DemoService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Demo 生成接口
 * 统一从 ReactiveSecurityContextHolder 读取已认证 userId（未认证返回 401），
 * 前置 AI 配置检查采用响应式 Mono.defer 链，绝不在 WebFlux 事件循环线程同步查库。
 */
@RestController
@RequestMapping("/api/demos")
@RequiredArgsConstructor
public class DemoController {

    private final DemoService demoService;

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
