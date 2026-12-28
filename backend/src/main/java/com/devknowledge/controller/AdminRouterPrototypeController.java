package com.devknowledge.controller;

import com.devknowledge.dto.RouterPrototypeOverviewResponse;
import com.devknowledge.dto.RouterPrototypeRequest;
import com.devknowledge.model.RouterPrototype;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.router.RouterPrototypeService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * 管理员动态路由原型管理接口：
 * 先校验已登录（401），再强校验 AdminAccessService.isAdmin(authorization)（非管理员 403）。
 */
@RestController
@RequestMapping("/api/admin/router-prototypes")
@RequiredArgsConstructor
public class AdminRouterPrototypeController {

    private final AdminAccessService adminAccessService;
    private final RouterPrototypeService routerPrototypeService;

    /** 获取内置原型统计与动态路由原型列表 */
    @GetMapping
    public Mono<ResponseEntity<RouterPrototypeOverviewResponse>> listOverview(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(required = false) String target) {
        return requireAdmin(authorization)
                .flatMap(ignored -> routerPrototypeService.listOverview(target))
                .map(ResponseEntity::ok);
    }

    /** 新增或从评测收件箱采纳动态路由原型并热生效 */
    @PostMapping
    public Mono<ResponseEntity<RouterPrototype>> createPrototype(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody RouterPrototypeRequest request) {
        return requireAdmin(authorization)
                .flatMap(adminId -> routerPrototypeService.createPrototype(adminId, request))
                .map(created -> ResponseEntity.status(HttpStatus.CREATED).body(created));
    }

    /** 启停指定动态原型并热刷新 L1 语义路由器 */
    @PatchMapping("/{id}")
    public Mono<ResponseEntity<RouterPrototype>> togglePrototype(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @Valid @RequestBody ToggleRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> routerPrototypeService.togglePrototype(id, Boolean.TRUE.equals(request.getEnabled())))
                .map(ResponseEntity::ok);
    }

    /** 删除指定动态原型并热刷新 L1 语义路由器 */
    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deletePrototype(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        return requireAdmin(authorization)
                .flatMap(ignored -> routerPrototypeService.deletePrototype(id))
                .map(deleted -> deleted
                        ? ResponseEntity.noContent().<Void>build()
                        : ResponseEntity.status(HttpStatus.NOT_FOUND).<Void>build());
    }

    private Mono<UUID> requireAdmin(String authorization) {
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    if (!adminAccessService.isAdmin(authorization)) {
                        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理员权限"));
                    }
                    return Mono.just(userId);
                });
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

    @Data
    public static class ToggleRequest {
        @NotNull(message = "enabled 不能为空")
        private Boolean enabled;
    }
}
