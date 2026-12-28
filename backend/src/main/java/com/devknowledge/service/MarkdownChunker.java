package com.devknowledge.service;

import com.vladsch.flexmark.ast.FencedCodeBlock;
import com.vladsch.flexmark.ast.Heading;
import com.vladsch.flexmark.ast.IndentedCodeBlock;
import com.vladsch.flexmark.ast.ThematicBreak;
import com.vladsch.flexmark.ext.tables.TableBlock;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 基于 flexmark-java AST（启用 TablesExtension）与 JTokkit BPE 计数的 Markdown 分层切分器。
 * <p>
 * 同时提供：
 * 1. {@link #chunkHierarchical(String, String)}：单次 AST 遍历产出免费目录树 {@code tocTree}、
 *    父章节 {@code sections}（1024–1536t，仅顶层 AST 块边界切分）与纯净子块 {@code chunks}
 *    （256–384t，overlap 32–48t 即 10–15%，块首注入 {@code 文档名 > H1 > H2 > H3} 面包屑前缀）；
 *    代码块与表格 {@code <= 512t} 原子保护，超长代码按方法/空行边界拆分并成对闭合重开带语言围栏，
 *    超长表格每片重复表头与分隔行；
 * 2. {@link #chunk(String)} 与 {@link #split(String, Integer, Integer)}：保留历史兼容重载。
 */
@Component
public class MarkdownChunker {

    // 历史字符切分默认参数（兼容 split 重载）
    private static final int DEFAULT_MIN_SIZE = 100;
    private static final int DEFAULT_MAX_SIZE = 1000;

    // Phase 2 AST 分层切分 Token 参数（JTokkit 计数）
    public static final int PARENT_TARGET_MIN_TOKENS = 1024;
    public static final int PARENT_MAX_TOKENS = 1536;
    public static final int CHILD_MIN_TOKENS = 256;
    public static final int CHILD_TARGET_MAX_TOKENS = 384;
    public static final int CHILD_OVERLAP_MIN_TOKENS = 32;
    public static final int CHILD_OVERLAP_MAX_TOKENS = 48;
    public static final int ATOMIC_BLOCK_MAX_TOKENS = 512;

    /** 方法/函数/类/注解等语义边界识别（用于超长代码块安全拆分） */
    private static final Pattern CODE_DECLARATION_LINE = Pattern.compile(
            "^\\s*(?:@[A-Za-z_][\\w.]*(?:\\([^)]*\\))?|"
                    + "(?:public|private|protected|static|final|abstract|synchronized|default|export|async|override|suspend|inline|open|internal)\\b.*|"
                    + "(?:class|interface|enum|record|struct|trait|object|fun|func|function|def|const\\s+[A-Za-z_]\\w*\\s*=)\\b.*)");

    /** 标题层级与面包屑分隔符 */
    private static final String BREADCRUMB_SEPARATOR = " > ";

    private final Parser parser;
    private final TokenCounterService tokenCounterService;

    /**
     * 无参构造（兼容直接 new MarkdownChunker() 的单元测试与离线脚本）。
     */
    public MarkdownChunker() {
        this(new TokenCounterService());
    }

    @Autowired
    public MarkdownChunker(TokenCounterService tokenCounterService) {
        MutableDataSet options = new MutableDataSet();
        options.set(Parser.EXTENSIONS, List.of(TablesExtension.create()));
        this.parser = Parser.builder(options).build();
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
    }

    // ==================== 公开数据结构（供 KbService / P2-T04 直接消费） ====================

    /**
     * AST 目录树节点（可经 {@link #toMap()} 序列化写入 {@code kb_documents.toc_tree} JSONB）
     */
    public record TocNode(
            String nodeId,
            String parentNodeId,
            int level,
            String title,
            String headingPath,
            int tokenCount,
            boolean hasCode,
            List<TocNode> children
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("nodeId", nodeId);
            map.put("parentNodeId", parentNodeId);
            map.put("level", level);
            map.put("title", title);
            map.put("headingPath", headingPath);
            map.put("tokenCount", tokenCount);
            map.put("hasCode", hasCode);
            map.put("children", children == null ? List.of() : children.stream().map(TocNode::toMap).toList());
            return map;
        }
    }

    /**
     * 父章节数据（对应 {@code kb_sections} 表）
     */
    public record ParentSection(
            String nodeId,
            String parentNodeId,
            int headingLevel,
            String title,
            String headingPath,
            int sectionOrder,
            int tokenCount,
            boolean hasCode,
            String content
    ) {
    }

    /**
     * 纯净子块数据（对应 {@code kb_chunks} 表，块首已注入 {@code 文档名 > H1 > H2 > H3} 面包屑）
     */
    public record ChildChunk(
            String sectionNodeId,
            int chunkIndex,
            String headingPath,
            int tokenCount,
            boolean hasCode,
            boolean hasTable,
            String content,
            Map<String, Object> metadata
    ) {
    }

    /**
     * AST 分层切分总结果
     */
    public record HierarchicalChunkResult(
            List<TocNode> tocTree,
            int totalTokens,
            List<ParentSection> sections,
            List<ChildChunk> chunks
    ) {
        public List<Map<String, Object>> tocTreeAsMaps() {
            if (tocTree == null || tocTree.isEmpty()) {
                return List.of();
            }
            return tocTree.stream().map(TocNode::toMap).toList();
        }
    }

    // ==================== Phase 2 AST 分层切分主入口 ====================

    /**
     * 单次 AST 遍历产出目录树、父章节（1024–1536t）与纯净子块（256–384t，含 32–48t overlap 与面包屑前缀）。
     */
    public HierarchicalChunkResult chunkHierarchical(String docTitle, String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return new HierarchicalChunkResult(List.of(), 0, List.of(), List.of());
        }

        String normalized = normalizeLineEndings(markdown);
        String cleanDocTitle = docTitle == null ? "" : docTitle.trim();
        int totalTokens = countTokens(normalized);

        Node document = parser.parse(normalized);

        // 1. 单次遍历顶层 AST 节点，构建标题树与各标题下的原子块列表
        List<MutableHeadingNode> rootNodes = new ArrayList<>();
        List<MutableHeadingNode> allNodesInOrder = new ArrayList<>();
        Deque<MutableHeadingNode> headingStack = new ArrayDeque<>();
        MutableHeadingNode currentNode = null;
        int nodeSeq = 0;

        for (Node child = document.getFirstChild(); child != null; child = child.getNext()) {
            if (child instanceof Heading heading) {
                int level = Math.max(1, Math.min(6, heading.getLevel()));
                String rawLine = heading.getChars().toString().trim();
                String title = heading.getText().toString().trim();
                if (title.isEmpty()) {
                    title = rawLine.replaceFirst("^#{1,6}\\s*", "").trim();
                }
                if (title.isEmpty()) {
                    title = "未命名章节";
                }

                while (!headingStack.isEmpty() && headingStack.peek().level >= level) {
                    headingStack.pop();
                }

                MutableHeadingNode parent = headingStack.peek();
                String nodeId = "sec-" + (++nodeSeq);
                String headingPath = buildHeadingPath(cleanDocTitle, headingStack, title);
                MutableHeadingNode node = new MutableHeadingNode(
                        nodeId,
                        parent != null ? parent.nodeId : null,
                        parent,
                        level,
                        title,
                        rawLine,
                        headingPath
                );

                if (parent != null) {
                    parent.children.add(node);
                } else {
                    rootNodes.add(node);
                }
                allNodesInOrder.add(node);
                headingStack.push(node);
                currentNode = node;
            } else {
                AstBlock block = toAstBlock(child);
                if (block == null) {
                    continue;
                }
                if (currentNode == null) {
                    String fallbackTitle = cleanDocTitle.isEmpty() ? "正文" : cleanDocTitle;
                    String nodeId = "sec-" + (++nodeSeq);
                    MutableHeadingNode preamble = new MutableHeadingNode(
                            nodeId,
                            null,
                            null,
                            1,
                            fallbackTitle,
                            "",
                            fallbackTitle
                    );
                    rootNodes.add(preamble);
                    allNodesInOrder.add(preamble);
                    currentNode = preamble;
                }
                currentNode.directBlocks.add(block);
            }
        }

        if (allNodesInOrder.isEmpty()) {
            String fallbackTitle = cleanDocTitle.isEmpty() ? "正文" : cleanDocTitle;
            MutableHeadingNode single = new MutableHeadingNode(
                    "sec-1", null, null, 1, fallbackTitle, "", fallbackTitle);
            single.directBlocks.add(new AstBlock(BlockKind.PROSE, normalized.trim(), "", "", countTokens(normalized.trim())));
            rootNodes.add(single);
            allNodesInOrder.add(single);
        }

        // 2. 自底向上计算每个标题节点的正文、子树全文、Token 数与代码标记
        for (MutableHeadingNode root : rootNodes) {
            computeSubtreeMetrics(root);
        }

        // 3. 生成父章节 kb_sections（每个 TOC 节点必有对应记录；超 1536t 的长章节仅在顶层块边界拆分为续节）
        List<ParentSection> parentSections = new ArrayList<>();
        Map<String, List<ParentSlice>> directSlicesByNodeId = new LinkedHashMap<>();
        int sectionOrder = 0;

        for (MutableHeadingNode node : allNodesInOrder) {
            if (node.directBlocks.isEmpty()) {
                // 纯容器标题（如 ## 2 下面直接接 ### 2.1）：在 kb_sections 中保留可读预览内容，点击 TOC 绝不 404
                String containerContent = node.subtreeTokens <= PARENT_MAX_TOKENS
                        ? node.subtreeContent
                        : truncateSubtreeAtBlockBoundary(node, PARENT_MAX_TOKENS);
                int containerTokens = countTokens(containerContent);
                parentSections.add(new ParentSection(
                        node.nodeId,
                        node.parentNodeId,
                        node.level,
                        node.title,
                        node.headingPath,
                        sectionOrder++,
                        containerTokens,
                        node.subtreeHasCode,
                        containerContent
                ));
                node.coversFullSubtree = node.subtreeTokens <= PARENT_MAX_TOKENS;
                continue;
            }

            // 节点自身有直接内容块
            List<AstBlock> parentSafeBlocks = prepareBlocksForParent(node.directBlocks);
            int directFullTokens = node.directTokens;

            if (directFullTokens <= PARENT_MAX_TOKENS) {
                String sectionContent;
                boolean sectionHasCode;
                if (!node.children.isEmpty() && node.subtreeTokens <= PARENT_MAX_TOKENS) {
                    sectionContent = node.subtreeContent;
                    sectionHasCode = node.subtreeHasCode;
                    node.coversFullSubtree = true;
                } else {
                    sectionContent = node.directContent;
                    sectionHasCode = node.directHasCode;
                    node.coversFullSubtree = node.children.isEmpty();
                }
                int secTokens = countTokens(sectionContent);
                parentSections.add(new ParentSection(
                        node.nodeId,
                        node.parentNodeId,
                        node.level,
                        node.title,
                        node.headingPath,
                        sectionOrder++,
                        secTokens,
                        sectionHasCode,
                        sectionContent
                ));
                directSlicesByNodeId.put(node.nodeId, List.of(new ParentSlice(node.nodeId, node.directBlocks)));
            } else {
                // 超 1536t：仅在顶层 AST 块边界拆分为 1024–1536t 父章节片段
                List<List<AstBlock>> grouped = groupBlocksForParentSections(node.headingLine, parentSafeBlocks);
                List<ParentSlice> slices = new ArrayList<>(grouped.size());
                for (int p = 0; p < grouped.size(); p++) {
                    List<AstBlock> partBlocks = grouped.get(p);
                    String partNodeId = (p == 0) ? node.nodeId : node.nodeId + "-p" + (p + 1);
                    String partParentId = (p == 0) ? node.parentNodeId : node.nodeId;
                    String partTitle = (p == 0) ? node.title : node.title + " (续 " + (p + 1) + ")";
                    String partContent = renderSectionContent(node.headingLine, partBlocks);
                    boolean partHasCode = partBlocks.stream().anyMatch(AstBlock::isCode);
                    int partTokens = countTokens(partContent);

                    parentSections.add(new ParentSection(
                            partNodeId,
                            partParentId,
                            node.level,
                            partTitle,
                            node.headingPath,
                            sectionOrder++,
                            partTokens,
                            partHasCode,
                            partContent
                    ));
                    slices.add(new ParentSlice(partNodeId, partBlocks));
                }
                node.coversFullSubtree = false;
                directSlicesByNodeId.put(node.nodeId, slices);
            }
        }

        // 4. 构建免费 AST 目录树 tocTree
        List<TocNode> tocTree = rootNodes.stream().map(this::toTocNode).toList();

        // 5. 生成纯净子块 kb_chunks（256–384t，overlap 32–48t，块首注入面包屑，代码块/表格 <=512t 原子保护）
        List<ChildChunk> childChunks = new ArrayList<>();
        int globalChunkIndex = 0;

        for (MutableHeadingNode node : allNodesInOrder) {
            List<ParentSlice> slices = directSlicesByNodeId.get(node.nodeId);
            if (slices == null || slices.isEmpty()) {
                continue;
            }

            // 小叶节向上归属到不超过 1536t 的最高完整父章节，让检索回填父上下文落在最佳语义窗口内
            String promotedParentNodeId = (slices.size() == 1)
                    ? resolveBestParentNodeId(node)
                    : null;

            for (int sIdx = 0; sIdx < slices.size(); sIdx++) {
                ParentSlice slice = slices.get(sIdx);
                String targetSectionNodeId = promotedParentNodeId != null ? promotedParentNodeId : slice.sectionNodeId();
                boolean includeHeadingInFirst = (sIdx == 0 && !node.headingLine.isEmpty());

                List<ChildChunk> emitted = buildChildChunksForSlice(
                        cleanDocTitle,
                        node.headingLine,
                        node.headingPath,
                        targetSectionNodeId,
                        slice.blocks(),
                        includeHeadingInFirst,
                        globalChunkIndex
                );
                childChunks.addAll(emitted);
                globalChunkIndex += emitted.size();
            }
        }

        // 兜底：若文档只有标题行没有任何正文块，至少产出 1 条带面包屑的子块，确保可检索
        if (childChunks.isEmpty() && !allNodesInOrder.isEmpty()) {
            MutableHeadingNode first = allNodesInOrder.get(0);
            String body = first.subtreeContent.isBlank() ? first.title : first.subtreeContent;
            String text = first.headingPath + "\n\n" + body;
            childChunks.add(new ChildChunk(
                    first.nodeId,
                    0,
                    first.headingPath,
                    countTokens(text),
                    false,
                    false,
                    text,
                    buildChunkMetadata(first.nodeId, first.headingPath, cleanDocTitle, false, false, false)
            ));
        }

        return new HierarchicalChunkResult(tocTree, totalTokens, parentSections, childChunks);
    }

    /**
     * 兼容单参重载：基于新 AST 切分器直接返回纯净子块文本列表。
     */
    public List<String> chunk(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        return chunkHierarchical("", markdown).chunks().stream()
                .map(ChildChunk::content)
                .toList();
    }

    // ==================== 历史兼容方法（保持原字符切分行为与现有单测 100% 通过） ====================

    /**
     * 将 Markdown 内容切分为 chunk 列表（历史字符长度切分接口，保留向后兼容）
     */
    public List<String> split(String content, Integer minChunkSize, Integer maxChunkSize) {
        if (content == null || content.isBlank()) {
            return List.of();
        }

        int minSize = (minChunkSize != null && minChunkSize >= 20) ? minChunkSize : DEFAULT_MIN_SIZE;
        int maxSize = (maxChunkSize != null && maxChunkSize >= minSize + 50) ? maxChunkSize : DEFAULT_MAX_SIZE;

        Node document = parser.parse(content);
        List<MarkdownSection> sections = extractSections(document);
        return adjustSectionSizes(sections, minSize, maxSize);
    }

    // ==================== AST 分层切分内部核心实现 ====================

    private AstBlock toAstBlock(Node child) {
        if (child instanceof FencedCodeBlock codeBlock) {
            String info = codeBlock.getInfo().toString().trim();
            String body = normalizeLineEndings(codeBlock.getContentChars().toString());
            String fence = computeSafeFence(body);
            String reconstructed = buildFencedCode(fence, info, body);
            return new AstBlock(BlockKind.CODE, reconstructed, info, fence, countTokens(reconstructed));
        }
        if (child instanceof IndentedCodeBlock codeBlock) {
            String body = normalizeLineEndings(codeBlock.getContentChars().toString());
            String fence = computeSafeFence(body);
            String reconstructed = buildFencedCode(fence, "", body);
            return new AstBlock(BlockKind.CODE, reconstructed, "", fence, countTokens(reconstructed));
        }
        if (child instanceof TableBlock) {
            String raw = normalizeLineEndings(child.getChars().toString()).trim();
            if (raw.isEmpty()) {
                return null;
            }
            return new AstBlock(BlockKind.TABLE, raw, "", "", countTokens(raw));
        }
        if (child instanceof ThematicBreak) {
            return new AstBlock(BlockKind.PROSE, "---", "", "", countTokens("---"));
        }

        String raw = normalizeLineEndings(child.getChars().toString()).trim();
        if (raw.isEmpty()) {
            return null;
        }
        // 若列表或引用块内部嵌套了围栏代码块，标记为 CODE 避免在围栏中间被拆断
        if (containsNestedCodeFence(child, raw)) {
            return new AstBlock(BlockKind.NESTED_CODE_PROSE, raw, "", "", countTokens(raw));
        }
        return new AstBlock(BlockKind.PROSE, raw, "", "", countTokens(raw));
    }

    private boolean containsNestedCodeFence(Node node, String raw) {
        if (raw.contains("```") || raw.contains("~~~")) {
            return true;
        }
        for (Node c = node.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof FencedCodeBlock || containsNestedCodeFence(c, "")) {
                return true;
            }
        }
        return false;
    }

    private void computeSubtreeMetrics(MutableHeadingNode node) {
        node.directContent = renderSectionContent(node.headingLine, node.directBlocks);
        node.directTokens = countTokens(node.directContent);
        node.directHasCode = node.directBlocks.stream().anyMatch(AstBlock::isCode);

        StringBuilder sub = new StringBuilder();
        if (!node.directContent.isEmpty()) {
            sub.append(node.directContent);
        }
        boolean hasCode = node.directHasCode;

        for (MutableHeadingNode child : node.children) {
            computeSubtreeMetrics(child);
            if (!child.subtreeContent.isEmpty()) {
                if (sub.length() > 0) {
                    sub.append("\n\n");
                }
                sub.append(child.subtreeContent);
            }
            if (child.subtreeHasCode) {
                hasCode = true;
            }
        }

        node.subtreeContent = sub.toString().trim();
        node.subtreeTokens = countTokens(node.subtreeContent);
        node.subtreeHasCode = hasCode;
    }

    private String truncateSubtreeAtBlockBoundary(MutableHeadingNode node, int maxTokens) {
        StringBuilder sb = new StringBuilder();
        if (!node.headingLine.isEmpty()) {
            sb.append(node.headingLine);
        }
        int used = countTokens(sb.toString());
        List<String> snippets = new ArrayList<>();
        collectBlockSnippets(node, snippets);
        for (String snippet : snippets) {
            int t = countTokens(snippet);
            if (used > 0 && used + t + 2 > maxTokens) {
                break;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(snippet);
            used += t + 2;
            if (used >= PARENT_TARGET_MIN_TOKENS) {
                break;
            }
        }
        return sb.toString().trim();
    }

    private void collectBlockSnippets(MutableHeadingNode node, List<String> out) {
        for (AstBlock b : node.directBlocks) {
            out.add(b.rawText());
        }
        for (MutableHeadingNode child : node.children) {
            if (!child.headingLine.isEmpty()) {
                out.add(child.headingLine);
            }
            collectBlockSnippets(child, out);
        }
    }

    private List<AstBlock> prepareBlocksForParent(List<AstBlock> blocks) {
        List<AstBlock> out = new ArrayList<>(blocks.size());
        for (AstBlock b : blocks) {
            if (b.tokens() <= PARENT_MAX_TOKENS) {
                out.add(b);
            } else if (b.kind() == BlockKind.CODE) {
                out.addAll(splitOversizedCodeBlock(b, PARENT_MAX_TOKENS, PARENT_TARGET_MIN_TOKENS));
            } else if (b.kind() == BlockKind.TABLE) {
                out.addAll(splitOversizedTableBlock(b, PARENT_MAX_TOKENS, PARENT_TARGET_MIN_TOKENS));
            } else {
                out.addAll(splitOversizedProseBlock(b.rawText(), PARENT_TARGET_MIN_TOKENS));
            }
        }
        return out;
    }

    private List<List<AstBlock>> groupBlocksForParentSections(String headingLine, List<AstBlock> blocks) {
        int headingTokens = headingLine.isEmpty() ? 0 : countTokens(headingLine) + 2;
        List<List<AstBlock>> groups = new ArrayList<>();
        List<AstBlock> current = new ArrayList<>();
        int currentTokens = headingTokens;

        for (AstBlock block : blocks) {
            int bTokens = block.tokens();
            if (!current.isEmpty() && currentTokens + bTokens + 2 > PARENT_MAX_TOKENS) {
                groups.add(current);
                current = new ArrayList<>();
                currentTokens = headingTokens;
            }
            current.add(block);
            currentTokens += bTokens + 2;

            // 若当前父章节已达到目标窗口 [1024, 1536]，在下一个顶层块边界平滑切分
            if (currentTokens >= PARENT_TARGET_MIN_TOKENS && currentTokens <= PARENT_MAX_TOKENS) {
                // 等待下一块看是否能容纳；循环开头会在超过 PARENT_MAX_TOKENS 时自动切分
            }
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }
        return groups;
    }

    /**
     * 查找包含当前节点且总 Token 数 <= 1536 的最高完整父章节，用于子块命中后回查父上下文。
     */
    private String resolveBestParentNodeId(MutableHeadingNode node) {
        MutableHeadingNode best = node;
        MutableHeadingNode cursor = node.parent;
        while (cursor != null) {
            if (cursor.coversFullSubtree && cursor.subtreeTokens <= PARENT_MAX_TOKENS) {
                best = cursor;
                cursor = cursor.parent;
            } else {
                break;
            }
        }
        return best.nodeId;
    }

    private TocNode toTocNode(MutableHeadingNode node) {
        List<TocNode> children = node.children.stream().map(this::toTocNode).toList();
        return new TocNode(
                node.nodeId,
                node.parentNodeId,
                node.level,
                node.title,
                node.headingPath,
                node.subtreeTokens,
                node.subtreeHasCode,
                children
        );
    }

    // ==================== 子块组装（256–384t + overlap 32–48t + 原子保护） ====================

    private List<ChildChunk> buildChildChunksForSlice(
            String docTitle,
            String headingLine,
            String headingPath,
            String sectionNodeId,
            List<AstBlock> rawBlocks,
            boolean includeHeadingInFirst,
            int startChunkIndex) {

        String breadcrumbPrefix = headingPath + "\n\n";
        int prefixTokens = countTokens(breadcrumbPrefix);
        int targetBodyMax = Math.max(128, CHILD_TARGET_MAX_TOKENS - prefixTokens);

        // 先将超出子块/原子保护上限的单块按语义安全拆分
        List<AstBlock> atomicUnits = new ArrayList<>();
        if (includeHeadingInFirst && !headingLine.isEmpty()) {
            atomicUnits.add(new AstBlock(BlockKind.HEADING, headingLine, "", "", countTokens(headingLine)));
        }
        for (AstBlock block : rawBlocks) {
            switch (block.kind()) {
                case CODE -> {
                    if (block.tokens() <= ATOMIC_BLOCK_MAX_TOKENS) {
                        atomicUnits.add(block);
                    } else {
                        atomicUnits.addAll(splitOversizedCodeBlock(block, ATOMIC_BLOCK_MAX_TOKENS, CHILD_TARGET_MAX_TOKENS));
                    }
                }
                case TABLE -> {
                    if (block.tokens() <= ATOMIC_BLOCK_MAX_TOKENS) {
                        atomicUnits.add(block);
                    } else {
                        atomicUnits.addAll(splitOversizedTableBlock(block, ATOMIC_BLOCK_MAX_TOKENS, CHILD_TARGET_MAX_TOKENS));
                    }
                }
                case NESTED_CODE_PROSE -> {
                    if (block.tokens() <= ATOMIC_BLOCK_MAX_TOKENS) {
                        atomicUnits.add(block);
                    } else {
                        atomicUnits.addAll(splitNestedCodeProse(block.rawText(), ATOMIC_BLOCK_MAX_TOKENS));
                    }
                }
                default -> {
                    if (block.tokens() <= targetBodyMax) {
                        atomicUnits.add(block);
                    } else {
                        atomicUnits.addAll(splitOversizedProseBlock(block.rawText(), targetBodyMax));
                    }
                }
            }
        }

        // 将原子单元贪心打包为 256–384t 子块，保留代码块/表格 <=512t 原子完整
        List<ChunkDraft> drafts = new ArrayList<>();
        List<AstBlock> buf = new ArrayList<>();
        int bufTokens = 0;

        for (AstBlock unit : atomicUnits) {
            int uTokens = unit.tokens();
            boolean isAtomicSpecial = (unit.kind() == BlockKind.CODE
                    || unit.kind() == BlockKind.TABLE
                    || unit.kind() == BlockKind.NESTED_CODE_PROSE);

            if (buf.isEmpty()) {
                buf.add(unit);
                bufTokens = uTokens;
                continue;
            }

            boolean onlyShortLeadIn = isShortLeadIn(buf, bufTokens);
            int effectiveLimit = (isAtomicSpecial && onlyShortLeadIn)
                    ? ATOMIC_BLOCK_MAX_TOKENS
                    : targetBodyMax;

            if (bufTokens + uTokens + 2 <= effectiveLimit) {
                buf.add(unit);
                bufTokens += uTokens + 2;
            } else {
                drafts.add(new ChunkDraft(new ArrayList<>(buf), bufTokens));
                buf.clear();
                buf.add(unit);
                bufTokens = uTokens;
            }
        }
        if (!buf.isEmpty()) {
            drafts.add(new ChunkDraft(new ArrayList<>(buf), bufTokens));
        }

        // 若尾部仅剩极短纯正文碎片（< 64t），尝试合并到前一个非超大子块，避免无信息残片
        if (drafts.size() >= 2) {
            ChunkDraft last = drafts.get(drafts.size() - 1);
            ChunkDraft prev = drafts.get(drafts.size() - 2);
            boolean lastPlainShort = last.tokens() < 64 && last.blocks().stream().allMatch(b -> b.kind() == BlockKind.PROSE);
            if (lastPlainShort && prev.tokens() + last.tokens() + 2 <= ATOMIC_BLOCK_MAX_TOKENS) {
                List<AstBlock> merged = new ArrayList<>(prev.blocks());
                merged.addAll(last.blocks());
                drafts.set(drafts.size() - 2, new ChunkDraft(merged, prev.tokens() + last.tokens() + 2));
                drafts.remove(drafts.size() - 1);
            }
        }

        // 为连续子块注入 32–48t 纯文本 overlap（绝不切割代码围栏或 Markdown 表格）并附加块首面包屑
        List<ChildChunk> result = new ArrayList<>(drafts.size());
        String prevSafeProseTail = "";

        for (int i = 0; i < drafts.size(); i++) {
            ChunkDraft draft = drafts.get(i);
            String body = joinBlocks(draft.blocks());
            boolean hasCode = draft.blocks().stream().anyMatch(AstBlock::isCode);
            boolean hasTable = draft.blocks().stream().anyMatch(b -> b.kind() == BlockKind.TABLE);

            boolean appliedOverlap = false;
            String overlapPrefix = "";
            if (i > 0 && !prevSafeProseTail.isEmpty()) {
                int overlapTokens = countTokens(prevSafeProseTail);
                // 避免将已接近 512t 原子块撑破
                if (overlapTokens > 0 && draft.tokens() + overlapTokens + prefixTokens + 2 <= ATOMIC_BLOCK_MAX_TOKENS) {
                    overlapPrefix = prevSafeProseTail + "\n\n";
                    appliedOverlap = true;
                }
            }

            String fullContent = breadcrumbPrefix + overlapPrefix + body;
            int chunkTokens = countTokens(fullContent);
            Map<String, Object> metadata = buildChunkMetadata(
                    sectionNodeId, headingPath, docTitle, hasCode, hasTable, appliedOverlap);

            result.add(new ChildChunk(
                    sectionNodeId,
                    startChunkIndex + i,
                    headingPath,
                    chunkTokens,
                    hasCode,
                    hasTable,
                    fullContent,
                    metadata
            ));

            prevSafeProseTail = extractSafeProseOverlap(draft.blocks());
        }

        return result;
    }

    private boolean isShortLeadIn(List<AstBlock> blocks, int totalTokens) {
        if (totalTokens > 80) {
            return false;
        }
        return blocks.stream().allMatch(b -> b.kind() == BlockKind.HEADING || b.kind() == BlockKind.PROSE);
    }

    /**
     * 仅从上一个子块末尾的纯正文块提取 32–48t 安全 overlap，严禁触碰代码围栏与表格行。
     */
    private String extractSafeProseOverlap(List<AstBlock> blocks) {
        if (blocks.isEmpty()) {
            return "";
        }
        AstBlock last = blocks.get(blocks.size() - 1);
        if (last.kind() != BlockKind.PROSE) {
            return "";
        }
        String text = last.rawText().trim();
        if (text.isEmpty() || text.contains("```") || text.contains("~~~") || looksLikeTableText(text)) {
            return "";
        }
        int total = countTokens(text);
        if (total <= CHILD_OVERLAP_MAX_TOKENS) {
            return total >= CHILD_OVERLAP_MIN_TOKENS / 2 ? text : "";
        }

        // 先按行/句从尾部累加，优先落在 [32, 48] token 区间
        List<String> sentences = splitIntoSentences(text);
        if (sentences.size() > 1) {
            StringBuilder candidate = new StringBuilder();
            for (int i = sentences.size() - 1; i >= 0; i--) {
                String s = sentences.get(i).trim();
                if (s.isEmpty()) {
                    continue;
                }
                String next = candidate.isEmpty() ? s : s + " " + candidate;
                int nextTokens = countTokens(next);
                if (nextTokens <= CHILD_OVERLAP_MAX_TOKENS) {
                    candidate.setLength(0);
                    candidate.append(next);
                    if (nextTokens >= CHILD_OVERLAP_MIN_TOKENS) {
                        return candidate.toString().trim();
                    }
                } else {
                    break;
                }
            }
            if (!candidate.isEmpty() && countTokens(candidate.toString()) >= CHILD_OVERLAP_MIN_TOKENS / 2) {
                return candidate.toString().trim();
            }
        }

        // 单句超长时采用 JTokkit 精确尾部截断 40t（落在 32–48t 中位）
        String tail = tokenCounterService.truncateTailTokens(text, 40, null).trim();
        return (tail.contains("```") || tail.contains("~~~")) ? "" : tail;
    }

    // ==================== 超长代码块（>512t）语义拆分（100% 围栏闭合 + 保留语言） ====================

    private List<AstBlock> splitOversizedCodeBlock(AstBlock codeBlock, int maxTokens, int targetTokens) {
        String info = codeBlock.langInfo() == null ? "" : codeBlock.langInfo();
        String fence = (codeBlock.fence() == null || codeBlock.fence().isEmpty()) ? "```" : codeBlock.fence();
        String body = stripOuterFence(codeBlock.rawText(), fence);
        String[] rawLines = body.split("\n", -1);
        List<String> lines = new ArrayList<>(rawLines.length);
        for (int i = 0; i < rawLines.length; i++) {
            // 去掉 body 末尾由结尾换行产生的单个空尾元素
            if (i == rawLines.length - 1 && rawLines[i].isEmpty()) {
                continue;
            }
            lines.add(rawLines[i]);
        }
        if (lines.isEmpty()) {
            return List.of(codeBlock);
        }

        int fenceOverhead = countTokens(fence + info + "\n\n" + fence) + 2;
        int hardBodyMax = Math.max(64, maxTokens - fenceOverhead);
        int softBodyTarget = Math.max(64, Math.min(hardBodyMax, targetTokens - fenceOverhead));

        // 预计算每行 Token 数与每行结束后的花括号深度，用于定位方法/顶级空行边界
        int n = lines.size();
        int[] lineTokens = new int[n];
        int[] braceDepthAfter = new int[n];
        int depth = 0;
        for (int i = 0; i < n; i++) {
            String line = lines.get(i);
            lineTokens[i] = countTokens(line + "\n");
            depth = updateBraceDepth(depth, line);
            braceDepthAfter[i] = depth;
        }

        List<AstBlock> pieces = new ArrayList<>();
        int start = 0;
        while (start < n) {
            // 跳过片段前导空行
            while (start < n && lines.get(start).isBlank()) {
                start++;
            }
            if (start >= n) {
                break;
            }

            int acc = 0;
            int end = start;
            while (end < n && acc + lineTokens[end] <= hardBodyMax) {
                acc += lineTokens[end];
                end++;
            }

            if (end >= n) {
                pieces.add(buildCodePiece(fence, info, lines, start, n));
                break;
            }

            if (end == start) {
                // 单行代码本身超过 hardBodyMax，按单行独立输出并成对闭合围栏
                pieces.add(buildCodePiece(fence, info, lines, start, start + 1));
                start++;
                continue;
            }

            // 在 [start+1, end] 范围内寻找最佳语义切分点（方法声明前 / 低缩进空行 / 任意空行 / 右花括号）
            int splitIdx = findBestCodeSplitIndex(lines, lineTokens, braceDepthAfter, start, end, softBodyTarget);
            pieces.add(buildCodePiece(fence, info, lines, start, splitIdx));
            start = splitIdx;
        }

        return pieces;
    }

    private int findBestCodeSplitIndex(
            List<String> lines,
            int[] lineTokens,
            int[] braceDepthAfter,
            int start,
            int maxEnd,
            int softTarget) {

        int minTokensForSplit = Math.max(64, softTarget / 3);
        int bestIdx = maxEnd;
        int bestScore = Integer.MIN_VALUE;

        int acc = 0;
        for (int i = start; i < maxEnd; i++) {
            acc += lineTokens[i];
            int nextIdx = i + 1;
            if (nextIdx >= maxEnd || acc < minTokensForSplit) {
                continue;
            }

            String curr = lines.get(i);
            String next = lines.get(nextIdx);
            int score = 0;

            if (curr.isBlank()) {
                // 空行边界：若下一行是类/方法/函数声明且花括号深度较低，为最优先切分点
                score += 100;
                if (CODE_DECLARATION_LINE.matcher(next).matches()) {
                    score += 80;
                }
                score += Math.max(0, 30 - braceDepthAfter[i] * 10);
            } else if (CODE_DECLARATION_LINE.matcher(next).matches() && curr.trim().endsWith("}")) {
                // 方法闭合后直接接下一个方法声明
                score += 150;
            } else if (curr.trim().equals("}") || curr.trim().endsWith("};")) {
                // 代码块闭合行
                score += 60 + Math.max(0, 20 - braceDepthAfter[i] * 8);
            } else {
                continue;
            }

            // 偏好接近 softTarget（避免切出过小片段）
            int distPenalty = Math.abs(acc - softTarget) / 8;
            score -= distPenalty;

            if (score > bestScore) {
                bestScore = score;
                bestIdx = nextIdx;
            }
        }

        return bestIdx;
    }

    private AstBlock buildCodePiece(String fence, String info, List<String> lines, int from, int to) {
        int trimEnd = to;
        while (trimEnd > from && lines.get(trimEnd - 1).isBlank()) {
            trimEnd--;
        }
        StringBuilder body = new StringBuilder();
        for (int i = from; i < trimEnd; i++) {
            body.append(lines.get(i)).append("\n");
        }
        String text = buildFencedCode(fence, info, body.toString());
        return new AstBlock(BlockKind.CODE, text, info, fence, countTokens(text));
    }

    private int updateBraceDepth(int currentDepth, String line) {
        int d = currentDepth;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                i++;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble) {
                if (c == '{') {
                    d++;
                } else if (c == '}') {
                    d = Math.max(0, d - 1);
                }
            }
        }
        return d;
    }

    // ==================== 超长表格（>512t）按行拆分（每片重复表头与分隔行） ====================

    private List<AstBlock> splitOversizedTableBlock(AstBlock tableBlock, int maxTokens, int targetTokens) {
        String[] lines = tableBlock.rawText().split("\n");
        if (lines.length < 3) {
            return List.of(tableBlock);
        }

        String headerLine = lines[0];
        String separatorLine = lines[1];
        if (!separatorLine.contains("---")) {
            return List.of(tableBlock);
        }

        String tableHeader = headerLine + "\n" + separatorLine;
        int headerTokens = countTokens(tableHeader + "\n");
        int rowBudget = Math.max(64, Math.min(maxTokens, targetTokens) - headerTokens);
        int hardRowBudget = Math.max(rowBudget, maxTokens - headerTokens);

        List<AstBlock> pieces = new ArrayList<>();
        List<String> currentRows = new ArrayList<>();
        int currentRowTokens = 0;

        for (int i = 2; i < lines.length; i++) {
            String row = lines[i];
            if (row.isBlank()) {
                continue;
            }
            int rowTokens = countTokens(row + "\n");
            if (!currentRows.isEmpty() && currentRowTokens + rowTokens > hardRowBudget) {
                pieces.add(buildTablePiece(tableHeader, currentRows));
                currentRows.clear();
                currentRowTokens = 0;
            }
            currentRows.add(row);
            currentRowTokens += rowTokens;

            if (currentRowTokens >= rowBudget && i + 1 < lines.length) {
                pieces.add(buildTablePiece(tableHeader, currentRows));
                currentRows.clear();
                currentRowTokens = 0;
            }
        }

        if (!currentRows.isEmpty()) {
            pieces.add(buildTablePiece(tableHeader, currentRows));
        }
        return pieces.isEmpty() ? List.of(tableBlock) : pieces;
    }

    private AstBlock buildTablePiece(String tableHeader, List<String> rows) {
        String text = tableHeader + "\n" + String.join("\n", rows);
        return new AstBlock(BlockKind.TABLE, text, "", "", countTokens(text));
    }

    // ==================== 超长正文与嵌套代码块拆分 ====================

    private List<AstBlock> splitOversizedProseBlock(String text, int maxTokens) {
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        if (countTokens(trimmed) <= maxTokens) {
            return List.of(new AstBlock(BlockKind.PROSE, trimmed, "", "", countTokens(trimmed)));
        }

        // 先按行/子段拆分，再对单行超长文本按句拆分，最后兜底按 BPE Token 精确切分
        List<String> segments = splitIntoSentences(trimmed);
        List<AstBlock> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int bufTokens = 0;

        for (String seg : segments) {
            String cleanSeg = seg.trim();
            if (cleanSeg.isEmpty()) {
                continue;
            }
            int segTokens = countTokens(cleanSeg);
            if (segTokens > maxTokens) {
                if (buf.length() > 0) {
                    String s = buf.toString().trim();
                    out.add(new AstBlock(BlockKind.PROSE, s, "", "", countTokens(s)));
                    buf.setLength(0);
                    bufTokens = 0;
                }
                for (String hardPiece : splitHardByTokens(cleanSeg, maxTokens)) {
                    out.add(new AstBlock(BlockKind.PROSE, hardPiece, "", "", countTokens(hardPiece)));
                }
                continue;
            }

            if (buf.length() > 0 && bufTokens + segTokens + 1 > maxTokens) {
                String s = buf.toString().trim();
                out.add(new AstBlock(BlockKind.PROSE, s, "", "", countTokens(s)));
                buf.setLength(0);
                bufTokens = 0;
            }
            if (buf.length() > 0) {
                buf.append("\n");
            }
            buf.append(cleanSeg);
            bufTokens += segTokens + 1;
        }

        if (buf.length() > 0) {
            String s = buf.toString().trim();
            out.add(new AstBlock(BlockKind.PROSE, s, "", "", countTokens(s)));
        }
        return out;
    }

    private List<AstBlock> splitNestedCodeProse(String raw, int maxTokens) {
        // 按行遍历，追踪围栏开关状态，只在围栏外部边界切分，确保零拆断代码围栏
        String[] lines = raw.split("\n", -1);
        List<AstBlock> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        boolean insideFence = false;

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isFenceLine = trimmed.startsWith("```") || trimmed.startsWith("~~~");

            if (!insideFence && buf.length() > 0 && countTokens(buf + "\n" + line) > maxTokens) {
                String flushed = buf.toString().trim();
                if (!flushed.isEmpty()) {
                    out.add(new AstBlock(BlockKind.NESTED_CODE_PROSE, flushed, "", "", countTokens(flushed)));
                }
                buf.setLength(0);
            }

            if (buf.length() > 0) {
                buf.append("\n");
            }
            buf.append(line);

            if (isFenceLine) {
                insideFence = !insideFence;
            }
        }
        if (buf.length() > 0) {
            String flushed = buf.toString().trim();
            if (!flushed.isEmpty()) {
                out.add(new AstBlock(BlockKind.NESTED_CODE_PROSE, flushed, "", "", countTokens(flushed)));
            }
        }
        return out.isEmpty()
                ? List.of(new AstBlock(BlockKind.NESTED_CODE_PROSE, raw, "", "", countTokens(raw)))
                : out;
    }

    private List<String> splitIntoSentences(String text) {
        List<String> result = new ArrayList<>();
        String[] lines = text.split("\n");
        for (String line : lines) {
            String trimmedLine = line.trim();
            if (trimmedLine.isEmpty()) {
                continue;
            }
            int start = 0;
            for (int i = 0; i < trimmedLine.length(); i++) {
                char c = trimmedLine.charAt(i);
                boolean isBoundary = (c == '。' || c == '！' || c == '？' || c == '；')
                        || ((c == '.' || c == '!' || c == '?')
                        && (i + 1 == trimmedLine.length() || Character.isWhitespace(trimmedLine.charAt(i + 1))));
                if (isBoundary) {
                    String piece = trimmedLine.substring(start, i + 1).trim();
                    if (!piece.isEmpty()) {
                        result.add(piece);
                    }
                    start = i + 1;
                }
            }
            if (start < trimmedLine.length()) {
                String rem = trimmedLine.substring(start).trim();
                if (!rem.isEmpty()) {
                    result.add(rem);
                }
            }
        }
        return result;
    }

    private List<String> splitHardByTokens(String text, int maxTokens) {
        List<String> pieces = new ArrayList<>();
        String remaining = text.trim();
        while (!remaining.isEmpty()) {
            if (countTokens(remaining) <= maxTokens) {
                pieces.add(remaining);
                break;
            }
            String head = tokenCounterService.truncateHeadTokens(remaining, maxTokens, null);
            if (head.isEmpty() || head.length() >= remaining.length()) {
                int cut = Math.min(remaining.length(), Math.max(1, maxTokens * 2));
                pieces.add(remaining.substring(0, cut).trim());
                remaining = remaining.substring(cut).trim();
            } else {
                pieces.add(head.trim());
                remaining = remaining.substring(head.length()).trim();
            }
        }
        return pieces;
    }

    // ==================== 辅助工具方法 ====================

    private int countTokens(String text) {
        return tokenCounterService.countTokens(text, null);
    }

    private static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n").replace("\r", "\n");
    }

    private static String computeSafeFence(String body) {
        return body.contains("```") ? "````" : "```";
    }

    private static String buildFencedCode(String fence, String info, String body) {
        StringBuilder sb = new StringBuilder();
        sb.append(fence);
        if (info != null && !info.isEmpty()) {
            sb.append(info);
        }
        sb.append("\n");
        sb.append(body);
        if (!body.isEmpty() && !body.endsWith("\n")) {
            sb.append("\n");
        }
        sb.append(fence);
        return sb.toString();
    }

    private static String stripOuterFence(String rawCode, String fence) {
        int firstNewline = rawCode.indexOf('\n');
        if (firstNewline < 0) {
            return rawCode;
        }
        int lastFence = rawCode.lastIndexOf(fence);
        if (lastFence <= firstNewline) {
            return rawCode.substring(firstNewline + 1);
        }
        return rawCode.substring(firstNewline + 1, lastFence);
    }

    private static String buildHeadingPath(String docTitle, Deque<MutableHeadingNode> stack, String currentTitle) {
        List<String> parts = new ArrayList<>();
        if (docTitle != null && !docTitle.isEmpty()) {
            parts.add(docTitle);
        }
        // Deque 迭代器从栈顶到栈底，故反向遍历祖先链（H1 -> H2 -> ...）
        Iterator<MutableHeadingNode> descending = stack.descendingIterator();
        while (descending.hasNext()) {
            parts.add(descending.next().title);
        }
        parts.add(currentTitle);
        return String.join(BREADCRUMB_SEPARATOR, parts);
    }

    private static String renderSectionContent(String headingLine, List<AstBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        if (headingLine != null && !headingLine.isEmpty()) {
            sb.append(headingLine);
        }
        for (AstBlock b : blocks) {
            if (b.rawText().isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(b.rawText());
        }
        return sb.toString().trim();
    }

    private static String joinBlocks(List<AstBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (AstBlock b : blocks) {
            if (b.rawText().isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(b.rawText());
        }
        return sb.toString();
    }

    private static boolean looksLikeTableText(String text) {
        String[] lines = text.split("\n");
        int pipeLines = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("|") && t.endsWith("|")) {
                pipeLines++;
            }
        }
        return pipeLines >= 2;
    }

    private static Map<String, Object> buildChunkMetadata(
            String sectionNodeId,
            String headingPath,
            String docTitle,
            boolean hasCode,
            boolean hasTable,
            boolean hasOverlap) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("nodeId", sectionNodeId);
        metadata.put("headingPath", headingPath);
        metadata.put("docTitle", docTitle);
        metadata.put("hasCode", hasCode);
        metadata.put("hasTable", hasTable);
        metadata.put("hasOverlap", hasOverlap);
        String chunkType;
        if (hasCode && hasTable) {
            chunkType = "mixed";
        } else if (hasCode) {
            chunkType = "code";
        } else if (hasTable) {
            chunkType = "table";
        } else {
            chunkType = "text";
        }
        metadata.put("chunkType", chunkType);
        return metadata;
    }

    // ==================== 历史 split(...) 实现保留 ====================

    private List<MarkdownSection> extractSections(Node document) {
        List<MarkdownSection> sections = new ArrayList<>();
        StringBuilder currentContent = new StringBuilder();
        String currentHeading = null;

        for (Node child = document.getFirstChild(); child != null; child = child.getNext()) {
            if (child instanceof Heading) {
                if (currentContent.length() > 0) {
                    sections.add(new MarkdownSection(currentHeading, currentContent.toString().trim()));
                    currentContent.setLength(0);
                }
                currentHeading = child.getChars().toString();
                currentContent.append(currentHeading).append("\n");
            } else if (child instanceof FencedCodeBlock codeBlock) {
                currentContent.append("```");
                String info = codeBlock.getInfo().toString();
                if (!info.isEmpty()) {
                    currentContent.append(info);
                }
                currentContent.append("\n");
                currentContent.append(codeBlock.getContentChars().toString());
                currentContent.append("```\n");
            } else if (child instanceof IndentedCodeBlock codeBlock) {
                currentContent.append(codeBlock.getChars().toString()).append("\n");
            } else if (child instanceof ThematicBreak) {
                currentContent.append("---\n");
            } else {
                currentContent.append(child.getChars().toString()).append("\n");
            }
        }

        if (currentContent.length() > 0) {
            sections.add(new MarkdownSection(currentHeading, currentContent.toString().trim()));
        }

        return sections;
    }

    private List<String> adjustSectionSizes(List<MarkdownSection> sections, int minSize, int maxSize) {
        List<String> result = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();

        for (MarkdownSection section : sections) {
            if (section.content.length() > maxSize) {
                if (buffer.length() > 0) {
                    result.add(buffer.toString().trim());
                    buffer.setLength(0);
                }
                result.addAll(splitLargeSection(section, maxSize));
                continue;
            }

            if (buffer.length() == 0) {
                buffer.append(section.content);
            } else if (buffer.length() + 2 + section.content.length() <= maxSize) {
                buffer.append("\n\n").append(section.content);
            } else {
                result.add(buffer.toString().trim());
                buffer.setLength(0);
                buffer.append(section.content);
            }
        }

        if (buffer.length() > 0) {
            String lastChunk = buffer.toString().trim();
            if (!lastChunk.isEmpty()) {
                if (lastChunk.length() < minSize && !result.isEmpty()) {
                    String prev = result.get(result.size() - 1);
                    if (prev.length() + 2 + lastChunk.length() <= maxSize) {
                        result.set(result.size() - 1, prev + "\n\n" + lastChunk);
                    } else {
                        result.add(lastChunk);
                    }
                } else {
                    result.add(lastChunk);
                }
            }
        }

        return result;
    }

    private List<String> splitLargeSection(MarkdownSection section, int maxSize) {
        List<String> result = new ArrayList<>();
        String[] lines = section.content.split("\n", -1);
        StringBuilder buffer = new StringBuilder();

        for (String line : lines) {
            if (line.length() > maxSize) {
                if (buffer.length() > 0) {
                    result.add(buffer.toString().trim());
                    buffer.setLength(0);
                }
                result.addAll(splitLongLine(line, maxSize));
                continue;
            }

            if (buffer.length() + line.length() + 1 > maxSize && buffer.length() > 0) {
                result.add(buffer.toString().trim());
                buffer.setLength(0);
            }
            if (buffer.length() > 0) {
                buffer.append("\n");
            }
            buffer.append(line);
        }

        if (buffer.length() > 0) {
            result.add(buffer.toString().trim());
        }

        return result;
    }

    private List<String> splitLongLine(String line, int maxSize) {
        List<String> result = new ArrayList<>();
        int start = 0;
        while (start < line.length()) {
            int end = Math.min(start + maxSize, line.length());
            if (end < line.length()) {
                int breakAt = findBreakPoint(line, start, end);
                if (breakAt > start) {
                    end = breakAt;
                }
            }
            result.add(line.substring(start, end));
            start = end;
        }
        return result;
    }

    private int findBreakPoint(String text, int start, int end) {
        for (int i = end - 1; i > start + (end - start) / 3; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '.' || c == '！' || c == '？' || c == '\n') {
                return i + 1;
            }
        }
        for (int i = end - 1; i > start + (end - start) / 3; i--) {
            char c = text.charAt(i);
            if (c == '，' || c == ',' || c == '；' || c == ';' || c == ' ') {
                return i + 1;
            }
        }
        return end;
    }

    // ==================== 内部辅助模型 ====================

    private enum BlockKind {
        HEADING,
        PROSE,
        CODE,
        NESTED_CODE_PROSE,
        TABLE
    }

    private record AstBlock(BlockKind kind, String rawText, String langInfo, String fence, int tokens) {
        boolean isCode() {
            return kind == BlockKind.CODE || kind == BlockKind.NESTED_CODE_PROSE;
        }
    }

    private record ParentSlice(String sectionNodeId, List<AstBlock> blocks) {
    }

    private record ChunkDraft(List<AstBlock> blocks, int tokens) {
    }

    private static final class MutableHeadingNode {
        final String nodeId;
        final String parentNodeId;
        final MutableHeadingNode parent;
        final int level;
        final String title;
        final String headingLine;
        final String headingPath;
        final List<AstBlock> directBlocks = new ArrayList<>();
        final List<MutableHeadingNode> children = new ArrayList<>();

        String directContent = "";
        int directTokens = 0;
        boolean directHasCode = false;
        String subtreeContent = "";
        int subtreeTokens = 0;
        boolean subtreeHasCode = false;
        boolean coversFullSubtree = false;

        MutableHeadingNode(
                String nodeId,
                String parentNodeId,
                MutableHeadingNode parent,
                int level,
                String title,
                String headingLine,
                String headingPath) {
            this.nodeId = nodeId;
            this.parentNodeId = parentNodeId;
            this.parent = parent;
            this.level = level;
            this.title = title;
            this.headingLine = headingLine;
            this.headingPath = headingPath;
        }
    }

    private record MarkdownSection(String heading, String content) {
    }
}
