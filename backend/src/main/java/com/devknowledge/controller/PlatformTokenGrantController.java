package com.devknowledge.controller;

import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminCreateGrantRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminPlatformChannelRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminPlatformChannelResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminTokenGrantResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminTopUpGrantRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminUpdateGrantStatusRequest;
import com.devknowledge.dto.TokenGrantDtos.UserTokenGrantSummary;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 平台赞助 AI 通道与用户托管赠送 Token 额度账本控制器。
 */
@RestController
@RequiredArgsConstructor
public class PlatformTokenGrantController {

    private final PlatformTokenGrantService tokenGrantService;
    private final AdminAccessService adminAccessService;

    // ==================== 用户端：查看我的官方赠送额度 ====================

    @GetMapping("/api/grants/my")
    public Mono<ResponseEntity<List<UserTokenGrantSummary>>> listMyGrants() {
        return resolveCurrentUserId()
                .flatMap(tokenGrantService::listMyGrants)
                .map(ResponseEntity::ok);
    }

    // ==================== 管理端：平台赞助通道管理 ====================

    @GetMapping("/api/admin/grants/channels")
    public Mono<ResponseEntity<List<AdminPlatformChannelResponse>>> listChannels(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return requireAdminUserId(authorization)
                .then(tokenGrantService.listAdminChannels())
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/admin/grants/channels")
    public Mono<ResponseEntity<AdminPlatformChannelResponse>> createChannel(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody AdminPlatformChannelRequest request) {
        return requireAdminUserId(authorization)
                .then(tokenGrantService.createChannel(request))
                .map(res -> ResponseEntity.status(HttpStatus.CREATED).body(res));
    }

    @PutMapping("/api/admin/grants/channels/{id}")
    public Mono<ResponseEntity<AdminPlatformChannelResponse>> updateChannel(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody AdminPlatformChannelRequest request) {
        return requireAdminUserId(authorization)
                .then(tokenGrantService.updateChannel(id, request))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/api/admin/grants/channels/{id}")
    public Mono<ResponseEntity<Void>> deleteChannel(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID id) {
        return requireAdminUserId(authorization)
                .then(tokenGrantService.deleteChannel(id))
                .thenReturn(ResponseEntity.noContent().build());
    }

    @PostMapping("/api/admin/grants/channels/{id}/test")
    public Mono<ResponseEntity<AiConfigResponse.TestResult>> testChannel(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> body) {
        String model = body != null ? body.get("model") : null;
        return requireAdminUserId(authorization)
                .then(tokenGrantService.testChannel(id, model))
                .map(ResponseEntity::ok);
    }

    // ==================== 管理端：用户额度账本管理 ====================

    @GetMapping("/api/admin/grants")
    public Mono<ResponseEntity<AdminPageResponse<AdminTokenGrantResponse>>> listGrants(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(defaultValue = "ALL") String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return requireAdminUserId(authorization)
                .then(tokenGrantService.listAdminGrants(status, keyword, page, size))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/admin/grants")
    public Mono<ResponseEntity<AdminTokenGrantResponse>> createGrant(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody AdminCreateGrantRequest request) {
        return requireAdminUserId(authorization)
                .flatMap(adminId -> tokenGrantService.createGrantFromAdmin(adminId, request))
                .map(res -> ResponseEntity.status(HttpStatus.CREATED).body(res));
    }

    @PostMapping("/api/admin/grants/{id}/top-up")
    public Mono<ResponseEntity<AdminTokenGrantResponse>> topUpGrant(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody AdminTopUpGrantRequest request) {
        long delta = request != null && request.getAdditionalTokens() != null ? request.getAdditionalTokens() : 0L;
        return requireAdminUserId(authorization)
                .then(tokenGrantService.topUpGrant(id, delta))
                .map(ResponseEntity::ok);
    }

    @PatchMapping("/api/admin/grants/{id}/status")
    public Mono<ResponseEntity<AdminTokenGrantResponse>> updateGrantStatus(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody AdminUpdateGrantStatusRequest request) {
        String status = request != null ? request.getStatus() : null;
        return requireAdminUserId(authorization)
                .then(tokenGrantService.updateGrantStatus(id, status))
                .map(ResponseEntity::ok);
    }

    private Mono<UUID> requireAdminUserId(String authorization) {
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    if (!adminAccessService.isAdmin(authorization)) {
                        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可访问平台赞助额度管理"));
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
