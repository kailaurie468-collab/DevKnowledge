package com.devknowledge.service;

import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.ai.StructuredOutputHelper;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 多轮对话查询指代消解与独立查询改写服务（P2-T02）。
 * <p>
 * 核心契约：
 * 1. 触发门控：仅当 {@code history.size() > 0} 且 {@code retrievalSource != "none"}，
 *    且当前提问命中指代/省略词（它/这个/上面/改成/继续/换成/加上/再/优化/为什么/it/this/that/above 等）或长度 {@code < 40} 字时触发；
 * 2. 预算控制：仅截取最近 3 轮对话上下文并严格限制在 {@code < 1200} tokens 以内；
 * 3. 轻量调用：复用 {@code app.router.fast-model}（{@code max_tokens = 256}，记入 {@code llm_usage.module = "router"}），
 *    经 {@link StructuredOutputHelper} 输出结构化改写结果，硬超时 {@code 3s} 自动无损降级回原 query；
 * 4. 代码符号保留护栏：前置正则提取反引号代码、注解、错误码、包/配置点路径、版本号、驼峰与蛇形标识符；
 *    若模型改写结果遗漏任意关键代码符号，确定性补附至末尾，彻底杜绝精排/词法检索丢词。
 */
@Service
public class QueryRewriterService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriterService.class);

    public static final int SHORT_QUERY_THRESHOLD_CHARS = 40;
    public static final int MAX_RECENT_TURNS = 3;
    public static final int MAX_HISTORY_CONTEXT_TOKENS = 1150;
    public static final int REWRITE_MAX_TOKENS = 256;
    public static final Duration DEFAULT_REWRITE_TIMEOUT = Duration.ofSeconds(3);

    private static final int PER_ASSISTANT_MSG_MAX_CHARS = 700;
    private static final int PER_USER_MSG_MAX_CHARS = 400;

    static final String REWRITE_SYSTEM_PROMPT = """
            你是 DevKnowledge 开发知识平台的多轮对话指代消解与检索查询改写器。
            请结合近期对话上下文，将用户当前含有代词指代或上下文省略的追问，改写为一条语义完整、可独立用于知识库混合检索（BM25 + 向量）的查询语句。

            严格规则：
            1. 仅消解代词（如“它/这个/上面/刚才/前者/后者/it/this/that”）和补全省略的主体技术对象（如框架名、类名、模块名）。
            2. 必须 100% 原样保留用户当前提问中出现的所有代码符号、类名、方法名、注解（@xxx）、配置项、错误码、SQL 表名和版本号，严禁翻译或改写技术标识符。
            3. 若用户当前提问已经语义完整无需改写，请原样返回当前提问。
            4. 严禁回答问题本身，仅输出包含 rewritten_query 字段的 JSON 对象，例如：{"rewritten_query": "..."}。
            """;

    static final Map<String, Object> REWRITE_JSON_SCHEMA;

    static {
        Map<String, Object> prop = new LinkedHashMap<>();
        prop.put("type", "string");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("rewritten_query", prop);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        schema.put("required", List.of("rewritten_query"));
        schema.put("properties", properties);
        REWRITE_JSON_SCHEMA = Collections.unmodifiableMap(schema);
    }

    /** 中文指代词与追问省略线索词 */
    private static final List<String> ZH_COREF_AND_ELLIPSIS_CUES = List.of(
            "它", "它们", "这个", "这些", "那个", "那些", "上面", "上述", "前面", "刚才", "上次", "之前",
            "前者", "后者", "改成", "改为", "换成", "换用", "继续", "接着", "加上", "加个", "添加", "补充",
            "再加", "再写", "再来", "再给", "再", "还有", "另外", "顺便", "优化", "重构", "修复",
            "为什么", "为何", "怎么改", "同理", "同样"
    );

    /** 英文指代词与追问省略词（严格词边界匹配） */
    private static final Pattern EN_COREF_AND_ELLIPSIS_PATTERN = Pattern.compile(
            "(?i)\\b(it|its|this|that|these|those|above|previous|earlier|former|latter|instead|also|continue|optimize|refactor|why)\\b"
    );

    // ==================== 代码符号预提取正则（按跨度优先级依次提取防重叠） ====================

    /** 1. 反引号包裹的内联代码片段 */
    private static final Pattern BACKTICK_SYMBOL_PATTERN = Pattern.compile("`([^`\\r\\n]{1,96})`");

    /** 2. Java/TS/Python 注解与装饰器（如 @HiltViewModel、@TableName、@Transactional） */
    private static final Pattern ANNOTATION_SYMBOL_PATTERN = Pattern.compile("(?<![A-Za-z0-9_])@[A-Za-z_][A-Za-z0-9_.]*");

    /** 3. 标准报错码（如 SQLSTATE 42P01、HTTP 409、ORA-00942、TS2307、ECONNREFUSED、0x80070005、ERR_001） */
    private static final Pattern ERROR_CODE_PATTERN = Pattern.compile(
            "\\b(?:SQLSTATE\\s+[0-9A-Z]{5}|HTTP\\s+[45]\\d{2}|ORA-\\d{4,5}|TS\\d{4,5}|E[A-Z]{4,16}|0x[0-9a-fA-F]{2,16}|[A-Z]{2,8}[-_]\\d{2,6})\\b"
    );

    /** 4. 点分包名、类名、方法调用或配置项（如 hnsw.iterative_scan、androidx.lifecycle.ViewModel） */
    private static final Pattern DOTTED_SYMBOL_PATTERN = Pattern.compile(
            "\\b[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+\\b"
    );

    /** 5. 版本号（如 v2.20.0、V25、3.3.0、16.2.1-rc1） */
    private static final Pattern VERSION_SYMBOL_PATTERN = Pattern.compile(
            "\\b(?:[vV]\\d+(?:\\.\\d+)*(?:-[A-Za-z0-9.]+)?|\\d+\\.\\d+(?:\\.\\d+)+(?:-[A-Za-z0-9.]+)?)\\b"
    );

    /** 6. 蛇形与多段连字符技术标识（如 demo_sessions、tool_call_id、react-native-mmkv） */
    private static final Pattern SNAKE_OR_KEBAB_PATTERN = Pattern.compile(
            "\\b(?:[A-Za-z0-9]+(?:_[A-Za-z0-9]+)+|[A-Za-z][A-Za-z0-9]*(?:-[A-Za-z0-9]+)+)\\b"
    );

    /** 7. 驼峰/帕斯卡类名、方法名与专有技术名词（如 ViewModel、useState、SavedStateHandle、Hilt、Kotlin、RAG） */
    private static final Pattern CAMEL_OR_TECH_NOUN_PATTERN = Pattern.compile(
            "\\b(?:[a-z]+[A-Z][A-Za-z0-9]*|[A-Z][a-z0-9]+[A-Z][A-Za-z0-9]*|[A-Z]{2,}[a-z0-9]*|[A-Z][a-zA-Z0-9+#]{1,30})\\b"
    );

    /** 常见英文句首虚词/普通祈使动词停用表，避免误将普通英文代词/连词识别为代码符号 */
    private static final Set<String> NON_SYMBOL_ENGLISH_WORDS = Set.of(
            "it", "its", "this", "that", "these", "those", "above", "previous", "earlier", "former", "latter",
            "the", "and", "for", "with", "from", "into", "onto", "about", "what", "why", "how", "when", "where",
            "which", "who", "can", "could", "would", "should", "will", "may", "might", "please", "thanks",
            "change", "convert", "switch", "replace", "update", "modify", "make", "use", "using", "add", "plus",
            "fix", "optimize", "refactor", "continue", "explain", "show", "write", "create", "generate",
            "instead", "also", "then", "now", "here", "there", "more", "less", "same", "other", "another"
    );

    private final StructuredOutputHelper structuredOutputHelper;
    private final AiConfigService aiConfigService;
    private final TokenCounterService tokenCounterService;
    private final String baseFastModel;
    private final Duration baseRewriteTimeout;
    private volatile String fastModel;
    private volatile Duration rewriteTimeout;
    private volatile RuntimeConfigReader configReader;

    @Autowired
    public QueryRewriterService(StructuredOutputHelper structuredOutputHelper,
                                AiConfigService aiConfigService,
                                TokenCounterService tokenCounterService,
                                @Value("${app.router.fast-model:}") String fastModel) {
        this(structuredOutputHelper, aiConfigService, tokenCounterService, fastModel, DEFAULT_REWRITE_TIMEOUT);
    }

    public QueryRewriterService(StructuredOutputHelper structuredOutputHelper,
                                AiConfigService aiConfigService,
                                TokenCounterService tokenCounterService,
                                String fastModel,
                                Duration rewriteTimeout) {
        this.structuredOutputHelper = structuredOutputHelper;
        this.aiConfigService = aiConfigService;
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
        this.baseFastModel = fastModel != null ? fastModel.trim() : "";
        this.baseRewriteTimeout = (rewriteTimeout != null && !rewriteTimeout.isNegative() && !rewriteTimeout.isZero())
                ? rewriteTimeout
                : DEFAULT_REWRITE_TIMEOUT;
        this.fastModel = this.baseFastModel;
        this.rewriteTimeout = this.baseRewriteTimeout;
    }

    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader configReader) {
        this.configReader = configReader;
        if (configReader != null) {
            refreshFromConfig();
            configReader.registerListener("router.", this::refreshFromConfig);
        }
    }

    /**
     * 从动态运行配置中心刷新查询改写快速模型与超时时间。
     */
    public void refreshFromConfig() {
        RuntimeConfigReader reader = this.configReader;
        if (reader == null) {
            return;
        }
        String dynamicModel = reader.getString("router.fast_model", this.baseFastModel);
        this.fastModel = dynamicModel != null ? dynamicModel.trim() : "";
        long dynamicTimeoutMs = reader.getLong("router.llm_timeout_ms", this.baseRewriteTimeout.toMillis());
        this.rewriteTimeout = dynamicTimeoutMs > 0 ? Duration.ofMillis(dynamicTimeoutMs) : this.baseRewriteTimeout;
    }

    public String getFastModel() {
        return this.fastModel;
    }

    public Duration getRewriteTimeout() {
        return this.rewriteTimeout;
    }

    /**
     * 按多轮指代门控按需执行查询改写；不满足门控、配置缺失、超时（3s）或异常时无损返回原 query。
     */
    public Mono<RewriteResult> rewriteIfNeeded(UUID userId,
                                               String currentQuery,
                                               List<DemoMessage> history,
                                               String retrievalSource,
                                               UserAiConfig preloadedConfig) {
        String safeOriginal = currentQuery != null ? currentQuery.trim() : "";
        if (safeOriginal.isEmpty() || !shouldTriggerRewrite(safeOriginal, history, retrievalSource)) {
            return Mono.just(RewriteResult.unchanged(safeOriginal));
        }

        String truncatedContext = buildTruncatedHistoryContext(history, preloadedConfig != null ? preloadedConfig.getModel() : null);
        if (truncatedContext.isBlank()) {
            return Mono.just(RewriteResult.unchanged(safeOriginal));
        }

        List<String> extractedSymbols = extractCodeSymbols(safeOriginal);

        return resolveConfig(userId, preloadedConfig)
                .flatMap(baseConfig -> {
                    if (structuredOutputHelper == null) {
                        return Mono.just(RewriteResult.unchanged(safeOriginal));
                    }
                    UserAiConfig rewriteConfig = buildFastRewriteConfig(baseConfig);
                    String userPrompt = buildRewriteUserPrompt(truncatedContext, safeOriginal, extractedSymbols);
                    Duration effectiveTimeout = this.rewriteTimeout;

                    return structuredOutputHelper.generate(
                                    userId,
                                    rewriteConfig,
                                    LlmUsageService.MODULE_ROUTER,
                                    REWRITE_SYSTEM_PROMPT,
                                    userPrompt,
                                    REWRITE_JSON_SCHEMA,
                                    RewritePayload.class,
                                    REWRITE_MAX_TOKENS,
                                    effectiveTimeout)
                            .timeout(effectiveTimeout)
                            .map(payload -> {
                                String candidate = payload != null && payload.getRewrittenQuery() != null
                                        ? payload.getRewrittenQuery().trim()
                                        : "";
                                if (candidate.isEmpty()) {
                                    return RewriteResult.unchanged(safeOriginal);
                                }
                                String guarded = enforceSymbolPreservation(candidate, extractedSymbols);
                                boolean changed = !guarded.equals(safeOriginal);
                                return new RewriteResult(guarded, changed, extractedSymbols, false);
                            });
                })
                .defaultIfEmpty(RewriteResult.unchanged(safeOriginal))
                .onErrorResume(e -> {
                    log.warn("QueryRewriterService 改写超时或异常，已无损降级回原查询: type={}, msg={}",
                            e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage()));
                    return Mono.just(RewriteResult.degraded(safeOriginal, extractedSymbols));
                });
    }

    /**
     * 判断是否满足多轮指代消解触发条件：
     * 1) history 非空；
     * 2) retrievalSource != "none"；
     * 3) 命中中英文指代/省略词，或当前输入长度 < 40 字符。
     */
    public boolean shouldTriggerRewrite(String query, List<DemoMessage> history, String retrievalSource) {
        if (query == null || query.isBlank()) {
            return false;
        }
        if (history == null || history.isEmpty()) {
            return false;
        }
        if (retrievalSource != null && "none".equalsIgnoreCase(retrievalSource.trim())) {
            return false;
        }
        // 显式 /direct 命令无需检索知识库，跳过改写节省延迟与 Token
        String trimmed = query.trim();
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("/direct ")) {
            return false;
        }
        int charCount = trimmed.codePointCount(0, trimmed.length());
        if (charCount < SHORT_QUERY_THRESHOLD_CHARS) {
            return true;
        }
        return containsCoreferenceOrEllipsis(trimmed);
    }

    /**
     * 检测查询文本是否包含中英文指代词或追问省略线索词。
     */
    public boolean containsCoreferenceOrEllipsis(String query) {
        if (query == null || query.isBlank()) {
            return false;
        }
        for (String cue : ZH_COREF_AND_ELLIPSIS_CUES) {
            if (query.contains(cue)) {
                return true;
            }
        }
        return EN_COREF_AND_ELLIPSIS_PATTERN.matcher(query).find();
    }

    /**
     * 截取最近 3 轮（最多 6 条 user/assistant 消息）的纯净对话历史，并严格控制在 < 1200 tokens 预算以内。
     * 从最近一条消息向前回溯装填，确保紧邻上一轮的指代先行保留。
     */
    public String buildTruncatedHistoryContext(List<DemoMessage> history, String model) {
        if (history == null || history.isEmpty()) {
            return "";
        }

        List<DemoMessage> validMessages = new ArrayList<>();
        for (DemoMessage msg : history) {
            if (msg == null || msg.getContent() == null || msg.getContent().isBlank()) {
                continue;
            }
            String role = msg.getRole() != null ? msg.getRole().trim().toLowerCase(Locale.ROOT) : "";
            if ("user".equals(role) || "assistant".equals(role)) {
                validMessages.add(msg);
            }
        }
        if (validMessages.isEmpty()) {
            return "";
        }

        int maxMessages = MAX_RECENT_TURNS * 2;
        int startIdx = Math.max(0, validMessages.size() - maxMessages);
        List<DemoMessage> recentWindow = validMessages.subList(startIdx, validMessages.size());

        List<String> selectedLinesReversed = new ArrayList<>(recentWindow.size());
        int usedTokens = 0;

        for (int i = recentWindow.size() - 1; i >= 0; i--) {
            DemoMessage msg = recentWindow.get(i);
            String role = "assistant".equalsIgnoreCase(msg.getRole()) ? "Assistant" : "User";
            int charCap = "Assistant".equals(role) ? PER_ASSISTANT_MSG_MAX_CHARS : PER_USER_MSG_MAX_CHARS;
            String cleanText = compactHistoricalContent(msg.getContent(), charCap);
            if (cleanText.isEmpty()) {
                continue;
            }

            String formattedLine = role + ": " + cleanText;
            int lineTokens = tokenCounterService.countTokens(formattedLine, model) + 4;

            if (usedTokens + lineTokens > MAX_HISTORY_CONTEXT_TOKENS) {
                int remainingBudget = MAX_HISTORY_CONTEXT_TOKENS - usedTokens - 8;
                if (remainingBudget > 32 && selectedLinesReversed.isEmpty()) {
                    // 至少保证紧邻上一条消息截断后入选
                    String tighter = truncateToTokenBudget(formattedLine, remainingBudget, model);
                    if (!tighter.isBlank()) {
                        selectedLinesReversed.add(tighter);
                    }
                }
                break;
            }

            selectedLinesReversed.add(formattedLine);
            usedTokens += lineTokens;
        }

        Collections.reverse(selectedLinesReversed);
        return String.join("\n", selectedLinesReversed);
    }

    /**
     * 正则预提取查询中的关键代码符号（反引号、注解、错误码、点路径、版本号、蛇形/连字符、驼峰/技术专有名词）。
     * 采用字符区间去重防重叠，避免同时提取父符号与子串碎片。
     */
    public List<String> extractCodeSymbols(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        List<int[]> occupiedSpans = new ArrayList<>();
        List<SymbolToken> found = new ArrayList<>();

        // 1. 反引号代码片段：`...`
        Matcher backtickMatcher = BACKTICK_SYMBOL_PATTERN.matcher(query);
        while (backtickMatcher.find()) {
            int start = backtickMatcher.start();
            int end = backtickMatcher.end();
            String inner = backtickMatcher.group(1).trim();
            if (!inner.isEmpty()) {
                occupiedSpans.add(new int[]{start, end});
                found.add(new SymbolToken(start, inner));
            }
        }

        // 2. 注解/装饰器
        collectNonOverlapping(query, ANNOTATION_SYMBOL_PATTERN, occupiedSpans, found, false);
        // 3. 错误码
        collectNonOverlapping(query, ERROR_CODE_PATTERN, occupiedSpans, found, false);
        // 4. 点分路径/API/配置键
        collectNonOverlapping(query, DOTTED_SYMBOL_PATTERN, occupiedSpans, found, false);
        // 5. 版本号
        collectNonOverlapping(query, VERSION_SYMBOL_PATTERN, occupiedSpans, found, false);
        // 6. 蛇形与多段连字符标识
        collectNonOverlapping(query, SNAKE_OR_KEBAB_PATTERN, occupiedSpans, found, false);
        // 7. 驼峰标识符与专有技术名词（过滤普通英文虚词）
        collectNonOverlapping(query, CAMEL_OR_TECH_NOUN_PATTERN, occupiedSpans, found, true);

        if (found.isEmpty()) {
            return List.of();
        }

        found.sort((a, b) -> Integer.compare(a.position(), b.position()));
        Map<String, String> uniqueByLower = new LinkedHashMap<>();
        for (SymbolToken token : found) {
            String normalizedKey = token.symbol().toLowerCase(Locale.ROOT);
            uniqueByLower.putIfAbsent(normalizedKey, token.symbol());
        }
        return List.copyOf(uniqueByLower.values());
    }

    /**
     * 代码符号保留护栏后置校验：若模型输出遗漏预提取的关键代码符号，按原出现顺序确定性补附至末尾。
     */
    public String enforceSymbolPreservation(String rewrittenQuery, List<String> requiredSymbols) {
        String base = rewrittenQuery != null ? rewrittenQuery.trim() : "";
        if (base.isEmpty() || requiredSymbols == null || requiredSymbols.isEmpty()) {
            return base;
        }

        String lowerBase = base.toLowerCase(Locale.ROOT);
        Set<String> missing = new LinkedHashSet<>();
        for (String symbol : requiredSymbols) {
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            String trimmedSym = symbol.trim();
            if (!lowerBase.contains(trimmedSym.toLowerCase(Locale.ROOT))) {
                missing.add(trimmedSym);
            }
        }

        if (missing.isEmpty()) {
            return base;
        }
        return base + " " + String.join(" ", missing);
    }

    UserAiConfig buildFastRewriteConfig(UserAiConfig source) {
        UserAiConfig copy = new UserAiConfig();
        copy.setId(source.getId());
        copy.setUserId(source.getUserId());
        copy.setProvider(source.getProvider());
        copy.setName(source.getName());
        copy.setBaseUrl(source.getBaseUrl());
        copy.setApiKey(source.getApiKey());
        copy.setSourceType(source.getSourceType());
        copy.setGrantId(source.getGrantId());
        copy.setModels(source.getModels() != null ? new ArrayList<>(source.getModels()) : null);
        String activeFastModel = this.fastModel;
        boolean hasFastModel = activeFastModel != null && !activeFastModel.isEmpty();
        boolean allowFastModel = hasFastModel
                && (source.getGrantId() == null
                || (source.getModels() != null && source.getModels().contains(activeFastModel)));
        copy.setModel(allowFastModel ? activeFastModel : source.getModel());
        copy.setMaxTokens(REWRITE_MAX_TOKENS);
        copy.setIsActive(source.getIsActive());
        return copy;
    }

    private Mono<UserAiConfig> resolveConfig(UUID userId, UserAiConfig preloadedConfig) {
        if (preloadedConfig != null) {
            return Mono.just(preloadedConfig);
        }
        if (aiConfigService == null || userId == null) {
            return Mono.empty();
        }
        return aiConfigService.getActiveDecryptedConfig(userId);
    }

    private String buildRewriteUserPrompt(String historyContext, String currentQuery, List<String> symbols) {
        StringBuilder sb = new StringBuilder();
        sb.append("【近期对话上下文（近 3 轮）】\n")
                .append(historyContext)
                .append("\n\n【当前用户追问】\n")
                .append(currentQuery);
        if (symbols != null && !symbols.isEmpty()) {
            sb.append("\n\n【必须保留的关键技术符号】\n")
                    .append(String.join(", ", symbols));
        }
        sb.append("\n\n请输出改写后的独立查询 JSON：");
        return sb.toString();
    }

    private static void collectNonOverlapping(String text,
                                              Pattern pattern,
                                              List<int[]> occupiedSpans,
                                              List<SymbolToken> found,
                                              boolean filterCommonEnglishWords) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            if (overlapsAny(start, end, occupiedSpans)) {
                continue;
            }
            String token = matcher.group().trim();
            if (token.isEmpty()) {
                continue;
            }
            if (filterCommonEnglishWords && !isLikelyTechIdentifier(token)) {
                continue;
            }
            occupiedSpans.add(new int[]{start, end});
            found.add(new SymbolToken(start, token));
        }
    }

    private static boolean isLikelyTechIdentifier(String token) {
        String lower = token.toLowerCase(Locale.ROOT);
        if (NON_SYMBOL_ENGLISH_WORDS.contains(lower)) {
            return false;
        }
        // 含内部大写（驼峰/帕斯卡，如 ViewModel、useState）、全大写缩写（RAG、SSE、JWT）或含数字/+#（Vue3、C++）直接认定为技术符号
        boolean hasInternalUpper = false;
        for (int i = 1; i < token.length(); i++) {
            if (Character.isUpperCase(token.charAt(i))) {
                hasInternalUpper = true;
                break;
            }
        }
        if (hasInternalUpper) {
            return true;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isDigit(c) || c == '+' || c == '#') {
                return true;
            }
        }
        // 首字母大写的专有技术框架/库名（如 Hilt、Kotlin、React、Redis、Zustand、Docker），长度 >= 3
        return Character.isUpperCase(token.charAt(0)) && token.length() >= 3;
    }

    private static boolean overlapsAny(int start, int end, List<int[]> spans) {
        for (int[] span : spans) {
            if (start < span[1] && end > span[0]) {
                return true;
            }
        }
        return false;
    }

    private static String compactHistoricalContent(String content, int maxChars) {
        String stripped = DemoMessageService.stripReferenceData(content);
        String compact = stripped.replaceAll("\\s+", " ").trim();
        if (compact.length() <= maxChars) {
            return compact;
        }
        return compact.substring(0, maxChars) + "...";
    }

    private String truncateToTokenBudget(String text, int maxTokens, String model) {
        if (text == null || text.isBlank() || maxTokens <= 0) {
            return "";
        }
        int high = text.length();
        int low = 0;
        String best = "";
        while (low <= high) {
            int mid = (low + high) >>> 1;
            String sub = text.substring(0, mid);
            if (tokenCounterService.countTokens(sub, model) <= maxTokens) {
                best = sub;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return best.isEmpty() ? "" : best + "...";
    }

    private record SymbolToken(int position, String symbol) {
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RewritePayload {
        @JsonProperty("rewritten_query")
        private String rewrittenQuery;
    }

    public record RewriteResult(
            String effectiveQuery,
            boolean rewritten,
            List<String> preservedSymbols,
            boolean degradedOnError) {

        public static RewriteResult unchanged(String query) {
            return new RewriteResult(query != null ? query : "", false, List.of(), false);
        }

        public static RewriteResult degraded(String query, List<String> symbols) {
            return new RewriteResult(
                    query != null ? query : "",
                    false,
                    symbols != null ? List.copyOf(symbols) : List.of(),
                    true);
        }
    }
}
