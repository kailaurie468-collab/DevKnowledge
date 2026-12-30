package com.devknowledge.controller;

import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.SendChatMessageRequest;
import com.devknowledge.dto.SupportChatMessageResponse;
import com.devknowledge.dto.SupportChatThreadResponse;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.chat.SupportChatService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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
 * 站内双向客服/开发者聊天控制器（普通用户端 + 管理员端）。
 */
@RestController
@RequiredArgsConstructor
public class SupportChatController {

    private final SupportChatService supportChatService;
    private final AdminAccessService adminAccessService;

    // ==================== 用户端端点 ====================

    @GetMapping("/api/chat/my-thread")
    public Mono<ResponseEntity<SupportChatThreadResponse>> getMyThread() {
        return resolveCurrentUserId()
                .flatMap(supportChatService::getOrCreateMyThread)
                .map(ResponseEntity::ok);
    }

    @GetMapping("/api/chat/my-thread/messages")
    public Mono<ResponseEntity<List<SupportChatMessageResponse>>> listMyMessages(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) UUID beforeId) {
        return resolveCurrentUserId()
                .flatMap(userId -> supportChatService.listMyMessages(userId, limit, beforeId))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/chat/my-thread/messages")
    public Mono<ResponseEntity<SupportChatMessageResponse>> sendMyMessage(
            @Valid @RequestBody SendChatMessageRequest request) {
        return resolveCurrentUserId()
                .flatMap(userId -> supportChatService.sendUserMessage(userId, request.getContent()))
                .map(resp -> ResponseEntity.status(HttpStatus.CREATED).body(resp));
    }

    @PostMapping("/api/chat/my-thread/read")
    public Mono<ResponseEntity<Void>> markMyThreadRead() {
        return resolveCurrentUserId()
                .flatMap(supportChatService::markMyThreadRead)
                .thenReturn(ResponseEntity.noContent().build());
    }

    // ==================== 管理员端端点 ====================

    @GetMapping("/api/admin/chat/threads")
    public Mono<ResponseEntity<AdminPageResponse<SupportChatThreadResponse>>> listAdminThreads(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return requireAdmin(authorization)
                .flatMap(ignored -> supportChatService.listAdminThreads(keyword, page, size))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/api/admin/chat/threads/{threadId}/messages")
    public Mono<ResponseEntity<List<SupportChatMessageResponse>>> listThreadMessages(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID threadId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) UUID beforeId) {
        return requireAdmin(authorization)
                .flatMap(ignored -> supportChatService.listThreadMessages(threadId, limit, beforeId))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/admin/chat/threads/{threadId}/reply")
    public Mono<ResponseEntity<SupportChatMessageResponse>> replyThread(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID threadId,
            @Valid @RequestBody SendChatMessageRequest request) {
        return requireAdmin(authorization)
                .flatMap(adminUserId -> supportChatService.sendAdminReply(adminUserId, threadId, request.getContent()))
                .map(resp -> ResponseEntity.status(HttpStatus.CREATED).body(resp));
    }

    @PostMapping("/api/admin/chat/threads/{threadId}/read")
    public Mono<ResponseEntity<Void>> markAdminThreadRead(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID threadId) {
        return requireAdmin(authorization)
                .flatMap(ignored -> supportChatService.markAdminThreadRead(threadId))
                .thenReturn(ResponseEntity.noContent().build());
    }

    @GetMapping("/api/admin/chat/unread-count")
    public Mono<ResponseEntity<Map<String, Long>>> getAdminUnreadCount(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return requireAdmin(authorization)
                .flatMap(ignored -> supportChatService.getAdminTotalUnreadCount())
                .map(count -> ResponseEntity.ok(Map.of("unreadCount", count)));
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
}
