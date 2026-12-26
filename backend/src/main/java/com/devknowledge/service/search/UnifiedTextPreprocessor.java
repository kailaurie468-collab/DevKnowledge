package com.devknowledge.service.search;

import com.huaban.analysis.jieba.JiebaSegmenter.SegMode;
import com.huaban.analysis.jieba.SegToken;
import com.huaban.analysis.jieba.WordDictionary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 全站统一中文 + 代码分词与查询预处理器（Spring 单例 Bean）
 * <p>
 * 核心职责：
 * 1. 启动时一次性加载单例 Jieba 与自定义技术词典 {@code dict/dev-tech-dict.txt}，彻底杜绝重复实例化分词器；
 * 2. 编程语言特殊符号对称转写（入库与查询 100% 一致）：C++ → cpp、C# → csharp、.NET → dotnet、Node.js → nodejs、Vue.js/Next.js/React.js 等；
 * 3. 代码标识符双轨拆分：对 camelCase / PascalCase / snake_case / 字母数字混合词（如 ViewModelProvider、search_kb_vector、http2Client）
 *    同时保留全词与拆分后的小写子词，去重保序；
 * 4. 计算机核心单字白名单放行（树、锁、库、表、栈、堆、流、图、核、帧、页、键、值、链、网、端、包、类等），过滤无意义虚词单字；
 * 5. 提供 {@link #buildIndexText(String, String)}、{@link #buildWeightedIndexTokens(String, String)}（PG setweight A/B/C 三级赋权）
 *    以及 {@link #buildAnchorAndOrTsQueries(String)}（区分高区分度锚定子句 anchorTsQuery 与泛化 OR 子句 orTsQuery，防 tsquery 运算符注入）。
 */
@Component
public class UnifiedTextPreprocessor {

    private static final Logger log = LoggerFactory.getLogger(UnifiedTextPreprocessor.class);

    private static final String TECH_DICT_RESOURCE = "/dict/dev-tech-dict.txt";
    private static final int MAX_TOKEN_LENGTH = 50;

    /** 全局唯一底层 Jieba 实例（内部无状态，词典初始化完成后线程安全） */
    private static final com.huaban.analysis.jieba.JiebaSegmenter JIEBA_ENGINE;

    /** 自定义技术词典收录词集合（全小写），用于复合子词识别、Weight B 提权与查询锚定词筛选 */
    private static final Set<String> TECH_DICT_TERMS;

    /** 静态共享实例，兼容非 Spring 上下文（如历史无参单测 new JiebaSegmenter()）零重复初始化 */
    private static final UnifiedTextPreprocessor SHARED_INSTANCE;

    // ==================== 编程语言特殊符号对称转写正则 ====================

    /** ASP.NET -> aspdotnet */
    private static final Pattern ASP_DOTNET_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_])(?i:asp\\.net)(?![A-Za-z0-9_])");

    /** C++17 / C++20 等带标准号写法 -> cpp17 / cpp20 */
    private static final Pattern CPP_VERSION_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_])[cC]\\+\\+(?=[0-9]+(?![A-Za-z0-9_]))");

    /** C++ -> cpp */
    private static final Pattern CPP_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_])[cC]\\+\\+(?![A-Za-z0-9_])");

    /** C# -> csharp */
    private static final Pattern CSHARP_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_])[cC]#(?![A-Za-z0-9_])");

    /** F# -> fsharp */
    private static final Pattern FSHARP_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_])[fF]#(?![A-Za-z0-9_])");

    /** .NET -> dotnet（前置排除字母数字与下划线，避免误伤 java.net.Socket 或 example.net 域名） */
    private static final Pattern DOTNET_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_])\\.[nN][eE][tT](?![A-Za-z0-9_])");

    /** Node.js / Vue.js / Next.js / React.js 等主流 .js 技术栈规范转写 */
    private static final Pattern JS_FRAMEWORK_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_])(?i:(node|vue|next|react|nuxt|nest|express|three|solid|chart|driver|day|highlight|prism))\\.[jJ][sS](?![A-Za-z0-9_])");

    /** 规范化 *js 框架全词到基础词根的双轨映射（保证搜 Vue 与搜 Vue.js 双向 100% 互通且入库/查询一致） */
    private static final Map<String, String> JS_FRAMEWORK_STEMS = Map.ofEntries(
            Map.entry("nodejs", "node"),
            Map.entry("vuejs", "vue"),
            Map.entry("nextjs", "next"),
            Map.entry("reactjs", "react"),
            Map.entry("nuxtjs", "nuxt"),
            Map.entry("nestjs", "nest"),
            Map.entry("expressjs", "express"),
            Map.entry("threejs", "three"),
            Map.entry("solidjs", "solid"),
            Map.entry("chartjs", "chart"),
            Map.entry("driverjs", "driver"),
            Map.entry("dayjs", "day"),
            Map.entry("highlightjs", "highlight"),
            Map.entry("prismjs", "prism")
    );

    /** 转写后的核心语言专名集合（天然属于高区分度锚定词与 Weight A 符号） */
    private static final Set<String> TRANSLITERATED_TECH_SYMBOLS = Set.of(
            "cpp", "csharp", "fsharp", "dotnet", "aspdotnet",
            "nodejs", "vuejs", "nextjs", "reactjs", "nuxtjs", "nestjs", "expressjs", "threejs"
    );

    /**
     * 左到右统一词段扫描器：
     * - 分支 1：连续中文字符段（交由单例 Jieba SEARCH 模式 + 自定义技术词典切分）
     * - 分支 2：ASCII 代码标识符 / 英文词 / 版本号（保留原始大小写供驼峰与数字边界双轨拆分）
     * 其余所有标点与 tsquery 运算符（& | ! < > ( ) : * ' \ " ; 等）天然在此阶段被安全剥离。
     */
    private static final Pattern TOKEN_SPAN_PATTERN =
            Pattern.compile("[\\p{IsHan}]+|[A-Za-z0-9]+(?:[_.-][A-Za-z0-9]+)*");

    /** 代码标识符分隔符（下划线、连字符、点号） */
    private static final Pattern IDENTIFIER_DELIMITER_SPLIT = Pattern.compile("[_.-]+");

    /** 驼峰 / 帕斯卡 / 连续大写缩写词 / 字母与数字边界拆分 */
    private static final Pattern CAMEL_AND_DIGIT_BOUNDARY_SPLIT = Pattern.compile(
            "(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[A-Za-z])(?=[0-9])|(?<=[0-9])(?=[A-Za-z])");

    /** Markdown 标题行提取（用于从无独立 title 的 chunk 中提取章节标题升入 Weight A） */
    private static final Pattern MARKDOWN_HEADING_LINE = Pattern.compile("(?m)^\\s*#{1,6}\\s+(.+)$");

    /** Markdown 行内反引号代码符号提取（升入 Weight A） */
    private static final Pattern INLINE_CODE_SPAN = Pattern.compile("`([^`\\n]{2,80})`");

    /** 计算机领域高信息量单字中文白名单（严禁被单字过滤规则误杀） */
    private static final Set<String> SINGLE_CHAR_TECH_WHITELIST = Set.of(
            "树", "锁", "库", "表", "栈", "堆", "流", "图",
            "核", "帧", "页", "键", "值", "链", "网", "端",
            "包", "类", "列", "行", "池", "块", "桶", "簇",
            "源", "槽", "宏", "钩", "桥", "队"
    );

    /** 中英文停用词表 */
    private static final Set<String> STOP_WORDS = Set.of(
            // 中文停用词
            "的", "了", "在", "是", "我", "有", "和", "就", "不", "人", "都", "一", "一个",
            "上", "也", "很", "到", "说", "要", "去", "你", "会", "着", "没有", "看", "好",
            "自己", "这", "他", "她", "它", "们", "那", "里", "为", "什么", "怎么", "如何",
            "可以", "以", "能", "对", "但", "而", "或", "与", "及", "等", "之", "中",
            "把", "被", "让", "给", "从", "向", "又", "已", "只", "更", "最", "将",
            "其", "这个", "那个", "这些", "那些", "一些", "每个", "所有", "其他",
            "因为", "所以", "如果", "虽然", "但是", "然后", "因此", "不过", "而且",
            // 英文停用词
            "a", "an", "the", "is", "are", "was", "were", "be", "been", "being",
            "have", "has", "had", "do", "does", "did", "will", "would", "could",
            "should", "may", "might", "can", "shall", "to", "of", "in", "for",
            "on", "with", "at", "by", "from", "as", "into", "through", "during",
            "before", "after", "above", "below", "between", "and", "but", "or",
            "not", "no", "nor", "so", "if", "then", "than", "too", "very",
            "it", "its", "this", "that", "these", "those", "i", "me", "my",
            "we", "our", "you", "your", "he", "him", "his", "she", "her",
            "they", "them", "their", "what", "which", "who", "whom", "where",
            "when", "why", "how", "all", "each", "every", "both", "few",
            "more", "most", "other", "some", "such", "only", "own", "same"
    );

    static {
        TECH_DICT_TERMS = loadCustomTechDictionaryOnce();
        JIEBA_ENGINE = new com.huaban.analysis.jieba.JiebaSegmenter();
        SHARED_INSTANCE = new UnifiedTextPreprocessor();
    }

    public UnifiedTextPreprocessor() {
        // 词典与底层 Jieba 已在静态初始化块一次性完成加载，Spring 单例与测试共享同一引擎内核
    }

    /**
     * 获取全局共享实例（供历史无参构造器兼容委托，避免重复初始化 Jieba 词典）
     */
    public static UnifiedTextPreprocessor getSharedInstance() {
        return SHARED_INSTANCE;
    }

    /**
     * 从 classpath 安全读取自定义技术词典并注册到 Jieba WordDictionary 单例。
     * 自动过滤空行与 # 注释行（规避 jieba-analysis 1.0.2 loadUserDict 遇到注释行抛 NumberFormatException 的缺陷），
     * 并通过临时文件兼容 Spring Boot Fat JAR 运行环境。
     */
    private static synchronized Set<String> loadCustomTechDictionaryOnce() {
        Set<String> loadedTerms = new HashSet<>();
        Path tempDictFile = null;
        try (InputStream in = UnifiedTextPreprocessor.class.getResourceAsStream(TECH_DICT_RESOURCE)) {
            if (in == null) {
                log.warn("未找到自定义技术词典资源: {}", TECH_DICT_RESOURCE);
                return Collections.emptySet();
            }

            tempDictFile = Files.createTempFile("devknowledge-tech-", ".dict");
            int validLines = 0;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                 BufferedWriter writer = Files.newBufferedWriter(tempDictFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }
                    String[] parts = trimmed.split("[\\t ]+");
                    if (parts.length < 2) {
                        continue;
                    }
                    String word = parts[0].trim().toLowerCase(Locale.ROOT);
                    if (word.isEmpty()) {
                        continue;
                    }
                    // 校验词频合法数字，防止异常行阻断整份词典加载
                    Double.parseDouble(parts[1]);
                    writer.write(word);
                    writer.write(' ');
                    writer.write(parts[1]);
                    if (parts.length >= 3) {
                        writer.write(' ');
                        writer.write(parts[2]);
                    }
                    writer.newLine();
                    loadedTerms.add(word);
                    validLines++;
                }
            }

            if (validLines > 0) {
                WordDictionary.getInstance().loadUserDict(tempDictFile, StandardCharsets.UTF_8);
                log.info("UnifiedTextPreprocessor 已加载自定义技术词典: {} 条专业术语", validLines);
            }
        } catch (Exception e) {
            log.error("加载自定义技术词典失败，回退默认 Jieba 词库: {}", e.getMessage());
        } finally {
            if (tempDictFile != null) {
                try {
                    Files.deleteIfExists(tempDictFile);
                } catch (Exception ignored) {
                    // 忽略临时文件清理异常
                }
            }
        }
        return Collections.unmodifiableSet(loadedTerms);
    }

    // ==================== 核心分词与索引文本构建 ====================

    /**
     * 对输入文本执行统一预处理与分词，返回去重保序的词项列表。
     * 入库侧与查询侧严格共用此唯一管道，确保词项 100% 一致。
     */
    public List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String normalizedText = transliterateSpecialTerms(text);
        LinkedHashSet<String> deduplicated = new LinkedHashSet<>();

        Matcher matcher = TOKEN_SPAN_PATTERN.matcher(normalizedText);
        while (matcher.find()) {
            String span = matcher.group();
            if (span.isEmpty()) {
                continue;
            }
            if (isHanChar(span.codePointAt(0))) {
                expandCjkSpan(span, deduplicated);
            } else {
                expandAsciiSpan(span, deduplicated);
            }
        }
        return new ArrayList<>(deduplicated);
    }

    /**
     * 分词并返回空格分隔的预分词文本（兼容原有 JiebaSegmenter.segment 契约）
     */
    public String segment(String text) {
        List<String> tokens = tokenize(text);
        return tokens.isEmpty() ? "" : String.join(" ", tokens);
    }

    /**
     * 构建统一入库索引词串（标题词项优先 + 正文词项，去重保序，空格分隔）
     *
     * @param title   文档/章节/链接标题（可为 null）
     * @param content 正文或描述内容（可为 null）
     * @return 供 PostgreSQL simple tsvector 入库的规范词串
     */
    public String buildIndexText(String title, String content) {
        LinkedHashSet<String> combined = new LinkedHashSet<>();
        if (title != null && !title.isBlank()) {
            combined.addAll(tokenize(title));
        }
        if (content != null && !content.isBlank()) {
            combined.addAll(tokenize(content));
        }
        return combined.isEmpty() ? "" : String.join(" ", combined);
    }

    /**
     * 构建面向 PostgreSQL 原生 {@code setweight} 的 A / B / C 三级权重词串：
     * <ul>
     *     <li>Weight A (1.0)：标题词项 + Markdown 章节标题 + 行内反引号代码 + 驼峰/蛇形/转写代码标识符</li>
     *     <li>Weight B (0.5)：命中自定义技术词典 {@code dev-tech-dict.txt} 或计算机核心单字白名单的专业术语</li>
     *     <li>Weight C (0.2)：正文其余普通词汇</li>
     * </ul>
     * 每个词项按最高权重层级归入唯一槽位（A &gt; B &gt; C），三个槽位的并集与 {@link #buildIndexText(String, String)} 词项集合完全等价。
     */
    public WeightedIndexTokens buildWeightedIndexTokens(String title, String content) {
        LinkedHashSet<String> weightA = new LinkedHashSet<>();
        LinkedHashSet<String> weightB = new LinkedHashSet<>();
        LinkedHashSet<String> weightC = new LinkedHashSet<>();

        // 1. 显式标题全部进入 Weight A
        if (title != null && !title.isBlank()) {
            weightA.addAll(tokenize(title));
        }

        if (content != null && !content.isBlank()) {
            // 2. 正文内 Markdown # 标题行进入 Weight A
            Matcher headingMatcher = MARKDOWN_HEADING_LINE.matcher(content);
            while (headingMatcher.find()) {
                weightA.addAll(tokenize(headingMatcher.group(1)));
            }

            // 3. 正文内反引号包裹的代码标识符进入 Weight A
            Matcher codeMatcher = INLINE_CODE_SPAN.matcher(content);
            while (codeMatcher.find()) {
                weightA.addAll(tokenize(codeMatcher.group(1)));
            }

            // 4. 正文内复合代码标识符与编程语言转写符号进入 Weight A
            String transliteratedContent = transliterateSpecialTerms(content);
            Matcher spanMatcher = TOKEN_SPAN_PATTERN.matcher(transliteratedContent);
            while (spanMatcher.find()) {
                String span = spanMatcher.group();
                if (!span.isEmpty() && !isHanChar(span.codePointAt(0)) && isCodeIdentifierSpan(span)) {
                    LinkedHashSet<String> codeTokens = new LinkedHashSet<>();
                    expandAsciiSpan(span, codeTokens);
                    weightA.addAll(codeTokens);
                }
            }

            // 5. 扫描全量正文词项，未在 Weight A 的按技术词典/单字白名单分配至 Weight B 或 Weight C
            for (String token : tokenize(content)) {
                if (weightA.contains(token)) {
                    continue;
                }
                if (isTechnicalTerm(token)) {
                    weightB.add(token);
                } else {
                    weightC.add(token);
                }
            }
        }

        return new WeightedIndexTokens(
                String.join(" ", weightA),
                String.join(" ", weightB),
                String.join(" ", weightC)
        );
    }

    // ==================== 查询侧 tsquery 构建（双通道锚定 + 防运算符注入） ====================

    /**
     * 构建双通道检索所需的锚定子句（{@code anchorTsQuery}）与泛化 OR 子句（{@code orTsQuery}）。
     * <ul>
     *     <li>{@code anchorTsQuery}：优先提取查询中的高区分度代码标识符（驼峰/蛇形/数字混合类名、函数名、转写语言专名）；
     *         若查询无代码标识符，则退化提取自定义技术词典与单字技术白名单术语。用于 SQL LIMIT 前第一通道布尔锚定拦截，
     *         防止高频泛词水文将唯一命中罕见 API 的切片挤出候选池。</li>
     *     <li>{@code orTsQuery}：全量分词词项以单引号安全包裹后用 {@code |} 连接，保障语义泛化召回。</li>
     * </ul>
     * 所有词项均严格经过 {@link #quoteLexeme(String)} 转义，100% 免疫 {@code to_tsquery} 运算符语法注入。
     */
    public TsQueryPair buildAnchorAndOrTsQueries(String query) {
        if (query == null || query.isBlank()) {
            return TsQueryPair.empty();
        }

        String transliterated = transliterateSpecialTerms(query);
        LinkedHashSet<String> allTokens = new LinkedHashSet<>();
        LinkedHashSet<String> tier1SpecificCodeAnchors = new LinkedHashSet<>();
        LinkedHashSet<String> tier1FrameworkCamelAnchors = new LinkedHashSet<>();

        Matcher matcher = TOKEN_SPAN_PATTERN.matcher(transliterated);
        while (matcher.find()) {
            String span = matcher.group();
            if (span.isEmpty()) {
                continue;
            }
            if (isHanChar(span.codePointAt(0))) {
                expandCjkSpan(span, allTokens);
            } else {
                expandAsciiSpan(span, allTokens);
                if (span.length() <= MAX_TOKEN_LENGTH && isHighSpecificityCodeSpan(span)) {
                    String lowerWhole = span.toLowerCase(Locale.ROOT);
                    if (!STOP_WORDS.contains(lowerWhole)) {
                        if (isUltraSpecificCodeSymbol(span, lowerWhole)) {
                            tier1SpecificCodeAnchors.add(lowerWhole);
                        } else {
                            tier1FrameworkCamelAnchors.add(lowerWhole);
                        }
                    }
                }
            }
        }

        if (allTokens.isEmpty()) {
            return TsQueryPair.empty();
        }

        List<String> tokenList = new ArrayList<>(allTokens);
        String orTsQuery = tokenList.stream()
                .map(UnifiedTextPreprocessor::quoteLexeme)
                .collect(Collectors.joining(" | "));

        // 锚定词三级优选：
        // 1A) 超高区分度代码标识符（如 RequestSpanMapper、InstantTaskExecutorRule、search_kb_vector、http2Client、cpp/csharp/dotnet），不被同句框架名稀释；
        // 1B) 词典内双段驼峰 API/框架词（如 useEffect、FlatList、WebFlux）；
        // 2)  中文/英文技术词典专词与单字技术白名单（如 红黑树、乐观锁、pgvector、zustand）。
        LinkedHashSet<String> selectedAnchors = new LinkedHashSet<>();
        if (!tier1SpecificCodeAnchors.isEmpty()) {
            selectedAnchors.addAll(tier1SpecificCodeAnchors);
        } else if (!tier1FrameworkCamelAnchors.isEmpty()) {
            selectedAnchors.addAll(tier1FrameworkCamelAnchors);
        } else {
            // 若同时存在多字复合技术词（如“向量数据库”、“表单管理”），优先用最长的复合技术词锚定
            List<String> techMatches = tokenList.stream()
                    .filter(this::isTechnicalTerm)
                    .toList();
            int maxTechCpLen = techMatches.stream()
                    .mapToInt(t -> t.codePointCount(0, t.length()))
                    .max()
                    .orElse(0);
            if (maxTechCpLen >= 3) {
                techMatches.stream()
                        .filter(t -> t.codePointCount(0, t.length()) >= 3)
                        .forEach(selectedAnchors::add);
            } else if (maxTechCpLen >= 2) {
                techMatches.stream()
                        .filter(t -> t.codePointCount(0, t.length()) >= 2)
                        .forEach(selectedAnchors::add);
            } else {
                selectedAnchors.addAll(techMatches);
            }
        }

        List<String> anchorTokenList = new ArrayList<>(selectedAnchors);
        String anchorTsQuery = anchorTokenList.isEmpty()
                ? ""
                : anchorTokenList.stream()
                        .map(this::formatPgCompatibleAnchorClause)
                        .collect(Collectors.joining(" | "));

        return new TsQueryPair(anchorTsQuery, orTsQuery, List.copyOf(tokenList), List.copyOf(anchorTokenList));
    }

    /**
     * 构建 OR 语义的 tsquery 表达式（所有词项单引号安全转义后以 {@code |} 连接）
     */
    public String buildOrTsQuery(String query) {
        List<String> tokens = tokenize(query);
        if (tokens.isEmpty()) {
            return "";
        }
        return tokens.stream()
                .map(UnifiedTextPreprocessor::quoteLexeme)
                .collect(Collectors.joining(" | "));
    }

    /**
     * 构建 AND 语义的 tsquery 表达式（兼容历史 JiebaSegmenter.buildTsQuery 契约）
     */
    public String buildTsQuery(String query) {
        List<String> tokens = tokenize(query);
        return tokens.isEmpty() ? "" : String.join(" & ", tokens);
    }

    /**
     * 将单个词项安全包装为 PostgreSQL tsquery 单引号字面量。
     * 内部反斜杠与单引号加倍转义，彻底阻断 {@code & | ! ( ) : * <->} 等运算符注入。
     */
    public static String quoteLexeme(String token) {
        if (token == null || token.isEmpty()) {
            return "''";
        }
        return "'" + token.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /**
     * 判断词项是否属于已加载的技术词典术语或核心技术单字
     */
    public boolean isTechnicalTerm(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        String lower = token.toLowerCase(Locale.ROOT);
        return TECH_DICT_TERMS.contains(lower)
                || TRANSLITERATED_TECH_SYMBOLS.contains(lower)
                || SINGLE_CHAR_TECH_WHITELIST.contains(lower);
    }

    // ==================== 内部转写与双轨拆分实现 ====================

    /**
     * 编程语言高危特殊符号对称转写（入库与查询两侧前置执行，消除 PG 默认解析器剥离 +/#/. 的静默失配）
     */
    String transliterateSpecialTerms(String text) {
        String s = ASP_DOTNET_PATTERN.matcher(text).replaceAll(" aspdotnet ");
        s = CPP_VERSION_PATTERN.matcher(s).replaceAll(" cpp");
        s = CPP_PATTERN.matcher(s).replaceAll(" cpp ");
        s = CSHARP_PATTERN.matcher(s).replaceAll(" csharp ");
        s = FSHARP_PATTERN.matcher(s).replaceAll(" fsharp ");
        s = DOTNET_PATTERN.matcher(s).replaceAll(" dotnet ");

        Matcher jsMatcher = JS_FRAMEWORK_PATTERN.matcher(s);
        if (jsMatcher.find()) {
            StringBuilder sb = new StringBuilder(s.length() + 16);
            int lastEnd = 0;
            do {
                sb.append(s, lastEnd, jsMatcher.start());
                sb.append(' ').append(jsMatcher.group(1).toLowerCase(Locale.ROOT)).append("js ");
                lastEnd = jsMatcher.end();
            } while (jsMatcher.find());
            sb.append(s, lastEnd, s.length());
            s = sb.toString();
        }
        return s;
    }

    /**
     * 对 ASCII 代码标识符 / 英文单词执行双轨展开：
     * 1. 保留完整小写全词（如 viewmodelprovider、search_kb_vector、http2client）；
     * 2. 按下划线/连字符/点号 + 驼峰/连续大写缩写/字母数字边界拆分子词；
     * 3. 对 >= 3 段标识符补充命中技术词典的相邻复合词（如 ViewModelProvider 额外保留 viewmodel）。
     */
    private void expandAsciiSpan(String rawSpan, Set<String> out) {
        if (rawSpan.length() > MAX_TOKEN_LENGTH) {
            return;
        }
        String lowerWhole = rawSpan.toLowerCase(Locale.ROOT);
        if (!STOP_WORDS.contains(lowerWhole)) {
            out.add(lowerWhole);
        }

        // *.js 规范词同步补齐基础框架词根（如 vuejs -> vue, nodejs -> node）
        String jsStem = JS_FRAMEWORK_STEMS.get(lowerWhole);
        if (jsStem != null) {
            out.add(jsStem);
        } else if ("aspdotnet".equals(lowerWhole)) {
            out.add("asp");
            out.add("dotnet");
        }

        // 连字符复合技术词同步补充紧凑拼写（如 spring-boot -> springboot，若在技术词典中）
        if (lowerWhole.indexOf('-') >= 0) {
            String compact = lowerWhole.replace("-", "");
            if (TECH_DICT_TERMS.contains(compact)) {
                out.add(compact);
            }
        }

        List<String> subParts = splitIdentifierParts(rawSpan);
        if (subParts.size() < 2) {
            return;
        }

        // >= 3 段驼峰/蛇形标识符：优先输出命中技术词典的相邻双词组合（如 View + Model + Provider -> viewmodel）
        if (subParts.size() >= 3) {
            for (int i = 0; i < subParts.size() - 1; i++) {
                String bigram = subParts.get(i) + subParts.get(i + 1);
                if (TECH_DICT_TERMS.contains(bigram)) {
                    out.add(bigram);
                }
            }
        }

        for (String part : subParts) {
            if (part.isEmpty() || part.length() > MAX_TOKEN_LENGTH) {
                continue;
            }
            if (isAllAsciiDigits(part)) {
                out.add(part);
            } else if (part.length() >= 2 && !STOP_WORDS.contains(part)) {
                out.add(part);
            }
        }
    }

    /**
     * 将代码标识符拆分为原子小写子词列表（支持 snake_case、kebab-case、camelCase、PascalCase、HTTPStatus404、http2Client）
     */
    private static List<String> splitIdentifierParts(String rawSpan) {
        String[] delimiterSegments = IDENTIFIER_DELIMITER_SPLIT.split(rawSpan);
        List<String> parts = new ArrayList<>(4);
        for (String segment : delimiterSegments) {
            if (segment.isEmpty()) {
                continue;
            }
            String[] subTokens = CAMEL_AND_DIGIT_BOUNDARY_SPLIT.split(segment);
            for (String sub : subTokens) {
                if (!sub.isEmpty()) {
                    parts.add(sub.toLowerCase(Locale.ROOT));
                }
            }
        }
        return parts;
    }

    /**
     * 对连续中文片段调用单例 Jieba（INDEX 搜索引擎多粒度模式）分词，
     * 同时产出复合技术词与内部二元/三元子词，放行单字技术白名单并补充首尾计算机核心单字索引
     */
    private void expandCjkSpan(String cjkSpan, Set<String> out) {
        List<SegToken> segTokens = JIEBA_ENGINE.process(cjkSpan, SegMode.INDEX);
        for (SegToken segToken : segTokens) {
            if (segToken == null || segToken.word == null) {
                continue;
            }
            String word = segToken.word.trim();
            if (word.isEmpty() || word.length() > MAX_TOKEN_LENGTH || STOP_WORDS.contains(word)) {
                continue;
            }
            int cpCount = word.codePointCount(0, word.length());
            if (cpCount == 1) {
                if (SINGLE_CHAR_TECH_WHITELIST.contains(word)) {
                    out.add(word);
                }
            } else {
                out.add(word);
                // 对“红黑树/死锁/哈希表/向量库/调用栈/堆内存/栈内存”等复合词，若首字或尾字属于核心计算机单字，同步补齐单字索引
                if (cpCount <= 4) {
                    int firstCp = word.codePointAt(0);
                    String headChar = new String(Character.toChars(firstCp));
                    if (SINGLE_CHAR_TECH_WHITELIST.contains(headChar)) {
                        out.add(headChar);
                    }
                    int lastCp = word.codePointBefore(word.length());
                    String tailChar = new String(Character.toChars(lastCp));
                    if (SINGLE_CHAR_TECH_WHITELIST.contains(tailChar)) {
                        out.add(tailChar);
                    }
                }
            }
        }
    }

    /**
     * 判断原始 ASCII 词段是否属于具体代码标识符或编程语言转写符号（用于入库正文 Weight A 提权）。
     * 已收录于技术词典的双段通用产品/框架名（如 PostgreSQL、WebFlux、TypeScript）归入 Weight B，避免喧宾夺主。
     */
    private static boolean isCodeIdentifierSpan(String rawSpan) {
        String lower = rawSpan.toLowerCase(Locale.ROOT);
        return isUltraSpecificCodeSymbol(rawSpan, lower);
    }

    /**
     * 区分具体类名/方法名/变量标识符（如 RequestSpanMapper、InstantTaskExecutorRule、search_kb_vector、http2Client、cpp）
     * 与通用双段技术产品名（如 PostgreSQL、WebFlux、JavaScript）。
     */
    private static boolean isUltraSpecificCodeSymbol(String rawSpan, String lower) {
        if (TRANSLITERATED_TECH_SYMBOLS.contains(lower)) {
            return true;
        }
        if (rawSpan.indexOf('_') >= 0 || hasLetterAndDigitMix(rawSpan)) {
            return true;
        }
        if (!hasMixedCaseTransition(rawSpan)) {
            return false;
        }
        if (!TECH_DICT_TERMS.contains(lower)) {
            return true;
        }
        return splitIdentifierParts(rawSpan).size() >= 3;
    }

    /**
     * 判断查询中的 ASCII 词段是否属于高区分度代码符号（Tier 1 锚定词）：
     * 包含驼峰/帕斯卡类名方法名（如 RequestSpanMapper、useEffect）、蛇形函数/列名（如 search_kb_vector）、
     * 字母数字混合符号（如 http2Client、HTTPStatus404）以及转写语言专名（cpp/csharp/dotnet/vuejs 等）。
     */
    private static boolean isHighSpecificityCodeSpan(String rawSpan) {
        String lower = rawSpan.toLowerCase(Locale.ROOT);
        if (TRANSLITERATED_TECH_SYMBOLS.contains(lower)) {
            return true;
        }
        return hasMixedCaseTransition(rawSpan)
                || rawSpan.indexOf('_') >= 0
                || hasLetterAndDigitMix(rawSpan);
    }

    /**
     * 生成兼容 PostgreSQL 16 {@code to_tsvector('simple', ...)} 解析行为的锚定子句：
     * PG 默认文本解析器会将下划线词（如 {@code search_kb_vector}）拆成独立子词存入 tsvector；
     * 因此对含下划线的锚定标识符同时构造 {@code ('search_kb_vector' | ('search' & 'kb' & 'vector'))}，
     * 既要求全部子词共现防泛词误命中，又 100% 兼容 PG 原生 {@code to_tsvector('simple', ...)} 存储格式。
     */
    private String formatPgCompatibleAnchorClause(String anchorToken) {
        String quotedWhole = quoteLexeme(anchorToken);
        if (anchorToken.indexOf('_') < 0) {
            return quotedWhole;
        }
        List<String> validParts = splitIdentifierParts(anchorToken).stream()
                .filter(p -> !p.isEmpty() && (isAllAsciiDigits(p) || (p.length() >= 2 && !STOP_WORDS.contains(p))))
                .distinct()
                .toList();
        if (validParts.size() < 2) {
            return quotedWhole;
        }
        String andParts = validParts.stream()
                .map(UnifiedTextPreprocessor::quoteLexeme)
                .collect(Collectors.joining(" & "));
        return "(" + quotedWhole + " | (" + andParts + "))";
    }

    private static boolean hasMixedCaseTransition(String s) {
        boolean hasLower = false;
        int upperCount = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') {
                hasLower = true;
            } else if (c >= 'A' && c <= 'Z') {
                upperCount++;
                // 首字母之后出现大写（如 useEffect、ViewModel）即为典型驼峰/帕斯卡标识符
                if (i > 0) {
                    return true;
                }
            }
        }
        return hasLower && upperCount >= 2;
    }

    private static boolean hasLetterAndDigitMix(String s) {
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                hasLetter = true;
            } else if (c >= '0' && c <= '9') {
                hasDigit = true;
            }
            if (hasLetter && hasDigit) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllAsciiDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isHanChar(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
    }

    // ==================== 结构化输出值对象 ====================

    /**
     * PostgreSQL {@code setweight} 三级权重预分词结果
     */
    public record WeightedIndexTokens(
            String weightATokens,
            String weightBTokens,
            String weightCTokens
    ) {
        public boolean isEmpty() {
            return (weightATokens == null || weightATokens.isBlank())
                    && (weightBTokens == null || weightBTokens.isBlank())
                    && (weightCTokens == null || weightCTokens.isBlank());
        }
    }

    /**
     * 双通道词法检索查询对（锚定通道 + 泛召回通道）
     */
    public record TsQueryPair(
            String anchorTsQuery,
            String orTsQuery,
            List<String> tokens,
            List<String> anchorTokens
    ) {
        public static TsQueryPair empty() {
            return new TsQueryPair("", "", List.of(), List.of());
        }

        public boolean isEmpty() {
            return orTsQuery == null || orTsQuery.isBlank();
        }

        public boolean hasAnchor() {
            return anchorTsQuery != null && !anchorTsQuery.isBlank();
        }
    }
}
