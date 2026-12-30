package com.devknowledge.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import com.devknowledge.service.RequestTiming;
import com.devknowledge.service.SensitiveDataSanitizer;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * 全局异常处理器。
 * 精准区分 400 / 401 / 403 / 404 / 429 等客户端错误与 500 服务端错误，
 * 对未知异常统一返回脱敏提示，禁止向前端暴露原始 SQL、表结构或堆栈信息，并防范 message 为 null 时的 NPE。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    static final String INTERNAL_ERROR_MESSAGE = "服务器内部错误，请稍后重试";

    /**
     * 请求参数或业务校验异常 -> 400
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public Mono<ResponseEntity<Map<String, Object>>> handleIllegalArgumentException(IllegalArgumentException e) {
        String message = resolveMessage(e.getMessage(), "请求参数无效");
        log.warn("请求参数异常: {}", message);
        return Mono.just(buildResponse(HttpStatus.BAD_REQUEST, message));
    }

    /**
     * Bean Validation 参数校验异常 -> 400
     */
    @ExceptionHandler(WebExchangeBindException.class)
    public Mono<ResponseEntity<Map<String, Object>>> handleValidationException(WebExchangeBindException e) {
        String message = e.getFieldErrors().stream()
                .map(f -> f.getField() + ": " + resolveMessage(f.getDefaultMessage(), "格式不正确"))
                .reduce((a, b) -> a + "; " + b)
                .orElse("参数校验失败");
        log.warn("参数校验异常: {}", message);
        return Mono.just(buildResponse(HttpStatus.BAD_REQUEST, message));
    }

    /**
     * 越权或权限不足异常 -> 403
     */
    @ExceptionHandler(AccessDeniedException.class)
    public Mono<ResponseEntity<Map<String, Object>>> handleAccessDeniedException(AccessDeniedException e) {
        String message = resolveMessage(e.getMessage(), "无权访问该资源");
        log.warn("权限不足: {}", message);
        return Mono.just(buildResponse(HttpStatus.FORBIDDEN, message));
    }

    /**
     * 资源不存在异常 -> 404
     */
    @ExceptionHandler(NoSuchElementException.class)
    public Mono<ResponseEntity<Map<String, Object>>> handleNoSuchElementException(NoSuchElementException e) {
        String message = resolveMessage(e.getMessage(), "请求的资源不存在");
        log.warn("资源不存在: {}", message);
        return Mono.just(buildResponse(HttpStatus.NOT_FOUND, message));
    }

    /**
     * 显式 HTTP 状态异常（401 / 402 / 403 / 404 / 429 / 503 等）
     * 503 SERVICE_UNAVAILABLE 且带有明确业务提示时直接透传脱敏后的 reason 且不触发告警邮件风暴；
     * 其余 5xx 写入 RequestTiming 触发 error_reports 入库与邮件告警，4xx 维持不发邮件策略。
     */
    @ExceptionHandler(ResponseStatusException.class)
    public Mono<ResponseEntity<Map<String, Object>>> handleResponseStatusException(
            ResponseStatusException e, ServerWebExchange exchange) {
        HttpStatusCode status = e.getStatusCode();
        if (status.value() == HttpStatus.SERVICE_UNAVAILABLE.value()
                && e.getReason() != null
                && !e.getReason().isBlank()) {
            String sanitizedReason = SensitiveDataSanitizer.sanitize(e.getReason());
            log.warn("服务暂不可用(业务态 503): message={}", sanitizedReason);
            return Mono.just(buildResponse(status, sanitizedReason));
        }
        if (status.is5xxServerError()) {
            markTimingError(exchange, e);
            log.error("服务端状态异常: status={}", status.value(), e);
            return Mono.just(buildResponse(status, INTERNAL_ERROR_MESSAGE));
        }
        String fallback = defaultMessageForStatus(status.value());
        String message = resolveMessage(e.getReason(), fallback);
        log.warn("HTTP 状态异常: status={}, message={}", status.value(), message);
        return Mono.just(buildResponse(status, message));
    }

    /**
     * 兜底未知异常 -> 500 脱敏通用提示，同时标记 RequestTiming 让观测链路落库并触发告警邮件
     */
    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<Map<String, Object>>> handleException(
            Exception e, ServerWebExchange exchange) {
        markTimingError(exchange, e);
        log.error("未捕获异常", e);
        return Mono.just(buildResponse(HttpStatus.INTERNAL_SERVER_ERROR, INTERNAL_ERROR_MESSAGE));
    }

    private void markTimingError(ServerWebExchange exchange, Throwable error) {
        if (exchange == null || error == null) {
            return;
        }
        Object attr = exchange.getAttribute(RequestTiming.CONTEXT_KEY);
        if (attr instanceof RequestTiming timing) {
            timing.markError(error);
        }
    }

    private ResponseEntity<Map<String, Object>> buildResponse(HttpStatusCode status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("status", status.value());
        return ResponseEntity.status(status).body(body);
    }

    private String resolveMessage(String message, String fallback) {
        return (message != null && !message.isBlank()) ? message : fallback;
    }

    private String defaultMessageForStatus(int statusCode) {
        return switch (statusCode) {
            case 400 -> "请求参数无效";
            case 401 -> "未授权或登录已过期";
            case 402 -> "可用额度已用尽，请切换其他配置";
            case 403 -> "无权访问该资源";
            case 404 -> "请求的资源不存在";
            case 429 -> "请求过于频繁，请稍后再试";
            default -> "请求处理失败";
        };
    }
}
