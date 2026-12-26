package com.devknowledge.service.search;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.LinkSearchResult;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.KbChunkMapper;
import com.devknowledge.mapper.KbDocumentMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.mapper.KnowledgeLinkMapper;
import com.devknowledge.model.Framework;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.EmbeddingConfigService;
import com.devknowledge.service.EmbeddingService;
import com.devknowledge.service.EmbeddingUsageService;
import com.devknowledge.service.FileParserService;
import com.devknowledge.service.JiebaSegmenter;
import com.devknowledge.service.KbService;
import com.devknowledge.service.KnowledgeService;
import com.devknowledge.service.MarkdownChunker;
import com.devknowledge.service.RawFileStorageService;
import com.devknowledge.service.RerankerConfigService;
import com.devknowledge.service.RerankerService;
import com.devknowledge.service.RrfRanker;
import com.devknowledge.service.WikiRetrievalService;
import com.devknowledge.service.ai.AiFunction;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.ToolHandler;
import com.devknowledge.service.search.UnifiedRetrievalService.ConfidenceLevel;
import com.devknowledge.service.search.UnifiedRetrievalService.RetrievalMode;
import com.devknowledge.service.search.UnifiedRetrievalService.UnifiedRetrievalOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("UnifiedRetrievalService + 双通道词法检索 + DemoToolProvider 知识链接工具单测")
class UnifiedRetrievalServiceTest {

    private KbService kbService;
    private WikiRetrievalService wikiRetrievalService;
    private KnowledgeService knowledgeService;
    private UnifiedTextPreprocessor preprocessor;
    private UnifiedRetrievalService retrievalService;

    private UUID userId;
    private UUID kbId;

    @BeforeEach
    void setUp() {
        kbService = mock(KbService.class);
        wikiRetrievalService = mock(WikiRetrievalService.class);
        knowledgeService = mock(KnowledgeService.class);
        preprocessor = UnifiedTextPreprocessor.getSharedInstance();
        retrievalService = new UnifiedRetrievalService(
                kbService, wikiRetrievalService, knowledgeService, preprocessor);

        userId = UUID.randomUUID();
        kbId = UUID.randomUUID();
    }

    // ==================== 1. RetrievalMode 路由解析与四大范式 ====================

    @Nested
    @DisplayName("kb_rag / wiki_graph / exact_search / hybrid_auto 网关路由")
    class GatewayRoutingTests {

        @Test
        @DisplayName("RetrievalMode.fromString 正确解析标准模式名与历史兼容别名")
        void resolvesRetrievalModeAliases() {
            assertThat(RetrievalMode.fromString("kb_rag", null)).isEqualTo(RetrievalMode.KB_RAG);
            assertThat(RetrievalMode.fromString("rag", null)).isEqualTo(RetrievalMode.KB_RAG);
            assertThat(RetrievalMode.fromString("wiki_graph", null)).isEqualTo(RetrievalMode.WIKI_GRAPH);
            assertThat(RetrievalMode.fromString("wiki", null)).isEqualTo(RetrievalMode.WIKI_GRAPH);
            assertThat(RetrievalMode.fromString("exact_search", null)).isEqualTo(RetrievalMode.EXACT_SEARCH);
            assertThat(RetrievalMode.fromString("links", null)).isEqualTo(RetrievalMode.EXACT_SEARCH);
            assertThat(RetrievalMode.fromString("hybrid_auto", null)).isEqualTo(RetrievalMode.HYBRID_AUTO);
            assertThat(RetrievalMode.fromString("auto", null)).isEqualTo(RetrievalMode.HYBRID_AUTO);
            assertThat(RetrievalMode.fromString("none", kbId)).isEqualTo(RetrievalMode.NONE);
            assertThat(RetrievalMode.fromString(null, kbId)).isEqualTo(RetrievalMode.KB_RAG);
            assertThat(RetrievalMode.fromString(null, null)).isEqualTo(RetrievalMode.NONE);
        }

        @Test
        @DisplayName("kb_rag 高置信命中时返回 <reference_data> 隔离上下文、HIGH 置信度与 0 额外推荐工具轮次")
        void kbRagHighConfidenceOutcome() {
            KbChunkSearchResult chunk = new KbChunkSearchResult();
            chunk.setId(UUID.randomUUID());
            chunk.setDocId(UUID.randomUUID());
            chunk.setFilename("android-jetpack-viewmodel.md");
            chunk.setChunkIndex(4);
            chunk.setContent("使用 InstantTaskExecutorRule 让 LiveData 同步执行");
            chunk.setScore(0.84);

            when(kbService.searchKbVectorWithStats(userId, kbId, "InstantTaskExecutorRule 作用", 5))
                    .thenReturn(Mono.just(new KbService.HybridSearchOutcome(List.of(chunk), 8, 12, 1, true)));

            UnifiedRetrievalOutcome outcome = retrievalService
                    .retrieve("kb_rag", userId, kbId, "InstantTaskExecutorRule 作用", 5)
                    .block(Duration.ofSeconds(2));

            assertThat(outcome).isNotNull();
            assertThat(outcome.mode()).isEqualTo(RetrievalMode.KB_RAG);
            assertThat(outcome.items()).hasSize(1);
            assertThat(outcome.confidenceLevel()).isEqualTo(ConfidenceLevel.HIGH);
            assertThat(outcome.recommendedToolRounds()).isZero();
            assertThat(outcome.bm25Count()).isEqualTo(8);
            assertThat(outcome.vectorCount()).isEqualTo(12);
            assertThat(outcome.rerankUsed()).isTrue();
            assertThat(outcome.formattedContext())
                    .contains("<reference_data source=\"knowledge_base\">")
                    .contains("InstantTaskExecutorRule")
                    .contains("</reference_data>");
        }

        @Test
        @DisplayName("kb_rag 跨用户 kbId 越权时严格透传 AccessDeniedException（403），绝不静默吞没")
        void kbRagPropagatesAccessDeniedException() {
            UUID otherKbId = UUID.randomUUID();
            when(kbService.searchKbVectorWithStats(eq(userId), eq(otherKbId), anyString(), anyInt()))
                    .thenReturn(Mono.error(new AccessDeniedException("知识库不存在或无权访问")));

            assertThatThrownBy(() -> retrievalService
                    .retrieve("kb_rag", userId, otherKbId, "secret", 5)
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("wiki_graph 路由调用 WikiRetrievalService 并封装 wiki 来源与 <reference_data> 边界")
        void wikiGraphRouteReturnsWikiSources() {
            WikiRetrievalService.WikiSourceItem src = new WikiRetrievalService.WikiSourceItem(
                    "Zustand 状态管理",
                    "entities/zustand.md",
                    "entity",
                    "轻量级无模板代码的 React 状态库",
                    0.48
            );
            WikiRetrievalService.WikiRetrievalOutcome wikiOut =
                    new WikiRetrievalService.WikiRetrievalOutcome("## Zustand 状态管理\n正文详情", List.of(src));

            when(wikiRetrievalService.retrieveSources(userId, "Zustand 状态管理", 5))
                    .thenReturn(Mono.just(wikiOut));

            UnifiedRetrievalOutcome outcome = retrievalService
                    .retrieve("wiki_graph", userId, null, "Zustand 状态管理", 5)
                    .block(Duration.ofSeconds(2));

            assertThat(outcome).isNotNull();
            assertThat(outcome.mode()).isEqualTo(RetrievalMode.WIKI_GRAPH);
            assertThat(outcome.items()).hasSize(1);
            // 0.48 处于 [0.20, 0.60) 灰区，确定性门控建议最多 2 轮有界钻取
            assertThat(outcome.confidenceLevel()).isEqualTo(ConfidenceLevel.MEDIUM_DRILLDOWN);
            assertThat(outcome.recommendedToolRounds()).isEqualTo(2);
            assertThat(outcome.formattedContext()).contains("<reference_data source=\"wiki\">");
        }

        @Test
        @DisplayName("exact_search 合并私有库双通道词法命中与框架官方知识链接（含深链接 #anchor 组装）")
        void exactSearchCombinesKbLexicalAndKnowledgeLinks() {
            KbChunkSearchResult kbLexicalHit = new KbChunkSearchResult();
            kbLexicalHit.setId(UUID.randomUUID());
            kbLexicalHit.setFilename("spring-boot-guide.md");
            kbLexicalHit.setChunkIndex(1);
            kbLexicalHit.setContent("WebFlux 非阻塞控制器配置");
            kbLexicalHit.setScore(0.72);

            LinkSearchResult linkHit = buildLinkResult(
                    "Spring Security",
                    "https://docs.spring.io/spring-boot/docs/current/reference/html/web.html",
                    "web.security",
                    "认证授权、JWT、OAuth2 集成",
                    "Spring Boot",
                    1.25
            );

            when(kbService.searchByBm25(userId, kbId, "Spring Security JWT", 5))
                    .thenReturn(Mono.just(List.of(kbLexicalHit)));
            when(knowledgeService.searchLinks("Spring Security JWT", "spring-boot"))
                    .thenReturn(Mono.just(List.of(linkHit)));

            UnifiedRetrievalOutcome outcome = retrievalService
                    .retrieve(RetrievalMode.EXACT_SEARCH, userId, kbId, "spring-boot", "Spring Security JWT", 5)
                    .block(Duration.ofSeconds(2));

            assertThat(outcome).isNotNull();
            assertThat(outcome.mode()).isEqualTo(RetrievalMode.EXACT_SEARCH);
            assertThat(outcome.items()).hasSize(2);
            assertThat(outcome.items().get(0).sourceType()).isEqualTo("exact_kb_lexical");
            assertThat(outcome.items().get(1).sourceType()).isEqualTo("knowledge_link");
            assertThat(outcome.items().get(1).url())
                    .isEqualTo("https://docs.spring.io/spring-boot/docs/current/reference/html/web.html#web.security");
        }

        @Test
        @DisplayName("hybrid_auto 多源并行融合（KB + Wiki + 知识链接），单非安全通道异常优雅降级而越权异常严格透传")
        void hybridAutoFusesMultiSourcesAndPropagatesSecurityException() {
            KbChunkSearchResult kbHit = new KbChunkSearchResult();
            kbHit.setId(UUID.randomUUID());
            kbHit.setFilename("react-native-basics.md");
            kbHit.setChunkIndex(2);
            kbHit.setContent("FlatList 虚拟列表高性能渲染");
            kbHit.setScore(0.81);

            LinkSearchResult linkHit = buildLinkResult(
                    "memo 性能优化",
                    "https://react.dev/reference/react/memo",
                    null,
                    "跳过不必要的组件重渲染",
                    "React",
                    0.95
            );

            when(kbService.searchKbVectorWithStats(userId, kbId, "FlatList 列表性能优化", 4))
                    .thenReturn(Mono.just(new KbService.HybridSearchOutcome(List.of(kbHit), 3, 5, 1, false)));
            // 模拟 Wiki 通道临时 IO 故障：应记录告警但不中断 KB + Links 融合返回
            when(wikiRetrievalService.retrieveSources(eq(userId), anyString(), anyInt()))
                    .thenReturn(Mono.error(new RuntimeException("磁盘临时繁忙")));
            when(knowledgeService.searchLinks("FlatList 列表性能优化", null))
                    .thenReturn(Mono.just(List.of(linkHit)));

            UnifiedRetrievalOutcome outcome = retrievalService
                    .retrieve("hybrid_auto", userId, kbId, "FlatList 列表性能优化", 4)
                    .block(Duration.ofSeconds(2));

            assertThat(outcome).isNotNull();
            assertThat(outcome.items()).hasSize(2);
            assertThat(outcome.items().get(0).sourceType()).isEqualTo("kb_rag");
            assertThat(outcome.items().get(1).sourceType()).isEqualTo("knowledge_link");
            assertThat(outcome.warnings()).anyMatch(w -> w.contains("Wiki 检索通道降级"));

            // 验证当 kbId 属于他人触发 AccessDeniedException 时，hybrid_auto 依然严格抛出 403 不被降级吞没
            UUID unauthorizedKbId = UUID.randomUUID();
            when(kbService.searchKbVectorWithStats(eq(userId), eq(unauthorizedKbId), anyString(), anyInt()))
                    .thenReturn(Mono.error(new AccessDeniedException("无权访问")));

            assertThatThrownBy(() -> retrievalService
                    .retrieve("hybrid_auto", userId, unauthorizedKbId, "FlatList", 4)
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    // ==================== 2. KbService 双通道锚定 SQL 路由与 KnowledgeService 中文检索 ====================

    @Nested
    @DisplayName("KbService 双通道锚定 SQL 分发与 KnowledgeService simple + pg_trgm 检索")
    class LexicalMapperDispatchTests {

        @Test
        @DisplayName("KbService.searchByBm25 对含核心代码符号的混合问句自动分发至 searchByAnchoredBm25 双通道 SQL")
        void kbServiceRoutesCodeSymbolQueryToAnchoredBm25() {
            KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
            KbChunkMapper chunkMapper = mock(KbChunkMapper.class);
            JiebaSegmenter realSegmenter = new JiebaSegmenter(preprocessor);

            KbService realKbService = new KbService(
                    kbMapper,
                    mock(KbDocumentMapper.class),
                    mock(FileParserService.class),
                    mock(EmbeddingService.class),
                    mock(EmbeddingConfigService.class),
                    mock(EmbeddingUsageService.class),
                    chunkMapper,
                    mock(MarkdownChunker.class),
                    mock(RawFileStorageService.class),
                    realSegmenter,
                    new RrfRanker(),
                    mock(RerankerService.class),
                    mock(RerankerConfigService.class),
                    mock(EncryptionService.class)
            );
            realKbService.setUnifiedTextPreprocessor(preprocessor);

            KnowledgeBase ownedKb = new KnowledgeBase();
            ownedKb.setId(kbId);
            ownedKb.setUserId(userId);
            when(kbMapper.selectById(kbId)).thenReturn(ownedKb);

            KbChunkSearchResult hit = new KbChunkSearchResult();
            hit.setId(UUID.randomUUID());
            hit.setFilename("android-jetpack-viewmodel.md");
            hit.setContent("InstantTaskExecutorRule 单元测试用法");
            hit.setScore(0.66);
            when(chunkMapper.searchByAnchoredBm25(eq(kbId), eq("'instanttaskexecutorrule'"), anyString(), eq(25), eq(5)))
                    .thenReturn(List.of(hit));

            List<KbChunkSearchResult> results = realKbService
                    .searchByBm25(userId, kbId, "在 Android 单元测试中如何使用 InstantTaskExecutorRule", 5)
                    .block(Duration.ofSeconds(2));

            assertThat(results).hasSize(1);
            verify(chunkMapper).searchByAnchoredBm25(
                    eq(kbId), eq("'instanttaskexecutorrule'"), anyString(), eq(25), eq(5));
            verify(chunkMapper, never()).searchByBm25(any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("KnowledgeService.searchLinks 走 UnifiedTextPreprocessor + hybridSearchLinks，且无 pg_trgm 时平滑降级")
        void knowledgeServiceUsesPreprocessorAndTrgmWithFallback() {
            FrameworkMapper fwMapper = mock(FrameworkMapper.class);
            KnowledgeLinkMapper linkMapper = mock(KnowledgeLinkMapper.class);
            KnowledgeService realKnowledgeService = new KnowledgeService(fwMapper, linkMapper, preprocessor);

            UUID reactFwId = UUID.randomUUID();
            Framework reactFw = new Framework();
            reactFw.setId(reactFwId);
            reactFw.setName("React");
            reactFw.setSlug("react");
            when(fwMapper.selectList(any())).thenReturn(List.of(reactFw));

            KnowledgeLinkMapper.KnowledgeLinkSearchResult row = new KnowledgeLinkMapper.KnowledgeLinkSearchResult();
            row.setId(UUID.randomUUID().toString());
            row.setFrameworkId(reactFwId.toString());
            row.setTitle("表单管理");
            row.setUrl("https://react.dev/reference/react-dom/components/form");
            row.setDescription("使用 form 元素构建交互式表单");
            row.setTags(new String[]{"form", "validation"});
            row.setPopularityScore(82);
            row.setRelevanceScore(0.92);

            // 模拟未装 pg_trgm 时 hybridSearchLinks 抛错，自动回退 ftsAndIlikeSearchLinks 成功返回中文结果
            when(linkMapper.hybridSearchLinks(anyString(), any(), eq("表单管理"), eq("%表单管理%"), isNull(), eq(20)))
                    .thenThrow(new RuntimeException("function word_similarity(unknown, character varying) does not exist"));
            when(linkMapper.ftsAndIlikeSearchLinks(anyString(), any(), eq("表单管理"), eq("%表单管理%"), isNull(), eq(20)))
                    .thenReturn(List.of(row));

            List<LinkSearchResult> results = realKnowledgeService
                    .searchLinks("表单管理")
                    .block(Duration.ofSeconds(2));

            assertThat(results).hasSize(1);
            assertThat(results.get(0).getFrameworkName()).isEqualTo("React");
            assertThat(results.get(0).getLink().getTitle()).isEqualTo("表单管理");
            String expectedOrTsQuery = preprocessor.buildOrTsQuery("表单管理");
            assertThat(expectedOrTsQuery).contains("'表单'", "'管理'", "'表单管理'");
            verify(linkMapper).ftsAndIlikeSearchLinks(
                    eq(expectedOrTsQuery),
                    eq("'表单管理'"),
                    eq("表单管理"),
                    eq("%表单管理%"),
                    isNull(),
                    eq(20)
            );
        }
    }

    // ==================== 3. DemoToolProvider 非阻塞 search_knowledge_links 工具 ====================

    @Nested
    @DisplayName("DemoToolProvider - search_knowledge_links 非阻塞响应式工具")
    class DemoToolProviderLinksTests {

        @Test
        @DisplayName("getBaseTools/getBaseHandlers 默认注册 search_knowledge_links，且在 NonBlocking 线程零阻塞运行")
        void searchKnowledgeLinksToolRunsOnNonBlockingThread() {
            Scheduler nonBlockingScheduler = Schedulers.newParallel("links-tool-nb", 1);
            try {
                DemoToolProvider provider = new DemoToolProvider(knowledgeService, kbService);

                List<AiFunction> baseTools = provider.getBaseTools();
                Map<String, ToolHandler> baseHandlers = provider.getBaseHandlers();
                assertThat(baseTools).extracting(AiFunction::name).containsExactly("search_knowledge_links");
                assertThat(baseHandlers).containsKey("search_knowledge_links");

                LinkSearchResult hit = buildLinkResult(
                        "useEffect",
                        "https://react.dev/reference/react/useEffect",
                        null,
                        "在函数组件中执行副作用",
                        "React",
                        0.98
                );
                when(knowledgeService.searchLinks("函数组件副作用", "react"))
                        .thenReturn(Mono.just(List.of(hit)).delayElement(Duration.ofMillis(10)));

                ToolHandler handler = baseHandlers.get("search_knowledge_links");
                String toolOutput = Mono.defer(() ->
                                handler.execute("{\"query\":\"函数组件副作用\",\"framework\":\"react\"}"))
                        .subscribeOn(nonBlockingScheduler)
                        .block(Duration.ofSeconds(3));

                assertThat(toolOutput)
                        .contains("[React] useEffect: https://react.dev/reference/react/useEffect")
                        .contains("在函数组件中执行副作用");
            } finally {
                nonBlockingScheduler.dispose();
            }
        }
    }

    private static LinkSearchResult buildLinkResult(
            String title, String url, String anchor, String desc, String frameworkName, double score) {
        LinkSearchResult.LinkInfo info = new LinkSearchResult.LinkInfo();
        info.setId(UUID.randomUUID());
        info.setFrameworkId(UUID.randomUUID());
        info.setTitle(title);
        info.setUrl(url);
        info.setAnchor(anchor);
        info.setDescription(desc);
        info.setTags(new String[]{"docs"});
        info.setPopularityScore(90);

        LinkSearchResult res = new LinkSearchResult();
        res.setLink(info);
        res.setFrameworkName(frameworkName);
        res.setRelevanceScore(score);
        return res;
    }
}
