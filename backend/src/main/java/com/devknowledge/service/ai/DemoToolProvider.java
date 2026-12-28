package com.devknowledge.service.ai;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.LinkSearchResult;
import com.devknowledge.service.KbService;
import com.devknowledge.service.KnowledgeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Demo 生成工具提供者
 * <p>
 * 将工具定义（{@link AiFunction}）和响应式执行逻辑（{@link ToolHandler}）封装在一起，
 * 全程非阻塞返回 {@link Mono}，严禁在 Reactor / Netty 线程调用 {@code block()}。
 * <ul>
 *     <li>{@code search_knowledge_links}：基础常驻非阻塞工具，基于 UnifiedTextPreprocessor + simple tsvector + pg_trgm 检索框架知识库链接；</li>
 *     <li>{@code search_kb}：用户选择私有知识库时按需挂载的非阻塞混合检索工具。</li>
 * </ul>
 */
@Component
public class DemoToolProvider {

    private static final Logger log = LoggerFactory.getLogger(DemoToolProvider.class);
    private static final int MAX_LINK_RESULTS = 8;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final KnowledgeService knowledgeService;
    private final KbService kbService;

    public DemoToolProvider(KnowledgeService knowledgeService, KbService kbService) {
        this.knowledgeService = knowledgeService;
        this.kbService = kbService;
    }

    // ==================== 工具定义 ====================

    /** 搜索知识库链接（已切入 UnifiedTextPreprocessor 中文+代码双轨分词 + pg_trgm 模糊兜底） */
    private static final AiFunction SEARCH_KNOWLEDGE_LINKS = new AiFunction(
            "search_knowledge_links",
            "搜索官方框架文档与最佳实践知识链接（支持中文技术术语、代码标识符及可选框架筛选）",
            """
            {
                "type": "object",
                "properties": {
                    "query": {
                        "type": "string",
                        "description": "搜索关键词，支持中英文技术词或 API 名称，如 'useEffect'、'表单管理'、'Jetpack Compose'"
                    },
                    "framework": {
                        "type": "string",
                        "description": "可选框架 slug 过滤，如 'react'、'vue'、'spring-boot'、'android'、'nextjs'"
                    }
                },
                "required": ["query"]
            }
            """
    );

    /** 搜索用户私有知识库 */
    private static final AiFunction SEARCH_KB = new AiFunction(
            "search_kb",
            "搜索用户知识库中的文档内容，获取私有知识和参考资料",
            """
            {
                "type": "object",
                "properties": {
                    "query": { "type": "string", "description": "搜索关键词" }
                },
                "required": ["query"]
            }
            """
    );

    // ==================== 工具组装 ====================

    /**
     * 构建基础工具列表（重新注册 search_knowledge_links 非阻塞工具）
     */
    public List<AiFunction> getBaseTools() {
        return List.of(SEARCH_KNOWLEDGE_LINKS);
    }

    /**
     * 构建基础工具响应式处理器映射
     */
    public Map<String, ToolHandler> getBaseHandlers() {
        Map<String, ToolHandler> handlers = new HashMap<>();
        handlers.put(SEARCH_KNOWLEDGE_LINKS.name(), buildSearchKnowledgeLinksHandler());
        return handlers;
    }

    /**
     * 获取知识库链接工具定义
     */
    public AiFunction getKnowledgeLinksTool() {
        return SEARCH_KNOWLEDGE_LINKS;
    }

    /**
     * 获取知识库链接响应式工具处理器
     */
    public ToolHandler getKnowledgeLinksHandler() {
        return buildSearchKnowledgeLinksHandler();
    }

    /**
     * 获取多轮会话固定顺序的稳定工具声明全集（search_knowledge_links → search_kb）。
     * 跨轮、跨路由与跨检索模式始终保持 tools JSON 字节恒定，避免增删工具声明破坏上游 KV Cache 前缀。
     */
    public List<AiFunction> getStableSessionTools() {
        return List.of(SEARCH_KNOWLEDGE_LINKS, SEARCH_KB);
    }

    /**
     * 构建受控禁用态工具处理器（零 IO、零外呼）：
     * 在保持上游 tools 声明前缀不变的前提下，为当前轮次不启用的工具提供确定性降级响应，
     * 兼具 KV Cache 前缀稳定与最小权限隔离（Action Masking 云端等效替代）。
     */
    public ToolHandler buildDisabledToolHandler(String reason) {
        String safeReason = (reason != null && !reason.isBlank())
                ? reason.trim()
                : "当前轮次未启用该检索工具，请直接基于对话上下文与自身知识作答。";
        return argumentsJson -> Mono.just(safeReason);
    }

    /**
     * 构建用户私有知识库工具（可选，用户选择知识库时才注入）
     */
    public AiFunction getKbTool() {
        return SEARCH_KB;
    }

    /**
     * 构建用户私有知识库响应式工具处理器
     */
    public ToolHandler getKbHandler(UUID userId, UUID kbId) {
        return buildSearchKbHandler(userId, kbId);
    }

    // ==================== Handler 实现（纯响应式，零 block()） ====================

    private ToolHandler buildSearchKnowledgeLinksHandler() {
        return argumentsJson -> Mono.defer(() -> {
            String query = extractJsonString(argumentsJson, "query").trim();
            String framework = extractJsonString(argumentsJson, "framework").trim();
            if (query.isEmpty()) {
                return Mono.just("未找到相关知识链接");
            }
            log.info("工具 search_knowledge_links 执行，queryLength={}, hasFramework={}",
                    query.length(), !framework.isEmpty());

            Mono<List<LinkSearchResult>> searchMono = framework.isEmpty()
                    ? knowledgeService.searchLinks(query)
                    : knowledgeService.searchLinks(query, framework);

            if (searchMono == null) {
                return Mono.just("未找到相关知识链接");
            }

            return searchMono
                    .map(results -> {
                        if (results == null || results.isEmpty()) {
                            return "未找到相关知识链接";
                        }
                        StringBuilder sb = new StringBuilder();
                        int count = 0;
                        for (LinkSearchResult r : results) {
                            if (r == null || r.getLink() == null) {
                                continue;
                            }
                            if (count >= MAX_LINK_RESULTS) {
                                break;
                            }
                            LinkSearchResult.LinkInfo link = r.getLink();
                            String fwName = (r.getFrameworkName() != null && !r.getFrameworkName().isBlank())
                                    ? r.getFrameworkName()
                                    : "文档";
                            String fullUrl = link.getUrl() != null ? link.getUrl() : "";
                            if (link.getAnchor() != null && !link.getAnchor().isBlank() && !fullUrl.contains("#")) {
                                fullUrl = fullUrl + "#" + link.getAnchor().trim();
                            }
                            sb.append("- [").append(fwName).append("] ")
                                    .append(link.getTitle() != null ? link.getTitle() : "未命名链接")
                                    .append(": ").append(fullUrl);
                            if (link.getDescription() != null && !link.getDescription().isBlank()) {
                                sb.append(" — ").append(link.getDescription().trim());
                            }
                            if (link.getTags() != null && link.getTags().length > 0) {
                                sb.append(" (标签: ").append(String.join(", ", link.getTags())).append(")");
                            }
                            sb.append("\n");
                            count++;
                        }
                        return count == 0 ? "未找到相关知识链接" : sb.toString();
                    })
                    .defaultIfEmpty("未找到相关知识链接");
        }).onErrorResume(e -> {
            log.warn("工具 search_knowledge_links 执行失败: {}", e.getMessage());
            return Mono.just("知识链接搜索失败: " + e.getMessage());
        });
    }

    private ToolHandler buildSearchKbHandler(UUID userId, UUID kbId) {
        return argumentsJson -> Mono.defer(() -> {
            String query = extractJsonString(argumentsJson, "query");
            if (query.isBlank()) {
                return Mono.just("知识库中未找到相关内容");
            }
            log.info("工具 search_kb 执行，kbId={}, queryLength={}", kbId, query.length());

            return kbService.searchKbVector(userId, kbId, query, 5)
                    .map(results -> {
                        if (results == null || results.isEmpty()) {
                            return "知识库中未找到相关内容";
                        }
                        StringBuilder sb = new StringBuilder();
                        for (KbChunkSearchResult chunk : results) {
                            sb.append("【")
                                    .append(chunk.getFilename() != null ? chunk.getFilename() : "文档")
                                    .append("】");
                            double score = Double.isFinite(chunk.getScore()) ? chunk.getScore() : 0.0;
                            sb.append(" 相关度: ")
                                    .append(String.format("%.0f%%", score * 100))
                                    .append("\n");
                            sb.append(chunk.getContent() != null ? chunk.getContent() : "")
                                    .append("\n\n");
                        }
                        return sb.toString();
                    })
                    .defaultIfEmpty("知识库中未找到相关内容");
        }).onErrorResume(e -> {
            log.warn("工具 search_kb 执行失败: {}", e.getMessage());
            return Mono.just("知识库搜索失败: " + e.getMessage());
        });
    }

    // ==================== 工具方法 ====================

    private String extractJsonString(String json, String field) {
        if (json == null || json.isBlank()) {
            return "";
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode valueNode = root != null ? root.get(field) : null;
            return (valueNode != null && !valueNode.isNull()) ? valueNode.asText("") : "";
        } catch (Exception e) {
            return "";
        }
    }
}
