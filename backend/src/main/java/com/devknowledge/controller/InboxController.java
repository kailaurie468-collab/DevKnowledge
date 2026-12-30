package com.devknowledge.controller;

import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AdminSendEnvelopeRequest;
import com.devknowledge.dto.EnvelopeRevealResponse;
import com.devknowledge.dto.UserEnvelopeResponse;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.inbox.InboxService;
import jakarta.validation.Valid;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.UUID;

/**
 * 开发者信封 / 站内收件箱控制器（用户端 + 管理员发信端）。
 */
@RestController
@RequiredArgsConstructor
public class InboxController {

    private final InboxService inboxService;
    private final AdminAccessService adminAccessService;

    // ==================== 用户端端点 ====================

    @GetMapping("/api/inbox")
    public Mono<ResponseEntity<AdminPageResponse<UserEnvelopeResponse>>> listEnvelopes(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return resolveCurrentUserId()
                .flatMap(userId -> inboxService.listEnvelopes(userId, page, size))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/api/inbox/unread-count")
    public Mono<ResponseEntity<Map<String, Long>>> getUnreadCount() {
        return resolveCurrentUserId()
                .flatMap(inboxService::getUnreadCount)
                .map(count -> ResponseEntity.ok(Map.of("unreadCount", count)));
    }

    @PostMapping("/api/inbox/{id}/read")
    public Mono<ResponseEntity<UserEnvelopeResponse>> markRead(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> inboxService.markRead(userId, id))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/inbox/read-all")
    public Mono<ResponseEntity<Map<String, Integer>>> markAllRead() {
        return resolveCurrentUserId()
                .flatMap(inboxService::markAllRead)
                .map(updated -> ResponseEntity.ok(Map.of("updatedCount", updated)));
    }

    /**
     * 删除当前用户的单封已读信封（仅软删用户侧，双方均已删除时自动物理清理）。
     */
    @DeleteMapping("/api/inbox/{id}")
    public Mono<ResponseEntity<Map<String, Boolean>>> deleteEnvelope(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> inboxService.deleteUserEnvelope(userId, id))
                .thenReturn(ResponseEntity.ok(Map.of("deleted", true)));
    }

    /**
     * 一键清空当前用户收件箱中全部已读信封。
     */
    @DeleteMapping("/api/inbox/read")
    public Mono<ResponseEntity<Map<String, Integer>>> deleteAllReadEnvelopes() {
        return resolveCurrentUserId()
                .flatMap(inboxService::deleteAllReadUserEnvelopes)
                .map(count -> ResponseEntity.ok(Map.of("deletedCount", count)));
    }

    /**
     * 显式查看信封内加密 API Key（强制 Cache-Control: no-store 防止浏览器或代理缓存明文密钥）。
     */
    @PostMapping("/api/inbox/{id}/reveal")
    public Mono<ResponseEntity<EnvelopeRevealResponse>> revealPayload(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> inboxService.revealPayload(userId, id))
                .map(resp -> ResponseEntity.ok()
                        .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate")
                        .header(HttpHeaders.PRAGMA, "no-cache")
                        .body(resp));
    }

    /**
     * 将信封中的 API Key 一键导入为用户的 AI 服务商配置（默认不覆盖当前激活配置，可通过 activate=true 立即切换）。
     */
    @PostMapping("/api/inbox/{id}/import-ai-config")
    public Mono<ResponseEntity<InboxService.ImportAiConfigResult>> importToAiConfig(
            @PathVariable UUID id,
            @RequestBody(required = false) ImportAiConfigRequest body) {
        boolean activate = body != null && Boolean.TRUE.equals(body.getActivate());
        String customName = body != null ? body.getName() : null;
        return resolveCurrentUserId()
                .flatMap(userId -> inboxService.importPayloadToAiConfig(userId, id, activate, customName))
                .map(ResponseEntity::ok);
    }

    // ==================== 管理员端端点 ====================

    @PostMapping("/api/admin/inbox/send")
    public Mono<ResponseEntity<InboxService.AdminSendResult>> sendFromAdmin(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody AdminSendEnvelopeRequest request) {
        return requireAdmin(authorization)
                .flatMap(adminUserId -> inboxService.sendFromAdmin(adminUserId, request))
                .map(res -> ResponseEntity.status(HttpStatus.CREATED).body(res));
    }

    @GetMapping("/api/admin/inbox/sent")
    public Mono<ResponseEntity<AdminPageResponse<UserEnvelopeResponse>>> listSentEnvelopes(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return requireAdmin(authorization)
                .flatMap(ignored -> inboxService.listSentEnvelopes(page, size))
                .map(ResponseEntity::ok);
    }

    /**
     * 管理员删除单条已被收件人阅读的发件记录（仅软删管理侧，不影响用户收件箱及已发放/未领取额度或密钥）。
     */
    @DeleteMapping("/api/admin/inbox/sent/{id}")
    public Mono<ResponseEntity<Map<String, Boolean>>> deleteAdminSentEnvelope(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID id) {
        return requireAdmin(authorization)
                .flatMap(ignored -> inboxService.deleteAdminSentEnvelope(id))
                .thenReturn(ResponseEntity.ok(Map.of("deleted", true)));
    }

    /**
     * 管理员一键清空全部已被收件人阅读的发件记录。
     */
    @DeleteMapping("/api/admin/inbox/sent/read")
    public Mono<ResponseEntity<Map<String, Integer>>> deleteAllReadAdminSentEnvelopes(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return requireAdmin(authorization)
                .flatMap(ignored -> inboxService.deleteAllReadAdminSentEnvelopes())
                .map(count -> ResponseEntity.ok(Map.of("deletedCount", count)));
    }

    // ==================== 鉴权辅助 ====================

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
    public static class ImportAiConfigRequest {
        private Boolean activate;
        private String name;
    }
}
