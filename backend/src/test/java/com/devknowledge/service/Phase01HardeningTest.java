package com.devknowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.config.CorsConfig;
import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.controller.AdminController;
import com.devknowledge.controller.KbController;
import com.devknowledge.mapper.ErrorReportMapper;
import com.devknowledge.mapper.RequestSpanMapper;
import com.devknowledge.mapper.RequestTraceMapper;
import com.devknowledge.mapper.UserFeedbackMapper;
import com.devknowledge.mapper.WikiDocumentMapper;
import com.devknowledge.mapper.WikiEntityMapper;
import com.devknowledge.mapper.WikiIndexMapper;
import com.devknowledge.mapper.WikiRelationMapper;
import com.devknowledge.model.ErrorReport;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.WikiDocument;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.cors.reactive.CorsWebFilter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 0 & Phase 1 后端真缺陷修复与边界加固专项测试。
 */
@DisplayName("Phase 0 & 1 后端真缺陷修复与边界加固测试")
class Phase01HardeningTest {

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, WikiDocument.class);
    }

    @Test
    @DisplayName("CorsConfig 暴露 X-Request-Id、X-Exported-Count 与 Content-Disposition 响应头")
    void corsConfigExposesRequiredCustomHeaders() {
        CorsConfig corsConfig = new CorsConfig("http://localhost:5173");
        CorsWebFilter filter = corsConfig.corsWebFilter();

        MockServerWebExchange preflight = MockServerWebExchange.from(
                MockServerHttpRequest.options("http://localhost:8080/api/admin/eval-inbox/export")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.POST.name())
                        .build());
        filter.filter(preflight, ex -> Mono.empty()).block();

        MockServerWebExchange actual = MockServerWebExchange.from(
                MockServerHttpRequest.post("http://localhost:8080/api/admin/eval-inbox/export")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .build());
        filter.filter(actual, ex -> Mono.empty()).block();

        List<String> exposed = actual.getResponse().getHeaders().getAccessControlExposeHeaders();
        assertThat(exposed).contains("X-Request-Id", "X-Exported-Count", "Content-Disposition");
    }

    @Test
    @DisplayName("WebSearchService 支持 >256KB 大页面解析，并在超时与 500 故障时优雅降级返回空列表")
    void webSearchHandlesLargeHtmlTimeoutAndUpstreamError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        java.util.concurrent.CountDownLatch slowLatch = new java.util.concurrent.CountDownLatch(1);

        server.createContext("/search", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            if (query != null && query.contains("slow")) {
                try {
                    slowLatch.await(3, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(200, 0);
                exchange.close();
                return;
            }
            if (query != null && query.contains("boom")) {
                exchange.sendResponseHeaders(500, 0);
                exchange.close();
                return;
            }
            // 构造 > 300KB 的 HTML 页面（超过 WebClient 默认 256KB 缓冲）
            String padding = " ".repeat(320_000);
            String html = "<html><body>" + padding
                    + "<li class=\"b_algo\"><h2><a href=\"https://react.dev/reference/react\">React Docs</a></h2>"
                    + "<p class=\"b_lineclamp2\">Official React reference</p></li></body></html>";
            byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        try {
            WebSearchService svc = new WebSearchService(baseUrl, Duration.ofMillis(200));

            List<WebSearchService.WebSearchResult> largeResults = svc.search("large", 5).block(Duration.ofSeconds(3));
            assertThat(largeResults).hasSize(1);
            assertThat(largeResults.get(0).getTitle()).isEqualTo("React Docs");
            assertThat(largeResults.get(0).getUrl()).isEqualTo("https://react.dev/reference/react");

            List<WebSearchService.WebSearchResult> timedOut = svc.search("slow", 5).block(Duration.ofSeconds(2));
            assertThat(timedOut).isEmpty();

            List<WebSearchService.WebSearchResult> errored = svc.search("boom", 5).block(Duration.ofSeconds(2));
            assertThat(errored).isEmpty();
        } finally {
            slowLatch.countDown();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("WikiLlmService 重试解析仍失败时返回 Mono.error，不再返回占位结果导致落盘垃圾 ready 页")
    void wikiLlmAnalyzeEntitiesReturnsErrorAfterRetryFailure() {
        UUID userId = UUID.randomUUID();
        AiConfigService aiConfigService = mock(AiConfigService.class);
        AiProviderAdapter adapter = mock(AiProviderAdapter.class);
        when(adapter.getProviderName()).thenReturn("openai-compatible");

        UserAiConfig cfg = new UserAiConfig();
        cfg.setProvider("openai");
        cfg.setModel("gpt-4o-mini");
        cfg.setBaseUrl("https://api.openai.com/v1");
        cfg.setApiKey("sk-test");
        when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));
        when(adapter.streamCompletion(anyString(), anyString(), any()))
                .thenReturn(Flux.just("not a json response"));

        WikiLlmService llmService = new WikiLlmService(
                new AiProviderFactory(List.of(adapter)), aiConfigService, new ObjectMapper());

        assertThatThrownBy(() -> llmService.analyzeEntities(userId, "doc content", "test.md").block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("实体分析解析失败");
    }

    @Test
    @DisplayName("WikiIngestService 深度分析完成后使用 LambdaUpdateWrapper 显式清空 errorMsg")
    @SuppressWarnings("unchecked")
    void wikiIngestClearsErrorMsgViaLambdaUpdateWrapper(@TempDir Path tempDir) {
        UUID userId = UUID.randomUUID();
        UUID docId = UUID.randomUUID();

        WikiDocumentMapper docMapper = mock(WikiDocumentMapper.class);
        WikiEntityMapper entityMapper = mock(WikiEntityMapper.class);
        WikiRelationMapper relationMapper = mock(WikiRelationMapper.class);
        WikiIndexMapper indexMapper = mock(WikiIndexMapper.class);
        WikiLlmService llmService = mock(WikiLlmService.class);
        WikiFileService fileService = new WikiFileService();
        ReflectionTestUtils.setField(fileService, "vaultBasePath", tempDir.toString());

        WikiDocument existing = new WikiDocument();
        existing.setId(docId);
        existing.setUserId(userId);
        existing.setFilename("guide.md");
        existing.setFileType("md");
        existing.setContent("# Guide\nReact hooks");
        existing.setStatus("error");
        existing.setErrorMsg("上次分析超时");

        when(docMapper.selectById(docId)).thenReturn(existing);
        when(entityMapper.selectList(any())).thenReturn(List.of());
        when(indexMapper.selectList(any())).thenReturn(List.of());

        WikiLlmService.EntityInfo entity = new WikiLlmService.EntityInfo();
        entity.setName("react-hooks");
        entity.setType("concept");
        entity.setDescription("React Hooks");
        WikiLlmService.AnalysisResult analysis = new WikiLlmService.AnalysisResult();
        analysis.setSummary("摘要");
        analysis.setEntities(List.of(entity));
        analysis.setRelations(List.of());
        when(llmService.analyzeEntities(userId, existing.getContent(), "guide.md"))
                .thenReturn(Mono.just(analysis));

        WikiIngestService ingestService = new WikiIngestService(
                docMapper, entityMapper, relationMapper, indexMapper,
                fileService, llmService, mock(FileParserService.class));

        WikiDocument updated = ingestService.deepAnalyze(userId, docId).block(Duration.ofSeconds(3));
        assertThat(updated).isNotNull();
        assertThat(updated.getStatus()).isEqualTo("ready");
        assertThat(updated.getErrorMsg()).isNull();
        ArgumentCaptor<LambdaUpdateWrapper<WikiDocument>> wrapperCaptor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(docMapper).update(isNull(), wrapperCaptor.capture());
        assertThat(wrapperCaptor.getValue().getSqlSet()).contains("error_msg");
    }

    @Test
    @DisplayName("WikiFileService.validatePath 拦截 vaultRoot 目录本身（. / 空串）与 NUL 字节路径")
    void wikiFileServiceRejectsVaultRootAndNullByte(@TempDir Path tempDir) {
        WikiFileService fileService = new WikiFileService();
        ReflectionTestUtils.setField(fileService, "vaultBasePath", tempDir.toString());
        UUID userId = UUID.randomUUID();

        assertThatThrownBy(() -> fileService.readPage(userId, ".").block())
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> fileService.readPage(userId, "./").block())
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> fileService.readPage(userId, "   ").block())
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> fileService.readPage(userId, "entities/a\0b.md").block())
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @DisplayName("AdminController 路径参数校验 UUID（非法返回 400）且不存在错误记录返回 404")
    void adminControllerValidatesUuidAndReturns404ForMissingError() {
        AdminAccessService adminAccess = mock(AdminAccessService.class);
        AdminService adminService = mock(AdminService.class);
        when(adminAccess.isAdmin(any())).thenReturn(true);
        UUID missingId = UUID.randomUUID();
        when(adminService.getError(missingId.toString())).thenReturn(Mono.empty());

        AdminController controller = new AdminController(adminAccess, adminService);
        UUID adminUserId = UUID.randomUUID();

        WebTestClient client = WebTestClient.bindToController(controller)
                .controllerAdvice(new GlobalExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                new UsernamePasswordAuthenticationToken(adminUserId, null, Collections.emptyList()))))
                .build();

        // 非法 UUID -> 400（不再透传数据库抛 500）
        client.get()
                .uri("/api/admin/errors/not-a-valid-uuid")
                .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                .exchange()
                .expectStatus().isBadRequest();

        // 合法但不存在的 UUID -> 404（不再返回 200 空体）
        client.get()
                .uri("/api/admin/errors/" + missingId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    @DisplayName("KbController retryDocument/reindexBm25 将异常统一交由 GlobalExceptionHandler 返回结构化 JSON 错误")
    void kbControllerDelegatesRetryAndReindexErrorsToGlobalExceptionHandler() {
        KbService kbService = mock(KbService.class);
        UUID userId = UUID.randomUUID();
        UUID docId = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();

        when(kbService.retryDocument(docId, userId))
                .thenReturn(Mono.error(new IllegalArgumentException("原始文件不存在，无法重试")));
        when(kbService.reindexBm25(userId, kbId))
                .thenReturn(Mono.error(new IllegalArgumentException("知识库状态异常")));

        KbController controller = new KbController(kbService);
        WebTestClient client = WebTestClient.bindToController(controller)
                .controllerAdvice(new GlobalExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList()))))
                .build();

        client.post()
                .uri("/api/kb/documents/" + docId + "/retry")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.message").isEqualTo("原始文件不存在，无法重试");

        client.post()
                .uri("/api/kb/" + kbId + "/reindex-bm25")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.message").isEqualTo("知识库状态异常");
    }

    @Test
    @DisplayName("RequestObservabilityService 告警邮件附带截断后的首屏 errorDetail 堆栈，且 500 正常触发邮件")
    @SuppressWarnings("unchecked")
    void errorAlertMailIncludesTruncatedStackTraceDetail() {
        RequestTraceMapper traceMapper = mock(RequestTraceMapper.class);
        RequestSpanMapper spanMapper = mock(RequestSpanMapper.class);
        ErrorReportMapper errorMapper = mock(ErrorReportMapper.class);
        UserFeedbackMapper feedbackMapper = mock(UserFeedbackMapper.class);
        JavaMailSender mailSender = mock(JavaMailSender.class);
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mailSender);

        NotificationService notificationService = new NotificationService(provider);
        ReflectionTestUtils.setField(notificationService, "developerEmail", "dev@example.com");
        ReflectionTestUtils.setField(notificationService, "fromEmail", "noreply@example.com");

        RequestObservabilityService obsService = new RequestObservabilityService(
                traceMapper, spanMapper, errorMapper, feedbackMapper, notificationService);

        ErrorReport report = new ErrorReport();
        report.setId(UUID.randomUUID());
        report.setRequestId("req-mail-001");
        report.setSource("BACKEND");
        report.setErrorType("RuntimeException");
        report.setErrorSummary("boom");
        report.setErrorDetail("java.lang.RuntimeException: boom\n" + "\tat com.devknowledge.Foo.bar(Foo.java:42)\n".repeat(60));
        report.setMethod("POST");
        report.setPath("/api/kb");

        obsService.reportError(report).block(Duration.ofSeconds(3));

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, timeout(2000)).send(mailCaptor.capture());
        String mailText = mailCaptor.getValue().getText();
        assertThat(mailText)
                .contains("errorDetail:")
                .contains("java.lang.RuntimeException: boom")
                .contains("堆栈已截断");
    }
}
