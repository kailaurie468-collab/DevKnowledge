package com.devknowledge.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.WikiGraphResponse;
import com.devknowledge.dto.WikiUploadResponse;
import com.devknowledge.mapper.KbDocumentMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.mapper.WikiDocumentMapper;
import com.devknowledge.mapper.WikiEntityMapper;
import com.devknowledge.model.KbDocument;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.model.WikiDocument;
import com.devknowledge.model.WikiEntity;
import com.devknowledge.model.WikiIndex;
import com.devknowledge.service.SensitiveDataSanitizer;
import com.devknowledge.service.WikiFileService;
import com.devknowledge.service.WikiGraphService;
import com.devknowledge.service.WikiIngestService;
import com.devknowledge.service.WikiLlmService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Wiki 知识图谱 REST 控制器
 */
@RestController
@RequestMapping("/api/wiki")
@RequiredArgsConstructor
public class WikiController {

    private final WikiIngestService wikiIngestService;
    private final WikiFileService wikiFileService;
    private final WikiGraphService wikiGraphService;
    private final WikiLlmService wikiLlmService;
    private final WikiEntityMapper wikiEntityMapper;
    private final WikiDocumentMapper wikiDocumentMapper;
    private final KbDocumentMapper kbDocumentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    /**
     * 上传单个文档到 wiki
     */
    @PostMapping(value = "/upload", consumes = "multipart/form-data")
    public Mono<ResponseEntity<WikiUploadResponse>> uploadDocument(
            @RequestPart("file") Mono<FilePart> file) {
        return resolveCurrentUserId()
                .flatMap(userId -> file.flatMap(fp -> DataBufferUtils.join(fp.content())
                        .map(dataBuffer -> {
                            byte[] bytes = new byte[dataBuffer.readableByteCount()];
                            dataBuffer.read(bytes);
                            DataBufferUtils.release(dataBuffer);
                            return bytes;
                        })
                        .flatMap(bytes -> wikiIngestService.ingestDocument(userId, fp.filename(), bytes))
                        .map(doc -> {
                            WikiUploadResponse resp = new WikiUploadResponse();
                            resp.setDocId(doc.getId());
                            resp.setFilename(doc.getFilename());
                            resp.setStatus(doc.getStatus());
                            resp.setMessage("error".equals(doc.getStatus())
                                    ? "文档处理失败: " + doc.getErrorMsg()
                                    : "文档上传成功，正在处理");
                            return ResponseEntity.ok(resp);
                        }))
                        .onErrorResume(e -> {
                            WikiUploadResponse resp = new WikiUploadResponse();
                            resp.setStatus("error");
                            resp.setMessage("上传失败: " + SensitiveDataSanitizer.sanitize(e.getMessage()));
                            return Mono.just(ResponseEntity.badRequest().body(resp));
                        }));
    }

    /**
     * 上传 Obsidian vault 目录
     */
    @PostMapping(value = "/upload-vault", consumes = "multipart/form-data")
    public Mono<ResponseEntity<List<WikiUploadResponse>>> uploadVault(
            @RequestPart("files") Flux<FilePart> files) {
        return resolveCurrentUserId()
                .flatMap(userId -> files.flatMap(fp -> DataBufferUtils.join(fp.content())
                        .map(dataBuffer -> {
                            byte[] bytes = new byte[dataBuffer.readableByteCount()];
                            dataBuffer.read(bytes);
                            DataBufferUtils.release(dataBuffer);
                            return new Object[]{fp.filename(), bytes};
                        }))
                        .filter(fileData -> ((String) fileData[0]).endsWith(".md"))
                        // 并发限制为 3，避免同时发起过多 LLM 调用
                        .flatMap(fileData -> {
                            String filename = (String) fileData[0];
                            byte[] bytes = (byte[]) fileData[1];
                            return wikiIngestService.ingestDocument(userId, filename, bytes)
                                    .map(doc -> {
                                        WikiUploadResponse resp = new WikiUploadResponse();
                                        resp.setDocId(doc.getId());
                                        resp.setFilename(doc.getFilename());
                                        resp.setStatus(doc.getStatus());
                                        resp.setMessage("error".equals(doc.getStatus())
                                                ? "文档处理失败: " + doc.getErrorMsg()
                                                : "摄取完成");
                                        return resp;
                                    })
                                    .onErrorResume(e -> {
                                        WikiUploadResponse resp = new WikiUploadResponse();
                                        resp.setFilename(filename);
                                        resp.setStatus("error");
                                        resp.setMessage("文档处理失败: " + SensitiveDataSanitizer.sanitize(e.getMessage()));
                                        return Mono.just(resp);
                                    });
                        }, 3)
                        .collectList()
                        .map(ResponseEntity::ok));
    }

    /**
     * 从知识库导入文档（仅接收 kbDocId，验权后直接从 kb_documents 读取正文）
     */
    @PostMapping("/import/{kbDocId}")
    public Mono<ResponseEntity<WikiUploadResponse>> importFromKb(@PathVariable UUID kbDocId) {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.fromCallable(() -> {
                    KbDocument kbDoc = kbDocumentMapper.selectById(kbDocId);
                    if (kbDoc == null) {
                        throw new NoSuchElementException("知识库文档不存在");
                    }
                    KnowledgeBase kb = knowledgeBaseMapper.selectById(kbDoc.getKbId());
                    if (kb == null || !userId.equals(kb.getUserId())) {
                        throw new AccessDeniedException("无权访问该知识库文档");
                    }
                    if (!"ready".equals(kbDoc.getStatus()) || kbDoc.getContent() == null || kbDoc.getContent().isBlank()) {
                        throw new IllegalArgumentException("文档尚未解析完成或正文为空");
                    }
                    return kbDoc;
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(kbDoc -> wikiIngestService.importFromKb(userId, kbDoc.getFilename(), kbDoc.getContent())))
                .map(doc -> {
                    WikiUploadResponse resp = new WikiUploadResponse();
                    resp.setDocId(doc.getId());
                    resp.setFilename(doc.getFilename());
                    resp.setStatus(doc.getStatus());
                    resp.setMessage("error".equals(doc.getStatus())
                            ? "导入失败: " + doc.getErrorMsg()
                            : "导入成功");
                    return ResponseEntity.ok(resp);
                });
    }

    /**
     * 获取 wiki 页面列表（从索引表）
     */
    @GetMapping("/pages")
    public Mono<ResponseEntity<List<WikiIndex>>> getPages(
            @RequestParam(required = false) String category) {
        return resolveCurrentUserId()
                .flatMap(userId -> wikiGraphService.getIndexEntries(userId, category))
                .map(ResponseEntity::ok);
    }

    /**
     * 获取用户的文档列表（含摄取失败的文档，供前端展示错误与重试）
     */
    @GetMapping("/documents")
    public Mono<ResponseEntity<List<Map<String, Object>>>> getDocuments(
            @RequestParam(required = false) String status) {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.fromCallable(() -> {
                    LambdaQueryWrapper<WikiDocument> wrapper =
                            new LambdaQueryWrapper<WikiDocument>()
                                    .eq(WikiDocument::getUserId, userId)
                                    .orderByDesc(WikiDocument::getCreatedAt);
                    // 默认只查失败的；status=all 返回全部
                    if (status == null || !"all".equals(status)) {
                        wrapper.eq(WikiDocument::getStatus, "error");
                    }
                    return wikiDocumentMapper.selectList(wrapper).stream()
                            .map(doc -> {
                                Map<String, Object> item = new LinkedHashMap<>();
                                item.put("docId", doc.getId());
                                item.put("filename", doc.getFilename());
                                item.put("status", doc.getStatus());
                                item.put("errorMsg", doc.getErrorMsg());
                                item.put("createdAt", doc.getCreatedAt());
                                return item;
                            })
                            .collect(Collectors.toList());
                }).subscribeOn(Schedulers.boundedElastic()))
                .map(ResponseEntity::ok);
    }

    /**
     * 读取 wiki 页面内容
     */
    @GetMapping("/page")
    public Mono<ResponseEntity<String>> getPage(@RequestParam String path) {
        return resolveCurrentUserId()
                .flatMap(userId -> wikiFileService.readPage(userId, path)
                        .map(ResponseEntity::ok)
                        .defaultIfEmpty(ResponseEntity.notFound().build())
                        .onErrorResume(SecurityException.class,
                                e -> Mono.error(new AccessDeniedException("非法页面路径"))));
    }

    /**
     * 获取图谱数据（实体 + 关系）
     */
    @GetMapping("/graph")
    public Mono<ResponseEntity<WikiGraphResponse>> getGraph() {
        return resolveCurrentUserId()
                .flatMap(wikiGraphService::getGraphData)
                .map(ResponseEntity::ok);
    }

    /**
     * 手动触发深度分析
     */
    @PostMapping("/analyze/{docId}")
    public Mono<ResponseEntity<WikiUploadResponse>> analyzeDocument(@PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> wikiIngestService.deepAnalyze(userId, docId))
                .map(doc -> {
                    WikiUploadResponse resp = new WikiUploadResponse();
                    resp.setDocId(doc.getId());
                    resp.setFilename(doc.getFilename());
                    resp.setStatus("analyzed");
                    resp.setMessage("深度分析完成");
                    return ResponseEntity.ok(resp);
                })
                .onErrorResume(e -> {
                    if (e instanceof AccessDeniedException
                            || e instanceof NoSuchElementException
                            || e instanceof ResponseStatusException) {
                        return Mono.error(e);
                    }
                    WikiUploadResponse resp = new WikiUploadResponse();
                    resp.setStatus("error");
                    resp.setMessage("分析失败: " + SensitiveDataSanitizer.sanitize(e.getMessage()));
                    return Mono.just(ResponseEntity.badRequest().body(resp));
                });
    }

    /**
     * Wiki 健康检查
     */
    @PostMapping("/lint")
    public Mono<ResponseEntity<WikiLlmService.LintResult>> lintWiki() {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.zip(
                        wikiGraphService.getIndexEntries(userId, null),
                        Mono.fromCallable(() -> wikiEntityMapper.selectList(
                                new LambdaQueryWrapper<WikiEntity>().eq(WikiEntity::getUserId, userId)))
                                .subscribeOn(Schedulers.boundedElastic())
                ).flatMap(tuple -> {
                    String pagesSummary = tuple.getT1().stream()
                            .map(p -> "- " + p.getTitle() + " (" + p.getCategory() + ")")
                            .collect(Collectors.joining("\n"));
                    String entitiesSummary = tuple.getT2().stream()
                            .map(e -> "- " + e.getName() + " (" + e.getType() + ")")
                            .collect(Collectors.joining("\n"));
                    return wikiLlmService.lintWiki(userId, pagesSummary, entitiesSummary);
                }))
                .map(ResponseEntity::ok);
    }

    /**
     * 删除 wiki 文档及相关内容
     */
    @DeleteMapping("/doc/{docId}")
    public Mono<ResponseEntity<Void>> deleteDocument(@PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> wikiIngestService.deleteDocument(userId, docId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    private Mono<UUID> resolveCurrentUserId() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(auth -> auth != null && auth.isAuthenticated() && auth.getPrincipal() != null)
                .mapNotNull(this::extractUuidPrincipal)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期")));
    }

    private UUID extractUuidPrincipal(Authentication authentication) {
        Object principal = authentication.getPrincipal();
        if (principal instanceof UUID uuid) {
            return uuid;
        }
        if (principal instanceof String text) {
            try {
                return UUID.fromString(text);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }
}
