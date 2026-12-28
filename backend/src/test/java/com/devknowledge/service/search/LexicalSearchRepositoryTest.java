package com.devknowledge.service.search;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.mapper.KbChunkMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("LexicalSearchRepository - 默认 PG16 双通道低 DF 锚定与 docker-bm25 Profile 切换测试")
class LexicalSearchRepositoryTest {

    private KbChunkMapper chunkMapper;
    private UnifiedTextPreprocessor preprocessor;
    private UUID kbId;

    @BeforeEach
    void setUp() {
        chunkMapper = mock(KbChunkMapper.class);
        preprocessor = UnifiedTextPreprocessor.getSharedInstance();
        kbId = UUID.randomUUID();
    }

    @Nested
    @DisplayName("PgNativeLexicalSearchRepository - 默认 Profile (!docker-bm25)")
    class PgNativeTests {

        @Test
        @DisplayName("kb_term_df 点查命中低 DF 稀有词时，自动升格进 anchorTsQuery 并走 anchor_bm25(25) UNION ALL general_bm25(25)")
        void promotesLowDfTermFromKbTermDfIntoAnchorLane() {
            PgNativeLexicalSearchRepository repo =
                    new PgNativeLexicalSearchRepository(chunkMapper, preprocessor, 3);

            // 普通小写/中文词句（无驼峰代码符号），但 "幂等令牌" 在 kb_term_df 中 df=1 属于极稀有专词
            when(chunkMapper.selectLowDfTerms(eq(kbId), anyList(), eq(3), anyInt()))
                    .thenReturn(List.of(new KbChunkMapper.TermDfRow("幂等令牌", 1)));

            KbChunkSearchResult hit = new KbChunkSearchResult();
            hit.setId(UUID.randomUUID());
            hit.setContent("支付接口幂等令牌校验流程");
            hit.setBm25Score(1.92);
            when(chunkMapper.searchByAnchoredBm25(eq(kbId), anyString(), anyString(), eq(25), eq(10)))
                    .thenReturn(List.of(hit));

            List<KbChunkSearchResult> results = repo.search(kbId, "支付接口的幂等令牌校验流程说明", 25, 10);

            assertThat(repo.engineName()).isEqualTo("pg-native");
            assertThat(results).hasSize(1);
            assertThat(results.get(0).getBm25Score()).isEqualTo(1.92);
            assertThat(results.get(0).getVectorScore()).isNull();
            assertThat(results.get(0).getScoreChannel()).isEqualTo("BM25");

            verify(chunkMapper).searchByAnchoredBm25(
                    eq(kbId),
                    org.mockito.ArgumentMatchers.contains("'幂等令牌'"),
                    anyString(),
                    eq(25),
                    eq(10));
            verify(chunkMapper, never()).searchByBm25(any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("无静态代码符号且 kb_term_df 无低 DF 稀有词时，走单通道 searchByBm25 全词 OR 召回")
        void fallsBackToGeneralOrSearchWhenNoLowDfOrCodeAnchors() {
            PgNativeLexicalSearchRepository repo =
                    new PgNativeLexicalSearchRepository(chunkMapper, preprocessor, 3);

            when(chunkMapper.selectLowDfTerms(eq(kbId), anyList(), eq(3), anyInt()))
                    .thenReturn(List.of());

            KbChunkSearchResult hit = new KbChunkSearchResult();
            hit.setId(UUID.randomUUID());
            hit.setContent("常规说明内容");
            hit.setScore(0.45);
            when(chunkMapper.searchByBm25(eq(kbId), anyString(), eq(5))).thenReturn(List.of(hit));

            List<KbChunkSearchResult> results = repo.search(kbId, "常见项目目录说明介绍", 25, 5);

            assertThat(results).hasSize(1);
            assertThat(results.get(0).getBm25Score()).isEqualTo(0.45);
            assertThat(results.get(0).getScoreChannel()).isEqualTo("BM25");
            verify(chunkMapper).searchByBm25(eq(kbId), anyString(), eq(5));
        }
    }

    @Nested
    @DisplayName("DockerBm25LexicalSearchRepository - @Profile('docker-bm25')")
    class DockerBm25Tests {

        @Test
        @DisplayName("engine=pg_textsearch 时分发至 <@> ASC 检索；engine=vchord_bm25 时分发至 <&> ASC 检索")
        void dispatchesPgTextsearchAndVectorChordEngines() {
            DockerBm25LexicalSearchRepository pgTextsearchRepo =
                    new DockerBm25LexicalSearchRepository(chunkMapper, preprocessor, "pg_textsearch", "idx_bm25", false);

            KbChunkSearchResult hit1 = new KbChunkSearchResult();
            hit1.setId(UUID.randomUUID());
            hit1.setBm25Score(4.25);
            when(chunkMapper.searchByPgTextsearchBm25(eq(kbId), anyString(), eq(8))).thenReturn(List.of(hit1));

            List<KbChunkSearchResult> res1 = pgTextsearchRepo.search(kbId, "SavedStateHandle 状态恢复", 25, 8);
            assertThat(pgTextsearchRepo.engineName()).isEqualTo("pg_textsearch");
            assertThat(res1).hasSize(1);
            assertThat(res1.get(0).getBm25Score()).isEqualTo(4.25);
            verify(chunkMapper).searchByPgTextsearchBm25(eq(kbId), anyString(), eq(8));

            DockerBm25LexicalSearchRepository vchordRepo =
                    new DockerBm25LexicalSearchRepository(chunkMapper, preprocessor, "VectorChord-BM25", "idx_vchord_chunks", false);

            KbChunkSearchResult hit2 = new KbChunkSearchResult();
            hit2.setId(UUID.randomUUID());
            hit2.setBm25Score(5.10);
            when(chunkMapper.searchByVectorChordBm25(eq(kbId), eq("idx_vchord_chunks"), anyString(), eq(6)))
                    .thenReturn(List.of(hit2));

            List<KbChunkSearchResult> res2 = vchordRepo.search(kbId, "React FlatList 虚拟化", 25, 6);
            assertThat(vchordRepo.engineName()).isEqualTo("vchord_bm25");
            assertThat(res2).hasSize(1);
            assertThat(res2.get(0).getBm25Score()).isEqualTo(5.10);
            verify(chunkMapper).searchByVectorChordBm25(eq(kbId), eq("idx_vchord_chunks"), anyString(), eq(6));
        }

        @Test
        @DisplayName("fallbackNative=true 时扩展未安装可优雅降级 PG 原生双通道检索，fallbackNative=false 时原样抛错")
        void respectsFallbackNativeSwitch() {
            when(chunkMapper.searchByPgTextsearchBm25(eq(kbId), anyString(), anyInt()))
                    .thenThrow(new RuntimeException("operator does not exist: text <@> text"));

            KbChunkSearchResult fallbackHit = new KbChunkSearchResult();
            fallbackHit.setId(UUID.randomUUID());
            fallbackHit.setBm25Score(0.88);
            when(chunkMapper.searchByAnchoredBm25(eq(kbId), anyString(), anyString(), eq(25), eq(5)))
                    .thenReturn(List.of(fallbackHit));

            DockerBm25LexicalSearchRepository tolerantRepo =
                    new DockerBm25LexicalSearchRepository(chunkMapper, preprocessor, "pg_textsearch", "idx_bm25", true);
            List<KbChunkSearchResult> degraded = tolerantRepo.search(kbId, "如何使用 InstantTaskExecutorRule", 25, 5);
            assertThat(degraded).hasSize(1);
            assertThat(degraded.get(0).getBm25Score()).isEqualTo(0.88);

            DockerBm25LexicalSearchRepository strictRepo =
                    new DockerBm25LexicalSearchRepository(chunkMapper, preprocessor, "pg_textsearch", "idx_bm25", false);
            assertThatThrownBy(() -> strictRepo.search(kbId, "如何使用 InstantTaskExecutorRule", 25, 5))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("<@>");
        }
    }

    private static <T> T any() {
        return org.mockito.ArgumentMatchers.any();
    }
}
