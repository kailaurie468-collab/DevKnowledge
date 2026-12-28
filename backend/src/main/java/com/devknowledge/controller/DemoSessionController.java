package com.devknowledge.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.devknowledge.dto.CreateDemoSessionRequest;
import com.devknowledge.dto.DemoSessionDetailResponse;
import com.devknowledge.dto.SendSessionMessageRequest;
import com.devknowledge.dto.UpdateDemoSessionRequest;
import com.devknowledge.model.DemoSession;
import com.devknowledge.service.DemoSessionService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * 多轮对话会话管理与流式对话接口（/api/demo-sessions）。
 * <p>
 * 全部端点强制从 {@link ReactiveSecurityContextHolder} 提取已认证 {@code userId}：
 * - 未登录返回 401；
 * - 越权访问他人会话、知识库或 Skill 返回 403；
 * - 会话或消息不存在返回 404；
 * - 同一会话并发生成冲突返回 409；
 * - {@code repairRound} 超出 0..2 或参数非法返回 400。
 */
@RestController
@RequestMapping("/api/demo-sessions")
@RequiredArgsConstructor
public class DemoSessionController {

    private final DemoSessionService demoSessionService;

    /**
     * 创建新的多轮对话会话
     */
    @PostMapping
    public Mono<ResponseEntity<DemoSession>> createSession(
            @RequestBody(required = false) CreateDemoSessionRequest request) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoSessionService.createSession(userId, request))
                .map(created -> ResponseEntity.status(HttpStatus.CREATED).body(created));
    }

    /**
     * 分页查询用户的多轮对话会话列表（支持按标题 keyword 过滤）
     */
    @GetMapping
    public Mono<ResponseEntity<Page<DemoSession>>> listSessions(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoSessionService.listSessions(userId, page, size, keyword))
                .map(ResponseEntity::ok);
    }

    /**
     * 获取指定会话的元数据与完整历史消息列表
     */
    @GetMapping("/{id}")
    public Mono<ResponseEntity<DemoSessionDetailResponse>> getSession(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoSessionService.getSessionDetail(userId, id))
                .map(ResponseEntity::ok);
    }

    /**
     * 增量更新会话标题、状态或检索配置
     */
    @PatchMapping("/{id}")
    public Mono<ResponseEntity<DemoSession>> updateSession(
            @PathVariable UUID id,
            @RequestBody(required = false) UpdateDemoSessionRequest request) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoSessionService.updateSession(userId, id, request))
                .map(ResponseEntity::ok);
    }

    /**
     * 删除指定会话及其历史消息
     */
    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deleteSession(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> demoSessionService.deleteSession(userId, id))
                .thenReturn(ResponseEntity.noContent().build());
    }

    /**
     * SSE 流式发送多轮对话新消息
     */
    @PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> sendMessage(
            @PathVariable UUID id,
            @RequestBody(required = false) SendSessionMessageRequest request) {
        return Mono.defer(this::resolveCurrentUserId)
                .flatMapMany(userId -> demoSessionService.sendMessage(userId, id, request));
    }

    /**
     * SSE 流式重新生成指定助手回答（仅在正常完成时原子替换旧消息，中途取消绝不丢失原回答）
     */
    @PostMapping(value = "/{id}/messages/{msgId}/regenerate", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> regenerateMessage(
            @PathVariable UUID id,
            @PathVariable UUID msgId) {
        return Mono.defer(this::resolveCurrentUserId)
                .flatMapMany(userId -> demoSessionService.regenerateMessage(userId, id, msgId));
    }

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
