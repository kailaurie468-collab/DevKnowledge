package com.devknowledge.service;

import com.devknowledge.dto.KbChunkSearchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

@DisplayName("RrfRanker & KbChunkSearchResult - 加权 RRF 融合与四分值解耦")
class RrfRankerTest {

    private RrfRanker ranker;

    @BeforeEach
    void setUp() {
        ranker = new RrfRanker();
    }

    private KbChunkSearchResult chunk(UUID id, String content, double score) {
        KbChunkSearchResult r = new KbChunkSearchResult();
        r.setId(id);
        r.setContent(content);
        r.setScore(score);
        return r;
    }

    @Nested
    @DisplayName("基础等权 RRF 融合兼容")
    class BasicRrfTests {

        @Test
        @DisplayName("两路有重叠项时重叠项排名优先，空列表/单路/topN 截断与稳定排序全部保持一致")
        void overlappingAndEdgeCases() {
            UUID idA = UUID.randomUUID();
            UUID idB = UUID.randomUUID();
            UUID idC = UUID.randomUUID();
            UUID idD = UUID.randomUUID();

            List<KbChunkSearchResult> bm25 = List.of(
                    chunk(idA, "chunk A", 0.9),
                    chunk(idB, "chunk B", 0.8),
                    chunk(idC, "chunk C", 0.7)
            );
            List<KbChunkSearchResult> vector = List.of(
                    chunk(idB, "chunk B", 0.95),
                    chunk(idA, "chunk A", 0.85),
                    chunk(idD, "chunk D", 0.75)
            );

            List<KbChunkSearchResult> result = ranker.merge(bm25, vector, 60, 10, KbChunkSearchResult::getId);
            assertThat(result).hasSize(4);
            assertThat(result.get(0).getId()).isIn(idA, idB);
            assertThat(result.get(1).getId()).isIn(idA, idB);
            assertThat(result.get(2).getId()).isIn(idC, idD);

            assertThat(ranker.merge(List.of(), List.of(), 60, 10, KbChunkSearchResult::getId)).isEmpty();
            assertThat(ranker.merge(null, null, 60, 10, KbChunkSearchResult::getId)).isEmpty();
            assertThat(ranker.merge(bm25, List.of(), 60, 2, KbChunkSearchResult::getId)).hasSize(2);
            assertThat(ranker.merge(null, vector, 2, KbChunkSearchResult::getId)).hasSize(2);
        }
    }

    @Nested
    @DisplayName("加权 RRF 与四分值解耦（严禁互相覆写）")
    class WeightedAndFourScoreDecouplingTests {

        @Test
        @DisplayName("可配置 bm25Weight / vectorWeight 改变单路独占候选排序优先级")
        void configurableWeightsControlChannelPriority() {
            UUID lexicalOnlyId = UUID.randomUUID();
            UUID vectorOnlyId = UUID.randomUUID();

            KbChunkSearchResult bm25Hit = new KbChunkSearchResult();
            bm25Hit.setId(lexicalOnlyId);
            bm25Hit.setContent("InstantTaskExecutorRule exact match");
            bm25Hit.setBm25Score(2.4);

            KbChunkSearchResult vecHit = new KbChunkSearchResult();
            vecHit.setId(vectorOnlyId);
            vecHit.setContent("Semantic overview");
            vecHit.setVectorScore(0.78);

            // 当 vectorWeight > bm25Weight 时，同为 rank=0 的向量命中排第一
            List<KbChunkSearchResult> preferVector = ranker.mergeKbChunks(
                    List.of(bm25Hit), List.of(vecHit), 0.8, 1.4, 60, 5);
            assertThat(preferVector.get(0).getId()).isEqualTo(vectorOnlyId);

            // 当 bm25Weight > vectorWeight 时，同为 rank=0 的词法命中排第一
            List<KbChunkSearchResult> preferLexical = ranker.mergeKbChunks(
                    List.of(bm25Hit), List.of(vecHit), 1.5, 0.7, 60, 5);
            assertThat(preferLexical.get(0).getId()).isEqualTo(lexicalOnlyId);
        }

        @Test
        @DisplayName("mergeKbChunks 无损保留 bm25Score 与 vectorScore，未命中通道保持 null，且 getScore 按 rerank -> vector -> rrf 只读派生")
        void preservesFourIndependentScoresAndReadOnlyDerivedGetScore() {
            UUID bothId = UUID.randomUUID();
            UUID bm25OnlyId = UUID.randomUUID();
            UUID vecOnlyId = UUID.randomUUID();

            KbChunkSearchResult b1 = new KbChunkSearchResult();
            b1.setId(bothId);
            b1.setContent("Both hit");
            b1.setBm25Score(1.75);

            KbChunkSearchResult b2 = new KbChunkSearchResult();
            b2.setId(bm25OnlyId);
            b2.setContent("BM25 only hit");
            b2.setBm25Score(1.20);

            KbChunkSearchResult v1 = new KbChunkSearchResult();
            v1.setId(bothId);
            v1.setContent("Both hit");
            v1.setVectorScore(0.86);

            KbChunkSearchResult v2 = new KbChunkSearchResult();
            v2.setId(vecOnlyId);
            v2.setContent("Vector only hit");
            v2.setVectorScore(0.71);

            List<KbChunkSearchResult> merged = ranker.mergeKbChunks(
                    List.of(b1, b2), List.of(v1, v2), 1.0, 1.0, 60, 10);

            assertThat(merged).hasSize(3);

            // 1. 双通道同时命中 rank=0：归一化 rrfScore = 1.0，bm25Score=1.75，vectorScore=0.86，getScore() 派生返回 vectorScore(0.86)
            KbChunkSearchResult hitBoth = merged.get(0);
            assertThat(hitBoth.getId()).isEqualTo(bothId);
            assertThat(hitBoth.getBm25Score()).isEqualTo(1.75);
            assertThat(hitBoth.getVectorScore()).isEqualTo(0.86);
            assertThat(hitBoth.getRrfScore()).isCloseTo(1.0, within(1e-5));
            assertThat(hitBoth.getRerankScore()).isNull();
            assertThat(hitBoth.getScoreChannel()).isEqualTo("VECTOR");
            assertThat(hitBoth.getScore()).isEqualTo(0.86);

            // 当后续 Reranker 写入 rerankScore=0.94 时，getScore() 自动派生为 0.94，而 vectorScore 仍严格保持 0.86 不被覆写！
            hitBoth.setRerankScore(0.94);
            hitBoth.setScoreChannel("RERANK");
            assertThat(hitBoth.getScore()).isEqualTo(0.94);
            assertThat(hitBoth.getVectorScore()).isEqualTo(0.86);
            assertThat(hitBoth.getBm25Score()).isEqualTo(1.75);

            // 2. 仅词法命中（rank=1）：vectorScore 严格为 null，getScore() 按 rerank(null) -> vector(null) -> rrfScore 派生
            KbChunkSearchResult hitBm25Only = merged.stream()
                    .filter(c -> bm25OnlyId.equals(c.getId())).findFirst().orElseThrow();
            assertThat(hitBm25Only.getBm25Score()).isEqualTo(1.20);
            assertThat(hitBm25Only.getVectorScore()).isNull();
            assertThat(hitBm25Only.getRrfScore()).isCloseTo((1.0 / 61.0) / (2.0 / 60.0), within(1e-5));
            assertThat(hitBm25Only.getScoreChannel()).isEqualTo("RRF");
            assertThat(hitBm25Only.getScore()).isEqualTo(hitBm25Only.getRrfScore());

            // 3. 仅向量命中（rank=1）：bm25Score 严格为 null，vectorScore=0.71
            KbChunkSearchResult hitVecOnly = merged.stream()
                    .filter(c -> vecOnlyId.equals(c.getId())).findFirst().orElseThrow();
            assertThat(hitVecOnly.getBm25Score()).isNull();
            assertThat(hitVecOnly.getVectorScore()).isEqualTo(0.71);
            assertThat(hitVecOnly.getScoreChannel()).isEqualTo("VECTOR");
            assertThat(hitVecOnly.getScore()).isEqualTo(0.71);

            // 4. resolveContentForLlm 优先返回 parentContent，无父块时回退子块 content
            assertThat(hitVecOnly.resolveContentForLlm()).isEqualTo("Vector only hit");
            hitVecOnly.setParentContent("## Full Parent Section\nVector only hit with full code");
            assertThat(hitVecOnly.resolveContentForLlm()).startsWith("## Full Parent Section");
            assertThat(hitVecOnly.getContent()).isEqualTo("Vector only hit");
        }
    }
}
