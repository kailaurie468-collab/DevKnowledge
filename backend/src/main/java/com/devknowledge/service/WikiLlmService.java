package com.devknowledge.service;

import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.LlmUsageCapture;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.*;

/**
 * Wiki LLM 分析服务
 * 负责调用 LLM 进行实体提取、关系识别、页面生成与健康检查（统一通过 AiConfigService 解密配置并采集真实 Token 用量）
 */
@Slf4j
@Service
public class WikiLlmService {

    private static final String WIKI_SYSTEM_PROMPT = "你是知识图谱分析专家，擅长从文档中提取实体和关系。请用中文回答。";

    private final AiProviderFactory aiProviderFactory;
    private final AiConfigService aiConfigService;
    private final ObjectMapper objectMapper;
    private final LlmUsageService llmUsageService;
    private final TokenCounterService tokenCounterService;

    public WikiLlmService(AiProviderFactory aiProviderFactory,
                          AiConfigService aiConfigService,
                          ObjectMapper objectMapper) {
        this(aiProviderFactory, aiConfigService, objectMapper, null, new TokenCounterService());
    }

    @Autowired
    public WikiLlmService(AiProviderFactory aiProviderFactory,
                          AiConfigService aiConfigService,
                          ObjectMapper objectMapper,
                          LlmUsageService llmUsageService,
                          TokenCounterService tokenCounterService) {
        this.aiProviderFactory = aiProviderFactory;
        this.aiConfigService = aiConfigService;
        this.objectMapper = objectMapper;
        this.llmUsageService = llmUsageService;
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
    }

    /**
     * 基础分析：生成文档摘要
     */
    public Mono<String> generateSummary(UUID userId, String filename, String content) {
        String prompt = """
                请为以下文档生成一段简洁的摘要（200-300字），提取核心要点。

                文档名称: %s

                文档内容:
                %s

                请直接输出摘要内容，不要添加额外说明。
                """.formatted(filename, truncate(content, 3000));

        return callLlm(userId, prompt);
    }

    /**
     * 深度分析：提取实体和关系（带重试 + JSON 修复）
     */
    public Mono<AnalysisResult> analyzeEntities(UUID userId, String content, String filename) {
        String prompt = """
                分析以下文档，提取其中的关键实体和它们之间的关系。

                文档名称: %s

                文档内容:
                %s

                请以 JSON 格式输出，格式如下:
                {
                  "entities": [
                    {
                      "name": "实体名称",
                      "type": "concept/framework/api/tool",
                      "description": "简要描述（50字以内）"
                    }
                  ],
                  "relations": [
                    {
                      "source": "源实体名称",
                      "target": "目标实体名称",
                      "relation": "uses/extends/contradicts/related_to",
                      "description": "关系描述",
                      "strength": 0.8
                    }
                  ],
                  "summary": "文档整体摘要（200字以内）"
                }

                注意:
                1. 实体名称使用英文小写，用 - 连接（如 react, virtual-dom）
                2. 只提取有意义的核心实体，不要过于细碎
                3. strength 范围 0.0-1.0，表示关系的紧密程度
                4. 只输出 JSON，不要其他内容
                """.formatted(filename, truncate(content, 5000));

        String retryPrompt = """
                上次回复无法解析为 JSON。请严格只输出一个合法的 JSON 对象，不要包含任何其他文本、代码块标记或解释。

                文档名称: %s
                文档内容:
                %s

                JSON 格式:
                {"entities":[{"name":"","type":"concept","description":""}],"relations":[{"source":"","target":"","relation":"related_to","description":"","strength":0.5}],"summary":""}
                """.formatted(filename, truncate(content, 3000));

        return callLlm(userId, prompt)
                .flatMap(response -> parseAnalysisResult(response, userId, retryPrompt));
    }

    /**
     * 解析 LLM 分析结果，失败时重试一次
     */
    private Mono<AnalysisResult> parseAnalysisResult(String response, UUID userId, String retryPrompt) {
        try {
            log.debug("LLM 原始响应长度: {}", response != null ? response.length() : 0);
            AnalysisResult result = doParseAnalysis(response);
            return Mono.just(result);
        } catch (Exception e) {
            log.warn("首次解析失败，响应长度={}，错误类型={}，用严格 prompt 重试",
                    response != null ? response.length() : 0, e.getClass().getSimpleName());
            return callLlm(userId, retryPrompt)
                    .map(retryResponse -> {
                        try {
                            return doParseAnalysis(retryResponse);
                        } catch (Exception retryEx) {
                            log.error("重试解析仍失败: type={}", retryEx.getClass().getSimpleName());
                            AnalysisResult fallback = new AnalysisResult();
                            fallback.setSummary("分析失败，请重试");
                            fallback.setEntities(List.of());
                            fallback.setRelations(List.of());
                            return fallback;
                        }
                    });
        }
    }

    /**
     * 实际解析逻辑：提取 JSON + 修复 + 字段校验
     */
    @SuppressWarnings("unchecked")
    private AnalysisResult doParseAnalysis(String rawResponse) throws Exception {
        String json = extractJson(rawResponse);
        json = repairJson(json);
        Map<String, Object> result = objectMapper.readValue(json, new TypeReference<>() {});

        AnalysisResult analysis = new AnalysisResult();
        analysis.setSummary((String) result.getOrDefault("summary", ""));

        List<Map<String, Object>> entitiesRaw = (List<Map<String, Object>>) result.getOrDefault("entities", List.of());
        List<EntityInfo> entities = new ArrayList<>();
        for (Map<String, Object> e : entitiesRaw) {
            String name = (String) e.get("name");
            if (name == null || name.isBlank()) continue;
            EntityInfo info = new EntityInfo();
            info.setName(name);
            info.setType((String) e.getOrDefault("type", "concept"));
            info.setDescription((String) e.getOrDefault("description", ""));
            entities.add(info);
        }
        analysis.setEntities(entities);

        List<Map<String, Object>> relationsRaw = (List<Map<String, Object>>) result.getOrDefault("relations", List.of());
        List<RelationInfo> relations = new ArrayList<>();
        for (Map<String, Object> r : relationsRaw) {
            String source = (String) r.get("source");
            String target = (String) r.get("target");
            if (source == null || source.isBlank() || target == null || target.isBlank()) continue;
            RelationInfo info = new RelationInfo();
            info.setSource(source);
            info.setTarget(target);
            info.setRelation((String) r.getOrDefault("relation", "related_to"));
            info.setDescription((String) r.getOrDefault("description", ""));
            info.setStrength(r.get("strength") instanceof Number
                    ? ((Number) r.get("strength")).doubleValue() : 0.5);
            relations.add(info);
        }
        analysis.setRelations(relations);

        if (entities.isEmpty()) {
            throw new IllegalStateException("解析结果无有效实体");
        }

        log.info("LLM 分析成功: {} 实体, {} 关系", entities.size(), relations.size());
        return analysis;
    }

    /**
     * 生成 wiki 实体页面
     */
    public Mono<String> generateWikiPage(UUID userId, String entityName, String entityType,
                                          String description, String sourceContent) {
        String prompt = """
                为以下实体生成一个 wiki 页面（markdown 格式）。

                实体名称: %s
                实体类型: %s
                描述: %s

                相关源内容:
                %s

                请生成一个结构化的 wiki 页面，包含:
                1. YAML frontmatter（type, category, tags, created）
                2. 标题和简介
                3. 核心概念或要点
                4. 使用 [[实体名]] 格式标注相关实体链接
                5. 来源引用

                直接输出 markdown 内容。
                """.formatted(entityName, entityType, description, truncate(sourceContent, 2000));

        return callLlm(userId, prompt);
    }

    /**
     * Lint 健康检查：检测矛盾、孤立页面、缺失链接
     */
    @SuppressWarnings("unchecked")
    public Mono<LintResult> lintWiki(UUID userId, String pagesSummary, String entitiesSummary) {
        String prompt = """
                对以下 Wiki 知识库进行健康检查。

                页面列表:
                %s

                实体列表:
                %s

                请检测以下问题并以 JSON 格式输出:
                {
                  "contradictions": ["矛盾描述1", "矛盾描述2"],
                  "orphanPages": ["孤立页面1", "孤立页面2"],
                  "missingLinks": [
                    {"from": "页面A", "to": "页面B", "reason": "应该建立链接的原因"}
                  ],
                  "suggestions": ["建议1", "建议2"]
                }

                只输出 JSON，不要其他内容。
                """.formatted(pagesSummary, entitiesSummary);

        return callLlm(userId, prompt)
                .flatMap(response -> {
                    try {
                        String json = repairJson(extractJson(response));
                        Map<String, Object> result = objectMapper.readValue(json, new TypeReference<>() {});
                        LintResult lint = new LintResult();
                        lint.setContradictions((List<String>) result.getOrDefault("contradictions", List.of()));
                        lint.setOrphanPages((List<String>) result.getOrDefault("orphanPages", List.of()));
                        lint.setMissingLinks((List<Map<String, String>>) result.getOrDefault("missingLinks", List.of()));
                        lint.setSuggestions((List<String>) result.getOrDefault("suggestions", List.of()));
                        return Mono.just(lint);
                    } catch (Exception e) {
                        LintResult fallback = new LintResult();
                        fallback.setContradictions(List.of());
                        fallback.setOrphanPages(List.of());
                        fallback.setMissingLinks(List.of());
                        fallback.setSuggestions(List.of("分析失败，请重试"));
                        return Mono.just(fallback);
                    }
                });
    }

    /**
     * 响应式获取已解密的 AI 配置并调用流式文本补全聚合完整回复，同时采集真实 Token 用量落库
     */
    private Mono<String> callLlm(UUID userId, String userMessage) {
        return Mono.deferContextual(ctx -> {
            String requestId = LlmUsageService.extractRequestId(ctx);
            return aiConfigService.getActiveDecryptedConfig(userId)
                    .switchIfEmpty(Mono.error(new IllegalArgumentException("请先配置 AI 服务商")))
                    .flatMap(config -> {
                        AiProviderAdapter adapter = aiProviderFactory.getAdapter(config.getProvider());
                        LlmUsageCapture usageCapture = new LlmUsageCapture();
                        return adapter.streamCompletion(WIKI_SYSTEM_PROMPT, userMessage, config)
                                .contextWrite(LlmUsageCapture.attach(usageCapture))
                                .collectList()
                                .map(parts -> String.join("", parts))
                                .flatMap(reply -> {
                                    if (llmUsageService == null) {
                                        return Mono.just(reply);
                                    }
                                    LlmUsageCapture.UsageSnapshot resolved = usageCapture.resolve(
                                            tokenCounterService,
                                            config.getModel(),
                                            WIKI_SYSTEM_PROMPT,
                                            userMessage,
                                            reply);
                                    return llmUsageService.recordUsage(
                                                    userId,
                                                    LlmUsageService.MODULE_WIKI,
                                                    config.getProvider(),
                                                    config.getModel(),
                                                    resolved,
                                                    requestId)
                                            .thenReturn(reply);
                                });
                    });
        });
    }

    private String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() > maxLen ? text.substring(0, maxLen) + "..." : text;
    }

    private String extractJson(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        int codeBlockStart = text.indexOf("```json");
        if (codeBlockStart >= 0) {
            int jsonStart = codeBlockStart + 7;
            int codeBlockEnd = text.indexOf("```", jsonStart);
            if (codeBlockEnd > jsonStart) {
                String candidate = text.substring(jsonStart, codeBlockEnd).trim();
                if (candidate.startsWith("{")) {
                    return candidate;
                }
            }
        }

        int start = text.indexOf('{');
        if (start < 0) return text;

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) continue;
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }

        int end = text.lastIndexOf('}');
        if (end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    /**
     * 修复常见 JSON 问题（仅移除行首 // 注释，避免误截断字符串内的 https:// URL）
     */
    private String repairJson(String json) {
        if (json == null || json.isBlank()) return json;
        return json
                .replaceAll("(?m)^\\s*//[^\\n]*", "")
                .replaceAll("/\\*[^*]*\\*+(?:[^/*][^*]*\\*+)*/", "")
                .replaceAll(",\\s*([}\\]])", "$1")
                .replaceAll("'([^']*?)'", "\"$1\"");
    }

    // ==================== 内部数据类 ====================

    @lombok.Data
    public static class AnalysisResult {
        private String summary;
        private List<EntityInfo> entities;
        private List<RelationInfo> relations;
    }

    @lombok.Data
    public static class EntityInfo {
        private String name;
        private String type;
        private String description;
    }

    @lombok.Data
    public static class RelationInfo {
        private String source;
        private String target;
        private String relation;
        private String description;
        private Double strength;
    }

    @lombok.Data
    public static class LintResult {
        private List<String> contradictions;
        private List<String> orphanPages;
        private List<Map<String, String>> missingLinks;
        private List<String> suggestions;
    }
}
