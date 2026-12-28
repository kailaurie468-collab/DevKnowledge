package com.devknowledge.config;

import com.devknowledge.service.RequestTiming;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GlobalExceptionHandler - 异常分级映射与脱敏")
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    @DisplayName("IllegalArgumentException 映射为 400 且 message 为 null 时不抛 NPE")
    void handleIllegalArgumentException() {
        ResponseEntity<Map<String, Object>> withMessage =
                handler.handleIllegalArgumentException(new IllegalArgumentException("邮箱已被注册")).block();
        assertThat(withMessage).isNotNull();
        assertThat(withMessage.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(withMessage.getBody()).containsEntry("status", 400).containsEntry("message", "邮箱已被注册");

        ResponseEntity<Map<String, Object>> withNullMessage =
                handler.handleIllegalArgumentException(new IllegalArgumentException()).block();
        assertThat(withNullMessage).isNotNull();
        assertThat(withNullMessage.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(withNullMessage.getBody()).containsEntry("status", 400);
        assertThat((String) withNullMessage.getBody().get("message")).isNotBlank();
    }

    @Test
    @DisplayName("AccessDeniedException 映射为 403 且 null message 安全兜底")
    void handleAccessDeniedException() {
        ResponseEntity<Map<String, Object>> withMessage =
                handler.handleAccessDeniedException(new AccessDeniedException("无权访问他人知识库")).block();
        assertThat(withMessage).isNotNull();
        assertThat(withMessage.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(withMessage.getBody()).containsEntry("status", 403).containsEntry("message", "无权访问他人知识库");

        ResponseEntity<Map<String, Object>> withNullMessage =
                handler.handleAccessDeniedException(new AccessDeniedException(null)).block();
        assertThat(withNullMessage).isNotNull();
        assertThat(withNullMessage.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat((String) withNullMessage.getBody().get("message")).isNotBlank();
    }

    @Test
    @DisplayName("NoSuchElementException 映射为 404 且 null message 安全兜底")
    void handleNoSuchElementException() {
        ResponseEntity<Map<String, Object>> withMessage =
                handler.handleNoSuchElementException(new NoSuchElementException("用户不存在")).block();
        assertThat(withMessage).isNotNull();
        assertThat(withMessage.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(withMessage.getBody()).containsEntry("status", 404).containsEntry("message", "用户不存在");

        ResponseEntity<Map<String, Object>> withNullMessage =
                handler.handleNoSuchElementException(new NoSuchElementException()).block();
        assertThat(withNullMessage).isNotNull();
        assertThat(withNullMessage.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((String) withNullMessage.getBody().get("message")).isNotBlank();
    }

    @Test
    @DisplayName("ResponseStatusException 精准保留 401/403/404/429（不标记告警），5xx 标记 RequestTiming 触发入库告警")
    void handleResponseStatusException() {
        MockServerWebExchange exchange4xx = MockServerWebExchange.from(MockServerHttpRequest.get("/api/test").build());
        RequestTiming timing4xx = new RequestTiming("req-4xx", "GET", "/api/test", null, null);
        exchange4xx.getAttributes().put(RequestTiming.CONTEXT_KEY, timing4xx);

        ResponseEntity<Map<String, Object>> r401 =
                handler.handleResponseStatusException(
                        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录"), exchange4xx).block();
        assertThat(r401).isNotNull();
        assertThat(r401.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(r401.getBody()).containsEntry("status", 401).containsEntry("message", "未登录");
        assertThat(timing4xx.snapshot("ERROR", 401, null, null).errorCode()).isNull();

        ResponseEntity<Map<String, Object>> r429NoReason =
                handler.handleResponseStatusException(
                        new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS), exchange4xx).block();
        assertThat(r429NoReason).isNotNull();
        assertThat(r429NoReason.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat((String) r429NoReason.getBody().get("message")).contains("频繁");
        assertThat(timing4xx.snapshot("ERROR", 429, null, null).errorCode()).isNull();

        MockServerWebExchange exchange5xx = MockServerWebExchange.from(MockServerHttpRequest.get("/api/boom").build());
        RequestTiming timing5xx = new RequestTiming("req-5xx", "GET", "/api/boom", null, null);
        exchange5xx.getAttributes().put(RequestTiming.CONTEXT_KEY, timing5xx);

        ResponseEntity<Map<String, Object>> r500 =
                handler.handleResponseStatusException(
                        new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "SELECT * FROM users failed"),
                        exchange5xx).block();
        assertThat(r500).isNotNull();
        assertThat(r500.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(r500.getBody()).containsEntry("message", GlobalExceptionHandler.INTERNAL_ERROR_MESSAGE);
        assertThat((String) r500.getBody().get("message")).doesNotContain("SELECT");

        RequestTiming.Snapshot snap5xx = timing5xx.snapshot("ERROR", 500, null, null);
        assertThat(snap5xx.errorCode()).isEqualTo("ResponseStatusException");
        assertThat(snap5xx.errorStackTrace()).isNotBlank();
    }

    @Test
    @DisplayName("未知异常（含原始 SQL 报错与 NullPointerException）统一返回脱敏 500 并向 RequestTiming 写入异常快照")
    void handleUnknownExceptionMasksInternalDetails() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/kb").build());
        RequestTiming timing = new RequestTiming("req-500", "POST", "/api/kb", null, null);
        exchange.getAttributes().put(RequestTiming.CONTEXT_KEY, timing);

        RuntimeException sqlError = new RuntimeException(
                "org.postgresql.util.PSQLException: ERROR: relation \"user_ai_configs\" does not exist");
        ResponseEntity<Map<String, Object>> sqlResp = handler.handleException(sqlError, exchange).block();

        assertThat(sqlResp).isNotNull();
        assertThat(sqlResp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(sqlResp.getBody())
                .containsEntry("status", 500)
                .containsEntry("message", GlobalExceptionHandler.INTERNAL_ERROR_MESSAGE);
        assertThat((String) sqlResp.getBody().get("message"))
                .doesNotContain("PSQLException")
                .doesNotContain("user_ai_configs");

        RequestTiming.Snapshot snap = timing.snapshot("ERROR", 500, null, null);
        assertThat(snap.errorCode()).isEqualTo("RuntimeException");
        assertThat(snap.errorMessage()).contains("PSQLException");
        assertThat(snap.errorStackTrace()).contains("RuntimeException");

        ResponseEntity<Map<String, Object>> npeResp = handler.handleException(new NullPointerException(), null).block();
        assertThat(npeResp).isNotNull();
        assertThat(npeResp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(npeResp.getBody()).containsEntry("message", GlobalExceptionHandler.INTERNAL_ERROR_MESSAGE);
    }
}
