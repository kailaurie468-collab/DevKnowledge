package com.devknowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.controller.WikiController;
import com.devknowledge.mapper.*;
import com.devknowledge.model.*;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("WikiSingleSourceTest - PG 单主 Wiki、410 禁直传、显式编译、行锁合并、删文前置置 stale 与 1-Hop 图谱回查")
class WikiSingleSourceTest {

    private WikiDocumentMapper wikiDocumentMapper;
    private WikiEntityMapper wikiEntityMapper;
    private WikiRelationMapper wikiRelationMapper;
    private WikiIndexMapper wikiIndexMapper;
    private WikiEntitySourceMapper wikiEntitySourceMapper;
    private KbSectionMapper kbSectionMapper;
    private KbDocumentMapper kbDocumentMapper;
    private KnowledgeBaseMapper knowledgeBaseMapper;
    private WikiFileService wikiFileService;
    private WikiLlmService wikiLlmService;
    private WikiGraphService wikiGraphService;
    private WikiIngestService wikiIngestService;
    private WikiRetrievalService wikiRetrievalService;
    private WikiController wikiController;

    private UUID userId;
    private UUID attackerId;
    private UUID kbId;
    private UUID kbDocId;

    @BeforeAll
    static void initMyBatisMetadata() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(cfg, "");
        TableInfoHelper.initTableInfo(assistant, WikiDocument.class);
        TableInfoHelper.initTableInfo(assistant, KbDocument.class);
    }

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        attackerId = UUID.randomUUID();
        kbId = UUID.randomUUID();
        kbDocId = UUID.randomUUID();

        wikiDocumentMapper = mock(WikiDocumentMapper.class);
        wikiEntityMapper = mock(WikiEntityMapper.class);
        wikiRelationMapper = mock(WikiRelationMapper.class);
        wikiIndexMapper = mock(WikiIndexMapper.class);
        wikiEntitySourceMapper = mock(WikiEntitySourceMapper.class);
        kbSectionMapper = mock(KbSectionMapper.class);
        kbDocumentMapper = mock(KbDocumentMapper.class);
        knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);
        wikiFileService = mock(WikiFileService.class);
        wikiLlmService = mock(WikiLlmService.class);

        wikiGraphService = new WikiGraphService(wikiEntityMapper, wikiRelationMapper, wikiIndexMapper);
        wikiIngestService = new WikiIngestService(
                wikiDocumentMapper,
                wikiEntityMapper,
                wikiRelationMapper,
                wikiIndexMapper,
                wikiFileService,
                wikiLlmService,
                mock(FileParserService.class),
                wikiEntitySourceMapper,
                kbSectionMapper,
                null,
                null,
                null,
                null,
                UnifiedTextPreprocessor.getSharedInstance(),
                new TokenCounterService(),
                null);

        wikiRetrievalService = new WikiRetrievalService(
                wikiIndexMapper,
                wikiFileService,
                new JiebaSegmenter(UnifiedTextPreprocessor.getSharedInstance()),
                wikiEntityMapper,
                wikiEntitySourceMapper,
                kbSectionMapper,
                null,
                null,
                null,
                null,
                new RrfRanker(),
                UnifiedTextPreprocessor.getSharedInstance(),
                null);

        wikiController = new WikiController(
                wikiIngestService,
                wikiFileService,
                wikiGraphService,
                wikiLlmService,
                wikiEntityMapper,
                wikiDocumentMapper,
                kbDocumentMapper,
                knowledgeBaseMapper);
    }

    private WebTestClient bindClientAs(UUID currentUser) {
        return WebTestClient.bindToController(wikiController)
                .controllerAdvice(new GlobalExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                new UsernamePasswordAuthenticationToken(currentUser, null, Collections.emptyList()))))
                .build();
    }

    @Nested
    @DisplayName("1. 禁用独立上传 (410) 与显式 KB 编译端点 (含 dryRun Token 预估防静默扣费)")
    class ControllerContractTests {

        @Test
        @DisplayName("POST /api/wiki/upload 与 /upload-vault 返回 410 Gone 并提示先上传知识库再显式编译")
        void standaloneUploadReturns410Gone() {
            WebTestClient client = bindClientAs(userId);

            client.post()
                    .uri("/api/wiki/upload")
                    .exchange()
                    .expectStatus().isEqualTo(410)
                    .expectBody()
                    .jsonPath("$.status").isEqualTo("deprecated")
                    .jsonPath("$.message").value((String msg) ->
                            assertThat(msg).contains("知识库").contains("/api/wiki/compile/"));

            client.post()
                    .uri("/api/wiki/upload-vault")
                    .exchange()
                    .expectStatus().isEqualTo(410);

            verify(wikiFileService, never()).writePage(any(), anyString(), anyString());
            verify(wikiLlmService, never()).analyzeEntities(any(), anyString(), anyString());
        }

        @Test
        @DisplayName("POST /api/wiki/compile/{kbDocId}?dryRun=true 返回预估 Token 且零 LLM 调用；跨用户返回 403")
        void compileSupportsDryRunTokenEstimationAndBlocksCrossUser() {
            KnowledgeBase ownedKb = new KnowledgeBase();
            ownedKb.setId(kbId);
            ownedKb.setUserId(userId);
            when(knowledgeBaseMapper.selectById(kbId)).thenReturn(ownedKb);

            KbDocument readyDoc = new KbDocument();
            readyDoc.setId(kbDocId);
            readyDoc.setKbId(kbId);
            readyDoc.setFilename("saved-state.md");
            readyDoc.setStatus("ready");
            readyDoc.setContent("# SavedStateHandle\n进程重建状态恢复完整教程与代码示例。");
            when(kbDocumentMapper.selectById(kbDocId)).thenReturn(readyDoc);

            // 1) dryRun=true -> 仅计算 Token 预估，绝不触发 LLM 扣费
            bindClientAs(userId)
                    .post()
                    .uri("/api/wiki/compile/" + kbDocId + "?dryRun=true")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.status").isEqualTo("estimated")
                    .jsonPath("$.estimatedTokens").value((Integer tokens) -> assertThat(tokens).isGreaterThan(200));
            verify(wikiLlmService, never()).analyzeEntities(any(), anyString(), anyString());

            // 2) 跨用户访问他人 kbDocId -> 403 Forbidden
            bindClientAs(attackerId)
                    .post()
                    .uri("/api/wiki/compile/" + kbDocId)
                    .exchange()
                    .expectStatus().isForbidden();
        }
    }

    @Nested
    @DisplayName("2. PG 单主行锁合并、废除 wiki_vault 双写、懒回读一次旧 vault 与状态只显不藏")
    class PgSingleMasterAndLazyVaultTests {

        @Test
        @DisplayName("compileFromKbDocument 零本地 wiki_vault 写入，执行 SELECT FOR UPDATE 行锁更新 compiled_content/status/version_tag 与 wiki_entity_sources")
        void compilesIntoPgSingleMasterWithRowLockAndZeroVaultDualWrite() {
            KbSection sec = new KbSection();
            sec.setId(UUID.randomUUID());
            sec.setDocId(kbDocId);
            sec.setKbId(kbId);
            sec.setNodeId("sec-1");
            sec.setTitle("SavedStateHandle");
            sec.setHeadingPath("saved-state.md > SavedStateHandle");
            sec.setContent("SavedStateHandle 完整章节内容");
            when(kbSectionMapper.selectByDocIdOrderBySectionOrder(kbDocId)).thenReturn(List.of(sec));

            WikiLlmService.EntityInfo e1 = new WikiLlmService.EntityInfo();
            e1.setName("SavedStateHandle");
            e1.setType("api");
            e1.setDescription("React 19 / Android v2 状态恢复句柄");

            WikiLlmService.EntityInfo e2 = new WikiLlmService.EntityInfo();
            e2.setName("LegacyState");
            e2.setType("api");
            e2.setDescription("旧方案（@Deprecated 已废弃）");

            WikiLlmService.RelationInfo rel = new WikiLlmService.RelationInfo();
            rel.setSource("SavedStateHandle");
            rel.setTarget("LegacyState");
            rel.setRelation("contradicts");
            rel.setDescription("新旧状态持久化方案存在冲突");
            rel.setStrength(0.9);

            WikiLlmService.AnalysisResult analysis = new WikiLlmService.AnalysisResult();
            analysis.setSummary("状态管理综述");
            analysis.setEntities(List.of(e1, e2));
            analysis.setRelations(List.of(rel));
            when(wikiLlmService.analyzeEntities(eq(userId), anyString(), eq("saved-state.md")))
                    .thenReturn(Mono.just(analysis));

            UUID existingId = UUID.randomUUID();
            WikiEntity lockedRow = new WikiEntity();
            lockedRow.setId(existingId);
            lockedRow.setUserId(userId);
            lockedRow.setName("SavedStateHandle");
            lockedRow.setNormalizedName("savedstatehandle");
            lockedRow.setPagePath("entities/savedstatehandle.md");
            lockedRow.setVersionTag("v1");
            lockedRow.setStatus("active");
            when(wikiEntityMapper.selectByUserAndNormalizedName(userId, "savedstatehandle")).thenReturn(lockedRow);
            when(wikiEntityMapper.selectByUserAndNormalizedNameForUpdate(userId, "savedstatehandle")).thenReturn(lockedRow);
            when(wikiEntityMapper.updateCompiledEntityById(
                    eq(existingId), anyString(), anyString(), anyString(), any(), anyString(),
                    anyString(), eq("conflicting"), eq(false), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(1);
            when(wikiEntityMapper.upsertCompiledEntity(
                    any(), eq(userId), eq("LegacyState"), eq("legacystate"), anyString(), anyString(),
                    anyString(), any(), anyString(), anyString(), anyString(), eq(false),
                    anyString(), anyString(), anyString(), any(), any(), any()))
                    .thenReturn(1);

            KbDocument readyDoc = new KbDocument();
            readyDoc.setId(kbDocId);
            readyDoc.setKbId(kbId);
            readyDoc.setFilename("saved-state.md");
            readyDoc.setStatus("ready");
            readyDoc.setContent("# SavedStateHandle\n内容详情");

            WikiIngestService.CompileOutcome outcome = wikiIngestService
                    .compileFromKbDocument(userId, readyDoc)
                    .block(Duration.ofSeconds(3));

            assertThat(outcome).isNotNull();
            assertThat(outcome.entityCount()).isEqualTo(2);
            assertThat(outcome.relationCount()).isEqualTo(1);

            // 1) 严禁写本地 wiki_vault！
            verify(wikiFileService, never()).initUserVault(any());
            verify(wikiFileService, never()).writePage(any(), anyString(), anyString());

            // 2) 验证行锁 SELECT ... FOR UPDATE 与冲突态 conflicting、血缘绑定 section_id 写入
            verify(wikiEntityMapper).selectByUserAndNormalizedNameForUpdate(userId, "savedstatehandle");
            verify(wikiEntityMapper).selectByUserAndNormalizedNameForUpdate(userId, "legacystate");
            verify(wikiEntitySourceMapper).upsert(existingId, kbDocId, sec.getId());
        }

        @Test
        @DisplayName("readCompiledPage 优先直读 PG compiled_content；为空时懒回读一次旧 wiki_vault 并回写 PG")
        void lazyReadsOldVaultOnceWhenCompiledContentIsBlank() {
            UUID legacyEntityId = UUID.randomUUID();
            WikiEntity emptyEntity = new WikiEntity();
            emptyEntity.setId(legacyEntityId);
            emptyEntity.setUserId(userId);
            emptyEntity.setName("zustand");
            emptyEntity.setPagePath("entities/zustand.md");
            emptyEntity.setCompiledContent(""); // 历史未编译空值

            when(wikiEntityMapper.selectByUserAndPagePath(userId, "entities/zustand.md")).thenReturn(emptyEntity);
            when(wikiFileService.readPage(userId, "entities/zustand.md"))
                    .thenReturn(Mono.just("# Zustand 旧镜像内容\n轻量状态库"));

            String page = wikiIngestService.readCompiledPage(userId, "entities/zustand.md")
                    .block(Duration.ofSeconds(2));

            assertThat(page).contains("Zustand 旧镜像内容");
            verify(wikiFileService, times(1)).readPage(userId, "entities/zustand.md");
            verify(wikiEntityMapper).updateLazyBackfilledContent(
                    eq(legacyEntityId), contains("Zustand 旧镜像内容"), anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("B5：compileFromKbDocument 前置校验 AI 配置避免 402/403/503 留下 processing 脏记录，并透传状态异常不吞成 200")
        void compilePrechecksAiConfigAndPropagatesStatusExceptionsWithoutDirtyRecord() {
            AiConfigService mockAiConfig = mock(AiConfigService.class);
            wikiIngestService.setAiConfigService(mockAiConfig);

            KbDocument readyDoc = new KbDocument();
            readyDoc.setId(kbDocId);
            readyDoc.setKbId(kbId);
            readyDoc.setFilename("quota-check.md");
            readyDoc.setStatus("ready");
            readyDoc.setContent("# Test\n内容详情");

            // 1. 前置校验返回 402 -> 不插入 wiki_documents(processing) 且直接透传 402
            when(mockAiConfig.getActiveDecryptedConfig(userId))
                    .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "官方赠送额度已用完")));
            assertThatThrownBy(() -> wikiIngestService.compileFromKbDocument(userId, readyDoc).block(Duration.ofSeconds(2)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.PAYMENT_REQUIRED));
            verify(wikiDocumentMapper, never()).insert(any(WikiDocument.class));
            verify(wikiLlmService, never()).analyzeEntities(any(), anyString(), anyString());

            // 2. 前置通过但 LLM 调用期间触发 429 -> 清理瞬态 processing 记录并透传 429（不吞成 200）
            UserAiConfig cfg = new UserAiConfig();
            cfg.setProvider("openai");
            cfg.setModel("gpt-4o-mini");
            when(mockAiConfig.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(cfg));
            when(wikiLlmService.analyzeEntities(eq(userId), anyString(), eq("quota-check.md")))
                    .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "并发请求已达上限")));

            assertThatThrownBy(() -> wikiIngestService.compileFromKbDocument(userId, readyDoc).block(Duration.ofSeconds(2)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
            verify(wikiDocumentMapper, times(1)).insert(any(WikiDocument.class));
            verify(wikiDocumentMapper, times(1)).deleteById(any(UUID.class));
        }
    }

    @Nested
    @DisplayName("3. KbService.deleteDocument 与 deleteKb 级联删除前必先置 wiki_entities.stale = TRUE")
    class StalePropagationOrderingTests {

        @Test
        @DisplayName("deleteDocument 与 deleteKb 均严格在删除 kb_documents / knowledge_bases 之前调用 markEntitiesStale*")
        void marksWikiEntitiesStaleStrictlyBeforeDeletingKbDocOrKb() {
            KbChunkMapper chunkMapper = mock(KbChunkMapper.class);
            KbService kbService = new KbService(
                    knowledgeBaseMapper,
                    kbDocumentMapper,
                    mock(FileParserService.class),
                    mock(EmbeddingService.class),
                    mock(EmbeddingConfigService.class),
                    mock(EmbeddingUsageService.class),
                    chunkMapper,
                    new MarkdownChunker(),
                    mock(RawFileStorageService.class),
                    new JiebaSegmenter(),
                    new RrfRanker(),
                    mock(RerankerService.class),
                    mock(RerankerConfigService.class),
                    mock(EncryptionService.class));
            kbService.setWikiEntitySourceMapper(wikiEntitySourceMapper);
            kbService.setSectionMapper(kbSectionMapper);

            KnowledgeBase ownedKb = new KnowledgeBase();
            ownedKb.setId(kbId);
            ownedKb.setUserId(userId);
            KbDocument doc = new KbDocument();
            doc.setId(kbDocId);
            doc.setKbId(kbId);

            when(knowledgeBaseMapper.selectById(kbId)).thenReturn(ownedKb);
            when(kbDocumentMapper.selectById(kbDocId)).thenReturn(doc);

            // 1) deleteDocument 时序校验：markEntitiesStaleByKbDocId -> delete chunks -> delete sections -> delete doc
            kbService.deleteDocument(kbDocId, userId).block(Duration.ofSeconds(2));
            InOrder docDeleteOrder = inOrder(wikiEntitySourceMapper, chunkMapper, kbSectionMapper, kbDocumentMapper);
            docDeleteOrder.verify(wikiEntitySourceMapper).markEntitiesStaleByKbDocId(kbDocId);
            docDeleteOrder.verify(chunkMapper).delete(any());
            docDeleteOrder.verify(kbSectionMapper).deleteByDocId(kbDocId);
            docDeleteOrder.verify(kbDocumentMapper).deleteById(kbDocId);

            // 2) deleteKb 时序校验：markEntitiesStaleByKbId -> kbMapper.deleteById
            kbService.deleteKb(kbId, userId).block(Duration.ofSeconds(2));
            InOrder kbDeleteOrder = inOrder(wikiEntitySourceMapper, knowledgeBaseMapper);
            kbDeleteOrder.verify(wikiEntitySourceMapper).markEntitiesStaleByKbId(kbId);
            kbDeleteOrder.verify(knowledgeBaseMapper).deleteById(kbId);
        }
    }

    @Nested
    @DisplayName("4. WikiRetrievalService - PG 词法+向量 RRF Top-3 种子 + 单 SQL 1-Hop Top-6 扩展 + 回查 kb_sections")
    class HybridOneHopGraphRetrievalTests {

        @Test
        @DisplayName("RRF 选出 Top-3 种子后单 SQL 扩展 1-Hop 邻居并批量回查 kb_sections 原始父章节，且显式展示 conflicting/stale 警示")
        void retrievesRrfSeedsExpandsOneHopAndFetchesKbSections() {
            UUID seedId = UUID.randomUUID();
            UUID neighborId = UUID.randomUUID();
            UUID sectionId = UUID.randomUUID();

            WikiEntityMapper.WikiEntitySearchHit seedHit = new WikiEntityMapper.WikiEntitySearchHit();
            seedHit.setId(seedId);
            seedHit.setUserId(userId);
            seedHit.setName("ViewModel");
            seedHit.setType("concept");
            seedHit.setDescription("页面状态持有者");
            seedHit.setPagePath("entities/viewmodel.md");
            seedHit.setCompiledContent("# ViewModel\n负责管理 UI 相关状态。");
            seedHit.setVersionTag("v2");
            seedHit.setStatus("active");
            seedHit.setStale(false);
            seedHit.setScore(1.65);

            when(wikiEntityMapper.searchByLexical(eq(userId), anyString(), anyString(), eq(15)))
                    .thenReturn(List.of(seedHit));

            WikiEntityMapper.WikiNeighborHit hopHit = new WikiEntityMapper.WikiNeighborHit();
            hopHit.setId(neighborId);
            hopHit.setSeedId(seedId);
            hopHit.setName("SavedStateHandle");
            hopHit.setType("api");
            hopHit.setDescription("进程杀死状态恢复句柄");
            hopHit.setPagePath("entities/savedstatehandle.md");
            hopHit.setCompiledContent("# SavedStateHandle\n支持键值对与 StateFlow 持久化。");
            hopHit.setVersionTag("v2");
            hopHit.setStatus("conflicting");
            hopHit.setStale(true);
            hopHit.setRelation("uses");
            hopHit.setRelationDescription("ViewModel 通过构造器注入 SavedStateHandle");
            hopHit.setStrength(0.92);

            when(wikiEntityMapper.expandOneHopNeighbors(eq(userId), eq(List.of(seedId)), eq(6)))
                    .thenReturn(List.of(hopHit));

            WikiEntitySource sourceLink = new WikiEntitySource();
            sourceLink.setEntityId(seedId);
            sourceLink.setKbDocId(kbDocId);
            sourceLink.setSectionId(sectionId);
            when(wikiEntitySourceMapper.selectByEntityIds(List.of(seedId, neighborId)))
                    .thenReturn(List.of(sourceLink));

            KbSection parentSection = new KbSection();
            parentSection.setId(sectionId);
            parentSection.setHeadingPath("android-viewmodel.md > ViewModel 生命周期");
            parentSection.setContent("当配置旋转发生时，ViewModel 实例在 ViewModelStore 中保留，不会随 Activity 销毁。");
            when(kbSectionMapper.selectByIds(List.of(sectionId))).thenReturn(List.of(parentSection));

            WikiRetrievalService.WikiRetrievalOutcome outcome = wikiRetrievalService
                    .retrieveSources(userId, "ViewModel 状态管理", 5)
                    .block(Duration.ofSeconds(2));

            assertThat(outcome).isNotNull();
            assertThat(outcome.isEmpty()).isFalse();
            assertThat(outcome.sources()).hasSize(2);
            assertThat(outcome.sources().get(0).title()).isEqualTo("ViewModel");
            assertThat(outcome.sources().get(1).title()).isEqualTo("SavedStateHandle");

            assertThat(outcome.contextText())
                    .contains("1-Hop 图谱关联: ViewModel --[uses]--> SavedStateHandle")
                    .contains("[状态警示: conflicting]")
                    .contains("[源文档状态: stale]")
                    .contains("关联知识库原始父章节依据（android-viewmodel.md > ViewModel 生命周期）")
                    .contains("ViewModelStore 中保留");
        }
    }
}
