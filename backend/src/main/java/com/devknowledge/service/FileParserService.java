package com.devknowledge.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class FileParserService {

    private static final Logger log = LoggerFactory.getLogger(FileParserService.class);

    /** 大文件阈值：1MB，超过此大小的文本文件使用流式解析 */
    private static final int LARGE_FILE_THRESHOLD = 1024 * 1024;

    /** Word 标题样式名匹配（兼容英文 Heading1 / Heading 1 与中文 标题 1 / 标题1） */
    private static final Pattern DOCX_HEADING_STYLE = Pattern.compile("(?i)^(?:heading|标题)\\s*([1-6])$");

    /**
     * 从文件字节流中提取纯文本/结构化 Markdown 内容
     * 小文件（< 1MB）直接转换，大文件（>= 1MB）使用流式解析
     */
    public String parse(String filename, byte[] content) throws IOException {
        String ext = getExtension(filename).toLowerCase();
        return switch (ext) {
            case "txt", "md", "markdown" -> {
                if (content.length < LARGE_FILE_THRESHOLD) {
                    yield parseText(content);
                } else {
                    log.info("大文件流式解析: {} ({}KB)", filename, content.length / 1024);
                    yield parseTextStreaming(content);
                }
            }
            case "pdf" -> parsePdf(content);
            case "docx" -> parseDocx(content);
            default -> throw new IOException("不支持的文件格式: " + ext);
        };
    }

    /**
     * 从 InputStream 解析文本（用于流式上传）
     * 自动根据流大小选择直接解析或流式解析
     */
    public String parseFromStream(String filename, InputStream inputStream) throws IOException {
        String ext = getExtension(filename).toLowerCase();
        return switch (ext) {
            case "txt", "md", "markdown" -> parseTextFromStream(inputStream);
            case "pdf" -> parsePdf(inputStream.readAllBytes());
            case "docx" -> parseDocx(inputStream.readAllBytes());
            default -> throw new IOException("不支持的文件格式: " + ext);
        };
    }

    /**
     * 直接将 byte[] 转换为 String（适用于小文件 < 1MB）
     */
    private String parseText(byte[] content) {
        return new String(content, StandardCharsets.UTF_8);
    }

    /**
     * 流式解析大文本文件（>= 1MB）
     */
    private String parseTextStreaming(byte[] content) throws IOException {
        try (InputStream is = new ByteArrayInputStream(content);
             InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8);
             BufferedReader br = new BufferedReader(reader, 65536)) {

            StringBuilder sb = new StringBuilder(content.length);
            char[] buffer = new char[65536];
            int charsRead;
            while ((charsRead = br.read(buffer)) != -1) {
                sb.append(buffer, 0, charsRead);
            }
            return sb.toString();
        }
    }

    /**
     * 从 InputStream 流式解析文本内容
     */
    private String parseTextFromStream(InputStream inputStream) throws IOException {
        try (InputStreamReader reader = new InputStreamReader(inputStream, StandardCharsets.UTF_8);
             BufferedReader br = new BufferedReader(reader, 65536)) {

            StringBuilder sb = new StringBuilder();
            char[] buffer = new char[65536];
            int charsRead;
            while ((charsRead = br.read(buffer)) != -1) {
                sb.append(buffer, 0, charsRead);
            }
            return sb.toString();
        }
    }

    private String parsePdf(byte[] content) throws IOException {
        try (PDDocument doc = Loader.loadPDF(content)) {
            PDFTextStripper stripper = new PDFTextStripper();
            return stripper.getText(doc);
        }
    }

    /**
     * 解析 DOCX 文档：严格按 {@code doc.getBodyElements()} 原始顺序保序转写
     * {@code Heading1-6} 标题、正文段落与 {@code XWPFTable} 标准 Markdown 表格。
     */
    private String parseDocx(byte[] content) throws IOException {
        try (InputStream is = new ByteArrayInputStream(content);
             XWPFDocument doc = new XWPFDocument(is)) {
            List<String> blocks = new ArrayList<>();
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph para) {
                    String rendered = renderDocxParagraph(doc, para);
                    if (!rendered.isEmpty()) {
                        blocks.add(rendered);
                    }
                } else if (element instanceof XWPFTable table) {
                    String rendered = renderDocxTableAsMarkdown(table);
                    if (!rendered.isEmpty()) {
                        blocks.add(rendered);
                    }
                }
            }
            return String.join("\n\n", blocks).trim();
        }
    }

    private String renderDocxParagraph(XWPFDocument doc, XWPFParagraph para) {
        String rawText = para.getText();
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        String normalized = rawText.replace("\r\n", "\n").replace("\r", "\n").trim();
        int headingLevel = resolveHeadingLevel(doc, para);
        if (headingLevel >= 1 && headingLevel <= 6) {
            // Markdown 标题单行化，避免内部软回车破坏 AST 标题解析
            String singleLineTitle = normalized.replaceAll("\\s*\\n\\s*", " ").trim();
            return "#".repeat(headingLevel) + " " + singleLineTitle;
        }
        return normalized;
    }

    private int resolveHeadingLevel(XWPFDocument doc, XWPFParagraph para) {
        String styleId = para.getStyle();
        int fromId = parseHeadingLevelFromStyleName(styleId);
        if (fromId > 0) {
            return fromId;
        }

        if (styleId != null && !styleId.isBlank()) {
            XWPFStyles styles = doc.getStyles();
            if (styles != null) {
                XWPFStyle style = styles.getStyle(styleId);
                if (style != null) {
                    int fromName = parseHeadingLevelFromStyleName(style.getName());
                    if (fromName > 0) {
                        return fromName;
                    }
                }
            }
        }

        // 兜底检查 Word 大纲级别（outlineLvl: 0..5 对应 H1..H6）
        try {
            if (para.getCTP() != null
                    && para.getCTP().isSetPPr()
                    && para.getCTP().getPPr().isSetOutlineLvl()
                    && para.getCTP().getPPr().getOutlineLvl().getVal() != null) {
                int outlineLvl = para.getCTP().getPPr().getOutlineLvl().getVal().intValue();
                if (outlineLvl >= 0 && outlineLvl <= 5) {
                    return outlineLvl + 1;
                }
            }
        } catch (Exception ignored) {
            // 忽略非标准 OOXML 节点异常
        }
        return 0;
    }

    private int parseHeadingLevelFromStyleName(String styleName) {
        if (styleName == null || styleName.isBlank()) {
            return 0;
        }
        Matcher m = DOCX_HEADING_STYLE.matcher(styleName.trim());
        if (m.matches()) {
            return Integer.parseInt(m.group(1));
        }
        return 0;
    }

    /**
     * 将 Word 表格转写为标准 GFM Markdown 表格：
     * - 统计所有行最大列宽（兼容合并单元格 gridSpan 与不齐行），不足列自动补空单元格对齐；
     * - 单元格内管道符 {@code |} 转义为 {@code \|}，多段落与换行转写为 {@code <br>}；
     * - 自动生成标准表头分隔行 {@code | --- | --- |}。
     */
    private String renderDocxTableAsMarkdown(XWPFTable table) {
        List<XWPFTableRow> tableRows = table.getRows();
        if (tableRows == null || tableRows.isEmpty()) {
            return "";
        }

        List<List<String>> matrix = new ArrayList<>(tableRows.size());
        int maxCols = 0;

        for (XWPFTableRow row : tableRows) {
            List<XWPFTableCell> cells = row.getTableCells();
            List<String> rowValues = new ArrayList<>();
            if (cells != null) {
                for (XWPFTableCell cell : cells) {
                    rowValues.add(extractEscapedCellText(cell));
                    int gridSpan = resolveCellGridSpan(cell);
                    for (int s = 1; s < gridSpan; s++) {
                        rowValues.add("");
                    }
                }
            }
            if (!rowValues.isEmpty()) {
                maxCols = Math.max(maxCols, rowValues.size());
                matrix.add(rowValues);
            }
        }

        if (maxCols == 0 || matrix.isEmpty()) {
            return "";
        }

        // 所有行按最大列宽补齐空单元格，确保 Markdown 表格列数严格对齐
        for (List<String> row : matrix) {
            while (row.size() < maxCols) {
                row.add("");
            }
        }

        StringBuilder sb = new StringBuilder();
        appendMarkdownTableRow(sb, matrix.get(0));
        sb.append("\n");
        appendMarkdownSeparatorRow(sb, maxCols);

        for (int i = 1; i < matrix.size(); i++) {
            sb.append("\n");
            appendMarkdownTableRow(sb, matrix.get(i));
        }
        return sb.toString();
    }

    private String extractEscapedCellText(XWPFTableCell cell) {
        if (cell == null) {
            return "";
        }
        List<XWPFParagraph> paragraphs = cell.getParagraphs();
        String raw;
        if (paragraphs != null && !paragraphs.isEmpty()) {
            List<String> lines = new ArrayList<>(paragraphs.size());
            for (XWPFParagraph p : paragraphs) {
                String t = p.getText();
                if (t != null && !t.isBlank()) {
                    lines.add(t.replace("\r\n", "\n").replace("\r", "\n").trim());
                }
            }
            raw = String.join("\n", lines);
        } else {
            String t = cell.getText();
            raw = t == null ? "" : t.replace("\r\n", "\n").replace("\r", "\n").trim();
        }
        return escapeMarkdownTableCell(raw);
    }

    private static String escapeMarkdownTableCell(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.trim()
                .replace("|", "\\|")
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .replace("\n", "<br>");
    }

    private int resolveCellGridSpan(XWPFTableCell cell) {
        try {
            if (cell != null
                    && cell.getCTTc() != null
                    && cell.getCTTc().isSetTcPr()
                    && cell.getCTTc().getTcPr().isSetGridSpan()
                    && cell.getCTTc().getTcPr().getGridSpan().getVal() != null) {
                int span = cell.getCTTc().getTcPr().getGridSpan().getVal().intValue();
                return Math.max(1, span);
            }
        } catch (Exception ignored) {
            // 忽略异常回退单列
        }
        return 1;
    }

    private static void appendMarkdownTableRow(StringBuilder sb, List<String> cells) {
        sb.append("|");
        for (String cell : cells) {
            sb.append(" ").append(cell).append(" |");
        }
    }

    private static void appendMarkdownSeparatorRow(StringBuilder sb, int cols) {
        sb.append("|");
        for (int i = 0; i < cols; i++) {
            sb.append(" --- |");
        }
    }

    private String getExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot + 1) : "";
    }
}
