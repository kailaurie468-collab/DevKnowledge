package com.devknowledge.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    @DisplayName("ResponseStatusException 精准保留 401/403/404/429，并对 5xx 隐藏内部原因")
    void handleResponseStatusException() {
        ResponseEntity<Map<String, Object>> r401 =
                handler.handleResponseStatusException(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录")).block();
        assertThat(r401).isNotNull();
        assertThat(r401.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(r401.getBody()).containsEntry("status", 401).containsEntry("message", "未登录");

        ResponseEntity<Map<String, Object>> r429NoReason =
                handler.handleResponseStatusException(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS)).block();
        assertThat(r429NoReason).isNotNull();
        assertThat(r429NoReason.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat((String) r429NoReason.getBody().get("message")).contains("频繁");

        ResponseEntity<Map<String, Object>> r500 =
                handler.handleResponseStatusException(
                        new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "SELECT * FROM users failed")).block();
        assertThat(r500).isNotNull();
        assertThat(r500.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(r500.getBody()).containsEntry("message", GlobalExceptionHandler.INTERNAL_ERROR_MESSAGE);
        assertThat((String) r500.getBody().get("message")).doesNotContain("SELECT");
    }

    @Test
    @DisplayName("未知异常（含原始 SQL 报错与 NullPointerException）统一返回脱敏 500")
    void handleUnknownExceptionMasksInternalDetails() {
        RuntimeException sqlError = new RuntimeException(
                "org.postgresql.util.PSQLException: ERROR: relation \"user_ai_configs\" does not exist");
        ResponseEntity<Map<String, Object>> sqlResp = handler.handleException(sqlError).block();

        assertThat(sqlResp).isNotNull();
        assertThat(sqlResp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(sqlResp.getBody())
                .containsEntry("status", 500)
                .containsEntry("message", GlobalExceptionHandler.INTERNAL_ERROR_MESSAGE);
        assertThat((String) sqlResp.getBody().get("message"))
                .doesNotContain("PSQLException")
                .doesNotContain("user_ai_configs");

        ResponseEntity<Map<String, Object>> npeResp = handler.handleException(new NullPointerException()).block();
        assertThat(npeResp).isNotNull();
        assertThat(npeResp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(npeResp.getBody()).containsEntry("message", GlobalExceptionHandler.INTERNAL_ERROR_MESSAGE);
    }
}
