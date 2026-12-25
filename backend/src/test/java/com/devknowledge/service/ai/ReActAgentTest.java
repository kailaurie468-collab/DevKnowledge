package com.devknowledge.service.ai;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.KbService;
import com.devknowledge.service.KnowledgeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ReActAgent 核心单元测试
 * 覆盖：下游取消传播销毁上游 Disposable、NonBlocking 线程响应式 ToolHandler、
 * 畸形 tool_call 显式发出 ERROR+DONE 终止流、以及跨轮死循环检测。
 */
@DisplayName("ReActAgent - 响应式推理引擎")
class ReActAgentTest {

    private UserAiConfig config;

    @BeforeEach
    void setUp() {
        config = new UserAiConfig();
        config.setProvider("openai");
        config.setBaseUrl("https://api.openai.com/v1");
        config.setApiKey("sk-test-key");
        config.setModel("gpt-4o-mini");
        config.setMaxTokens(1024);
    }

    private ReActAgent createAgentWithStubAdapter(AiProviderAdapter stubAdapter) {
        AiProviderFactory factory = new AiProviderFactory(List.of(stubAdapter));
        return new ReActAgent(factory);
    }

    // ==================== 1. 取消传播 ====================

    @Nested
    @DisplayName("取消传播 - 下游 cancel 自动销毁上游 Disposable")
    class CancellationPropagationTests {

        @Test
        @DisplayName("LLM 流式输出中途取消订阅，上游流 Disposable 立即被 dispose")
        void cancelDuringLlmStreamDisposesUpstream() throws Exception {
            AtomicReference<Disposable> upstreamDisposableRef = new AtomicReference<>();
            AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
            CountDownLatch firstChunkLatch = new CountDownLatch(1);

            AiProviderAdapter stubAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    return Flux.<AiChunk>create(sink -> {
                        Disposable upstream = Disposables.single();
                        upstreamDisposableRef.set(upstream);
                        sink.onDispose(upstream);
                        sink.onCancel(() -> upstreamCancelled.set(true));
                        sink.next(AiChunk.text("首段增量文本"));
                        // 保持流未完结，模拟上游长耗时生成
                    });
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent agent = createAgentWithStubAdapter(stubAdapter);
            List<AiChunk> received = Collections.synchronizedList(new ArrayList<>());

            Disposable subscription = agent.run("system", "hello", List.of(), Map.of(), config)
                    .subscribe(chunk -> {
                        received.add(chunk);
                        firstChunkLatch.countDown();
                    });

            assertThat(firstChunkLatch.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(upstreamDisposableRef.get()).isNotNull();
            assertThat(upstreamDisposableRef.get().isDisposed()).isFalse();

            // 下游主动取消
            subscription.dispose();

            assertThat(upstreamCancelled.get()).isTrue();
            assertThat(upstreamDisposableRef.get().isDisposed()).isTrue();
        }

        @Test
        @DisplayName("异步工具执行中途取消订阅，工具 Mono 的 Disposable 立即被 dispose 且不再进入下一轮")
        void cancelDuringAsyncToolDisposesToolAndStopsNextRound() throws Exception {
            AtomicReference<Disposable> toolDisposableRef = new AtomicReference<>();
            AtomicBoolean toolCancelled = new AtomicBoolean(false);
            AtomicInteger adapterCallCount = new AtomicInteger(0);
            CountDownLatch toolStartedLatch = new CountDownLatch(1);

            AiProviderAdapter stubAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    adapterCallCount.incrementAndGet();
                    return Flux.just(AiChunk.toolCall("search_kb", "{\"query\":\"reactor cancel\"}"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ToolHandler pendingTool = args -> Mono.<String>create(sink -> {
                Disposable d = Disposables.single();
                toolDisposableRef.set(d);
                sink.onDispose(d);
                sink.onCancel(() -> toolCancelled.set(true));
                toolStartedLatch.countDown();
            });

            AiFunction searchFn = new AiFunction("search_kb", "search", "{}");
            ReActAgent agent = createAgentWithStubAdapter(stubAdapter);

            Disposable subscription = agent.run(
                    "system", "question",
                    List.of(searchFn), Map.of("search_kb", pendingTool),
                    config
            ).subscribe();

            assertThat(toolStartedLatch.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(toolDisposableRef.get()).isNotNull();
            assertThat(toolDisposableRef.get().isDisposed()).isFalse();

            // 在工具尚未返回时取消下游
            subscription.dispose();

            assertThat(toolCancelled.get()).isTrue();
            assertThat(toolDisposableRef.get().isDisposed()).isTrue();
            assertThat(adapterCallCount.get()).isEqualTo(1);
        }
    }

    // ==================== 2. 非阻塞响应式 ToolHandler ====================

    @Nested
    @DisplayName("非阻塞工具执行 - 兼容 Reactor NonBlocking 线程")
    class NonBlockingToolExecutionTests {

        @Test
        @DisplayName("在 NonBlocking 调度线程完成多轮工具调用与回答，无任何 block() 异常且无连续同角色消息")
        void executesReactiveToolOnNonBlockingThread() {
            Scheduler nonBlockingScheduler = Schedulers.newParallel("non-blocking-verify", 1);
            try {
                AtomicBoolean ranOnNonBlocking = new AtomicBoolean(false);
                AtomicInteger round = new AtomicInteger(0);
                AtomicReference<List<AiProviderAdapter.ChatMessage>> secondRoundMessages = new AtomicReference<>();

                AiProviderAdapter stubAdapter = new AiProviderAdapter() {
                    @Override
                    public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                        return Flux.empty();
                    }

                    @Override
                    public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                         List<AiFunction> tools, UserAiConfig cfg) {
                        int r = round.incrementAndGet();
                        if (r == 1) {
                            return Flux.just(
                                    AiChunk.text("先检索知识库。"),
                                    AiChunk.toolCall("search_kb", "{\"query\":\"WebFlux\"}", "需要查资料")
                            );
                        }
                        secondRoundMessages.set(messages);
                        return Flux.just(AiChunk.text("基于知识库的最终代码实现"));
                    }

                    @Override
                    public String getProviderName() {
                        return "openai-compatible";
                    }
                };

                ToolHandler asyncKbTool = argumentsJson -> Mono.defer(() -> {
                    ranOnNonBlocking.set(Schedulers.isInNonBlockingThread());
                    return Mono.just("【webflux.md】响应式流严禁调用 block()").delayElement(Duration.ofMillis(10));
                });

                ReActAgent agent = createAgentWithStubAdapter(stubAdapter);
                Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();

                List<AiChunk> chunks = agent.run(
                                "system",
                                "写一个 WebFlux 示例",
                                List.of(new AiFunction("search_kb", "检索", "{}")),
                                Map.of("search_kb", asyncKbTool),
                                config,
                                5,
                                counts)
                        .subscribeOn(nonBlockingScheduler)
                        .collectList()
                        .block(Duration.ofSeconds(5));

                assertThat(ranOnNonBlocking.get()).isTrue();
                assertThat(chunks).isNotNull();
                assertThat(chunks.stream().map(AiChunk::getType).toList())
                        .containsExactly(
                                AiChunkType.TEXT,
                                AiChunkType.TOOL_CALL,
                                AiChunkType.TOOL_RESULT,
                                AiChunkType.TEXT,
                                AiChunkType.DONE
                        );
                assertThat(counts.get("search_kb").get()).isEqualTo(1);

                // 验证消息序列无连续 assistant 冲突
                List<AiProviderAdapter.ChatMessage> history = secondRoundMessages.get();
                assertThat(history).hasSize(3);
                assertThat(history.get(0).role()).isEqualTo("user");
                assertThat(history.get(1).role()).isEqualTo("assistant");
                assertThat(history.get(1).reasoningContent()).isEqualTo("需要查资料");
                assertThat(history.get(2).role()).isEqualTo("user");
                assertThat(history.get(2).content()).contains("响应式流严禁调用 block()");
            } finally {
                nonBlockingScheduler.dispose();
            }
        }

        @Test
        @DisplayName("DemoToolProvider.getKbHandler 在 NonBlocking 线程非阻塞执行且安全处理 score=null")
        void demoToolProviderKbHandlerIsNonBlocking() {
            Scheduler nonBlockingScheduler = Schedulers.newParallel("tool-provider-nb", 1);
            try {
                KnowledgeService knowledgeService = mock(KnowledgeService.class);
                KbService kbService = mock(KbService.class);
                UUID userId = UUID.randomUUID();
                UUID kbId = UUID.randomUUID();

                KbChunkSearchResult chunk = new KbChunkSearchResult();
                chunk.setFilename("guide.md");
                chunk.setContent("Spring WebFlux 非阻塞指南");
                chunk.setScore(Double.NaN); // 验证非有限分值不触发格式化异常

                when(kbService.searchKbVector(eq(userId), eq(kbId), eq("webflux"), anyInt()))
                        .thenReturn(Mono.just(List.of(chunk)).delayElement(Duration.ofMillis(10)));

                DemoToolProvider provider = new DemoToolProvider(knowledgeService, kbService);
                ToolHandler handler = provider.getKbHandler(userId, kbId);

                String output = Mono.defer(() -> handler.execute("{\"query\":\"webflux\"}"))
                        .subscribeOn(nonBlockingScheduler)
                        .block(Duration.ofSeconds(3));

                assertThat(output).contains("【guide.md】");
                assertThat(output).contains("Spring WebFlux 非阻塞指南");
            } finally {
                nonBlockingScheduler.dispose();
            }
        }
    }

    // ==================== 3. 畸形 tool_call 兜底 ====================

    @Nested
    @DisplayName("畸形 tool_call 兜底 - 发出 ERROR + DONE 并正常结束")
    class MalformedToolCallTests {

        @Test
        @DisplayName("缺失或空白 function name 时发出 ERROR + DONE，绝不挂起")
        void missingFunctionNameEmitsErrorAndDone() {
            AiProviderAdapter stubAdapter = singleChunkAdapter(AiChunk.toolCall("   ", "{\"query\":\"x\"}"));
            ReActAgent agent = createAgentWithStubAdapter(stubAdapter);

            List<AiChunk> chunks = agent.run(
                            "system", "test",
                            List.of(new AiFunction("search_kb", "desc", "{}")),
                            Map.of("search_kb", args -> Mono.just("ok")),
                            config)
                    .collectList()
                    .block(Duration.ofSeconds(2));

            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.ERROR);
            assertThat(chunks.get(0).getContent()).contains("缺少 function name");
            assertThat(chunks.get(1).getType()).isEqualTo(AiChunkType.DONE);
        }

        @Test
        @DisplayName("非法字符或未注册 function name 时发出 ERROR + DONE")
        void illegalOrUnregisteredFunctionNameEmitsErrorAndDone() {
            AiProviderAdapter illegalCharAdapter = singleChunkAdapter(AiChunk.toolCall("bad tool();", "{}"));
            ReActAgent agent1 = createAgentWithStubAdapter(illegalCharAdapter);

            List<AiChunk> chunks1 = agent1.run("system", "test", List.of(), Map.of(), config)
                    .collectList()
                    .block(Duration.ofSeconds(2));
            assertThat(chunks1).extracting(AiChunk::getType)
                    .containsExactly(AiChunkType.ERROR, AiChunkType.DONE);

            AiProviderAdapter unknownToolAdapter = singleChunkAdapter(AiChunk.toolCall("nonexistent_tool", "{}"));
            ReActAgent agent2 = createAgentWithStubAdapter(unknownToolAdapter);

            List<AiChunk> chunks2 = agent2.run(
                            "system", "test",
                            List.of(new AiFunction("search_kb", "desc", "{}")),
                            Map.of("search_kb", args -> Mono.just("ok")),
                            config)
                    .collectList()
                    .block(Duration.ofSeconds(2));
            assertThat(chunks2).extracting(AiChunk::getType)
                    .containsExactly(AiChunkType.ERROR, AiChunkType.DONE);
        }

        @Test
        @DisplayName("工具参数 JSON 损坏或非 JSON 对象时发出 ERROR + DONE")
        void malformedArgumentsJsonEmitsErrorAndDone() {
            AiProviderAdapter brokenJsonAdapter = singleChunkAdapter(
                    AiChunk.toolCall("search_kb", "{\"query\": unclosed"));
            ReActAgent agent = createAgentWithStubAdapter(brokenJsonAdapter);

            List<AiChunk> chunks = agent.run(
                            "system", "test",
                            List.of(new AiFunction("search_kb", "desc", "{}")),
                            Map.of("search_kb", args -> Mono.just("ok")),
                            config)
                    .collectList()
                    .block(Duration.ofSeconds(2));

            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.ERROR);
            assertThat(chunks.get(0).getContent()).contains("JSON 解析失败");
            assertThat(chunks.get(1).getType()).isEqualTo(AiChunkType.DONE);
        }

        private AiProviderAdapter singleChunkAdapter(AiChunk chunk) {
            return new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    return Flux.just(chunk);
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };
        }
    }

    // ==================== 4. 死循环检测 ====================

    @Nested
    @DisplayName("死循环检测 - 拦截相同及跨轮交替重复工具调用")
    class LoopDetectionTests {

        @Test
        @DisplayName("相邻轮词序等价的相同查询（'android viewmodel' vs 'ViewModel Android'）被拦截终止")
        void blocksImmediateEquivalentDuplicateToolCall() {
            AtomicInteger round = new AtomicInteger(0);
            AiProviderAdapter loopingAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    int r = round.incrementAndGet();
                    if (r == 1) {
                        return Flux.just(AiChunk.toolCall("search_kb", "{\"query\":\"android viewmodel\"}"));
                    }
                    return Flux.just(AiChunk.toolCall("search_kb", "{\"query\":\"ViewModel Android\"}"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent agent = createAgentWithStubAdapter(loopingAdapter);
            AtomicInteger toolExecutions = new AtomicInteger(0);

            List<AiChunk> chunks = agent.run(
                            "system", "test",
                            List.of(new AiFunction("search_kb", "desc", "{}")),
                            Map.of("search_kb", args -> {
                                toolExecutions.incrementAndGet();
                                return Mono.just("结果片段");
                            }),
                            config, 6)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(toolExecutions.get()).isEqualTo(1);
            assertThat(chunks).isNotNull();
            assertThat(chunks.get(chunks.size() - 1).getType()).isEqualTo(AiChunkType.DONE);
            assertThat(chunks.stream()
                    .filter(c -> c.getType() == AiChunkType.TEXT && c.getContent() != null)
                    .map(AiChunk::getContent)
                    .anyMatch(t -> t.contains("检测到重复工具调用"))).isTrue();
        }

        @Test
        @DisplayName("A -> B -> A 跨轮交替死循环同样被全会话历史签名拦截")
        void blocksAlternatingTwoStepLoop() {
            AtomicInteger round = new AtomicInteger(0);
            AiProviderAdapter alternatingAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    int r = round.incrementAndGet();
                    if (r == 1) {
                        return Flux.just(AiChunk.toolCall("search_kb", "{\"query\":\"topic_alpha\"}"));
                    }
                    if (r == 2) {
                        return Flux.just(AiChunk.toolCall("search_kb", "{\"query\":\"topic_beta\"}"));
                    }
                    // 第 3 轮回到第 1 轮已执行过的参数
                    return Flux.just(AiChunk.toolCall("search_kb", "{\"query\":\"topic_alpha\"}"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent agent = createAgentWithStubAdapter(alternatingAdapter);
            AtomicInteger toolExecutions = new AtomicInteger(0);

            List<AiChunk> chunks = agent.run(
                            "system", "test",
                            List.of(new AiFunction("search_kb", "desc", "{}")),
                            Map.of("search_kb", args -> {
                                toolExecutions.incrementAndGet();
                                return Mono.just("命中内容 " + toolExecutions.get());
                            }),
                            config, 8)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(toolExecutions.get()).isEqualTo(2);
            assertThat(round.get()).isEqualTo(3);
            assertThat(chunks).isNotNull();
            assertThat(chunks.get(chunks.size() - 1).getType()).isEqualTo(AiChunkType.DONE);
            assertThat(chunks.stream()
                    .filter(c -> c.getType() == AiChunkType.TEXT && c.getContent() != null)
                    .map(AiChunk::getContent)
                    .anyMatch(t -> t.contains("检测到重复工具调用"))).isTrue();
        }
    }
}
