package com.devknowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.controller.KbController;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.SendSessionMessageRequest;
import com.devknowledge.mapper.*;
import com.devknowledge.model.*;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.ai.*;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.router.IntentRouterService;
import com.devknowledge.service.search.UnifiedRetrievalService;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("CagModeTest - 显式全库精读 CAG、父子拆表事务、pgvector 0.8+ 事务降级、semantic_cache 与 ReactiveCacheClient 会话锁")
class CagModeTest {

    private KnowledgeBaseMapper kbMapper;
    private KbDocumentMapper docMapper;
    private KbSectionMapper sectionMapper;
    private KbChunkMapper chunkMapper;
    private KbTermDfMapper termDfMapper;
    private SemanticCacheMapper semanticCacheMapper;
    private EmbeddingService embeddingService;
    private EmbeddingConfigService embeddingConfigService;
    private RerankerService rerankerService;
    private RerankerConfigService rerankerConfigService;
    private EncryptionService encryptionService;
    private ReactiveCacheClient reactiveCacheClient;
    private ObjectMapper objectMapper;
    private TokenCounterService tokenCounterService;
    private KbService kbService;

    private ReActAgent reactAgent;
    private AiConfigService aiConfigService;
    private IntentRouterService intentRouterService;
    private DemoService demoService;
    private DemoSessionMapper sessionMapper;
    private DemoMessageMapper messageMapper;
    private DemoMapper demoMapper;
    private DemoSessionService sessionService;

    private UUID ownerId;
    private UUID attackerId;
    private UUID kbId;
    private UserAiConfig activeAiConfig;

    @BeforeAll
    static void initMyBatisMetadata() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(cfg, "");
        TableInfoHelper.initTableInfo(assistant, KbDocument.class);
        TableInfoHelper.initTableInfo(assistant, KbChunk.class);
        TableInfoHelper.initTableInfo(assistant, KnowledgeBase.class);
        TableInfoHelper.initTableInfo(assistant, DemoSession.class);
        TableInfoHelper.initTableInfo(assistant, DemoMessage.class);
    }

    @BeforeEach
    void setUp() {
        ownerId = UUID.randomUUID();
        attackerId = UUID.randomUUID();
        kbId = UUID.randomUUID();

        activeAiConfig = new UserAiConfig();
        activeAiConfig.setId(UUID.randomUUID());
        activeAiConfig.setUserId(ownerId);
        activeAiConfig.setProvider("openai");
        activeAiConfig.setBaseUrl("https://api.openai.com/v1");
        activeAiConfig.setApiKey("sk-plain");
        activeAiConfig.setModel("gpt-4o-mini");
        activeAiConfig.setMaxTokens(4096);

        kbMapper = mock(KnowledgeBaseMapper.class);
        docMapper = mock(KbDocumentMapper.class);
        sectionMapper = mock(KbSectionMapper.class);
        chunkMapper = mock(KbChunkMapper.class);
        termDfMapper = mock(KbTermDfMapper.class);
        semanticCacheMapper = mock(SemanticCacheMapper.class);
        embeddingService = mock(EmbeddingService.class);
        embeddingConfigService = mock(EmbeddingConfigService.class);
        rerankerService = mock(RerankerService.class);
        rerankerConfigService = mock(RerankerConfigService.class);
        encryptionService = mock(EncryptionService.class);

        objectMapper = new ObjectMapper().findAndRegisterModules();
        tokenCounterService = new TokenCounterService();
        reactiveCacheClient = new ReactiveCacheClient((org.springframework.data.redis.core.ReactiveStringRedisTemplate) null, objectMapper);

        kbService = new KbService(
                kbMapper,
                docMapper,
                mock(FileParserService.class),
                embeddingService,
                embeddingConfigService,
                mock(EmbeddingUsageService.class),
                chunkMapper,
                new MarkdownChunker(tokenCounterService),
                mock(RawFileStorageService.class),
                new JiebaSegmenter(UnifiedTextPreprocessor.getSharedInstance()),
                new RrfRanker(),
                rerankerService,
                rerankerConfigService,
                encryptionService);
        kbService.setSectionMapper(sectionMapper);
        kbService.setTermDfMapper(termDfMapper);
        kbService.setSemanticCacheMapper(semanticCacheMapper);
        kbService.setReactiveCacheClient(reactiveCacheClient);
        kbService.setTokenCounterService(tokenCounterService);
        kbService.setObjectMapper(objectMapper);
        kbService.setUnifiedTextPreprocessor(UnifiedTextPreprocessor.getSharedInstance());

        reactAgent = mock(ReActAgent.class);
        aiConfigService = mock(AiConfigService.class);
        when(aiConfigService.getActiveDecryptedConfig(ownerId)).thenReturn(Mono.just(activeAiConfig));
        when(aiConfigService.getActiveDecryptedConfig(attackerId)).thenReturn(Mono.just(activeAiConfig));

        intentRouterService = mock(IntentRouterService.class);
        demoMapper = mock(DemoMapper.class);
        DemoToolProvider toolProvider = new DemoToolProvider(mock(KnowledgeService.class), kbService);
        RagMetricMapper ragMetricMapper = mock(RagMetricMapper.class);
        WikiRetrievalService wikiRetrievalService = mock(WikiRetrievalService.class);
        SkillService skillService = mock(SkillService.class);
        UnifiedRetrievalService unifiedRetrievalService = mock(UnifiedRetrievalService.class);

        demoService = new DemoService(
                reactAgent,
                mock(UserAiConfigMapper.class),
                aiConfigService,
                demoMapper,
                mock(FrameworkMapper.class),
                toolProvider,
                kbService,
                ragMetricMapper,
                wikiRetrievalService,
                skillService,
                new JiebaSegmenter(),
                objectMapper,
                null,
                tokenCounterService,
                intentRouterService,
                unifiedRetrievalService);

        sessionMapper = mock(DemoSessionMapper.class);
        messageMapper = mock(DemoMessageMapper.class);
        DemoMessageService messageService = new DemoMessageService(messageMapper, sessionMapper, demoMapper, null);
        QueryRewriterService queryRewriterService = mock(QueryRewriterService.class);

        sessionService = new DemoSessionService(
                sessionMapper,
                messageService,
                queryRewriterService,
                demoService,
                reactAgent,
                new ContextOrchestrator(tokenCounterService),
                aiConfigService,
                mock(FrameworkMapper.class),
                kbMapper,
                toolProvider,
                kbService,
                wikiRetrievalService,
                skillService,
                intentRouterService,
                unifiedRetrievalService,
                ragMetricMapper,
                null,
                tokenCounterService,
                objectMapper);
        sessionService.setReactiveCacheClient(reactiveCacheClient);
    }

    private KnowledgeBase buildOwnedKb(String versionHash) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(kbId);
        kb.setUserId(ownerId);
        kb.setName("架构手册库");
        kb.setEmbeddingModel("text-embedding-3-small");
        kb.setVersionHash(versionHash);
        return kb;
    }

    @Nested
    @DisplayName("1. 显式手动全库精读 CAG（<=48K 缓存前缀前置、>48K 返回 400、越权 403、cachedTokens==0 冷写告警）")
    class ExplicitCagFlowTests {

        @Test
        @DisplayName("cagMode=true 且 totalTokens<=48000：按 (kbId, versionHash) 缓存确定性全文前缀、跳过常规检索，cachedTokens==0 推冷写 warning，命中上游缓存时不推 warning")
        void cagCachesDeterministicPrefixAndEmitsColdWriteWarningOnlyWhenCachedTokensZero() {
            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v-abc12345"));

            KbDocument doc1 = new KbDocument();
            doc1.setId(UUID.fromString("00000000-0000-0000-0000-000000000001"));
            doc1.setKbId(kbId);
            doc1.setFilename("01-overview.md");
            doc1.setStatus("ready");
            doc1.setTotalTokens(1200);
            doc1.setContent("# 系统总览\n核心架构组件 A 与 B。");

            KbDocument doc2 = new KbDocument();
            doc2.setId(UUID.fromString("00000000-0000-0000-0000-000000000002"));
            doc2.setKbId(kbId);
            doc2.setFilename("02-security.md");
            doc2.setStatus("ready");
            doc2.setTotalTokens(1800);
            doc2.setContent("# 安全规范\nJWT 双令牌隔离校验。");

            when(docMapper.selectList(any())).thenReturn(List.of(doc1, doc2));

            // 第 1 次请求：模拟上游未命中前缀缓存（cachedTokens = 0） -> 必须推送冷写 warning SSE！
            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any()))
                    .thenReturn(Flux.deferContextual(ctx -> {
                        LlmUsageCapture cap = LlmUsageCapture.fromContext(ctx);
                        if (cap != null) {
                            cap.recordActual(new LlmUsageCapture.UsageSnapshot(3100, 120, 3220, 0, false));
                        }
                        return Flux.just(AiChunk.text("基于全库精读生成的安全代码"), AiChunk.done());
                    }));

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("总结全库安全与架构要点");
            req.setKbId(kbId);
            req.setRetrievalSource("rag");
            req.setCagMode(true);

            List<ServerSentEvent<String>> firstEvents = demoService.generateDemo(ownerId, req)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(firstEvents).extracting(ServerSentEvent::event)
                    .containsExactly("sources", "text", "warning", "metadata", "done");
            assertThat(firstEvents.get(2).data()).contains("cachedTokens=0").contains("冷写");

            // 验证跳过了常规切片检索与路由，且两次调用相同 (kbId, versionHash) 时 docMapper.selectList 仅回源 1 次（命中 ReactiveCacheClient！）
            verify(chunkMapper, never()).searchByVector(any(), anyString(), anyInt());
            verify(intentRouterService, never()).route(any());

            // 第 2 次请求：模拟上游命中 Prefix KV Cache（cachedTokens = 2900 > 0） -> 不再推冷写 warning，且零重复查库！
            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any()))
                    .thenReturn(Flux.deferContextual(ctx -> {
                        LlmUsageCapture cap = LlmUsageCapture.fromContext(ctx);
                        if (cap != null) {
                            cap.recordActual(new LlmUsageCapture.UsageSnapshot(3100, 90, 3190, 2900, false));
                        }
                        return Flux.just(AiChunk.text("二次追问极速命中前缀缓存"), AiChunk.done());
                    }));

            List<ServerSentEvent<String>> secondEvents = demoService.generateDemo(ownerId, req)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(secondEvents).extracting(ServerSentEvent::event)
                    .containsExactly("sources", "text", "metadata", "done");
            verify(docMapper, times(1)).selectList(any());
        }

        @Test
        @DisplayName("cagMode=true 且知识库体量 > 48000 Tokens（或未选 kbId）时立即返回 HTTP 400；跨用户 kbId 返回 HTTP 403")
        void cagRejectsOver48kTokensWith400AndCrossUserWith403() {
            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v-overlimit"));

            KbDocument hugeDoc = new KbDocument();
            hugeDoc.setId(UUID.randomUUID());
            hugeDoc.setKbId(kbId);
            hugeDoc.setFilename("huge-spec.md");
            hugeDoc.setStatus("ready");
            hugeDoc.setTotalTokens(52_000);
            hugeDoc.setContent("超大知识库正文");
            when(docMapper.selectList(any())).thenReturn(List.of(hugeDoc));

            GenerateDemoRequest overReq = new GenerateDemoRequest();
            overReq.setPrompt("全库精读超限测试");
            overReq.setKbId(kbId);
            overReq.setRetrievalSource("auto");
            overReq.setCagMode(true);

            // 1) 超出 48,000 Tokens -> ResponseStatusException(400)
            assertThatThrownBy(() -> demoService.generateDemo(ownerId, overReq).collectList().block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> {
                        ResponseStatusException rse = (ResponseStatusException) ex;
                        assertThat(rse.getStatusCode().value()).isEqualTo(400);
                        assertThat(rse.getReason()).contains("48K").contains("48000");
                    });

            // 2) 跨用户攻击者尝试用 cagMode 读取他人已缓存的 kbId -> 403 AccessDeniedException（缓存绝不绕过验权！）
            assertThatThrownBy(() -> demoService.generateDemo(attackerId, overReq).collectList().block())
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("DemoSessionService 多轮会话开启 cagMode=true + ReactiveCacheClient.tryLock 并发互斥返回 409")
        void multiTurnSessionSupportsCagModeAndDistributedTryLock() throws Exception {
            UUID sessionId = UUID.randomUUID();
            DemoSession session = new DemoSession();
            session.setId(sessionId);
            session.setUserId(ownerId);
            session.setKbId(kbId);
            session.setRetrievalSource("rag");
            session.setCagMode(true);
            session.setTopK(5);
            session.setLanguage("kotlin");
            when(sessionMapper.selectById(sessionId)).thenReturn(session);
            when(messageMapper.selectList(any())).thenReturn(List.of());
            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v-sess-cag"));

            KbDocument doc = new KbDocument();
            doc.setId(UUID.randomUUID());
            doc.setKbId(kbId);
            doc.setFilename("hilt.md");
            doc.setStatus("ready");
            doc.setTotalTokens(800);
            doc.setContent("# Hilt 注入指南\n@HiltViewModel 标准用法。");
            when(docMapper.selectList(any())).thenReturn(List.of(doc));

            CountDownLatch enteredLatch = new CountDownLatch(1);
            CountDownLatch releaseLatch = new CountDownLatch(1);
            CountDownLatch completedLatch = new CountDownLatch(1);

            when(reactAgent.runWithHistory(any(), anyString(), anyList(), anyString(), anyList(), anyMap(), anyInt(), anyMap(), any()))
                    .thenAnswer(inv -> {
                        String sysPrompt = inv.getArgument(1);
                        assertThat(sysPrompt).contains("<reference_data source=\"knowledge_base_cag\"");
                        return Flux.<AiChunk>create(sink -> {
                            enteredLatch.countDown();
                            Schedulers.boundedElastic().schedule(() -> {
                                try {
                                    releaseLatch.await(3, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                sink.next(AiChunk.text("多轮 CAG 回复"));
                                sink.next(AiChunk.done());
                                sink.complete();
                            });
                        });
                    });

            SendSessionMessageRequest sendReq = new SendSessionMessageRequest();
            sendReq.setPrompt("展示 Hilt 用法");
            sendReq.setCagMode(true);

            Disposable sub = sessionService.sendMessage(ownerId, sessionId, sendReq)
                    .doOnComplete(completedLatch::countDown)
                    .subscribe();

            assertThat(enteredLatch.await(2, TimeUnit.SECONDS)).isTrue();

            // 验证 ReactiveCacheClient 分布式/本地锁已锁住 "demo:session:{sessionId}"，并发第二次 tryLock 失败并抛 409
            Boolean directTry = reactiveCacheClient.tryLock("demo:session:" + sessionId, "other-owner", Duration.ofSeconds(10)).block();
            assertThat(directTry).isFalse();

            assertThatThrownBy(() -> sessionService.sendMessage(ownerId, sessionId, sendReq).collectList().block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(409));

            releaseLatch.countDown();
            assertThat(completedLatch.await(3, TimeUnit.SECONDS)).isTrue();
            sub.dispose();

            // 主流结束后锁已通过 Lua/token unlock 自动释放
            Boolean reAcquire = reactiveCacheClient.tryLock("demo:session:" + sessionId, "new-owner", Duration.ofSeconds(5)).block();
            assertThat(reAcquire).isTrue();
            reactiveCacheClient.unlock("demo:session:" + sessionId, "new-owner").block();
        }
    }

    @Nested
    @DisplayName("2. 父子拆表事务顺序、pgvector 0.8+ 事务包裹自动降级、semantic_cache 与 TOC/Section 验权端点")
    class HierarchyTxPgvectorAndControllerTests {

        @Test
        @DisplayName("chunkAndEmbed 对 docx/md 走 AST chunkHierarchical，并严格按「先删 chunks -> 后删 sections -> 先插 sections -> 后插 chunks -> 刷新 kb_term_df 与 version_hash」落库")
        void chunkAndEmbedEnforcesStrictParentChildWriteOrderAndRefreshesVersionHash() {
            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v0"));

            UUID docId = UUID.randomUUID();
            KbDocument docxMeta = new KbDocument();
            docxMeta.setId(docId);
            docxMeta.setKbId(kbId);
            docxMeta.setFilename("architecture.docx");
            docxMeta.setFileType("docx");
            docxMeta.setStatus("embedding");
            when(docMapper.selectById(docId)).thenReturn(docxMeta);

            UserEmbeddingConfig embCfg = new UserEmbeddingConfig();
            embCfg.setId(UUID.randomUUID());
            embCfg.setBaseUrl("https://api.openai.com/v1");
            embCfg.setApiKey("enc");
            embCfg.setModelName("text-embedding-3-small");
            when(embeddingConfigService.getActiveConfig(ownerId)).thenReturn(embCfg);
            when(encryptionService.decrypt("enc")).thenReturn("plain");
            when(embeddingService.resolveKbEmbeddingModel(any(), any())).thenReturn("text-embedding-3-small");
            when(embeddingService.embedBatch(anyList(), anyString(), anyString(), anyString(), eq(1024)))
                    .thenAnswer(inv -> {
                        List<String> batch = inv.getArgument(0);
                        List<float[]> vecs = batch.stream().map(t -> new float[1024]).toList();
                        return new EmbeddingService.EmbeddingResult(vecs, batch.size() * 20);
                    });

            String parsedDocxMarkdown = """
                    # 支付网关架构

                    | 字段 | 类型 | 说明 |
                    | --- | --- | --- |
                    | orderId | UUID | 订单主键 |

                    ## 幂等控制

                    ```java
                    public boolean acquireToken(String key) {
                        return true;
                    }
                    ```
                    """;

            kbService.chunkAndEmbed(kbId, docId, parsedDocxMarkdown, null, null);

            InOrder txOrder = inOrder(chunkMapper, sectionMapper, termDfMapper, kbMapper);
            txOrder.verify(chunkMapper).delete(any());
            txOrder.verify(sectionMapper).deleteByDocId(docId);
            txOrder.verify(sectionMapper).insertBatch(anyList());
            txOrder.verify(chunkMapper).insertBatchWithWeightedTsv(anyList());
            txOrder.verify(termDfMapper).deleteByKbId(kbId);
            txOrder.verify(termDfMapper).insertFromChunks(kbId);
            txOrder.verify(kbMapper).updateById(argThat((KnowledgeBase updated) ->
                    updated.getVersionHash() != null && updated.getVersionHash().startsWith("v-")));
        }

        @Test
        @DisplayName("pgvector 0.8+ 只读事务包裹 SET LOCAL hnsw.iterative_scan：低版 PG 参数报错时自动回滚并无缝降级标准向量查询 + 精排后按 section_id 批量去重回查父块")
        void pgvectorReadOnlyTxGracefullyDegradesOnOlderPgAndDeduplicatesParentSections() {
            AtomicInteger txCount = new AtomicInteger(0);
            PlatformTransactionManager txManager = new PlatformTransactionManager() {
                @Override
                public TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition definition) {
                    txCount.incrementAndGet();
                    return new SimpleTransactionStatus();
                }

                @Override
                public void commit(TransactionStatus status) {}

                @Override
                public void rollback(TransactionStatus status) {}
            };
            kbService.setTransactionManager(txManager);

            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v-1"));
            UserEmbeddingConfig embCfg = new UserEmbeddingConfig();
            embCfg.setId(UUID.randomUUID());
            embCfg.setBaseUrl("https://api.openai.com/v1");
            embCfg.setApiKey("enc");
            embCfg.setModelName("text-embedding-3-small");
            when(embeddingConfigService.getActiveConfig(ownerId)).thenReturn(embCfg);
            when(encryptionService.decrypt("enc")).thenReturn("plain");
            when(embeddingService.resolveKbEmbeddingModel(any(), any())).thenReturn("text-embedding-3-small");
            when(embeddingService.embedQueryCached(anyString(), anyString(), anyString(), anyString(), eq(1024)))
                    .thenReturn(new EmbeddingService.EmbeddingResult(List.of(new float[1024]), 8));

            // 模拟低版 pgvector 0.7 不识别 hnsw.iterative_scan 参数抛错
            doThrow(new RuntimeException("ERROR: unrecognized configuration parameter \"hnsw.iterative_scan\""))
                    .when(chunkMapper).enableHnswIterativeScan();

            UUID sharedSectionId = UUID.randomUUID();
            KbChunkSearchResult c1 = new KbChunkSearchResult();
            c1.setId(UUID.randomUUID());
            c1.setSectionId(sharedSectionId);
            c1.setContent("子块A");
            c1.setVectorScore(0.82);

            KbChunkSearchResult c2 = new KbChunkSearchResult();
            c2.setId(UUID.randomUUID());
            c2.setSectionId(sharedSectionId);
            c2.setContent("子块B");
            c2.setVectorScore(0.79);

            // 还有一个低于 0.35 且无 BM25 命中的弱向量噪声 -> 应被自动截断过滤！
            KbChunkSearchResult lowNoise = new KbChunkSearchResult();
            lowNoise.setId(UUID.randomUUID());
            lowNoise.setContent("无关弱向量噪声");
            lowNoise.setVectorScore(0.24);

            when(chunkMapper.searchByVector(eq(kbId), anyString(), eq(20))).thenReturn(List.of(c1, c2, lowNoise));

            KbSection parentSec = new KbSection();
            parentSec.setId(sharedSectionId);
            parentSec.setNodeId("sec-parent");
            parentSec.setHeadingPath("guide.md > H1");
            parentSec.setContent("完整 1200 Tokens 父章节正文");
            when(sectionMapper.selectByIds(List.of(sharedSectionId))).thenReturn(List.of(parentSec));

            KbService.HybridSearchOutcome outcome = kbService
                    .searchKbVectorWithStats(ownerId, kbId, "查询测试", 5)
                    .block(Duration.ofSeconds(3));

            assertThat(outcome).isNotNull();
            assertThat(txCount.get()).isGreaterThanOrEqualTo(2); // 首次只读事务回滚后开启新只读事务降级查询成功
            // 低于 0.35 的纯向量噪声已被过滤，仅保留 c1 与 c2
            assertThat(outcome.results()).hasSize(2);
            // 两个子块共享同一 sectionId，selectByIds 仅用去重后的单元素列表查询 1 次！
            verify(sectionMapper, times(1)).selectByIds(List.of(sharedSectionId));
            assertThat(outcome.results().get(0).getParentContent()).isEqualTo("完整 1200 Tokens 父章节正文");
            assertThat(outcome.results().get(0).getContent()).isEqualTo("子块A");
            assertThat(outcome.avgVectorSimilarity()).isCloseTo(0.805, org.assertj.core.api.Assertions.within(1e-6));

            // 验证已写入 semantic_cache
            verify(semanticCacheMapper).insertEntry(argThat(entry ->
                    "v-1".equals(entry.getKbVersionHash())
                            && "text-embedding-3-small".equals(entry.getEmbeddingModel())));
        }

        @Test
        @DisplayName("KbController GET /api/kb/{kbId}/docs/{docId}/toc 与 /sections/{docId}/{nodeId} 强制验权（跨用户 403）并返回目录树与父章节")
        void kbControllerTocAndSectionEndpointsEnforceOwnership() {
            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v-2"));
            UUID docId = UUID.randomUUID();
            KbDocument doc = new KbDocument();
            doc.setId(docId);
            doc.setKbId(kbId);
            doc.setFilename("guide.md");
            doc.setTocTree(List.of(Map.of("nodeId", "sec-1", "level", 1, "title", "架构总览")));
            when(docMapper.selectById(docId)).thenReturn(doc);

            KbSection sec = new KbSection();
            sec.setId(UUID.randomUUID());
            sec.setKbId(kbId);
            sec.setDocId(docId);
            sec.setNodeId("sec-1");
            sec.setHeadingLevel(1);
            sec.setTitle("架构总览");
            sec.setContent("# 架构总览\n完整章节详情");
            when(sectionMapper.selectByDocIdAndNodeId(docId, "sec-1")).thenReturn(sec);

            KbController controller = new KbController(kbService);

            // 1) 归属人访问 200 OK
            WebTestClient ownerClient = WebTestClient.bindToController(controller)
                    .controllerAdvice(new GlobalExceptionHandler())
                    .webFilter((ex, chain) -> chain.filter(ex)
                            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                    new UsernamePasswordAuthenticationToken(ownerId, null, Collections.emptyList()))))
                    .build();

            ownerClient.get()
                    .uri("/api/kb/" + kbId + "/docs/" + docId + "/toc")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$[0].nodeId").isEqualTo("sec-1")
                    .jsonPath("$[0].headingLevel").isEqualTo(1);

            ownerClient.get()
                    .uri("/api/kb/" + kbId + "/sections/" + docId + "/sec-1")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.content").isEqualTo("# 架构总览\n完整章节详情");

            // 2) 跨用户访问 -> 403 Forbidden
            WebTestClient attackerClient = WebTestClient.bindToController(controller)
                    .controllerAdvice(new GlobalExceptionHandler())
                    .webFilter((ex, chain) -> chain.filter(ex)
                            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                    new UsernamePasswordAuthenticationToken(attackerId, null, Collections.emptyList()))))
                    .build();

            attackerClient.get()
                    .uri("/api/kb/" + kbId + "/docs/" + docId + "/toc")
                    .exchange()
                    .expectStatus().isForbidden();

            attackerClient.get()
                    .uri("/api/kb/" + kbId + "/sections/" + docId + "/sec-1")
                    .exchange()
                    .expectStatus().isForbidden();
        }

        @Test
        @DisplayName("存量文档尚未写入 kb_sections 时，getDocumentToc 与 getDocumentSection 共享实时 AST 解析兜底，点击目录节点可正常精读父章节且不存在的 nodeId 仍返回 404")
        void legacyDocWithoutPersistedSectionsResolvesParentSectionOnTheFly() {
            when(kbMapper.selectById(kbId)).thenReturn(buildOwnedKb("v-legacy"));
            UUID docId = UUID.randomUUID();
            KbDocument legacyDoc = new KbDocument();
            legacyDoc.setId(docId);
            legacyDoc.setKbId(kbId);
            legacyDoc.setFilename("method-bridge.md");
            legacyDoc.setFileType("md");
            legacyDoc.setTocTree(List.of());
            legacyDoc.setContent("""
                    # Method Bridge 规范

                    ## 参数校验
                    所有入参必须经过 schema 校验并拒绝非法类型。

                    ```java
                    public void validate(String key) {
                        if (key == null) throw new IllegalArgumentException();
                    }
                    ```

                    ## 返回值约定
                    统一返回标准 JSON 结构。
                    """);
            when(docMapper.selectById(docId)).thenReturn(legacyDoc);
            // 模拟存量文档：kb_sections 表无对应记录
            when(sectionMapper.selectByDocIdAndNodeId(eq(docId), any())).thenReturn(null);

            List<Map<String, Object>> toc = kbService.getDocumentToc(ownerId, kbId, docId).block();
            assertThat(toc).isNotEmpty();

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> children = (List<Map<String, Object>>) toc.get(0).get("children");
            assertThat(children).hasSize(2);
            String firstChildNodeId = String.valueOf(children.get(0).get("nodeId"));

            KbSection section = kbService.getDocumentSection(ownerId, kbId, docId, firstChildNodeId).block();
            assertThat(section).isNotNull();
            assertThat(section.getId()).isNotNull();
            assertThat(section.getKbId()).isEqualTo(kbId);
            assertThat(section.getDocId()).isEqualTo(docId);
            assertThat(section.getNodeId()).isEqualTo(firstChildNodeId);
            assertThat(section.getTitle()).isEqualTo("参数校验");
            assertThat(section.getHeadingPath()).contains("method-bridge.md").contains("参数校验");
            assertThat(section.getHasCode()).isTrue();
            assertThat(section.getContent()).contains("public void validate");

            // 不存在的 nodeId 仍严格抛出 NoSuchElementException (404)
            assertThatThrownBy(() -> kbService.getDocumentSection(ownerId, kbId, docId, "sec-999").block())
                    .isInstanceOf(NoSuchElementException.class)
                    .hasMessageContaining("未找到对应文档章节");
        }
    }
}
