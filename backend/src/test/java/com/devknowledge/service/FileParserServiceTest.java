package com.devknowledge.service;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("FileParserService - 文件解析")
class FileParserServiceTest {

    private FileParserService parser;

    @BeforeEach
    void setUp() {
        parser = new FileParserService();
    }

    // ==================== 小文件直接解析 ====================

    @Nested
    @DisplayName("小文件解析（< 1MB）")
    class SmallFileParsing {

        @Test
        @DisplayName("TXT 文件直接解析")
        void parseTxt() throws IOException {
            byte[] content = "Hello, World!\n你好世界".getBytes(StandardCharsets.UTF_8);
            String result = parser.parse("test.txt", content);
            assertThat(result).isEqualTo("Hello, World!\n你好世界");
        }

        @Test
        @DisplayName("MD 文件直接解析")
        void parseMd() throws IOException {
            byte[] content = "# 标题\n\n正文内容".getBytes(StandardCharsets.UTF_8);
            String result = parser.parse("test.md", content);
            assertThat(result).contains("# 标题");
            assertThat(result).contains("正文内容");
        }

        @Test
        @DisplayName("markdown 后缀也能解析")
        void parseMarkdown() throws IOException {
            byte[] content = "内容".getBytes(StandardCharsets.UTF_8);
            String result = parser.parse("test.markdown", content);
            assertThat(result).isEqualTo("内容");
        }

        @Test
        @DisplayName("不支持的文件格式抛出异常")
        void unsupportedFormat() {
            byte[] content = "data".getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> parser.parse("test.xlsx", content))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("不支持的文件格式");
        }
    }

    // ==================== 大文件流式解析 ====================

    @Nested
    @DisplayName("大文件流式解析（>= 1MB）")
    class LargeFileParsing {

        @Test
        @DisplayName("大文件流式解析结果与直接解析一致")
        void streamingConsistency() throws IOException {
            // 构造 1.5MB 的内容
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 50000; i++) {
                sb.append("这是第").append(i).append("行内容，用于测试大文件流式解析。\n");
            }
            byte[] content = sb.toString().getBytes(StandardCharsets.UTF_8);

            // 确认超过 1MB
            assertThat(content.length).isGreaterThan(1024 * 1024);

            String result = parser.parse("large.txt", content);
            assertThat(result).isNotEmpty();
            assertThat(result).contains("第0行");
            assertThat(result).contains("第49999行");
        }

        @Test
        @DisplayName("大文件不丢失内容")
        void noContentLoss() throws IOException {
            String original = "A".repeat(1_500_000); // 1.5MB 纯 ASCII
            byte[] content = original.getBytes(StandardCharsets.UTF_8);
            String result = parser.parse("large.txt", content);
            assertThat(result).hasSize(1_500_000);
        }
    }

    // ==================== InputStream 解析 ====================

    @Nested
    @DisplayName("InputStream 解析")
    class StreamParsing {

        @Test
        @DisplayName("从 InputStream 解析文本")
        void parseFromInputStream() throws IOException {
            byte[] content = "流式输入内容".getBytes(StandardCharsets.UTF_8);
            InputStream is = new ByteArrayInputStream(content);
            String result = parser.parseFromStream("test.txt", is);
            assertThat(result).isEqualTo("流式输入内容");
        }

        @Test
        @DisplayName("大 InputStream 流式解析")
        void parseLargeStream() throws IOException {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10000; i++) {
                sb.append("Stream line ").append(i).append("\n");
            }
            byte[] content = sb.toString().getBytes(StandardCharsets.UTF_8);
            InputStream is = new ByteArrayInputStream(content);
            String result = parser.parseFromStream("large.txt", is);
            assertThat(result).contains("Stream line 0");
            assertThat(result).contains("Stream line 9999");
        }
    }

    // ==================== DOCX 保序解析与 Markdown 表格转写 ====================

    @Nested
    @DisplayName("DOCX Heading1-6 与 XWPFTable 保序转写")
    class DocxStructuredParsing {

        @Test
        @DisplayName("按 bodyElements 原始顺序转写 Heading1-6、正文与对齐转义的 Markdown 表格")
        void parseDocxPreservesOrderHeadingsAndMarkdownTables() throws IOException {
            byte[] docxBytes = createSampleDocxBytes();

            String parsed = parser.parse("architecture.docx", docxBytes);
            String parsedFromStream = parser.parseFromStream("architecture.docx", new ByteArrayInputStream(docxBytes));

            assertThat(parsed).isEqualTo(parsedFromStream);

            // 验证 Heading1 / Heading2 / outlineLvl Heading3 正确转为 Markdown 标题
            assertThat(parsed).contains("# 1. 系统总览");
            assertThat(parsed).contains("## 1.1 组件对比");
            assertThat(parsed).contains("### 1.1.1 关键约束");

            // 验证表格转义管道符 | -> \|、多段落/换行 -> <br>、不齐列补齐与表头分隔行
            assertThat(parsed).contains("| 模块 | 协议 | 说明 |");
            assertThat(parsed).contains("| --- | --- | --- |");
            assertThat(parsed).contains("| Gateway | HTTP\\|SSE | 第一行<br>第二行 |");
            // 第 3 行只有 2 个单元格，自动补齐第 3 列为空单元格
            assertThat(parsed).contains("| Worker | Async |  |");

            // 验证严格保序：H1 -> 导语 -> H2 -> 表格 -> H3 -> 结尾段落
            int idxH1 = parsed.indexOf("# 1. 系统总览");
            int idxIntro = parsed.indexOf("这是系统架构导语段落。");
            int idxH2 = parsed.indexOf("## 1.1 组件对比");
            int idxTable = parsed.indexOf("| 模块 | 协议 | 说明 |");
            int idxH3 = parsed.indexOf("### 1.1.1 关键约束");
            int idxTail = parsed.indexOf("结尾补充说明。");

            assertThat(idxH1).isGreaterThanOrEqualTo(0);
            assertThat(idxIntro).isGreaterThan(idxH1);
            assertThat(idxH2).isGreaterThan(idxIntro);
            assertThat(idxTable).isGreaterThan(idxH2);
            assertThat(idxH3).isGreaterThan(idxTable);
            assertThat(idxTail).isGreaterThan(idxH3);
        }

        @Test
        @DisplayName("DOCX 转写产物可直接接入 MarkdownChunker.chunkHierarchical 解析 TOC 与表格块")
        void parsedDocxIntegratesWithAstChunker() throws IOException {
            byte[] docxBytes = createSampleDocxBytes();
            String markdown = parser.parse("architecture.docx", docxBytes);

            MarkdownChunker chunker = new MarkdownChunker();
            MarkdownChunker.HierarchicalChunkResult result =
                    chunker.chunkHierarchical("architecture.docx", markdown);

            assertThat(result.tocTree()).hasSize(1);
            assertThat(result.tocTree().get(0).title()).isEqualTo("1. 系统总览");
            assertThat(result.tocTree().get(0).children()).hasSize(1);
            assertThat(result.tocTree().get(0).children().get(0).children()).hasSize(1);
            assertThat(result.chunks().stream().anyMatch(MarkdownChunker.ChildChunk::hasTable)).isTrue();
            assertThat(result.chunks()).allSatisfy(c ->
                    assertThat(c.content()).startsWith(c.headingPath() + "\n\n"));
        }

        private byte[] createSampleDocxBytes() throws IOException {
            try (XWPFDocument doc = new XWPFDocument();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                // H1 via style Heading1
                XWPFParagraph h1 = doc.createParagraph();
                h1.setStyle("Heading1");
                h1.createRun().setText("1. 系统总览");

                // Normal paragraph
                XWPFParagraph intro = doc.createParagraph();
                intro.createRun().setText("这是系统架构导语段落。");

                // H2 via style "Heading 2"
                XWPFParagraph h2 = doc.createParagraph();
                h2.setStyle("Heading 2");
                h2.createRun().setText("1.1 组件对比");

                // Table with 3 columns, pipe char, multiline cell, and a short 2-cell row
                XWPFTable table = doc.createTable(1, 3);
                XWPFTableRow header = table.getRow(0);
                header.getCell(0).setText("模块");
                header.getCell(1).setText("协议");
                header.getCell(2).setText("说明");

                XWPFTableRow row1 = table.createRow();
                row1.getCell(0).setText("Gateway");
                row1.getCell(1).setText("HTTP|SSE");
                // 多段落模拟单元格内换行
                row1.getCell(2).setText("第一行");
                row1.getCell(2).addParagraph().createRun().setText("第二行");

                // 手动构造不齐列（仅 2 列）的行，验证自动对齐补空
                XWPFTableRow shortRow = table.createRow();
                while (shortRow.getTableCells().size() > 2) {
                    shortRow.removeCell(shortRow.getTableCells().size() - 1);
                }
                shortRow.getCell(0).setText("Worker");
                shortRow.getCell(1).setText("Async");

                // H3 via OOXML outlineLvl = 2 (0-based -> level 3)
                XWPFParagraph h3 = doc.createParagraph();
                h3.getCTP().addNewPPr().addNewOutlineLvl().setVal(BigInteger.valueOf(2));
                h3.createRun().setText("1.1.1 关键约束");

                XWPFParagraph tail = doc.createParagraph();
                tail.createRun().setText("结尾补充说明。");

                doc.write(out);
                return out.toByteArray();
            }
        }
    }
}
