package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.KbCreateRequest;
import com.devknowledge.mapper.KbChunkMapper;
import com.devknowledge.mapper.KbDocumentMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.model.KbChunk;
import com.devknowledge.model.KbDocument;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.model.UserEmbeddingConfig;
import com.devknowledge.model.UserRerankerConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.search.UnifiedTextPreprocessor;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Service
@RequiredArgsConstructor
public class KbService {

    private static final Logger log = LoggerFactory.getLogger(KbService.class);
    private static final int MAX_DOCUMENTS_PER_KB = 200;
    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024; // 10MB
    // 默认切分参数
    private static final int DEFAULT_MIN_CHUNK_SIZE = 100;
    private static final int DEFAULT_MAX_CHUNK_SIZE = 1000;
    private static final int WORKER_CORE_THREADS = 2;
    private static final int WORKER_MAX_THREADS = 4;
    private static final int WORKER_QUEUE_CAPACITY = 100;
    private static final int DB_INSERT_BATCH_SIZE = 50;

    private final KnowledgeBaseMapper kbMapper;
    private final KbDocumentMapper docMapper;
    private final FileParserService fileParserService;
    private final EmbeddingService embeddingService;
    private final EmbeddingConfigService embeddingConfigService;
    private final EmbeddingUsageService embeddingUsageService;
    private final KbChunkMapper chunkMapper;
    private final MarkdownChunker markdownChunker;
    private final RawFileStorageService rawFileStorageService;
    private final JiebaSegmenter jiebaSegmenter;
    private final RrfRanker rrfRanker;
    private final RerankerService rerankerService;
    private final RerankerConfigService rerankerConfigService;
    private final EncryptionService encryptionService;

    private TransactionTemplate transactionTemplate;
    private UnifiedTextPreprocessor unifiedTextPreprocessor;

    private final AtomicInteger workerSeq = new AtomicInteger(1);
    private final ExecutorService parseExecutor = new ThreadPoolExecutor(
            WORKER_CORE_THREADS,
            WORKER_MAX_THREADS,
            60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "kb-doc-worker-" + workerSeq.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy()
    );

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager != null
                ? new TransactionTemplate(transactionManager)
                : null;
    }

    @Autowired(required = false)
    public void setUnifiedTextPreprocessor(UnifiedTextPreprocessor unifiedTextPreprocessor) {
        this.unifiedTextPreprocessor = unifiedTextPreprocessor;
    }

    private UnifiedTextPreprocessor resolvePreprocessor() {
        if (unifiedTextPreprocessor != null) {
            return unifiedTextPreprocessor;
        }
        if (jiebaSegmenter != null && jiebaSegmenter.getPreprocessor() != null) {
            return jiebaSegmenter.getPreprocessor();
        }
        return UnifiedTextPreprocessor.getSharedInstance();
    }

    /**
     * 服务启动就绪后，将意外中断残留的 processing / embedding 状态文档重置为 error（兼容既有重试入口与前端 UI）。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterruptedDocuments() {
        try {
            KbDocument update = new KbDocument();
            update.setStatus("error");
            update.setErrorMessage("服务重启导致处理中断，请点击重试");
            int affected = docMapper.update(
                    update,
                    new LambdaQueryWrapper<KbDocument>()
                            .in(KbDocument::getStatus, List.of("processing", "embedding")));
            if (affected > 0) {
                log.warn("启动恢复：已将 {} 条中断文档重置为 error 状态，用户可点击重试", affected);
            }
        } catch (Exception e) {
            log.warn("启动恢复中断文档跳过（空库或测试环境可忽略）: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
        }
    }

    @PreDestroy
    public void shutdownExecutor() {
        parseExecutor.shutdown();
        try {
            if (!parseExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                log.warn("kb-doc-worker 线程池未在 30 秒内结束，执行强制关闭");
                parseExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            parseExecutor.shutdownNow();
        }
    }

    /**
     * 校验知识库存在且归属当前用户，防止横向越权（IDOR）。
     */
    public void requireKbOwnership(UUID kbId, UUID userId) {
        requireKbAndGet(kbId, userId);
    }

    private KnowledgeBase requireKbAndGet(UUID kbId, UUID userId) {
        if (userId == null || kbId == null) {
            throw new AccessDeniedException("无权访问该知识库");
        }
        KnowledgeBase kb = kbMapper.selectById(kbId);
        if (kb == null || !userId.equals(kb.getUserId())) {
            throw new AccessDeniedException("知识库不存在或无权访问");
        }
        return kb;
    }

    private void executeInTransaction(Runnable action) {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    // ==================== 知识库 CRUD ====================

    public Mono<KnowledgeBase> createKb(UUID userId, KbCreateRequest req) {
        return Mono.fromCallable(() -> {
            // 计算新排序值：当前用户最大 sortOrder + 1
            KnowledgeBase lastKb = kbMapper.selectOne(
                    new LambdaQueryWrapper<KnowledgeBase>()
                            .eq(KnowledgeBase::getUserId, userId)
                            .orderByDesc(KnowledgeBase::getSortOrder)
                            .last("LIMIT 1"));
            int nextOrder = (lastKb != null && lastKb.getSortOrder() != null) ? lastKb.getSortOrder() + 1 : 1;

            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(UUID.randomUUID());
            kb.setUserId(userId);
            kb.setName(req.getName());
            kb.setDescription(req.getDescription());
            kb.setCreatedAt(Instant.now());
            kb.setUpdatedAt(Instant.now());
            kb.setEmbeddingModel(req.getEmbeddingModel() != null
                    ? req.getEmbeddingModel() : "text-embedding-3-small");
            kb.setSortOrder(nextOrder);
            kbMapper.insert(kb);
            return kb;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<List<KnowledgeBase>> getUserKbs(UUID userId) {
        return Mono.fromCallable(() ->
                kbMapper.selectList(
                        new LambdaQueryWrapper<KnowledgeBase>()
                                .eq(KnowledgeBase::getUserId, userId)
                                .orderByAsc(KnowledgeBase::getSortOrder))
        ).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<KnowledgeBase> getKb(UUID id, UUID userId) {
        return Mono.fromCallable(() -> requireKbAndGet(id, userId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> deleteKb(UUID id, UUID userId) {
        return Mono.fromCallable(() -> {
            if (userId == null) {
                throw new AccessDeniedException("无权删除");
            }
            KnowledgeBase kb = kbMapper.selectById(id);
            if (kb == null) throw new NoSuchElementException("知识库不存在");
            if (!userId.equals(kb.getUserId())) throw new AccessDeniedException("无权删除");
            kbMapper.deleteById(id);
            // 同步清理磁盘残留原始文件目录
            try {
                rawFileStorageService.deleteKbDirectory(id);
            } catch (Exception e) {
                log.warn("删除知识库原始文件目录失败: kbId={}, error={}", id, SensitiveDataSanitizer.sanitize(e.getMessage()));
            }
            return null;
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 批量更新知识库排序
     * 按传入的 ID 顺序依次设置 sort_order
     */
    public Mono<Void> reorderKbs(UUID userId, List<UUID> orderedIds) {
        return Mono.fromCallable(() -> {
            if (userId == null) {
                throw new AccessDeniedException("未登录或无权操作");
            }
            for (int i = 0; i < orderedIds.size(); i++) {
                KnowledgeBase kb = kbMapper.selectById(orderedIds.get(i));
                if (kb == null || !userId.equals(kb.getUserId())) continue;
                kb.setSortOrder(i + 1);
                kbMapper.updateById(kb);
            }
            return null;
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    // ==================== 文档管理 ====================

    /**
     * 上传文档
     * 流程：1) 校验知识库归属权 2) 存储原始文件 3) 异步解析文本 + 切分向量化
     */
    public Mono<KbDocument> uploadDocument(UUID userId, UUID kbId, String filename, long fileSize, byte[] content, Integer minChunkSize, Integer maxChunkSize) {
        return Mono.fromCallable(() -> {
            requireKbOwnership(kbId, userId);

            if (fileSize > MAX_FILE_SIZE) {
                throw new IllegalArgumentException("文件大小超过 10MB 限制");
            }
            long docCount = docMapper.selectCount(
                    new LambdaQueryWrapper<KbDocument>().eq(KbDocument::getKbId, kbId));
            if (docCount >= MAX_DOCUMENTS_PER_KB) {
                throw new IllegalArgumentException("知识库文档数量已达上限（" + MAX_DOCUMENTS_PER_KB + "）");
            }

            String ext = getExtension(filename).toLowerCase();
            if (!List.of("txt", "md", "markdown", "pdf", "docx").contains(ext)) {
                throw new IllegalArgumentException("不支持的文件格式: " + ext);
            }

            KbDocument doc = new KbDocument();
            doc.setId(UUID.randomUUID());
            doc.setKbId(kbId);
            doc.setFilename(filename);
            doc.setFileType(ext);
            doc.setFileSize(fileSize);
            doc.setStatus("processing");
            doc.setCreatedAt(Instant.now());
            docMapper.insert(doc);

            // 存储原始文件到磁盘（用于后续重试）
            try {
                rawFileStorageService.store(kbId, doc.getId(), filename, content);
            } catch (Exception e) {
                log.warn("存储原始文件失败（不影响解析）: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
            }

            submitDocumentTask(doc, content, minChunkSize, maxChunkSize, "上传");
            return doc;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void submitDocumentTask(KbDocument doc, byte[] content, Integer minChunkSize, Integer maxChunkSize, String actionLabel) {
        try {
            parseExecutor.submit(() -> {
                try {
                    String text = fileParserService.parse(doc.getFilename(), content);
                    doc.setContent(text);
                    doc.setStatus("embedding");
                    log.info("{}文档解析完成: {} ({}字)，开始向量化", actionLabel, doc.getFilename(), text.length());
                } catch (Exception e) {
                    doc.setStatus("error");
                    doc.setErrorMessage(SensitiveDataSanitizer.sanitize(e.getMessage()));
                    log.error("{}文档解析失败: {} - {}", actionLabel, doc.getFilename(), SensitiveDataSanitizer.sanitize(e.getMessage()));
                }
                docMapper.updateById(doc);

                // 触发切分 + 向量化（内部事务先删旧分片再批量写入）
                if ("embedding".equals(doc.getStatus())) {
                    try {
                        chunkAndEmbed(doc.getKbId(), doc.getId(), doc.getContent(), minChunkSize, maxChunkSize);
                        doc.setStatus("ready");
                        log.info("{}文档向量化完成: {}", actionLabel, doc.getFilename());
                        // 解析+向量化全部成功，删除原始文件释放磁盘空间
                        rawFileStorageService.delete(doc.getKbId(), doc.getId());
                    } catch (Exception embedEx) {
                        doc.setStatus("error");
                        doc.setErrorMessage("向量化失败: " + SensitiveDataSanitizer.sanitize(embedEx.getMessage()));
                        log.warn("{}文档向量化失败: {} - {}", actionLabel, doc.getFilename(), SensitiveDataSanitizer.sanitize(embedEx.getMessage()));
                    }
                    docMapper.updateById(doc);
                }
            });
        } catch (RejectedExecutionException rejected) {
            doc.setStatus("error");
            doc.setErrorMessage("文档处理队列已满，请稍后重试");
            docMapper.updateById(doc);
            throw new IllegalStateException("文档处理队列已满，请稍后重试", rejected);
        }
    }

    /**
     * 文档解析重试
     * 从磁盘读取原始文件，先清理旧 chunks，再重新执行解析 + 向量化
     */
    public Mono<KbDocument> retryDocument(UUID docId, UUID userId) {
        return Mono.fromCallable(() -> {
            KbDocument doc = docMapper.selectById(docId);
            if (doc == null) throw new NoSuchElementException("文档不存在");

            KnowledgeBase kb = kbMapper.selectById(doc.getKbId());
            if (kb == null || userId == null || !userId.equals(kb.getUserId())) {
                throw new AccessDeniedException("无权操作该知识库");
            }

            if (!"error".equals(doc.getStatus())) {
                throw new IllegalArgumentException("文档状态不是错误，无需重试");
            }

            // 读取原始文件
            byte[] rawContent;
            try {
                rawContent = rawFileStorageService.read(kb.getId(), docId, doc.getFilename());
            } catch (Exception e) {
                throw new RuntimeException("原始文件不存在，无法重试: " + e.getMessage());
            }

            // 重试前清理可能残留的旧分片，防止重复堆积
            chunkMapper.delete(new LambdaQueryWrapper<KbChunk>().eq(KbChunk::getDocId, docId));

            // 重置状态
            doc.setStatus("processing");
            doc.setErrorMessage(null);
            doc.setContent(null);
            doc.setChunkCount(null);
            docMapper.updateById(doc);

            // 异步重新解析
            submitDocumentTask(doc, rawContent, null, null, "重试");
            return doc;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<List<KbDocument>> getDocuments(UUID userId, UUID kbId) {
        return Mono.fromCallable(() -> {
            requireKbOwnership(kbId, userId);
            return docMapper.selectList(
                    new LambdaQueryWrapper<KbDocument>()
                            .eq(KbDocument::getKbId, kbId)
                            .orderByDesc(KbDocument::getCreatedAt));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> deleteDocument(UUID docId, UUID userId) {
        return Mono.fromCallable(() -> {
            KbDocument doc = docMapper.selectById(docId);
            if (doc == null) throw new NoSuchElementException("文档不存在");
            KnowledgeBase kb = kbMapper.selectById(doc.getKbId());
            if (kb == null || userId == null || !userId.equals(kb.getUserId())) {
                throw new AccessDeniedException("无权删除");
            }

            // 删除关联的 chunks
            chunkMapper.delete(
                    new LambdaQueryWrapper<KbChunk>().eq(KbChunk::getDocId, docId));

            // 删除原始文件
            rawFileStorageService.delete(kb.getId(), docId);

            docMapper.deleteById(docId);
            return null;
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    // ==================== 搜索 ====================

    public Mono<List<KbDocument>> searchKb(UUID userId, UUID kbId, String query) {
        return Mono.fromCallable(() -> {
            requireKbOwnership(kbId, userId);
            return docMapper.selectList(
                    new LambdaQueryWrapper<KbDocument>()
                            .eq(KbDocument::getKbId, kbId)
                            .eq(KbDocument::getStatus, "ready")
                            .like(KbDocument::getContent, query)
                            .last("LIMIT 20"));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private String getExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot + 1) : "";
    }

    // ==================== Embedding 配置检查 ====================

    /**
     * 检查用户是否已配置 Embedding AI
     * 用于 Demo 生成时判断 RAG 检索模式
     */
    public boolean hasEmbeddingConfig(UUID userId) {
        return embeddingConfigService.getActiveConfig(userId) != null;
    }

    // ==================== 向量化 ====================

    /**
     * 文档切分 + 向量化
     * Markdown 内容使用 flexmark-java AST 切分，纯文本使用段落切分
     */
    private void chunkAndEmbed(UUID kbId, UUID docId, String content, Integer minChunkSize, Integer maxChunkSize) {
        KnowledgeBase kb = kbMapper.selectById(kbId);
        if (kb == null) return;

        String model = kb.getEmbeddingModel();

        UserEmbeddingConfig embedConfig = embeddingConfigService.getActiveConfig(kb.getUserId());
        if (embedConfig == null) {
            log.warn("用户未配置 Embedding AI，跳过向量化");
            // 事务内清理可能残留的旧分片并标记警告
            executeInTransaction(() -> {
                chunkMapper.delete(new LambdaQueryWrapper<KbChunk>().eq(KbChunk::getDocId, docId));
                KbDocument doc = docMapper.selectById(docId);
                if (doc != null) {
                    doc.setChunkCount(0);
                    doc.setWarningMessage("未配置 Embedding AI，文档未向量化。配置后可获得更精准的语义检索效果。");
                    docMapper.updateById(doc);
                }
            });
            return;
        }
        String apiKey = encryptionService.decrypt(embedConfig.getApiKey());

        // 使用 MarkdownChunker 或纯文本切分
        List<String> chunks = splitIntoChunks(content, minChunkSize, maxChunkSize);
        log.info("文档切分完成: {} 个 chunk", chunks.size());

        KbDocument docMeta = docMapper.selectById(docId);
        String docTitle = (docMeta != null && docMeta.getFilename() != null) ? docMeta.getFilename() : "";
        UnifiedTextPreprocessor preprocessor = resolvePreprocessor();

        // 先完成全部远程 Embedding 调用，避免在 HTTP 等待期间持有数据库事务连接
        int totalTokens = 0;
        int chunkIndex = 0;
        List<KbChunkMapper.WeightedChunkInsert> allChunks = new ArrayList<>(chunks.size());
        for (List<String> batch : partition(chunks, 5)) {
            EmbeddingService.EmbeddingResult result = embeddingService.embedBatch(
                    batch, embedConfig.getBaseUrl(), apiKey, model, EmbeddingService.VECTOR_DIMENSION);
            totalTokens += result.promptTokens();

            for (int i = 0; i < batch.size(); i++) {
                String chunkText = batch.get(i);
                UnifiedTextPreprocessor.WeightedIndexTokens weighted =
                        preprocessor.buildWeightedIndexTokens(docTitle, chunkText);
                allChunks.add(new KbChunkMapper.WeightedChunkInsert(
                        UUID.randomUUID(),
                        kbId,
                        docId,
                        chunkIndex++,
                        chunkText,
                        EmbeddingService.vectorToString(result.vectors().get(i)),
                        Instant.now(),
                        weighted.weightATokens(),
                        weighted.weightBTokens(),
                        weighted.weightCTokens()
                ));
            }
            // 批间延迟，避免 API 限流
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("向量化任务被中断", ie);
            }
        }

        // 整文档原子替换：先按 docId 清理旧分片，再按 setweight A/B/C 批量写入新分片并更新 chunkCount
        executeInTransaction(() -> {
            chunkMapper.delete(new LambdaQueryWrapper<KbChunk>().eq(KbChunk::getDocId, docId));
            for (List<KbChunkMapper.WeightedChunkInsert> insertBatch : partition(allChunks, DB_INSERT_BATCH_SIZE)) {
                chunkMapper.insertBatchWithWeightedTsv(insertBatch);
            }
            KbDocument doc = docMapper.selectById(docId);
            if (doc != null) {
                doc.setChunkCount(allChunks.size());
                docMapper.updateById(doc);
            }
        });

        try {
            embeddingUsageService.recordUsage(kb.getUserId(), embedConfig.getId(), totalTokens);
        } catch (Exception e) {
            log.warn("记录 Embedding 用量失败: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
        }
    }

    // ==================== 文档切分 ====================

    /**
     * 切分内容为 chunk 列表
     * Markdown 内容使用 flexmark-java AST 切分，纯文本使用段落切分
     */
    private List<String> splitIntoChunks(String content, Integer minChunkSize, Integer maxChunkSize) {
        if (content == null || content.isBlank()) return List.of();

        if (isMarkdownContent(content)) {
            // 使用 flexmark-java AST 切分
            return markdownChunker.split(content, minChunkSize, maxChunkSize);
        } else {
            // 纯文本：使用段落切分
            int minSize = (minChunkSize != null && minChunkSize >= 20) ? minChunkSize : DEFAULT_MIN_CHUNK_SIZE;
            int maxSize = (maxChunkSize != null && maxChunkSize >= minSize + 50) ? maxChunkSize : DEFAULT_MAX_CHUNK_SIZE;
            return splitPlainText(content, minSize, maxSize);
        }
    }

    /**
     * 检测内容是否为 Markdown 格式
     * 通过检查代码围栏、标题、表格、列表等特征判断
     */
    private boolean isMarkdownContent(String content) {
        if (content == null) return false;
        String[] lines = content.split("\n");
        int mdFeatureCount = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) mdFeatureCount++;
            else if (trimmed.matches("^#{1,6}\\s+.+")) mdFeatureCount++;
            else if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length() > 2) mdFeatureCount++;
            else if (trimmed.matches("^[-*+]\\s+.*") || trimmed.matches("^\\d+\\.\\s+.*")) mdFeatureCount++;
        }
        // 至少出现 3 处 Markdown 特征才判定为 Markdown
        return mdFeatureCount >= 3;
    }

    /**
     * 纯文本切分
     */
    private List<String> splitPlainText(String content, int minSize, int maxSize) {
        String[] rawParts = content.split("\\n\\n+");
        List<String> chunks = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();

        for (String part : rawParts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;

            if (buffer.length() + trimmed.length() < minSize) {
                if (buffer.length() > 0) buffer.append("\n\n");
                buffer.append(trimmed);
            } else {
                if (buffer.length() > 0) {
                    chunks.add(buffer.toString());
                    buffer.setLength(0);
                }
                if (trimmed.length() > maxSize) {
                    for (String sub : splitLongParagraph(trimmed)) {
                        chunks.add(sub);
                    }
                } else {
                    chunks.add(trimmed);
                }
            }
        }
        if (buffer.length() > 0) {
            chunks.add(buffer.toString());
        }
        return chunks;
    }

    private List<String> splitLongParagraph(String text) {
        List<String> result = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + 1000, text.length());
            if (end < text.length()) {
                int breakAt = -1;
                for (int i = end - 1; i > start + 500; i--) {
                    char c = text.charAt(i);
                    if (c == '。' || c == '.' || c == '\n') {
                        breakAt = i + 1;
                        break;
                    }
                }
                if (breakAt > start) end = breakAt;
            }
            result.add(text.substring(start, end));
            start = end;
        }
        return result;
    }

    private <T> List<List<T>> partition(List<T> list, int size) {
        List<List<T>> result = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            result.add(list.subList(i, Math.min(i + size, list.size())));
        }
        return result;
    }

    // ==================== 向量检索 ====================

    /** 混合检索结果 + 通道统计（RAG 指标用） */
    public record HybridSearchOutcome(
            List<KbChunkSearchResult> results,
            int bm25Count,
            int vectorCount,
            int mergedCount,
            boolean rerankUsed) {
    }

    /**
     * 混合检索知识库（BM25 + 向量 + RRF 融合排序）
     * BM25 和 Embedding 两条通道各召回 top-20，使用 RRF 融合重排后输出 topK 候选集
     */
    public Mono<List<KbChunkSearchResult>> searchKbVector(UUID userId, UUID kbId, String query, int topK) {
        return searchKbVectorWithStats(userId, kbId, query, topK).map(HybridSearchOutcome::results);
    }

    /**
     * 混合检索并返回通道统计（BM25 召回数 / 向量召回数 / 融合后条数 / 是否精排）。
     * 预检索走这里以便记录 RAG 指标；search_kb 工具二次检索不需要统计。
     */
    public Mono<HybridSearchOutcome> searchKbVectorWithStats(UUID userId, UUID kbId, String query, int topK) {
        return Mono.deferContextual(contextView -> {
            RequestTiming timing = contextView.getOrDefault(RequestTiming.CONTEXT_KEY, null);
            RequestTiming.Stage ragStage = timing == null ? null : timing.startStage("rag");

            return Mono.fromCallable(() -> {
                // 强制校验知识库归属权，防止通过 Demo RAG / search_kb 横向越权
                KnowledgeBase kb = requireKbAndGet(kbId, userId);

                // 通道一：双通道核心词锚定词法检索（anchor_bm25 Top-25 + general_bm25 Top-25 宽候选池）
                // 查询侧走与入库同一套 UnifiedTextPreprocessor 分词、符号转写与双轨拆分
                String bm25TsQuery = jiebaSegmenter.buildOrTsQuery(query);
                java.util.function.Supplier<List<KbChunkSearchResult>> lexicalSearch = () ->
                        executeLexicalSearch(kbId, query, bm25TsQuery, 25, 40);
                List<KbChunkSearchResult> bm25Results = timing == null
                        ? lexicalSearch.get()
                        : timing.measureStage("bm25", lexicalSearch);
                // 查询词可能包含用户 Prompt，不写入日志；链路通过 requestId 关联
                log.info("BM25 召回 {} 条", bm25Results.size());

                // 通道二：向量检索（top-20）
                UserEmbeddingConfig embedConfig = embeddingConfigService.getActiveConfig(userId);
                List<KbChunkSearchResult> vectorResults;
                if (embedConfig == null) {
                    log.warn("用户未配置 Embedding AI，向量通道回退到 LIKE 搜索");
                    vectorResults = timing == null
                            ? searchKbFallback(kbId, query)
                            : timing.measureStage("vector_fallback", () -> searchKbFallback(kbId, query));
                } else {
                    java.util.function.Supplier<List<KbChunkSearchResult>> vectorSearch = () -> {
                        String apiKey = encryptionService.decrypt(embedConfig.getApiKey());
                        EmbeddingService.EmbeddingResult result = embeddingService.embedBatch(
                                List.of(query), embedConfig.getBaseUrl(), apiKey,
                                kb.getEmbeddingModel(), 1024);
                        float[] queryVector = result.vectors().get(0);
                        embeddingUsageService.recordUsage(userId, embedConfig.getId(), result.promptTokens());
                        String vectorStr = EmbeddingService.vectorToString(queryVector);
                        return chunkMapper.searchByVector(kbId, vectorStr, 20);
                    };
                    vectorResults = timing == null
                            ? vectorSearch.get()
                            : timing.measureStage("vector", vectorSearch);
                }
                log.info("向量通道召回 {} 条", vectorResults.size());

                // 向量通道余弦相似度（RAG 指标的真实相似度口径；空结果为 null）
                Double vectorAvgSim = vectorResults.isEmpty() ? null
                        : vectorResults.stream().mapToDouble(KbChunkSearchResult::getScore).average().orElse(0);

                // RRF 融合排序：候选池取较大值，给 Reranker 足够的精选空间
                UserRerankerConfig rerankerConfig;
                boolean hasReranker = (rerankerConfig = rerankerConfigService.getActiveConfig(userId)) != null;
                int candidateSize = hasReranker ? Math.max(topK * 5, 20) : topK;
                java.util.function.Supplier<List<KbChunkSearchResult>> merge = () -> rrfRanker.merge(
                        bm25Results, vectorResults, 60, candidateSize, KbChunkSearchResult::getId);
                List<KbChunkSearchResult> merged = timing == null
                        ? merge.get()
                        : timing.measureStage("rrf", merge);
                log.info("RRF 融合后返回 {} 条（候选池={}）", merged.size(), candidateSize);

                // 精排：Reranker 交叉编码重排序（仅在用户配置了 Reranker 时执行）
                boolean rerankUsed = false;
                if (rerankerConfig != null && !merged.isEmpty()) {
                    try {
                        String rerankerApiKey = encryptionService.decrypt(rerankerConfig.getApiKey());
                        // 将候选集文本传给 Reranker，index 对应 merged 列表的下标
                        List<String> texts = merged.stream().map(KbChunkSearchResult::getContent).toList();
                        java.util.function.Supplier<List<RerankerService.RerankResult>> rerank = () ->
                                rerankerService.rerank(
                                        query, texts, rerankerConfig.getBaseUrl(), rerankerApiKey,
                                        rerankerConfig.getModel(), topK);
                        List<RerankerService.RerankResult> reranked = timing == null
                                ? rerank.get()
                                : timing.measureStage("reranker", rerank);
                        // 按 Reranker 返回的 index 映射回原始候选集，取 topK
                        final List<KbChunkSearchResult> finalMerged = merged;
                        merged = reranked.stream()
                                .filter(r -> r.index() < finalMerged.size())
                                .limit(topK)
                                .map(r -> finalMerged.get(r.index()))
                                .toList();
                        rerankUsed = true;
                        log.info("Reranker 精排完成: {} 条（从 {} 条候选中精选）", merged.size(), finalMerged.size());
                    } catch (Exception e) {
                        // 精排失败不阻断检索，降级使用 RRF 结果
                        log.warn("Reranker 精排失败，降级使用 RRF 结果: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
                        // 降级时截取 topK
                        if (merged.size() > topK) {
                            merged = merged.subList(0, topK);
                        }
                    }
                } else {
                    // 无 Reranker 时直接截取 topK
                    if (merged.size() > topK) {
                        merged = merged.subList(0, topK);
                    }
                }

                // 相似度口径：用向量通道余弦相似度填充结果分数，RRF 排名分对用户无意义
                if (vectorAvgSim != null) {
                    var vectorScoreById = new java.util.HashMap<java.util.UUID, Double>();
                    vectorResults.forEach(r -> vectorScoreById.put(r.getId(), r.getScore()));
                    merged = merged.stream()
                            .map(r -> {
                                Double sim = vectorScoreById.get(r.getId());
                                if (sim != null && sim != r.getScore()) {
                                    var copy = new KbChunkSearchResult();
                                    copy.setId(r.getId());
                                    copy.setDocId(r.getDocId());
                                    copy.setFilename(r.getFilename());
                                    copy.setChunkIndex(r.getChunkIndex());
                                    copy.setContent(r.getContent());
                                    copy.setScore(sim);
                                    return copy;
                                }
                                return r;
                            })
                            .toList();
                }

                return new HybridSearchOutcome(merged, bm25Results.size(), vectorResults.size(),
                        merged.size(), rerankUsed);
            }).doFinally(signal -> finishStage(ragStage, signal.name()));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 将 Reactor 终止信号映射为可读的阶段状态。
     */
    private static void finishStage(RequestTiming.Stage stage, String signalName) {
        if (stage == null) return;
        stage.finish("CANCEL".equals(signalName)
                ? "CANCELLED"
                : "ON_ERROR".equals(signalName) ? "ERROR" : "SUCCESS");
    }
    /**
     * 词法检索统一执行入口：当查询包含高区分度锚定词时优先走 PG 原生双通道锚定 UNION SQL，否则走单通道 simple tsquery
     */
    private List<KbChunkSearchResult> executeLexicalSearch(
            UUID kbId, String rawQuery, String orTsQuery, int laneLimit, int topK) {
        if (orTsQuery == null || orTsQuery.isBlank()) {
            return List.of();
        }
        UnifiedTextPreprocessor activePreprocessor = unifiedTextPreprocessor != null
                ? unifiedTextPreprocessor
                : (jiebaSegmenter != null ? jiebaSegmenter.getPreprocessor() : null);
        if (activePreprocessor != null) {
            UnifiedTextPreprocessor.TsQueryPair pair = activePreprocessor.buildAnchorAndOrTsQueries(rawQuery);
            if (!pair.isEmpty() && pair.hasAnchor() && !pair.anchorTsQuery().equals(pair.orTsQuery())) {
                return chunkMapper.searchByAnchoredBm25(
                        kbId, pair.anchorTsQuery(), pair.orTsQuery(), laneLimit, topK);
            }
        }
        return chunkMapper.searchByBm25(kbId, orTsQuery, topK);
    }

    /**
     * BM25 关键词检索
     * 查询侧走 UnifiedTextPreprocessor 双通道锚定/OR 语义 tsquery，与入库分词保持一致
     */
    public Mono<List<KbChunkSearchResult>> searchByBm25(UUID userId, UUID kbId, String query, int topK) {
        return Mono.fromCallable(() -> {
            requireKbOwnership(kbId, userId);
            String tsQuery = jiebaSegmenter.buildOrTsQuery(query);
            return executeLexicalSearch(kbId, query, tsQuery, Math.max(topK, 25), topK);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 重建知识库全部 chunk 的 BM25 setweight A/B/C tsv 索引
     * <p>
     * 使用 UnifiedTextPreprocessor 统一重建存量 chunk 的标题/代码符号（A）、技术专词（B）与正文（C）多级权重索引。
     *
     * @return 重建的 chunk 数量
     */
    public Mono<Integer> reindexBm25(UUID userId, UUID kbId) {
        return Mono.fromCallable(() -> {
            requireKbOwnership(kbId, userId);
            List<KbDocument> docs = docMapper.selectList(
                    new LambdaQueryWrapper<KbDocument>()
                            .select(KbDocument::getId, KbDocument::getFilename)
                            .eq(KbDocument::getKbId, kbId));
            java.util.Map<UUID, String> docTitleMap = new java.util.HashMap<>();
            if (docs != null) {
                for (KbDocument d : docs) {
                    if (d != null && d.getId() != null) {
                        docTitleMap.put(d.getId(), d.getFilename() != null ? d.getFilename() : "");
                    }
                }
            }
            // 只取 id + docId + content，避免把 embedding 一起加载进内存
            List<KbChunk> chunks = chunkMapper.selectList(
                    new LambdaQueryWrapper<KbChunk>()
                            .select(KbChunk::getId, KbChunk::getDocId, KbChunk::getContent)
                            .eq(KbChunk::getKbId, kbId));
            UnifiedTextPreprocessor preprocessor = resolvePreprocessor();
            for (KbChunk chunk : chunks) {
                String docTitle = docTitleMap.getOrDefault(chunk.getDocId(), "");
                UnifiedTextPreprocessor.WeightedIndexTokens weighted =
                        preprocessor.buildWeightedIndexTokens(docTitle, chunk.getContent());
                chunkMapper.updateWeightedTsvById(
                        chunk.getId(),
                        weighted.weightATokens(),
                        weighted.weightBTokens(),
                        weighted.weightCTokens());
            }
            log.info("BM25 setweight 索引重建完成: kbId={}, {} 个 chunk", kbId, chunks.size());
            return chunks.size();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * LIKE 回退搜索（Embedding 未配置时使用）
     */
    private List<KbChunkSearchResult> searchKbFallback(UUID kbId, String query) {
        List<KbDocument> docs = docMapper.selectList(
                new LambdaQueryWrapper<KbDocument>()
                        .eq(KbDocument::getKbId, kbId)
                        .eq(KbDocument::getStatus, "ready")
                        .like(KbDocument::getContent, query)
                        .last("LIMIT 5"));
        List<KbChunkSearchResult> results = new ArrayList<>();
        for (KbDocument doc : docs) {
            KbChunkSearchResult r = new KbChunkSearchResult();
            // 赋予 docId 作为唯一去重键，避免 RRF 按 id=null 将多条结果折叠为 1 条
            r.setId(doc.getId());
            r.setDocId(doc.getId());
            r.setChunkIndex(0);
            r.setFilename(doc.getFilename());
            r.setContent(doc.getContent() != null ? doc.getContent().substring(0, Math.min(doc.getContent().length(), 500)) : "");
            r.setScore(0.5);
            results.add(r);
        }
        return results;
    }
}
