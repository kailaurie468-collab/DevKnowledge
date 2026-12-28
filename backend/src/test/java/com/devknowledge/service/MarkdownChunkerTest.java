package com.devknowledge.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MarkdownChunker - flexmark AST 切分")
class MarkdownChunkerTest {

    private MarkdownChunker chunker;

    @BeforeEach
    void setUp() {
        chunker = new MarkdownChunker();
    }

    // ==================== 边界条件 ====================

    @Nested
    @DisplayName("边界条件")
    class EdgeCases {

        @Test
        @DisplayName("null 输入返回空列表")
        void nullInput() {
            assertThat(chunker.split(null, null, null)).isEmpty();
        }

        @Test
        @DisplayName("空字符串返回空列表")
        void emptyInput() {
            assertThat(chunker.split("", null, null)).isEmpty();
        }

        @Test
        @DisplayName("纯空白返回空列表")
        void blankInput() {
            assertThat(chunker.split("   \n\n  ", null, null)).isEmpty();
        }

        @Test
        @DisplayName("纯文本无标题返回单个 chunk")
        void plainTextNoHeading() {
            String content = "Plain text without heading structure for testing chunker behavior.";
            List<String> chunks = chunker.split(content, null, null);
            assertThat(chunks).hasSize(1);
            assertThat(chunks.get(0)).contains("Plain text");
        }
    }

    // ==================== 标题切分 ====================

    @Nested
    @DisplayName("标题切分")
    class HeadingSplit {

        @Test
        @DisplayName("按 h1 标题切分：内容超过 maxSize 时分为独立 chunk")
        void splitByH1() {
            // 每段内容足够长，使得合并后超过 maxSize=80
            String content = "# Chapter One\n\n" + "A".repeat(60) + "\n\n" +
                    "# Chapter Two\n\n" + "B".repeat(60);
            List<String> chunks = chunker.split(content, 20, 80);
            // 两段各 73 字符，合并后 148 > 80，应分为 2 个 chunk
            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0)).contains("# Chapter One");
            assertThat(chunks.get(1)).contains("# Chapter Two");
        }

        @Test
        @DisplayName("短段落自动合并（合并后不超过 maxSize）")
        void mergeShortSections() {
            String content = "# Section A\n\nShort content.\n\n" +
                    "# Section B\n\nAlso short content.";
            // maxSize=1000，两段合并后远小于 1000，应合并为 1 个 chunk
            List<String> chunks = chunker.split(content, 20, 1000);
            assertThat(chunks).hasSize(1);
        }

        @Test
        @DisplayName("多级标题（h1/h2/h3）每个标题创建独立 section")
        void splitByMultiLevelHeadings() {
            // 每个标题都会触发新 section，无论层级
            String sub1 = "X".repeat(60);
            String sub2 = "Y".repeat(60);
            String content = "# Overview\n\n" + sub1 + "\n\n" +
                    "## Background\n\nDetails here.\n\n" +
                    "# Implementation\n\n" + sub2;
            List<String> chunks = chunker.split(content, 20, 80);
            // 3 个标题 = 3 个 section，各自独立
            assertThat(chunks).hasSize(3);
            assertThat(chunks.get(0)).contains("# Overview");
            assertThat(chunks.get(1)).contains("## Background");
            assertThat(chunks.get(2)).contains("# Implementation");
        }
    }

    // ==================== 代码块保留 ====================

    @Nested
    @DisplayName("代码块保留")
    class CodeBlockPreservation {

        @Test
        @DisplayName("围栏代码块完整保留在同一 chunk")
        void fencedCodeBlockPreserved() {
            String content = "# Example\n\nHere is Java code:\n\n" +
                    "```java\npublic class Hello {\n    System.out.println(\"Hello\");\n}\n```\n\n" +
                    "Text after code block.";
            List<String> chunks = chunker.split(content, 20, 1000);
            String allContent = String.join("\n", chunks);
            assertThat(allContent).contains("```java");
            assertThat(allContent).contains("Hello");
        }

        @Test
        @DisplayName("带语言标识的代码块保留语言标记")
        void codeBlockWithLanguage() {
            String content = "# Config\n\n```yaml\nserver:\n  port: 8080\n```";
            List<String> chunks = chunker.split(content, 20, 1000);
            String allContent = String.join("\n", chunks);
            assertThat(allContent).contains("```yaml");
        }
    }

    // ==================== 合并与拆分 ====================

    @Nested
    @DisplayName("合并与拆分")
    class MergeAndSplit {

        @Test
        @DisplayName("超长段落按 maxSize 拆分")
        void splitLongSection() {
            StringBuilder sb = new StringBuilder("# Title\n\n");
            for (int i = 0; i < 50; i++) {
                sb.append("This is paragraph ").append(i + 1).append(" for testing long text splitting. ");
            }
            List<String> chunks = chunker.split(sb.toString(), 50, 300);
            assertThat(chunks.size()).isGreaterThan(1);
            for (String chunk : chunks) {
                assertThat(chunk.length()).isLessThanOrEqualTo(400);
            }
        }

        @Test
        @DisplayName("自定义 minSize 和 maxSize 参数生效")
        void customSizeParams() {
            // 每段 60 字符，maxSize=70 无法合并两段（60+2+60=122 > 70）
            String content = "# Section One\n\n" + "A".repeat(60) + "\n\n" +
                    "# Section Two\n\n" + "B".repeat(60);
            List<String> chunks = chunker.split(content, 20, 70);
            assertThat(chunks.size()).isGreaterThanOrEqualTo(2);
        }

        @Test
        @DisplayName("最后一个 chunk 太小时尝试与前一个合并")
        void mergeSmallLastChunk() {
            // 第一段足够长，最后一段很短
            String content = "# Big\n\n" + "X".repeat(200) + "\n\n" +
                    "# Tiny\n\nShort.";
            List<String> chunks = chunker.split(content, 50, 300);
            // 最后一个短 chunk 应与前一个合并
            assertThat(chunks).hasSize(1);
        }
    }

    // ==================== 中文断行 ====================

    @Nested
    @DisplayName("中文断行")
    class ChineseLineBreak {

        @Test
        @DisplayName("超长段落在标点处断行")
        void breakAtPunctuation() {
            StringBuilder sb = new StringBuilder("# Title\n\n");
            for (int i = 0; i < 20; i++) {
                sb.append("This is sentence one. This is sentence two. This is sentence three. ");
            }
            List<String> chunks = chunker.split(sb.toString(), 50, 200);
            assertThat(chunks.size()).isGreaterThan(1);
        }
    }

    // ==================== Phase 2 AST 分层切分测试 ====================

    @Nested
    @DisplayName("Phase 2 AST 分层切分（chunkHierarchical / chunk）")
    class HierarchicalAstChunking {

        @Test
        @DisplayName("空输入返回空目录树、0 token 与空列表")
        void emptyHierarchicalInput() {
            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("empty.md", "   \n ");
            assertThat(res.tocTree()).isEmpty();
            assertThat(res.totalTokens()).isZero();
            assertThat(res.sections()).isEmpty();
            assertThat(res.chunks()).isEmpty();
            assertThat(chunker.chunk("  ")).isEmpty();
        }

        @Test
        @DisplayName("单次遍历产出完整 TOC 树、父章节与 100% 面包屑归属子块")
        void producesTocTreeSectionsAndBreadcrumbChunks() {
            String md = """
                    # ViewModel 指南

                    ## 1. 核心机制

                    ### 1.1 状态保持

                    ViewModel 在配置变更（如屏幕旋转）期间自动存活并保留 UI 状态。

                    ```java
                    public class SampleViewModel extends ViewModel {
                        private final MutableLiveData<String> title = new MutableLiveData<>("Init");
                        public LiveData<String> getTitle() { return title; }
                    }
                    ```

                    ## 2. 对比表格

                    | 组件 | 生命周期 | 适用场景 |
                    | --- | --- | --- |
                    | ViewModel | 跨越配置变更 | 页面状态持有 |
                    | SavedStateHandle | 跨越进程重建 | 关键参数恢复 |
                    """;

            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("vm-guide.md", md);

            assertThat(res.totalTokens()).isGreaterThan(0);
            assertThat(res.tocTree()).hasSize(1);
            MarkdownChunker.TocNode root = res.tocTree().get(0);
            assertThat(root.title()).isEqualTo("ViewModel 指南");
            assertThat(root.children()).hasSize(2);
            assertThat(root.children().get(0).children()).hasSize(1);
            assertThat(res.tocTreeAsMaps()).hasSize(1);

            // 所有 TOC 节点与所有子块引用的 sectionNodeId 必须 100% 存在于 sections
            var sectionIds = res.sections().stream().map(MarkdownChunker.ParentSection::nodeId).toList();
            assertThat(sectionIds).doesNotHaveDuplicates();
            assertThat(res.chunks()).isNotEmpty();
            for (MarkdownChunker.ChildChunk c : res.chunks()) {
                assertThat(sectionIds).contains(c.sectionNodeId());
                assertThat(c.headingPath()).startsWith("vm-guide.md > ViewModel 指南");
                assertThat(c.content()).startsWith(c.headingPath() + "\n\n");
                assertThat(c.tokenCount()).isGreaterThan(0);
                assertThat(c.metadata()).containsKey("nodeId").containsKey("headingPath").containsKey("chunkType");
            }

            // 表格块与代码块均完整保留且有准确元数据
            assertThat(res.chunks().stream().anyMatch(MarkdownChunker.ChildChunk::hasCode)).isTrue();
            assertThat(res.chunks().stream().anyMatch(MarkdownChunker.ChildChunk::hasTable)).isTrue();
            assertThat(chunker.chunk(md)).hasSize(res.chunks().size());
        }

        @Test
        @DisplayName("超长正文切片自动注入 32–48t 纯文本 overlap 且保持面包屑")
        void longProseAppliesSafeOverlap() {
            StringBuilder md = new StringBuilder("# 长文测试\n\n## 详细原理\n\n");
            for (int i = 1; i <= 45; i++) {
                md.append("第 ").append(i)
                        .append(" 段核心说明：PostgreSQL 混合检索结合词法 BM25 与 pgvector 向量索引，在高并发下仍保持稳定召回率。");
                if (i % 3 == 0) {
                    md.append("\n\n");
                }
            }

            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("rag.md", md.toString());
            assertThat(res.chunks().size()).isGreaterThanOrEqualTo(3);

            long overlapChunks = res.chunks().stream()
                    .filter(c -> Boolean.TRUE.equals(c.metadata().get("hasOverlap")))
                    .count();
            assertThat(overlapChunks).isGreaterThanOrEqualTo(2);

            for (MarkdownChunker.ChildChunk c : res.chunks()) {
                assertThat(c.content()).startsWith("rag.md > 长文测试 > 详细原理\n\n");
                assertThat(c.tokenCount()).isLessThanOrEqualTo(MarkdownChunker.ATOMIC_BLOCK_MAX_TOKENS);
            }
        }

        @Test
        @DisplayName("<=512t 代码块原子保护不被拆断")
        void atomicCodeBlockUnder512Tokens() {
            StringBuilder code = new StringBuilder();
            code.append("public class AtomicService {\n");
            for (int i = 0; i < 18; i++) {
                code.append("    public String handleStep").append(i)
                        .append("(String input) { return input.trim() + \"_").append(i).append("\"; }\n");
            }
            code.append("}\n");

            String md = "# Atomic\n\n## Code\n\n```java\n" + code + "```\n";
            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("atomic.md", md);

            assertThat(res.chunks())
                    .anySatisfy(c -> {
                        assertThat(c.hasCode()).isTrue();
                        assertThat(c.content()).contains("handleStep0").contains("handleStep17");
                        assertThat(countFenceLines(c.content()) % 2).isZero();
                    });
        }

        @Test
        @DisplayName(">512t 超长代码块仅在方法/空行边界拆分并成对闭合重开带语言围栏（围栏平衡率 100%）")
        void oversizedCodeBlockSplitsWithBalancedLanguageFences() {
            StringBuilder code = new StringBuilder();
            code.append("public class LargeRepository {\n\n");
            for (int m = 1; m <= 25; m++) {
                code.append("    public List<String> queryItemsBatch").append(m).append("(String tenantId, int limit) {\n")
                        .append("        List<String> results = new ArrayList<>();\n")
                        .append("        for (int i = 0; i < limit; i++) {\n")
                        .append("            results.add(tenantId + \"-item-\" + i + \"-batch-").append(m).append("\");\n")
                        .append("        }\n")
                        .append("        return results;\n")
                        .append("    }\n\n");
            }
            code.append("}\n");

            String md = "# Big Code\n\n## Repository\n\n```java\n" + code + "```\n";
            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("repo.md", md);

            assertThat(res.chunks().size()).isGreaterThanOrEqualTo(2);
            for (MarkdownChunker.ChildChunk c : res.chunks()) {
                assertThat(c.hasCode()).isTrue();
                assertThat(c.content()).contains("```java\n");
                assertThat(countFenceLines(c.content())).as("每个代码子块围栏必须成对闭合").isEqualTo(2);
                assertThat(c.content()).startsWith("repo.md > Big Code > Repository\n\n");
            }

            String joined = res.chunks().stream().map(MarkdownChunker.ChildChunk::content)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(joined).contains("queryItemsBatch1").contains("queryItemsBatch25");
        }

        @Test
        @DisplayName(">512t 超长 Markdown 表格按行拆分且每片重复表头与分隔行")
        void oversizedTableRepeatsHeaderAndSeparatorInEverySlice() {
            StringBuilder table = new StringBuilder();
            table.append("| 配置项 | 类型 | 默认值 | 说明 |\n");
            table.append("| --- | --- | --- | --- |\n");
            for (int r = 1; r <= 45; r++) {
                table.append("| app.feature.option_").append(r)
                        .append(" | String | default_val_").append(r)
                        .append(" | 用于控制检索管道第 ").append(r).append(" 项精细化参数与回退阈值 |\n");
            }

            String md = "# 配置参考\n\n## 参数表\n\n" + table;
            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("config.md", md);

            assertThat(res.chunks().size()).isGreaterThanOrEqualTo(2);
            for (MarkdownChunker.ChildChunk c : res.chunks()) {
                assertThat(c.hasTable()).isTrue();
                assertThat(c.content()).contains("| 配置项 | 类型 | 默认值 | 说明 |\n| --- | --- | --- | --- |");
                assertThat(c.content()).startsWith("config.md > 配置参考 > 参数表\n\n");
            }

            String joined = res.chunks().stream().map(MarkdownChunker.ChildChunk::content)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(joined).contains("app.feature.option_1").contains("app.feature.option_45");
        }

        @Test
        @DisplayName("超 1536t 长章节仅在顶层块边界拆分为多个父章节")
        void oversizedSectionSplitsParentSectionsAtTopLevelBoundaries() {
            StringBuilder md = new StringBuilder("# 架构手册\n\n## 深度实现\n\n");
            for (int p = 1; p <= 20; p++) {
                md.append("第 ").append(p).append(" 节架构要点说明：")
                        .append("在大型全栈知识库系统中，通过 AST 父子拆表分离检索粒度与生成上下文粒度，可以有效兼顾召回精度与上下文完整性。".repeat(3))
                        .append("\n\n");
            }

            MarkdownChunker.HierarchicalChunkResult res = chunker.chunkHierarchical("arch.md", md.toString());
            long deepParts = res.sections().stream()
                    .filter(s -> s.headingPath().endsWith("深度实现"))
                    .count();
            assertThat(deepParts).isGreaterThanOrEqualTo(2);
            for (MarkdownChunker.ParentSection sec : res.sections()) {
                assertThat(sec.tokenCount()).isLessThanOrEqualTo(MarkdownChunker.PARENT_MAX_TOKENS);
            }
        }

        private int countFenceLines(String text) {
            int count = 0;
            for (String line : text.split("\n")) {
                if (line.trim().startsWith("```")) {
                    count++;
                }
            }
            return count;
        }
    }
}
