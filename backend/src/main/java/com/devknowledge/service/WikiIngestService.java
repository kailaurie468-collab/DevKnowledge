package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.mapper.WikiDocumentMapper;
import com.devknowledge.mapper.WikiEntityMapper;
import com.devknowledge.mapper.WikiIndexMapper;
import com.devknowledge.mapper.WikiRelationMapper;
import com.devknowledge.model.WikiDocument;
import com.devknowledge.model.WikiEntity;
import com.devknowledge.model.WikiIndex;
import com.devknowledge.model.WikiRelation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Wiki 文档摄取服务
 * 负责文档存储、LLM 分析、wiki 页面生成
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WikiIngestService {

    private static final Set<String> SUPPORTED_TEXT_TYPES = Set.of("txt", "md", "markdown");
    private static final Set<String> SUPPORTED_BINARY_TYPES = Set.of("pdf", "docx");
    private static final int MAX_SAFE_FILENAME_LEN = 120;

    private final WikiDocumentMapper wikiDocumentMapper;
    private final WikiEntityMapper wikiEntityMapper;
    private final WikiRelationMapper wikiRelationMapper;
    private final WikiIndexMapper wikiIndexMapper;
    private final WikiFileService wikiFileService;
    private final WikiLlmService wikiLlmService;
    private final FileParserService fileParserService;

    /** 按用户串行化 log.md 追加写，避免并发丢日志 */
    private final ConcurrentHashMap<UUID, Object> logLocks = new ConcurrentHashMap<>();

    /**
     * 摄取文档：校验/解析文本 + 存储原始记录 + LLM 分析 + 生成 wiki 页面
     */
    public Mono<WikiDocument> ingestDocument(UUID userId, String filename, byte[] fileBytes) {
        return Mono.fromCallable(() -> parseAndValidateBytes(filename, fileBytes))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(content -> ingestContent(userId, filename, content, fileBytes.length, "upload"));
    }

    /**
     * 从知识库导入文档（直接基于知识库正文，标记 sourceType=kb_import）
     */
    public Mono<WikiDocument> importFromKb(UUID userId, String filename, String content) {
        return Mono.fromCallable(() -> {
            if (content == null || content.isBlank()) {
                throw new IllegalArgumentException("文档正文为空，无法导入 Wiki");
            }
            if (containsBinaryGarbage(content)) {
                throw new IllegalArgumentException("检测到不可解析的非文本内容，无法导入 Wiki");
            }
            return content;
        }).subscribeOn(Schedulers.boundedElastic())
        .flatMap(validContent -> ingestContent(
                userId,
                filename,
                validContent,
                validContent.getBytes(StandardCharsets.UTF_8).length,
                "kb_import"));
    }

    private Mono<WikiDocument> ingestContent(UUID userId, String filename, String content,
                                             long fileSize, String sourceType) {
        String safeFilename = (filename == null || filename.isBlank()) ? "unnamed.md" : filename;
        // 先初始化 vault，再存储文档
        return wikiFileService.initUserVault(userId)
                .then(Mono.fromCallable(() -> {
                    String fileType = extractFileType(safeFilename);

                    WikiDocument doc = new WikiDocument();
                    doc.setId(UUID.randomUUID());
                    doc.setUserId(userId);
                    doc.setFilename(safeFilename);
                    doc.setFileType(fileType);
                    doc.setFileSize(fileSize);
                    doc.setContent(content);
                    doc.setStatus("processing");
                    doc.setSourceType(sourceType);
                    doc.setCreatedAt(Instant.now());
                    wikiDocumentMapper.insert(doc);
                    return doc;
                }).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(doc -> wikiLlmService.analyzeEntities(userId, doc.getContent(), doc.getFilename())
                        .flatMap(analysis -> processAnalysisResult(userId, doc, analysis, false))
                        .onErrorResume(e -> {
                            String errMsg = SensitiveDataSanitizer.sanitize(e.getMessage());
                            log.error("文档分析失败: {}", errMsg);
                            doc.setStatus("error");
                            doc.setErrorMsg(errMsg);
                            return Mono.fromCallable(() -> {
                                wikiDocumentMapper.updateById(doc);
                                return doc;
                            }).subscribeOn(Schedulers.boundedElastic());
                        }));
    }

    private String parseAndValidateBytes(String filename, byte[] fileBytes) {
        if (fileBytes == null || fileBytes.length == 0) {
            throw new IllegalArgumentException("文件内容为空，无法导入 Wiki");
        }
        String safeName = (filename == null || filename.isBlank()) ? "unnamed.txt" : filename;
        String fileType = extractFileType(safeName);

        if (SUPPORTED_TEXT_TYPES.contains(fileType)) {
            if (hasNullByte(fileBytes)) {
                throw new IllegalArgumentException("检测到非文本二进制文件，无法解析: " + safeName);
            }
            String content = new String(fileBytes, StandardCharsets.UTF_8);
            if (content.isBlank() || containsBinaryGarbage(content)) {
                throw new IllegalArgumentException("文档为空或包含无法解析的二进制内容");
            }
            return content;
        }

        if (SUPPORTED_BINARY_TYPES.contains(fileType)) {
            try {
                String extracted = fileParserService.parse(safeName, fileBytes);
                if (extracted == null || extracted.isBlank()) {
                    throw new IllegalArgumentException("未能从文档中提取到有效文本内容");
                }
                return extracted;
            } catch (IOException e) {
                throw new IllegalArgumentException("文档解析失败，请确认文件未损坏: " + SensitiveDataSanitizer.sanitize(e.getMessage()), e);
            }
        }

        throw new IllegalArgumentException("不支持的文件格式: " + fileType + "（仅支持 txt / md / markdown / pdf / docx）");
    }

    private boolean hasNullByte(byte[] bytes) {
        int limit = Math.min(bytes.length, 8192);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private boolean containsBinaryGarbage(String content) {
        if (content.indexOf('\0') >= 0) {
            return true;
        }
        int sampleLen = Math.min(content.length(), 4096);
        int badCount = 0;
        for (int i = 0; i < sampleLen; i++) {
            char c = content.charAt(i);
            if (c == '\uFFFD' || (c < 0x20 && c != '\n' && c != '\r' && c != '\t')) {
                badCount++;
            }
        }
        return sampleLen > 0 && ((double) badCount / sampleLen) > 0.1;
    }

    /**
     * 深度分析：先完成 LLM 分析，成功后才原子清理旧实体/关系/索引并写入新结果，避免失败丢数据或重复堆积
     */
    public Mono<WikiDocument> deepAnalyze(UUID userId, UUID docId) {
        return Mono.fromCallable(() -> {
            WikiDocument doc = wikiDocumentMapper.selectById(docId);
            if (doc == null) {
                throw new NoSuchElementException("文档不存在");
            }
            if (userId == null || !userId.equals(doc.getUserId())) {
                throw new AccessDeniedException("无权操作此文档");
            }
            if (doc.getContent() == null || doc.getContent().isBlank()) {
                throw new IllegalArgumentException("文档正文为空，无法进行深度分析");
            }
            return doc;
        })
        .subscribeOn(Schedulers.boundedElastic())
        .flatMap(doc -> wikiLlmService.analyzeEntities(userId, doc.getContent(), doc.getFilename())
                .flatMap(analysis -> processAnalysisResult(userId, doc, analysis, true)));
    }

    /**
     * 删除文档及相关 wiki 内容（校验归属权 + 数据库 + 磁盘文件）
     */
    public Mono<Void> deleteDocument(UUID userId, UUID docId) {
        return Mono.fromCallable(() -> {
            WikiDocument doc = wikiDocumentMapper.selectById(docId);
            if (doc == null) {
                throw new NoSuchElementException("文档不存在");
            }
            if (userId == null || !userId.equals(doc.getUserId())) {
                throw new AccessDeniedException("无权删除此文档");
            }
            return doc;
        }).subscribeOn(Schedulers.boundedElastic())
        .flatMap(doc -> cleanupDocumentArtifacts(userId, docId)
                .then(Mono.<Void>fromRunnable(() -> {
                    wikiDocumentMapper.deleteById(docId);
                    log.info("删除 wiki 文档: {}", docId);
                }).subscribeOn(Schedulers.boundedElastic())));
    }

    /**
     * 清理指定文档生成的实体、关系、索引记录及磁盘页面（纯响应式链，无 block）
     */
    private Mono<Void> cleanupDocumentArtifacts(UUID userId, UUID docId) {
        return Mono.fromCallable(() -> {
            List<String> pathsToDelete = new ArrayList<>();

            List<WikiEntity> entities = wikiEntityMapper.selectList(
                    new LambdaQueryWrapper<WikiEntity>()
                            .eq(WikiEntity::getUserId, userId)
                            .eq(WikiEntity::getDocId, docId));

            for (WikiEntity entity : entities) {
                wikiRelationMapper.delete(
                        new LambdaQueryWrapper<WikiRelation>()
                                .eq(WikiRelation::getUserId, userId)
                                .and(w -> w.eq(WikiRelation::getSourceId, entity.getId())
                                        .or().eq(WikiRelation::getTargetId, entity.getId())));
                if (entity.getPagePath() != null && !entity.getPagePath().isBlank()) {
                    pathsToDelete.add(entity.getPagePath());
                }
            }

            wikiEntityMapper.delete(
                    new LambdaQueryWrapper<WikiEntity>()
                            .eq(WikiEntity::getUserId, userId)
                            .eq(WikiEntity::getDocId, docId));

            List<WikiIndex> indices = wikiIndexMapper.selectList(
                    new LambdaQueryWrapper<WikiIndex>().eq(WikiIndex::getUserId, userId));
            for (WikiIndex idx : indices) {
                UUID[] docIds = idx.getDocIds();
                if (docIds != null && Arrays.asList(docIds).contains(docId)) {
                    if (idx.getPagePath() != null && !idx.getPagePath().isBlank()) {
                        pathsToDelete.add(idx.getPagePath());
                    }
                    wikiIndexMapper.deleteById(idx.getId());
                }
            }
            return pathsToDelete;
        }).subscribeOn(Schedulers.boundedElastic())
        .flatMapMany(Flux::fromIterable)
        .concatMap(path -> {
            try {
                validateRelativePath(userId, path);
            } catch (SecurityException se) {
                log.warn("跳过非法历史 wiki 路径清理: {}", path);
                return Mono.empty();
            }
            return wikiFileService.deletePage(userId, path)
                    .onErrorResume(e -> {
                        log.warn("删除 wiki 页面文件失败: path={}, error={}", path, SensitiveDataSanitizer.sanitize(e.getMessage()));
                        return Mono.empty();
                    });
        })
        .then();
    }

    /**
     * 处理 LLM 分析结果：可选先清理旧记录，再写入摘要/实体/关系/索引（纯响应式链，无 block 调用）
     */
    private Mono<WikiDocument> processAnalysisResult(UUID userId, WikiDocument doc,
                                                       WikiLlmService.AnalysisResult analysis,
                                                       boolean cleanupBeforeWrite) {
        List<WikiLlmService.EntityInfo> entities = analysis.getEntities() != null
                ? analysis.getEntities() : List.of();
        List<WikiLlmService.RelationInfo> relations = analysis.getRelations() != null
                ? analysis.getRelations() : List.of();
        String summary = analysis.getSummary() != null ? analysis.getSummary() : "";

        Mono<Void> cleanupStep = cleanupBeforeWrite
                ? cleanupDocumentArtifacts(userId, doc.getId())
                : Mono.empty();

        return cleanupStep
        .then(Mono.fromCallable(() -> {
            // 生成来源摘要页面并校验不越出 vaultRoot
            String safeSummaryName = sanitizeFilename(doc.getFilename(), "source-" + shortId(doc.getId()));
            String summaryPath = validateRelativePath(userId, "sources/" + safeSummaryName + "-summary.md");
            String summaryContent = generateSummaryPage(doc.getFilename(), summary, doc.getId());

            WikiIndex sourceIndex = new WikiIndex();
            sourceIndex.setId(UUID.randomUUID());
            sourceIndex.setUserId(userId);
            sourceIndex.setPagePath(summaryPath);
            sourceIndex.setTitle(doc.getFilename());
            sourceIndex.setCategory("source");
            sourceIndex.setTags(new String[]{doc.getFileType()});
            sourceIndex.setSummary(summary);
            sourceIndex.setDocIds(new UUID[]{doc.getId()});
            sourceIndex.setUpdatedAt(Instant.now());

            return new Object[]{summaryPath, summaryContent, sourceIndex};
        }).subscribeOn(Schedulers.boundedElastic()))
        // 写入摘要页面并插入来源索引
        .flatMap(data -> {
            String summaryPath = (String) data[0];
            String summaryContent = (String) data[1];
            WikiIndex sourceIndex = (WikiIndex) data[2];
            return Mono.fromRunnable(() -> wikiIndexMapper.insert(sourceIndex))
                    .subscribeOn(Schedulers.boundedElastic())
                    .then(wikiFileService.writePage(userId, summaryPath, summaryContent))
                    .thenReturn(analysis);
        })
        // 逐个创建实体页面和索引
        .flatMap(analysisResult -> {
            Map<String, UUID> entityNameToId = new HashMap<>();
            Set<String> usedEntityPaths = new HashSet<>();

            return Flux.fromIterable(entities)
                    .concatMap(entity -> Mono.fromCallable(() -> {
                        UUID entityId = UUID.randomUUID();
                        String rawEntityName = entity.getName() != null ? entity.getName() : "";
                        String safeEntityName = sanitizeFilename(rawEntityName, "entity-" + shortId(entityId));
                        String candidatePath = "entities/" + safeEntityName + ".md";
                        if (!usedEntityPaths.add(candidatePath)) {
                            candidatePath = "entities/" + safeEntityName + "-" + shortId(entityId) + ".md";
                            usedEntityPaths.add(candidatePath);
                        }
                        String entityPath = validateRelativePath(userId, candidatePath);
                        String entityPage = generateEntityPage(entity, doc.getId());

                        WikiEntity wikiEntity = new WikiEntity();
                        wikiEntity.setId(entityId);
                        wikiEntity.setUserId(userId);
                        wikiEntity.setName(entity.getName());
                        wikiEntity.setType(entity.getType());
                        wikiEntity.setDescription(entity.getDescription());
                        wikiEntity.setPagePath(entityPath);
                        wikiEntity.setDocId(doc.getId());
                        wikiEntity.setCreatedAt(Instant.now());
                        wikiEntity.setUpdatedAt(Instant.now());
                        wikiEntityMapper.insert(wikiEntity);
                        if (entity.getName() != null) {
                            entityNameToId.put(entity.getName(), wikiEntity.getId());
                        }

                        WikiIndex entityIndex = new WikiIndex();
                        entityIndex.setId(UUID.randomUUID());
                        entityIndex.setUserId(userId);
                        entityIndex.setPagePath(entityPath);
                        entityIndex.setTitle(entity.getName());
                        entityIndex.setCategory("entity");
                        entityIndex.setTags(entity.getType() != null ? new String[]{entity.getType()} : new String[0]);
                        entityIndex.setSummary(entity.getDescription());
                        entityIndex.setDocIds(new UUID[]{doc.getId()});
                        entityIndex.setUpdatedAt(Instant.now());
                        wikiIndexMapper.insert(entityIndex);

                        return new Object[]{entityPath, entityPage, wikiEntity};
                    }).subscribeOn(Schedulers.boundedElastic())
                    .flatMap(tuple -> wikiFileService.writePage(userId, (String) tuple[0], (String) tuple[1])
                            .thenReturn((WikiEntity) tuple[2])))
                    .collectList()
                    .thenReturn(entityNameToId);
        })
        // 存储关系
        .flatMap(entityNameToId -> Mono.fromRunnable(() -> {
            for (WikiLlmService.RelationInfo rel : relations) {
                UUID sourceId = entityNameToId.get(rel.getSource());
                UUID targetId = entityNameToId.get(rel.getTarget());
                if (sourceId != null && targetId != null) {
                    WikiRelation relation = new WikiRelation();
                    relation.setId(UUID.randomUUID());
                    relation.setUserId(userId);
                    relation.setSourceId(sourceId);
                    relation.setTargetId(targetId);
                    relation.setRelation(rel.getRelation());
                    relation.setDescription(rel.getDescription());
                    relation.setStrength(rel.getStrength());
                    relation.setCreatedAt(Instant.now());
                    wikiRelationMapper.insert(relation);
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()))
        // 更新文档状态 + 写入日志
        .then(Mono.fromCallable(() -> {
            doc.setStatus("ready");
            doc.setErrorMsg(null);
            doc.setContent(null); // 清除内存中的内容（MyBatis Plus NOT_NULL 策略保留数据库原文供深度分析）
            wikiDocumentMapper.updateById(doc);

            log.info("文档摄取完成: {} -> {} 实体, {} 关系",
                    doc.getFilename(), entities.size(), relations.size());
            return doc;
        }).subscribeOn(Schedulers.boundedElastic()))
        // 异步串行写入日志（不影响主流程）
        .doOnSuccess(d -> appendToLog(userId, cleanupBeforeWrite ? "reanalyze" : "ingest", d.getFilename(),
                "文档类型: " + d.getFileType() +
                "\n- 提取实体: " + entities.size() + " 个" +
                "\n- 建立关系: " + relations.size() + " 条").subscribe());
    }

    private String extractFileType(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(dot + 1).toLowerCase() : "txt";
    }

    private String shortId(UUID id) {
        return id.toString().substring(0, 8);
    }

    /**
     * 清洗文件名/实体名，剔除路径分隔符、..、非法字符并限制长度，防范路径穿越。
     */
    private String sanitizeFilename(String rawName, String fallback) {
        if (rawName == null || rawName.isBlank()) {
            return fallback;
        }
        String cleaned = rawName
                .replace("..", "-")
                .replace('/', '-')
                .replace('\\', '-')
                .replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5._-]", "-")
                .replaceAll("-+", "-")
                .replaceAll("^[._-]+|[._-]+$", "")
                .toLowerCase(Locale.ROOT);
        if (cleaned.length() > MAX_SAFE_FILENAME_LEN) {
            cleaned = cleaned.substring(0, MAX_SAFE_FILENAME_LEN).replaceAll("[._-]+$", "");
        }
        return cleaned.isBlank() ? fallback : cleaned;
    }

    /**
     * 校验相对路径解析后严格位于用户 vaultRoot 内，绝不允许逃逸。
     */
    private String validateRelativePath(UUID userId, String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.contains("\0")) {
            throw new SecurityException("非法 Wiki 页面路径");
        }
        Path vaultRoot = wikiFileService.getUserVaultPath(userId).toAbsolutePath().normalize();
        Path resolved = vaultRoot.resolve(relativePath).toAbsolutePath().normalize();
        if (!resolved.startsWith(vaultRoot) || resolved.equals(vaultRoot)) {
            throw new SecurityException("检测到路径穿越风险，已拦截: " + relativePath);
        }
        return relativePath;
    }

    private String generateSummaryPage(String filename, String summary, UUID docId) {
        return "---\n" +
                "type: source\n" +
                "category: summary\n" +
                "sources: [" + docId + "]\n" +
                "created: " + Instant.now().toString().substring(0, 10) + "\n" +
                "---\n\n" +
                "# " + filename + "\n\n" +
                "> 来源文档摘要\n\n" +
                "## 摘要\n\n" +
                summary + "\n";
    }

    private String generateEntityPage(WikiLlmService.EntityInfo entity, UUID docId) {
        return "---\n" +
                "type: entity\n" +
                "category: " + entity.getType() + "\n" +
                "sources: [" + docId + "]\n" +
                "created: " + Instant.now().toString().substring(0, 10) + "\n" +
                "---\n\n" +
                "# " + entity.getName() + "\n\n" +
                "> " + entity.getDescription() + "\n\n" +
                "## 相关链接\n\n" +
                "- 来源文档\n";
    }

    /**
     * 按用户串行追加 log.md，防止并发覆盖写入。
     */
    private Mono<Void> appendToLog(UUID userId, String action, String title, String details) {
        String logEntry = "\n## [" + Instant.now().toString().substring(0, 16).replace("T", " ") + "] " +
                action + " | " + title + "\n- " + details + "\n";

        return Mono.fromRunnable(() -> {
            Object lock = logLocks.computeIfAbsent(userId, k -> new Object());
            synchronized (lock) {
                try {
                    String existing = wikiFileService.readPage(userId, "log.md").block();
                    String base = (existing != null && !existing.isEmpty()) ? existing : "# Wiki Log\n";
                    wikiFileService.writePage(userId, "log.md", base + logEntry).block();
                } catch (Exception e) {
                    log.warn("写入 wiki log.md 失败: {}", SensitiveDataSanitizer.sanitize(e.getMessage()));
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }
}
