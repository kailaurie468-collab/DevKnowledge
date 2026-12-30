package com.devknowledge.controller;

import com.devknowledge.dto.RedisRuntimeStatusResponse;
import com.devknowledge.dto.RedisTestRequest;
import com.devknowledge.dto.RuntimeConfigItemResponse;
import com.devknowledge.dto.RuntimeConfigUpdateRequest;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.config.DynamicConfigService;
import com.devknowledge.service.redis.DynamicRedisManager;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 开发者后台：动态运行配置中心与 Redis 热切换接口。
 * 全部接口先校验已登录（401），再经 {@link AdminAccessService} 邮箱白名单强校验（403）。
 */
@RestController
@RequestMapping("/api/admin/configs")
@RequiredArgsConstructor
public class AdminConfigController {

    private final AdminAccessService adminAccessService;
    private final DynamicConfigService dynamicConfigService;
    private final DynamicRedisManager dynamicRedisManager;

    /** 管理后台配置总览响应（平铺列表 + 分类分组 + Redis 实时状态 + 核心 .env 只读摘要） */
    public record AdminConfigOverviewResponse(
            List<RuntimeConfigItemResponse> items,
            Map<String, List<RuntimeConfigItemResponse>> grouped,
            RedisRuntimeStatusResponse redisStatus,
            List<DynamicConfigService.EnvSecuritySummaryItem> envSecurity
    ) {
    }

    /**
     * 查询全部动态运行配置、Redis 实时状态及核心 .env 只读安全摘要。
     */
    @GetMapping
    public Mono<ResponseEntity<AdminConfigOverviewResponse>> listConfigs(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return requireAdmin(authorization)
                .map(ignored -> ResponseEntity.ok(buildOverviewResponse()));
    }

    /**
     * 批量更新动态配置并立即触发热生效（含 Redis 热启停/热重连）。
     */
    @PutMapping
    public Mono<ResponseEntity<AdminConfigOverviewResponse>> updateConfigs(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody RuntimeConfigUpdateRequest request) {
        return requireAdmin(authorization)
                .flatMap(adminUserId -> dynamicConfigService.updateConfigs(request.getItems(), adminUserId)
                        .onErrorMap(IllegalArgumentException.class,
                                ex -> new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage()))
                        .flatMap(updatedKeys -> dynamicRedisManager.awaitPendingSwitch()
                                .map(ignoredStatus -> ResponseEntity.ok(buildOverviewResponse()))));
    }

    /**
     * 对目标 Redis 实例执行 2s 超时 PING 连通性测试（临时连接池用完即毁，不影响当前线上状态）。
     */
    @PostMapping("/redis/test")
    public Mono<ResponseEntity<DynamicRedisManager.RedisTestResult>> testRedisConnection(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody RedisTestRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> {
                    String password = request.getPassword();
                    if ((password == null || password.isBlank()) && Boolean.TRUE.equals(request.getUseSavedPassword())) {
                        password = dynamicConfigService.getDecryptedSecret("redis.password");
                    }
                    int port = request.getPort() != null ? request.getPort() : 6379;
                    int database = request.getDatabase() != null ? request.getDatabase() : 0;
                    int timeoutMs = request.getTimeoutMs() != null ? request.getTimeoutMs() : 2000;
                    return dynamicRedisManager.testConnection(
                            request.getHost(), port, password, database, timeoutMs);
                })
                .map(ResponseEntity::ok);
    }

    /**
     * 强制从数据库重载所有动态配置并刷新全部监听器与 Redis 状态。
     */
    @PostMapping("/reload")
    public Mono<ResponseEntity<AdminConfigOverviewResponse>> reloadConfigs(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return requireAdmin(authorization)
                .flatMap(ignored -> dynamicConfigService.reloadFromDatabase()
                        .then(dynamicRedisManager.awaitPendingSwitch())
                        .map(ignoredStatus -> ResponseEntity.ok(buildOverviewResponse())));
    }

    private AdminConfigOverviewResponse buildOverviewResponse() {
        List<RuntimeConfigItemResponse> items = dynamicConfigService.listAdminConfigs();
        Map<String, List<RuntimeConfigItemResponse>> grouped = dynamicConfigService.groupAdminConfigs(items);
        return new AdminConfigOverviewResponse(
                items,
                grouped,
                dynamicRedisManager.getStatus(),
                dynamicConfigService.getEnvSecuritySummary()
        );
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
}
