package com.devknowledge.service.ai;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.KbService;
import com.devknowledge.service.KnowledgeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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

                // 验证标准 OpenAI 工具协议消息序列：user -> assistant(toolCalls, reasoning) -> role=tool(toolCallId)
                List<AiProviderAdapter.ChatMessage> history = secondRoundMessages.get();
                assertThat(history).hasSize(3);
                assertThat(history.get(0).role()).isEqualTo("user");
                assertThat(history.get(1).role()).isEqualTo("assistant");
                assertThat(history.get(1).reasoningContent()).isEqualTo("需要查资料");
                assertThat(history.get(1).toolCalls()).hasSize(1);
                String expectedCallId = history.get(1).toolCalls().get(0).id();
                assertThat(expectedCallId).isNotBlank();
                assertThat(history.get(1).toolCalls().get(0).name()).isEqualTo("search_kb");
                assertThat(history.get(2).role()).isEqualTo("tool");
                assertThat(history.get(2).toolCallId()).isEqualTo(expectedCallId);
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

        @Test
        @DisplayName("A -> B -> A -> B 双工具交替死循环被全会话签名集合拦截")
        void blocksABABAlternatingLoop() {
            AtomicInteger round = new AtomicInteger(0);
            AiProviderAdapter ababAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    int r = round.incrementAndGet();
                    return switch (r) {
                        case 1 -> Flux.just(AiChunk.toolCall("c1", "tool_a", "{\"k\":\"1\"}", null));
                        case 2 -> Flux.just(AiChunk.toolCall("c2", "tool_b", "{\"k\":\"2\"}", null));
                        case 3 -> Flux.just(AiChunk.toolCall("c3", "tool_a", "{\"k\":\"1\"}", null));
                        default -> Flux.just(AiChunk.toolCall("c4", "tool_b", "{\"k\":\"2\"}", null));
                    };
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent agent = createAgentWithStubAdapter(ababAdapter);
            AtomicInteger executions = new AtomicInteger(0);
            List<AiChunk> chunks = agent.run(
                            "sys", "test",
                            List.of(new AiFunction("tool_a", "a", "{}"), new AiFunction("tool_b", "b", "{}")),
                            Map.of(
                                    "tool_a", args -> { executions.incrementAndGet(); return Mono.just("res_a"); },
                                    "tool_b", args -> { executions.incrementAndGet(); return Mono.just("res_b"); }
                            ),
                            config, 8)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(executions.get()).isEqualTo(2);
            assertThat(round.get()).isEqualTo(3);
            assertThat(chunks).isNotNull();
            assertThat(chunks.get(chunks.size() - 1).getType()).isEqualTo(AiChunkType.DONE);
            assertThat(chunks.stream()
                    .filter(c -> c.getType() == AiChunkType.TEXT && c.getContent() != null)
                    .map(AiChunk::getContent)
                    .anyMatch(t -> t.contains("检测到重复工具调用"))).isTrue();
        }
    }

    // ==================== 5. P2-T01 并发多工具原序回注、超时/异常自愈与 runWithHistory ====================

    @Nested
    @DisplayName("P2-T01 - 并发多工具原序回注、超时自愈与多轮 runWithHistory")
    class ParallelToolsAndHistoryTests {

        @Test
        @DisplayName("同轮 3 个工具非阻塞并发执行（慢工具先发后完），SSE 带 toolCallId 且回注严格按 0..2 原序")
        void executesMultipleToolsConcurrentlyAndReinjectsInOriginalOrder() {
            AtomicInteger round = new AtomicInteger(0);
            AtomicReference<List<AiProviderAdapter.ChatMessage>> secondRoundMsgs = new AtomicReference<>();

            AiProviderAdapter multiToolAdapter = new AiProviderAdapter() {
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
                                AiChunk.toolCall("call_slow", "tool_slow", "{\"id\":0}", "并行检索"),
                                AiChunk.toolCall("call_fast", "tool_fast", "{\"id\":1}", "并行检索"),
                                AiChunk.toolCall("call_mid", "tool_mid", "{\"id\":2}", "并行检索")
                        );
                    }
                    secondRoundMsgs.set(messages);
                    return Flux.just(AiChunk.text("汇总完成"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent agent = createAgentWithStubAdapter(multiToolAdapter);
            AtomicInteger activeConcurrency = new AtomicInteger(0);
            AtomicInteger peakConcurrency = new AtomicInteger(0);

            ToolHandler slowHandler = a -> Mono.defer(() -> {
                int active = activeConcurrency.incrementAndGet();
                peakConcurrency.accumulateAndGet(active, Math::max);
                return Mono.just("RESULT_0_SLOW")
                        .delayElement(Duration.ofMillis(220))
                        .doFinally(sig -> activeConcurrency.decrementAndGet());
            });
            ToolHandler fastHandler = a -> Mono.defer(() -> {
                int active = activeConcurrency.incrementAndGet();
                peakConcurrency.accumulateAndGet(active, Math::max);
                return Mono.just("RESULT_1_FAST")
                        .delayElement(Duration.ofMillis(25))
                        .doFinally(sig -> activeConcurrency.decrementAndGet());
            });
            ToolHandler midHandler = a -> Mono.defer(() -> {
                int active = activeConcurrency.incrementAndGet();
                peakConcurrency.accumulateAndGet(active, Math::max);
                return Mono.just("RESULT_2_MID")
                        .delayElement(Duration.ofMillis(110))
                        .doFinally(sig -> activeConcurrency.decrementAndGet());
            });

            List<AiChunk> chunks = agent.run(
                            "sys", "并行查询三个来源",
                            List.of(
                                    new AiFunction("tool_slow", "s", "{}"),
                                    new AiFunction("tool_fast", "f", "{}"),
                                    new AiFunction("tool_mid", "m", "{}")),
                            Map.of(
                                    "tool_slow", slowHandler,
                                    "tool_fast", fastHandler,
                                    "tool_mid", midHandler),
                            config, 4)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            // 确定性证明 3 个工具确实并发在飞（而非顺序 concatMap），且快工具结果先于慢工具推给 SSE
            assertThat(peakConcurrency.get()).isGreaterThanOrEqualTo(2);
            assertThat(chunks).isNotNull();

            // SSE TOOL_CALL 与 TOOL_RESULT 均携带精准 toolCallId，且快工具结果先到先推
            List<AiChunk> toolCallEvents = chunks.stream().filter(c -> c.getType() == AiChunkType.TOOL_CALL).toList();
            List<AiChunk> toolResultEvents = chunks.stream().filter(c -> c.getType() == AiChunkType.TOOL_RESULT).toList();
            assertThat(toolCallEvents).extracting(AiChunk::getToolCallId)
                    .containsExactly("call_slow", "call_fast", "call_mid");
            assertThat(toolResultEvents).extracting(AiChunk::getToolCallId)
                    .containsExactly("call_fast", "call_mid", "call_slow");
            assertThat(toolResultEvents).allMatch(c -> !c.isError());

            // 回注给第 2 轮模型的历史必须严格按 0..2 原序：1 user + 1 assistant(3 toolCalls) + 3 role="tool"
            List<AiProviderAdapter.ChatMessage> history = secondRoundMsgs.get();
            assertThat(history).hasSize(5);
            assertThat(history.get(1).role()).isEqualTo("assistant");
            assertThat(history.get(1).toolCalls()).extracting(ToolCall::id)
                    .containsExactly("call_slow", "call_fast", "call_mid");
            assertThat(history.get(2).role()).isEqualTo("tool");
            assertThat(history.get(2).toolCallId()).isEqualTo("call_slow");
            assertThat(history.get(2).content()).isEqualTo("RESULT_0_SLOW");
            assertThat(history.get(3).role()).isEqualTo("tool");
            assertThat(history.get(3).toolCallId()).isEqualTo("call_fast");
            assertThat(history.get(3).content()).isEqualTo("RESULT_1_FAST");
            assertThat(history.get(4).role()).isEqualTo("tool");
            assertThat(history.get(4).toolCallId()).isEqualTo("call_mid");
            assertThat(history.get(4).content()).isEqualTo("RESULT_2_MID");
        }

        @Test
        @DisplayName("工具运行期超时或异常转 isError=true role=tool 回注自愈，不中断同批成功工具；连续两轮全失败硬停")
        void recoversFromToolTimeoutAndRuntimeErrorAndStopsAfterTwoAllFailRounds() {
            // 1. 单工具超时 + 单工具成功 -> 转 isError=true 回注后第 2 轮模型成功自愈回答
            AtomicInteger round = new AtomicInteger(0);
            AtomicReference<List<AiProviderAdapter.ChatMessage>> secondRoundMsgs = new AtomicReference<>();

            AiProviderAdapter healingAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    if (round.incrementAndGet() == 1) {
                        return Flux.just(
                                AiChunk.toolCall("call_hang", "slow_tool", "{}", null),
                                AiChunk.toolCall("call_ok", "ok_tool", "{}", null)
                        );
                    }
                    secondRoundMsgs.set(messages);
                    return Flux.just(AiChunk.text("已根据成功工具并绕过超时工具完成回答"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent shortTimeoutAgent = new ReActAgent(
                    new AiProviderFactory(List.of(healingAdapter)),
                    new ContextOrchestrator(),
                    Duration.ofMillis(120));

            List<AiChunk> chunks = shortTimeoutAgent.run(
                            "sys", "测试自愈",
                            List.of(new AiFunction("slow_tool", "s", "{}"), new AiFunction("ok_tool", "o", "{}")),
                            Map.of(
                                    "slow_tool", a -> Mono.never(),
                                    "ok_tool", a -> Mono.just("OK_DATA")),
                            config, 4)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).isNotNull();
            assertThat(chunks.stream().filter(c -> c.getType() == AiChunkType.TOOL_RESULT && c.isError()).count())
                    .isEqualTo(1);
            assertThat(chunks.get(chunks.size() - 1).getType()).isEqualTo(AiChunkType.DONE);
            assertThat(secondRoundMsgs.get().get(2).isError()).isTrue();
            assertThat(secondRoundMsgs.get().get(2).content()).contains("超时");
            assertThat(secondRoundMsgs.get().get(3).isError()).isFalse();
            assertThat(secondRoundMsgs.get().get(3).content()).isEqualTo("OK_DATA");

            // 2. 连续 2 轮全部工具抛异常 -> consecutiveAllFail >= 2 硬停止
            AtomicInteger failRound = new AtomicInteger(0);
            AiProviderAdapter allFailAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    int r = failRound.incrementAndGet();
                    return Flux.just(AiChunk.toolCall("cf_" + r, "boom_tool", "{\"try\":" + r + "}", null));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent failAgent = createAgentWithStubAdapter(allFailAdapter);
            List<AiChunk> failChunks = failAgent.run(
                            "sys", "连续失败",
                            List.of(new AiFunction("boom_tool", "b", "{}")),
                            Map.of("boom_tool", a -> Mono.error(new RuntimeException("DB timeout"))),
                            config, 5)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(failRound.get()).isEqualTo(2);
            assertThat(failChunks).isNotNull();
            assertThat(failChunks.stream()
                    .filter(c -> c.getType() == AiChunkType.TEXT && c.getContent() != null)
                    .map(AiChunk::getContent)
                    .anyMatch(t -> t.contains("连续多轮工具调用失败"))).isTrue();
        }

        @Test
        @DisplayName("runWithHistory 正确拼接多轮历史并接入自定义 ContextOrchestrator")
        void runWithHistoryPrependsConversationHistory() {
            AtomicReference<List<AiProviderAdapter.ChatMessage>> received = new AtomicReference<>();
            AiProviderAdapter captureAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    received.set(messages);
                    return Flux.just(AiChunk.text("已改为 Hilt 注入"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };

            ReActAgent agent = createAgentWithStubAdapter(captureAdapter);
            List<AiProviderAdapter.ChatMessage> priorHistory = List.of(
                    AiProviderAdapter.ChatMessage.user("写一个 Android ViewModel"),
                    AiProviderAdapter.ChatMessage.assistant("class MyViewModel : ViewModel()")
            );

            List<AiChunk> chunks = agent.runWithHistory(
                            config, "你是 Android 专家", priorHistory, "把它改成 Hilt 注入",
                            List.of(), Map.of(), 3)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(chunks).extracting(AiChunk::getType)
                    .containsExactly(AiChunkType.TEXT, AiChunkType.DONE);
            assertThat(received.get()).hasSize(3);
            assertThat(received.get().get(0).content()).isEqualTo("写一个 Android ViewModel");
            assertThat(received.get().get(1).content()).isEqualTo("class MyViewModel : ViewModel()");
            assertThat(received.get().get(2).content()).isEqualTo("把它改成 Hilt 注入");
        }
    }

    // ==================== 6. B5 + S6 状态码透传与错误脱敏 ====================

    @Nested
    @DisplayName("B5 + S6 - 状态异常透传、流式干净提示与敏感凭据脱敏")
    class ErrorPropagationAndSanitizationTests {

        @Test
        @DisplayName("第 0 轮未发射输出时 ResponseStatusException(402/429/503) 与 AccessDeniedException 直接 Flux.error 透传")
        void round0BeforeOutputPropagatesStatusAndAccessDeniedExceptions() {
            AiProviderAdapter error402Adapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    return Flux.error(new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "官方赠送额度已用完"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };
            ReActAgent agent402 = createAgentWithStubAdapter(error402Adapter);
            assertThatThrownBy(() -> agent402.run("sys", "hi", List.of(), Map.of(), config)
                    .collectList().block(Duration.ofSeconds(2)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> {
                        ResponseStatusException rse = (ResponseStatusException) ex;
                        assertThat(rse.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
                        assertThat(rse.getReason()).contains("官方赠送额度已用完");
                    });

            AiProviderAdapter deniedAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    return Flux.error(new AccessDeniedException("无权使用他人托管额度"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };
            ReActAgent agentDenied = createAgentWithStubAdapter(deniedAdapter);
            assertThatThrownBy(() -> agentDenied.run("sys", "hi", List.of(), Map.of(), config)
                    .collectList().block(Duration.ofSeconds(2)))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("已进入流式输出后遇到 ResponseStatusException(429) 输出干净 reason（不带状态码前缀）并脱敏普通异常")
        void midStreamStatusExceptionEmitsCleanReasonAndSanitizesGenericErrors() {
            AiProviderAdapter midStream429Adapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    return Flux.concat(
                            Flux.just(AiChunk.text("已输出部分内容")),
                            Flux.error(new ResponseStatusException(
                                    HttpStatus.TOO_MANY_REQUESTS,
                                    "该官方赠送额度当前并发请求已达上限，请稍后再试")));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };
            ReActAgent agent429 = createAgentWithStubAdapter(midStream429Adapter);
            AtomicReference<ResponseStatusException> bizErrRef = new AtomicReference<>();
            List<AiChunk> chunks = agent429.run("sys", "hi", List.of(), Map.of(), config)
                    .contextWrite(ReActAgent.attachBusinessStatusErrorRef(bizErrRef))
                    .collectList()
                    .block(Duration.ofSeconds(2));

            assertThat(chunks).extracting(AiChunk::getType)
                    .containsExactly(AiChunkType.TEXT, AiChunkType.ERROR, AiChunkType.DONE);
            assertThat(chunks.get(1).getContent())
                    .isEqualTo("该官方赠送额度当前并发请求已达上限，请稍后再试")
                    .doesNotContain("429")
                    .doesNotContain("TOO_MANY_REQUESTS");
            assertThat(bizErrRef.get()).isNotNull();
            assertThat(bizErrRef.get().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

            // 普通异常中的 Bearer 凭据在发往 AiChunk.error 前必须脱敏
            AiProviderAdapter secretLeakAdapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<AiFunction> tools, UserAiConfig cfg) {
                    return Flux.error(new RuntimeException("Upstream error with Bearer sk-leak-secret-999"));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };
            List<AiChunk> sanitizedChunks = createAgentWithStubAdapter(secretLeakAdapter)
                    .run("sys", "hi", List.of(), Map.of(), config)
                    .collectList()
                    .block(Duration.ofSeconds(2));

            assertThat(sanitizedChunks).extracting(AiChunk::getType)
                    .containsExactly(AiChunkType.ERROR, AiChunkType.DONE);
            assertThat(sanitizedChunks.get(0).getContent())
                    .contains("Bearer [REDACTED]")
                    .doesNotContain("sk-leak-secret-999");
        }
    }
}
