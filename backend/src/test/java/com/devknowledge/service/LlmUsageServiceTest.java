package com.devknowledge.service;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.ExtractSkillRequest;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.mapper.AdminMapper;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.LlmUsageMapper;
import com.devknowledge.mapper.RagMetricMapper;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.EvalBadcaseInbox;
import com.devknowledge.model.LlmUsage;
import com.devknowledge.model.PgJsonbTypeHandler;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.AiChunkType;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.LlmUsageCapture;
import com.devknowledge.service.ai.OpenAiCompatibleAdapter;
import com.devknowledge.service.ai.ReActAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("LlmUsageService - 统一 Token 采集、非阻塞落库、全模块集成与 Admin 账单口径")
class LlmUsageServiceTest {

    private LlmUsageMapper llmUsageMapper;
    private LlmUsageService llmUsageService;
    private TokenCounterService tokenCounterService;
    private HttpServer mockServer;
    private String localBaseUrl;

    @BeforeEach
    void setUp() throws Exception {
        llmUsageMapper = mock(LlmUsageMapper.class);
        llmUsageService = new LlmUsageService(llmUsageMapper);
        tokenCounterService = new TokenCounterService();

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        localBaseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    private UserAiConfig buildLocalConfig(UUID userId) {
        UserAiConfig cfg = new UserAiConfig();
        cfg.setId(UUID.randomUUID());
        cfg.setUserId(userId);
        cfg.setProvider("openai");
        cfg.setBaseUrl(localBaseUrl);
        cfg.setApiKey("sk-test-token-key");
        cfg.setModel("gpt-4o-mini");
        cfg.setMaxTokens(512);
        cfg.setIsActive(true);
        return cfg;
    }

    // ==================== 1. LlmUsageService 核心非阻塞读写与聚合 ====================

    @Nested
    @DisplayName("LlmUsageService 核心读写与聚合")
    class CoreServiceTests {

        @Test
        @DisplayName("recordUsage 切入 boundedElastic 异步写库，绝不阻塞 NonBlocking 线程")
        void recordUsageRunsOnBoundedElastic() {
            UUID userId = UUID.randomUUID();
            AtomicReference<String> insertThread = new AtomicReference<>();
            AtomicBoolean ranOnNonBlocking = new AtomicBoolean(true);

            when(llmUsageMapper.insert(any(LlmUsage.class))).thenAnswer(inv -> {
                insertThread.set(Thread.currentThread().getName());
                ranOnNonBlocking.set(Schedulers.isInNonBlockingThread());
                return 1;
            });

            LlmUsageCapture.UsageSnapshot snapshot =
                    new LlmUsageCapture.UsageSnapshot(120, 45, 165, 32, false);

            Scheduler nonBlocking = Schedulers.newParallel("netty-sim-usage", 1);
            try {
                LlmUsage saved = Mono.defer(() -> llmUsageService.recordUsage(
                                userId, LlmUsageService.MODULE_DEMO, "openai", "gpt-4o-mini", snapshot, "req-101"))
                        .subscribeOn(nonBlocking)
                        .block(Duration.ofSeconds(3));

                assertThat(saved).isNotNull();
                assertThat(ranOnNonBlocking.get()).isFalse();
                assertThat(insertThread.get()).contains("boundedElastic");
                assertThat(saved.getUserId()).isEqualTo(userId);
                assertThat(saved.getModule()).isEqualTo("demo");
                assertThat(saved.getPromptTokens()).isEqualTo(120);
                assertThat(saved.getCompletionTokens()).isEqualTo(45);
                assertThat(saved.getTotalTokens()).isEqualTo(165);
                assertThat(saved.getCachedTokens()).isEqualTo(32);
                assertThat(saved.getEstimated()).isFalse();
                assertThat(saved.getRequestId()).isEqualTo("req-101");
            } finally {
                nonBlocking.dispose();
            }
        }

        @Test
        @DisplayName("空 usage 不写库，数据库异常时静默兜底不中断主链路")
        void skipsEmptyUsageAndSwallowsInsertErrors() {
            UUID userId = UUID.randomUUID();
            LlmUsage emptyRes = llmUsageService.recordUsage(
                    userId, LlmUsageService.MODULE_WIKI, "openai", "gpt-4o-mini",
                    new LlmUsageCapture.UsageSnapshot(0, 0, 0, 0, true), "req-empty")
                    .block(Duration.ofSeconds(2));

            assertThat(emptyRes).isNull();
            verify(llmUsageMapper, never()).insert(any(LlmUsage.class));

            when(llmUsageMapper.insert(any(LlmUsage.class))).thenThrow(new RuntimeException("db connection lost"));
            LlmUsage errRes = llmUsageService.recordUsage(
                    userId, LlmUsageService.MODULE_WIKI, "openai", "gpt-4o-mini",
                    new LlmUsageCapture.UsageSnapshot(10, 20, 30, 0, false), "req-err")
                    .block(Duration.ofSeconds(2));
            assertThat(errRes).isNull();
        }

        @Test
        @DisplayName("全局与按用户聚合查询正确区分真实 vs 估算，并按 module 拆解")
        void aggregatesRealVsEstimatedAndByModule() {
            LlmUsageMapper.UsageAggregate agg = new LlmUsageMapper.UsageAggregate();
            agg.setCallCount(5);
            agg.setPromptTokens(500);
            agg.setCompletionTokens(250);
            agg.setTotalTokens(750);
            agg.setCachedTokens(100);
            agg.setActualTokens(600);
            agg.setEstimatedTokens(150);
            agg.setActualCalls(4);
            agg.setEstimatedCalls(1);

            LlmUsageMapper.ModuleUsageAggregate demoMod = new LlmUsageMapper.ModuleUsageAggregate();
            demoMod.setModule("demo");
            demoMod.setCallCount(3);
            demoMod.setPromptTokens(300);
            demoMod.setCompletionTokens(150);
            demoMod.setTotalTokens(450);
            demoMod.setCachedTokens(80);
            demoMod.setActualTokens(450);
            demoMod.setEstimatedTokens(0);

            LlmUsageMapper.ModuleUsageAggregate wikiMod = new LlmUsageMapper.ModuleUsageAggregate();
            wikiMod.setModule("wiki");
            wikiMod.setCallCount(2);
            wikiMod.setPromptTokens(200);
            wikiMod.setCompletionTokens(100);
            wikiMod.setTotalTokens(300);
            wikiMod.setCachedTokens(20);
            wikiMod.setActualTokens(150);
            wikiMod.setEstimatedTokens(150);

            when(llmUsageMapper.sumGlobalStats()).thenReturn(agg);
            when(llmUsageMapper.sumGlobalByModule()).thenReturn(List.of(demoMod, wikiMod));

            LlmUsageService.UsageOverview overview = llmUsageService.getGlobalSummary().block(Duration.ofSeconds(2));

            assertThat(overview).isNotNull();
            assertThat(overview.getTotalTokens()).isEqualTo(750);
            assertThat(overview.getActualTokens()).isEqualTo(600);
            assertThat(overview.getEstimatedTokens()).isEqualTo(150);
            assertThat(overview.getActualCalls()).isEqualTo(4);
            assertThat(overview.getEstimatedCalls()).isEqualTo(1);
            assertThat(overview.getCachedTokens()).isEqualTo(100);
            assertThat(overview.getByModule()).hasSize(2);
            assertThat(overview.getByModule().get(0).getModule()).isEqualTo("demo");
            assertThat(overview.getByModule().get(1).getEstimatedTokens()).isEqualTo(150);

            UUID userId = UUID.randomUUID();
            LlmUsageMapper.DailyTokenAggregate today = new LlmUsageMapper.DailyTokenAggregate();
            today.setDate(Instant.now().atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString());
            today.setTokens(321L);
            when(llmUsageMapper.sumUserDailyTokens(
                    org.mockito.ArgumentMatchers.eq(userId),
                    any(Instant.class),
                    org.mockito.ArgumentMatchers.anyString()))
                    .thenReturn(List.of(today));

            List<AiConfigResponse.TokenUsage> daily = llmUsageService.getUserDailyUsage(userId, 7)
                    .block(Duration.ofSeconds(2));
            assertThat(daily).hasSize(7);
            assertThat(daily.stream().mapToLong(AiConfigResponse.TokenUsage::getTokens).sum()).isEqualTo(321);
        }
    }

    // ==================== 2. Demo / Wiki / Skills 三模块真实 Token 接入闭环 ====================

    @Nested
    @DisplayName("Demo / Wiki / Skills 三模块真实 Token 采集与 JTokkit 兜底")
    class ModuleIntegrationTests {

        @Test
        @DisplayName("DemoService 通过 ReActAgent + OpenAiCompatibleAdapter 采集真实流式 usage 并同步写入 Demo.tokensUsed 与 llm_usage")
        void demoServiceRecordsRealUsageAndUpdatesDemoTokensUsed() {
            String sseResponse = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"```ts\\nconst x = 1;\\n```\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":210,\"completion_tokens\":68,\"total_tokens\":278,\"prompt_tokens_details\":{\"cached_tokens\":40}}}",
                    "data: [DONE]\n\n"
            );
            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseResponse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            UUID userId = UUID.randomUUID();
            UserAiConfig cfg = buildLocalConfig(userId);

            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
            ReActAgent realAgent = new ReActAgent(new AiProviderFactory(List.of(adapter)));
            AiConfigService aiConfigService = mock(AiConfigService.class);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));

            DemoMapper demoMapper = mock(DemoMapper.class);
            DemoService demoService = new DemoService(
                    realAgent,
                    mock(UserAiConfigMapper.class),
                    aiConfigService,
                    demoMapper,
                    mock(FrameworkMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), mock(KbService.class)),
                    mock(KbService.class),
                    mock(RagMetricMapper.class),
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    new JiebaSegmenter(),
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService
            );

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("写一个 TypeScript 常量声明示例");
            req.setLanguage("typescript");
            req.setRetrievalSource("none");

            RequestTiming timing = new RequestTiming("req-demo-001", "POST", "/api/demos/generate", "test", "1.0");

            var events = demoService.generateDemo(userId, req)
                    .contextWrite(ctx -> ctx.put(RequestTiming.CONTEXT_KEY, timing))
                    .collectList()
                    .block(Duration.ofSeconds(5));

            assertThat(events).isNotNull();
            assertThat(events).extracting(e -> e.event()).contains("text", "done");

            ArgumentCaptor<Demo> demoCaptor = ArgumentCaptor.forClass(Demo.class);
            verify(demoMapper).insert(demoCaptor.capture());
            assertThat(demoCaptor.getValue().getTokensUsed()).isEqualTo(278);

            ArgumentCaptor<LlmUsage> usageCaptor = ArgumentCaptor.forClass(LlmUsage.class);
            verify(llmUsageMapper).insert(usageCaptor.capture());
            LlmUsage saved = usageCaptor.getValue();
            assertThat(saved.getModule()).isEqualTo("demo");
            assertThat(saved.getPromptTokens()).isEqualTo(210);
            assertThat(saved.getCompletionTokens()).isEqualTo(68);
            assertThat(saved.getTotalTokens()).isEqualTo(278);
            assertThat(saved.getCachedTokens()).isEqualTo(40);
            assertThat(saved.getEstimated()).isFalse();
            assertThat(saved.getRequestId()).isEqualTo("req-demo-001");
        }

        @Test
        @DisplayName("DemoService 多轮 ReAct 工具调用自动跨轮累加真实 usage，零遗漏且 Demo.tokensUsed 等于总和")
        void demoServiceAccumulatesMultiRoundReActUsage() {
            AtomicInteger round = new AtomicInteger(0);
            String round1Sse = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"search_kb\",\"arguments\":\"{\\\"query\\\":\\\"viewmodel\\\"}\"}}]}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"total_tokens\":120,\"prompt_tokens_details\":{\"cached_tokens\":10}}}",
                    "data: [DONE]\n\n"
            );
            String round2Sse = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"基于检索结果的 ViewModel 示例\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":260,\"completion_tokens\":55,\"total_tokens\":315,\"prompt_tokens_details\":{\"cached_tokens\":80}}}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                String body = round.incrementAndGet() == 1 ? round1Sse : round2Sse;
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            UUID userId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();
            UserAiConfig cfg = buildLocalConfig(userId);

            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
            ReActAgent realAgent = new ReActAgent(new AiProviderFactory(List.of(adapter)));
            AiConfigService aiConfigService = mock(AiConfigService.class);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));

            KbService kbService = mock(KbService.class);
            when(kbService.hasEmbeddingConfig(userId)).thenReturn(true);
            when(kbService.searchKbVectorWithStats(any(), any(), any(), anyInt()))
                    .thenReturn(Mono.just(new KbService.HybridSearchOutcome(List.of(), 0, 0, 0, false)));
            when(kbService.searchKbVector(any(), any(), any(), anyInt()))
                    .thenReturn(Mono.just(List.of()));

            DemoMapper demoMapper = mock(DemoMapper.class);
            DemoService demoService = new DemoService(
                    realAgent,
                    mock(UserAiConfigMapper.class),
                    aiConfigService,
                    demoMapper,
                    mock(FrameworkMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), kbService),
                    kbService,
                    mock(RagMetricMapper.class),
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    new JiebaSegmenter(),
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService
            );

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("演示 Android ViewModel 用法");
            req.setKbId(kbId);
            req.setRetrievalSource("rag");

            var events = demoService.generateDemo(userId, req)
                    .collectList()
                    .block(Duration.ofSeconds(5));

            assertThat(events).isNotNull();
            assertThat(round.get()).isEqualTo(2);

            ArgumentCaptor<Demo> demoCaptor = ArgumentCaptor.forClass(Demo.class);
            verify(demoMapper).insert(demoCaptor.capture());
            assertThat(demoCaptor.getValue().getTokensUsed()).isEqualTo(435); // 120 + 315

            ArgumentCaptor<LlmUsage> usageCaptor = ArgumentCaptor.forClass(LlmUsage.class);
            verify(llmUsageMapper).insert(usageCaptor.capture());
            LlmUsage saved = usageCaptor.getValue();
            assertThat(saved.getPromptTokens()).isEqualTo(360); // 100 + 260
            assertThat(saved.getCompletionTokens()).isEqualTo(75); // 20 + 55
            assertThat(saved.getTotalTokens()).isEqualTo(435); // 120 + 315
            assertThat(saved.getCachedTokens()).isEqualTo(90); // 10 + 80
            assertThat(saved.getEstimated()).isFalse();
        }

        @Test
        @DisplayName("WikiLlmService 调用 streamCompletion 采集真实 usage 写入 module=wiki；无 usage 时自动走 JTokkit 兜底 estimated=true")
        void wikiLlmServiceRecordsRealAndFallbackUsage() {
            AtomicInteger callNum = new AtomicInteger(0);
            String sseWithUsage = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"这是一段知识图谱摘要。\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":95,\"completion_tokens\":25,\"total_tokens\":120,\"prompt_tokens_details\":{\"cached_tokens\":16}}}",
                    "data: [DONE]\n\n"
            );
            String sseNoUsage = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"无 usage 返回的摘要文本。\"}}]}",
                    "data: [DONE]\n\n"
            );

            mockServer.createContext("/v1/chat/completions", exchange -> {
                String body = callNum.incrementAndGet() == 1 ? sseWithUsage : sseNoUsage;
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            UUID userId = UUID.randomUUID();
            UserAiConfig cfg = buildLocalConfig(userId);
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
            AiConfigService aiConfigService = mock(AiConfigService.class);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));

            WikiLlmService wikiLlmService = new WikiLlmService(
                    new AiProviderFactory(List.of(adapter)),
                    aiConfigService,
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService
            );

            // 第 1 次：上游返回真实 usage
            String summary1 = wikiLlmService.generateSummary(userId, "doc1.md", "Spring WebFlux 响应式框架说明")
                    .block(Duration.ofSeconds(3));
            assertThat(summary1).isEqualTo("这是一段知识图谱摘要。");

            // 第 2 次：上游未返回 usage -> JTokkit 兜底
            String summary2 = wikiLlmService.generateSummary(userId, "doc2.md", "PostgreSQL pgvector 检索说明")
                    .block(Duration.ofSeconds(3));
            assertThat(summary2).isEqualTo("无 usage 返回的摘要文本。");

            ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
            verify(llmUsageMapper, org.mockito.Mockito.times(2)).insert(captor.capture());

            List<LlmUsage> saved = captor.getAllValues();
            assertThat(saved.get(0).getModule()).isEqualTo("wiki");
            assertThat(saved.get(0).getTotalTokens()).isEqualTo(120);
            assertThat(saved.get(0).getCachedTokens()).isEqualTo(16);
            assertThat(saved.get(0).getEstimated()).isFalse();

            assertThat(saved.get(1).getModule()).isEqualTo("wiki");
            assertThat(saved.get(1).getEstimated()).isTrue();
            assertThat(saved.get(1).getPromptTokens()).isGreaterThan(0);
            assertThat(saved.get(1).getCompletionTokens()).isGreaterThan(0);
            assertThat(saved.get(1).getTotalTokens())
                    .isEqualTo(saved.get(1).getPromptTokens() + saved.get(1).getCompletionTokens());
        }

        @Test
        @DisplayName("SkillExtractionService 流式提取 Skill 时采集真实 usage 并写入 module=skills")
        void skillExtractionServiceRecordsRealUsage() {
            String skillJson = "{\\\"name\\\":\\\"单测流程\\\",\\\"steps\\\":[]}";
            String sseResponse = String.join("\n\n",
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + skillJson + "\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":180,\"completion_tokens\":42,\"total_tokens\":222,\"prompt_cache_hit_tokens\":50}}",
                    "data: [DONE]\n\n"
            );
            mockServer.createContext("/v1/chat/completions", exchange -> {
                byte[] bytes = sseResponse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockServer.start();

            UUID userId = UUID.randomUUID();
            UserAiConfig cfg = buildLocalConfig(userId);
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
            ReActAgent realAgent = new ReActAgent(new AiProviderFactory(List.of(adapter)));
            AiConfigService aiConfigService = mock(AiConfigService.class);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));

            SkillExtractionService extractionService = new SkillExtractionService(
                    realAgent,
                    aiConfigService,
                    mock(SkillService.class),
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService
            );

            ExtractSkillRequest req = new ExtractSkillRequest();
            req.setDescription("编写 Java 单元测试并校验覆盖率");

            List<AiChunk> chunks = extractionService.extractSkill(userId, req)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).isNotNull();
            assertThat(chunks).extracting(AiChunk::getType).containsExactly(AiChunkType.TEXT, AiChunkType.DONE);

            ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
            verify(llmUsageMapper).insert(captor.capture());
            LlmUsage saved = captor.getValue();
            assertThat(saved.getModule()).isEqualTo("skills");
            assertThat(saved.getPromptTokens()).isEqualTo(180);
            assertThat(saved.getCompletionTokens()).isEqualTo(42);
            assertThat(saved.getTotalTokens()).isEqualTo(222);
            assertThat(saved.getCachedTokens()).isEqualTo(50);
            assertThat(saved.getEstimated()).isFalse();
        }

        @Test
        @DisplayName("DemoService 中途取消时绝不保存半成品 Demo，但仍异步补记已消耗 Token 到 llm_usage")
        void demoServiceRecordsUsageOnCancelWithoutSavingDemo() throws Exception {
            UUID userId = UUID.randomUUID();
            UserAiConfig cfg = buildLocalConfig(userId);
            AiConfigService aiConfigService = mock(AiConfigService.class);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));

            ReActAgent mockAgent = mock(ReActAgent.class);
            when(mockAgent.run(any(), any(), any(), any(), any(), anyInt(), any()))
                    .thenReturn(reactor.core.publisher.Flux.create(sink ->
                            sink.next(AiChunk.text("export const partial = '已生成一部分代码';"))));

            DemoMapper demoMapper = mock(DemoMapper.class);
            java.util.concurrent.CountDownLatch usageInsertedLatch = new java.util.concurrent.CountDownLatch(1);
            when(llmUsageMapper.insert(any(LlmUsage.class))).thenAnswer(inv -> {
                usageInsertedLatch.countDown();
                return 1;
            });

            DemoService demoService = new DemoService(
                    mockAgent,
                    mock(UserAiConfigMapper.class),
                    aiConfigService,
                    demoMapper,
                    mock(FrameworkMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), mock(KbService.class)),
                    mock(KbService.class),
                    mock(RagMetricMapper.class),
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    new JiebaSegmenter(),
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService
            );

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("写一个长组件");
            req.setRetrievalSource("none");

            java.util.concurrent.CountDownLatch firstTextLatch = new java.util.concurrent.CountDownLatch(1);
            reactor.core.Disposable sub = demoService.generateDemo(userId, req)
                    .subscribe(evt -> {
                        if ("text".equals(evt.event())) {
                            firstTextLatch.countDown();
                        }
                    });

            assertThat(firstTextLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            sub.dispose();

            assertThat(usageInsertedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            verify(demoMapper, never()).insert(any(Demo.class));
            ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
            verify(llmUsageMapper).insert(captor.capture());
            assertThat(captor.getValue().getModule()).isEqualTo("demo");
            assertThat(captor.getValue().getTotalTokens()).isGreaterThan(0);
            assertThat(captor.getValue().getEstimated()).isTrue();
        }

        @Test
        @DisplayName("DemoService.getTokenUsage 按 llm_usage 最早时间分界平滑兼容存量 demos.tokens_used，零重复计费")
        void demoServiceTokenUsageMergesLegacyDemosWithoutDoubleCounting() {
            UUID userId = UUID.randomUUID();
            Instant now = Instant.now();
            Instant yesterday = now.minus(Duration.ofDays(1));

            // 模拟 llm_usage 今天才启用（SQL GROUP BY 返回 400 tokens）
            LlmUsageMapper.DailyTokenAggregate todayUsage = new LlmUsageMapper.DailyTokenAggregate();
            todayUsage.setDate(now.atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString());
            todayUsage.setTokens(400L);
            when(llmUsageMapper.sumUserDailyTokens(
                    org.mockito.ArgumentMatchers.eq(userId),
                    any(Instant.class),
                    org.mockito.ArgumentMatchers.anyString()))
                    .thenReturn(List.of(todayUsage));
            when(llmUsageMapper.findEarliestCreatedAtByUserId(userId)).thenReturn(now);

            // 模拟昨天的存量 Demo（早于 llm_usage 最早记录）有 5661 tokens
            Demo legacyDemo = new Demo();
            legacyDemo.setUserId(userId);
            legacyDemo.setTokensUsed(5661);
            legacyDemo.setCreatedAt(yesterday);
            DemoMapper demoMapper = mock(DemoMapper.class);
            when(demoMapper.selectList(any())).thenReturn(List.of(legacyDemo));

            DemoService demoService = new DemoService(
                    mock(ReActAgent.class),
                    mock(UserAiConfigMapper.class),
                    mock(AiConfigService.class),
                    demoMapper,
                    mock(FrameworkMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), mock(KbService.class)),
                    mock(KbService.class),
                    mock(RagMetricMapper.class),
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    new JiebaSegmenter(),
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService
            );

            List<AiConfigResponse.TokenUsage> trend = demoService.getTokenUsage(userId);
            assertThat(trend).hasSize(7);
            long sum = trend.stream().mapToLong(AiConfigResponse.TokenUsage::getTokens).sum();
            assertThat(sum).isEqualTo(5661L + 400L);
        }
    }

    // ==================== 3. Admin 账单独立口径与 EvalBadcaseInbox JSONB 绑定校验 ====================

    @Nested
    @DisplayName("Admin 账单独立统计口径与 EvalBadcaseInbox 实体绑定")
    class AdminAccountingAndEntityTests {

        @Test
        @DisplayName("AdminService.getOverview 与 getTokenUsageSummary 严格分离 LLM Token 与 Embedding Token 并保留 totalTokens 兼容")
        void adminSeparatesLlmAndEmbeddingTokens() {
            AdminMapper adminMapper = mock(AdminMapper.class);
            when(adminMapper.countUsers()).thenReturn(10L);
            when(adminMapper.sumTokens()).thenReturn(12000L);
            when(adminMapper.sumLlmPromptTokens()).thenReturn(8000L);
            when(adminMapper.sumLlmCompletionTokens()).thenReturn(4000L);
            when(adminMapper.sumLlmCachedTokens()).thenReturn(1500L);
            when(adminMapper.sumActualLlmTokens()).thenReturn(11000L);
            when(adminMapper.sumEstimatedLlmTokens()).thenReturn(1000L);
            when(adminMapper.sumEmbeddingTokens()).thenReturn(95000L);
            when(adminMapper.countRequests()).thenReturn(50L);
            when(adminMapper.countSuccessfulRequests()).thenReturn(48L);
            when(adminMapper.averageLatencyMs()).thenReturn(120.5);
            when(adminMapper.p95LatencyMs()).thenReturn(350.0);
            when(adminMapper.countErrors()).thenReturn(2L);
            when(adminMapper.countFeedback()).thenReturn(3L);

            LlmUsageMapper.UsageAggregate agg = new LlmUsageMapper.UsageAggregate();
            agg.setCallCount(20);
            agg.setPromptTokens(8000);
            agg.setCompletionTokens(4000);
            agg.setTotalTokens(12000);
            agg.setCachedTokens(1500);
            agg.setActualTokens(11000);
            agg.setEstimatedTokens(1000);
            agg.setActualCalls(18);
            agg.setEstimatedCalls(2);
            when(llmUsageMapper.sumGlobalStats()).thenReturn(agg);
            when(llmUsageMapper.sumGlobalByModule()).thenReturn(List.of());

            AdminService adminService = new AdminService(adminMapper, llmUsageService);

            var overview = adminService.getOverview().block(Duration.ofSeconds(2));
            assertThat(overview).isNotNull();
            // 向后兼容字段 totalTokens 严格等于纯 LLM Token，绝不混加 95000 的 Embedding Token
            assertThat(overview.getTotalTokens()).isEqualTo(12000L);
            assertThat(overview.getLlmTokens()).isEqualTo(12000L);
            assertThat(overview.getLlmActualTokens()).isEqualTo(11000L);
            assertThat(overview.getLlmEstimatedTokens()).isEqualTo(1000L);
            assertThat(overview.getEmbeddingTokens()).isEqualTo(95000L);

            var usageSummary = adminService.getTokenUsageSummary().block(Duration.ofSeconds(2));
            assertThat(usageSummary).isNotNull();
            assertThat(usageSummary.getTotalTokens()).isEqualTo(12000L);
            assertThat(usageSummary.getLlmTokens()).isEqualTo(12000L);
            assertThat(usageSummary.getEmbeddingTokens()).isEqualTo(95000L);
            assertThat(usageSummary.getActualCalls()).isEqualTo(18L);
            assertThat(usageSummary.getEstimatedCalls()).isEqualTo(2L);
        }

        @Test
        @DisplayName("EvalBadcaseInbox 启用 autoResultMap 且全部 5 个 JSONB 列显式绑定 PgJsonbTypeHandler")
        void evalBadcaseInboxExplicitlyBindsPgJsonbTypeHandler() throws Exception {
            TableName tableName = EvalBadcaseInbox.class.getAnnotation(TableName.class);
            assertThat(tableName).isNotNull();
            assertThat(tableName.value()).isEqualTo("eval_badcase_inbox");
            assertThat(tableName.autoResultMap()).isTrue();

            List<String> jsonbFields = List.of(
                    "kbScopeJson",
                    "retrievedChunksJson",
                    "toolTrajectoryJson",
                    "metricsJson",
                    "expectedSourcesJson"
            );
            for (String fieldName : jsonbFields) {
                Field f = EvalBadcaseInbox.class.getDeclaredField(fieldName);
                TableField tf = f.getAnnotation(TableField.class);
                assertThat(tf).as("字段 %s 必须显式绑定 PgJsonbTypeHandler", fieldName).isNotNull();
                assertThat(tf.typeHandler()).isEqualTo(PgJsonbTypeHandler.class);
            }
        }
    }
}
