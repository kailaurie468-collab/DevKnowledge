package com.devknowledge.controller;

import com.devknowledge.dto.FeedbackRequest;
import com.devknowledge.model.UserFeedback;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.security.RequestObservabilityFilter;
import com.devknowledge.service.RequestObservabilityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 用户意见反馈接口。
 * 允许未登录用户提交，服务端执行 IP 滑动窗口限流与白名单类型校验，防止滥用与邮件轰炸。
 */
@RestController
@RequestMapping("/api/feedback")
@RequiredArgsConstructor
public class FeedbackController {

    private static final int MAX_FEEDBACK_PER_MINUTE = 10;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    private static final Set<String> ALLOWED_FEEDBACK_TYPES = Set.of(
            "FEATURE", "EXPERIENCE", "INACCURATE", "BUG", "OTHER"
    );

    private final RequestObservabilityService observabilityService;
    private final IpRateLimiter ipRateLimiter;

    @PostMapping
    public Mono<ResponseEntity<Void>> submit(
            ServerWebExchange exchange,
            @Valid @RequestBody FeedbackRequest request) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("feedback:submit", exchange.getRequest(),
                    MAX_FEEDBACK_PER_MINUTE, RATE_LIMIT_WINDOW);

            String normalizedType = normalizeAndValidateType(request.getFeedbackType());

            return resolveAuthenticatedUserId()
                    .flatMap(userIdOpt -> {
                        UserFeedback feedback = new UserFeedback();
                        feedback.setId(UUID.randomUUID());
                        feedback.setRequestId(resolveSafeRequestId(request.getRequestId(), exchange));
                        feedback.setUserId(userIdOpt.orElse(null));
                        feedback.setFeedbackType(normalizedType);
                        feedback.setContent(request.getContent().trim());
                        feedback.setContact(sanitizeSingleLine(request.getContact(), 255));
                        feedback.setPage(sanitizeSingleLine(request.getPage(), 512));
                        // 状态强制由服务端初始化为 NEW
                        feedback.setStatus("NEW");
                        feedback.setCreatedAt(Instant.now());

                        return observabilityService.submitFeedback(feedback)
                                .thenReturn(ResponseEntity.accepted().build());
                    });
        });
    }

    private String normalizeAndValidateType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            throw new IllegalArgumentException("反馈类型不能为空");
        }
        String normalized = rawType.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_FEEDBACK_TYPES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的反馈类型");
        }
        return normalized;
    }

    private Mono<Optional<UUID>> resolveAuthenticatedUserId() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(auth -> auth != null && auth.isAuthenticated() && auth.getPrincipal() != null)
                .map(auth -> {
                    Object principal = auth.getPrincipal();
                    if (principal instanceof UUID uuid) {
                        return Optional.of(uuid);
                    }
                    if (principal instanceof String text) {
                        try {
                            return Optional.of(UUID.fromString(text));
                        } catch (IllegalArgumentException ignored) {
                            return Optional.<UUID>empty();
                        }
                    }
                    return Optional.<UUID>empty();
                })
                .defaultIfEmpty(Optional.empty());
    }

    private String resolveSafeRequestId(String clientRequestId, ServerWebExchange exchange) {
        if (clientRequestId != null && !clientRequestId.isBlank()) {
            try {
                return UUID.fromString(clientRequestId.trim()).toString();
            } catch (IllegalArgumentException ignored) {
                // 忽略非法格式的客户端 requestId
            }
        }
        Object serverRequestId = exchange.getAttribute(RequestObservabilityFilter.REQUEST_ID_ATTRIBUTE);
        return serverRequestId instanceof String s && !s.isBlank() ? s : null;
    }

    private String sanitizeSingleLine(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        String cleaned = value.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) : cleaned;
    }
}
