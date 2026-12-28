package com.devknowledge.controller;

import com.devknowledge.dto.AdminErrorResponse;
import com.devknowledge.dto.AdminFeedbackResponse;
import com.devknowledge.dto.AdminOverviewResponse;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AdminRequestTraceResponse;
import com.devknowledge.dto.AdminTraceDetailResponse;
import com.devknowledge.dto.AdminUserResponse;
import com.devknowledge.dto.FeedbackStatusRequest;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.AdminService;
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

import java.util.List;
import java.util.UUID;

/**
 * 开发者后台接口。
 * 不出现在普通用户导航中，先校验已登录（401），再校验配置邮箱白名单（403）。
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AdminAccessService adminAccessService;
    private final AdminService adminService;

    @GetMapping("/overview")
    public Mono<ResponseEntity<AdminOverviewResponse>> overview(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.getOverview())
                .map(ResponseEntity::ok);
    }

    /** 独立 LLM / Embedding Token 账单明细（区分真实 vs 估算，按模块拆解） */
    @GetMapping("/token-usage")
    public Mono<ResponseEntity<AdminService.AdminTokenUsageResponse>> tokenUsage(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.getTokenUsageSummary())
                .map(ResponseEntity::ok);
    }

    @GetMapping("/errors")
    public Mono<ResponseEntity<List<AdminErrorResponse>>> errors(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String requestId) {
        return requireAdmin(authorization)
                .flatMap(ignored -> (requestId != null && !requestId.isBlank())
                        ? adminService.listErrorsByRequestId(requestId)
                        : adminService.listErrors(limit))
                .map(ResponseEntity::ok);
    }

    /** 单条错误详情（含完整堆栈；非法 UUID 由 WebFlux 映射 400，记录不存在返回 404） */
    @GetMapping("/errors/{id}")
    public Mono<ResponseEntity<AdminErrorResponse>> errorDetail(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.getError(id.toString()))
                .map(ResponseEntity::ok)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "错误记录不存在")));
    }

    /** requestId 对应的请求链路（trace + spans） */
    @GetMapping("/traces/detail")
    public Mono<ResponseEntity<AdminTraceDetailResponse>> traceDetail(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam String requestId) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.getTraceDetail(requestId))
                .map(ResponseEntity::ok);
    }

    /** 用户列表（分页） */
    @GetMapping("/users")
    public Mono<ResponseEntity<AdminPageResponse<AdminUserResponse>>> users(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.listUsers(page, size))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/traces")
    public Mono<ResponseEntity<AdminPageResponse<AdminRequestTraceResponse>>> traces(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String filter,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1000") int slowMs) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.listTraces(page, size, filter, keyword, slowMs))
                .map(ResponseEntity::ok);
    }

    /** 反馈分页 + 状态筛选 */
    @GetMapping("/feedback")
    public Mono<ResponseEntity<AdminPageResponse<AdminFeedbackResponse>>> feedback(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.listFeedbackPage(page, size, status))
                .map(ResponseEntity::ok);
    }

    /** 反馈状态流转（非法 UUID 由 WebFlux 映射 400，记录不存在返回 404） */
    @PatchMapping("/feedback/{id}/status")
    public Mono<ResponseEntity<Void>> updateFeedbackStatus(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @Valid @RequestBody FeedbackStatusRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> adminService.updateFeedbackStatus(id.toString(), request.getStatus()))
                .map(updated -> updated > 0
                        ? ResponseEntity.ok().<Void>build()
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
}
