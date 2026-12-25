package com.devknowledge.controller;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.KbCreateRequest;
import com.devknowledge.model.KbDocument;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.service.KbService;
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

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
public class KbController {

    private final KbService kbService;

    @PostMapping
    public Mono<ResponseEntity<KnowledgeBase>> createKb(@RequestBody KbCreateRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.createKb(userId, req))
                .map(ResponseEntity::ok);
    }

    @GetMapping
    public Mono<ResponseEntity<List<KnowledgeBase>>> getKbs() {
        return resolveCurrentUserId()
                .flatMap(kbService::getUserKbs)
                .map(ResponseEntity::ok);
    }

    @GetMapping("/{id}")
    public Mono<ResponseEntity<KnowledgeBase>> getKb(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.getKb(id, userId))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deleteKb(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.deleteKb(id, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    /**
     * 批量更新知识库排序（拖拽排序）
     */
    @PatchMapping("/reorder")
    public Mono<ResponseEntity<Void>> reorderKbs(@RequestBody Map<String, List<UUID>> body) {
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    List<UUID> orderedIds = body != null ? body.get("orderedIds") : null;
                    if (orderedIds == null || orderedIds.isEmpty()) {
                        return Mono.just(ResponseEntity.badRequest().<Void>build());
                    }
                    return kbService.reorderKbs(userId, orderedIds)
                            .then(Mono.just(ResponseEntity.noContent().<Void>build()));
                });
    }

    @PostMapping(value = "/{id}/documents", consumes = "multipart/form-data")
    public Mono<ResponseEntity<KbDocument>> uploadDocument(
            @PathVariable UUID id,
            @RequestPart("file") Mono<FilePart> file,
            @RequestParam(required = false) Integer minChunkSize,
            @RequestParam(required = false) Integer maxChunkSize) {
        return resolveCurrentUserId()
                // 先在 boundedElastic 验权，避免越权请求把大文件读入堆内存
                .flatMap(userId -> Mono.fromRunnable(() -> kbService.requireKbOwnership(id, userId))
                        .subscribeOn(Schedulers.boundedElastic())
                        .then(file)
                        .flatMap(fp -> DataBufferUtils.join(fp.content())
                                .map(dataBuffer -> {
                                    byte[] bytes = new byte[dataBuffer.readableByteCount()];
                                    dataBuffer.read(bytes);
                                    DataBufferUtils.release(dataBuffer);
                                    return bytes;
                                })
                                .flatMap(bytes -> kbService.uploadDocument(
                                        userId, id, fp.filename(), bytes.length, bytes, minChunkSize, maxChunkSize))))
                .map(ResponseEntity::ok);
    }

    @PostMapping(value = "/{id}/documents/batch", consumes = "multipart/form-data")
    public Mono<ResponseEntity<List<KbDocument>>> batchUpload(
            @PathVariable UUID id,
            @RequestPart("files") Flux<FilePart> files,
            @RequestParam(required = false) Integer minChunkSize,
            @RequestParam(required = false) Integer maxChunkSize) {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.fromRunnable(() -> kbService.requireKbOwnership(id, userId))
                        .subscribeOn(Schedulers.boundedElastic())
                        .thenMany(files.take(10))
                        .flatMap(fp -> DataBufferUtils.join(fp.content())
                                .map(dataBuffer -> {
                                    byte[] bytes = new byte[dataBuffer.readableByteCount()];
                                    dataBuffer.read(bytes);
                                    DataBufferUtils.release(dataBuffer);
                                    return bytes;
                                })
                                .flatMap(bytes -> kbService.uploadDocument(
                                        userId, id, fp.filename(), bytes.length, bytes, minChunkSize, maxChunkSize)))
                        .collectList())
                .map(ResponseEntity::ok);
    }

    @GetMapping("/{id}/documents")
    public Mono<ResponseEntity<List<KbDocument>>> getDocuments(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.getDocuments(userId, id))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/documents/{docId}")
    public Mono<ResponseEntity<Void>> deleteDocument(@PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.deleteDocument(docId, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    /**
     * 重试文档解析
     * 解析失败后，根据文档 ID 重新触发解析（复用已存储的原始文件）
     */
    @PostMapping("/documents/{docId}/retry")
    public Mono<ResponseEntity<KbDocument>> retryDocument(@PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.retryDocument(docId, userId))
                .map(ResponseEntity::ok)
                .onErrorResume(e -> {
                    if (e instanceof AccessDeniedException
                            || e instanceof NoSuchElementException
                            || e instanceof ResponseStatusException) {
                        return Mono.error(e);
                    }
                    return Mono.just(ResponseEntity.badRequest().build());
                });
    }

    @GetMapping("/{id}/search")
    public Mono<ResponseEntity<List<KbDocument>>> searchKb(
            @PathVariable UUID id,
            @RequestParam("q") String query) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.searchKb(userId, id, query))
                .map(ResponseEntity::ok);
    }

    /**
     * BM25 关键词检索
     * 使用 Jieba 分词 + PostgreSQL tsvector 实现中文全文检索
     */
    @GetMapping("/{id}/search/bm25")
    public Mono<ResponseEntity<List<KbChunkSearchResult>>> searchByBm25(
            @PathVariable UUID id,
            @RequestParam("q") String query,
            @RequestParam(defaultValue = "10") int topK) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.searchByBm25(userId, id, query, topK))
                .map(ResponseEntity::ok);
    }

    /**
     * 重建 BM25 索引（维护接口）
     * 用 Jieba 统一重建全部 chunk 的 tsv，修复存量数据与新入库数据分词方案不一致的问题
     */
    @PostMapping("/{id}/reindex-bm25")
    public Mono<ResponseEntity<Map<String, Object>>> reindexBm25(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.reindexBm25(userId, id))
                .map(count -> ResponseEntity.ok(Map.<String, Object>of("reindexed", count)))
                .onErrorResume(e -> {
                    if (e instanceof AccessDeniedException
                            || e instanceof NoSuchElementException
                            || e instanceof ResponseStatusException) {
                        return Mono.error(e);
                    }
                    return Mono.just(ResponseEntity.badRequest().build());
                });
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
