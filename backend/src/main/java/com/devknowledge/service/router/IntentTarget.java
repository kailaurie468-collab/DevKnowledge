package com.devknowledge.service.router;

import java.util.Locale;

/**
 * DevKnowledge 统一 6 路动态意图路由目标枚举。
 * 对齐《01 前沿 Agent 与 Harness 手册》第 3.4 节与 P1-T06 路线图设计。
 */
public enum IntentTarget {

    /** 知识库混合检索（BM25 + pgvector + RRF + Reranker） */
    KB_RAG("kb_rag", "知识库混合检索"),

    /** Wiki 知识图谱导航与跨文档综述 */
    WIKI_GRAPH("wiki_graph", "Wiki 知识图谱导航"),

    /** 精准全文/符号/报错码/官方文档链接检索 */
    EXACT_SEARCH("exact_search", "精准符号与文档检索"),

    /** Agentic 工具调用与可运行 Demo 代码生成 */
    AGENT_DEMO_TOOL("agent_demo_tool", "Agent 工具与 Demo 代码生成"),

    /** 直接轻量模型回答（跳过外部检索） */
    DIRECT_LLM("direct_llm", "直接轻量回答"),

    /** 主动歧义澄清、越界拒答或安全拦截 */
    CLARIFY_OR_REFUSE("clarify_or_refuse", "主动澄清或安全拒答");

    private final String code;
    private final String displayName;

    IntentTarget(String code, String displayName) {
        this.code = code;
        this.displayName = displayName;
    }

    public String code() {
        return code;
    }

    public String displayName() {
        return displayName;
    }

    /**
     * 按标准 code 或常见别名解析路由目标（大小写不敏感；无法识别时返回 null）。
     */
    public static IntentTarget fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "kb_rag", "rag", "kb" -> KB_RAG;
            case "wiki_graph", "wiki" -> WIKI_GRAPH;
            case "exact_search", "exact", "search", "lexical", "links" -> EXACT_SEARCH;
            case "agent_demo_tool", "demo", "agent", "tool", "code" -> AGENT_DEMO_TOOL;
            case "direct_llm", "direct", "none", "chat" -> DIRECT_LLM;
            case "clarify_or_refuse", "clarify", "refuse", "reject" -> CLARIFY_OR_REFUSE;
            default -> null;
        };
    }
}
