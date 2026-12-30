package com.devknowledge.service;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.service.config.RuntimeConfigReader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

/**
 * RRF（Reciprocal Rank Fusion）加权融合排序器
 * <p>
 * 公式：{@code RRF_score(d) = w_1 / (k + rank_1(d)) + w_2 / (k + rank_2(d))}，
 * 其中 {@code k} 为平滑常数（默认 60），{@code rank} 从 0 开始。
 * 支持可配置 {@code bm25Weight} 与 {@code vectorWeight}，并提供针对 {@link KbChunkSearchResult}
 * 的四分值无损保留与归一化 RRF 融合方法 {@link #mergeKbChunks}。
 */
@Component
public class RrfRanker {

    /** RRF 默认平滑常数 */
    public static final int DEFAULT_K = 60;
    public static final double DEFAULT_WEIGHT = 1.0;

    private final double baseBm25Weight;
    private final double baseVectorWeight;
    private volatile double defaultBm25Weight;
    private volatile double defaultVectorWeight;
    private volatile RuntimeConfigReader configReader;

    public RrfRanker() {
        this(DEFAULT_WEIGHT, DEFAULT_WEIGHT);
    }

    @Autowired
    public RrfRanker(@Value("${app.rag.rrf.bm25-weight:1.0}") double defaultBm25Weight,
                     @Value("${app.rag.rrf.vector-weight:1.0}") double defaultVectorWeight) {
        this.baseBm25Weight = (Double.isFinite(defaultBm25Weight) && defaultBm25Weight >= 0.0)
                ? defaultBm25Weight
                : DEFAULT_WEIGHT;
        this.baseVectorWeight = (Double.isFinite(defaultVectorWeight) && defaultVectorWeight >= 0.0)
                ? defaultVectorWeight
                : DEFAULT_WEIGHT;
        this.defaultBm25Weight = this.baseBm25Weight;
        this.defaultVectorWeight = this.baseVectorWeight;
    }

    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader configReader) {
        this.configReader = configReader;
        if (configReader != null) {
            refreshFromConfig();
            configReader.registerListener("rag.", this::refreshFromConfig);
        }
    }

    /**
     * 从动态运行配置中心刷新 RRF 默认 BM25 / 向量通道权重。
     */
    public void refreshFromConfig() {
        RuntimeConfigReader reader = this.configReader;
        if (reader == null) {
            return;
        }
        double bm25 = reader.getDouble("rag.bm25_weight", this.baseBm25Weight);
        double vec = reader.getDouble("rag.vector_weight", this.baseVectorWeight);
        this.defaultBm25Weight = (Double.isFinite(bm25) && bm25 >= 0.0) ? bm25 : this.baseBm25Weight;
        this.defaultVectorWeight = (Double.isFinite(vec) && vec >= 0.0) ? vec : this.baseVectorWeight;
    }

    public double getDefaultBm25Weight() {
        return defaultBm25Weight;
    }

    public double getDefaultVectorWeight() {
        return defaultVectorWeight;
    }

    /**
     * 等权 RRF 融合两路排序结果（保持既有方法签名与单路快捷行为 100% 兼容）
     */
    public <T> List<T> merge(List<T> list1, List<T> list2, int k, int topN,
                             Function<T, UUID> idExtractor) {
        return mergeWeighted(list1, list2, DEFAULT_WEIGHT, DEFAULT_WEIGHT, k, topN, idExtractor);
    }

    /**
     * 使用默认 k=60 的等权 RRF 融合
     */
    public <T> List<T> merge(List<T> list1, List<T> list2, int topN,
                             Function<T, UUID> idExtractor) {
        return merge(list1, list2, DEFAULT_K, topN, idExtractor);
    }

    /**
     * 可配置加权 RRF 融合两路召回结果
     *
     * @param list1       第一路召回列表（如 BM25）
     * @param list2       第二路召回列表（如 pgvector）
     * @param weight1     第一路权重（>= 0）
     * @param weight2     第二路权重（>= 0）
     * @param k           RRF 平滑常数（> 0）
     * @param topN        返回结果数上限
     * @param idExtractor 唯一标识提取函数
     */
    public <T> List<T> mergeWeighted(List<T> list1, List<T> list2,
                                     double weight1, double weight2,
                                     int k, int topN,
                                     Function<T, UUID> idExtractor) {
        if (topN <= 0) {
            return List.of();
        }
        boolean empty1 = (list1 == null || list1.isEmpty());
        boolean empty2 = (list2 == null || list2.isEmpty());
        if (empty1 && empty2) {
            return List.of();
        }
        if (empty1) {
            return list2.subList(0, Math.min(topN, list2.size()));
        }
        if (empty2) {
            return list1.subList(0, Math.min(topN, list1.size()));
        }

        double w1 = (Double.isFinite(weight1) && weight1 >= 0.0) ? weight1 : DEFAULT_WEIGHT;
        double w2 = (Double.isFinite(weight2) && weight2 >= 0.0) ? weight2 : DEFAULT_WEIGHT;
        int effectiveK = k > 0 ? k : DEFAULT_K;

        Map<UUID, Double> rrfScores = new LinkedHashMap<>();
        Map<UUID, T> idToItem = new LinkedHashMap<>();

        for (int rank = 0; rank < list1.size(); rank++) {
            T item = list1.get(rank);
            if (item == null) continue;
            UUID id = idExtractor.apply(item);
            if (id == null) continue;
            rrfScores.merge(id, w1 / (effectiveK + rank), Double::sum);
            idToItem.putIfAbsent(id, item);
        }

        for (int rank = 0; rank < list2.size(); rank++) {
            T item = list2.get(rank);
            if (item == null) continue;
            UUID id = idExtractor.apply(item);
            if (id == null) continue;
            rrfScores.merge(id, w2 / (effectiveK + rank), Double::sum);
            idToItem.putIfAbsent(id, item);
        }

        return rrfScores.entrySet().stream()
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .limit(topN)
                .map(entry -> idToItem.get(entry.getKey()))
                .toList();
    }

    /**
     * 计算加权 RRF 得分表（供 Wiki 图谱种子融合等需要精确读取每个 ID 融合分的场景复用）。
     * 返回归一化到 {@code (0, 1]} 区间的 RRF 得分（按降序保序）。
     */
    public <T> Map<UUID, Double> computeNormalizedWeightedScores(List<T> list1, List<T> list2,
                                                                 double weight1, double weight2,
                                                                 int k,
                                                                 Function<T, UUID> idExtractor) {
        double w1 = (Double.isFinite(weight1) && weight1 >= 0.0) ? weight1 : DEFAULT_WEIGHT;
        double w2 = (Double.isFinite(weight2) && weight2 >= 0.0) ? weight2 : DEFAULT_WEIGHT;
        int effectiveK = k > 0 ? k : DEFAULT_K;
        double weightSum = (w1 + w2) > 0.0 ? (w1 + w2) : 1.0;
        double theoreticalMax = weightSum / effectiveK;

        Map<UUID, Double> rawScores = new LinkedHashMap<>();
        if (list1 != null) {
            for (int rank = 0; rank < list1.size(); rank++) {
                T item = list1.get(rank);
                if (item == null) continue;
                UUID id = idExtractor.apply(item);
                if (id != null) {
                    rawScores.merge(id, w1 / (effectiveK + rank), Double::sum);
                }
            }
        }
        if (list2 != null) {
            for (int rank = 0; rank < list2.size(); rank++) {
                T item = list2.get(rank);
                if (item == null) continue;
                UUID id = idExtractor.apply(item);
                if (id != null) {
                    rawScores.merge(id, w2 / (effectiveK + rank), Double::sum);
                }
            }
        }

        Map<UUID, Double> normalized = new LinkedHashMap<>(rawScores.size());
        rawScores.entrySet().stream()
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .forEach(e -> {
                    double norm = theoreticalMax > 0.0 ? Math.min(1.0, e.getValue() / theoreticalMax) : 0.0;
                    normalized.put(e.getKey(), Math.round(norm * 1_000_000.0) / 1_000_000.0);
                });
        return normalized;
    }

    /**
     * 使用默认配置的 {@code bm25Weight} / {@code vectorWeight} / {@code k=60} 融合知识库子块并无损保留四通道分值。
     */
    public List<KbChunkSearchResult> mergeKbChunks(List<KbChunkSearchResult> bm25Results,
                                                   List<KbChunkSearchResult> vectorResults,
                                                   int topN) {
        return mergeKbChunks(bm25Results, vectorResults, defaultBm25Weight, defaultVectorWeight, DEFAULT_K, topN);
    }

    /**
     * 针对 {@link KbChunkSearchResult} 的四分值解耦加权 RRF 融合：
     * <ul>
     *     <li>各自保留 {@code bm25Score}（未命中词法为 {@code null}）与 {@code vectorScore}（未命中向量为 {@code null}），绝不交叉覆写；</li>
     *     <li>计算并写入归一化到 {@code (0, 1]} 的 {@code rrfScore}（{@code rawRrf / ((wBm25 + wVec) / k)}）；</li>
     *     <li>标记初始 {@code scoreChannel}（有真实 {@code vectorScore} 标 {@code "VECTOR"}，否则标 {@code "RRF"}）。</li>
     * </ul>
     */
    public List<KbChunkSearchResult> mergeKbChunks(List<KbChunkSearchResult> bm25Results,
                                                   List<KbChunkSearchResult> vectorResults,
                                                   double bm25Weight,
                                                   double vectorWeight,
                                                   int k,
                                                   int topN) {
        if (topN <= 0) {
            return List.of();
        }
        boolean emptyBm25 = (bm25Results == null || bm25Results.isEmpty());
        boolean emptyVec = (vectorResults == null || vectorResults.isEmpty());
        if (emptyBm25 && emptyVec) {
            return List.of();
        }

        double wBm25 = (Double.isFinite(bm25Weight) && bm25Weight >= 0.0) ? bm25Weight : DEFAULT_WEIGHT;
        double wVec = (Double.isFinite(vectorWeight) && vectorWeight >= 0.0) ? vectorWeight : DEFAULT_WEIGHT;
        int effectiveK = k > 0 ? k : DEFAULT_K;
        double weightSum = (wBm25 + wVec) > 0.0 ? (wBm25 + wVec) : 1.0;
        double theoreticalMax = weightSum / effectiveK;

        Map<UUID, Double> rawRrfById = new LinkedHashMap<>();
        Map<UUID, KbChunkSearchResult> mergedById = new LinkedHashMap<>();

        if (!emptyBm25) {
            for (int rank = 0; rank < bm25Results.size(); rank++) {
                KbChunkSearchResult item = bm25Results.get(rank);
                if (item == null || item.getId() == null) continue;
                UUID id = item.getId();
                // 同通道若偶发重复 ID，仅计首次最高排名
                if (!mergedById.containsKey(id)) {
                    KbChunkSearchResult copy = item.copy();
                    Double bm25 = item.getBm25Score() != null ? item.getBm25Score() : item.getScore();
                    copy.setBm25Score(bm25);
                    // 确保词法通道对象不残留脏 vectorScore
                    if (item.getVectorScore() == null) {
                        copy.setVectorScore(null);
                    }
                    mergedById.put(id, copy);
                    rawRrfById.merge(id, wBm25 / (effectiveK + rank), Double::sum);
                }
            }
        }

        Set<UUID> seenInVector = new HashSet<>();
        if (!emptyVec) {
            for (int rank = 0; rank < vectorResults.size(); rank++) {
                KbChunkSearchResult item = vectorResults.get(rank);
                if (item == null || item.getId() == null || !seenInVector.add(item.getId())) continue;
                UUID id = item.getId();
                boolean isFallbackRow = "FALLBACK".equalsIgnoreCase(item.getScoreChannel());
                Double vecScore = isFallbackRow
                        ? null
                        : (item.getVectorScore() != null ? item.getVectorScore() : item.getScore());

                KbChunkSearchResult existing = mergedById.get(id);
                if (existing != null) {
                    if (vecScore != null) {
                        existing.setVectorScore(vecScore);
                    }
                    if (existing.getSectionId() == null && item.getSectionId() != null) {
                        existing.setSectionId(item.getSectionId());
                    }
                    if ((existing.getHeadingPath() == null || existing.getHeadingPath().isBlank())
                            && item.getHeadingPath() != null) {
                        existing.setHeadingPath(item.getHeadingPath());
                    }
                } else {
                    KbChunkSearchResult copy = item.copy();
                    copy.setBm25Score(null);
                    copy.setVectorScore(vecScore);
                    mergedById.put(id, copy);
                }
                rawRrfById.merge(id, wVec / (effectiveK + rank), Double::sum);
            }
        }

        return rawRrfById.entrySet().stream()
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .limit(topN)
                .map(entry -> {
                    KbChunkSearchResult chunk = mergedById.get(entry.getKey());
                    double normRrf = theoreticalMax > 0.0
                            ? Math.min(1.0, entry.getValue() / theoreticalMax)
                            : 0.0;
                    chunk.setRrfScore(Math.round(normRrf * 1_000_000.0) / 1_000_000.0);
                    if (!"FALLBACK".equalsIgnoreCase(chunk.getScoreChannel())) {
                        chunk.setScoreChannel(chunk.getVectorScore() != null ? "VECTOR" : "RRF");
                    }
                    return chunk;
                })
                .toList();
    }
}
