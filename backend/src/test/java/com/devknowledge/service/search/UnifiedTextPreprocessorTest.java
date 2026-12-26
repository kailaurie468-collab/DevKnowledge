package com.devknowledge.service.search;

import com.devknowledge.service.JiebaSegmenter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UnifiedTextPreprocessor - 统一中文与代码分词预处理器单元测试")
class UnifiedTextPreprocessorTest {

    private UnifiedTextPreprocessor preprocessor;

    @BeforeEach
    void setUp() {
        preprocessor = UnifiedTextPreprocessor.getSharedInstance();
    }

    // ==================== 1. 编程语言特殊符号对称转写 ====================

    @Nested
    @DisplayName("编程语言特殊符号转写（C++ / C# / .NET / *.js）")
    class SpecialSymbolTransliterationTests {

        @Test
        @DisplayName("C++、C#、.NET、ASP.NET 对称转写为 cpp、csharp、dotnet、aspdotnet（含无空格中文紧邻场景）")
        void transliteratesCppCsharpAndDotNet() {
            List<String> tokens = preprocessor.tokenize("深入对比C++、C#与.NET以及ASP.NET在高性能服务端的应用");

            assertThat(tokens).contains("cpp", "csharp", "dotnet", "aspdotnet", "asp");
            // 确保不再残留会被 PG simple 解析器剥离成单字母 c 的原始符号串
            assertThat(tokens).doesNotContain("c++", "c#", ".net");
        }

        @Test
        @DisplayName("C++17 / C++20 带标准版本号写法可同时保留 cpp20、cpp 与 20")
        void transliteratesCppVersionStandard() {
            List<String> tokens = preprocessor.tokenize("现代 C++20 协程特性");

            assertThat(tokens).contains("cpp20", "cpp", "20", "协程");
        }

        @Test
        @DisplayName("Node.js / Vue.js / Next.js / React.js 规范保留并双轨对齐词根")
        void normalizesJsFrameworksConsistently() {
            List<String> tokensFromDotJs = preprocessor.tokenize("Node.js 与 Vue.js、Next.js、React.js 全栈开发");
            assertThat(tokensFromDotJs).contains(
                    "nodejs", "node",
                    "vuejs", "vue",
                    "nextjs", "next",
                    "reactjs", "react"
            );

            // 验证写 "Vue.js" 与写 "vuejs" 产出词项 100% 一致
            assertThat(preprocessor.tokenize("Vue.js")).isEqualTo(preprocessor.tokenize("vuejs"));
            assertThat(preprocessor.tokenize("Node.js")).isEqualTo(preprocessor.tokenize("nodejs"));
            assertThat(preprocessor.tokenize("Next.js")).isEqualTo(preprocessor.tokenize("nextjs"));
            assertThat(preprocessor.tokenize("React.js")).isEqualTo(preprocessor.tokenize("reactjs"));
        }

        @Test
        @DisplayName("包名与域名中的 .net（如 java.net.Socket）不被误转写为 dotnet")
        void doesNotCorruptJavaPackageOrDomainNet() {
            List<String> tokens = preprocessor.tokenize("使用 java.net.Socket 建立连接");

            assertThat(tokens).contains("java.net.socket", "java", "net", "socket");
            assertThat(tokens).doesNotContain("dotnet");
        }
    }

    // ==================== 2. 代码标识符双轨拆分、去重与保序 ====================

    @Nested
    @DisplayName("代码标识符双轨拆分（camelCase / PascalCase / snake_case / 字母数字混合）")
    class DualTrackCodeIdentifierTests {

        @Test
        @DisplayName("ViewModelProvider 同时保留全词 viewmodelprovider、复合技术词 viewmodel 与子词 view/model/provider 且去重保序")
        void splitsViewModelProviderDualTrack() {
            List<String> tokens = preprocessor.tokenize("ViewModelProvider");

            assertThat(tokens).containsExactly("viewmodelprovider", "viewmodel", "view", "model", "provider");
        }

        @Test
        @DisplayName("search_kb_vector 同时保留全词 search_kb_vector 与子词 search/kb/vector 且去重保序")
        void splitsSnakeCaseDualTrack() {
            List<String> tokens = preprocessor.tokenize("search_kb_vector");

            assertThat(tokens).containsExactly("search_kb_vector", "search", "kb", "vector");
        }

        @Test
        @DisplayName("http2Client 同时保留全词 http2client 与子词 http/2/client 且去重保序")
        void splitsAlphanumericCamelCaseDualTrack() {
            List<String> tokens = preprocessor.tokenize("http2Client");

            assertThat(tokens).containsExactly("http2client", "http", "2", "client");
        }

        @Test
        @DisplayName("连续大写缩写词 HTTPStatus404 正确拆分为 httpstatus404、http、status、404")
        void splitsAcronymAndDigitsCleanly() {
            List<String> tokens = preprocessor.tokenize("HTTPStatus404");

            assertThat(tokens).containsExactly("httpstatus404", "http", "status", "404");
        }

        @Test
        @DisplayName("重复代码标识符在同一文本中严格去重并保持首次出现顺序")
        void deduplicatesAndPreservesFirstSeenOrder() {
            List<String> tokens = preprocessor.tokenize(
                    "ViewModelProvider 调用 search_kb_vector，随后 ViewModel 再次调用 http2Client 与 search_kb_vector");

            // 无任何重复词项
            assertThat(tokens).doesNotHaveDuplicates();
            // 首次出现顺序严格保持
            assertThat(tokens.indexOf("viewmodelprovider")).isLessThan(tokens.indexOf("search_kb_vector"));
            assertThat(tokens.indexOf("search_kb_vector")).isLessThan(tokens.indexOf("http2client"));
        }
    }

    // ==================== 3. 单字技术白名单与自定义技术词典 ====================

    @Nested
    @DisplayName("单字计算机技术白名单与 dev-tech-dict.txt 词典加载")
    class SingleCharWhitelistAndTechDictTests {

        @Test
        @DisplayName("核心技术单字（树/锁/库/表/栈/堆/流/图/核/帧/页/键/值/链/网/端/包/类）全部保留，普通虚词单字被过滤")
        void retainsWhitelistedSingleCharTechTermsAndFiltersNoiseChars() {
            List<String> coreChars = List.of(
                    "树", "锁", "库", "表", "栈", "堆", "流", "图",
                    "核", "帧", "页", "键", "值", "链", "网", "端", "包", "类"
            );
            String input = String.join(" ", coreChars) + " 的 了 是 一 种 个 第 节";
            List<String> tokens = preprocessor.tokenize(input);

            assertThat(tokens).containsAll(coreChars);
            assertThat(tokens).doesNotContain("的", "了", "是", "一", "种", "个", "第", "节");
        }

        @Test
        @DisplayName("复合技术词（B树、红黑树、死锁、哈希表、调用栈、堆内存、响应式流、知识图谱）同时支持全词与单字核心概念命中")
        void retainsCompoundAndSingleCharTechHeadNouns() {
            List<String> tokens = preprocessor.tokenize("B树 红黑树 死锁 向量库 哈希表 调用栈 堆内存 响应式流");

            assertThat(tokens).contains(
                    "b", "树", "红黑树",
                    "死锁", "锁",
                    "向量库", "库",
                    "哈希表", "表",
                    "调用栈", "栈",
                    "堆内存", "堆",
                    "响应式流", "流"
            );
        }

        @Test
        @DisplayName("自定义技术词典 dev-tech-dict.txt 现代术语（向量数据库、混合检索、重排序、幂等性、鸿蒙、多模态）完整识别")
        void loadsCustomTechDictionaryTerms() {
            List<String> tokens = preprocessor.tokenize("鸿蒙应用接入向量数据库实现多模态混合检索与重排序并保证幂等性");

            assertThat(tokens).contains("鸿蒙", "向量数据库", "多模态", "混合检索", "重排序", "幂等性");
            assertThat(preprocessor.isTechnicalTerm("pgvector")).isTrue();
            assertThat(preprocessor.isTechnicalTerm("zustand")).isTrue();
            assertThat(preprocessor.isTechnicalTerm("重排序")).isTrue();
            assertThat(preprocessor.isTechnicalTerm("树")).isTrue();
        }

        @Test
        @DisplayName("JiebaSegmenter 门面统一委托至同一 UnifiedTextPreprocessor 单例")
        void jiebaSegmenterDelegatesToSingletonPreprocessor() {
            JiebaSegmenter legacyFacade = new JiebaSegmenter();
            assertThat(legacyFacade.getPreprocessor()).isSameAs(UnifiedTextPreprocessor.getSharedInstance());

            String sample = "C++ ViewModelProvider 红黑树与乐观锁";
            assertThat(legacyFacade.segment(sample)).isEqualTo(preprocessor.segment(sample));
            assertThat(legacyFacade.buildOrTsQuery(sample)).isEqualTo(preprocessor.buildOrTsQuery(sample));
        }
    }

    // ==================== 4. 入库与查询词项 100% 一致性 ====================

    @Nested
    @DisplayName("入库与查询两侧词项 100% 一致性验证")
    class IndexAndQuerySymmetryTests {

        @Test
        @DisplayName("跨中英代码、转写符号与单字白名单样本：入库索引词项与查询 OR tsquery 词项 100% 对齐")
        void indexTokensAndQueryOrLexemesMatch100Percent() {
            List<String> samples = List.of(
                    "C++ 与 C# 和 .NET 内存模型对比",
                    "Android Jetpack ViewModelProvider 生命周期与内存泄漏排查",
                    "调用 search_kb_vector 与 http2Client 实现非阻塞流式检索",
                    "Node.js、Vue.js、Next.js 与 React.js 状态管理 Zustand 指南",
                    "红黑树、跳表、乐观锁、调用栈、堆、流、图在数据库库表设计中的权衡"
            );

            for (String sample : samples) {
                String indexText = preprocessor.buildIndexText("", sample);
                List<String> indexTokens = Arrays.asList(indexText.split(" "));

                UnifiedTextPreprocessor.TsQueryPair queryPair = preprocessor.buildAnchorAndOrTsQueries(sample);
                assertThat(queryPair.tokens())
                        .as("样本词项列表一致性: %s", sample)
                        .isEqualTo(indexTokens);

                String expectedOrTsQuery = indexTokens.stream()
                        .map(UnifiedTextPreprocessor::quoteLexeme)
                        .collect(Collectors.joining(" | "));
                assertThat(queryPair.orTsQuery())
                        .as("样本 orTsQuery 字面量 100%% 一致性: %s", sample)
                        .isEqualTo(expectedOrTsQuery);
            }
        }

        @Test
        @DisplayName("setweight A/B/C 三级槽位互不重复，且并集与 buildIndexText(title, content) 完全一致")
        void weightedTokensPartitionMatchesBuildIndexTextExactly() {
            String title = "Android ViewModel 单元测试规范";
            String content = """
                    ### 6.2 LiveData 同步执行规则
                    在测试中使用 `InstantTaskExecutorRule` 与 http2Client，配合 PostgreSQL 向量检索验证状态流。
                    """;

            UnifiedTextPreprocessor.WeightedIndexTokens weighted =
                    preprocessor.buildWeightedIndexTokens(title, content);

            Set<String> setA = splitToSet(weighted.weightATokens());
            Set<String> setB = splitToSet(weighted.weightBTokens());
            Set<String> setC = splitToSet(weighted.weightCTokens());

            // 标题、Markdown # 标题、反引号代码符号与 http2Client 均进入 Weight A
            assertThat(setA).contains(
                    "android", "viewmodel",
                    "instanttaskexecutorrule", "instant", "task", "executor", "rule",
                    "http2client", "http", "2", "client"
            );
            // 领域技术词典术语（未在标题/代码符号中出现的）进入 Weight B
            assertThat(setB).contains("postgresql", "向量检索", "流");
            // 三个权重层互不重叠
            assertThat(setA).doesNotContainAnyElementsOf(setB);
            assertThat(setA).doesNotContainAnyElementsOf(setC);
            assertThat(setB).doesNotContainAnyElementsOf(setC);

            // A ∪ B ∪ C 词项集合 == buildIndexText(title, content) 词项集合
            Set<String> unionAll = new LinkedHashSet<>();
            unionAll.addAll(setA);
            unionAll.addAll(setB);
            unionAll.addAll(setC);
            Set<String> flatIndexSet = splitToSet(preprocessor.buildIndexText(title, content));
            assertThat(unionAll).isEqualTo(flatIndexSet);
        }

        private Set<String> splitToSet(String spaceJoined) {
            if (spaceJoined == null || spaceJoined.isBlank()) {
                return Set.of();
            }
            return new LinkedHashSet<>(Arrays.asList(spaceJoined.trim().split("\\s+")));
        }
    }

    // ==================== 5. 双通道锚定与防 tsquery 运算符注入 ====================

    @Nested
    @DisplayName("双通道锚定提取与防 tsquery 运算符语法注入")
    class AnchorExtractionAndInjectionSafetyTests {

        @Test
        @DisplayName("混合查询精准隔离高区分度代码符号作为 anchorTsQuery，不被高频泛词稀释")
        void isolatesRareCodeIdentifierAsAnchor() {
            UnifiedTextPreprocessor.TsQueryPair pair = preprocessor.buildAnchorAndOrTsQueries(
                    "Spring Boot WebFlux 如何排查 RequestSpanMapper 阻塞调用");

            assertThat(pair.hasAnchor()).isTrue();
            assertThat(pair.anchorTokens()).containsExactly("requestspanmapper");
            assertThat(pair.anchorTsQuery()).isEqualTo("'requestspanmapper'");
            assertThat(pair.orTsQuery()).contains("'spring'", "'boot'", "'webflux'", "'requestspanmapper'", "'阻塞'");
        }

        @Test
        @DisplayName("下划线代码标识符锚定子句生成兼容 PG simple 解析器的共现布尔表达式")
        void formatsSnakeCaseAnchorCompatibleWithPgSimpleParser() {
            UnifiedTextPreprocessor.TsQueryPair pair = preprocessor.buildAnchorAndOrTsQueries(
                    "如何优化 search_kb_vector 的查询耗时");

            assertThat(pair.hasAnchor()).isTrue();
            assertThat(pair.anchorTokens()).containsExactly("search_kb_vector");
            assertThat(pair.anchorTsQuery())
                    .isEqualTo("('search_kb_vector' | ('search' & 'kb' & 'vector'))");
        }

        @Test
        @DisplayName("恶意 tsquery 运算符与 SQL 注入载荷被彻底剥离/安全转义，绝不产生非法语法")
        void defendsAgainstTsQueryOperatorAndSqlInjection() {
            String malicious = "foo & bar | !baz <-> (qux:* 'single''quote' \\backslash); DROP TABLE kb_chunks; --";
            UnifiedTextPreprocessor.TsQueryPair pair = preprocessor.buildAnchorAndOrTsQueries(malicious);

            assertThat(pair.orTsQuery()).isNotBlank();
            // 拆分每个 OR 词项：必须严格以单引号包裹，不允许裸露 ! :* <-> ( ) ; -- 等运算符
            for (String clause : pair.orTsQuery().split(" \\| ")) {
                assertThat(clause).startsWith("'").endsWith("'");
                assertThat(clause).doesNotContain(":*", "<->", "!", ";", "--");
            }

            // 纯运算符/引号/反斜杠垃圾输入应安全返回空查询对，不生成会导致 PG to_tsquery 报错的残缺串
            UnifiedTextPreprocessor.TsQueryPair pureOperators =
                    preprocessor.buildAnchorAndOrTsQueries("& | ! <-> () :* ''' \\\\ ; --");
            assertThat(pureOperators.isEmpty()).isTrue();
            assertThat(pureOperators.orTsQuery()).isEmpty();
            assertThat(pureOperators.anchorTsQuery()).isEmpty();

            // 直接测试 quoteLexeme 对包含单引号和反斜杠的极端字符串进行加倍转义
            assertThat(UnifiedTextPreprocessor.quoteLexeme("a'b\\c")).isEqualTo("'a''b\\\\c'");
        }
    }
}
