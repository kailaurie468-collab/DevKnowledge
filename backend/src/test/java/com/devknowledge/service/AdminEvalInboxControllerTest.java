package com.devknowledge.service;

import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.controller.AdminEvalInboxController;
import com.devknowledge.controller.EvalFeedbackController;
import com.devknowledge.dto.EvalInboxPageResponse;
import com.devknowledge.dto.EvalInboxTriageRequest;
import com.devknowledge.model.EvalBadcaseInbox;
import com.devknowledge.security.AdminAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("AdminEvalInboxController 与 EvalFeedbackController 鉴权与接口契约测试")
class AdminEvalInboxControllerTest {

    private AdminAccessService adminAccessService;
    private EvalBadcaseService evalBadcaseService;

    private static final String ADMIN_AUTH = "Bearer admin-token";
    private static final String USER_AUTH = "Bearer user-token";

    @BeforeEach
    void setUp() {
        adminAccessService = mock(AdminAccessService.class);
        evalBadcaseService = mock(EvalBadcaseService.class);
        when(adminAccessService.isAdmin(ADMIN_AUTH)).thenReturn(true);
        when(adminAccessService.isAdmin(USER_AUTH)).thenReturn(false);
    }

    private WebTestClient clientWithAuth(UUID principalUserId) {
        AdminEvalInboxController adminController = new AdminEvalInboxController(adminAccessService, evalBadcaseService);
        EvalFeedbackController feedbackController = new EvalFeedbackController(evalBadcaseService);

        WebFilter authContextFilter = (exchange, chain) -> {
            if (principalUserId == null) {
                return chain.filter(exchange);
            }
            var auth = new UsernamePasswordAuthenticationToken(principalUserId, null, List.of());
            return chain.filter(exchange)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth));
        };

        return WebTestClient.bindToController(adminController, feedbackController)
                .controllerAdvice(new GlobalExceptionHandler())
                .webFilter(authContextFilter)
                .build();
    }

    @Test
    @DisplayName("未登录访问 /api/admin/eval-inbox 和 /api/eval-feedback 返回 401")
    void unauthenticatedRequestsReturn401() {
        WebTestClient client = clientWithAuth(null);

        client.get().uri("/api/admin/eval-inbox")
                .exchange()
                .expectStatus().isUnauthorized();

        client.post().uri("/api/eval-feedback")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "demoId", UUID.randomUUID().toString(),
                        "rating", "thumbs_down"))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("非管理员访问 /api/admin/eval-inbox 全部端点返回 403 且不调用服务层")
    void nonAdminAccessReturns403ForAllAdminEndpoints() {
        WebTestClient client = clientWithAuth(UUID.randomUUID());
        UUID targetId = UUID.randomUUID();

        client.get().uri("/api/admin/eval-inbox")
                .header(HttpHeaders.AUTHORIZATION, USER_AUTH)
                .exchange()
                .expectStatus().isForbidden();

        client.patch().uri("/api/admin/eval-inbox/" + targetId)
                .header(HttpHeaders.AUTHORIZATION, USER_AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("attributionTag", "rerank", "status", "triaged"))
                .exchange()
                .expectStatus().isForbidden();

        client.post().uri("/api/admin/eval-inbox/export")
                .header(HttpHeaders.AUTHORIZATION, USER_AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("ids", List.of(targetId.toString())))
                .exchange()
                .expectStatus().isForbidden();

        client.delete().uri("/api/admin/eval-inbox/" + targetId)
                .header(HttpHeaders.AUTHORIZATION, USER_AUTH)
                .exchange()
                .expectStatus().isForbidden();

        verify(evalBadcaseService, never()).listInbox(any(), any(), eq(1), eq(20));
        verify(evalBadcaseService, never()).triageItem(any(), any());
        verify(evalBadcaseService, never()).exportAsGoldenJsonl(any());
        verify(evalBadcaseService, never()).deleteItem(any());
    }

    @Test
    @DisplayName("管理员可分页查询、归因打标、导出 JSONL 与删除记录")
    void adminEndpointsWorkEndToEnd() {
        UUID id = UUID.randomUUID();
        EvalBadcaseInbox item = new EvalBadcaseInbox();
        item.setId(id);
        item.setStatus("triaged");
        item.setAttributionTag("chunking");
        item.setCreatedAt(Instant.now());

        when(evalBadcaseService.listInbox("pending", "low_rerank", 1, 20))
                .thenReturn(Mono.just(new EvalInboxPageResponse(List.of(item), 1, 20, 1, 1, false, false)));
        when(evalBadcaseService.triageItem(eq(id), any(EvalInboxTriageRequest.class)))
                .thenReturn(Mono.just(item));
        String jsonl = "{\"sample_id\":\"dk-prod-1234567890ab\",\"source\":\"prod_badcase\"}";
        when(evalBadcaseService.exportAsGoldenJsonl(List.of(id)))
                .thenReturn(Mono.just(jsonl));
        when(evalBadcaseService.deleteItem(id))
                .thenReturn(Mono.just(true));

        WebTestClient client = clientWithAuth(UUID.randomUUID());

        client.get().uri("/api/admin/eval-inbox?status=pending&sourceType=low_rerank&page=1&size=20")
                .header(HttpHeaders.AUTHORIZATION, ADMIN_AUTH)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.total").isEqualTo(1)
                .jsonPath("$.items[0].id").isEqualTo(id.toString());

        client.patch().uri("/api/admin/eval-inbox/" + id)
                .header(HttpHeaders.AUTHORIZATION, ADMIN_AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("attributionTag", "chunking", "status", "triaged"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.attributionTag").isEqualTo("chunking");

        client.post().uri("/api/admin/eval-inbox/export")
                .header(HttpHeaders.AUTHORIZATION, ADMIN_AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("ids", List.of(id.toString())))
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Exported-Count", "1")
                .expectBody(String.class).isEqualTo(jsonl);

        client.delete().uri("/api/admin/eval-inbox/" + id)
                .header(HttpHeaders.AUTHORIZATION, ADMIN_AUTH)
                .exchange()
                .expectStatus().isNoContent();
    }

    @Test
    @DisplayName("普通用户提交本人反馈返回 201；跨用户触发 AccessDeniedException 返回 403")
    void evalFeedbackEndpointHandlesCreatedAndForbidden() {
        UUID userId = UUID.randomUUID();
        UUID demoId = UUID.randomUUID();
        UUID savedId = UUID.randomUUID();

        EvalBadcaseInbox saved = new EvalBadcaseInbox();
        saved.setId(savedId);
        saved.setDemoId(demoId);
        saved.setSourceType("user_thumbs_down");
        saved.setStatus("pending");
        saved.setConsentForEval(true);
        saved.setCreatedAt(Instant.now());

        when(evalBadcaseService.submitUserFeedback(eq(userId), any()))
                .thenReturn(Mono.just(saved));

        WebTestClient client = clientWithAuth(userId);
        client.post().uri("/api/eval-feedback")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "demoId", demoId.toString(),
                        "rating", "thumbs_down",
                        "reasonTag", "missed_doc",
                        "consentForEval", true))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.id").isEqualTo(savedId.toString())
                .jsonPath("$.sourceType").isEqualTo("user_thumbs_down");

        when(evalBadcaseService.submitUserFeedback(eq(userId), any()))
                .thenReturn(Mono.error(new AccessDeniedException("无权对该 Demo 提交评测反馈")));

        client.post().uri("/api/eval-feedback")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "demoId", UUID.randomUUID().toString(),
                        "rating", "thumbs_down"))
                .exchange()
                .expectStatus().isForbidden();
    }
}
