package com.devknowledge.controller;

import com.devknowledge.dto.ClientErrorReportRequest;
import com.devknowledge.model.ErrorReport;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.security.RequestObservabilityFilter;
import com.devknowledge.service.RequestObservabilityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 前端错误上报接口。
 * 允许未登录用户上报，服务端执行 IP 滑动窗口限流、不可信字段清洗与脱敏摘要保存。
 */
@RestController
@RequestMapping("/api/telemetry")
@RequiredArgsConstructor
public class TelemetryController {

    private static final int MAX_REPORTS_PER_MINUTE = 30;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    private static final long MAX_VALID_DURATION_MS = 86_400_000L;

    private final RequestObservabilityService observabilityService;
    private final IpRateLimiter ipRateLimiter;

    @PostMapping("/errors")
    public Mono<ResponseEntity<Void>> reportError(
            ServerWebExchange exchange,
            @Valid @RequestBody ClientErrorReportRequest request) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("telemetry:errors", exchange.getRequest(),
                    MAX_REPORTS_PER_MINUTE, RATE_LIMIT_WINDOW);

            return resolveAuthenticatedUserId()
                    .flatMap(userIdOpt -> {
                        ErrorReport report = new ErrorReport();
                        report.setId(UUID.randomUUID());
                        report.setRequestId(resolveSafeRequestId(request.getRequestId(), exchange));
                        report.setUserId(userIdOpt.orElse(null));
                        // 强制由服务端指定来源，避免客户端伪造 BACKEND 等内部来源
                        report.setSource("FRONTEND");
                        report.setStage(sanitizeSingleLine(request.getStage(), 64));
                        report.setErrorType(sanitizeSingleLine(request.getErrorType(), 128));
                        report.setErrorSummary(request.getErrorSummary());
                        report.setErrorDetail(request.getErrorDetail());
                        report.setMethod(sanitizeSingleLine(request.getMethod(), 16));
                        report.setPath(sanitizeSingleLine(request.getPath(), 512));
                        report.setPage(sanitizeSingleLine(request.getPage(), 512));
                        report.setAppVersion(sanitizeSingleLine(request.getAppVersion(), 128));
                        String ua = (request.getUserAgent() != null && !request.getUserAgent().isBlank())
                                ? request.getUserAgent()
                                : exchange.getRequest().getHeaders().getFirst(HttpHeaders.USER_AGENT);
                        report.setUserAgent(sanitizeSingleLine(ua, 512));
                        report.setEnvironment(sanitizeSingleLine(request.getEnvironment(), 64));
                        report.setDurationMs(sanitizeDuration(request.getDurationMs()));
                        report.setCreatedAt(Instant.now());

                        return observabilityService.reportError(report)
                                .thenReturn(ResponseEntity.accepted().build());
                    });
        });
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

    /**
     * 仅接受合法 UUID 格式的客户端 requestId，非法时回退到服务端观测过滤器生成的 UUID。
     */
    private String resolveSafeRequestId(String clientRequestId, ServerWebExchange exchange) {
        if (clientRequestId != null && !clientRequestId.isBlank()) {
            try {
                return UUID.fromString(clientRequestId.trim()).toString();
            } catch (IllegalArgumentException ignored) {
                // 忽略伪造或非法格式的 requestId
            }
        }
        Object serverRequestId = exchange.getAttribute(RequestObservabilityFilter.REQUEST_ID_ATTRIBUTE);
        return serverRequestId instanceof String s && !s.isBlank() ? s : null;
    }

    private Long sanitizeDuration(Long durationMs) {
        if (durationMs == null || durationMs < 0 || durationMs > MAX_VALID_DURATION_MS) {
            return null;
        }
        return durationMs;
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
