package com.devknowledge.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Wiki 知识图谱 REST 控制器（P2-T04 PG 单主知识库派生视图）
 */
@RestController
@RequestMapping("/api/wiki")
@RequiredArgsConstructor
public class WikiController {

    private static final String UPLOAD_DEPRECATED_MESSAGE =
            "独立文件直传已停用（HTTP 410）：Wiki 已升级为知识库派生视图，请先在知识库（/api/kb）上传文档就绪后，调用 POST /api/wiki/compile/{kbDocId} 显式触发编译。";

    private final WikiIngestService wikiIngestService;
    private final WikiFileService wikiFileService;
    private final WikiGraphService wikiGraphService;
    private final WikiLlmService wikiLlmService;
    private final WikiEntityMapper wikiEntityMapper;
    private final WikiDocumentMapper wikiDocumentMapper;
    private final KbDocumentMapper kbDocumentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    /**
     * 独立二进制单文件上传已停用：返回 410 Gone，引导先入知识库再显式编译
     */
    @PostMapping(value = "/upload")
    public Mono<ResponseEntity<WikiUploadResponse>> uploadDocument() {
        return resolveCurrentUserId()
                .map(userId -> {
                    WikiUploadResponse resp = new WikiUploadResponse();
                    resp.setStatus("deprecated");
                    resp.setMessage(UPLOAD_DEPRECATED_MESSAGE);
                    return ResponseEntity.status(HttpStatus.GONE).body(resp);
                });
    }

    /**
     * 独立目录批量上传已停用：返回 410 Gone
     */
    @PostMapping(value = "/upload-vault")
    public Mono<ResponseEntity<List<WikiUploadResponse>>> uploadVault() {
        return resolveCurrentUserId()
                .map(userId -> {
                    WikiUploadResponse resp = new WikiUploadResponse();
                    resp.setStatus("deprecated");
                    resp.setMessage(UPLOAD_DEPRECATED_MESSAGE);
                    return ResponseEntity.status(HttpStatus.GONE).body(List.of(resp));
                });
    }

    /**
     * 预估编译知识库文档所需的 Token 预算（零 LLM 调用，避免 BYOK 静默扣费）
     */
    @GetMapping("/compile/{kbDocId}/estimate")
    public Mono<ResponseEntity<WikiUploadResponse>> estimateCompileFromKb(@PathVariable UUID kbDocId) {
        return resolveCurrentUserId()
                .flatMap(userId -> loadOwnedReadyKbDoc(userId, kbDocId)
                        .map(kbDoc -> {
                            int estimated = wikiIngestService.estimateCompileTokens(kbDoc);
                            WikiUploadResponse resp = new WikiUploadResponse();
                            resp.setKbDocId(kbDoc.getId());
                            resp.setFilename(kbDoc.getFilename());
                            resp.setStatus("estimated");
                            resp.setEstimatedTokens(estimated);
                            resp.setMessage("预计消耗约 " + estimated + " Tokens，确认后将执行 LLM 知识图谱编译");
                            return ResponseEntity.ok(resp);
                        }));
    }

    /**
     * 显式将知识库已就绪文档编译入 PG 单主 Wiki（支持 dryRun=true 仅返回预估 Token 不扣费；保留 import / import-from-kb 兼容别名）
     */
    @PostMapping({"/compile/{kbDocId}", "/import/{kbDocId}", "/import-from-kb/{kbDocId}"})
    public Mono<ResponseEntity<WikiUploadResponse>> compileFromKb(
            @PathVariable UUID kbDocId,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun) {
        return resolveCurrentUserId()
                .flatMap(userId -> loadOwnedReadyKbDoc(userId, kbDocId)
                        .flatMap(kbDoc -> {
                            int estimated = wikiIngestService.estimateCompileTokens(kbDoc);
                            if (dryRun) {
                                WikiUploadResponse preview = new WikiUploadResponse();
                                preview.setKbDocId(kbDoc.getId());
                                preview.setFilename(kbDoc.getFilename());
                                preview.setStatus("estimated");
                                preview.setEstimatedTokens(estimated);
                                preview.setMessage("预计消耗约 " + estimated + " Tokens（dryRun 预览未扣费）");
                                return Mono.just(ResponseEntity.ok(preview));
                            }
                            return wikiIngestService.compileFromKbDocument(userId, kbDoc)
                                    .map(outcome -> {
                                        WikiDocument doc = outcome.document();
                                        WikiUploadResponse resp = new WikiUploadResponse();
                                        resp.setDocId(doc.getId());
                                        resp.setKbDocId(kbDoc.getId());
                                        resp.setFilename(doc.getFilename());
                                        resp.setStatus(doc.getStatus());
                                        resp.setEstimatedTokens(outcome.estimatedTokens());
                                        resp.setEntityCount(outcome.entityCount());
                                        resp.setRelationCount(outcome.relationCount());
                                        resp.setMessage("error".equals(doc.getStatus())
                                                ? "编译失败: " + doc.getErrorMsg()
                                                : String.format("已编译入 Wiki（%d 个实体，%d 条关系，预估 %d Tokens）",
                                                        outcome.entityCount(), outcome.relationCount(), outcome.estimatedTokens()));
                                        return ResponseEntity.ok(resp);
                                    });
                        }));
    }

    private Mono<KbDocument> loadOwnedReadyKbDoc(UUID userId, UUID kbDocId) {
        return Mono.fromCallable(() -> {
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
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取 Wiki 页面列表（从 PG 融合 wiki_index 与 wiki_entities 的 versionTag / status / stale，严格只显不藏）
     */
    @GetMapping("/pages")
    public Mono<ResponseEntity<List<Map<String, Object>>>> getPages(
            @RequestParam(required = false) String category) {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.zip(
                        wikiGraphService.getIndexEntries(userId, category),
                        Mono.fromCallable(() -> wikiEntityMapper.selectList(
                                new QueryWrapper<WikiEntity>()
                                        .select("id", "user_id", "name", "type", "description", "page_path",
                                                "doc_id", "version_tag", "status", "stale", "created_at", "updated_at")
                                        .lambda()
                                        .eq(WikiEntity::getUserId, userId)))
                                .subscribeOn(Schedulers.boundedElastic())
                ).map(tuple -> mergeIndexWithEntityMeta(tuple.getT1(), tuple.getT2())))
                .map(ResponseEntity::ok);
    }

    private List<Map<String, Object>> mergeIndexWithEntityMeta(List<WikiIndex> indices, List<WikiEntity> entities) {
        Map<String, WikiEntity> entityByPath = new HashMap<>();
        if (entities != null) {
            for (WikiEntity e : entities) {
                if (e != null && e.getPagePath() != null && !e.getPagePath().isBlank()) {
                    entityByPath.putIfAbsent(e.getPagePath(), e);
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> coveredPaths = new HashSet<>();
        if (indices != null) {
            for (WikiIndex idx : indices) {
                if (idx == null) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", idx.getId());
                item.put("userId", idx.getUserId());
                item.put("pagePath", idx.getPagePath());
                item.put("title", idx.getTitle());
                item.put("category", idx.getCategory());
                item.put("tags", idx.getTags() != null ? idx.getTags() : new String[0]);
                item.put("summary", idx.getSummary());
                item.put("docIds", idx.getDocIds() != null ? idx.getDocIds() : new UUID[0]);
                item.put("updatedAt", idx.getUpdatedAt());

                WikiEntity matched = idx.getPagePath() != null ? entityByPath.get(idx.getPagePath()) : null;
                if (matched != null) {
                    item.put("versionTag", matched.getVersionTag());
                    item.put("status", matched.getStatus() != null ? matched.getStatus() : "active");
                    item.put("stale", Boolean.TRUE.equals(matched.getStale()));
                    coveredPaths.add(idx.getPagePath());
                }
                out.add(item);
            }
        }
        // 补齐已落库 wiki_entities 但可能尚无 wiki_index 行的实体（严格只显不藏，包括 deprecated / conflicting / stale）
        if (entities != null) {
            for (WikiEntity e : entities) {
                if (e == null || e.getPagePath() == null || coveredPaths.contains(e.getPagePath())) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", e.getId());
                item.put("userId", e.getUserId());
                item.put("pagePath", e.getPagePath());
                item.put("title", e.getName());
                item.put("category", "entity");
                item.put("tags", e.getType() != null ? new String[]{e.getType()} : new String[0]);
                item.put("summary", e.getDescription());
                item.put("docIds", e.getDocId() != null ? new UUID[]{e.getDocId()} : new UUID[0]);
                item.put("updatedAt", e.getUpdatedAt() != null ? e.getUpdatedAt() : e.getCreatedAt());
                item.put("versionTag", e.getVersionTag());
                item.put("status", e.getStatus() != null ? e.getStatus() : "active");
                item.put("stale", Boolean.TRUE.equals(e.getStale()));
                out.add(item);
            }
        }
        return out;
    }

    /**
     * 获取用户的编译任务记录（含失败记录）
     */
    @GetMapping("/documents")
    public Mono<ResponseEntity<List<Map<String, Object>>>> getDocuments(
            @RequestParam(required = false) String status) {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.fromCallable(() -> {
                    LambdaQueryWrapper<WikiDocument> wrapper =
                            new QueryWrapper<WikiDocument>()
                                    .select("id", "filename", "status", "error_msg", "created_at")
                                    .lambda()
                                    .eq(WikiDocument::getUserId, userId)
                                    .orderByDesc(WikiDocument::getCreatedAt);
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
     * 从 PG 单主读取 Wiki 概念页面正文（旧存量 compiled_content 为空时懒回读一次旧 vault 镜像）
     */
    @GetMapping("/page")
    public Mono<ResponseEntity<String>> getPage(@RequestParam String path) {
        return resolveCurrentUserId()
                .flatMap(userId -> wikiIngestService.readCompiledPage(userId, path)
                        .map(ResponseEntity::ok)
                        .defaultIfEmpty(ResponseEntity.notFound().build())
                        .onErrorResume(SecurityException.class,
                                e -> Mono.error(new AccessDeniedException("非法页面路径"))));
    }

    /**
     * 只读导出单篇 Wiki 概念页为 Markdown 文件（从 PG 单主读取，零磁盘副作用）
     */
    @GetMapping("/export")
    public Mono<ResponseEntity<byte[]>> exportMarkdown(@RequestParam String path) {
        return resolveCurrentUserId()
                .flatMap(userId -> wikiIngestService.readCompiledPage(userId, path)
                        .map(md -> {
                            String filename = path.contains("/")
                                    ? path.substring(path.lastIndexOf('/') + 1)
                                    : path;
                            if (!filename.endsWith(".md")) {
                                filename = filename + ".md";
                            }
                            return ResponseEntity.ok()
                                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                                    .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
                                    .body(md.getBytes(StandardCharsets.UTF_8));
                        })
                        .defaultIfEmpty(ResponseEntity.notFound().build())
                        .onErrorResume(SecurityException.class,
                                e -> Mono.error(new AccessDeniedException("非法页面路径"))));
    }

    @GetMapping("/graph")
    public Mono<ResponseEntity<WikiGraphResponse>> getGraph() {
        return resolveCurrentUserId()
                .flatMap(wikiGraphService::getGraphData)
                .map(ResponseEntity::ok);
    }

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

    @PostMapping("/lint")
    public Mono<ResponseEntity<WikiLlmService.LintResult>> lintWiki() {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.zip(
                        wikiGraphService.getIndexEntries(userId, null),
                        Mono.fromCallable(() -> wikiEntityMapper.selectList(
                                new QueryWrapper<WikiEntity>()
                                        .select("id", "name", "type", "status", "stale")
                                        .lambda()
                                        .eq(WikiEntity::getUserId, userId)))
                                .subscribeOn(Schedulers.boundedElastic())
                ).flatMap(tuple -> {
                    String pagesSummary = tuple.getT1().stream()
                            .map(p -> "- " + p.getTitle() + " (" + p.getCategory() + ")")
                            .collect(Collectors.joining("\n"));
                    String entitiesSummary = tuple.getT2().stream()
                            .map(e -> "- " + e.getName() + " (" + e.getType()
                                    + ", status=" + (e.getStatus() != null ? e.getStatus() : "active")
                                    + (Boolean.TRUE.equals(e.getStale()) ? ", stale=true" : "") + ")")
                            .collect(Collectors.joining("\n"));
                    return wikiLlmService.lintWiki(userId, pagesSummary, entitiesSummary);
                }))
                .map(ResponseEntity::ok);
    }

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
