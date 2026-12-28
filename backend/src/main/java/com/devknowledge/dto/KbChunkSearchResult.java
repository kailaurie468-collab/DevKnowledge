package com.devknowledge.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;

import java.util.UUID;

/**
 * 知识库切片检索结果 DTO（P2-T04 四分值解耦 + 父子层级回填）
 * <p>
 * 各检索通道分值独立保存，绝不互相覆写：
 * <ul>
 *     <li>{@code bm25Score}：词法检索通道原始得分（未命中该通道时为 null）；</li>
 *     <li>{@code vectorScore}：pgvector 余弦相似度真实得分（未命中该通道时为 null）；</li>
 *     <li>{@code rrfScore}：RRF 加权融合归一化得分（范围 (0, 1]）；</li>
 *     <li>{@code rerankScore}：交叉编码器精排相关性得分（未开启或降级时为 null）。</li>
 * </ul>
 * {@link #getScore()} 按 {@code rerankScore -> vectorScore -> rrfScore} 优先级只读派生兼容旧字段读取。
 */
@Data
public class KbChunkSearchResult {

    private UUID id;
    private UUID docId;
    private String filename;
    private Integer chunkIndex;
    /** 子块原始内容（用于 BM25/Vector/Reranker 打分与前端 sources 摘要展示） */
    private String content;

    /** 关联父章节 ID（V26 起填充，存量旧切片可为 null） */
    private UUID sectionId;
    /** 父章节 AST 节点标识（如 sec-1-2） */
    private String nodeId;
    /** 章节面包屑路径（如 android-viewmodel.md > ViewModel > SavedStateHandle） */
    private String headingPath;
    /** 精排 Top-K 后按非空 sectionId 批量去重回查填充的完整父章节正文（优先注入 LLM 上下文） */
    private String parentContent;

    /** 主生效分值通道标识：RERANK | VECTOR | RRF | BM25 | FALLBACK */
    private String scoreChannel;

    /** 词法通道独立得分（可空） */
    private Double bm25Score;
    /** 向量通道真实余弦相似度（可空） */
    private Double vectorScore;
    /** RRF 融合归一化得分（可空） */
    private Double rrfScore;
    /** Reranker 交叉编码精排得分（可空） */
    private Double rerankScore;

    /**
     * 仅保留给单通道 SQL 别名或旧单测直接调用 {@link #setScore(double)} 时的兜底值，
     * 绝不覆盖四个独立通道分值字段。
     */
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private Double legacyScore;

    /**
     * 按 {@code rerankScore -> vectorScore -> rrfScore}（单路纯词法兜底 {@code bm25Score -> legacyScore}）只读派生综合分值。
     */
    public double getScore() {
        if (rerankScore != null && Double.isFinite(rerankScore)) {
            return rerankScore;
        }
        if (vectorScore != null && Double.isFinite(vectorScore)) {
            return vectorScore;
        }
        if (rrfScore != null && Double.isFinite(rrfScore)) {
            return rrfScore;
        }
        if (bm25Score != null && Double.isFinite(bm25Score)) {
            return bm25Score;
        }
        return (legacyScore != null && Double.isFinite(legacyScore)) ? legacyScore : 0.0;
    }

    /**
     * 兼容 MyBatis 列映射与历史测试直接写入 score，不破坏独立通道分值。
     */
    public void setScore(double score) {
        this.legacyScore = Double.isFinite(score) ? score : 0.0;
    }

    /**
     * 解析注入给大模型参考上下文的正文：存在完整父章节正文时优先返回 {@code parentContent}，否则平滑回退子块 {@code content}。
     */
    public String resolveContentForLlm() {
        if (parentContent != null && !parentContent.isBlank()) {
            return parentContent;
        }
        return content != null ? content : "";
    }

    /**
     * 创建浅拷贝，防止多阶段融合/回填过程中意外污染上游缓存或原列表对象。
     */
    public KbChunkSearchResult copy() {
        KbChunkSearchResult clone = new KbChunkSearchResult();
        clone.setId(this.id);
        clone.setDocId(this.docId);
        clone.setFilename(this.filename);
        clone.setChunkIndex(this.chunkIndex);
        clone.setContent(this.content);
        clone.setSectionId(this.sectionId);
        clone.setNodeId(this.nodeId);
        clone.setHeadingPath(this.headingPath);
        clone.setParentContent(this.parentContent);
        clone.setScoreChannel(this.scoreChannel);
        clone.setBm25Score(this.bm25Score);
        clone.setVectorScore(this.vectorScore);
        clone.setRrfScore(this.rrfScore);
        clone.setRerankScore(this.rerankScore);
        clone.legacyScore = this.legacyScore;
        return clone;
    }
}
