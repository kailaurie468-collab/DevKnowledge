package com.devknowledge.controller;

import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.EmbeddingConfigRequest;
import com.devknowledge.dto.EmbeddingConfigResponse;
import com.devknowledge.service.EmbeddingConfigService;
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

@RestController
@RequestMapping("/api/user")
@RequiredArgsConstructor
public class EmbeddingConfigController {

    private final EmbeddingConfigService embeddingConfigService;

    @GetMapping("/embedding-config")
    public Mono<ResponseEntity<EmbeddingConfigResponse>> getActive() {
        return resolveCurrentUserId()
                .flatMap(embeddingConfigService::getActiveConfigResponse)
                .map(ResponseEntity::ok)
                .defaultIfEmpty(ResponseEntity.ok().build());
    }

    @GetMapping("/embedding-configs")
    public Mono<ResponseEntity<List<EmbeddingConfigResponse>>> getAll() {
        return resolveCurrentUserId()
                .flatMap(embeddingConfigService::getAllConfigs)
                .map(ResponseEntity::ok);
    }

    @PutMapping("/embedding-config")
    public Mono<ResponseEntity<EmbeddingConfigResponse>> update(
            @Valid @RequestBody EmbeddingConfigRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> embeddingConfigService.updateConfig(userId, req))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/embedding-configs/{id}/activate")
    public Mono<ResponseEntity<Void>> activate(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> embeddingConfigService.switchConfig(userId, id))
                .then(Mono.just(ResponseEntity.ok().<Void>build()));
    }

    @DeleteMapping("/embedding-configs/{id}")
    public Mono<ResponseEntity<Void>> delete(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> embeddingConfigService.deleteConfig(userId, id))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    @PostMapping("/embedding-config/test")
    public Mono<ResponseEntity<EmbeddingConfigResponse.TestResult>> test() {
        return resolveCurrentUserId()
                .flatMap(embeddingConfigService::testConfig)
                .map(ResponseEntity::ok);
    }

    @GetMapping("/embedding-usage")
    public Mono<ResponseEntity<List<AiConfigResponse.TokenUsage>>> getUsage() {
        return resolveCurrentUserId()
                .flatMap(embeddingConfigService::getEmbeddingUsage)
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
