package com.devknowledge.controller;

import com.devknowledge.dto.CreateSkillRequest;
import com.devknowledge.dto.ExtractSkillRequest;
import com.devknowledge.dto.SkillExportResponse;
import com.devknowledge.dto.SkillUpdateRequest;
import com.devknowledge.model.Skill;
import com.devknowledge.model.SkillSuggestion;
import com.devknowledge.service.SkillExtractionService;
import com.devknowledge.service.SkillService;
import com.devknowledge.service.SkillSuggestionService;
import com.devknowledge.service.ai.AiChunkType;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Skill REST API
 * 统一从 ReactiveSecurityContextHolder 读取 userId（未认证返回 401）；
 * SSE 提取在 boundedElastic 完成落库后先发 saved 事件再发 done 事件，彻底消除 fire-and-forget 竞态；
 * 支持 POST /api/skills 手工创建 Skill。
 */
@Slf4j
@RestController
@RequestMapping("/api/skills")
@RequiredArgsConstructor
public class SkillController {

    private final SkillService skillService;
    private final SkillExtractionService extractionService;
    private final SkillSuggestionService suggestionService;
    private final ObjectMapper objectMapper;

    // ==================== Skill 提取（SSE 流式） ====================

    /**
     * SSE 流式提取 Skill（落库完成后先发送 saved 事件，再发送 done 事件）
     */
    @PostMapping(value = "/extract", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> extract(@RequestBody ExtractSkillRequest req) {
        return resolveCurrentUserId()
                .flatMapMany(userId -> {
                    StringBuilder accumulated = new StringBuilder();
                    AtomicBoolean hasError = new AtomicBoolean(false);

                    return extractionService.extractSkill(userId, req)
                            .concatMap(chunk -> {
                                if (chunk.getType() == AiChunkType.TEXT) {
                                    if (chunk.getContent() != null) {
                                        accumulated.append(chunk.getContent());
                                    }
                                    return Flux.just(ServerSentEvent.<String>builder()
                                            .event("text")
                                            .data(chunk.getContent() != null ? chunk.getContent() : "")
                                            .build());
                                }
                                if (chunk.getType() == AiChunkType.ERROR) {
                                    hasError.set(true);
                                    return Flux.just(ServerSentEvent.<String>builder()
                                            .event("error")
                                            .data(chunk.getContent() != null ? chunk.getContent() : "提取失败")
                                            .build());
                                }
                                if (chunk.getType() == AiChunkType.DONE) {
                                    ServerSentEvent<String> doneEvent = ServerSentEvent.<String>builder()
                                            .event("done")
                                            .data("[DONE]")
                                            .build();
                                    if (hasError.get() || accumulated.isEmpty()) {
                                        return Flux.just(doneEvent);
                                    }
                                    return extractionService.parseAndSave(userId, accumulated.toString(), req)
                                            .flatMapMany(savedSkill -> Flux.just(
                                                    ServerSentEvent.<String>builder()
                                                            .event("saved")
                                                            .data(serializeSavedSkillSummary(savedSkill))
                                                            .build(),
                                                    doneEvent
                                            ))
                                            .switchIfEmpty(Flux.defer(() -> Flux.just(
                                                    ServerSentEvent.<String>builder()
                                                            .event("warning")
                                                            .data("未能将模型输出解析为结构化 Skill，请检查输出或手动创建")
                                                            .build(),
                                                    doneEvent
                                            )))
                                            .onErrorResume(e -> {
                                                log.warn("自动保存提取的 Skill 失败: {}", e.getMessage());
                                                return Flux.just(
                                                        ServerSentEvent.<String>builder()
                                                                .event("warning")
                                                                .data("自动保存 Skill 失败，请手动保存")
                                                                .build(),
                                                        doneEvent
                                                );
                                            });
                                }
                                return Flux.empty();
                            });
                });
    }

    // ==================== Skill CRUD ====================

    /**
     * 手工创建 Skill（含步骤校验与联动保存）
     */
    @PostMapping
    public Mono<ResponseEntity<Skill>> createSkill(@Valid @RequestBody CreateSkillRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> skillService.createManualSkill(userId, req))
                .map(created -> ResponseEntity.status(HttpStatus.CREATED).body(created));
    }

    /**
     * 获取用户的 Skill 列表（分页 + 过滤 + 完整 steps 列表）
     */
    @GetMapping
    public Mono<ResponseEntity<com.baomidou.mybatisplus.extension.plugins.pagination.Page<Skill>>> getSkills(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String keyword) {
        return resolveCurrentUserId()
                .flatMap(userId -> skillService.getUserSkills(userId, category, keyword, page, size))
                .map(ResponseEntity::ok);
    }

    /**
     * 获取 Skill 详情（含步骤）
     */
    @GetMapping("/{id}")
    public Mono<ResponseEntity<Skill>> getSkill(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> skillService.getSkillById(id, userId)
                        .map(ResponseEntity::ok)
                        .defaultIfEmpty(ResponseEntity.status(HttpStatus.NOT_FOUND).build()));
    }

    /**
     * 更新 Skill（含步骤替换）
     */
    @PutMapping("/{id}")
    public Mono<ResponseEntity<Skill>> updateSkill(
            @PathVariable UUID id,
            @RequestBody SkillUpdateRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> skillService.updateSkill(id, userId, req))
                .map(ResponseEntity::ok);
    }

    /**
     * 软删除 Skill
     */
    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> deleteSkill(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> skillService.deleteSkill(id, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    // ==================== 导出 ====================

    /**
     * 导出 Skill 为 Markdown（唯一安全导出入口，不提供带 URL query token 的下载入口）
     */
    @PostMapping("/{id}/export")
    public Mono<ResponseEntity<SkillExportResponse>> exportSkill(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> skillService.exportToMarkdown(id, userId))
                .map(content -> ResponseEntity.ok(new SkillExportResponse(content)));
    }

    // ==================== 推荐管理 ====================

    /**
     * 获取用户的推荐列表（pending 状态）
     */
    @GetMapping("/suggestions")
    public Mono<ResponseEntity<List<SkillSuggestion>>> getSuggestions() {
        return resolveCurrentUserId()
                .flatMap(suggestionService::getSuggestions)
                .map(ResponseEntity::ok);
    }

    /**
     * 刷新推荐（触发规则引擎重新生成，自动按模板名去重）
     */
    @PostMapping("/suggestions/refresh")
    public Mono<ResponseEntity<List<SkillSuggestion>>> refreshSuggestions() {
        return resolveCurrentUserId()
                .flatMap(suggestionService::generateSuggestions)
                .map(ResponseEntity::ok);
    }

    /**
     * 编辑推荐（采纳前修改内容）
     */
    @PutMapping("/suggestions/{id}")
    public Mono<ResponseEntity<SkillSuggestion>> updateSuggestion(
            @PathVariable UUID id,
            @RequestBody SkillSuggestion partial) {
        return resolveCurrentUserId()
                .flatMap(userId -> suggestionService.updateSuggestion(id, userId, partial))
                .map(ResponseEntity::ok);
    }

    /**
     * 采纳推荐 -> 转为正式 Skill
     */
    @PostMapping("/suggestions/{id}/accept")
    public Mono<ResponseEntity<Skill>> acceptSuggestion(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> suggestionService.acceptSuggestion(id, userId))
                .map(ResponseEntity::ok);
    }

    /**
     * 忽略推荐
     */
    @PostMapping("/suggestions/{id}/dismiss")
    public Mono<ResponseEntity<Void>> dismissSuggestion(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> suggestionService.dismissSuggestion(id, userId))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    // ==================== 工具方法 ====================

    private String serializeSavedSkillSummary(Skill savedSkill) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", savedSkill.getId());
        summary.put("skillId", savedSkill.getId());
        summary.put("name", savedSkill.getName());
        summary.put("category", savedSkill.getCategory());
        summary.put("stepCount", savedSkill.getSteps() != null ? savedSkill.getSteps().size() : 0);
        try {
            return objectMapper.writeValueAsString(summary);
        } catch (Exception e) {
            return "{\"skillId\":\"" + savedSkill.getId() + "\"}";
        }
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
