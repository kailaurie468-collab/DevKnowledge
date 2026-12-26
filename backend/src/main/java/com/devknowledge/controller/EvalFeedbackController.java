package com.devknowledge.controller;

import com.devknowledge.dto.EvalFeedbackRequest;
import com.devknowledge.security.RequestObservabilityFilter;
import com.devknowledge.service.EvalBadcaseService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 认证用户评测反馈接口（点赞/点踩与脱敏入箱）。
 * 未登录返回 401；对非本人 Demo 提交反馈由 Service 返回 403。
 */
@RestController
@RequestMapping("/api/eval-feedback")
@RequiredArgsConstructor
public class EvalFeedbackController {

    private final EvalBadcaseService evalBadcaseService;

    @PostMapping
    public Mono<ResponseEntity<Map<String, Object>>> submit(
            ServerWebExchange exchange,
            @Valid @RequestBody EvalFeedbackRequest request) {
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    if (request.getRequestId() == null || request.getRequestId().isBlank()) {
                        Object serverRequestId = exchange.getAttribute(RequestObservabilityFilter.REQUEST_ID_ATTRIBUTE);
                        if (serverRequestId instanceof String rid && !rid.isBlank()) {
                            request.setRequestId(rid.length() <= 64 ? rid : rid.substring(0, 64));
                        }
                    }
                    return evalBadcaseService.submitUserFeedback(userId, request);
                })
                .map(saved -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("id", saved.getId());
                    body.put("demoId", saved.getDemoId());
                    body.put("sourceType", saved.getSourceType());
                    body.put("status", saved.getStatus());
                    body.put("consentForEval", saved.getConsentForEval());
                    body.put("createdAt", saved.getCreatedAt());
                    return ResponseEntity.status(HttpStatus.CREATED).body(body);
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
