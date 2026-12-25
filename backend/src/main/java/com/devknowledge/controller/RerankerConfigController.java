package com.devknowledge.controller;

import com.devknowledge.dto.RerankerConfigRequest;
import com.devknowledge.dto.RerankerConfigResponse;
import com.devknowledge.service.RerankerConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

/**
 * Reranker 配置管理接口
 * 复用 EmbeddingConfigController 的 URL 模式
 */
@RestController
@RequestMapping("/api/user")
@RequiredArgsConstructor
public class RerankerConfigController {

    private final RerankerConfigService rerankerConfigService;

    @GetMapping("/reranker-config")
    public Mono<ResponseEntity<RerankerConfigResponse>> getActive() {
        return resolveCurrentUserId()
                .flatMap(rerankerConfigService::getActiveConfigResponse)
                .map(ResponseEntity::ok)
                .defaultIfEmpty(ResponseEntity.ok().build());
    }

    @GetMapping("/reranker-configs")
    public Mono<ResponseEntity<List<RerankerConfigResponse>>> getAll() {
        return resolveCurrentUserId()
                .flatMap(rerankerConfigService::getAllConfigs)
                .map(ResponseEntity::ok);
    }

    @PutMapping("/reranker-config")
    public Mono<ResponseEntity<RerankerConfigResponse>> update(
            @Valid @RequestBody RerankerConfigRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> rerankerConfigService.updateConfig(userId, req))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/reranker-configs/{id}/activate")
    public Mono<ResponseEntity<Void>> activate(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> rerankerConfigService.switchConfig(userId, id))
                .then(Mono.just(ResponseEntity.ok().<Void>build()));
    }

    @DeleteMapping("/reranker-configs/{id}")
    public Mono<ResponseEntity<Void>> delete(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> rerankerConfigService.deleteConfig(userId, id))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    @PostMapping("/reranker-config/test")
    public Mono<ResponseEntity<RerankerConfigResponse.TestResult>> test() {
        return resolveCurrentUserId()
                .flatMap(rerankerConfigService::testConfig)
                .map(ResponseEntity::ok);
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
