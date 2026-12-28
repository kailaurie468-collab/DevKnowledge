package com.devknowledge.controller;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.dto.KbCreateRequest;
import com.devknowledge.model.KbDocument;
import com.devknowledge.model.KbSection;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.service.KbService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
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

    /**
     * 更新知识库锁定的 Embedding 模型（事务内原子刷新 version_hash）
     */
    @PatchMapping("/{id}/embedding-model")
    public Mono<ResponseEntity<KnowledgeBase>> updateEmbeddingModel(
            @PathVariable UUID id,
            @RequestBody Map<String, String> body) {
        String model = body != null ? body.get("embeddingModel") : null;
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.updateKbEmbeddingModel(userId, id, model))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deleteKb(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.deleteKb(id, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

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

    /**
     * 获取文档 AST 目录树（验权 kbId + 校验 docId 归属）
     */
    @GetMapping("/{kbId}/docs/{docId}/toc")
    public Mono<ResponseEntity<List<Map<String, Object>>>> getDocumentToc(
            @PathVariable UUID kbId,
            @PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.getDocumentToc(userId, kbId, docId))
                .map(ResponseEntity::ok);
    }

    /**
     * 按 AST 目录节点获取完整父章节内容（验权 kbId + 校验 docId 归属）
     */
    @GetMapping("/{kbId}/sections/{docId}/{nodeId}")
    public Mono<ResponseEntity<KbSection>> getDocumentSection(
            @PathVariable UUID kbId,
            @PathVariable UUID docId,
            @PathVariable String nodeId) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.getDocumentSection(userId, kbId, docId, nodeId))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/documents/{docId}")
    public Mono<ResponseEntity<Void>> deleteDocument(@PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.deleteDocument(docId, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    @PostMapping("/documents/{docId}/retry")
    public Mono<ResponseEntity<KbDocument>> retryDocument(@PathVariable UUID docId) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.retryDocument(docId, userId))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/{id}/search")
    public Mono<ResponseEntity<List<KbDocument>>> searchKb(
            @PathVariable UUID id,
            @RequestParam("q") String query) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.searchKb(userId, id, query))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/{id}/search/bm25")
    public Mono<ResponseEntity<List<KbChunkSearchResult>>> searchByBm25(
            @PathVariable UUID id,
            @RequestParam("q") String query,
            @RequestParam(defaultValue = "10") int topK) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.searchByBm25(userId, id, query, topK))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/{id}/reindex-bm25")
    public Mono<ResponseEntity<Map<String, Object>>> reindexBm25(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> kbService.reindexBm25(userId, id))
                .map(count -> ResponseEntity.ok(Map.<String, Object>of("reindexed", count)));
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
