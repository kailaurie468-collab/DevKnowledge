package com.devknowledge.dto;

import lombok.Data;

import java.util.Locale;
import java.util.UUID;

/**
 * Demo 生成请求体
 */
@Data
public class GenerateDemoRequest {

    /** 用户的 prompt 描述 */
    private String prompt;

    /** 关联框架 ID（可选） */
    private UUID frameworkId;

    /** 编程语言 */
    private String language;

    /** 最大推理轮数（可选，默认 5，范围 1-8） */
    private Integer maxIterations;

    /** 关联知识库 ID（可选，传入后 ReActAgent 会使用知识库搜索工具） */
    private UUID kbId;

    /** RAG / Wiki 预检索数量（默认 5） */
    private Integer topK;

    /** 知识检索来源：none | rag | wiki | auto（缺省时按原有 kbId 是否非空兼容推断） */
    private String retrievalSource;

    /** 挂载的 Skill ID（可选，验权后将该 Skill 方法论步骤注入 System Prompt） */
    private UUID skillId;

    /** 显式开启全库精读 CAG 模式（默认 false，仅在 0 < totalTokens <= 48000 时可用） */
    private Boolean cagMode;

    /** 自动代码修复轮次（可选，默认 0，服务端硬限 0..2，超出返回 400） */
    private Integer repairRound;

    public boolean isCagModeEnabled() {
        return Boolean.TRUE.equals(cagMode);
    }

    /**
     * 解析当前自动修复轮次（缺省默认 0）
     */
    public int resolveRepairRound() {
        return repairRound != null ? repairRound : 0;
    }

    /**
     * 解析有效的检索来源模式（支持 none / rag / wiki / auto），
     * 保持对未传 retrievalSource 旧客户端请求的向后兼容（有 kbId 时默认 rag，否则 none）。
     */
    public String resolveRetrievalSource() {
        if (retrievalSource != null && !retrievalSource.isBlank()) {
            String normalized = retrievalSource.trim().toLowerCase(Locale.ROOT);
            if ("none".equals(normalized)
                    || "rag".equals(normalized)
                    || "wiki".equals(normalized)
                    || "auto".equals(normalized)) {
                return normalized;
            }
        }
        return kbId != null ? "rag" : "none";
    }
}
