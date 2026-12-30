package com.devknowledge.service;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.devknowledge.controller.DemoController;
import com.devknowledge.controller.WikiController;
import com.devknowledge.dto.AdminOverviewResponse;
import com.devknowledge.dto.AiConfigRequest;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.DemoSessionDetailResponse;
import com.devknowledge.dto.EmbeddingConfigRequest;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.RagMetricResponse;
import com.devknowledge.dto.RerankerConfigRequest;
import com.devknowledge.mapper.*;
import com.devknowledge.model.*;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.security.RequestObservabilityFilter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.ContextOrchestrator;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.OpenAiCompatibleAdapter;
import com.devknowledge.service.ai.ReActAgent;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("BackendPerfOptimizationTest - 后端 8 项高 ROI 性能优化回归测试")
class BackendPerfOptimizationTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    // ==================== Item 1: KbService & KbDocumentMapper ====================

    @Nested
    @DisplayName("1. KbService SQL SUM 汇总、getDocuments 列投影与 searchKb 预览截断")
    class KbPerfTests {

        @Test
        @DisplayName("KbDocumentSqlProvider.sumReadyTokensByKbIds 生成 GROUP BY SQL，现代文档零回查 content")
        void enrichKbsUsesSqlSumAndSkipsContentReadWhenNoLegacyDocs() {
            UUID userId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();

            String sql = KbDocumentMapper.KbDocumentSqlProvider.sumReadyTokensByKbIds(List.of(kbId));
            assertThat(sql)
                    .contains("GROUP BY kb_id")
                    .contains("total_tokens > 0")
                    .contains("legacyCount")
                    .doesNotContain("content");

            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbDocumentMapper docMapper = mock(KbDocumentMapper.class);
            KbService kbService = buildMinimalKbService(kbMapper, docMapper, mock(KbChunkMapper.class),
                    mock(EmbeddingService.class), mock(EmbeddingConfigService.class),
                    mock(RerankerConfigService.class), mock(EncryptionService.class));

            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(kbId);
            kb.setUserId(userId);
            kb.setName("现代文档库");
            when(kbMapper.selectList(any())).thenReturn(List.of(kb));

            KbDocumentMapper.KbTokenSummary summary = new KbDocumentMapper.KbTokenSummary();
            summary.setKbId(kbId);
            summary.setTotalTokens(12345L);
            summary.setLegacyCount(0L);
            when(docMapper.sumReadyTokensByKbIds(List.of(kbId))).thenReturn(List.of(summary));

            List<KnowledgeBase> result = kbService.getUserKbs(userId).block(Duration.ofSeconds(2));

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getTotalTokens()).isEqualTo(12345);
            verify(docMapper, times(1)).sumReadyTokensByKbIds(List.of(kbId));
            verify(docMapper, never()).selectList(any());
        }

        @Test
        @DisplayName("存在存量 total_tokens<=0 文档时仅回查该库老文档并叠加 SQL 汇总结果")
        void enrichKbsFallsBackOnlyForLegacyDocs() {
            UUID userId = UUID.randomUUID();
            UUID kbModern = UUID.randomUUID();
            UUID kbLegacy = UUID.randomUUID();

            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbDocumentMapper docMapper = mock(KbDocumentMapper.class);
            KbService kbService = buildMinimalKbService(kbMapper, docMapper, mock(KbChunkMapper.class),
                    mock(EmbeddingService.class), mock(EmbeddingConfigService.class),
                    mock(RerankerConfigService.class), mock(EncryptionService.class));

            KnowledgeBase k1 = new KnowledgeBase();
            k1.setId(kbModern);
            k1.setUserId(userId);
            KnowledgeBase k2 = new KnowledgeBase();
            k2.setId(kbLegacy);
            k2.setUserId(userId);
            when(kbMapper.selectList(any())).thenReturn(List.of(k1, k2));

            KbDocumentMapper.KbTokenSummary s1 = new KbDocumentMapper.KbTokenSummary();
            s1.setKbId(kbModern);
            s1.setTotalTokens(500L);
            s1.setLegacyCount(0L);

            KbDocumentMapper.KbTokenSummary s2 = new KbDocumentMapper.KbTokenSummary();
            s2.setKbId(kbLegacy);
            s2.setTotalTokens(200L);
            s2.setLegacyCount(1L);

            when(docMapper.sumReadyTokensByKbIds(List.of(kbModern, kbLegacy))).thenReturn(List.of(s1, s2));

            KbDocument legacyDoc = new KbDocument();
            legacyDoc.setId(UUID.randomUUID());
            legacyDoc.setKbId(kbLegacy);
            legacyDoc.setTotalTokens(0);
            legacyDoc.setContent("Spring Boot WebFlux reactive knowledge base document.");
            when(docMapper.selectList(any())).thenReturn(List.of(legacyDoc));

            List<KnowledgeBase> result = kbService.getUserKbs(userId).block(Duration.ofSeconds(2));

            assertThat(result).hasSize(2);
            assertThat(result.get(0).getTotalTokens()).isEqualTo(500);
            assertThat(result.get(1).getTotalTokens()).isGreaterThan(200);
            verify(docMapper, times(1)).selectList(any());
        }

        @Test
        @DisplayName("getDocuments 列投影排除 content 与 toc_tree，searchKb 调用 SQL LEFT(content, 500) 预览查询")
        @SuppressWarnings("unchecked")
        void getDocumentsExcludesBlobAndSearchKbUsesPreviewSql() {
            UUID userId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();

            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbDocumentMapper docMapper = mock(KbDocumentMapper.class);
            KbService kbService = buildMinimalKbService(kbMapper, docMapper, mock(KbChunkMapper.class),
                    mock(EmbeddingService.class), mock(EmbeddingConfigService.class),
                    mock(RerankerConfigService.class), mock(EncryptionService.class));

            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(kbId);
            kb.setUserId(userId);
            when(kbMapper.selectById(kbId)).thenReturn(kb);
            when(docMapper.selectList(any())).thenReturn(List.of());

            kbService.getDocuments(userId, kbId).block(Duration.ofSeconds(2));

            ArgumentCaptor<LambdaQueryWrapper<KbDocument>> wrapperCaptor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(docMapper).selectList(wrapperCaptor.capture());
            String sqlSelect = wrapperCaptor.getValue().getSqlSelect();
            assertThat(sqlSelect)
                    .contains("id", "kb_id", "filename", "status", "total_tokens")
                    .doesNotContain("content")
                    .doesNotContain("toc_tree");

            when(docMapper.searchReadyDocumentsPreview(kbId, "%react%", 20)).thenReturn(List.of());
            List<KbDocument> found = kbService.searchKb(userId, kbId, "react").block(Duration.ofSeconds(2));
            assertThat(found).isEmpty();
            verify(docMapper).searchReadyDocumentsPreview(kbId, "%react%", 20);
        }
    }

    // ==================== Item 2: WikiEntity & Column Projections ====================

    @Nested
    @DisplayName("2. WikiEntity embedding 禁用默认查询与图谱/页面/文档列投影")
    class WikiPerfTests {

        @Test
        @DisplayName("WikiEntity.embedding 标注 select=false 且保留 VectorTypeHandler")
        void wikiEntityEmbeddingSelectIsFalseWithVectorTypeHandler() throws Exception {
            Field f = WikiEntity.class.getDeclaredField("embedding");
            TableField tf = f.getAnnotation(TableField.class);
            assertThat(tf).isNotNull();
            assertThat(tf.select()).isFalse();
            assertThat(tf.typeHandler()).isEqualTo(VectorTypeHandler.class);
        }

        @Test
        @DisplayName("WikiGraphService.getGraphData 与 WikiController.getPages/getDocuments/lintWiki 均做精确列投影")
        @SuppressWarnings("unchecked")
        void wikiGraphAndControllerProjectMinimalColumns() {
            UUID userId = UUID.randomUUID();
            WikiEntityMapper entityMapper = mock(WikiEntityMapper.class);
            WikiRelationMapper relationMapper = mock(WikiRelationMapper.class);
            WikiIndexMapper indexMapper = mock(WikiIndexMapper.class);
            WikiDocumentMapper wikiDocMapper = mock(WikiDocumentMapper.class);
            WikiLlmService wikiLlmService = mock(WikiLlmService.class);

            when(entityMapper.selectList(any())).thenReturn(List.of());
            when(relationMapper.selectList(any())).thenReturn(List.of());
            when(indexMapper.selectList(any())).thenReturn(List.of());
            when(wikiDocMapper.selectList(any())).thenReturn(List.of());
            when(wikiLlmService.lintWiki(eq(userId), anyString(), anyString()))
                    .thenReturn(Mono.just(new WikiLlmService.LintResult()));

            WikiGraphService graphService = new WikiGraphService(entityMapper, relationMapper, indexMapper);
            graphService.getGraphData(userId).block(Duration.ofSeconds(2));

            ArgumentCaptor<LambdaQueryWrapper<WikiEntity>> graphEntityCaptor =
                    ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(entityMapper).selectList(graphEntityCaptor.capture());
            assertThat(graphEntityCaptor.getValue().getSqlSelect())
                    .contains("id", "name", "type", "description", "page_path")
                    .doesNotContain("compiled_content")
                    .doesNotContain("embedding");

            WikiController controller = new WikiController(
                    mock(WikiIngestService.class),
                    mock(WikiFileService.class),
                    graphService,
                    wikiLlmService,
                    entityMapper,
                    wikiDocMapper,
                    mock(KbDocumentMapper.class),
                    mock(KnowledgeBaseMapper.class));

            var authCtx = ReactiveSecurityContextHolder.withAuthentication(
                    new UsernamePasswordAuthenticationToken(userId, null, List.of()));

            controller.getPages(null).contextWrite(authCtx).block(Duration.ofSeconds(2));
            controller.getDocuments("all").contextWrite(authCtx).block(Duration.ofSeconds(2));
            controller.lintWiki().contextWrite(authCtx).block(Duration.ofSeconds(2));

            ArgumentCaptor<LambdaQueryWrapper<WikiDocument>> docCaptor =
                    ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(wikiDocMapper).selectList(docCaptor.capture());
            assertThat(docCaptor.getValue().getSqlSelect())
                    .contains("id", "filename", "status", "error_msg", "created_at")
                    .doesNotContain("content");

            ArgumentCaptor<LambdaQueryWrapper<WikiEntity>> allEntityWrappers =
                    ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(entityMapper, times(3)).selectList(allEntityWrappers.capture());
            for (LambdaQueryWrapper<WikiEntity> w : allEntityWrappers.getAllValues()) {
                assertThat(w.getSqlSelect())
                        .isNotBlank()
                        .doesNotContain("compiled_content")
                        .doesNotContain("embedding");
            }
        }
    }

    // ==================== Item 3: AdminService 3-Query Consolidation & L1 Cache ====================

    @Nested
    @DisplayName("3. AdminService.getOverview 15→3 SQL 合并与 15s ReactiveCacheClient 缓存")
    class AdminPerfTests {

        @Test
        @DisplayName("getOverview 仅执行 3 条聚合 SQL 且 15s 内命中 L1 缓存不重查库")
        void overviewUsesThreeConsolidatedQueriesAndCachesResult() {
            AdminMapper adminMapper = mock(AdminMapper.class);
            LlmUsageMapper llmUsageMapper = mock(LlmUsageMapper.class);
            LlmUsageService llmUsageService = new LlmUsageService(llmUsageMapper);
            ReactiveCacheClient cacheClient = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper);

            AdminMapper.TraceOverviewAggregate traceAgg = new AdminMapper.TraceOverviewAggregate();
            traceAgg.setTotalRequests(100L);
            traceAgg.setSuccessfulRequests(95L);
            traceAgg.setAverageLatencyMs(88.5);
            traceAgg.setP95LatencyMs(240.0);
            when(adminMapper.aggregateTraceOverview()).thenReturn(traceAgg);

            LlmUsageMapper.UsageAggregate llmAgg = new LlmUsageMapper.UsageAggregate();
            llmAgg.setCallCount(42L);
            llmAgg.setPromptTokens(5000L);
            llmAgg.setCompletionTokens(2500L);
            llmAgg.setTotalTokens(7500L);
            llmAgg.setCachedTokens(1200L);
            llmAgg.setActualTokens(7000L);
            llmAgg.setEstimatedTokens(500L);
            llmAgg.setActualCalls(40L);
            llmAgg.setEstimatedCalls(2L);
            when(llmUsageMapper.sumGlobalStats()).thenReturn(llmAgg);

            AdminMapper.OverviewCountsAggregate counts = new AdminMapper.OverviewCountsAggregate();
            counts.setTotalUsers(12L);
            counts.setErrorCount(3L);
            counts.setFeedbackCount(4L);
            counts.setEmbeddingTokens(18000L);
            when(adminMapper.aggregateOverviewCounts()).thenReturn(counts);

            AdminService adminService = new AdminService(adminMapper, llmUsageService, llmUsageMapper, cacheClient);

            AdminOverviewResponse first = adminService.getOverview().block(Duration.ofSeconds(2));
            AdminOverviewResponse second = adminService.getOverview().block(Duration.ofSeconds(2));

            assertThat(first).isNotNull();
            assertThat(first.getTotalUsers()).isEqualTo(12L);
            assertThat(first.getTotalRequests()).isEqualTo(100L);
            assertThat(first.getSuccessRate()).isEqualTo(95.0);
            assertThat(first.getLlmTokens()).isEqualTo(7500L);
            assertThat(first.getEmbeddingTokens()).isEqualTo(18000L);
            assertThat(second).isEqualTo(first);

            // 仅触发 1 次（3 条 SQL），且绝不触发旧的 15 条零散 SQL
            verify(adminMapper, times(1)).aggregateTraceOverview();
            verify(llmUsageMapper, times(1)).sumGlobalStats();
            verify(adminMapper, times(1)).aggregateOverviewCounts();
            verify(adminMapper, never()).countRequests();
            verify(adminMapper, never()).sumTokens();
            verify(adminMapper, never()).countUsers();
        }
    }

    // ==================== Item 4: Observability Filter Skip + Batch Spans + Tx ====================

    @Nested
    @DisplayName("4. RequestObservabilityFilter 路径跳过、RequestSpanMapper 批量写入与事务包裹")
    class ObservabilityPerfTests {

        @Test
        @DisplayName("Filter 跳过 OPTIONS、非 /api/ 路径与 /api/ws/**，仅记录正常 /api/** 请求")
        void filterSkipsOptionsNonApiAndWebsocket() {
            RequestObservabilityService obsService = mock(RequestObservabilityService.class);
            RequestObservabilityFilter filter = new RequestObservabilityFilter(obsService);
            WebFilterChain passThrough = exchange -> Mono.empty();

            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.options("/api/kb")), passThrough).block();
            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/index.html")), passThrough).block();
            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/ws/chat")), passThrough).block();
            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/ws")), passThrough).block();
            verify(obsService, never()).recordTrace(any());

            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/kb")), passThrough).block();
            verify(obsService, times(1)).recordTrace(any());
        }

        @Test
        @DisplayName("recordTrace 在单个 TransactionTemplate 事务内批量 insertBatch 写入所有 spans")
        void recordTraceBatchesSpansInSingleTransaction() throws Exception {
            RequestTraceMapper traceMapper = mock(RequestTraceMapper.class);
            RequestSpanMapper spanMapper = mock(RequestSpanMapper.class);
            ErrorReportMapper errorMapper = mock(ErrorReportMapper.class);
            UserFeedbackMapper feedbackMapper = mock(UserFeedbackMapper.class);
            NotificationService notificationService = mock(NotificationService.class);

            AtomicInteger txCommits = new AtomicInteger(0);
            CountDownLatch doneLatch = new CountDownLatch(1);
            PlatformTransactionManager txManager = new PlatformTransactionManager() {
                @Override
                public TransactionStatus getTransaction(TransactionDefinition definition) {
                    return new SimpleTransactionStatus();
                }

                @Override
                public void commit(TransactionStatus status) {
                    txCommits.incrementAndGet();
                    doneLatch.countDown();
                }

                @Override
                public void rollback(TransactionStatus status) {
                    doneLatch.countDown();
                }
            };

            RequestObservabilityService service = new RequestObservabilityService(
                    traceMapper, spanMapper, errorMapper, feedbackMapper, notificationService, txManager);

            RequestTiming timing = new RequestTiming("req-batch-1", "POST", "/api/demos/generate", "ua", "1.0");
            timing.startStage("bm25").finish("SUCCESS");
            timing.startStage("vector").finish("SUCCESS");
            timing.startStage("rrf").finish("SUCCESS");

            service.recordTrace(timing.snapshot("SUCCESS", 200, null, UUID.randomUUID()));

            assertThat(doneLatch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(txCommits.get()).isEqualTo(1);
            verify(traceMapper, times(1)).insert(any(RequestTrace.class));
            verify(spanMapper, times(1)).insertBatch(argThat(list -> list.size() == 3));
            verify(spanMapper, never()).insert(any(RequestSpan.class));

            // 校验批量 INSERT SQL 语法
            RequestSpan s1 = new RequestSpan();
            s1.setId(UUID.randomUUID());
            RequestSpan s2 = new RequestSpan();
            s2.setId(UUID.randomUUID());
            String batchSql = RequestSpanMapper.SpanSqlProvider.insertBatch(List.of(s1, s2));
            assertThat(batchSql)
                    .startsWith("INSERT INTO request_spans")
                    .contains("#{spans[0].id}::uuid")
                    .contains("#{spans[1].id}::uuid");
        }
    }

    // ==================== Item 5: AdminHousekeepingService ====================

    @Nested
    @DisplayName("5. AdminHousekeepingService 联动清理过期 semantic_cache")
    class HousekeepingPerfTests {

        @Test
        @DisplayName("cleanupExpiredTraces 清理过期 traces、spans 同时调用 semanticCacheMapper.deleteExpired()")
        void housekeepingDeletesExpiredSemanticCache() {
            AdminHousekeepingService.HousekeepingMapper hkMapper = mock(AdminHousekeepingService.HousekeepingMapper.class);
            SemanticCacheMapper semanticCacheMapper = mock(SemanticCacheMapper.class);
            when(hkMapper.deleteExpiredTraces(anyInt())).thenReturn(10);
            when(hkMapper.deleteExpiredSpans(anyInt())).thenReturn(30);
            when(semanticCacheMapper.deleteExpired()).thenReturn(7);

            AdminHousekeepingService service = new AdminHousekeepingService(hkMapper, semanticCacheMapper);
            service.cleanupExpiredTraces();

            verify(hkMapper, times(1)).deleteExpiredTraces(anyInt());
            verify(hkMapper, times(1)).deleteExpiredSpans(anyInt());
            verify(semanticCacheMapper, times(1)).deleteExpired();
        }
    }

    // ==================== Item 6: Redundant Checks, Caching & Zero-AES Detail ====================

    @Nested
    @DisplayName("6. 去重前置查库、安全密文配置/框架缓存失效与 getSessionDetail 零 AES 解密")
    class CachingAndRedundancyTests {

        @Test
        @DisplayName("DemoController.generate 不再重复调用 demoService.hasAiConfig")
        void demoControllerGenerateSkipsRedundantHasAiConfig() {
            UUID userId = UUID.randomUUID();
            DemoService demoService = mock(DemoService.class);
            when(demoService.generateDemo(eq(userId), any()))
                    .thenReturn(Flux.just(ServerSentEvent.<String>builder().event("done").data("[DONE]").build()));

            DemoController controller = new DemoController(demoService);
            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("hello");

            var authCtx = ReactiveSecurityContextHolder.withAuthentication(
                    new UsernamePasswordAuthenticationToken(userId, null, List.of()));
            List<ServerSentEvent<String>> events = controller.generate(req)
                    .contextWrite(authCtx)
                    .collectList()
                    .block(Duration.ofSeconds(2));

            assertThat(events).hasSize(1);
            verify(demoService, never()).hasAiConfig(any());
            verify(demoService, times(1)).generateDemo(eq(userId), eq(req));
        }

        @Test
        @DisplayName("AiConfigService 仅缓存密文实体（绝不缓存明文 Key）并在 update/switch/delete 时主动失效")
        void aiConfigServiceCachesEncryptedEntityOnlyAndEvictsOnMutations() {
            UUID userId = UUID.randomUUID();
            UUID cfgId = UUID.randomUUID();
            EncryptionService enc = new EncryptionService("test-aes-master-key-for-perf-32bytes!");
            String plainKey = "sk-super-secret-plain-api-key-99999";
            String cipherKey = enc.encrypt(plainKey);

            UserAiConfigMapper mapper = mock(UserAiConfigMapper.class);
            ReactiveCacheClient cacheClient = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper);
            AiConfigService service = new AiConfigService(mapper, new AiProviderFactory(List.of()), enc, cacheClient);

            UserAiConfig stored = new UserAiConfig();
            stored.setId(cfgId);
            stored.setUserId(userId);
            stored.setProvider("openai");
            stored.setName("Primary");
            stored.setApiKey(cipherKey);
            stored.setBaseUrl("https://api.openai.com/v1");
            stored.setModel("gpt-4o-mini");
            stored.setModels(List.of("gpt-4o-mini", "gpt-4o"));
            stored.setMaxTokens(4096);
            stored.setIsActive(true);

            when(mapper.selectOne(any())).thenReturn(stored);
            when(mapper.selectById(cfgId)).thenReturn(stored);

            // 连续读取 2 次仅查库 1 次
            UserAiConfig d1 = service.getActiveDecryptedConfig(userId).block(Duration.ofSeconds(2));
            UserAiConfig d2 = service.getActiveDecryptedConfig(userId).block(Duration.ofSeconds(2));
            assertThat(d1).isNotNull();
            assertThat(d1.getApiKey()).isEqualTo(plainKey);
            assertThat(d2.getApiKey()).isEqualTo(plainKey);
            verify(mapper, times(1)).selectOne(any());

            // 验证缓存中的实体绝对不含明文 Key，仅存密文
            UserAiConfig cachedEntity = cacheClient.get("ai:config:active:" + userId, UserAiConfig.class)
                    .block(Duration.ofSeconds(2));
            assertThat(cachedEntity).isNotNull();
            assertThat(cachedEntity.getApiKey()).isEqualTo(cipherKey).doesNotContain(plainKey);

            // updateConfig 后缓存立即失效
            AiConfigRequest updateReq = new AiConfigRequest();
            updateReq.setConfigId(cfgId);
            updateReq.setName("Primary Updated");
            updateReq.setProvider("openai");
            updateReq.setBaseUrl("https://api.openai.com/v1");
            updateReq.setModel("gpt-4o");
            service.updateConfig(userId, updateReq).block(Duration.ofSeconds(2));

            assertThat(cacheClient.get("ai:config:active:" + userId, UserAiConfig.class)
                    .block(Duration.ofSeconds(2))).isNull();

            // 再次读取触发回源
            service.getActiveDecryptedConfig(userId).block(Duration.ofSeconds(2));
            verify(mapper, times(2)).selectOne(any());

            // switchConfig 同样失效缓存
            service.switchConfig(userId, cfgId, "gpt-4o").block(Duration.ofSeconds(2));
            assertThat(cacheClient.get("ai:config:active:" + userId, UserAiConfig.class)
                    .block(Duration.ofSeconds(2))).isNull();
        }

        @Test
        @DisplayName("EmbeddingConfigService、RerankerConfigService 与 KnowledgeService.getFrameworks 均正确缓存并失效")
        void embeddingRerankerAndFrameworksCaching() {
            UUID userId = UUID.randomUUID();
            UUID embId = UUID.randomUUID();
            UUID rrId = UUID.randomUUID();
            EncryptionService enc = new EncryptionService("test-aes-master-key-for-perf-32bytes!");
            ReactiveCacheClient cacheClient = new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper);

            // 1) EmbeddingConfigService
            UserEmbeddingConfigMapper embMapper = mock(UserEmbeddingConfigMapper.class);
            UserEmbeddingConfig embStored = new UserEmbeddingConfig();
            embStored.setId(embId);
            embStored.setUserId(userId);
            embStored.setApiKey(enc.encrypt("sk-emb-plain"));
            embStored.setModelName("text-embedding-3-small");
            embStored.setIsActive(true);
            when(embMapper.selectOne(any())).thenReturn(embStored);
            when(embMapper.selectById(embId)).thenReturn(embStored);

            EmbeddingConfigService embService = new EmbeddingConfigService(
                    embMapper, mock(EmbeddingService.class), mock(EmbeddingUsageService.class), enc, cacheClient);
            assertThat(embService.getActiveConfig(userId)).isNotNull();
            assertThat(embService.getActiveConfig(userId)).isNotNull();
            verify(embMapper, times(1)).selectOne(any());

            EmbeddingConfigRequest embReq = new EmbeddingConfigRequest();
            embReq.setConfigId(embId);
            embReq.setName("Updated");
            embReq.setBaseUrl("https://api.openai.com/v1");
            embReq.setModelName("text-embedding-3-large");
            embService.updateConfig(userId, embReq).block(Duration.ofSeconds(2));
            assertThat(cacheClient.get("emb:config:active:" + userId, UserEmbeddingConfig.class).block()).isNull();

            // 2) RerankerConfigService
            UserRerankerConfigMapper rrMapper = mock(UserRerankerConfigMapper.class);
            UserRerankerConfig rrStored = new UserRerankerConfig();
            rrStored.setId(rrId);
            rrStored.setUserId(userId);
            rrStored.setApiKey(enc.encrypt("sk-rerank-plain"));
            rrStored.setModel("Qwen/Qwen3-Reranker-0.6B");
            rrStored.setIsActive(true);
            when(rrMapper.selectOne(any())).thenReturn(rrStored);
            when(rrMapper.selectById(rrId)).thenReturn(rrStored);

            RerankerConfigService rrService = new RerankerConfigService(
                    rrMapper, mock(RerankerService.class), enc, cacheClient);
            assertThat(rrService.getActiveConfig(userId)).isNotNull();
            assertThat(rrService.getActiveConfig(userId)).isNotNull();
            verify(rrMapper, times(1)).selectOne(any());

            RerankerConfigRequest rrReq = new RerankerConfigRequest();
            rrReq.setConfigId(rrId);
            rrReq.setName("Updated RR");
            rrService.updateConfig(userId, rrReq).block(Duration.ofSeconds(2));
            assertThat(cacheClient.get("rerank:config:active:" + userId, UserRerankerConfig.class).block()).isNull();

            // 3) KnowledgeService.getFrameworks()
            FrameworkMapper fwMapper = mock(FrameworkMapper.class);
            Framework react = new Framework();
            react.setId(UUID.randomUUID());
            react.setName("React");
            react.setSlug("react");
            react.setCategory("frontend");
            when(fwMapper.selectList(any())).thenReturn(List.of(react));

            KnowledgeService ks = new KnowledgeService(
                    fwMapper, mock(KnowledgeLinkMapper.class), UnifiedTextPreprocessor.getSharedInstance(), cacheClient);
            assertThat(ks.getFrameworks().block(Duration.ofSeconds(2))).hasSize(1);
            assertThat(ks.getFrameworks().block(Duration.ofSeconds(2))).hasSize(1);
            verify(fwMapper, times(1)).selectList(any());
        }

        @Test
        @DisplayName("DemoSessionService.getSessionDetail 读取配置元数据零 AES 解密")
        void getSessionDetailSkipsAesDecryption() {
            UUID userId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            UUID cfgId = UUID.randomUUID();

            EncryptionService encSpy = spy(new EncryptionService("test-aes-master-key-for-perf-32bytes!"));
            UserAiConfigMapper aiMapper = mock(UserAiConfigMapper.class);
            UserAiConfig stored = new UserAiConfig();
            stored.setId(cfgId);
            stored.setUserId(userId);
            stored.setProvider("openai");
            stored.setApiKey(encSpy.encrypt("sk-never-decrypt-in-detail"));
            stored.setModel("gpt-4o-mini");
            stored.setModels(List.of("gpt-4o-mini", "gpt-4o"));
            stored.setMaxTokens(4096);
            stored.setIsActive(true);
            when(aiMapper.selectById(cfgId)).thenReturn(stored);
            reset(encSpy);

            AiConfigService realAiConfigService = new AiConfigService(
                    aiMapper, new AiProviderFactory(List.of()), encSpy,
                    new ReactiveCacheClient((ReactiveStringRedisTemplate) null, objectMapper));

            DemoSessionMapper sessionMapper = mock(DemoSessionMapper.class);
            DemoMessageMapper messageMapper = mock(DemoMessageMapper.class);
            DemoSession session = new DemoSession();
            session.setId(sessionId);
            session.setUserId(userId);
            session.setTitle("详情零解密测试");
            session.setAiConfigId(cfgId);
            session.setAiModel("gpt-4o");
            when(sessionMapper.selectById(sessionId)).thenReturn(session);
            when(messageMapper.selectList(any())).thenReturn(List.of());

            TokenCounterService tokenCounter = new TokenCounterService();
            DemoMessageService messageService = new DemoMessageService(messageMapper, sessionMapper, mock(DemoMapper.class), null);
            DemoSessionService sessionService = new DemoSessionService(
                    sessionMapper,
                    messageService,
                    mock(QueryRewriterService.class),
                    mock(DemoService.class),
                    mock(ReActAgent.class),
                    new ContextOrchestrator(tokenCounter),
                    realAiConfigService,
                    mock(FrameworkMapper.class),
                    mock(KnowledgeBaseMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), mock(KbService.class)),
                    mock(KbService.class),
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    null,
                    null,
                    mock(RagMetricMapper.class),
                    new LlmUsageService(mock(LlmUsageMapper.class)),
                    tokenCounter,
                    objectMapper);

            DemoSessionDetailResponse detail = sessionService.getSessionDetail(userId, sessionId)
                    .block(Duration.ofSeconds(3));

            assertThat(detail).isNotNull();
            assertThat(detail.getContextUsage()).isNotNull();
            assertThat(detail.getContextUsage().modelName()).isEqualTo("gpt-4o");
            // 关键断言：全程零次 AES 解密！
            verify(encSpy, never()).decrypt(any());
        }
    }

    // ==================== Item 7: Parallel Retrieval + Singleton WebClient ====================

    @Nested
    @DisplayName("7. KbService / WikiRetrievalService 词法与向量并行检索 + OpenAiCompatibleAdapter 单例 WebClient")
    class ParallelAndWebClientTests {

        @Test
        @DisplayName("KbService.searchKbVectorWithStats 在 semantic_cache 未命中后真正并行执行词法与向量检索")
        void kbServiceRunsLexicalAndVectorInParallel() {
            UUID userId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();

            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbDocumentMapper docMapper = mock(KbDocumentMapper.class);
            KbChunkMapper chunkMapper = mock(KbChunkMapper.class);
            EmbeddingService embeddingService = mock(EmbeddingService.class);
            EmbeddingConfigService embeddingConfigService = mock(EmbeddingConfigService.class);
            RerankerConfigService rerankerConfigService = mock(RerankerConfigService.class);
            EncryptionService encryptionService = mock(EncryptionService.class);

            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(kbId);
            kb.setUserId(userId);
            kb.setVersionHash("v-par");
            kb.setEmbeddingModel("text-embedding-3-small");
            when(kbMapper.selectById(kbId)).thenReturn(kb);

            UserEmbeddingConfig embCfg = new UserEmbeddingConfig();
            embCfg.setId(UUID.randomUUID());
            embCfg.setUserId(userId);
            embCfg.setBaseUrl("https://api.openai.com/v1");
            embCfg.setApiKey("cipher");
            embCfg.setModelName("text-embedding-3-small");
            when(embeddingConfigService.getActiveConfig(userId)).thenReturn(embCfg);
            when(rerankerConfigService.getActiveConfig(userId)).thenReturn(null);
            when(encryptionService.decrypt("cipher")).thenReturn("plain");
            when(embeddingService.resolveKbEmbeddingModel(any(), any())).thenReturn("text-embedding-3-small");
            when(embeddingService.embedQueryCached(anyString(), anyString(), anyString(), anyString(), anyInt()))
                    .thenReturn(new EmbeddingService.EmbeddingResult(List.of(new float[]{0.1f, 0.2f}), 0, true));

            // 双方必须同时到达 CountDownLatch(2) 才能放行，若为串行则会阻塞超时失败
            CountDownLatch bothEntered = new CountDownLatch(2);
            KbChunkSearchResult hit = new KbChunkSearchResult();
            hit.setId(UUID.randomUUID());
            hit.setContent("parallel hit");
            hit.setScore(0.88);
            hit.setVectorScore(0.88);

            when(chunkMapper.searchByAnchoredBm25(eq(kbId), any(), any(), anyInt(), anyInt())).thenAnswer(inv -> {
                bothEntered.countDown();
                assertThat(bothEntered.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(hit);
            });
            when(chunkMapper.searchByVector(eq(kbId), anyString(), anyInt())).thenAnswer(inv -> {
                bothEntered.countDown();
                assertThat(bothEntered.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(hit);
            });

            KbService kbService = buildMinimalKbService(kbMapper, docMapper, chunkMapper,
                    embeddingService, embeddingConfigService, rerankerConfigService, encryptionService);

            KbService.HybridSearchOutcome outcome = kbService
                    .searchKbVectorWithStats(userId, kbId, "Spring WebFlux parallel", 5)
                    .block(Duration.ofSeconds(4));

            assertThat(outcome).isNotNull();
            assertThat(outcome.embeddingConfigured()).isTrue();
            assertThat(outcome.bm25Count()).isEqualTo(1);
            assertThat(outcome.vectorCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("WikiRetrievalService.retrieveSources 真正并行执行 PG 词法检索与远程 Embedding+向量检索")
        void wikiRetrievalRunsLexicalAndVectorInParallel() {
            UUID userId = UUID.randomUUID();
            UUID entityId = UUID.randomUUID();

            WikiEntityMapper entityMapper = mock(WikiEntityMapper.class);
            EmbeddingConfigService embCfgSvc = mock(EmbeddingConfigService.class);
            EmbeddingService embSvc = mock(EmbeddingService.class);
            EncryptionService encSvc = mock(EncryptionService.class);

            UserEmbeddingConfig embCfg = new UserEmbeddingConfig();
            embCfg.setId(UUID.randomUUID());
            embCfg.setUserId(userId);
            embCfg.setBaseUrl("https://api.openai.com/v1");
            embCfg.setApiKey("cipher");
            embCfg.setModelName("text-embedding-3-small");
            when(embCfgSvc.getActiveConfig(userId)).thenReturn(embCfg);
            when(encSvc.decrypt("cipher")).thenReturn("plain");
            when(embSvc.embedQueryCached(anyString(), anyString(), anyString(), anyString(), anyInt()))
                    .thenReturn(new EmbeddingService.EmbeddingResult(List.of(new float[]{0.3f, 0.4f}), 0, true));

            CountDownLatch bothEntered = new CountDownLatch(2);
            WikiEntityMapper.WikiEntitySearchHit hit = new WikiEntityMapper.WikiEntitySearchHit();
            hit.setId(entityId);
            hit.setUserId(userId);
            hit.setName("WebFlux");
            hit.setType("framework");
            hit.setDescription("Reactive web stack");
            hit.setPagePath("entities/webflux.md");
            hit.setCompiledContent("# WebFlux\nReactive non-blocking web framework");
            hit.setScore(0.9);

            when(entityMapper.searchByLexical(eq(userId), anyString(), anyString(), eq(15))).thenAnswer(inv -> {
                bothEntered.countDown();
                assertThat(bothEntered.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(hit);
            });
            when(entityMapper.searchByVector(eq(userId), anyString(), eq(15))).thenAnswer(inv -> {
                bothEntered.countDown();
                assertThat(bothEntered.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(hit);
            });
            when(entityMapper.expandOneHopNeighbors(eq(userId), anyList(), eq(6))).thenReturn(List.of());

            WikiRetrievalService service = new WikiRetrievalService(
                    mock(WikiIndexMapper.class),
                    mock(WikiFileService.class),
                    new JiebaSegmenter(UnifiedTextPreprocessor.getSharedInstance()),
                    entityMapper,
                    mock(WikiEntitySourceMapper.class),
                    mock(KbSectionMapper.class),
                    embCfgSvc,
                    embSvc,
                    mock(EmbeddingUsageService.class),
                    encSvc,
                    new RrfRanker(),
                    UnifiedTextPreprocessor.getSharedInstance(),
                    null);

            WikiRetrievalService.WikiRetrievalOutcome outcome = service
                    .retrieveSources(userId, "WebFlux 响应式", 5)
                    .block(Duration.ofSeconds(4));

            assertThat(outcome).isNotNull();
            assertThat(outcome.sources()).hasSize(1);
            assertThat(outcome.sources().get(0).title()).isEqualTo("WebFlux");
        }

        @Test
        @DisplayName("OpenAiCompatibleAdapter 持有复用单例 WebClient 实例")
        void openAiCompatibleAdapterHoldsSingletonWebClient() throws Exception {
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(new OutboundUrlValidator("127.0.0.1"));
            Field webClientField = OpenAiCompatibleAdapter.class.getDeclaredField("webClient");
            webClientField.setAccessible(true);
            Object instance = webClientField.get(adapter);
            assertThat(instance).isInstanceOf(WebClient.class);
        }
    }

    // ==================== Item 8: Minimal Projections, SQL GROUP BY & Batch Reindex ====================

    @Nested
    @DisplayName("8. DemoService/SkillService 列投影、SQL 周统计聚合与 KbService.reindexBm25 分批更新")
    class Item8PerfTests {

        @Test
        @DisplayName("DemoService.getRagMetrics 仅投影 id/title，不再调用 selectBatchIds 拉取大正文")
        @SuppressWarnings("unchecked")
        void getRagMetricsProjectsIdAndTitleOnly() {
            UUID userId = UUID.randomUUID();
            UUID demoId = UUID.randomUUID();

            RagMetricMapper ragMetricMapper = mock(RagMetricMapper.class);
            DemoMapper demoMapper = mock(DemoMapper.class);

            RagMetric m = new RagMetric();
            m.setDemoId(demoId);
            m.setUserId(userId);
            m.setRagUsed(true);
            m.setCreatedAt(Instant.now());
            when(ragMetricMapper.selectList(any())).thenReturn(List.of(m));

            Demo d = new Demo();
            d.setId(demoId);
            d.setTitle("精简标题");
            when(demoMapper.selectList(any())).thenReturn(List.of(d));

            DemoService demoService = new DemoService(
                    mock(ReActAgent.class),
                    mock(UserAiConfigMapper.class),
                    mock(AiConfigService.class),
                    demoMapper,
                    mock(FrameworkMapper.class),
                    new DemoToolProvider(mock(KnowledgeService.class), mock(KbService.class)),
                    mock(KbService.class),
                    ragMetricMapper,
                    mock(WikiRetrievalService.class),
                    mock(SkillService.class),
                    new JiebaSegmenter(),
                    objectMapper,
                    new LlmUsageService(mock(LlmUsageMapper.class)),
                    new TokenCounterService());

            List<RagMetricResponse> res = demoService.getRagMetrics(userId);
            assertThat(res).hasSize(1);
            assertThat(res.get(0).getDemoTitle()).isEqualTo("精简标题");
            verify(demoMapper, never()).selectBatchIds(any());

            ArgumentCaptor<LambdaQueryWrapper<Demo>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(demoMapper).selectList(captor.capture());
            assertThat(captor.getValue().getSqlSelect())
                    .isEqualTo("id,title");
        }

        @Test
        @DisplayName("SkillService.getUserSkills 列表投影排除 exported_content 大文本列")
        @SuppressWarnings("unchecked")
        void skillServiceExcludesExportedContentInList() {
            UUID userId = UUID.randomUUID();
            SkillMapper skillMapper = mock(SkillMapper.class);
            SkillStepService stepService = mock(SkillStepService.class);
            Page<Skill> page = new Page<>(1, 10);
            page.setRecords(List.of());
            when(skillMapper.selectPage(any(Page.class), any(LambdaQueryWrapper.class))).thenReturn(page);

            SkillService service = new SkillService(skillMapper, stepService);
            service.getUserSkills(userId, null, null, 1, 10).block(Duration.ofSeconds(2));

            ArgumentCaptor<LambdaQueryWrapper<Skill>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(skillMapper).selectPage(any(Page.class), captor.capture());
            assertThat(captor.getValue().getSqlSelect())
                    .contains("id", "name", "version")
                    .doesNotContain("exported_content");
        }

        @Test
        @DisplayName("EmbeddingUsageService.getWeeklyUsage 推送按自然日 SQL GROUP BY 聚合")
        void embeddingUsageUsesSqlGroupBy() {
            UUID userId = UUID.randomUUID();
            EmbeddingUsageMapper mapper = mock(EmbeddingUsageMapper.class);
            String today = Instant.now().atZone(ZoneId.systemDefault()).toLocalDate().toString();

            EmbeddingUsageMapper.DailyEmbeddingAggregate row = new EmbeddingUsageMapper.DailyEmbeddingAggregate();
            row.setDate(today);
            row.setTokens(888L);
            when(mapper.sumUserDailyTokens(eq(userId), any(Instant.class), anyString())).thenReturn(List.of(row));

            EmbeddingUsageService service = new EmbeddingUsageService(mapper);
            List<AiConfigResponse.TokenUsage> weekly = service.getWeeklyUsage(userId);

            assertThat(weekly).hasSize(7);
            assertThat(weekly.stream().mapToLong(AiConfigResponse.TokenUsage::getTokens).sum()).isEqualTo(888L);
            verify(mapper, times(1)).sumUserDailyTokens(eq(userId), any(Instant.class), anyString());
            verify(mapper, never()).selectList(any());
        }

        @Test
        @DisplayName("KbService.reindexBm25 分批调用 updateWeightedTsvBatch 替代逐行 UPDATE")
        void reindexBm25BatchesTsvUpdates() {
            UUID userId = UUID.randomUUID();
            UUID kbId = UUID.randomUUID();
            UUID docId = UUID.randomUUID();

            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbDocumentMapper docMapper = mock(KbDocumentMapper.class);
            KbChunkMapper chunkMapper = mock(KbChunkMapper.class);

            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(kbId);
            kb.setUserId(userId);
            when(kbMapper.selectById(kbId)).thenReturn(kb);

            KbDocument doc = new KbDocument();
            doc.setId(docId);
            doc.setFilename("guide.md");
            when(docMapper.selectList(any())).thenReturn(List.of(doc));

            List<KbChunk> chunks = new ArrayList<>();
            for (int i = 0; i < 65; i++) {
                KbChunk c = new KbChunk();
                c.setId(UUID.randomUUID());
                c.setDocId(docId);
                c.setHeadingPath("Guide > Section " + i);
                c.setContent("Spring WebFlux batch update content " + i);
                chunks.add(c);
            }
            when(chunkMapper.selectList(any())).thenReturn(chunks);

            KbService kbService = buildMinimalKbService(kbMapper, docMapper, chunkMapper,
                    mock(EmbeddingService.class), mock(EmbeddingConfigService.class),
                    mock(RerankerConfigService.class), mock(EncryptionService.class));

            Integer count = kbService.reindexBm25(userId, kbId).block(Duration.ofSeconds(3));

            assertThat(count).isEqualTo(65);
            // 65 条按每批 50 条分为 2 批（50 + 15），零逐行 updateWeightedTsvById 调用
            verify(chunkMapper, times(2)).updateWeightedTsvBatch(anyList());
            verify(chunkMapper, never()).updateWeightedTsvById(any(), any(), any(), any());

            String sql = KbChunkMapper.UpdateWeightedTsvBatchProvider.provide(List.of(
                    new KbChunkMapper.WeightedTsvUpdate(UUID.randomUUID(), "a", "b", "c")));
            assertThat(sql)
                    .contains("UPDATE kb_chunks AS c SET tsv")
                    .contains("FROM (VALUES")
                    .contains("::uuid")
                    .contains("::text");
        }
    }

    private KbService buildMinimalKbService(
            KnowledgeBaseMapper kbMapper,
            KbDocumentMapper docMapper,
            KbChunkMapper chunkMapper,
            EmbeddingService embeddingService,
            EmbeddingConfigService embeddingConfigService,
            RerankerConfigService rerankerConfigService,
            EncryptionService encryptionService) {
        return new KbService(
                kbMapper,
                docMapper,
                mock(FileParserService.class),
                embeddingService,
                embeddingConfigService,
                mock(EmbeddingUsageService.class),
                chunkMapper,
                new MarkdownChunker(),
                mock(RawFileStorageService.class),
                new JiebaSegmenter(UnifiedTextPreprocessor.getSharedInstance()),
                new RrfRanker(),
                mock(RerankerService.class),
                rerankerConfigService,
                encryptionService);
    }
}
