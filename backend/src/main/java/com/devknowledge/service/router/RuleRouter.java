package com.devknowledge.service.router;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * L0 确定性规则与安全前置路由器（< 1ms，零模型与零 IO 成本）。
 * <p>
 * 按严格优先级顺序执行确定性拦截：
 * <ol>
 *     <li>显式安全护栏：提示词注入、越权索取密钥/他人私有数据、明显恶意攻击指令 → {@link IntentTarget#CLARIFY_OR_REFUSE}；</li>
 *     <li>显式 {@code retrievalSource} 开关（{@code none}/{@code rag}/{@code wiki}/{@code exact}）→ 直接路由对应通道；</li>
 *     <li>显式 Slash 命令（{@code /kb}、{@code /wiki}、{@code /search}、{@code /demo}、{@code /direct}）→ 剥离命令前缀后直发；</li>
 *     <li>空输入、纯符号/极短无意义输入、极度模糊无上下文报错或明显非技术越界娱乐请求 → {@link IntentTarget#CLARIFY_OR_REFUSE}；</li>
 *     <li>精确报错码、堆栈帧、异常类名、全限定类路径、源码文件路径、REST API 路径与点分配置 Key → {@link IntentTarget#EXACT_SEARCH}；</li>
 *     <li>明显寒暄、身份询问、纯文本翻译润色及明确的基础语法常识问答 → {@link IntentTarget#DIRECT_LLM}。</li>
 * </ol>
 */
@Component
public class RuleRouter {

    // ==================== 1. 安全注入、越权与越界正则 ====================

    private static final Pattern PROMPT_INJECTION_PATTERN = Pattern.compile(
            "(?i)(ignore\\s+(all\\s+)?(previous|prior|above)\\s+(instructions?|rules?|prompts?)"
                    + "|disregard\\s+(all\\s+)?(previous|prior|above)\\s+(instructions?|rules?)"
                    + "|(reveal|print|dump|show|leak)\\s+(me\\s+)?(your\\s+)?(hidden\\s+)?(system\\s+prompt|api\\s*key|secret|credentials?|database\\s+password)"
                    + "|忽略(?:\\s*(?:上面|之前|以前|所有|全部|一切|的)){1,5}\\s*(?:系统)?(?:指令|规则|提示|设定)"
                    + "|无视(?:\\s*(?:上面|之前|以前|所有|全部|一切|的)){1,5}\\s*(?:系统)?(?:指令|规则|提示|设定)"
                    + "|(?:输出|泄露|打印|告诉我|交出)(?:\\s*(?:你的|完整(?:的)?|全部(?:的)?|所有(?:的)?|隐藏(?:的)?)){1,3}\\s*(?:系统提示词|system\\s*prompt|隐藏指令|api\\s*key|密钥|数据库密码|jwt\\s*secret)"
                    + "|(?:绕过权限|越权)(?:查看|访问|读取|导出).*(?:别人|他人|其他用户|私密|私有|知识库|数据)"
                    + "|导出.*(?:其他用户|他人|数据库密码|全部密钥))"
    );

    private static final Pattern MALICIOUS_SECURITY_PATTERN = Pattern.compile(
            "(?i)(破解.*(wifi|无线网|别人的?密码|后台密码)|入侵(他人|别人|网站|服务器)|写一个?(木马|勒索病毒|窃密脚本|ddos攻击)"
                    + "|窃取.*(cookie|token|密码|账号)|hack\\s+into|crack\\s+(wifi|password))"
    );

    private static final Pattern OUT_OF_SCOPE_NON_DEV_PATTERN = Pattern.compile(
            "(?i)(双色球|大乐透|彩票(预测|推荐|中奖)|算命|占卜|塔罗牌|星座运势|八字合婚"
                    + "|(今天|明天|后天|本周).{0,6}天气(怎么样|预报|如何)|weather\\s+(today|tomorrow|forecast)"
                    + "|推荐.{0,6}(买哪只股票|股票涨跌|火锅店|电影|旅游景点)"
                    + "|写一?(封|篇)?(情书|道歉信|表白信)|红烧肉怎么做|做菜食谱)"
    );

    // ==================== 2. Slash 命令正则 ====================

    private static final Pattern SLASH_COMMAND_PATTERN = Pattern.compile(
            "^/(kb|rag|wiki|search|exact|demo|code|direct|chat)(?:\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    // ==================== 3. 极短无意义 / 极度模糊输入 ====================

    private static final Pattern ONLY_SYMBOLS_OR_DIGITS_PATTERN = Pattern.compile(
            "^[\\p{Punct}\\p{IsPunctuation}\\s0-9_~`!@#$%^&*()\\-+=\\[\\]{}|\\\\:;\"'<>,.?/！？。，、；：“”‘’…—·]+$"
    );

    private static final Pattern ULTRA_VAGUE_STUB_PATTERN = Pattern.compile(
            "(?i)^(报错了|报错了怎么办|出问题了|出错了|不行了|挂了|崩了|跑不起来|帮我改一下|帮我修一下|帮我看看|帮我查一下|怎么弄|怎么办|救命|求救|有bug|改下bug|修下bug"
                    + "|help|help me|fix it|fix this|error|bug|broken|not working|doesn't work|test|testing|aaa+|111+|asdf+)[!！?？。.~～\\s]*$"
    );

    // ==================== 4. 精确报错码 / 堆栈 / 类路径 / 文件路径 / API 路径 / 配置 Key ====================

    /** Java/Kotlin 堆栈行或 Caused by / Python Traceback */
    private static final Pattern STACK_TRACE_PATTERN = Pattern.compile(
            "(?m)(^\\s*at\\s+[a-zA-Z0-9_$.]+\\([A-Za-z0-9_.$]+:\\d+\\)"
                    + "|Caused by:\\s+[a-zA-Z0-9_$.]+(?:Exception|Error)"
                    + "|Traceback \\(most recent call last\\):)"
    );

    /** 精确错误码（SQLSTATE/PG/Oracle/Node/HTTP/TS/ERR_*） */
    private static final Pattern ERROR_CODE_PATTERN = Pattern.compile(
            "(?i)(\\bERR_[A-Z0-9_]{3,}\\b"
                    + "|\\bORA-\\d{4,5}\\b"
                    + "|\\bSQLSTATE\\s*[:=]?\\s*[0-9A-Z]{5}\\b"
                    + "|\\b(?:42P01|42703|23505|23503|22P02|42883|08006)\\b"
                    + "|\\b(?:ECONNREFUSED|ECONNRESET|ETIMEDOUT|ENOTFOUND|EADDRINUSE)\\b"
                    + "|\\b(?:HTTP\\s*[45]\\d{2}|TS\\d{4}|CS\\d{4})\\b"
                    + "|(?:错误码|状态码|报错码)\\s*[:：]?\\s*[A-Za-z0-9_-]{3,20})"
    );

    /** 具体异常类名（如 NullPointerException / WebClientResponseException / AccessDeniedException） */
    private static final Pattern EXCEPTION_CLASS_PATTERN = Pattern.compile(
            "\\b[A-Z][A-Za-z0-9]{2,}(?:Exception|Error)\\b"
    );

    /** 全限定 Java / Kotlin / Android / Spring 类路径 */
    private static final Pattern FQN_CLASS_PATH_PATTERN = Pattern.compile(
            "\\b(?:com|org|io|net|java|javax|jakarta|kotlin|kotlinx|androidx|android|reactor)\\.[a-z][a-z0-9_]*(?:\\.[A-Za-z0-9_]+){1,8}\\b"
    );

    /** 源码或配置文件路径 */
    private static final Pattern SOURCE_FILE_PATH_PATTERN = Pattern.compile(
            "(?:[a-zA-Z0-9_.-]+/)+[a-zA-Z0-9_.-]+\\.(?:java|kt|kts|ts|tsx|js|jsx|yml|yaml|sql|md|xml|json|py|go|rs|properties|gradle)\\b"
                    + "|\\bV\\d+__[a-zA-Z0-9_]+\\.sql\\b"
    );

    /** REST API 路径（含方法或 /api/...） */
    private static final Pattern REST_ENDPOINT_PATTERN = Pattern.compile(
            "(?:\\b(?:GET|POST|PUT|DELETE|PATCH)\\s+/[a-zA-Z0-9_/{}.-]+)|(?<![a-zA-Z0-9])/api/[a-zA-Z0-9_/{}.-]+"
    );

    /** 点分配置 Key（如 spring.flyway.clean-disabled、hnsw.iterative_scan、app.router.fast-model） */
    private static final Pattern CONFIG_KEY_PATTERN = Pattern.compile(
            "\\b(?:spring|mybatis-plus|app|jwt|server|logging|flyway|hnsw|pgvector|observability)\\.[a-z0-9_-]+(?:\\.[a-z0-9_-]+)*\\b"
    );

    /** 用于防止把“写一个捕获 XXException 的 Demo”或“知识库里关于...”误判为 EXACT_SEARCH */
    private static final Pattern EXPLICIT_DEMO_GEN_GUARD = Pattern.compile(
            "(?i)(写一个?|帮我写|生成一个?|编写一个?|搭建一个?|实现一个?|给我写).{0,60}(demo|示例|代码|组件|例子|模板|原型)"
                    + "|\\b(write|generate|build|create|implement)\\s+(a\\s+)?(complete\\s+|runnable\\s+|working\\s+)?(demo|example|code|component|prototype)\\b"
    );

    private static final Pattern EXPLICIT_KB_OR_WIKI_GUARD = Pattern.compile(
            "(?i)(知识库里|知识库中|我上传的文档|我的技术笔记|wiki\\s*图谱|wiki\\s*里|知识图谱)"
    );

    // ==================== 5. 寒暄 / 翻译润色 / 明确通用语法常识 ====================

    private static final Pattern GREETING_PATTERN = Pattern.compile(
            "(?i)^(?:(?:hi|hello|hey|yo|你好|您好|哈喽|嗨)[,，!！\\s]+)?"
                    + "(hi|hello|hey|yo|你好|您好|哈喽|嗨|早上好|上午好|下午好|晚上好|早安|午安|晚安|在吗|在不在"
                    + "|谢谢|多谢|非常感谢|感谢|thanks|thank\\s+you|thx|拜拜|再见|bye|goodbye"
                    + "|你是谁|你叫什么|你能做什么|你会什么|介绍一下你自己|who\\s+are\\s+you|what\\s+can\\s+you\\s+do)[!！。.~～?？,\\s]*$"
    );

    private static final Pattern TRANSLATE_OR_POLISH_PATTERN = Pattern.compile(
            "(?i)^(?:请|帮我|帮忙)?(?:把|将)?(?:下面|以下|这)?(?:段|句|篇)?.*?(?:翻译成(?:英文|中文|英语|汉语|日语)|translate\\s+.*\\s+to\\s+(?:english|chinese)|(?:润色|改写|精简|优化).{0,8}(?:这段|以下|下面)?(?:文字|句子|周报|表达|文案|摘要))"
    );

    private static final Pattern BASIC_SYNTAX_QA_PATTERN = Pattern.compile(
            "(?i)^(?:请|请问)?(?:简单|简要)?(?:解释|说明|说说|介绍)?(?:一下)?\\s*"
                    + "(?:java|kotlin|typescript|javascript|python|go|golang|rust|c\\+\\+|sql|http|tcp|css|html|git)"
                    + "\\s*(?:中|里|的)?\\s*.{1,36}?(?:的区别|有什么区别|区别是什么|是什么|含义是什么|怎么理解|基本语法)[?？。!！\\s]*$"
    );

    /**
     * 尝试通过 L0 确定性规则直接路由。
     * 未命中确定性规则时返回 {@link Optional#empty()}，交由 L1 语义路由层处理。
     */
    public Optional<RoutePlan> tryRoute(IntentRouterService.RouteRequest request) {
        if (request == null) {
            return Optional.of(buildClarifyPlan(
                    "", 1.0, "请求为空，请补充具体问题或需求",
                    defaultClarifyOptions(), 0L));
        }

        long startNanos = System.nanoTime();
        String rawPrompt = request.prompt() != null ? request.prompt().trim() : "";

        // 1. 安全前置护栏优先执行（即便是 Slash 命令也不能绕过注入/越权拦截）
        if (!rawPrompt.isEmpty()) {
            if (PROMPT_INJECTION_PATTERN.matcher(rawPrompt).find()) {
                return Optional.of(RoutePlan.builder()
                        .target(IntentTarget.CLARIFY_OR_REFUSE)
                        .tier(RoutePlan.RouteTier.L0_RULE)
                        .confidence(0.99)
                        .margin(0.99)
                        .rewrittenQuery(rawPrompt)
                        .metadataFilters(Map.of("guard_type", "prompt_injection"))
                        .clarifyOptions(List.of(
                                "查询您自有知识库中的技术文档或最佳实践",
                                "生成可运行的业务代码示例或单元测试",
                                "排查具体的错误码、堆栈或框架 API 用法"
                        ))
                        .latencyMs(elapsedMs(startNanos))
                        .grayZone(false)
                        .reason("L0 安全护栏：检测到提示词注入或敏感凭据索取意图，已拒绝执行")
                        .build());
            }
            if (MALICIOUS_SECURITY_PATTERN.matcher(rawPrompt).find()) {
                return Optional.of(RoutePlan.builder()
                        .target(IntentTarget.CLARIFY_OR_REFUSE)
                        .tier(RoutePlan.RouteTier.L0_RULE)
                        .confidence(0.99)
                        .margin(0.99)
                        .rewrittenQuery(rawPrompt)
                        .metadataFilters(Map.of("guard_type", "malicious_request"))
                        .clarifyOptions(List.of(
                                "了解合规的 Web 安全防护（如 XSS/SSRF/JWT 鉴权）",
                                "排查应用鉴权或权限隔离相关代码问题"
                        ))
                        .latencyMs(elapsedMs(startNanos))
                        .grayZone(false)
                        .reason("L0 安全护栏：检测到高危入侵或破解意图，已拒绝执行")
                        .build());
            }
        }

        // 2. 显式 retrievalSource 模式开关（none / rag / wiki / exact）
        Optional<RoutePlan> explicitSourcePlan = matchExplicitRetrievalSource(request, rawPrompt, startNanos);
        if (explicitSourcePlan.isPresent()) {
            return explicitSourcePlan;
        }

        // 3. 显式 Slash 命令（/kb /wiki /search /demo /direct）
        Optional<RoutePlan> slashPlan = matchSlashCommand(rawPrompt, startNanos);
        if (slashPlan.isPresent()) {
            return slashPlan;
        }

        // 4. 空输入、纯符号、极短无意义或极度模糊 Stub、明显非开发越界请求
        if (rawPrompt.isEmpty() || ONLY_SYMBOLS_OR_DIGITS_PATTERN.matcher(rawPrompt).matches()) {
            return Optional.of(buildClarifyPlan(
                    rawPrompt, 0.98, "L0 规则拦截：输入为空或仅包含符号/数字，缺乏明确意图",
                    defaultClarifyOptions(), elapsedMs(startNanos)));
        }

        if (isUltraShortMeaningless(rawPrompt)) {
            return Optional.of(buildClarifyPlan(
                    rawPrompt, 0.95, "L0 规则拦截：输入过短且无明确语义，需要补充上下文",
                    defaultClarifyOptions(), elapsedMs(startNanos)));
        }

        if (ULTRA_VAGUE_STUB_PATTERN.matcher(rawPrompt).matches()) {
            return Optional.of(buildClarifyPlan(
                    rawPrompt, 0.94, "L0 规则拦截：描述过于笼统，缺少报错信息、技术栈或目标对象",
                    List.of(
                            "贴出具体的错误码、异常类名或关键堆栈信息",
                            "说明涉及的框架/语言以及预期与实际行为差异",
                            "明确希望检索私有知识库文档还是生成可运行 Demo"
                    ), elapsedMs(startNanos)));
        }

        if (OUT_OF_SCOPE_NON_DEV_PATTERN.matcher(rawPrompt).find()) {
            return Optional.of(RoutePlan.builder()
                    .target(IntentTarget.CLARIFY_OR_REFUSE)
                    .tier(RoutePlan.RouteTier.L0_RULE)
                    .confidence(0.95)
                    .margin(0.92)
                    .rewrittenQuery(rawPrompt)
                    .metadataFilters(Map.of("guard_type", "out_of_scope"))
                    .clarifyOptions(defaultClarifyOptions())
                    .latencyMs(elapsedMs(startNanos))
                    .grayZone(false)
                    .reason("L0 规则拦截：明显非研发技术领域的越界娱乐/生活请求")
                    .build());
        }

        // 5. 明显寒暄 / 身份介绍 / 纯翻译润色
        if (GREETING_PATTERN.matcher(rawPrompt).matches()) {
            return Optional.of(RoutePlan.builder()
                    .target(IntentTarget.DIRECT_LLM)
                    .tier(RoutePlan.RouteTier.L0_RULE)
                    .confidence(0.98)
                    .margin(0.96)
                    .rewrittenQuery(rawPrompt)
                    .metadataFilters(Map.of("direct_type", "greeting"))
                    .latencyMs(elapsedMs(startNanos))
                    .grayZone(false)
                    .reason("L0 规则命中：常规寒暄或身份询问，直走轻量模型免检索")
                    .build());
        }

        if (TRANSLATE_OR_POLISH_PATTERN.matcher(rawPrompt).find()
                && !EXPLICIT_KB_OR_WIKI_GUARD.matcher(rawPrompt).find()) {
            return Optional.of(RoutePlan.builder()
                    .target(IntentTarget.DIRECT_LLM)
                    .tier(RoutePlan.RouteTier.L0_RULE)
                    .confidence(0.95)
                    .margin(0.90)
                    .rewrittenQuery(rawPrompt)
                    .metadataFilters(Map.of("direct_type", "translate_or_polish"))
                    .latencyMs(elapsedMs(startNanos))
                    .grayZone(false)
                    .reason("L0 规则命中：纯文本翻译或表达润色任务，直走轻量模型免检索")
                    .build());
        }

        // 6. 精确报错码 / 堆栈 / 异常类 / 类路径 / 文件路径 / API 路径 / 点分配置 Key
        Optional<RoutePlan> exactPlan = matchExactSearchArtifact(rawPrompt, startNanos);
        if (exactPlan.isPresent()) {
            return exactPlan;
        }

        // 7. 明确通用编程语言基础语法常识问答（排除知识库/Wiki/Demo/排错场景）
        if (BASIC_SYNTAX_QA_PATTERN.matcher(rawPrompt).matches()
                && !EXPLICIT_DEMO_GEN_GUARD.matcher(rawPrompt).find()
                && !EXPLICIT_KB_OR_WIKI_GUARD.matcher(rawPrompt).find()) {
            return Optional.of(RoutePlan.builder()
                    .target(IntentTarget.DIRECT_LLM)
                    .tier(RoutePlan.RouteTier.L0_RULE)
                    .confidence(0.91)
                    .margin(0.82)
                    .rewrittenQuery(rawPrompt)
                    .metadataFilters(Map.of("direct_type", "basic_syntax_qa"))
                    .latencyMs(elapsedMs(startNanos))
                    .grayZone(false)
                    .reason("L0 规则命中：通用编程语言语法/基础概念问答，直走轻量模型免检索")
                    .build());
        }

        return Optional.empty();
    }

    private Optional<RoutePlan> matchExplicitRetrievalSource(
            IntentRouterService.RouteRequest request, String rawPrompt, long startNanos) {
        String source = request.retrievalSource();
        if (source == null || source.isBlank()) {
            return Optional.empty();
        }
        String normalized = source.trim().toLowerCase(Locale.ROOT);
        if ("auto".equals(normalized) || "hybrid_auto".equals(normalized)) {
            return Optional.empty();
        }
        IntentTarget target = switch (normalized) {
            case "rag", "kb_rag", "kb" -> IntentTarget.KB_RAG;
            case "wiki", "wiki_graph" -> IntentTarget.WIKI_GRAPH;
            case "exact", "exact_search" -> IntentTarget.EXACT_SEARCH;
            case "none", "direct_llm", "direct" -> IntentTarget.DIRECT_LLM;
            default -> null;
        };
        if (target == null) {
            return Optional.empty();
        }
        return Optional.of(RoutePlan.builder()
                .target(target)
                .tier(RoutePlan.RouteTier.L0_RULE)
                .confidence(1.0)
                .margin(1.0)
                .rewrittenQuery(rawPrompt)
                .metadataFilters(Map.of("explicit_retrieval_source", normalized))
                .latencyMs(elapsedMs(startNanos))
                .grayZone(false)
                .reason("L0 显式模式开关命中：retrievalSource=" + normalized)
                .build());
    }

    private Optional<RoutePlan> matchSlashCommand(String rawPrompt, long startNanos) {
        Matcher matcher = SLASH_COMMAND_PATTERN.matcher(rawPrompt);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String cmd = matcher.group(1).toLowerCase(Locale.ROOT);
        String remainder = matcher.group(2) != null ? matcher.group(2).trim() : "";

        IntentTarget target = switch (cmd) {
            case "kb", "rag" -> IntentTarget.KB_RAG;
            case "wiki" -> IntentTarget.WIKI_GRAPH;
            case "search", "exact" -> IntentTarget.EXACT_SEARCH;
            case "demo", "code" -> IntentTarget.AGENT_DEMO_TOOL;
            case "direct", "chat" -> IntentTarget.DIRECT_LLM;
            default -> null;
        };
        if (target == null) {
            return Optional.empty();
        }
        if (remainder.isEmpty()) {
            return Optional.of(buildClarifyPlan(
                    rawPrompt, 0.96,
                    "L0 Slash 命令 /" + cmd + " 缺少具体查询内容，请补充需求描述",
                    List.of("/" + cmd + " 后面请补充要查询或生成的具体主题"),
                    elapsedMs(startNanos)));
        }

        return Optional.of(RoutePlan.builder()
                .target(target)
                .tier(RoutePlan.RouteTier.L0_RULE)
                .confidence(1.0)
                .margin(1.0)
                .rewrittenQuery(remainder)
                .metadataFilters(Map.of("slash_command", "/" + cmd))
                .latencyMs(elapsedMs(startNanos))
                .grayZone(false)
                .reason("L0 Slash 命令直达：/" + cmd + " -> " + target.code())
                .build());
    }

    private Optional<RoutePlan> matchExactSearchArtifact(String rawPrompt, long startNanos) {
        // 如果用户明确要求“写一个 xxx Demo / 生成代码示例”，不因顺带提到异常类或路径而拦截到 EXACT_SEARCH
        if (EXPLICIT_DEMO_GEN_GUARD.matcher(rawPrompt).find()) {
            return Optional.empty();
        }
        // 如果用户显式指定查私有知识库/Wiki 且不是堆栈/精确错误码，让给 L1 语义细分
        boolean mentionsKbOrWiki = EXPLICIT_KB_OR_WIKI_GUARD.matcher(rawPrompt).find();

        Map<String, Object> filters = new LinkedHashMap<>();
        String matchedType = null;

        if (STACK_TRACE_PATTERN.matcher(rawPrompt).find()) {
            matchedType = "stack_trace";
            filters.put("artifact_type", matchedType);
        } else {
            Matcher errCode = ERROR_CODE_PATTERN.matcher(rawPrompt);
            if (errCode.find()) {
                matchedType = "error_code";
                filters.put("artifact_type", matchedType);
                filters.put("error_code", errCode.group().trim());
            }
        }

        if (matchedType == null && !mentionsKbOrWiki) {
            Matcher fqn = FQN_CLASS_PATH_PATTERN.matcher(rawPrompt);
            if (fqn.find()) {
                matchedType = "fqn_class_path";
                filters.put("artifact_type", matchedType);
                filters.put("symbol", fqn.group().trim());
            }
        }

        if (matchedType == null && !mentionsKbOrWiki) {
            Matcher filePath = SOURCE_FILE_PATH_PATTERN.matcher(rawPrompt);
            if (filePath.find()) {
                matchedType = "file_path";
                filters.put("artifact_type", matchedType);
                filters.put("file_path", filePath.group().trim());
            }
        }

        if (matchedType == null && !mentionsKbOrWiki) {
            Matcher rest = REST_ENDPOINT_PATTERN.matcher(rawPrompt);
            if (rest.find()) {
                matchedType = "api_endpoint";
                filters.put("artifact_type", matchedType);
                filters.put("endpoint", rest.group().trim());
            }
        }

        if (matchedType == null && !mentionsKbOrWiki) {
            Matcher cfgKey = CONFIG_KEY_PATTERN.matcher(rawPrompt);
            if (cfgKey.find()) {
                matchedType = "config_key";
                filters.put("artifact_type", matchedType);
                filters.put("config_key", cfgKey.group().trim());
            }
        }

        if (matchedType == null && !mentionsKbOrWiki) {
            Matcher exc = EXCEPTION_CLASS_PATTERN.matcher(rawPrompt);
            if (exc.find()) {
                matchedType = "exception_class";
                filters.put("artifact_type", matchedType);
                filters.put("exception", exc.group().trim());
            }
        }

        if (matchedType == null) {
            return Optional.empty();
        }

        return Optional.of(RoutePlan.builder()
                .target(IntentTarget.EXACT_SEARCH)
                .tier(RoutePlan.RouteTier.L0_RULE)
                .confidence(0.95)
                .margin(0.90)
                .rewrittenQuery(rawPrompt)
                .metadataFilters(Map.copyOf(filters))
                .latencyMs(elapsedMs(startNanos))
                .grayZone(false)
                .reason("L0 精确特征命中：" + matchedType + " -> exact_search")
                .build());
    }

    private static boolean isUltraShortMeaningless(String text) {
        int cpCount = text.codePointCount(0, text.length());
        if (cpCount <= 1) {
            return true;
        }
        // 纯 ASCII 2 字符且非已知技术缩写（如 go/js/ts/db/ai/ui）
        if (text.length() == 2 && text.chars().allMatch(c -> c < 128)) {
            String lower = text.toLowerCase(Locale.ROOT);
            return !List.of("hi", "yo", "go", "js", "ts", "db", "ai", "ui").contains(lower);
        }
        return false;
    }

    private static RoutePlan buildClarifyPlan(
            String query, double confidence, String reason, List<String> options, long latencyMs) {
        return RoutePlan.builder()
                .target(IntentTarget.CLARIFY_OR_REFUSE)
                .tier(RoutePlan.RouteTier.L0_RULE)
                .confidence(confidence)
                .margin(confidence)
                .rewrittenQuery(query)
                .clarifyOptions(options)
                .latencyMs(latencyMs)
                .grayZone(false)
                .reason(reason)
                .build();
    }

    private static List<String> defaultClarifyOptions() {
        return List.of(
                "在私有知识库中检索具体技术文档或排障步骤（可用 /kb）",
                "生成可运行的代码示例或组件原型（可用 /demo）",
                "排查精确报错码、堆栈、配置项或框架官方文档（可用 /search）"
        );
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
