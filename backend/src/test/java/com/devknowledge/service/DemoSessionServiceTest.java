package com.devknowledge.service;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.dto.CreateDemoSessionRequest;
import com.devknowledge.dto.DemoSessionDetailResponse;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.SendSessionMessageRequest;
import com.devknowledge.dto.UpdateDemoSessionRequest;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.DemoMessageMapper;
import com.devknowledge.mapper.DemoSessionMapper;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.mapper.LlmUsageMapper;
import com.devknowledge.mapper.RagMetricMapper;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.DemoSession;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.model.PgJsonbTypeHandler;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.UuidTypeHandler;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.AiFunction;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.ContextOrchestrator;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.ReActAgent;
import com.devknowledge.service.ai.ToolHandler;
import com.devknowledge.service.router.IntentRouterService;
import com.devknowledge.service.router.IntentTarget;
import com.devknowledge.service.router.RoutePlan;
import com.devknowledge.service.search.UnifiedRetrievalService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DemoSessionService & DemoService - V25 实体契约、并发锁、regenerate 防丢原消息与结构化 toolCallId 配对")
class DemoSessionServiceTest {

    private DemoSessionMapper sessionMapper;
    private DemoMessageMapper messageMapper;
    private DemoMapper demoMapper;
    private DemoMessageService messageService;
    private QueryRewriterService queryRewriterService;
    private ReActAgent reactAgent;
    private ContextOrchestrator contextOrchestrator;
    private AiConfigService aiConfigService;
    private KnowledgeBaseMapper knowledgeBaseMapper;
    private KbService kbService;
    private WikiRetrievalService wikiRetrievalService;
    private SkillService skillService;
    private IntentRouterService intentRouterService;
    private UnifiedRetrievalService unifiedRetrievalService;
    private RagMetricMapper ragMetricMapper;
    private LlmUsageMapper llmUsageMapper;
    private LlmUsageService llmUsageService;
    private TokenCounterService tokenCounterService;
    private ObjectMapper objectMapper;
    private DemoService demoService;
    private DemoSessionService sessionService;

    private UUID ownerId;
    private UUID attackerId;
    private UUID sessionId;
    private UserAiConfig activeConfig;

    @BeforeAll
    static void initMyBatisTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, DemoSession.class);
        TableInfoHelper.initTableInfo(assistant, DemoMessage.class);
    }

    @BeforeEach
    void setUp() {
        ownerId = UUID.randomUUID();
        attackerId = UUID.randomUUID();
        sessionId = UUID.randomUUID();

        activeConfig = new UserAiConfig();
        activeConfig.setId(UUID.randomUUID());
        activeConfig.setUserId(ownerId);
        activeConfig.setProvider("openai");
        activeConfig.setBaseUrl("https://api.openai.com/v1");
        activeConfig.setApiKey("sk-decrypted");
        activeConfig.setModel("gpt-4o-mini");
        activeConfig.setMaxTokens(4096);

        sessionMapper = mock(DemoSessionMapper.class);
        messageMapper = mock(DemoMessageMapper.class);
        demoMapper = mock(DemoMapper.class);
        queryRewriterService = mock(QueryRewriterService.class);
        reactAgent = mock(ReActAgent.class);
        tokenCounterService = new TokenCounterService();
        contextOrchestrator = new ContextOrchestrator(tokenCounterService);
        aiConfigService = mock(AiConfigService.class);
        knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);
        kbService = mock(KbService.class);
        skillService = mock(SkillService.class);
        intentRouterService = mock(IntentRouterService.class);
        unifiedRetrievalService = mock(UnifiedRetrievalService.class);
        ragMetricMapper = mock(RagMetricMapper.class);
        llmUsageMapper = mock(LlmUsageMapper.class);
        llmUsageService = new LlmUsageService(llmUsageMapper);
        objectMapper = new ObjectMapper().findAndRegisterModules();

        when(aiConfigService.getActiveDecryptedConfig(ownerId)).thenReturn(Mono.just(activeConfig));

        DemoToolProvider toolProvider = new DemoToolProvider(mock(KnowledgeService.class), kbService);
        FrameworkMapper frameworkMapper = mock(FrameworkMapper.class);
        wikiRetrievalService = mock(WikiRetrievalService.class);

        demoService = new DemoService(
                reactAgent,
                mock(UserAiConfigMapper.class),
                aiConfigService,
                demoMapper,
                frameworkMapper,
                toolProvider,
                kbService,
                ragMetricMapper,
                wikiRetrievalService,
                skillService,
                new JiebaSegmenter(),
                objectMapper,
                llmUsageService,
                tokenCounterService,
                intentRouterService,
                unifiedRetrievalService);

        messageService = new DemoMessageService(messageMapper, sessionMapper, demoMapper, null);

        sessionService = new DemoSessionService(
                sessionMapper,
                messageService,
                queryRewriterService,
                demoService,
                reactAgent,
                contextOrchestrator,
                aiConfigService,
                frameworkMapper,
                knowledgeBaseMapper,
                toolProvider,
                kbService,
                wikiRetrievalService,
                skillService,
                intentRouterService,
                unifiedRetrievalService,
                ragMetricMapper,
                llmUsageService,
                tokenCounterService,
                objectMapper);
    }

    private DemoSession buildOwnedSession() {
        DemoSession s = new DemoSession();
        s.setId(sessionId);
        s.setUserId(ownerId);
        s.setTitle("新对话");
        s.setStatus("active");
        s.setLanguage("kotlin");
        s.setTopK(5);
        s.setRetrievalSource("auto");
        s.setCagMode(false);
        s.setMessageCount(0);
        s.setCreatedAt(Instant.now());
        s.setUpdatedAt(Instant.now());
        return s;
    }

    @Nested
    @DisplayName("V25 迁移幂等约束与实体 TypeHandler 注解校验")
    class V25SchemaAndEntityMappingTests {

        @Test
        @DisplayName("DemoSession、DemoMessage 标注 autoResultMap=true 且 JSONB/UUID 列显式绑定 PgJsonbTypeHandler / UuidTypeHandler")
        void entitiesBindPgJsonbAndUuidTypeHandlers() throws Exception {
            TableName sessionTable = DemoSession.class.getAnnotation(TableName.class);
            assertThat(sessionTable).isNotNull();
            assertThat(sessionTable.value()).isEqualTo("demo_sessions");
            assertThat(sessionTable.autoResultMap()).isTrue();
            assertFieldHandler(DemoSession.class, "threadMetadata", PgJsonbTypeHandler.class);
            assertFieldHandler(DemoSession.class, "id", UuidTypeHandler.class);
            assertFieldHandler(DemoSession.class, "userId", UuidTypeHandler.class);

            TableName msgTable = DemoMessage.class.getAnnotation(TableName.class);
            assertThat(msgTable).isNotNull();
            assertThat(msgTable.value()).isEqualTo("demo_messages");
            assertThat(msgTable.autoResultMap()).isTrue();
            for (String jsonbField : List.of("sources", "toolTrajectory", "routeInfo", "metadata")) {
                assertFieldHandler(DemoMessage.class, jsonbField, PgJsonbTypeHandler.class);
            }
            assertFieldHandler(DemoMessage.class, "id", UuidTypeHandler.class);
            assertFieldHandler(DemoMessage.class, "sessionId", UuidTypeHandler.class);

            assertFieldHandler(Demo.class, "sessionId", UuidTypeHandler.class);
            assertFieldHandler(Demo.class, "messageId", UuidTypeHandler.class);
        }

        @Test
        @DisplayName("V25 SQL 脚本全量使用 IF NOT EXISTS 幂等语法并包含全部表、列、外键与索引")
        void v25MigrationSqlContainsAllIdempotentStatements() throws Exception {
            Path v25 = Paths.get("src/main/resources/db/migration/V25__create_demo_sessions_and_messages.sql");
            if (!Files.exists(v25)) {
                v25 = Paths.get("backend/src/main/resources/db/migration/V25__create_demo_sessions_and_messages.sql");
            }
            assertThat(Files.isRegularFile(v25)).isTrue();
            String sql = Files.readString(v25, StandardCharsets.UTF_8);

            assertThat(sql)
                    .contains("CREATE TABLE IF NOT EXISTS demo_sessions")
                    .contains("cag_mode BOOLEAN NOT NULL DEFAULT FALSE")
                    .contains("latest_checkpoint_id UUID")
                    .contains("thread_metadata JSONB")
                    .contains("idx_demo_sessions_user_updated")
                    .contains("idx_demo_sessions_user_status")
                    .contains("CREATE TABLE IF NOT EXISTS demo_messages")
                    .contains("rewritten_query TEXT")
                    .contains("tool_trajectory JSONB")
                    .contains("route_info JSONB")
                    .contains("idx_demo_messages_session_created")
                    .contains("ADD COLUMN IF NOT EXISTS session_id UUID")
                    .contains("ADD COLUMN IF NOT EXISTS message_id UUID")
                    .contains("ON DELETE SET NULL")
                    .contains("CREATE INDEX IF NOT EXISTS idx_error_reports_request_id");
        }

        private void assertFieldHandler(Class<?> clazz, String fieldName, Class<?> expectedHandler) throws Exception {
            Field f = clazz.getDeclaredField(fieldName);
            TableField tf = f.getAnnotation(TableField.class);
            assertThat(tf).as("%s.%s 必须包含 @TableField", clazz.getSimpleName(), fieldName).isNotNull();
            assertThat(tf.typeHandler()).isEqualTo(expectedHandler);
        }
    }

    @Nested
    @DisplayName("会话归属权（403/404）、repairRound 硬限（400）与 PATCH 置空配置")
    class SecurityAndCrudTests {

        @Test
        @DisplayName("跨用户访问、修改、删除、发消息或重生成均抛出 AccessDeniedException (403)，会话不存在抛 NoSuchElementException (404)")
        void enforcesSessionOwnershipAndNotFound() {
            DemoSession owned = buildOwnedSession();
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);
            UUID missingId = UUID.randomUUID();
            when(sessionMapper.selectById(missingId)).thenReturn(null);

            assertThatThrownBy(() -> sessionService.getSessionDetail(attackerId, sessionId).block())
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> sessionService.updateSession(attackerId, sessionId, new UpdateDemoSessionRequest()).block())
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> sessionService.deleteSession(attackerId, sessionId).block())
                    .isInstanceOf(AccessDeniedException.class);

            SendSessionMessageRequest sendReq = new SendSessionMessageRequest();
            sendReq.setPrompt("尝试越权发消息");
            assertThatThrownBy(() -> sessionService.sendMessage(attackerId, sessionId, sendReq).collectList().block())
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(sessionService.isSessionLocked(sessionId)).isFalse();

            assertThatThrownBy(() -> sessionService.getSessionDetail(ownerId, missingId).block())
                    .isInstanceOf(NoSuchElementException.class);
        }

        @Test
        @DisplayName("repairRound 超出 0..2 服务端硬限时直接返回 IllegalArgumentException (400)")
        void rejectsOutOfRangeRepairRound() {
            SendSessionMessageRequest negativeReq = new SendSessionMessageRequest();
            negativeReq.setPrompt("修复报错");
            negativeReq.setRepairRound(-1);

            SendSessionMessageRequest overMaxReq = new SendSessionMessageRequest();
            overMaxReq.setPrompt("修复报错");
            overMaxReq.setRepairRound(3);

            assertThatThrownBy(() -> sessionService.sendMessage(ownerId, sessionId, negativeReq).collectList().block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("0..2");

            assertThatThrownBy(() -> sessionService.sendMessage(ownerId, sessionId, overMaxReq).collectList().block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("0..2");
        }

        @Test
        @DisplayName("PATCH 更新会话支持显式传 kbId=null 清空知识库，且跨用户 kbId 抛 403")
        @SuppressWarnings("unchecked")
        void patchSupportsExplicitNullClearingAndBlocksCrossUserKb() throws Exception {
            DemoSession owned = buildOwnedSession();
            owned.setKbId(UUID.randomUUID());
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);

            UpdateDemoSessionRequest clearKbPatch = objectMapper.readValue(
                    "{\"title\":\"Android 多轮架构讨论\",\"kbId\":null,\"cagMode\":true}",
                    UpdateDemoSessionRequest.class);

            DemoSession updated = sessionService.updateSession(ownerId, sessionId, clearKbPatch).block();
            assertThat(updated).isNotNull();
            assertThat(updated.getTitle()).isEqualTo("Android 多轮架构讨论");
            assertThat(updated.getKbId()).isNull();
            assertThat(updated.getCagMode()).isTrue();

            ArgumentCaptor<LambdaUpdateWrapper<DemoSession>> wrapperCaptor =
                    ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
            verify(sessionMapper).update(isNull(), wrapperCaptor.capture());
            assertThat(wrapperCaptor.getValue().getSqlSet()).contains("kb_id");

            // 跨用户 kbId -> 403
            UUID victimKbId = UUID.randomUUID();
            KnowledgeBase victimKb = new KnowledgeBase();
            victimKb.setId(victimKbId);
            victimKb.setUserId(attackerId);
            when(knowledgeBaseMapper.selectById(victimKbId)).thenReturn(victimKb);

            UpdateDemoSessionRequest hijackPatch = new UpdateDemoSessionRequest();
            hijackPatch.setKbId(victimKbId);
            assertThatThrownBy(() -> sessionService.updateSession(ownerId, sessionId, hijackPatch).block())
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Nested
    @DisplayName("单飞并发互斥锁（409）、<reference_data> 隔离与防丢原回答的 regenerate")
    class ConcurrencyReferenceIsolationAndRegenerateTests {

        @Test
        @DisplayName("同 sessionId 并发流式请求触发 409 Conflict 且绝不误释放首个活跃流的锁，主流结束后自动释放")
        void singleFlightLockReturns409OnConcurrentSendAndReleasesOnFinish() throws Exception {
            DemoSession owned = buildOwnedSession();
            owned.setRetrievalSource("none");
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);
            when(messageMapper.selectList(any())).thenReturn(List.of());
            when(queryRewriterService.rewriteIfNeeded(any(), anyString(), anyList(), anyString(), any()))
                    .thenReturn(Mono.just(QueryRewriterService.RewriteResult.unchanged("第一条流式消息")));

            CountDownLatch streamEnteredLatch = new CountDownLatch(1);
            CountDownLatch allowFinishLatch = new CountDownLatch(1);

            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenReturn(Flux.create(sink -> {
                        streamEnteredLatch.countDown();
                        Schedulers.boundedElastic().schedule(() -> {
                            try {
                                allowFinishLatch.await(3, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            sink.next(AiChunk.text("完整代码回答"));
                            sink.next(AiChunk.done());
                            sink.complete();
                        });
                    }));

            SendSessionMessageRequest req1 = new SendSessionMessageRequest();
            req1.setPrompt("第一条流式消息");
            req1.setRetrievalSource("none");

            CountDownLatch firstDoneLatch = new CountDownLatch(1);
            Disposable sub1 = sessionService.sendMessage(ownerId, sessionId, req1)
                    .doOnComplete(firstDoneLatch::countDown)
                    .subscribe();

            assertThat(streamEnteredLatch.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(sessionService.isSessionLocked(sessionId)).isTrue();

            // 并发第 2 个请求 -> 必须返回 409 Conflict，且不能误释放第 1 个请求的锁！
            SendSessionMessageRequest req2 = new SendSessionMessageRequest();
            req2.setPrompt("连点并发消息");
            assertThatThrownBy(() -> sessionService.sendMessage(ownerId, sessionId, req2).collectList().block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(409));

            assertThat(sessionService.isSessionLocked(sessionId))
                    .as("409 拒绝并发请求后，主流持有的锁依然有效")
                    .isTrue();

            // 放行主流完成 -> doFinally 自动释放锁
            allowFinishLatch.countDown();
            assertThat(firstDoneLatch.await(3, TimeUnit.SECONDS)).isTrue();
            sub1.dispose();
            assertThat(sessionService.isSessionLocked(sessionId)).isFalse();
        }

        @Test
        @DisplayName("多轮发消息：<reference_data> 仅尾置到当轮发给模型的 userMessage，绝不写入 demo_messages.content 且历史不重复携带；NonBlocking 线程零阻塞")
        @SuppressWarnings("unchecked")
        void referenceDataAppendedOnlyToCurrentModelTurnNeverPersistedInMessageContent() throws Exception {
            UUID kbId = UUID.randomUUID();
            KnowledgeBase ownedKb = new KnowledgeBase();
            ownedKb.setId(kbId);
            ownedKb.setUserId(ownerId);
            when(knowledgeBaseMapper.selectById(kbId)).thenReturn(ownedKb);

            DemoSession owned = buildOwnedSession();
            owned.setKbId(kbId);
            owned.setRetrievalSource("rag");
            owned.setMessageCount(2);
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);

            // 历史消息（即使意外残留 <reference_data> 也必须被剥离）
            DemoMessage hUser = new DemoMessage();
            hUser.setId(UUID.randomUUID());
            hUser.setSessionId(sessionId);
            hUser.setRole("user");
            hUser.setContent("写一个 ViewModel 示例\n<reference_data source=\"knowledge_base\">旧轮检索残余</reference_data>");
            hUser.setCreatedAt(Instant.now().minusSeconds(60));

            DemoMessage hAssistant = new DemoMessage();
            hAssistant.setId(UUID.randomUUID());
            hAssistant.setSessionId(sessionId);
            hAssistant.setRole("assistant");
            hAssistant.setContent("```kotlin\nclass UserViewModel : ViewModel()\n```");
            hAssistant.setCreatedAt(Instant.now().minusSeconds(55));

            when(messageMapper.selectList(any())).thenReturn(List.of(hUser, hAssistant));
            when(kbService.hasEmbeddingConfig(ownerId)).thenReturn(true);

            AtomicBoolean dbCalledOnNonBlocking = new AtomicBoolean(false);
            when(messageMapper.insert(any(DemoMessage.class))).thenAnswer(inv -> {
                if (Schedulers.isInNonBlockingThread()) {
                    dbCalledOnNonBlocking.set(true);
                }
                return 1;
            });

            when(queryRewriterService.rewriteIfNeeded(eq(ownerId), eq("把它改成 Hilt 注入"), anyList(), eq("rag"), any()))
                    .thenReturn(Mono.just(new QueryRewriterService.RewriteResult(
                            "将 Android UserViewModel 改成 Hilt @HiltViewModel 依赖注入",
                            true,
                            List.of("Hilt"),
                            false)));

            KbChunkSearchResult chunk = new KbChunkSearchResult();
            chunk.setId(UUID.randomUUID());
            chunk.setDocId(UUID.randomUUID());
            chunk.setFilename("hilt-viewmodel.md");
            chunk.setChunkIndex(1);
            chunk.setContent("@HiltViewModel class UserViewModel @Inject constructor()");
            chunk.setScore(0.93);
            when(kbService.searchKbVectorWithStats(
                    eq(ownerId),
                    eq(kbId),
                    eq("将 Android UserViewModel 改成 Hilt @HiltViewModel 依赖注入"),
                    eq(5)))
                    .thenReturn(Mono.just(new KbService.HybridSearchOutcome(List.of(chunk), 3, 5, 1, true)));

            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenReturn(Flux.just(
                            AiChunk.thought("结合 Hilt 注解改造 ViewModel"),
                            AiChunk.toolCall("call_01", "search_kb", "{\"query\":\"HiltViewModel\"}", null),
                            AiChunk.toolResult("call_01", "search_kb", "命中 @HiltViewModel 用法", false),
                            AiChunk.text("```kotlin\n@HiltViewModel\nclass UserViewModel @Inject constructor() : ViewModel()\n```"),
                            AiChunk.done()));

            SendSessionMessageRequest sendReq = new SendSessionMessageRequest();
            sendReq.setPrompt("把它改成 Hilt 注入");
            sendReq.setRetrievalSource("rag");
            sendReq.setKbId(kbId);
            sendReq.setRepairRound(1);

            Scheduler nonBlocking = Schedulers.newParallel("netty-sim-session", 1);
            List<ServerSentEvent<String>> events;
            try {
                events = Flux.defer(() -> sessionService.sendMessage(ownerId, sessionId, sendReq))
                        .subscribeOn(nonBlocking)
                        .collectList()
                        .block(Duration.ofSeconds(4));
            } finally {
                nonBlocking.dispose();
            }

            assertThat(dbCalledOnNonBlocking.get()).isFalse();
            assertThat(events).extracting(ServerSentEvent::event)
                    .containsExactly("sources", "thought", "tool_call", "tool_result", "text", "metadata", "done");

            // 1. 验证 SSE tool_call / tool_result 均为含 toolCallId 的结构化 JSON
            JsonNode toolCallJson = objectMapper.readTree(events.get(2).data());
            assertThat(toolCallJson.get("toolCallId").asText()).isEqualTo("call_01");
            assertThat(toolCallJson.get("name").asText()).isEqualTo("search_kb");

            JsonNode toolResultJson = objectMapper.readTree(events.get(3).data());
            assertThat(toolResultJson.get("toolCallId").asText()).isEqualTo("call_01");
            assertThat(toolResultJson.get("result").asText()).isEqualTo("命中 @HiltViewModel 用法");
            assertThat(toolResultJson.get("isError").asBoolean()).isFalse();

            // 2. 验证 SSE metadata 携带 sessionId / messageId / demoId / rewrittenQuery
            JsonNode metaJson = objectMapper.readTree(events.get(5).data());
            assertThat(metaJson.get("sessionId").asText()).isEqualTo(sessionId.toString());
            assertThat(metaJson.get("messageId").asText()).isNotBlank();
            assertThat(metaJson.get("demoId").asText()).isNotBlank();
            assertThat(metaJson.get("rewrittenQuery").asText())
                    .isEqualTo("将 Android UserViewModel 改成 Hilt @HiltViewModel 依赖注入");

            // 3. 验证传给 ReActAgent.runWithHistory 的参数：
            //    - systemPrompt 稳定（不含 <reference_data>）
            //    - history 已剥离旧 <reference_data>
            //    - 当轮 userMessage 尾部携带当轮 <reference_data>
            ArgumentCaptor<String> sysCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<List<AiProviderAdapter.ChatMessage>> histCaptor = ArgumentCaptor.forClass(List.class);
            ArgumentCaptor<String> userMsgCaptor = ArgumentCaptor.forClass(String.class);
            verify(reactAgent).runWithHistory(
                    any(), sysCaptor.capture(), histCaptor.capture(), userMsgCaptor.capture(),
                    anyList(), anyMap(), anyInt(), anyMap(), any());

            assertThat(sysCaptor.getValue())
                    .doesNotContain("<reference_data source=")
                    .doesNotContain("</reference_data>")
                    .doesNotContain("hilt-viewmodel.md");
            assertThat(histCaptor.getValue()).hasSize(2);
            assertThat(histCaptor.getValue().get(0).content())
                    .isEqualTo("写一个 ViewModel 示例")
                    .doesNotContain("<reference_data");
            assertThat(userMsgCaptor.getValue())
                    .startsWith("把它改成 Hilt 注入")
                    .contains("<reference_data source=\"knowledge_base\">")
                    .endsWith("<turn_context>上方 reference_data 为本轮预检索结果，若依据已充分请直接作答；仅在缺少关键细节时再调用 search_kb 或 search_knowledge_links 补查。</turn_context>");
            assertThat(userMsgCaptor.getValue().indexOf("</reference_data>"))
                    .isLessThan(userMsgCaptor.getValue().indexOf("<turn_context>"));

            // 4. 验证落库 demo_messages.content 严格只存用户原始提问，绝不混入 <reference_data> 或 <turn_context>！
            ArgumentCaptor<DemoMessage> savedMsgCaptor = ArgumentCaptor.forClass(DemoMessage.class);
            verify(messageMapper, times(2)).insert(savedMsgCaptor.capture());
            DemoMessage persistedUserMsg = savedMsgCaptor.getAllValues().get(0);
            DemoMessage persistedAssistantMsg = savedMsgCaptor.getAllValues().get(1);

            assertThat(persistedUserMsg.getRole()).isEqualTo("user");
            assertThat(persistedUserMsg.getContent())
                    .isEqualTo("把它改成 Hilt 注入")
                    .doesNotContain("<reference_data")
                    .doesNotContain("<turn_context");
            assertThat(persistedUserMsg.getRewrittenQuery())
                    .isEqualTo("将 Android UserViewModel 改成 Hilt @HiltViewModel 依赖注入");

            assertThat(persistedAssistantMsg.getRole()).isEqualTo("assistant");
            assertThat(persistedAssistantMsg.getContent()).contains("@HiltViewModel");

            // 5. 验证关联 Demo 写入了 sessionId 与 messageId
            ArgumentCaptor<Demo> demoCaptor = ArgumentCaptor.forClass(Demo.class);
            verify(demoMapper).insert(demoCaptor.capture());
            assertThat(demoCaptor.getValue().getSessionId()).isEqualTo(sessionId);
            assertThat(demoCaptor.getValue().getMessageId()).isEqualTo(persistedAssistantMsg.getId());
        }

        @Test
        @DisplayName("regenerate 取消与成功全流程：中途取消时绝不删除或修改原助手回答；正常完成时原地原子替换回答并保持原消息时序")
        void regeneratePreservesOldAnswerOnCancelAndAtomicallyReplacesOnComplete() throws Exception {
            DemoSession owned = buildOwnedSession();
            owned.setRetrievalSource("none");
            owned.setMessageCount(2);
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);

            UUID u1Id = UUID.randomUUID();
            DemoMessage u1 = new DemoMessage();
            u1.setId(u1Id);
            u1.setSessionId(sessionId);
            u1.setRole("user");
            u1.setContent("用 Kotlin 写一个单例模式");
            u1.setCreatedAt(Instant.parse("2026-12-26T10:00:00Z"));

            UUID a1Id = UUID.randomUUID();
            Instant originalCreatedAt = Instant.parse("2026-12-26T10:00:05Z");
            DemoMessage a1 = new DemoMessage();
            a1.setId(a1Id);
            a1.setSessionId(sessionId);
            a1.setRole("assistant");
            a1.setContent("object Singleton { /* 原始成功回答 */ }");
            a1.setCreatedAt(originalCreatedAt);

            when(messageMapper.selectList(any())).thenReturn(List.of(u1, a1));
            when(queryRewriterService.rewriteIfNeeded(any(), anyString(), anyList(), anyString(), any()))
                    .thenReturn(Mono.just(QueryRewriterService.RewriteResult.unchanged("用 Kotlin 写一个单例模式")));

            // 阶段 1：流式吐出一半时客户端取消（停止生成） -> 原回答 a1 绝不能被删除或覆盖！
            CountDownLatch partialEmitted = new CountDownLatch(1);
            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenReturn(Flux.create(sink -> sink.next(AiChunk.text("半截重生成内容..."))));

            Disposable cancelSub = sessionService.regenerateMessage(ownerId, sessionId, a1Id)
                    .subscribe(evt -> {
                        if ("text".equals(evt.event())) {
                            partialEmitted.countDown();
                        }
                    });
            assertThat(partialEmitted.await(2, TimeUnit.SECONDS)).isTrue();
            cancelSub.dispose();

            verify(messageMapper, never()).deleteById(any(UUID.class));
            verify(messageMapper, never()).delete(any());
            verify(messageMapper, never()).updateById(any(DemoMessage.class));
            assertThat(a1.getContent()).isEqualTo("object Singleton { /* 原始成功回答 */ }");
            assertThat(sessionService.isSessionLocked(sessionId)).isFalse();

            // 阶段 2：重新发起 regenerate 并完整正常结束 -> 原地 updateById 原子更新新内容，保持 a1Id 与 originalCreatedAt 不变
            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenReturn(Flux.just(
                            AiChunk.text("object AppSingleton {\n    fun ping() = \"pong\"\n}"),
                            AiChunk.done()));

            List<ServerSentEvent<String>> completeEvents = sessionService
                    .regenerateMessage(ownerId, sessionId, a1Id)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(completeEvents).extracting(ServerSentEvent::event)
                    .containsExactly("text", "metadata", "done");

            ArgumentCaptor<DemoMessage> updatedMsgCaptor = ArgumentCaptor.forClass(DemoMessage.class);
            verify(messageMapper, times(1)).updateById(updatedMsgCaptor.capture());
            DemoMessage replaced = updatedMsgCaptor.getValue();
            assertThat(replaced.getId()).isEqualTo(a1Id);
            assertThat(replaced.getCreatedAt()).isEqualTo(originalCreatedAt);
            assertThat(replaced.getContent()).contains("AppSingleton");

            ArgumentCaptor<Demo> newDemoCaptor = ArgumentCaptor.forClass(Demo.class);
            verify(demoMapper, times(1)).insert(newDemoCaptor.capture());
            assertThat(newDemoCaptor.getValue().getMessageId()).isEqualTo(a1Id);
            assertThat(newDemoCaptor.getValue().getSessionId()).isEqualTo(sessionId);
        }
    }

    @Nested
    @DisplayName("DemoService 结构化 JSON tool_call / tool_result 与并发乱序 toolCallId 精确匹配")
    class DemoServiceToolCallIdMatchingTests {

        @Test
        @DisplayName("单轮并发 2 个工具乱序返回时，DemoService 按 toolCallId 精确配对 trajectory 并输出结构化 JSON SSE")
        void matchesOutOfOrderToolResultsByToolCallIdAndEmitsJsonSse() throws Exception {
            when(intentRouterService.route(any())).thenReturn(Mono.just(RoutePlan.builder()
                    .target(IntentTarget.AGENT_DEMO_TOOL)
                    .tier(RoutePlan.RouteTier.L0_RULE)
                    .confidence(1.0)
                    .rewrittenQuery("并发工具测试")
                    .build()));

            // call_slow 先发起但后返回，call_fast 后发起但先返回（且带 isError=true）
            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any()))
                    .thenReturn(Flux.just(
                            AiChunk.toolCall("call_slow", "search_kb", "{\"query\":\"alpha\"}", null),
                            AiChunk.toolCall("call_fast", "search_knowledge_links", "{\"query\":\"beta\"}", null),
                            AiChunk.toolResult("call_fast", "search_knowledge_links", "链接检索超时", true),
                            AiChunk.toolResult("call_slow", "search_kb", "命中 alpha 核心规范", false),
                            AiChunk.text("最终生成代码"),
                            AiChunk.done()));

            EvalBadcaseService badcaseService = mock(EvalBadcaseService.class);
            demoService.setEvalBadcaseService(badcaseService);

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("并发工具测试");
            req.setRetrievalSource("auto");

            List<ServerSentEvent<String>> events = demoService.generateDemo(ownerId, req)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            List<ServerSentEvent<String>> toolCalls = events.stream()
                    .filter(e -> "tool_call".equals(e.event())).toList();
            List<ServerSentEvent<String>> toolResults = events.stream()
                    .filter(e -> "tool_result".equals(e.event())).toList();

            assertThat(toolCalls).hasSize(2);
            assertThat(toolResults).hasSize(2);

            JsonNode tc0 = objectMapper.readTree(toolCalls.get(0).data());
            assertThat(tc0.get("toolCallId").asText()).isEqualTo("call_slow");
            assertThat(tc0.get("name").asText()).isEqualTo("search_kb");

            JsonNode tr0 = objectMapper.readTree(toolResults.get(0).data());
            assertThat(tr0.get("toolCallId").asText()).isEqualTo("call_fast");
            assertThat(tr0.get("isError").asBoolean()).isTrue();

            ArgumentCaptor<EvalBadcaseService.WeakSignalCommand> weakCaptor =
                    ArgumentCaptor.forClass(EvalBadcaseService.WeakSignalCommand.class);
            verify(badcaseService).captureWeakSignalAsync(weakCaptor.capture());

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> traj = (List<Map<String, Object>>) (List<?>) weakCaptor.getValue().getToolTrajectory();
            assertThat(traj).hasSize(2);
            // 第 1 个 step (call_slow) 必须精确绑定 "命中 alpha 核心规范"，绝不串台到先返回的 call_fast 结果！
            assertThat(traj.get(0))
                    .containsEntry("toolCallId", "call_slow")
                    .containsEntry("toolName", "search_kb")
                    .containsEntry("resultPreview", "命中 alpha 核心规范")
                    .doesNotContainKey("isError");
            // 第 2 个 step (call_fast) 精确绑定 "链接检索超时" 且标记 isError=true
            assertThat(traj.get(1))
                    .containsEntry("toolCallId", "call_fast")
                    .containsEntry("toolName", "search_knowledge_links")
                    .containsEntry("resultPreview", "链接检索超时")
                    .containsEntry("isError", true);
        }

        @Test
        @DisplayName("新建会话默认不强行限定语言，且 getSessionDetail 返回实时 JTokkit 上下文占用快照")
        void sessionDefaultsToAutoLanguageAndReportsContextUsage() {
            when(sessionMapper.insert(any(DemoSession.class))).thenReturn(1);
            DemoSession created = sessionService.createSession(ownerId, new CreateDemoSessionRequest()).block();
            assertThat(created).isNotNull();
            assertThat(created.getLanguage()).isNull();

            DemoMessage u1 = new DemoMessage();
            u1.setId(UUID.randomUUID());
            u1.setSessionId(sessionId);
            u1.setRole("user");
            u1.setContent("帮我对比 Kotlin StateFlow 和 Java CompletableFuture 的取消传播差异");
            DemoMessage a1 = new DemoMessage();
            a1.setId(UUID.randomUUID());
            a1.setSessionId(sessionId);
            a1.setRole("assistant");
            a1.setContent("Kotlin 协程遵循结构化并发取消传播，而 CompletableFuture 需要显式传递取消信号。");

            DemoSession owned = new DemoSession();
            owned.setId(sessionId);
            owned.setUserId(ownerId);
            owned.setTitle("并发对比");
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);
            when(messageMapper.selectList(any())).thenReturn(List.of(u1, a1));

            DemoSessionDetailResponse detail = sessionService.getSessionDetail(ownerId, sessionId).block();
            assertThat(detail).isNotNull();
            assertThat(detail.getContextUsage()).isNotNull();
            assertThat(detail.getContextUsage().usedTokens()).isGreaterThan(0);
            assertThat(detail.getContextUsage().inputBudget()).isGreaterThan(detail.getContextUsage().usedTokens());
            assertThat(detail.getContextUsage().contextWindow()).isEqualTo(128_000);
            assertThat(detail.getContextUsage().warningThreshold()).isEqualTo(0.70);
            assertThat(detail.getContextUsage().modelName()).isEqualTo("gpt-4o-mini");
        }

        @Test
        @DisplayName("getSessionDetail 准确汇总会话累计/热轮次 KV 缓存命中率与检索层缓存命中率，并在重生成时去重")
        void sessionCacheEfficiencyComputesCumulativeWarmAndRetrievalHitRates() {
            DemoMessage a1 = new DemoMessage();
            a1.setId(UUID.randomUUID());
            a1.setSessionId(sessionId);
            a1.setRole("assistant");
            a1.setContent("第 1 轮回答（首轮冷写）");
            a1.setMetadata(Map.of(
                    "promptTokens", 1000,
                    "completionTokens", 200,
                    "cachedTokens", 0,
                    "usageEstimated", false,
                    "embeddingCacheHit", false,
                    "semanticCacheHit", false
            ));

            DemoMessage a2 = new DemoMessage();
            a2.setId(UUID.randomUUID());
            a2.setSessionId(sessionId);
            a2.setRole("assistant");
            a2.setContent("第 2 轮回答（热缓存命中）");
            a2.setMetadata(Map.of(
                    "promptTokens", 2000,
                    "completionTokens", 250,
                    "cachedTokens", 1500,
                    "usageEstimated", false,
                    "embeddingCacheHit", true,
                    "semanticCacheHit", true
            ));

            DemoMessage a3Estimated = new DemoMessage();
            a3Estimated.setId(UUID.randomUUID());
            a3Estimated.setSessionId(sessionId);
            a3Estimated.setRole("assistant");
            a3Estimated.setContent("估算轮不污染 KV 缓存命中率");
            a3Estimated.setMetadata(Map.of(
                    "promptTokens", 3000,
                    "completionTokens", 300,
                    "cachedTokens", 0,
                    "usageEstimated", true,
                    "embeddingCacheHit", true,
                    "semanticCacheHit", false
            ));

            DemoSession owned = new DemoSession();
            owned.setId(sessionId);
            owned.setUserId(ownerId);
            owned.setTitle("缓存效率测试");
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);
            when(messageMapper.selectList(any())).thenReturn(List.of(a1, a2, a3Estimated));

            DemoSessionDetailResponse detail = sessionService.getSessionDetail(ownerId, sessionId).block();
            assertThat(detail).isNotNull();
            DemoSessionDetailResponse.CacheEfficiencySummary eff = detail.getCacheEfficiency();
            assertThat(eff).isNotNull();
            // 累计真实轮：a1(0/1000) + a2(1500/2000) = 1500 / 3000 = 50%
            assertThat(eff.measuredTurns()).isEqualTo(2);
            assertThat(eff.totalPromptTokens()).isEqualTo(3000L);
            assertThat(eff.totalCachedTokens()).isEqualTo(1500L);
            assertThat(eff.kvCacheHitRate()).isEqualTo(0.5);
            // 热轮次（剔除首轮冷写）：仅 a2 = 1500 / 2000 = 75%
            assertThat(eff.warmTurns()).isEqualTo(1);
            assertThat(eff.warmPromptTokens()).isEqualTo(2000L);
            assertThat(eff.warmCachedTokens()).isEqualTo(1500L);
            assertThat(eff.warmKvCacheHitRate()).isEqualTo(0.75);
            // 检索层缓存：Embedding 2/3, semantic_cache 1/3
            assertThat(eff.embeddingCalls()).isEqualTo(3);
            assertThat(eff.embeddingCacheHits()).isEqualTo(2);
            assertThat(eff.embeddingCacheHitRate()).isEqualTo(0.6667);
            assertThat(eff.semanticRetrievalCalls()).isEqualTo(3);
            assertThat(eff.semanticCacheHits()).isEqualTo(1);
            assertThat(eff.semanticCacheHitRate()).isEqualTo(0.3333);

            // 重生成替换 a2 时必须剔除旧 a2 再计入新当轮，绝不双倍累加
            DemoSessionDetailResponse.CacheEfficiencySummary regenEff =
                    DemoSessionService.computeSessionCacheEfficiency(
                            List.of(a1, a2),
                            a2,
                            Map.of("promptTokens", 2000, "cachedTokens", 1800, "usageEstimated", false));
            assertThat(regenEff).isNotNull();
            assertThat(regenEff.measuredTurns()).isEqualTo(2);
            assertThat(regenEff.totalCachedTokens()).isEqualTo(1800L);
            assertThat(regenEff.warmKvCacheHitRate()).isEqualTo(0.9);
        }

        @Test
        @DisplayName("多轮会话跨路由分支(DIRECT_LLM/AGENT_DEMO_TOOL)与跨检索模式(auto/rag/wiki/none)时，systemPrompt 与 tools 声明保持逐字节恒定且禁用 Handler 零外呼")
        @SuppressWarnings("unchecked")
        void multiTurnPrefixAndToolDefinitionsStayByteIdenticalAcrossRoutesAndModes() {
            UUID kbId = UUID.randomUUID();
            KnowledgeBase ownedKb = new KnowledgeBase();
            ownedKb.setId(kbId);
            ownedKb.setUserId(ownerId);
            when(knowledgeBaseMapper.selectById(kbId)).thenReturn(ownedKb);
            when(kbService.hasEmbeddingConfig(ownerId)).thenReturn(true);
            when(kbService.searchKbVectorWithStats(eq(ownerId), eq(kbId), anyString(), anyInt()))
                    .thenReturn(Mono.just(new KbService.HybridSearchOutcome(List.of(), 0, 0, 0, false)));
            when(wikiRetrievalService.retrieveSources(eq(ownerId), anyString(), anyInt()))
                    .thenReturn(Mono.just(WikiRetrievalService.WikiRetrievalOutcome.empty()));
            when(queryRewriterService.rewriteIfNeeded(any(), anyString(), anyList(), anyString(), any()))
                    .thenAnswer(inv -> Mono.just(QueryRewriterService.RewriteResult.unchanged(inv.getArgument(1))));
            when(messageMapper.selectList(any())).thenReturn(List.of());

            List<String> capturedSystemPrompts = new ArrayList<>();
            List<String> capturedUserMessages = new ArrayList<>();
            List<List<String>> capturedToolNames = new ArrayList<>();
            List<Map<String, ToolHandler>> capturedHandlers = new ArrayList<>();

            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenAnswer(inv -> {
                        capturedSystemPrompts.add(inv.getArgument(1));
                        capturedUserMessages.add(inv.getArgument(3));
                        List<AiFunction> passedTools = inv.getArgument(4);
                        capturedToolNames.add(passedTools.stream().map(AiFunction::name).toList());
                        capturedHandlers.add(inv.getArgument(5));
                        return Flux.just(AiChunk.text("ok"), AiChunk.done());
                    });

            DemoSession owned = buildOwnedSession();
            owned.setRetrievalSource("auto");
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);

            // 1. auto -> DIRECT_LLM
            when(intentRouterService.route(any(IntentRouterService.RouteRequest.class)))
                    .thenReturn(Mono.just(RoutePlan.builder()
                            .target(IntentTarget.DIRECT_LLM)
                            .tier(RoutePlan.RouteTier.L0_RULE)
                            .confidence(1.0)
                            .rewrittenQuery("你是什么模型")
                            .build()));
            SendSessionMessageRequest r1 = new SendSessionMessageRequest();
            r1.setPrompt("你是什么模型");
            r1.setRetrievalSource("auto");
            sessionService.sendMessage(ownerId, sessionId, r1).collectList().block(Duration.ofSeconds(3));

            // 2. auto -> AGENT_DEMO_TOOL
            when(intentRouterService.route(any(IntentRouterService.RouteRequest.class)))
                    .thenReturn(Mono.just(RoutePlan.builder()
                            .target(IntentTarget.AGENT_DEMO_TOOL)
                            .tier(RoutePlan.RouteTier.L1_SEMANTIC)
                            .confidence(0.91)
                            .rewrittenQuery("写个防抖 Hook")
                            .build()));
            SendSessionMessageRequest r2 = new SendSessionMessageRequest();
            r2.setPrompt("写个防抖 Hook");
            r2.setRetrievalSource("auto");
            sessionService.sendMessage(ownerId, sessionId, r2).collectList().block(Duration.ofSeconds(3));

            // 3. 显式 rag（绑定 kbId）
            SendSessionMessageRequest r3 = new SendSessionMessageRequest();
            r3.setPrompt("查知识库规范");
            r3.setRetrievalSource("rag");
            r3.setKbId(kbId);
            sessionService.sendMessage(ownerId, sessionId, r3).collectList().block(Duration.ofSeconds(3));

            // 4. 显式 wiki
            SendSessionMessageRequest r4 = new SendSessionMessageRequest();
            r4.setPrompt("查架构演进图谱");
            r4.setRetrievalSource("wiki");
            sessionService.sendMessage(ownerId, sessionId, r4).collectList().block(Duration.ofSeconds(3));

            // 5. 显式 none
            SendSessionMessageRequest r5 = new SendSessionMessageRequest();
            r5.setPrompt("总结以上内容");
            r5.setRetrievalSource("none");
            sessionService.sendMessage(ownerId, sessionId, r5).collectList().block(Duration.ofSeconds(3));

            assertThat(capturedSystemPrompts).hasSize(5);
            // 核心断言：5 轮不同路由/检索模式的 systemPrompt 逐字节完全一致，保障上游 Prefix KV Cache 连续命中
            assertThat(Set.copyOf(capturedSystemPrompts)).hasSize(1);
            // 核心断言：5 轮发给上游模型的 tools 声明名称与顺序完全一致
            for (List<String> names : capturedToolNames) {
                assertThat(names).containsExactly("search_knowledge_links", "search_kb");
            }

            // 核心断言：仅在发往模型的 user 消息末尾附带按轮次定制的 <turn_context> 工具取舍引导，不污染 systemPrompt 与入库正文
            assertThat(capturedSystemPrompts.get(0)).contains("<turn_context>");
            assertThat(capturedUserMessages.get(0))
                    .startsWith("你是什么模型")
                    .endsWith("<turn_context>当前为直接问答模式，请直接作答，不要调用任何外部工具。</turn_context>");
            assertThat(capturedUserMessages.get(1))
                    .startsWith("写个防抖 Hook")
                    .endsWith("<turn_context>当前轮次未启用私有知识库检索，请勿调用 search_kb；仅在需核对外部官方 API 时按需调用 search_knowledge_links，若通用知识已足够请直接作答。</turn_context>");
            assertThat(capturedUserMessages.get(2))
                    .startsWith("查知识库规范")
                    .endsWith("<turn_context>已绑定私有知识库，可按需调用 search_kb 或 search_knowledge_links 检索；若通用知识已足够请直接作答。</turn_context>");
            assertThat(capturedUserMessages.get(3))
                    .startsWith("查架构演进图谱")
                    .endsWith("<turn_context>当前轮次未启用私有知识库检索，请勿调用 search_kb；仅在需核对外部官方 API 时按需调用 search_knowledge_links，若通用知识已足够请直接作答。</turn_context>");
            assertThat(capturedUserMessages.get(4))
                    .startsWith("总结以上内容")
                    .endsWith("<turn_context>当前为直接问答模式，请直接作答，不要调用任何外部工具。</turn_context>");

            // 校验入库的所有 user 消息内容均不含 <turn_context>
            ArgumentCaptor<DemoMessage> persistedMsgs = ArgumentCaptor.forClass(DemoMessage.class);
            verify(messageMapper, times(10)).insert(persistedMsgs.capture());
            List<DemoMessage> persistedUserMsgs = persistedMsgs.getAllValues().stream()
                    .filter(m -> "user".equals(m.getRole()))
                    .toList();
            assertThat(persistedUserMsgs).hasSize(5);
            for (DemoMessage m : persistedUserMsgs) {
                assertThat(m.getContent()).doesNotContain("<turn_context");
            }

            // 验证运行时 Handler 门控（Action Masking 等效替代）：DIRECT_LLM(0) 与 none(4) 的禁用 Handler 零外呼
            String directLinksOut = capturedHandlers.get(0).get("search_knowledge_links")
                    .execute("{\"query\":\"flux\"}").block(Duration.ofSeconds(1));
            String directKbOut = capturedHandlers.get(0).get("search_kb")
                    .execute("{\"query\":\"norm\"}").block(Duration.ofSeconds(1));
            String noneKbOut = capturedHandlers.get(4).get("search_kb")
                    .execute("{\"query\":\"norm\"}").block(Duration.ofSeconds(1));
            assertThat(directLinksOut).contains("直接问答模式");
            assertThat(directKbOut).contains("未绑定私有知识库");
            assertThat(noneKbOut).contains("未绑定私有知识库");
            verify(kbService, never()).searchKbVector(any(), any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("buildTurnContextHint 覆盖全部 6 种轮次策略，且 DemoMessageService 与 ContextOrchestrator 剥离防御彻底清除 <turn_context>")
        void buildTurnContextHintCoversAllStrategiesAndStrippingRemovesTurnContext() {
            assertThat(DemoSessionService.buildTurnContextHint(false, false, false, false))
                    .contains("直接问答模式").contains("不要调用任何外部工具");
            assertThat(DemoSessionService.buildTurnContextHint(true, false, true, false))
                    .contains("全部文档全文").contains("无需调用 search_kb");
            assertThat(DemoSessionService.buildTurnContextHint(true, false, false, true))
                    .contains("上方 reference_data").contains("请勿调用 search_kb");
            assertThat(DemoSessionService.buildTurnContextHint(true, false, false, false))
                    .contains("未启用私有知识库检索").contains("请勿调用 search_kb");
            assertThat(DemoSessionService.buildTurnContextHint(true, true, false, true))
                    .contains("上方 reference_data").contains("search_kb 或 search_knowledge_links 补查");
            assertThat(DemoSessionService.buildTurnContextHint(true, true, false, false))
                    .contains("已绑定私有知识库").contains("若通用知识已足够请直接作答");

            String dirty = "帮我解释 Flux\n\n<reference_data source=\"wiki\">doc</reference_data>\n\n"
                    + "<turn_context>当前为直接问答模式，请直接作答，不要调用任何外部工具。</turn_context>";
            assertThat(DemoMessageService.stripReferenceData(dirty)).isEqualTo("帮我解释 Flux");
            assertThat(contextOrchestrator.stripHistoricalReferenceData(dirty)).isEqualTo("帮我解释 Flux");
        }

        @Test
        @DisplayName("SSE 心跳包装器在数据流停顿时按期下发 : ping 注释帧，数据流完成后立即终止无泄漏")
        void sseHeartbeatEmitsPingDuringPauseAndTerminatesImmediatelyOnComplete() {
            Flux<ServerSentEvent<String>> slowData = Flux.concat(
                    Mono.just(ServerSentEvent.<String>builder().event("text").data("A").build()),
                    Mono.just(ServerSentEvent.<String>builder().event("text").data("B").build())
                            .delayElement(Duration.ofMillis(260)));

            List<ServerSentEvent<String>> withPings = DemoService
                    .withSseHeartbeat(slowData, Duration.ofMillis(80))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(withPings).isNotNull();
            assertThat(withPings.stream().filter(e -> "text".equals(e.event())).map(ServerSentEvent::data).toList())
                    .containsExactly("A", "B");
            assertThat(withPings.stream().filter(e -> "ping".equals(e.comment())).count())
                    .as("停顿超过 80ms 心跳周期应至少产生 2 次 : ping 注释心跳")
                    .isGreaterThanOrEqualTo(2);

            // 快速完成的数据流不得额外拖延或产生多余心跳
            Flux<ServerSentEvent<String>> fastData = Flux.just(
                    ServerSentEvent.<String>builder().event("text").data("fast").build());
            List<ServerSentEvent<String>> fastResult = DemoService
                    .withSseHeartbeat(fastData, Duration.ofSeconds(5))
                    .collectList()
                    .block(Duration.ofSeconds(1));
            assertThat(fastResult).hasSize(1);
            assertThat(fastResult.get(0).data()).isEqualTo("fast");
        }

        @Test
        @DisplayName("真实 ReActAgent 第 2 轮输出中途空闲超时后，DemoSessionService 立即下发 error+done、标记 AI_ERROR 并释放会话锁")
        void realReActAgentRound2MidStreamIdleTimeoutEmitsErrorAndReleasesSessionLock() {
            DemoSession owned = buildOwnedSession();
            owned.setRetrievalSource("auto");
            when(sessionMapper.selectById(sessionId)).thenReturn(owned);
            when(messageMapper.selectList(any())).thenReturn(List.of());
            when(queryRewriterService.rewriteIfNeeded(any(), anyString(), anyList(), anyString(), any()))
                    .thenReturn(Mono.just(QueryRewriterService.RewriteResult.unchanged("什么是flux")));
            when(intentRouterService.route(any())).thenReturn(Mono.just(RoutePlan.builder()
                    .target(IntentTarget.AGENT_DEMO_TOOL)
                    .tier(RoutePlan.RouteTier.L3_LLM)
                    .confidence(0.9)
                    .rewrittenQuery("什么是flux")
                    .build()));

            AiProviderAdapter mockAdapter = mock(AiProviderAdapter.class);
            AiProviderFactory mockFactory = mock(AiProviderFactory.class);
            when(mockFactory.getAdapter("openai")).thenReturn(mockAdapter);

            java.util.concurrent.atomic.AtomicInteger callSeq = new java.util.concurrent.atomic.AtomicInteger(0);
            when(mockAdapter.streamWithTools(anyString(), anyList(), anyList(), any()))
                    .thenAnswer(inv -> {
                        int round = callSeq.incrementAndGet();
                        if (round == 1) {
                            return Flux.just(
                                    AiChunk.toolCall("call_1", "search_knowledge_links", "{\"query\":\"flux\"}", null),
                                    AiChunk.done());
                        }
                        // 第 2 轮模拟输出一批 thought + text 后中途空闲超时（复现 20:07 deepseek-v4-flash 故障）
                        return Flux.concat(
                                Flux.range(0, 60).map(i -> AiChunk.thought("思考-" + i)),
                                Flux.range(0, 40).map(i -> AiChunk.text("正文-" + i)),
                                Flux.error(new IllegalStateException("AI 上游流式响应空闲超时（45秒内未收到新数据）")));
                    });

            KnowledgeService mockKnowledge = mock(KnowledgeService.class);
            when(mockKnowledge.searchLinks("flux")).thenReturn(Mono.just(List.of()));
            DemoToolProvider realToolProvider = new DemoToolProvider(mockKnowledge, kbService);
            ReActAgent realAgent = new ReActAgent(mockFactory, contextOrchestrator);

            DemoSessionService realSessionService = new DemoSessionService(
                    sessionMapper,
                    messageService,
                    queryRewriterService,
                    demoService,
                    realAgent,
                    contextOrchestrator,
                    aiConfigService,
                    mock(FrameworkMapper.class),
                    knowledgeBaseMapper,
                    realToolProvider,
                    kbService,
                    mock(WikiRetrievalService.class),
                    skillService,
                    intentRouterService,
                    unifiedRetrievalService,
                    ragMetricMapper,
                    llmUsageService,
                    tokenCounterService,
                    objectMapper);

            SendSessionMessageRequest req = new SendSessionMessageRequest();
            req.setPrompt("什么是flux");
            req.setRetrievalSource("auto");

            RequestTiming timing = new RequestTiming("req-flux-timeout", "POST", "/api/demo-sessions/messages", "test", "1.0");
            List<ServerSentEvent<String>> events = realSessionService
                    .sendMessage(ownerId, sessionId, req)
                    .contextWrite(ctx -> ctx.put(RequestTiming.CONTEXT_KEY, timing))
                    .collectList()
                    .block(Duration.ofSeconds(5));

            assertThat(events).isNotNull();
            assertThat(events.stream().filter(e -> "text".equals(e.event())).count()).isEqualTo(40);
            List<ServerSentEvent<String>> errorEvents = events.stream()
                    .filter(e -> "error".equals(e.event())).toList();
            assertThat(errorEvents).hasSize(1);
            assertThat(errorEvents.get(0).data()).contains("流式响应空闲超时");
            assertThat(events.stream().filter(e -> "done".equals(e.event())).count()).isGreaterThanOrEqualTo(1);
            assertThat(timing.snapshot("SUCCESS", 200, null, ownerId).errorCode()).isEqualTo("AI_ERROR");
            assertThat(realSessionService.isSessionLocked(sessionId)).isFalse();
        }
    }

    @Nested
    @DisplayName("会话独立 AI 模型绑定与全局默认隔离")
    class PerSessionAiModelTests {

        @Test
        @DisplayName("AiConfigService.validateOwnedConfigAndModelSync 与 getDecryptedConfigForSession 校验归属、覆写模型且配置删除时回退全局默认")
        void aiConfigServiceResolvesSessionModelAndFallsBackWhenDeleted() {
            UserAiConfigMapper cfgMapper = mock(UserAiConfigMapper.class);
            EncryptionService enc = new EncryptionService("test-master-key-for-session-model-32b!!", "");
            AiConfigService realAiConfigService = new AiConfigService(cfgMapper, new AiProviderFactory(List.of()), enc);

            UUID sessionCfgId = UUID.randomUUID();
            UserAiConfig sessionCfg = new UserAiConfig();
            sessionCfg.setId(sessionCfgId);
            sessionCfg.setUserId(ownerId);
            sessionCfg.setProvider("openai");
            sessionCfg.setName("Gemini 聚合");
            sessionCfg.setApiKey(enc.encrypt("sk-session-secret"));
            sessionCfg.setModel("gemini-4-neon-thinking");
            sessionCfg.setModels(List.of("gemini-4-neon-thinking", "gemini-4-carbon"));
            sessionCfg.setIsActive(false);

            UUID defaultCfgId = UUID.randomUUID();
            UserAiConfig defaultCfg = new UserAiConfig();
            defaultCfg.setId(defaultCfgId);
            defaultCfg.setUserId(ownerId);
            defaultCfg.setProvider("deepseek");
            defaultCfg.setName("DeepSeek 默认");
            defaultCfg.setApiKey(enc.encrypt("sk-default-secret"));
            defaultCfg.setModel("deepseek-chat");
            defaultCfg.setModels(List.of("deepseek-chat"));
            defaultCfg.setIsActive(true);

            UUID otherUserCfgId = UUID.randomUUID();
            UserAiConfig otherCfg = new UserAiConfig();
            otherCfg.setId(otherUserCfgId);
            otherCfg.setUserId(UUID.randomUUID());
            otherCfg.setProvider("openai");
            otherCfg.setApiKey(enc.encrypt("sk-other-secret"));
            otherCfg.setModel("gpt-4o");

            when(cfgMapper.selectById(sessionCfgId)).thenReturn(sessionCfg);
            when(cfgMapper.selectById(otherUserCfgId)).thenReturn(otherCfg);
            when(cfgMapper.selectOne(any())).thenReturn(defaultCfg);

            // 1. 合法绑定列表内的非主模型
            assertThat(realAiConfigService.validateOwnedConfigAndModelSync(ownerId, sessionCfgId, "gemini-4-carbon"))
                    .isEqualTo("gemini-4-carbon");
            // 2. 跨用户配置越权 -> 403
            assertThatThrownBy(() -> realAiConfigService.validateOwnedConfigAndModelSync(ownerId, otherUserCfgId, "gpt-4o"))
                    .isInstanceOf(AccessDeniedException.class);
            // 3. 模型不在列表内 -> 400
            assertThatThrownBy(() -> realAiConfigService.validateOwnedConfigAndModelSync(ownerId, sessionCfgId, "unknown-model"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型 ID 不在该 AI 配置的模型列表中");

            // 4. 解析会话独立配置时覆写为 gemini-4-carbon，不污染实体本身与全局默认
            UserAiConfig resolved = realAiConfigService
                    .getDecryptedConfigForSession(ownerId, sessionCfgId, "gemini-4-carbon")
                    .block(Duration.ofSeconds(3));
            assertThat(resolved).isNotNull();
            assertThat(resolved.getId()).isEqualTo(sessionCfgId);
            assertThat(resolved.getModel()).isEqualTo("gemini-4-carbon");
            assertThat(resolved.getApiKey()).isEqualTo("sk-session-secret");
            assertThat(sessionCfg.getModel()).isEqualTo("gemini-4-neon-thinking");

            // 5. 若会话所绑配置已删除，自动回退至全局默认配置
            UUID deletedCfgId = UUID.randomUUID();
            when(cfgMapper.selectById(deletedCfgId)).thenReturn(null);
            UserAiConfig fallback = realAiConfigService
                    .getDecryptedConfigForSession(ownerId, deletedCfgId, "gemini-4-carbon")
                    .block(Duration.ofSeconds(3));
            assertThat(fallback).isNotNull();
            assertThat(fallback.getId()).isEqualTo(defaultCfgId);
            assertThat(fallback.getModel()).isEqualTo("deepseek-chat");
        }

        @Test
        @DisplayName("DemoSessionService.updateSession / getSessionDetail / sendMessage 使用会话独立模型，不影响全局默认配置")
        void demoSessionUsesBoundModelIndependently() {
            UUID sessionId = UUID.randomUUID();
            UUID customCfgId = UUID.randomUUID();

            DemoSession owned = new DemoSession();
            owned.setId(sessionId);
            owned.setUserId(ownerId);
            owned.setTitle("会话专属模型测试");
            owned.setStatus("active");
            owned.setRetrievalSource("none");
            owned.setTopK(5);
            owned.setMessageCount(0);

            UserAiConfig customDecrypted = new UserAiConfig();
            customDecrypted.setId(customCfgId);
            customDecrypted.setUserId(ownerId);
            customDecrypted.setProvider("openai");
            customDecrypted.setApiKey("sk-custom");
            customDecrypted.setModel("gemini-4-carbon");
            customDecrypted.setMaxTokens(4096);

            when(sessionMapper.selectById(sessionId)).thenReturn(owned);
            when(sessionMapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenReturn(1);
            when(messageMapper.selectList(any())).thenReturn(List.of());
            when(aiConfigService.validateOwnedConfigAndModelSync(ownerId, customCfgId, "gemini-4-carbon"))
                    .thenReturn("gemini-4-carbon");
            when(aiConfigService.getDecryptedConfigForSession(ownerId, customCfgId, "gemini-4-carbon"))
                    .thenReturn(Mono.just(customDecrypted));

            // 1. PATCH 绑定会话专属模型
            UpdateDemoSessionRequest patch = new UpdateDemoSessionRequest();
            patch.setAiConfigId(customCfgId);
            patch.setAiModel("gemini-4-carbon");
            DemoSession updated = sessionService.updateSession(ownerId, sessionId, patch).block(Duration.ofSeconds(3));
            assertThat(updated).isNotNull();
            assertThat(updated.getAiConfigId()).isEqualTo(customCfgId);
            assertThat(updated.getAiModel()).isEqualTo("gemini-4-carbon");

            // 2. getSessionDetail 按会话绑定模型估算上下文窗口
            DemoSessionDetailResponse detail = sessionService.getSessionDetail(ownerId, sessionId).block(Duration.ofSeconds(3));
            assertThat(detail).isNotNull();
            assertThat(detail.getContextUsage()).isNotNull();
            assertThat(detail.getContextUsage().modelName()).isEqualTo("gemini-4-carbon");

            // 3. sendMessage 实际使用会话独立配置发起推理
            when(queryRewriterService.rewriteIfNeeded(any(), anyString(), anyList(), anyString(), any()))
                    .thenReturn(Mono.just(QueryRewriterService.RewriteResult.unchanged("测试会话专属模型")));
            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenReturn(Flux.just(AiChunk.text("使用 gemini-4-carbon 回复"), AiChunk.done()));

            SendSessionMessageRequest sendReq = new SendSessionMessageRequest();
            sendReq.setPrompt("测试会话专属模型");
            sendReq.setRetrievalSource("none");

            List<ServerSentEvent<String>> events = sessionService.sendMessage(ownerId, sessionId, sendReq)
                    .collectList()
                    .block(Duration.ofSeconds(3));
            assertThat(events).isNotNull();
            assertThat(events).anySatisfy(evt -> {
                assertThat(evt.event()).isEqualTo("metadata");
                assertThat(evt.data()).contains("\"model\":\"gemini-4-carbon\"");
            });

            ArgumentCaptor<UserAiConfig> cfgCaptor = ArgumentCaptor.forClass(UserAiConfig.class);
            verify(reactAgent).runWithHistory(cfgCaptor.capture(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any());
            assertThat(cfgCaptor.getValue().getId()).isEqualTo(customCfgId);
            assertThat(cfgCaptor.getValue().getModel()).isEqualTo("gemini-4-carbon");
        }
    }

    @Nested
    @DisplayName("上下文占用统计：压缩后水位准确下降、刷新重载不回弹且未压缩保留峰值")
    class ContextUsageSummaryTests {

        private UserAiConfig buildSmallBudgetConfig() {
            UserAiConfig cfg = new UserAiConfig();
            cfg.setId(UUID.randomUUID());
            cfg.setUserId(ownerId);
            cfg.setProvider("openai");
            cfg.setApiKey("sk-test");
            cfg.setModel("gpt-4"); // window=8192, maxTokens=4096 -> inputBudget=4096, 70% 阈值=2867
            cfg.setMaxTokens(4096);
            return cfg;
        }

        private List<DemoMessage> buildLongSessionMessages(UUID sid) {
            List<DemoMessage> messages = new ArrayList<>();
            Instant baseTime = Instant.parse("2026-04-01T00:00:00Z");
            int seq = 1;
            // 前 3 轮包含较长内容，使整体未压缩历史超过 gpt-4 的 70% 阈值（2867 tokens）
            for (int turn = 1; turn <= 3; turn++) {
                DemoMessage userMsg = new DemoMessage();
                userMsg.setId(UUID.randomUUID());
                userMsg.setSessionId(sid);
                userMsg.setRole("user");
                userMsg.setCreatedAt(baseTime.plusSeconds(seq++));
                userMsg.setContent("第" + turn + "轮提问：分析全链路检索架构 "
                        + "distributed hybrid retrieval and reranker pipeline architecture details ".repeat(60));
                messages.add(userMsg);

                DemoMessage assistantMsg = new DemoMessage();
                assistantMsg.setId(UUID.randomUUID());
                assistantMsg.setSessionId(sid);
                assistantMsg.setRole("assistant");
                assistantMsg.setCreatedAt(baseTime.plusSeconds(seq++));
                assistantMsg.setContent("第" + turn + "轮详细解答：采用父子分块与 RRF 融合排序 "
                        + "structured technical explanation for section hydration and latency control ".repeat(60));
                messages.add(assistantMsg);
            }
            // 最近 4 轮保持精简，触发 Level 2 Compaction 后水位显著下降
            for (int turn = 4; turn <= 7; turn++) {
                DemoMessage userMsg = new DemoMessage();
                userMsg.setId(UUID.randomUUID());
                userMsg.setSessionId(sid);
                userMsg.setRole("user");
                userMsg.setCreatedAt(baseTime.plusSeconds(seq++));
                userMsg.setContent("第" + turn + "轮短问：核对模块" + turn);
                messages.add(userMsg);

                DemoMessage assistantMsg = new DemoMessage();
                assistantMsg.setId(UUID.randomUUID());
                assistantMsg.setSessionId(sid);
                assistantMsg.setRole("assistant");
                assistantMsg.setCreatedAt(baseTime.plusSeconds(seq++));
                assistantMsg.setContent("第" + turn + "轮短答：模块" + turn + "正常");
                messages.add(assistantMsg);
            }
            return messages;
        }

        @Test
        @DisplayName("触发 Level 2 压缩后，usedTokens 等于压缩后的 finalTokens 且 usageRatio 显著下降")
        void reflectsCompactedFinalTokensAndLowerUsageRatioAfterLevel2Compaction() {
            UserAiConfig cfg = buildSmallBudgetConfig();
            List<DemoMessage> longMessages = buildLongSessionMessages(sessionId);
            List<AiProviderAdapter.ChatMessage> rawHistory = messageService.toChatHistory(longMessages);

            int rawTokens = contextOrchestrator.countTotalInputTokens("", rawHistory, List.of(), cfg.getModel());
            int budget = contextOrchestrator.resolveInputBudget(cfg);
            assertThat((double) rawTokens / budget).isGreaterThanOrEqualTo(0.70);

            ContextOrchestrator.OrchestrationResult compactedResult =
                    contextOrchestrator.orchestrate("", rawHistory, List.of(), cfg);
            assertThat(compactedResult.compacted()).isTrue();
            assertThat(compactedResult.finalTokens()).isLessThan(rawTokens);

            // 1. 模拟本轮结束后基于 roundOrchestration 构造摘要（如 17,312 -> 4,373 场景）
            DemoSessionDetailResponse.ContextUsageSummary postTurn = sessionService.estimatePostTurnContextUsage(
                    longMessages, "继续优化", "已完成优化", cfg, compactedResult);
            assertThat(postTurn).isNotNull();
            assertThat(postTurn.compacted()).isTrue();
            assertThat(postTurn.compactedGroupCount()).isEqualTo(compactedResult.compactedGroupCount());
            assertThat(postTurn.usedTokens()).isEqualTo(compactedResult.finalTokens());
            assertThat(postTurn.usedTokens()).isLessThan(rawTokens);
            assertThat(postTurn.usageRatio()).isLessThan(0.50);
            assertThat(postTurn.inputBudget()).isEqualTo(compactedResult.inputBudget());

            // 2. 显式模拟线上 17,312 -> 4,373 (inputBudget=24,000) 压缩场景，占比应降至 ~18% 而非停留在 72%
            ContextOrchestrator.OrchestrationResult simulatedCompaction = new ContextOrchestrator.OrchestrationResult(
                    List.of(AiProviderAdapter.ChatMessage.user("summary")),
                    17_312,
                    4_373,
                    24_000,
                    false,
                    0,
                    true,
                    5);
            DemoSessionDetailResponse.ContextUsageSummary simulated = sessionService.buildContextUsageSummary(
                    rawHistory, cfg, simulatedCompaction);
            assertThat(simulated).isNotNull();
            assertThat(simulated.usedTokens()).isEqualTo(4_373);
            assertThat(simulated.inputBudget()).isEqualTo(24_000);
            assertThat(simulated.usageRatio()).isEqualTo(0.1822);
            assertThat(simulated.compacted()).isTrue();
            assertThat(simulated.compactedGroupCount()).isEqualTo(5);

            // 3. Level 1 折叠后同样直接使用折叠后的 finalTokens
            ContextOrchestrator.OrchestrationResult foldedOnly = new ContextOrchestrator.OrchestrationResult(
                    rawHistory,
                    3_500,
                    1_900,
                    4_096,
                    true,
                    2,
                    false,
                    0);
            DemoSessionDetailResponse.ContextUsageSummary foldedSummary = sessionService.buildContextUsageSummary(
                    rawHistory, cfg, foldedOnly);
            assertThat(foldedSummary).isNotNull();
            assertThat(foldedSummary.folded()).isTrue();
            assertThat(foldedSummary.foldedToolCount()).isEqualTo(2);
            assertThat(foldedSummary.compacted()).isFalse();
            assertThat(foldedSummary.usedTokens()).isEqualTo(1_900);
        }

        @Test
        @DisplayName("重载超 70% 长会话（roundOrchestration == null）通过无日志预览返回压缩后的低水位与 compacted=true")
        void reloadingLongSessionReturnsCompactedLowUsageViaPreviewOrchestration() {
            UserAiConfig cfg = buildSmallBudgetConfig();
            UUID sid = UUID.randomUUID();
            List<DemoMessage> longMessages = buildLongSessionMessages(sid);
            List<AiProviderAdapter.ChatMessage> rawHistory = messageService.toChatHistory(longMessages);

            int rawTokens = contextOrchestrator.countTotalInputTokens("", rawHistory, List.of(), cfg.getModel());
            ContextOrchestrator.OrchestrationResult expectedPreview =
                    contextOrchestrator.previewOrchestration("", rawHistory, List.of(), cfg);
            assertThat(expectedPreview.compacted()).isTrue();
            assertThat(expectedPreview.finalTokens()).isLessThan(rawTokens);

            // 1. 直接验证 estimateSessionContextUsage(..., null)
            DemoSessionDetailResponse.ContextUsageSummary summary =
                    sessionService.estimateSessionContextUsage(longMessages, cfg, null);
            assertThat(summary).isNotNull();
            assertThat(summary.compacted()).isTrue();
            assertThat(summary.compactedGroupCount()).isEqualTo(expectedPreview.compactedGroupCount());
            assertThat(summary.usedTokens()).isEqualTo(expectedPreview.finalTokens());
            assertThat(summary.usedTokens()).isLessThan(rawTokens);
            assertThat(summary.usageRatio()).isLessThan(0.70);

            // 2. 端到端验证 getSessionDetail 刷新/切回长会话不再回弹到未压缩高水位
            DemoSession session = new DemoSession();
            session.setId(sid);
            session.setUserId(ownerId);
            session.setTitle("超 70% 长会话重载测试");
            session.setStatus("active");
            session.setAiConfigId(cfg.getId());
            session.setAiModel(cfg.getModel());
            session.setMessageCount(longMessages.size());

            when(sessionMapper.selectById(sid)).thenReturn(session);
            when(messageMapper.selectList(any())).thenReturn(longMessages);
            when(aiConfigService.getConfigMetadataForSessionSync(ownerId, cfg.getId(), cfg.getModel()))
                    .thenReturn(new AiConfigService.ConfigMetadataLookup(cfg));

            DemoSessionDetailResponse detail = sessionService.getSessionDetail(ownerId, sid)
                    .block(Duration.ofSeconds(3));
            assertThat(detail).isNotNull();
            assertThat(detail.getContextUsage()).isNotNull();
            assertThat(detail.getContextUsage().compacted()).isTrue();
            assertThat(detail.getContextUsage().usedTokens()).isEqualTo(expectedPreview.finalTokens());
            assertThat(detail.getContextUsage().usageRatio()).isLessThan(0.70);
        }

        @Test
        @DisplayName("未触发压缩/折叠时仍保留未压缩历史与当轮开销的较高峰值水位")
        void preservesHigherPeakTokensWhenNotCompactedOrFolded() {
            UserAiConfig cfg = buildSmallBudgetConfig();
            List<AiProviderAdapter.ChatMessage> shortHistory = List.of(
                    AiProviderAdapter.ChatMessage.user("解释一下 Spring WebFlux 线程模型"),
                    AiProviderAdapter.ChatMessage.assistant("WebFlux 基于 Reactor Netty 事件循环，阻塞调用需切至 boundedElastic。")
            );
            int rawTokens = contextOrchestrator.countTotalInputTokens("", shortHistory, List.of(), cfg.getModel());
            assertThat(rawTokens).isGreaterThan(0).isLessThan(2000);

            // 1. 当轮含检索/工具开销高于纯历史 -> 保留更高的 finalTokens 峰值
            int higherRoundTokens = rawTokens + 650;
            ContextOrchestrator.OrchestrationResult higherRound = new ContextOrchestrator.OrchestrationResult(
                    shortHistory,
                    higherRoundTokens,
                    higherRoundTokens,
                    4_096,
                    false,
                    0,
                    false,
                    0);
            DemoSessionDetailResponse.ContextUsageSummary peakSummary = sessionService.buildContextUsageSummary(
                    shortHistory, cfg, higherRound);
            assertThat(peakSummary).isNotNull();
            assertThat(peakSummary.usedTokens()).isEqualTo(higherRoundTokens);
            assertThat(peakSummary.compacted()).isFalse();
            assertThat(peakSummary.folded()).isFalse();

            // 2. 本轮追加回复后纯历史高于请求前 finalTokens -> 保留更高的纯历史水位
            int lowerRoundTokens = Math.max(1, rawTokens - 20);
            ContextOrchestrator.OrchestrationResult lowerRound = new ContextOrchestrator.OrchestrationResult(
                    shortHistory,
                    lowerRoundTokens,
                    lowerRoundTokens,
                    4_096,
                    false,
                    0,
                    false,
                    0);
            DemoSessionDetailResponse.ContextUsageSummary historyPeakSummary = sessionService.buildContextUsageSummary(
                    shortHistory, cfg, lowerRound);
            assertThat(historyPeakSummary).isNotNull();
            assertThat(historyPeakSummary.usedTokens()).isEqualTo(rawTokens);
            assertThat(historyPeakSummary.compacted()).isFalse();
            assertThat(historyPeakSummary.folded()).isFalse();

            // 3. roundOrchestration == null 且未达 70% 水位 -> 精确等于纯历史 tokens 且未压缩
            DemoSessionDetailResponse.ContextUsageSummary reloadShortSummary = sessionService.buildContextUsageSummary(
                    shortHistory, cfg, null);
            assertThat(reloadShortSummary).isNotNull();
            assertThat(reloadShortSummary.usedTokens()).isEqualTo(rawTokens);
            assertThat(reloadShortSummary.compacted()).isFalse();
            assertThat(reloadShortSummary.folded()).isFalse();
        }
    }
}
