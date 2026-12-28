package com.devknowledge.controller;

import com.devknowledge.dto.EvalInboxPageResponse;
import com.devknowledge.dto.EvalInboxTriageRequest;
import com.devknowledge.model.EvalBadcaseInbox;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.EvalBadcaseService;
import jakarta.validation.Valid;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * 管理员评测收件箱接口。
 * 统一先校验已登录（401），再强校验 AdminAccessService.isAdmin(authorization)（非管理员 403）。
 */
@RestController
@RequestMapping("/api/admin/eval-inbox")
@RequiredArgsConstructor
public class AdminEvalInboxController {

    private static final MediaType NDJSON_UTF8 = new MediaType("application", "x-ndjson", StandardCharsets.UTF_8);

    private final AdminAccessService adminAccessService;
    private final EvalBadcaseService evalBadcaseService;

    /** 分页筛选评测收件箱（支持 excludePositive=true 排除正向点赞记录，聚焦异常待归因队列） */
    @GetMapping
    public Mono<ResponseEntity<EvalInboxPageResponse>> listInbox(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String sourceType,
            @RequestParam(defaultValue = "false") boolean excludePositive,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return requireAdmin(authorization)
                .flatMap(ignored -> excludePositive
                        ? evalBadcaseService.listInbox(status, sourceType, true, page, size)
                        : evalBadcaseService.listInbox(status, sourceType, page, size))
                .map(ResponseEntity::ok);
    }

    /** 归因打标与状态流转 */
    @PatchMapping("/{id}")
    public Mono<ResponseEntity<EvalBadcaseInbox>> triageItem(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @Valid @RequestBody EvalInboxTriageRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> evalBadcaseService.triageItem(id, request))
                .map(ResponseEntity::ok);
    }

    /** 一键导出符合 eval-sample.schema.json 的 JSONL 文件 */
    @PostMapping("/export")
    public Mono<ResponseEntity<String>> exportJsonl(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) ExportRequest request) {
        List<UUID> ids = request != null ? request.getIds() : null;
        return requireAdmin(authorization)
                .flatMap(ignored -> evalBadcaseService.exportAsGoldenJsonl(ids))
                .map(jsonl -> {
                    int exportedCount = jsonl.isEmpty() ? 0 : jsonl.split("\n", -1).length;
                    return ResponseEntity.ok()
                            .contentType(NDJSON_UTF8)
                            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"golden-prod-badcases.jsonl\"")
                            .header("X-Exported-Count", String.valueOf(exportedCount))
                            .body(jsonl);
                });
    }

    /** 清理指定收件箱记录 */
    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deleteItem(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        return requireAdmin(authorization)
                .flatMap(ignored -> evalBadcaseService.deleteItem(id))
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
    public static class ExportRequest {
        private List<UUID> ids;
    }
}
