package com.devknowledge.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.dto.CreateDemoSessionRequest;
import com.devknowledge.dto.DemoSessionDetailResponse;
import com.devknowledge.dto.SendSessionMessageRequest;
import com.devknowledge.dto.UpdateDemoSessionRequest;
import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.DemoSession;
import com.devknowledge.service.DemoSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DemoSessionController - REST/SSE 7 大端点契约与 401/403/404/409/400 状态码映射")
class DemoSessionControllerTest {

    private DemoSessionService sessionService;
    private DemoSessionController controller;
    private UUID currentUserId;

    @BeforeEach
    void setUp() {
        sessionService = mock(DemoSessionService.class);
        controller = new DemoSessionController(sessionService);
        currentUserId = UUID.randomUUID();
    }

    private WebTestClient authenticatedClient() {
        return WebTestClient.bindToController(controller)
                .controllerAdvice(new GlobalExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                new UsernamePasswordAuthenticationToken(
                                        currentUserId, null, Collections.emptyList()))))
                .build();
    }

    private WebTestClient anonymousClient() {
        return WebTestClient.bindToController(controller)
                .controllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("未认证访问全部 7 个端点统一返回 401 Unauthorized")
    void unauthenticatedRequestsReturn401() {
        WebTestClient anon = anonymousClient();
        UUID sid = UUID.randomUUID();
        UUID mid = UUID.randomUUID();

        anon.post().uri("/api/demo-sessions").exchange().expectStatus().isUnauthorized();
        anon.get().uri("/api/demo-sessions").exchange().expectStatus().isUnauthorized();
        anon.get().uri("/api/demo-sessions/" + sid).exchange().expectStatus().isUnauthorized();
        anon.patch().uri("/api/demo-sessions/" + sid).exchange().expectStatus().isUnauthorized();
        anon.delete().uri("/api/demo-sessions/" + sid).exchange().expectStatus().isUnauthorized();
        anon.post().uri("/api/demo-sessions/" + sid + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("prompt", "hi"))
                .exchange()
                .expectStatus().isUnauthorized();
        anon.post().uri("/api/demo-sessions/" + sid + "/messages/" + mid + "/regenerate")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("POST / GET 分页 / GET 详情 / PATCH 更新（含显式 null 清空） / DELETE 204 全链路契约")
    void crudEndpointsFollowContract() {
        WebTestClient client = authenticatedClient();
        UUID sid = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-26T12:00:00Z");

        DemoSession session = new DemoSession();
        session.setId(sid);
        session.setUserId(currentUserId);
        session.setTitle("Hilt 多轮重构");
        session.setStatus("active");
        session.setLanguage("kotlin");
        session.setRetrievalSource("auto");
        session.setTopK(5);
        session.setCagMode(false);
        session.setMessageCount(2);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);

        // 1. POST /api/demo-sessions -> 201 Created
        when(sessionService.createSession(eq(currentUserId), any(CreateDemoSessionRequest.class)))
                .thenReturn(Mono.just(session));

        client.post()
                .uri("/api/demo-sessions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("title", "Hilt 多轮重构", "language", "kotlin", "cagMode", false))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.id").isEqualTo(sid.toString())
                .jsonPath("$.title").isEqualTo("Hilt 多轮重构")
                .jsonPath("$.retrievalSource").isEqualTo("auto");

        // 2. GET /api/demo-sessions?page=1&size=20&keyword=Hilt -> 200 OK
        Page<DemoSession> page = new Page<>(1, 20, 1);
        page.setRecords(List.of(session));
        when(sessionService.listSessions(currentUserId, 1, 20, "Hilt")).thenReturn(Mono.just(page));

        client.get()
                .uri("/api/demo-sessions?page=1&size=20&keyword=Hilt")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.records[0].id").isEqualTo(sid.toString())
                .jsonPath("$.total").isEqualTo(1);

        // 3. GET /api/demo-sessions/{id} -> 200 OK ({session, messages})
        DemoMessage m1 = new DemoMessage();
        m1.setId(UUID.randomUUID());
        m1.setSessionId(sid);
        m1.setRole("user");
        m1.setContent("把它改成 Hilt 注入");
        m1.setRewrittenQuery("将 ViewModel 改成 Hilt 依赖注入");
        m1.setCreatedAt(now);
        when(sessionService.getSessionDetail(currentUserId, sid))
                .thenReturn(Mono.just(new DemoSessionDetailResponse(session, List.of(m1))));

        client.get()
                .uri("/api/demo-sessions/" + sid)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.session.id").isEqualTo(sid.toString())
                .jsonPath("$.messages[0].content").isEqualTo("把它改成 Hilt 注入")
                .jsonPath("$.messages[0].rewrittenQuery").isEqualTo("将 ViewModel 改成 Hilt 依赖注入");

        // 4. PATCH /api/demo-sessions/{id}（验证 kbId:null 精确传递 kbIdPresent=true）
        when(sessionService.updateSession(eq(currentUserId), eq(sid), any(UpdateDemoSessionRequest.class)))
                .thenReturn(Mono.just(session));

        client.patch()
                .uri("/api/demo-sessions/" + sid)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"title\":\"新标题\",\"kbId\":null}")
                .exchange()
                .expectStatus().isOk();

        ArgumentCaptor<UpdateDemoSessionRequest> patchCaptor = ArgumentCaptor.forClass(UpdateDemoSessionRequest.class);
        verify(sessionService).updateSession(eq(currentUserId), eq(sid), patchCaptor.capture());
        assertThat(patchCaptor.getValue().getTitle()).isEqualTo("新标题");
        assertThat(patchCaptor.getValue().isKbIdPresent()).isTrue();
        assertThat(patchCaptor.getValue().getKbId()).isNull();
        assertThat(patchCaptor.getValue().isSkillIdPresent()).isFalse();

        // 5. DELETE /api/demo-sessions/{id} -> 204 No Content
        when(sessionService.deleteSession(currentUserId, sid)).thenReturn(Mono.empty());
        client.delete()
                .uri("/api/demo-sessions/" + sid)
                .exchange()
                .expectStatus().isNoContent();
    }

    @Test
    @DisplayName("SSE 发送消息与 regenerate 正常推送结构化事件流，且 403/404/409/400 精准映射 HTTP 状态码")
    void sseEndpointsAndErrorStatusCodesMapAccurately() {
        WebTestClient client = authenticatedClient();
        UUID sid = UUID.randomUUID();
        UUID mid = UUID.randomUUID();

        // 1. 正常 SSE 流式返回
        Flux<ServerSentEvent<String>> sseStream = Flux.just(
                ServerSentEvent.<String>builder()
                        .event("tool_call")
                        .data("{\"toolCallId\":\"call_1\",\"name\":\"search_kb\",\"arguments\":\"{\\\"query\\\":\\\"Hilt\\\"}\"}")
                        .build(),
                ServerSentEvent.<String>builder()
                        .event("tool_result")
                        .data("{\"toolCallId\":\"call_1\",\"name\":\"search_kb\",\"result\":\"命中文档\",\"isError\":false}")
                        .build(),
                ServerSentEvent.<String>builder().event("text").data("@HiltViewModel 代码").build(),
                ServerSentEvent.<String>builder()
                        .event("metadata")
                        .data("{\"sessionId\":\"" + sid + "\",\"messageId\":\"" + mid + "\"}")
                        .build(),
                ServerSentEvent.<String>builder().event("done").data("[DONE]").build()
        );
        when(sessionService.sendMessage(eq(currentUserId), eq(sid), any(SendSessionMessageRequest.class)))
                .thenReturn(sseStream);

        List<ServerSentEvent<String>> received = client.post()
                .uri("/api/demo-sessions/" + sid + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("prompt", "把它改成 Hilt 注入", "repairRound", 1, "cagMode", false))
                .exchange()
                .expectStatus().isOk()
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .getResponseBody()
                .collectList()
                .block();

        assertThat(received).isNotNull();
        assertThat(received).extracting(ServerSentEvent::event)
                .containsExactly("tool_call", "tool_result", "text", "metadata", "done");

        // 2. 越权 403 Forbidden
        UUID forbiddenSid = UUID.randomUUID();
        when(sessionService.getSessionDetail(currentUserId, forbiddenSid))
                .thenReturn(Mono.error(new AccessDeniedException("无权访问此会话")));
        client.get()
                .uri("/api/demo-sessions/" + forbiddenSid)
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.status").isEqualTo(403);

        // 3. 不存在 404 Not Found
        UUID missingSid = UUID.randomUUID();
        when(sessionService.regenerateMessage(currentUserId, missingSid, mid))
                .thenReturn(Flux.error(new NoSuchElementException("会话不存在")));
        client.post()
                .uri("/api/demo-sessions/" + missingSid + "/messages/" + mid + "/regenerate")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.status").isEqualTo(404);

        // 4. 同会话并发冲突 409 Conflict
        when(sessionService.regenerateMessage(currentUserId, sid, mid))
                .thenReturn(Flux.error(new ResponseStatusException(
                        HttpStatus.CONFLICT, "当前会话正在生成回答，请等待完成或停止后再试")));
        client.post()
                .uri("/api/demo-sessions/" + sid + "/messages/" + mid + "/regenerate")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.status").isEqualTo(409);

        // 5. repairRound > 2 参数非法 -> 400 Bad Request
        when(sessionService.sendMessage(eq(currentUserId), eq(sid), any(SendSessionMessageRequest.class)))
                .thenReturn(Flux.error(new IllegalArgumentException("自动修复轮次 repairRound 超出允许范围（允许 0..2）")));
        client.post()
                .uri("/api/demo-sessions/" + sid + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("prompt", "修复", "repairRound", 3))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.status").isEqualTo(400);
    }
}
