package com.devknowledge.service.search;

import com.devknowledge.dto.KbChunkSearchResult;

import java.util.List;
import java.util.UUID;

/**
 * 知识库词法检索 SPI（P2-T04 双 Profile 架构）
 * <ul>
 *     <li>默认激活 {@link PgNativeLexicalSearchRepository}（{@code !docker-bm25}）：
 *         基于 PG16 原生 {@code setweight A/B/C} + {@code kb_term_df} 低 DF 锚定词点查补齐 +
 *         {@code anchor_bm25(25) UNION ALL general_bm25(25)} 双通道检索，零额外 C 扩展依赖；</li>
 *     <li>可选激活 {@link DockerBm25LexicalSearchRepository}（{@code @Profile("docker-bm25")}）：
 *         对接自建 Docker 镜像中的 PG17+ {@code pg_textsearch}（{@code <@>} ASC）或 PG16 {@code VectorChord-BM25}（{@code <&>} ASC）。</li>
 * </ul>
 */
public interface LexicalSearchRepository {

    int DEFAULT_LANE_LIMIT = 25;

    /**
     * 在指定知识库内执行子块级词法检索，所有返回项均独立填充 {@code bm25Score} 与 {@code scoreChannel="BM25"}。
     *
     * @param kbId      知识库 ID（调用方已完成归属权校验）
     * @param rawQuery  原始查询语句（或改写后的查询语句）
     * @param laneLimit 双通道每条通道召回上限（如 25）
     * @param topK      外层合并后返回上限
     * @return 按词法相关性降序排列的子块候选列表
     */
    List<KbChunkSearchResult> search(UUID kbId, String rawQuery, int laneLimit, int topK);

    /**
     * 当前词法检索引擎标识
     */
    String engineName();
}
