package com.devknowledge.controller;

import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.service.DemoService;
import com.devknowledge.service.KbService;
import com.devknowledge.service.TokenCounterService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 受保护内部离线/CI 评测聚合端点（严格限定 @Profile("eval") 下注册）。
 * <p>
 * 安全隔离设计：
 * 1. 非 eval profile（默认开发与生产环境）下，本 Controller 与内部 {@link EvalSecurityConfig} 均不会注入 Spring 容器；
 * 2. eval profile 下，通过 {@link EvalSecurityConfig} 提供仅匹配 {@code /api/internal/eval/**} 的 {@code @Order(1)} 独立过滤链，
 *    无需侵入或修改主 {@code SecurityConfig.java}，即可在不携带用户 JWT 的 CI 环境交由本端点独立鉴权；
 * 3. 强制校验请求头 {@code X-Eval-Token} 与配置项 {@code app.eval.internal-token} 的 SHA-256 常量时间比对：
 *    若配置项为空则 Fail-Closed 返回 403，若请求头缺失或不匹配则返回 401。
 */
@RestController
@Profile("eval")
@RequestMapping("/api/internal/eval")
public class EvalInternalController {

    private static final Logger log = LoggerFactory.getLogger(EvalInternalController.class);
    public static final String EVAL_TOKEN_HEADER = "X-Eval-Token";
    private static final int TOOL_RESULT_PREVIEW_MAX_CHARS = 500;
    private static final Pattern HEADING_LINE_PATTERN = Pattern.compile("(?m)^(#{1,6})\\s+(.+?)\\s*$");

    private final KbService kbService;
    private final DemoService demoService;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final TokenCounterService tokenCounterService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String configuredInternalToken;
    private final String configuredDefaultUserId;

    @Autowired
    public EvalInternalController(
            KbService kbService,
            DemoService demoService,
            KnowledgeBaseMapper knowledgeBaseMapper,
            @Autowired(required = false) TokenCounterService tokenCounterService,
            @Value("${app.eval.internal-token:}") String configuredInternalToken,
            @Value("${app.eval.default-user-id:}") String configuredDefaultUserId) {
        this.kbService = kbService;
        this.demoService = demoService;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
        this.configuredInternalToken = configuredInternalToken;
        this.configuredDefaultUserId = configuredDefaultUserId;
    }

    /**
     * 仅在 eval profile 下激活的独立安全过滤链（@Order(1)），完全零侵入主 SecurityConfig.java。
     * 仅拦截 /api/internal/eval/** 放行默认 JWT 校验，其余 /api/** 请求继续走主 SecurityConfig。
     */
    @Configuration
    @Profile("eval")
    public static class EvalSecurityConfig {

        @Bean
        @Order(1)
        public SecurityWebFilterChain evalInternalSecurityWebFilterChain(ServerHttpSecurity http) {
            return http
                    .securityMatcher(ServerWebExchangeMatchers.pathMatchers("/api/internal/eval/**"))
                    .csrf(ServerHttpSecurity.CsrfSpec::disable)
                    .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                    .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                    .authorizeExchange(exchanges -> exchanges.anyExchange().permitAll())
                    .build();
        }
    }

    /**
     * 执行单次同步聚合评测（Promptfoo HTTP Provider 对接入口）。
     * 仅组合调用 KbService / DemoService 既有 public 方法，不侵入生产流式接口。
     */
    @PostMapping("/run")
    public Mono<ResponseEntity<EvalRunResponse>> runEval(
            @RequestHeader(value = EVAL_TOKEN_HEADER, required = false) String providedToken,
            @RequestBody(required = false) EvalRunRequest request) {

        long requestStartNanos = System.nanoTime();

        // 1. Fail-Closed 常量时间鉴权：未配置服务端密钥 -> 403；请求头缺失或不匹配 -> 401
        if (configuredInternalToken == null || configuredInternalToken.isBlank()) {
            log.warn("拒绝评测调用：服务端未配置 app.eval.internal-token");
            return Mono.error(new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "内部评测端点未配置 app.eval.internal-token，拒绝访问"));
        }
        if (providedToken == null || providedToken.isBlank()
                || !constantTimeEquals(configuredInternalToken, providedToken)) {
            return Mono.error(new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "无效或缺失的 X-Eval-Token"));
        }

        // 2. 参数校验
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            return Mono.error(new IllegalArgumentException("评测请求 prompt 不能为空"));
        }

        int topK = (request.getTopK() != null && request.getTopK() > 0)
                ? Math.min(request.getTopK(), 20)
                : 5;

        // 3. 在 boundedElastic 响应式解析目标评测用户 ID（优先 request.userId -> 配置默认 userId -> kbId 所属用户）
        return resolveEvalUserId(request)
                .flatMap(userId -> {
                    // 纯检索离线/半离线评估模式：仅执行一次检索，不触发大模型生成
                    if (Boolean.TRUE.equals(request.getRetrievalOnly())) {
                        return executeRetrievalIfApplicable(userId, request, topK)
                                .map(retrievalSnap -> {
                                    EvalRunResponse resp = new EvalRunResponse();
                                    resp.setAnswer("");
                                    resp.setRetrievedChunks(retrievalSnap.chunks());
                                    resp.setToolTrajectory(List.of());
                                    resp.setRetrievalMs(retrievalSnap.retrievalMs());
                                    resp.setBm25Count(retrievalSnap.bm25Count());
                                    resp.setVectorCount(retrievalSnap.vectorCount());
                                    resp.setMergedCount(retrievalSnap.mergedCount());
                                    resp.setRerankUsed(retrievalSnap.rerankUsed());
                                    resp.setTotalTokens(0);
                                    resp.setTotalElapsedMs(elapsedMillis(requestStartNanos));
                                    resp.setWarnings(List.of());
                                    return ResponseEntity.ok(resp);
                                });
                    }

                    // 完整端到端评测模式：直接交由 DemoService 执行单次检索 + 生成，通过 Reactor Context 捕获检索快照，
                    // 彻底消除双重检索浪费并隔离生产 demos / rag_metrics / llm_usage / eval_badcase_inbox。
                    GenerateDemoRequest demoReq = buildGenerateDemoRequest(request, topK);
                    DemoService.EvalCapture evalCapture = new DemoService.EvalCapture();
                    return demoService.generateDemo(userId, demoReq)
                            .contextWrite(DemoService.withEvalCapture(evalCapture))
                            .collectList()
                            .map(events -> aggregateEvalResponse(
                                    demoReq.getPrompt(),
                                    evalCapture.getRetrieval(),
                                    events,
                                    requestStartNanos));
                });
    }

    private Mono<UUID> resolveEvalUserId(EvalRunRequest request) {
        if (request.getUserId() != null) {
            return Mono.just(request.getUserId());
        }
        if (configuredDefaultUserId != null && !configuredDefaultUserId.isBlank()) {
            try {
                return Mono.just(UUID.fromString(configuredDefaultUserId.trim()));
            } catch (IllegalArgumentException e) {
                return Mono.error(new IllegalArgumentException("配置的 app.eval.default-user-id 不是合法的 UUID"));
            }
        }
        if (request.getKbId() != null) {
            return Mono.fromCallable(() -> {
                KnowledgeBase kb = knowledgeBaseMapper.selectById(request.getKbId());
                if (kb == null || kb.getUserId() == null) {
                    throw new NoSuchElementException("评测目标知识库不存在: " + request.getKbId());
                }
                return kb.getUserId();
            }).subscribeOn(Schedulers.boundedElastic());
        }
        return Mono.error(new IllegalArgumentException("请提供 kbId、userId 或配置 app.eval.default-user-id"));
    }

    private Mono<RetrievalSnapshot> executeRetrievalIfApplicable(UUID userId, EvalRunRequest request, int topK) {
        String source = request.getRetrievalSource();
        boolean skipKb = request.getKbId() == null || "none".equalsIgnoreCase(source) || "wiki".equalsIgnoreCase(source);
        if (skipKb) {
            return Mono.just(RetrievalSnapshot.empty());
        }

        long startNanos = System.nanoTime();
        return kbService.searchKbVectorWithStats(userId, request.getKbId(), request.getPrompt(), topK)
                .map(outcome -> {
                    long retrievalMs = elapsedMillis(startNanos);
                    List<KbChunkSearchResult> rawResults = outcome.results() != null ? outcome.results() : List.of();
                    List<EvalRetrievedChunk> mapped = new ArrayList<>(rawResults.size());
                    for (KbChunkSearchResult item : rawResults) {
                        EvalRetrievedChunk chunk = new EvalRetrievedChunk();
                        chunk.setId(item.getId());
                        chunk.setDocId(item.getDocId());
                        chunk.setFilename(item.getFilename());
                        chunk.setChunkIndex(item.getChunkIndex());
                        chunk.setContent(item.getContent() != null ? item.getContent() : "");
                        chunk.setHeadingPath(extractHeadingPath(item.getFilename(), item.getContent()));
                        chunk.setScore(Double.isFinite(item.getScore()) ? item.getScore() : 0.0);
                        mapped.add(chunk);
                    }
                    return new RetrievalSnapshot(
                            mapped,
                            retrievalMs,
                            outcome.bm25Count(),
                            outcome.vectorCount(),
                            outcome.mergedCount(),
                            outcome.rerankUsed());
                });
    }

    private GenerateDemoRequest buildGenerateDemoRequest(EvalRunRequest request, int topK) {
        GenerateDemoRequest demoReq = new GenerateDemoRequest();
        demoReq.setPrompt(composePromptWithHistory(request.getConversationHistory(), request.getPrompt()));
        demoReq.setKbId(request.getKbId());
        demoReq.setLanguage(request.getLanguage() != null && !request.getLanguage().isBlank()
                ? request.getLanguage()
                : "typescript");
        demoReq.setTopK(topK);
        demoReq.setRetrievalSource(request.getRetrievalSource());
        demoReq.setMaxIterations(request.getMaxIterations());
        demoReq.setFrameworkId(request.getFrameworkId());
        demoReq.setSkillId(request.getSkillId());
        return demoReq;
    }

    private ResponseEntity<EvalRunResponse> aggregateEvalResponse(
            String effectivePrompt,
            DemoService.CapturedRetrieval capturedRetrieval,
            List<ServerSentEvent<String>> events,
            long requestStartNanos) {

        StringBuilder answerBuilder = new StringBuilder();
        List<EvalToolStep> toolSteps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        String fallbackSourcesJson = null;

        for (ServerSentEvent<String> sse : events) {
            if (sse == null || sse.event() == null) continue;
            String data = sse.data() != null ? sse.data() : "";
            switch (sse.event()) {
                case "text" -> answerBuilder.append(data);
                case "warning" -> {
                    if (!data.isBlank()) warnings.add(data);
                }
                case "sources" -> {
                    if (!data.isBlank()) fallbackSourcesJson = data;
                }
                case "tool_call" -> {
                    int colonIdx = data.indexOf(':');
                    String toolName = colonIdx >= 0 ? data.substring(0, colonIdx) : data;
                    String args = colonIdx >= 0 ? data.substring(colonIdx + 1) : "{}";
                    EvalToolStep step = new EvalToolStep();
                    step.setStepIndex(toolSteps.size() + 1);
                    step.setToolName(toolName);
                    step.setArguments(args);
                    toolSteps.add(step);
                }
                case "tool_result" -> {
                    String preview = data.length() <= TOOL_RESULT_PREVIEW_MAX_CHARS
                            ? data
                            : data.substring(0, TOOL_RESULT_PREVIEW_MAX_CHARS) + "...";
                    // 按顺序匹配首个尚未填充 resultPreview 的 tool_call step，避免单轮多工具调用错绑
                    for (EvalToolStep step : toolSteps) {
                        if (step.getResultPreview() == null) {
                            step.setResultPreview(preview);
                            break;
                        }
                    }
                }
                case "error" -> {
                    if (!data.isBlank()) errors.add(data);
                }
                default -> {
                    // thought / route / metadata / done 事件按需忽略
                }
            }
        }

        String answer = answerBuilder.toString();
        if (answer.isEmpty() && !errors.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, String.join("; ", errors));
        }

        RetrievalSnapshot retrievalSnap = resolveRetrievalSnapshot(capturedRetrieval, fallbackSourcesJson);

        EvalRunResponse response = new EvalRunResponse();
        response.setAnswer(answer);
        response.setRetrievedChunks(retrievalSnap.chunks());
        response.setToolTrajectory(toolSteps);
        response.setRetrievalMs(retrievalSnap.retrievalMs());
        response.setBm25Count(retrievalSnap.bm25Count());
        response.setVectorCount(retrievalSnap.vectorCount());
        response.setMergedCount(retrievalSnap.mergedCount());
        response.setRerankUsed(retrievalSnap.rerankUsed());
        response.setTotalTokens(estimateTokensBpe(effectivePrompt, retrievalSnap.chunks(), answer));
        response.setTotalElapsedMs(elapsedMillis(requestStartNanos));
        response.setWarnings(warnings);
        return ResponseEntity.ok(response);
    }

    private RetrievalSnapshot resolveRetrievalSnapshot(
            DemoService.CapturedRetrieval captured,
            String fallbackSourcesJson) {
        if (captured != null) {
            List<DemoService.CapturedChunk> raw = captured.chunks() != null ? captured.chunks() : List.of();
            List<EvalRetrievedChunk> mapped = new ArrayList<>(raw.size());
            for (DemoService.CapturedChunk item : raw) {
                EvalRetrievedChunk chunk = new EvalRetrievedChunk();
                chunk.setId(item.id());
                chunk.setDocId(item.docId());
                chunk.setFilename(item.filename());
                chunk.setChunkIndex(item.chunkIndex());
                chunk.setContent(item.content() != null ? item.content() : "");
                chunk.setHeadingPath(extractHeadingPath(item.filename(), item.content()));
                chunk.setScore(Double.isFinite(item.score()) ? item.score() : 0.0);
                mapped.add(chunk);
            }
            return new RetrievalSnapshot(
                    mapped,
                    captured.retrievalMs(),
                    captured.bm25Count(),
                    captured.vectorCount(),
                    captured.mergedCount(),
                    captured.rerankUsed());
        }
        if (fallbackSourcesJson != null && !fallbackSourcesJson.isBlank()) {
            List<EvalRetrievedChunk> parsed = parseFallbackSources(fallbackSourcesJson);
            if (!parsed.isEmpty()) {
                return new RetrievalSnapshot(parsed, 0L, 0, 0, parsed.size(), false);
            }
        }
        return RetrievalSnapshot.empty();
    }

    private List<EvalRetrievedChunk> parseFallbackSources(String sourcesJson) {
        try {
            JsonNode arr = objectMapper.readTree(sourcesJson);
            if (arr == null || !arr.isArray()) {
                return List.of();
            }
            List<EvalRetrievedChunk> list = new ArrayList<>(arr.size());
            int idx = 0;
            for (JsonNode item : arr) {
                if (item == null || !item.isObject()) continue;
                EvalRetrievedChunk chunk = new EvalRetrievedChunk();
                String filename = item.has("filename") && !item.get("filename").isNull()
                        ? item.get("filename").asText()
                        : (item.has("title") && !item.get("title").isNull() ? item.get("title").asText() : "unknown");
                String content = item.has("snippet") && !item.get("snippet").isNull()
                        ? item.get("snippet").asText()
                        : "";
                chunk.setFilename(filename);
                chunk.setChunkIndex(idx++);
                chunk.setContent(content);
                chunk.setHeadingPath(extractHeadingPath(filename, content));
                chunk.setScore(item.has("score") && item.get("score").isNumber() ? item.get("score").asDouble(0.0) : 0.0);
                list.add(chunk);
            }
            return list;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 使用双侧 SHA-256 摘要 + MessageDigest.isEqual 执行严格常量时间比对，彻底杜绝通过响应耗时探测 Token 内容或长度。
     */
    static boolean constantTimeEquals(String expected, String provided) {
        if (expected == null || provided == null) {
            return false;
        }
        try {
            byte[] expectedHash = MessageDigest.getInstance("SHA-256")
                    .digest(expected.getBytes(StandardCharsets.UTF_8));
            byte[] providedHash = MessageDigest.getInstance("SHA-256")
                    .digest(provided.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expectedHash, providedHash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }

    /**
     * 从切片文本中提取 Markdown 标题路径面包屑（供 Promptfoo metadata.chunkHeadings 断言使用）
     */
    static String extractHeadingPath(String filename, String content) {
        String prefix = (filename != null && !filename.isBlank()) ? filename : "unknown";
        if (content == null || content.isBlank()) {
            return prefix;
        }
        Matcher matcher = HEADING_LINE_PATTERN.matcher(content);
        List<String> headings = new ArrayList<>(3);
        while (matcher.find() && headings.size() < 3) {
            headings.add(matcher.group(2).trim());
        }
        if (headings.isEmpty()) {
            return prefix;
        }
        return prefix + " > " + String.join(" > ", headings);
    }

    private static String composePromptWithHistory(List<EvalConversationTurn> history, String currentPrompt) {
        if (history == null || history.isEmpty()) {
            return currentPrompt;
        }
        StringBuilder sb = new StringBuilder("【多轮对话上下文】\n");
        for (EvalConversationTurn turn : history) {
            if (turn == null || turn.getContent() == null || turn.getContent().isBlank()) continue;
            String role = (turn.getRole() != null && !turn.getRole().isBlank()) ? turn.getRole() : "user";
            sb.append(role).append(": ").append(turn.getContent().trim()).append("\n");
        }
        sb.append("\n【当前用户追问】\n").append(currentPrompt);
        return sb.toString();
    }

    /**
     * 使用单例 TokenCounterService（JTokkit cl100k_base BPE）真实统计评测 Prompt、检索上下文与回答 Token 数。
     */
    private int estimateTokensBpe(String prompt, List<EvalRetrievedChunk> chunks, String answer) {
        int total = tokenCounterService.countTokens(prompt, null)
                + tokenCounterService.countTokens(answer, null);
        if (chunks != null) {
            for (EvalRetrievedChunk c : chunks) {
                if (c != null) {
                    total += tokenCounterService.countTokens(c.getContent(), null);
                }
            }
        }
        return total;
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private record RetrievalSnapshot(
            List<EvalRetrievedChunk> chunks,
            long retrievalMs,
            int bm25Count,
            int vectorCount,
            int mergedCount,
            boolean rerankUsed) {

        static RetrievalSnapshot empty() {
            return new RetrievalSnapshot(List.of(), 0L, 0, 0, 0, false);
        }
    }

    // ==================== 请求与响应 DTO ====================

    @Data
    public static class EvalRunRequest {
        private UUID userId;
        private UUID kbId;
        private String prompt;
        private String language;
        private Integer topK;
        private String retrievalSource;
        private Integer maxIterations;
        private UUID frameworkId;
        private UUID skillId;
        private Boolean retrievalOnly;
        private List<EvalConversationTurn> conversationHistory;
    }

    @Data
    public static class EvalConversationTurn {
        private String role;
        private String content;
    }

    @Data
    public static class EvalRunResponse {
        private String answer;
        private List<EvalRetrievedChunk> retrievedChunks;
        private List<EvalToolStep> toolTrajectory;
        private long retrievalMs;
        private int totalTokens;
        private int bm25Count;
        private int vectorCount;
        private int mergedCount;
        private boolean rerankUsed;
        private long totalElapsedMs;
        private List<String> warnings;
    }

    @Data
    public static class EvalRetrievedChunk {
        private UUID id;
        private UUID docId;
        private String filename;
        private Integer chunkIndex;
        private String headingPath;
        private String content;
        private double score;
    }

    @Data
    public static class EvalToolStep {
        private int stepIndex;
        private String toolName;
        private String arguments;
        private String resultPreview;
    }
}
