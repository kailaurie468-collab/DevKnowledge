package com.devknowledge.eval;

import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.config.SecurityConfig;
import com.devknowledge.controller.EvalInternalController;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.mapper.RagMetricMapper;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.model.RagMetric;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.JwtTokenProvider;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.DemoService;
import com.devknowledge.service.EvalBadcaseService;
import com.devknowledge.service.JiebaSegmenter;
import com.devknowledge.service.KbService;
import com.devknowledge.service.KnowledgeService;
import com.devknowledge.service.LlmUsageService;
import com.devknowledge.service.SkillService;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.WikiRetrievalService;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.ReActAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.config.EnableWebFlux;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-T03 EvalInternalController 安全隔离（@Profile("eval") + @Order(1) 独立过滤链 + 常量时间 X-Eval-Token 校验）
 * 与 KbService / DemoService 聚合编排单元测试。
 */
@DisplayName("EvalInternalController - @Profile(eval) 安全隔离、常量时间 Token 鉴权与聚合评测")
class EvalInternalControllerTest {

    private static final String TEST_EVAL_SECRET = "eval-ci-secret-token-2026-high-entropy";

    @Configuration
    @EnableWebFlux
    static class TestMocksConfig {
        @Bean
        JwtTokenProvider jwtTokenProvider() {
            return mock(JwtTokenProvider.class);
        }

        @Bean
        KbService kbService() {
            return mock(KbService.class);
        }

        @Bean
        DemoService demoService() {
            return mock(DemoService.class);
        }

        @Bean
        KnowledgeBaseMapper knowledgeBaseMapper() {
            return mock(KnowledgeBaseMapper.class);
        }

        @Bean
        TokenCounterService tokenCounterService() {
            return new TokenCounterService();
        }

        @Bean
        DummyBusinessController dummyBusinessController() {
            return new DummyBusinessController();
        }
    }

    /**
     * 用于验证 eval profile 的 @Order(1) 过滤链绝不会放行其他 /api/** 受保护业务接口
     */
    @RestController
    static class DummyBusinessController {
        @GetMapping("/api/kb/protected-probe")
        public Mono<Map<String, String>> probe() {
            return Mono.just(Map.of("ok", "true"));
        }
    }

    private ReactiveWebApplicationContextRunner baseRunner() {
        return new ReactiveWebApplicationContextRunner()
                .withUserConfiguration(
                        TestMocksConfig.class,
                        SecurityConfig.class,
                        EvalInternalController.class,
                        EvalInternalController.EvalSecurityConfig.class,
                        GlobalExceptionHandler.class);
    }

    @Nested
    @DisplayName("Profile 隔离与双 SecurityWebFilterChain 边界验证")
    class ProfileAndSecurityChainIsolationTests {

        @Test
        @DisplayName("非 eval profile（默认/生产环境）下不加载 EvalInternalController 与独立过滤链，请求被主 SecurityConfig 拦截为 401")
        void nonEvalProfileDoesNotRegisterBeanAndBlocksEndpoint() {
            baseRunner()
                    .withPropertyValues("app.eval.internal-token=" + TEST_EVAL_SECRET)
                    .run(context -> {
                        assertThat(context).doesNotHaveBean(EvalInternalController.class);
                        assertThat(context).doesNotHaveBean("evalInternalSecurityWebFilterChain");

                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
                        client.post()
                                .uri("/api/internal/eval/run")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, TEST_EVAL_SECRET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of("prompt", "测试非 eval 环境访问"))
                                .exchange()
                                .expectStatus().isUnauthorized();
                    });
        }

        @Test
        @DisplayName("eval profile 激活时，其他 /api/** 业务接口依然受主 SecurityConfig JWT 保护（绝不扩大放行面）")
        void evalProfileKeepsOtherApiRoutesJwtProtected() {
            baseRunner()
                    .withPropertyValues(
                            "spring.profiles.active=eval",
                            "app.eval.internal-token=" + TEST_EVAL_SECRET)
                    .run(context -> {
                        assertThat(context).hasSingleBean(EvalInternalController.class);
                        assertThat(context).hasBean("evalInternalSecurityWebFilterChain");

                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
                        client.get()
                                .uri("/api/kb/protected-probe")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, TEST_EVAL_SECRET)
                                .exchange()
                                .expectStatus().isUnauthorized();
                    });
        }
    }

    @Nested
    @DisplayName("X-Eval-Token Fail-Closed 与常量时间鉴权测试")
    class TokenAuthenticationTests {

        @Test
        @DisplayName("eval profile 下未配置 app.eval.internal-token 时 Fail-Closed 返回 403 Forbidden")
        void missingConfiguredTokenReturns403() {
            baseRunner()
                    .withPropertyValues("spring.profiles.active=eval")
                    .run(context -> {
                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
                        client.post()
                                .uri("/api/internal/eval/run")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, "any-token")
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of("prompt", "test"))
                                .exchange()
                                .expectStatus().isForbidden();
                    });
        }

        @Test
        @DisplayName("eval profile 下缺失或错误的 X-Eval-Token（无需携带 JWT）统一返回 401 Unauthorized")
        void missingOrWrongHeaderTokenReturns401() {
            baseRunner()
                    .withPropertyValues(
                            "spring.profiles.active=eval",
                            "app.eval.internal-token=" + TEST_EVAL_SECRET)
                    .run(context -> {
                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();

                        // 1) 未传请求头
                        client.post()
                                .uri("/api/internal/eval/run")
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of("prompt", "test"))
                                .exchange()
                                .expectStatus().isUnauthorized();

                        // 2) 传入错误 Token（不同长度与相同长度均拒绝）
                        client.post()
                                .uri("/api/internal/eval/run")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, "wrong-token")
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of("prompt", "test"))
                                .exchange()
                                .expectStatus().isUnauthorized();
                    });
        }
    }

    @Nested
    @DisplayName("RAG + ReAct 同步聚合与纯检索模式编排测试")
    class AggregationExecutionTests {

        @Test
        @DisplayName("非 retrievalOnly 模式不重复调用 kbService，经 EvalCapture 透传单次检索结果，按序配对多 tool_result 且用 JTokkit 计算 totalTokens")
        void validRequestAggregatesRetrievalAndAgentStream() {
            UUID ownerId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();
            UUID chunkId = UUID.randomUUID();
            UUID docId = UUID.randomUUID();

            baseRunner()
                    .withPropertyValues(
                            "spring.profiles.active=eval",
                            "app.eval.internal-token=" + TEST_EVAL_SECRET)
                    .run(context -> {
                        KnowledgeBaseMapper kbMapper = context.getBean(KnowledgeBaseMapper.class);
                        KbService kbService = context.getBean(KbService.class);
                        DemoService demoService = context.getBean(DemoService.class);
                        TokenCounterService tokenCounter = context.getBean(TokenCounterService.class);

                        KnowledgeBase kb = new KnowledgeBase();
                        kb.setId(kbId);
                        kb.setUserId(ownerId);
                        kb.setName("Eval Benchmark KB");
                        when(kbMapper.selectById(kbId)).thenReturn(kb);

                        String chunkContent = "### 3.4 一次性事件处理（SingleLiveEvent）\nprivate final AtomicBoolean pending = new AtomicBoolean(false);";
                        String answerText = "```java\npublic class SingleLiveEvent<T> extends MutableLiveData<T> {}\n```";

                        // 模拟 DemoService 在内部执行单次检索并通过 Reactor Context 中的 EvalCapture 回传检索快照
                        Flux<ServerSentEvent<String>> mockSse = Flux.deferContextual(ctx -> {
                            DemoService.EvalCapture capture = ctx.getOrDefault(DemoService.EVAL_CAPTURE_CONTEXT_KEY, null);
                            if (capture != null) {
                                capture.recordRetrieval(new DemoService.CapturedRetrieval(
                                        List.of(new DemoService.CapturedChunk(
                                                chunkId, docId, "android-jetpack-viewmodel.md", 4, chunkContent, 0.872)),
                                        18L, 8, 12, 5, true));
                            }
                            return Flux.just(
                                    ServerSentEvent.<String>builder().event("thought").data("先核对 SingleLiveEvent 实现").build(),
                                    ServerSentEvent.<String>builder().event("tool_call").data("search_kb:{\"query\":\"SingleLiveEvent\"}").build(),
                                    ServerSentEvent.<String>builder().event("tool_call").data("search_knowledge_links:{\"query\":\"LiveData\"}").build(),
                                    ServerSentEvent.<String>builder().event("tool_result").data("命中 AtomicBoolean compareAndSet").build(),
                                    ServerSentEvent.<String>builder().event("tool_result").data("命中官方文档链接").build(),
                                    ServerSentEvent.<String>builder().event("text").data("```java\npublic class SingleLiveEvent<T> ").build(),
                                    ServerSentEvent.<String>builder().event("text").data("extends MutableLiveData<T> {}\n```").build(),
                                    ServerSentEvent.<String>builder().event("done").data("[DONE]").build()
                            );
                        });
                        when(demoService.generateDemo(eq(ownerId), any(GenerateDemoRequest.class)))
                                .thenReturn(mockSse);

                        int expectedTokens = tokenCounter.countTokens("如何实现 SingleLiveEvent？", null)
                                + tokenCounter.countTokens(chunkContent, null)
                                + tokenCounter.countTokens(answerText, null);

                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
                        client.post()
                                .uri("/api/internal/eval/run")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, TEST_EVAL_SECRET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of(
                                        "kbId", kbId.toString(),
                                        "prompt", "如何实现 SingleLiveEvent？",
                                        "language", "java",
                                        "topK", 5))
                                .exchange()
                                .expectStatus().isOk()
                                .expectBody()
                                .jsonPath("$.answer").isEqualTo(answerText)
                                .jsonPath("$.retrievedChunks.length()").isEqualTo(1)
                                .jsonPath("$.retrievedChunks[0].filename").isEqualTo("android-jetpack-viewmodel.md")
                                .jsonPath("$.retrievedChunks[0].headingPath")
                                .isEqualTo("android-jetpack-viewmodel.md > 3.4 一次性事件处理（SingleLiveEvent）")
                                .jsonPath("$.toolTrajectory.length()").isEqualTo(2)
                                .jsonPath("$.toolTrajectory[0].toolName").isEqualTo("search_kb")
                                .jsonPath("$.toolTrajectory[0].resultPreview").isEqualTo("命中 AtomicBoolean compareAndSet")
                                .jsonPath("$.toolTrajectory[1].toolName").isEqualTo("search_knowledge_links")
                                .jsonPath("$.toolTrajectory[1].resultPreview").isEqualTo("命中官方文档链接")
                                .jsonPath("$.bm25Count").isEqualTo(8)
                                .jsonPath("$.vectorCount").isEqualTo(12)
                                .jsonPath("$.rerankUsed").isEqualTo(true)
                                .jsonPath("$.totalTokens").isEqualTo(expectedTokens);

                        // 验证 EvalInternalController 在非 retrievalOnly 模式下不额外调用 kbService，消除双重检索
                        verify(kbService, never()).searchKbVectorWithStats(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
                        ArgumentCaptor<GenerateDemoRequest> reqCaptor = ArgumentCaptor.forClass(GenerateDemoRequest.class);
                        verify(demoService).generateDemo(eq(ownerId), reqCaptor.capture());
                        assertThat(reqCaptor.getValue().getLanguage()).isEqualTo("java");
                        assertThat(reqCaptor.getValue().getKbId()).isEqualTo(kbId);
                    });
        }

        @Test
        @DisplayName("真实 DemoService + EvalInternalController 联动：单次检索无重复、零污染 demos / rag_metrics / llm_usage / eval_badcase_inbox")
        void endToEndWithRealDemoServiceEliminatesDoubleRetrievalAndPreventsProdPollution() {
            UUID ownerId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();
            UUID chunkId = UUID.randomUUID();
            UUID docId = UUID.randomUUID();

            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbService kbService = mock(KbService.class);
            ReActAgent reactAgent = mock(ReActAgent.class);
            AiConfigService aiConfigService = mock(AiConfigService.class);
            DemoMapper demoMapper = mock(DemoMapper.class);
            RagMetricMapper ragMetricMapper = mock(RagMetricMapper.class);
            LlmUsageService llmUsageService = mock(LlmUsageService.class);
            EvalBadcaseService evalBadcaseService = mock(EvalBadcaseService.class);
            TokenCounterService tokenCounterService = new TokenCounterService();

            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(kbId);
            kb.setUserId(ownerId);
            when(kbMapper.selectById(kbId)).thenReturn(kb);

            UserAiConfig aiConfig = new UserAiConfig();
            aiConfig.setId(UUID.randomUUID());
            aiConfig.setUserId(ownerId);
            aiConfig.setProvider("openai");
            aiConfig.setBaseUrl("https://api.openai.com/v1");
            aiConfig.setApiKey("sk-decrypted");
            aiConfig.setModel("gpt-4o-mini");
            when(aiConfigService.getActiveDecryptedConfig(ownerId)).thenReturn(Mono.just(aiConfig));
            when(kbService.hasEmbeddingConfig(ownerId)).thenReturn(true);

            KbChunkSearchResult chunk = new KbChunkSearchResult();
            chunk.setId(chunkId);
            chunk.setDocId(docId);
            chunk.setFilename("react-native-basics.md");
            chunk.setChunkIndex(2);
            chunk.setContent("## 5.1 安装与配置\nnpm install react-native-mmkv");
            chunk.setScore(0.91);
            when(kbService.searchKbVectorWithStats(eq(ownerId), eq(kbId), any(), eq(5)))
                    .thenReturn(Mono.just(new KbService.HybridSearchOutcome(List.of(chunk), 4, 6, 1, false)));
            when(reactAgent.run(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any()))
                    .thenReturn(Flux.just(AiChunk.text("推荐使用 react-native-mmkv"), AiChunk.done()));

            DemoService realDemoService = new DemoService(
                    reactAgent,
                    mock(UserAiConfigMapper.class),
                    aiConfigService,
                    demoMapper,
                    mock(FrameworkMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), kbService),
                    kbService,
                    ragMetricMapper,
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    new JiebaSegmenter(),
                    new ObjectMapper(),
                    llmUsageService,
                    tokenCounterService,
                    null,
                    null);
            realDemoService.setEvalBadcaseService(evalBadcaseService);

            EvalInternalController controller = new EvalInternalController(
                    kbService, realDemoService, kbMapper, tokenCounterService, TEST_EVAL_SECRET, "");

            EvalInternalController.EvalRunRequest req = new EvalInternalController.EvalRunRequest();
            req.setKbId(kbId);
            req.setPrompt("React Native 推荐哪个本地存储库？");
            req.setLanguage("typescript");
            req.setTopK(5);

            var respEntity = controller.runEval(TEST_EVAL_SECRET, req).block();
            assertThat(respEntity).isNotNull();
            assertThat(respEntity.getBody()).isNotNull();
            assertThat(respEntity.getBody().getAnswer()).isEqualTo("推荐使用 react-native-mmkv");
            assertThat(respEntity.getBody().getRetrievedChunks()).hasSize(1);
            assertThat(respEntity.getBody().getBm25Count()).isEqualTo(4);
            assertThat(respEntity.getBody().getVectorCount()).isEqualTo(6);

            // 核心断言：仅检索 1 次且零污染生产表与收件箱
            verify(kbService, org.mockito.Mockito.times(1))
                    .searchKbVectorWithStats(eq(ownerId), eq(kbId), any(), eq(5));
            verify(demoMapper, never()).insert(any(Demo.class));
            verify(ragMetricMapper, never()).insert(any(RagMetric.class));
            verify(evalBadcaseService, never()).captureWeakSignalAsync(any());
            verify(llmUsageService, never()).recordUsageSync(any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("retrievalOnly=true 模式仅执行混合检索，不触发 DemoService LLM 生成")
        void retrievalOnlySkipsLlmGeneration() {
            UUID ownerId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();

            baseRunner()
                    .withPropertyValues(
                            "spring.profiles.active=eval",
                            "app.eval.internal-token=" + TEST_EVAL_SECRET,
                            "app.eval.default-user-id=" + ownerId)
                    .run(context -> {
                        KbService kbService = context.getBean(KbService.class);
                        DemoService demoService = context.getBean(DemoService.class);

                        KbService.HybridSearchOutcome outcome = new KbService.HybridSearchOutcome(
                                List.of(), 3, 0, 0, false);
                        when(kbService.searchKbVectorWithStats(eq(ownerId), eq(kbId), eq("mmkv 安装命令"), eq(5)))
                                .thenReturn(Mono.just(outcome));

                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
                        client.post()
                                .uri("/api/internal/eval/run")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, TEST_EVAL_SECRET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of(
                                        "kbId", kbId.toString(),
                                        "prompt", "mmkv 安装命令",
                                        "retrievalOnly", true))
                                .exchange()
                                .expectStatus().isOk()
                                .expectBody()
                                .jsonPath("$.answer").isEqualTo("")
                                .jsonPath("$.totalTokens").isEqualTo(0)
                                .jsonPath("$.bm25Count").isEqualTo(3);

                        verify(demoService, never()).generateDemo(any(), any());
                    });
        }

        @Test
        @DisplayName("空白 prompt 请求返回 400 Bad Request")
        void blankPromptReturns400() {
            baseRunner()
                    .withPropertyValues(
                            "spring.profiles.active=eval",
                            "app.eval.internal-token=" + TEST_EVAL_SECRET)
                    .run(context -> {
                        WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
                        client.post()
                                .uri("/api/internal/eval/run")
                                .header(EvalInternalController.EVAL_TOKEN_HEADER, TEST_EVAL_SECRET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(Map.of("prompt", "   "))
                                .exchange()
                                .expectStatus().isBadRequest();
                    });
        }
    }
}
