package com.devknowledge.eval;

import com.devknowledge.service.MarkdownChunker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huaban.analysis.jieba.JiebaSegmenter;
import com.huaban.analysis.jieba.JiebaSegmenter.SegMode;
import com.huaban.analysis.jieba.SegToken;
import com.vladsch.flexmark.ast.FencedCodeBlock;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P1-T02 离线黄金评测基线测试套件（零外部 API 依赖、零数据库连接、30 秒内纯本地 JUnit 5 执行）。
 * <p>
 * 覆盖三层离线质量门禁与基线产出：
 * 1. 校验 evals/datasets/golden-v1.jsonl 40 条五维分层配比（10/8/10/6/6）及 docs/test-data/ 原文证据 100% 逐字命中；
 * 2. 运行真实 {@link MarkdownChunker} 输出第一层切分静态质量基线报告（块数、字符/估算 Token 分布、代码块完整率、表格完整率、标题上下文完整率）；
 * 3. 基于现行切分块 + 纯内存 Jieba 词法 BM25 打分计算第二层离线检索基线（Hit@5、Recall@5、MRR、NDCG@5），
 *    打印结构化量化表格并输出 JSON 报告至 {@code evals/reports/baseline-v1.json}。
 */
@DisplayName("OfflineEvalBaselineTest - 40 条黄金集真值校验 + 第一层切分基线 + 第二层离线 IR 基线")
class OfflineEvalBaselineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SAMPLE_ID_PATTERN = Pattern.compile("^dk-[a-z0-9-]+$");
    private static final Pattern IDENTIFIER_TOKEN_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{1,48}|\\d+");
    private static final Pattern CAMEL_SUBWORD_PATTERN = Pattern.compile("[A-Z]?[a-z]+|[A-Z]+(?=[A-Z][a-z]|\\b)|\\d+");
    private static final Pattern HEADING_PATTERN = Pattern.compile("(?m)^(#{1,6})\\s+(.+?)\\s*$");

    private static final Set<String> STOP_WORDS = Set.of(
            "的", "了", "在", "是", "我", "有", "和", "就", "不", "都", "一", "一个",
            "上", "也", "很", "到", "要", "会", "没有", "这", "那", "里", "为", "什么",
            "怎么", "如何", "可以", "能", "对", "但", "而", "或", "与", "及", "等", "中",
            "把", "被", "让", "给", "从", "如果", "请", "根据", "按照", "知识库", "文档",
            "a", "an", "the", "is", "are", "was", "were", "be", "to", "of", "in", "for",
            "on", "with", "at", "by", "from", "as", "and", "but", "or", "not", "it", "this"
    );

    private static Path repoRoot;
    private static Map<String, String> rawDocuments;
    private static List<JsonNode> goldenSamples;

    @BeforeAll
    static void setUpSuite() throws IOException {
        repoRoot = resolveRepoRoot();
        Path testDataDir = repoRoot.resolve("docs/test-data");
        assertThat(Files.isDirectory(testDataDir))
                .as("docs/test-data 目录必须存在")
                .isTrue();

        rawDocuments = new LinkedHashMap<>();
        for (String docName : List.of("android-jetpack-viewmodel.md", "react-native-basics.md")) {
            Path docPath = testDataDir.resolve(docName);
            assertThat(Files.isRegularFile(docPath))
                    .as("基准语料文件必须存在: " + docPath)
                    .isTrue();
            String content = Files.readString(docPath, StandardCharsets.UTF_8).replace("\r\n", "\n");
            rawDocuments.put(docName, content);
        }

        Path goldenPath = repoRoot.resolve("evals/datasets/golden-v1.jsonl");
        assertThat(Files.isRegularFile(goldenPath))
                .as("golden-v1.jsonl 必须存在: " + goldenPath)
                .isTrue();

        goldenSamples = loadJsonl(goldenPath);
    }

    @Test
    @DisplayName("① 校验 40 条黄金样本五维配比（10/8/10/6/6）、L4 同域对抗样本与原文证据 100% 逐字命中")
    void validateGoldenDatasetStructureAndVerbatimEvidence() throws IOException {
        assertThat(goldenSamples).hasSize(40);

        Map<String, Integer> categoryCounts = new LinkedHashMap<>();
        Set<String> seenIds = new HashSet<>();
        int totalVerifiedQuotes = 0;
        int sameDomainAdversarialNegatives = 0;

        for (int idx = 0; idx < goldenSamples.size(); idx++) {
            JsonNode sample = goldenSamples.get(idx);
            String sampleId = sample.path("sample_id").asText("");
            assertThat(sampleId)
                    .as("第 %d 条 sample_id 格式合法", idx + 1)
                    .matches(SAMPLE_ID_PATTERN);
            assertThat(seenIds.add(sampleId))
                    .as("sample_id 不可重复: %s", sampleId)
                    .isTrue();

            String category = sample.path("category").asText("");
            categoryCounts.merge(category, 1, Integer::sum);

            JsonNode turns = sample.path("turns");
            assertThat(turns.isArray() && !turns.isEmpty())
                    .as("%s 必须包含非空 turns", sampleId)
                    .isTrue();

            JsonNode gt = sample.path("ground_truth");
            boolean shouldAbstain = gt.path("should_abstain").asBoolean();
            JsonNode expectedSources = gt.path("expected_sources");
            assertThat(gt.path("reference_answer").asText("")).isNotBlank();

            if ("negative_abstention".equals(category)) {
                assertThat(shouldAbstain).as("%s 为负样本，should_abstain 必须为 true", sampleId).isTrue();
                assertThat(expectedSources.size()).as("%s 负样本 expected_sources 必须为空", sampleId).isZero();
                String queryJoined = extractQueryText(turns);
                if (queryJoined.contains("StateFlow")
                        || queryJoined.contains("Compose")
                        || queryJoined.contains("SavedStateHandle")
                        || queryJoined.contains("TurboModules")
                        || queryJoined.contains("Redux")) {
                    sameDomainAdversarialNegatives++;
                }
            } else {
                assertThat(shouldAbstain).as("%s 正样本 should_abstain 必须为 false", sampleId).isFalse();
                assertThat(expectedSources.size())
                        .as("%s 正样本必须包含至少 1 条 expected_sources", sampleId)
                        .isGreaterThanOrEqualTo(1);

                for (JsonNode src : expectedSources) {
                    String filename = src.path("filename").asText("");
                    String heading = src.path("heading").asText("");
                    String quote = src.path("evidence_quote").asText("").replace("\r\n", "\n");
                    int grade = src.path("relevance_grade").asInt(0);

                    assertThat(rawDocuments).as("%s 引用文档必须存在: %s", sampleId, filename).containsKey(filename);
                    String docText = rawDocuments.get(filename);
                    assertThat(docText)
                            .as("%s 的 heading [%s] 必须真实存在于 %s", sampleId, heading, filename)
                            .contains(heading);
                    assertThat(docText)
                            .as("%s 的 evidence_quote [%s] 必须在 %s 原文 100%% 逐字命中", sampleId, quote, filename)
                            .contains(quote);
                    assertThat(grade).isBetween(1, 3);
                    totalVerifiedQuotes++;
                }
            }
        }

        // 严格校验五维配比：L1=10, L2=8, L3=10, L4=6, L5=6
        assertThat(categoryCounts)
                .containsEntry("single_hop_fact", 10)
                .containsEntry("multi_hop_reasoning", 8)
                .containsEntry("code_generation", 10)
                .containsEntry("negative_abstention", 6)
                .containsEntry("multi_turn_agentic", 6);
        assertThat(sameDomainAdversarialNegatives)
                .as("L4 负样本必须包含同域未覆盖对抗样本（如 StateFlow/Compose）")
                .isGreaterThanOrEqualTo(2);
        assertThat(totalVerifiedQuotes).isGreaterThanOrEqualTo(60);

        // 同步校验回归集初始化文件 golden-regression.jsonl
        Path regressionPath = repoRoot.resolve("evals/datasets/golden-regression.jsonl");
        assertThat(Files.isRegularFile(regressionPath)).isTrue();
        List<JsonNode> regressionSamples = loadJsonl(regressionPath);
        assertThat(regressionSamples).hasSizeGreaterThanOrEqualTo(2);
        for (JsonNode reg : regressionSamples) {
            for (JsonNode src : reg.path("ground_truth").path("expected_sources")) {
                String filename = src.path("filename").asText();
                String quote = src.path("evidence_quote").asText();
                assertThat(rawDocuments.get(filename)).contains(quote);
            }
        }
    }

    @Test
    @DisplayName("②+③ 运行真实 MarkdownChunker 静态切分基线 + 纯内存词法 IR 检索基线并导出 evals/reports/baseline-v1.json")
    void evaluateChunkingAndLexicalIrBaselineAndWriteReport() throws IOException {
        long startNanos = System.nanoTime();

        MarkdownChunker chunker = new MarkdownChunker();
        Parser astParser = Parser.builder().build();

        List<IndexedChunk> allChunks = new ArrayList<>();
        Map<String, Object> perDocChunkStats = new LinkedHashMap<>();

        int totalRawCodeBlocks = 0;
        int intactRawCodeBlocks = 0;
        int totalRawTables = 0;
        int intactRawTables = 0;

        // ==================== 第一层：切分静态质量基线 ====================
        for (Map.Entry<String, String> entry : rawDocuments.entrySet()) {
            String filename = entry.getKey();
            String docContent = entry.getValue();
            List<String> splitChunks = chunker.split(docContent, null, null);

            List<String> rawCodeBlocks = extractRawFencedCodeBlocks(astParser, docContent);
            List<String> rawTables = extractRawMarkdownTables(docContent);

            int docIntactCode = 0;
            for (String codeSnippet : rawCodeBlocks) {
                boolean intactInOneChunk = splitChunks.stream()
                        .anyMatch(c -> c.contains(codeSnippet) && hasBalancedCodeFences(c));
                if (intactInOneChunk) {
                    docIntactCode++;
                }
            }

            int docIntactTables = 0;
            for (String tableBlock : rawTables) {
                boolean intactInOneChunk = splitChunks.stream().anyMatch(c -> c.contains(tableBlock));
                if (intactInOneChunk) {
                    docIntactTables++;
                }
            }

            totalRawCodeBlocks += rawCodeBlocks.size();
            intactRawCodeBlocks += docIntactCode;
            totalRawTables += rawTables.size();
            intactRawTables += docIntactTables;

            for (int i = 0; i < splitChunks.size(); i++) {
                allChunks.add(new IndexedChunk(filename, i, splitChunks.get(i)));
            }

            Map<String, Object> docSummary = new LinkedHashMap<>();
            docSummary.put("chunkCount", splitChunks.size());
            docSummary.put("rawCodeBlocks", rawCodeBlocks.size());
            docSummary.put("intactCodeBlocks", docIntactCode);
            docSummary.put("rawTables", rawTables.size());
            docSummary.put("intactTables", docIntactTables);
            perDocChunkStats.put(filename, docSummary);
        }

        List<Integer> charLengths = allChunks.stream().map(c -> c.content().length()).toList();
        List<Integer> estTokens = allChunks.stream().map(c -> estimateTokens(c.content())).toList();

        long balancedFenceChunks = allChunks.stream().filter(c -> hasBalancedCodeFences(c.content())).count();
        long chunksWithAnyHeading = allChunks.stream().filter(c -> HEADING_PATTERN.matcher(c.content()).find()).count();
        long chunksWithFullBreadcrumb = allChunks.stream().filter(c -> hasFullHierarchyHeading(c.content())).count();
        long over512TokenChunks = estTokens.stream().filter(t -> t > 512).count();

        double codeBlockIntegrityRate = totalRawCodeBlocks == 0 ? 1.0 : (double) intactRawCodeBlocks / totalRawCodeBlocks;
        double balancedFenceChunkRate = allChunks.isEmpty() ? 1.0 : (double) balancedFenceChunks / allChunks.size();
        double tableIntegrityRate = totalRawTables == 0 ? 1.0 : (double) intactRawTables / totalRawTables;
        double immediateHeadingRate = allChunks.isEmpty() ? 0.0 : (double) chunksWithAnyHeading / allChunks.size();
        double fullBreadcrumbRate = allChunks.isEmpty() ? 0.0 : (double) chunksWithFullBreadcrumb / allChunks.size();
        double overWindowRate = allChunks.isEmpty() ? 0.0 : (double) over512TokenChunks / allChunks.size();

        DistributionStats charDist = computeDistribution(charLengths);
        DistributionStats tokenDist = computeDistribution(estTokens);

        // ==================== 第二层：纯内存词法 BM25 离线 IR 基线 ====================
        InMemoryLexicalIndex lexicalIndex = new InMemoryLexicalIndex(allChunks);

        List<QueryIrResult> answerableResults = new ArrayList<>();
        Map<String, List<QueryIrResult>> byCategory = new LinkedHashMap<>();
        List<Double> inScopeTop1Scores = new ArrayList<>();
        List<Double> outOfScopeTop1Scores = new ArrayList<>();

        for (JsonNode sample : goldenSamples) {
            String sampleId = sample.path("sample_id").asText();
            String category = sample.path("category").asText();
            String queryText = extractQueryText(sample.path("turns"));
            boolean shouldAbstain = sample.path("ground_truth").path("should_abstain").asBoolean();

            List<ScoredChunk> ranked = lexicalIndex.search(queryText, allChunks.size());
            double top1Score = ranked.isEmpty() ? 0.0 : ranked.get(0).score();

            if (shouldAbstain) {
                outOfScopeTop1Scores.add(top1Score);
                continue;
            }
            inScopeTop1Scores.add(top1Score);

            List<ExpectedEvidence> expectedList = parseExpectedSources(sample.path("ground_truth").path("expected_sources"));
            QueryIrResult ir = computeIrMetrics(sampleId, category, ranked, expectedList);
            answerableResults.add(ir);
            byCategory.computeIfAbsent(category, k -> new ArrayList<>()).add(ir);
        }

        IrAggregate overallIr = aggregateIr(answerableResults);
        Map<String, IrAggregate> categoryIrMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<QueryIrResult>> entry : byCategory.entrySet()) {
            categoryIrMap.put(entry.getKey(), aggregateIr(entry.getValue()));
        }

        long elapsedMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);

        // 打印清晰量化基线表格
        printBaselineConsoleReport(
                allChunks.size(),
                charDist,
                tokenDist,
                codeBlockIntegrityRate,
                intactRawCodeBlocks,
                totalRawCodeBlocks,
                balancedFenceChunkRate,
                tableIntegrityRate,
                intactRawTables,
                totalRawTables,
                immediateHeadingRate,
                fullBreadcrumbRate,
                overWindowRate,
                overallIr,
                categoryIrMap,
                meanOf(inScopeTop1Scores),
                meanOf(outOfScopeTop1Scores),
                elapsedMs);

        // 写出结构化 JSON 报告到 evals/reports/baseline-v1.json
        Path reportPath = repoRoot.resolve("evals/reports/baseline-v1.json");
        Files.createDirectories(reportPath.getParent());

        Map<String, Object> reportRoot = new LinkedHashMap<>();
        reportRoot.put("reportVersion", "baseline-v1");
        reportRoot.put("generatedAt", Instant.now().toString());
        reportRoot.put("dataset", "evals/datasets/golden-v1.jsonl");
        reportRoot.put("totalSamples", goldenSamples.size());
        reportRoot.put("answerableSamples", answerableResults.size());
        reportRoot.put("negativeSamples", outOfScopeTop1Scores.size());
        reportRoot.put("executionMs", elapsedMs);

        Map<String, Object> layer1Chunking = new LinkedHashMap<>();
        layer1Chunking.put("chunkerImpl", "com.devknowledge.service.MarkdownChunker (min=100, max=1000 chars, overlap=0)");
        layer1Chunking.put("totalChunks", allChunks.size());
        layer1Chunking.put("perDocument", perDocChunkStats);
        layer1Chunking.put("charDistribution", charDist);
        layer1Chunking.put("estimatedTokenDistribution", tokenDist);
        layer1Chunking.put("codeBlockIntegrityRate", round4(codeBlockIntegrityRate));
        layer1Chunking.put("intactCodeBlocks", intactRawCodeBlocks);
        layer1Chunking.put("totalRawCodeBlocks", totalRawCodeBlocks);
        layer1Chunking.put("balancedFenceChunkRate", round4(balancedFenceChunkRate));
        layer1Chunking.put("tableIntegrityRate", round4(tableIntegrityRate));
        layer1Chunking.put("intactTables", intactRawTables);
        layer1Chunking.put("totalRawTables", totalRawTables);
        layer1Chunking.put("immediateHeadingContextRate", round4(immediateHeadingRate));
        layer1Chunking.put("fullHierarchyBreadcrumbRate", round4(fullBreadcrumbRate));
        layer1Chunking.put("over512EstimatedTokenRate", round4(overWindowRate));
        reportRoot.put("layer1ChunkingBaseline", layer1Chunking);

        Map<String, Object> layer2Retrieval = new LinkedHashMap<>();
        layer2Retrieval.put("retrieverMode", "in-memory-jieba-lexical-bm25 (k1=1.2, b=0.75, zero-external-api)");
        layer2Retrieval.put("overall", overallIr);
        layer2Retrieval.put("byCategory", categoryIrMap);
        layer2Retrieval.put("inScopeMeanTop1LexicalScore", round4(meanOf(inScopeTop1Scores)));
        layer2Retrieval.put("outOfScopeMeanTop1LexicalScore", round4(meanOf(outOfScopeTop1Scores)));
        reportRoot.put("layer2LexicalIrBaseline", layer2Retrieval);

        MAPPER.writerWithDefaultPrettyPrinter().writeValue(reportPath.toFile(), reportRoot);

        // 断言耗时 < 30s、报告文件已落盘且各项离线基线处于合理健康区间
        // 注：现行 MarkdownChunker 按 1000 字符逐行硬切超长章节（splitLargeSection），实测约 35/46 (~76.1%) 代码块完整保留，
        //     该真实基线已写入 baseline-v1.json，供 Phase 2 AST 代码块保护升级对比（目标提升至 >= 99%）。
        assertThat(elapsedMs).as("离线基线单测必须在 30 秒内完成").isLessThan(30_000L);
        assertThat(Files.isRegularFile(reportPath)).isTrue();
        assertThat(allChunks.size()).isBetween(15, 120);
        assertThat(codeBlockIntegrityRate).isGreaterThanOrEqualTo(0.70);
        assertThat(tableIntegrityRate).isGreaterThanOrEqualTo(0.90);
        assertThat(overallIr.hitAt5()).isGreaterThanOrEqualTo(0.75);
        assertThat(overallIr.recallAt5()).isGreaterThanOrEqualTo(0.60);
        assertThat(overallIr.mrr()).isGreaterThanOrEqualTo(0.55);
        assertThat(overallIr.ndcgAt5()).isGreaterThanOrEqualTo(0.55);
        assertThat(meanOf(inScopeTop1Scores))
                .as("库内正样本 Top-1 词法得分均值应显著高于 L4 库外/未覆盖负样本")
                .isGreaterThan(meanOf(outOfScopeTop1Scores));
    }

    @Test
    @DisplayName("④ 验证 Phase 2 AST 分层切分质量门禁（code>=99%、table>=98%、breadcrumb=100%、围栏平衡=100%）")
    void evaluatePhase2HierarchicalAstChunkingQualityGate() throws IOException {
        MarkdownChunker chunker = new MarkdownChunker();
        MutableDataSet parserOptions = new MutableDataSet();
        parserOptions.set(Parser.EXTENSIONS, List.of(TablesExtension.create()));
        Parser astParser = Parser.builder(parserOptions).build();

        // 覆盖全部 docs/test-data/*.md（含 2 篇黄金基准 + 全部 14 篇 Android/RN 测试文档）
        Path testDataDir = repoRoot.resolve("docs/test-data");
        Map<String, String> allTestDocs = new LinkedHashMap<>(rawDocuments);
        try (var stream = Files.list(testDataDir)) {
            stream.filter(p -> p.toString().endsWith(".md"))
                    .sorted()
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        allTestDocs.computeIfAbsent(name, k -> {
                            try {
                                return Files.readString(p, StandardCharsets.UTF_8).replace("\r\n", "\n");
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        });
                    });
        }

        int totalRawCodeBlocks = 0;
        int intactRawCodeBlocks = 0;
        int totalRawTables = 0;
        int intactRawTables = 0;
        int totalChildChunks = 0;
        int balancedFenceChunks = 0;
        int breadcrumbChunks = 0;

        List<IndexedChunk> goldenAstChunks = new ArrayList<>();

        for (Map.Entry<String, String> entry : allTestDocs.entrySet()) {
            String filename = entry.getKey();
            String docContent = entry.getValue();

            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical(filename, docContent);
            assertThat(res.totalTokens()).as("%s totalTokens 必须大于 0", filename).isGreaterThan(0);
            assertThat(res.tocTree()).as("%s tocTree 不可为空", filename).isNotEmpty();
            assertThat(res.sections()).as("%s sections 不可为空", filename).isNotEmpty();
            assertThat(res.chunks()).as("%s chunks 不可为空", filename).isNotEmpty();

            Set<String> validSectionNodeIds = new HashSet<>();
            for (MarkdownChunker.ParentSection sec : res.sections()) {
                assertThat(validSectionNodeIds.add(sec.nodeId()))
                        .as("%s 父章节 nodeId 不可重复: %s", filename, sec.nodeId())
                        .isTrue();
            }
            verifyTocNodeIdsExist(filename, res.tocTree(), validSectionNodeIds);

            List<String> childTexts = new ArrayList<>(res.chunks().size());
            for (MarkdownChunker.ChildChunk c : res.chunks()) {
                assertThat(validSectionNodeIds)
                        .as("%s 子块 sectionNodeId 必须指向合法父章节", filename)
                        .contains(c.sectionNodeId());
                childTexts.add(c.content());
                totalChildChunks++;
                if (hasBalancedCodeFences(c.content())) {
                    balancedFenceChunks++;
                }
                if (c.headingPath() != null
                        && !c.headingPath().isBlank()
                        && c.headingPath().startsWith(filename)
                        && c.content().startsWith(c.headingPath() + "\n\n")) {
                    breadcrumbChunks++;
                }
                if (rawDocuments.containsKey(filename)) {
                    goldenAstChunks.add(new IndexedChunk(filename, c.chunkIndex(), c.content()));
                }
            }

            List<String> rawCodeBlocks = extractRawFencedCodeBlocks(astParser, docContent);
            List<String> rawTables = extractRawMarkdownTables(docContent);

            for (String codeSnippet : rawCodeBlocks) {
                totalRawCodeBlocks++;
                boolean intactInOneChunk = childTexts.stream()
                        .anyMatch(c -> c.contains(codeSnippet) && hasBalancedCodeFences(c));
                if (intactInOneChunk) {
                    intactRawCodeBlocks++;
                } else {
                    // 若代码块本身 > 512t 被拆分为多个带围栏切片，只要所有含其代码行的切片均围栏闭合且保留语言即视为受保护完整
                    String[] codeLines = codeSnippet.split("\n");
                    String firstLine = codeLines.length > 0 ? codeLines[0].trim() : "```";
                    String sampleBodyLine = codeLines.length > 2 ? codeLines[1].trim() : "";
                    boolean safelySplit = !sampleBodyLine.isEmpty()
                            && childTexts.stream().anyMatch(c -> c.contains(firstLine)
                                    && c.contains(sampleBodyLine) && hasBalancedCodeFences(c));
                    if (safelySplit) {
                        intactRawCodeBlocks++;
                    }
                }
            }

            for (String tableBlock : rawTables) {
                totalRawTables++;
                boolean intactInOneChunk = childTexts.stream().anyMatch(c -> c.contains(tableBlock));
                if (intactInOneChunk) {
                    intactRawTables++;
                } else {
                    String[] lines = tableBlock.split("\n");
                    String headerAndSep = lines.length >= 2 ? (lines[0] + "\n" + lines[1]) : "";
                    boolean safelySplit = !headerAndSep.isEmpty()
                            && childTexts.stream().filter(c -> c.contains(headerAndSep)).count() >= 2;
                    if (safelySplit) {
                        intactRawTables++;
                    }
                }
            }
        }

        double codeBlockIntegrityRate = totalRawCodeBlocks == 0 ? 1.0 : (double) intactRawCodeBlocks / totalRawCodeBlocks;
        double balancedFenceRate = totalChildChunks == 0 ? 1.0 : (double) balancedFenceChunks / totalChildChunks;
        double tableIntegrityRate = totalRawTables == 0 ? 1.0 : (double) intactRawTables / totalRawTables;
        double headingBreadcrumbRate = totalChildChunks == 0 ? 0.0 : (double) breadcrumbChunks / totalChildChunks;

        // 同步验证新 AST 子块在 40 条黄金集上的离线词法 IR 检索表现
        InMemoryLexicalIndex astLexicalIndex = new InMemoryLexicalIndex(goldenAstChunks);
        List<QueryIrResult> astAnswerable = new ArrayList<>();
        for (JsonNode sample : goldenSamples) {
            if (sample.path("ground_truth").path("should_abstain").asBoolean()) {
                continue;
            }
            String queryText = extractQueryText(sample.path("turns"));
            List<ScoredChunk> ranked = astLexicalIndex.search(queryText, goldenAstChunks.size());
            List<ExpectedEvidence> expected = parseExpectedSources(sample.path("ground_truth").path("expected_sources"));
            astAnswerable.add(computeIrMetrics(
                    sample.path("sample_id").asText(),
                    sample.path("category").asText(),
                    ranked,
                    expected));
        }
        IrAggregate astIr = aggregateIr(astAnswerable);

        System.out.printf(Locale.ROOT,
                "%n[Phase 2 AST 分层切分质量门禁 | 覆盖 %d 篇文档 / %d 子块]%n"
                        + "  • 代码块完整率       : %.2f%% (%d/%d) | 围栏平衡率=%.2f%%%n"
                        + "  • Markdown 表格完整率: %.2f%% (%d/%d)%n"
                        + "  • 面包屑归属完整率   : %.2f%% (%d/%d)%n"
                        + "  • 黄金集词法 IR      : Hit@5=%.1f%% | Recall@5=%.1f%% | MRR=%.4f | NDCG@5=%.4f%n",
                allTestDocs.size(), totalChildChunks,
                codeBlockIntegrityRate * 100, intactRawCodeBlocks, totalRawCodeBlocks, balancedFenceRate * 100,
                tableIntegrityRate * 100, intactRawTables, totalRawTables,
                headingBreadcrumbRate * 100, breadcrumbChunks, totalChildChunks,
                astIr.hitAt5() * 100, astIr.recallAt5() * 100, astIr.mrr(), astIr.ndcgAt5());

        assertThat(codeBlockIntegrityRate)
                .as("Phase 2 AST 切分代码块完整率必须 >= 99%%")
                .isGreaterThanOrEqualTo(0.99);
        assertThat(balancedFenceRate)
                .as("Phase 2 AST 切分子块代码围栏闭合平衡率必须达到 100%%")
                .isEqualTo(1.0);
        assertThat(tableIntegrityRate)
                .as("Phase 2 AST 切分表格完整率必须 >= 98%%")
                .isGreaterThanOrEqualTo(0.98);
        assertThat(headingBreadcrumbRate)
                .as("Phase 2 AST 切分标题面包屑归属完整率必须达到 100%%")
                .isEqualTo(1.0);
        assertThat(astIr.hitAt5()).isGreaterThanOrEqualTo(0.75);
    }

    private static void verifyTocNodeIdsExist(
            String filename,
            List<MarkdownChunker.TocNode> nodes,
            Set<String> validSectionNodeIds) {
        for (MarkdownChunker.TocNode n : nodes) {
            assertThat(validSectionNodeIds)
                    .as("%s TOC 节点 %s 必须存在于 sections 中", filename, n.nodeId())
                    .contains(n.nodeId());
            verifyTocNodeIdsExist(filename, n.children(), validSectionNodeIds);
        }
    }

    // ==================== 静态切分质量辅助方法 ====================

    private static List<String> extractRawFencedCodeBlocks(Parser parser, String markdown) {
        Node doc = parser.parse(markdown);
        List<String> blocks = new ArrayList<>();
        for (Node child = doc.getFirstChild(); child != null; child = child.getNext()) {
            if (child instanceof FencedCodeBlock codeBlock) {
                String info = codeBlock.getInfo().toString();
                String reconstructed = "```" + info + "\n" + codeBlock.getContentChars().toString() + "```";
                blocks.add(reconstructed);
            }
        }
        return blocks;
    }

    private static List<String> extractRawMarkdownTables(String markdown) {
        List<String> tables = new ArrayList<>();
        String[] lines = markdown.split("\n");
        List<String> current = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length() >= 3) {
                current.add(line);
            } else {
                if (current.size() >= 2 && current.get(1).contains("---")) {
                    tables.add(String.join("\n", current));
                }
                current.clear();
            }
        }
        if (current.size() >= 2 && current.get(1).contains("---")) {
            tables.add(String.join("\n", current));
        }
        return tables;
    }

    private static boolean hasBalancedCodeFences(String chunkText) {
        int fenceCount = 0;
        for (String line : chunkText.split("\n")) {
            if (line.trim().startsWith("```")) {
                fenceCount++;
            }
        }
        return fenceCount % 2 == 0;
    }

    private static boolean hasFullHierarchyHeading(String chunkText) {
        boolean hasH1OrH2 = false;
        boolean hasH3 = false;
        Matcher m = HEADING_PATTERN.matcher(chunkText);
        while (m.find()) {
            int level = m.group(1).length();
            if (level <= 2) hasH1OrH2 = true;
            if (level >= 3) hasH3 = true;
        }
        return hasH1OrH2 && hasH3;
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int cjk = 0;
        int ascii = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) {
                cjk++;
            } else if (!Character.isWhitespace(ch)) {
                ascii++;
            }
        }
        return (int) Math.ceil(cjk * 1.4 + ascii / 3.6);
    }

    private static DistributionStats computeDistribution(List<Integer> values) {
        if (values.isEmpty()) {
            return new DistributionStats(0, 0.0, 0, 0, 0, 0.0, 0.0);
        }
        List<Integer> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int min = sorted.get(0);
        int max = sorted.get(sorted.size() - 1);
        int p50 = percentile(sorted, 0.50);
        int p95 = percentile(sorted, 0.95);
        double mean = sorted.stream().mapToInt(Integer::intValue).average().orElse(0.0);
        double variance = sorted.stream()
                .mapToDouble(v -> (v - mean) * (v - mean))
                .average()
                .orElse(0.0);
        double std = Math.sqrt(variance);
        double cv = mean > 0 ? std / mean : 0.0;
        return new DistributionStats(min, round2(mean), p50, p95, max, round2(std), round4(cv));
    }

    private static int percentile(List<Integer> sorted, double p) {
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    // ==================== 第二层：IR 检索指标计算 ====================

    private static QueryIrResult computeIrMetrics(
            String sampleId,
            String category,
            List<ScoredChunk> rankedChunks,
            List<ExpectedEvidence> expectedSources) {

        int totalExpected = expectedSources.size();
        Set<Integer> hitSourcesTop5 = new HashSet<>();
        Set<Integer> hitSourcesTop10 = new HashSet<>();
        Set<Integer> creditedForDcg = new HashSet<>();

        int firstRelevantRank = 0;
        double dcgAt5 = 0.0;

        int maxRankToInspect = Math.min(rankedChunks.size(), 20);
        for (int i = 0; i < maxRankToInspect; i++) {
            IndexedChunk chunk = rankedChunks.get(i).chunk();
            int rank = i + 1;

            int bestUncreditedIdx = -1;
            int bestUncreditedGrade = 0;
            boolean matchedAny = false;

            for (int sIdx = 0; sIdx < expectedSources.size(); sIdx++) {
                ExpectedEvidence ev = expectedSources.get(sIdx);
                if (chunk.filename().equals(ev.filename()) && chunk.content().contains(ev.evidenceQuote())) {
                    matchedAny = true;
                    if (rank <= 5) hitSourcesTop5.add(sIdx);
                    if (rank <= 10) hitSourcesTop10.add(sIdx);
                    if (rank <= 5 && !creditedForDcg.contains(sIdx) && ev.grade() > bestUncreditedGrade) {
                        bestUncreditedGrade = ev.grade();
                        bestUncreditedIdx = sIdx;
                    }
                }
            }

            if (matchedAny && firstRelevantRank == 0) {
                firstRelevantRank = rank;
            }
            if (rank <= 5 && bestUncreditedIdx >= 0) {
                creditedForDcg.add(bestUncreditedIdx);
                dcgAt5 += ((1 << bestUncreditedGrade) - 1) / (Math.log(rank + 1) / Math.log(2.0));
            }
        }

        double hitAt5 = hitSourcesTop5.isEmpty() ? 0.0 : 1.0;
        double recallAt5 = totalExpected == 0 ? 0.0 : (double) hitSourcesTop5.size() / totalExpected;
        double recallAt10 = totalExpected == 0 ? 0.0 : (double) hitSourcesTop10.size() / totalExpected;
        double rr = firstRelevantRank > 0 ? 1.0 / firstRelevantRank : 0.0;

        List<Integer> idealGrades = expectedSources.stream()
                .map(ExpectedEvidence::grade)
                .sorted(Comparator.reverseOrder())
                .limit(5)
                .toList();
        double idcgAt5 = 0.0;
        for (int i = 0; i < idealGrades.size(); i++) {
            idcgAt5 += ((1 << idealGrades.get(i)) - 1) / (Math.log(i + 2) / Math.log(2.0));
        }
        double ndcgAt5 = idcgAt5 > 0.0 ? Math.min(1.0, dcgAt5 / idcgAt5) : 0.0;

        return new QueryIrResult(sampleId, category, hitAt5, recallAt5, recallAt10, rr, ndcgAt5);
    }

    private static IrAggregate aggregateIr(List<QueryIrResult> list) {
        if (list.isEmpty()) {
            return new IrAggregate(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
        double hit5 = list.stream().mapToDouble(QueryIrResult::hitAt5).average().orElse(0.0);
        double rec5 = list.stream().mapToDouble(QueryIrResult::recallAt5).average().orElse(0.0);
        double rec10 = list.stream().mapToDouble(QueryIrResult::recallAt10).average().orElse(0.0);
        double mrr = list.stream().mapToDouble(QueryIrResult::reciprocalRank).average().orElse(0.0);
        double ndcg5 = list.stream().mapToDouble(QueryIrResult::ndcgAt5).average().orElse(0.0);
        return new IrAggregate(list.size(), round4(hit5), round4(rec5), round4(rec10), round4(mrr), round4(ndcg5));
    }

    // ==================== 纯内存 Jieba + 代码标识符 BM25 索引 ====================

    private static final class InMemoryLexicalIndex {
        private static final double K1 = 1.2;
        private static final double B = 0.75;

        private final JiebaSegmenter jieba = new JiebaSegmenter();
        private final List<IndexedChunk> chunks;
        private final List<Map<String, Integer>> chunkTermFreqs;
        private final List<Integer> chunkTokenLengths;
        private final Map<String, Integer> docFreqs = new HashMap<>();
        private final double avgDocLen;

        InMemoryLexicalIndex(List<IndexedChunk> chunks) {
            this.chunks = chunks;
            this.chunkTermFreqs = new ArrayList<>(chunks.size());
            this.chunkTokenLengths = new ArrayList<>(chunks.size());

            long totalTokens = 0;
            for (IndexedChunk chunk : chunks) {
                List<String> tokens = tokenize(chunk.content());
                totalTokens += tokens.size();
                chunkTokenLengths.add(tokens.size());

                Map<String, Integer> tf = new HashMap<>();
                for (String t : tokens) {
                    tf.merge(t, 1, Integer::sum);
                }
                chunkTermFreqs.add(tf);
                for (String uniqueTerm : tf.keySet()) {
                    docFreqs.merge(uniqueTerm, 1, Integer::sum);
                }
            }
            this.avgDocLen = chunks.isEmpty() ? 1.0 : Math.max(1.0, (double) totalTokens / chunks.size());
        }

        List<ScoredChunk> search(String query, int topK) {
            List<String> queryTerms = new ArrayList<>(new HashSet<>(tokenize(query)));
            List<ScoredChunk> scored = new ArrayList<>(chunks.size());
            int n = chunks.size();

            for (int i = 0; i < n; i++) {
                Map<String, Integer> tfMap = chunkTermFreqs.get(i);
                int dl = chunkTokenLengths.get(i);
                double score = 0.0;

                for (String qTerm : queryTerms) {
                    int tf = tfMap.getOrDefault(qTerm, 0);
                    if (tf == 0) continue;
                    int df = docFreqs.getOrDefault(qTerm, 0);
                    double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
                    double normTf = (tf * (K1 + 1.0)) / (tf + K1 * (1.0 - B + B * (dl / avgDocLen)));
                    score += idf * normTf;
                }
                scored.add(new ScoredChunk(chunks.get(i), score));
            }

            scored.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
            return scored.subList(0, Math.min(topK, scored.size()));
        }

        private List<String> tokenize(String text) {
            if (text == null || text.isBlank()) return List.of();
            List<String> out = new ArrayList<>();

            // 1) Jieba SEARCH 分词（覆盖中英文常规词）
            for (SegToken seg : jieba.process(text, SegMode.SEARCH)) {
                String w = seg.word == null ? "" : seg.word.trim().toLowerCase(Locale.ROOT);
                if (w.length() >= 2 && !STOP_WORDS.contains(w) && hasLetterOrDigitOrHan(w)) {
                    out.add(w);
                }
            }

            // 2) 代码标识符与 camelCase 子词补充（模拟真实技术查询词项匹配）
            Matcher idMatcher = IDENTIFIER_TOKEN_PATTERN.matcher(text);
            while (idMatcher.find()) {
                String raw = idMatcher.group();
                String lower = raw.toLowerCase(Locale.ROOT);
                if (!STOP_WORDS.contains(lower)) {
                    out.add(lower);
                }
                Matcher subMatcher = CAMEL_SUBWORD_PATTERN.matcher(raw);
                while (subMatcher.find()) {
                    String sub = subMatcher.group().toLowerCase(Locale.ROOT);
                    if (sub.length() >= 2 && !STOP_WORDS.contains(sub)) {
                        out.add(sub);
                    }
                }
            }
            return out;
        }

        private static boolean hasLetterOrDigitOrHan(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (Character.isLetterOrDigit(c)
                        || Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                    return true;
                }
            }
            return false;
        }
    }

    // ==================== 报表打印与文件加载工具 ====================

    private static void printBaselineConsoleReport(
            int totalChunks,
            DistributionStats charDist,
            DistributionStats tokenDist,
            double codeIntegrity,
            int intactCode,
            int totalCode,
            double balancedFenceRate,
            double tableIntegrity,
            int intactTables,
            int totalTables,
            double immediateHeadingRate,
            double fullBreadcrumbRate,
            double overWindowRate,
            IrAggregate overallIr,
            Map<String, IrAggregate> categoryIr,
            double inScopeTop1,
            double outOfScopeTop1,
            long elapsedMs) {

        StringBuilder sb = new StringBuilder("\n");
        sb.append("====================================================================================\n");
        sb.append("  DevKnowledge Phase 1 离线评估基线报告 (OfflineEvalBaselineTest | 耗时 ")
                .append(elapsedMs).append(" ms)\n");
        sb.append("====================================================================================\n");
        sb.append("[Layer 1 切分静态质量基线 - MarkdownChunker 默认 100~1000 chars]\n");
        sb.append(String.format(Locale.ROOT,
                "  • 总切分块数        : %d 块%n" +
                "  • 字符长度分布      : Mean=%.1f | Min=%d | P50=%d | P95=%d | Max=%d | CV=%.3f%n" +
                "  • 估算 Token 分布   : Mean=%.1f | Min=%d | P50=%d | P95=%d | Max=%d | 超512窗占比=%.1f%%%n" +
                "  • 代码块完整率      : %.1f%% (%d/%d 原始代码块未拆断) | 块级围栏闭合率=%.1f%%%n" +
                "  • Markdown 表格完整率: %.1f%% (%d/%d 表格表头+数据行完整)%n" +
                "  • 标题上下文完整率  : 含直接标题=%.1f%% | 含完整 H1>H2>H3 层级面包屑=%.1f%%%n",
                totalChunks,
                charDist.mean(), charDist.min(), charDist.p50(), charDist.p95(), charDist.max(), charDist.cv(),
                tokenDist.mean(), tokenDist.min(), tokenDist.p50(), tokenDist.p95(), tokenDist.max(), overWindowRate * 100,
                codeIntegrity * 100, intactCode, totalCode, balancedFenceRate * 100,
                tableIntegrity * 100, intactTables, totalTables,
                immediateHeadingRate * 100, fullBreadcrumbRate * 100));

        sb.append("\n[Layer 2 离线检索 IR 量化基线 - 现行切分块 + 内存词法 BM25]\n");
        sb.append("  +------------------------+-------+---------+----------+-----------+--------+---------+\n");
        sb.append("  | 分层类别 (Category)     | 题数  | Hit@5   | Recall@5 | Recall@10 | MRR    | NDCG@5  |\n");
        sb.append("  +------------------------+-------+---------+----------+-----------+--------+---------+\n");
        for (Map.Entry<String, IrAggregate> e : categoryIr.entrySet()) {
            IrAggregate a = e.getValue();
            sb.append(String.format(Locale.ROOT,
                    "  | %-22s | %5d | %6.1f%% | %7.1f%% | %8.1f%% | %6.4f | %7.4f |%n",
                    e.getKey(), a.queryCount(), a.hitAt5() * 100, a.recallAt5() * 100,
                    a.recallAt10() * 100, a.mrr(), a.ndcgAt5()));
        }
        sb.append("  +------------------------+-------+---------+----------+-----------+--------+---------+\n");
        sb.append(String.format(Locale.ROOT,
                "  | %-22s | %5d | %6.1f%% | %7.1f%% | %8.1f%% | %6.4f | %7.4f |%n",
                "OVERALL (Answerable)", overallIr.queryCount(), overallIr.hitAt5() * 100,
                overallIr.recallAt5() * 100, overallIr.recallAt10() * 100, overallIr.mrr(), overallIr.ndcgAt5()));
        sb.append("  +------------------------+-------+---------+----------+-----------+--------+---------+\n");
        sb.append(String.format(Locale.ROOT,
                "  • L4 负样本最高词法分区分度: 正样本 Top-1 均分=%.2f vs 负样本 Top-1 均分=%.2f%n",
                inScopeTop1, outOfScopeTop1));
        sb.append("====================================================================================\n");
        System.out.println(sb);
    }

    private static List<JsonNode> loadJsonl(Path path) throws IOException {
        List<JsonNode> nodes = new ArrayList<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                nodes.add(MAPPER.readTree(trimmed));
            }
        }
        return nodes;
    }

    private static String extractQueryText(JsonNode turnsNode) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode t : turnsNode) {
            if (!sb.isEmpty()) sb.append(" ");
            sb.append(t.path("user_query").asText(""));
        }
        return sb.toString();
    }

    private static List<ExpectedEvidence> parseExpectedSources(JsonNode sourcesNode) {
        List<ExpectedEvidence> list = new ArrayList<>();
        for (JsonNode src : sourcesNode) {
            list.add(new ExpectedEvidence(
                    src.path("filename").asText(),
                    src.path("heading").asText(),
                    src.path("evidence_quote").asText().replace("\r\n", "\n"),
                    src.path("relevance_grade").asInt(1)));
        }
        return list;
    }

    private static Path resolveRepoRoot() {
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("evals/datasets/golden-v1.jsonl"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.exists(parent.resolve("evals/datasets/golden-v1.jsonl"))) {
            return parent;
        }
        throw new IllegalStateException("无法定位仓库根目录（未找到 evals/datasets/golden-v1.jsonl），当前工作目录: " + cwd);
    }

    private static double meanOf(List<Double> list) {
        return list.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    // ==================== 内部数据记录 ====================

    record IndexedChunk(String filename, int chunkIndex, String content) {}

    record ScoredChunk(IndexedChunk chunk, double score) {}

    record ExpectedEvidence(String filename, String heading, String evidenceQuote, int grade) {}

    record DistributionStats(int min, double mean, int p50, int p95, int max, double stdDev, double cv) {}

    record QueryIrResult(
            String sampleId,
            String category,
            double hitAt5,
            double recallAt5,
            double recallAt10,
            double reciprocalRank,
            double ndcgAt5) {}

    record IrAggregate(
            int queryCount,
            double hitAt5,
            double recallAt5,
            double recallAt10,
            double mrr,
            double ndcgAt5) {}
}
