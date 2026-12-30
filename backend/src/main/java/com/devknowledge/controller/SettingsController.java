package com.devknowledge.controller;

import com.devknowledge.dto.AiConfigRequest;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.ProviderInfo;
import com.devknowledge.dto.RagMetricResponse;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.DemoService;
import jakarta.validation.Valid;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 设置相关接口
 * 统一从 ReactiveSecurityContextHolder 提取已认证 userId（未认证返回 401）；
 * /api/providers 保持公开访问。
 */
@RestController
@RequestMapping("/api")
public class SettingsController {

    private static final int MAX_AI_CONFIG_TEST_PER_MINUTE = 15;
    private static final Duration AI_CONFIG_TEST_RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final AiConfigService aiConfigService;
    private final DemoService demoService;
    private final IpRateLimiter ipRateLimiter;

    /** 保留 2 参构造以兼容既有 Controller 单元测试 */
    public SettingsController(AiConfigService aiConfigService, DemoService demoService) {
        this(aiConfigService, demoService, null);
    }

    @Autowired
    public SettingsController(
            AiConfigService aiConfigService,
            DemoService demoService,
            @Autowired(required = false) IpRateLimiter ipRateLimiter) {
        this.aiConfigService = aiConfigService;
        this.demoService = demoService;
        this.ipRateLimiter = ipRateLimiter;
    }

    // ==================== AI 配置 ====================

    /**
     * 获取当前激活的 AI 配置（API Key 脱敏返回）
     */
    @GetMapping("/user/ai-config")
    public Mono<ResponseEntity<AiConfigResponse>> getActiveAiConfig() {
        return resolveCurrentUserId()
                .flatMap(userId -> aiConfigService.getActiveConfig(userId)
                        .map(ResponseEntity::ok)
                        .defaultIfEmpty(ResponseEntity.ok().build()));
    }

    /**
     * 获取用户所有 AI 配置列表
     */
    @GetMapping("/user/ai-configs")
    public Mono<ResponseEntity<List<AiConfigResponse>>> getAllConfigs() {
        return resolveCurrentUserId()
                .flatMap(aiConfigService::getAllConfigs)
                .map(ResponseEntity::ok);
    }

    /**
     * 创建或更新 AI 配置
     */
    @PutMapping("/user/ai-config")
    public Mono<ResponseEntity<AiConfigResponse>> updateAiConfig(@Valid @RequestBody AiConfigRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> aiConfigService.updateConfig(userId, req))
                .map(ResponseEntity::ok);
    }

    /**
     * 切换激活配置（可选指定切换至该配置下绑定的某个模型 ID）
     */
    @PostMapping("/user/ai-configs/{id}/activate")
    public Mono<ResponseEntity<Void>> switchConfig(
            @PathVariable UUID id,
            @RequestBody(required = false) ActivateAiConfigRequest body) {
        String targetModel = body != null ? body.getModel() : null;
        return resolveCurrentUserId()
                .flatMap(userId -> aiConfigService.switchConfig(userId, id, targetModel))
                .then(Mono.just(ResponseEntity.ok().<Void>build()));
    }

    /**
     * 删除指定配置
     */
    @DeleteMapping("/user/ai-configs/{id}")
    public Mono<ResponseEntity<Void>> deleteConfig(@PathVariable UUID id) {
        return resolveCurrentUserId()
                .flatMap(userId -> aiConfigService.deleteConfig(userId, id))
                .then(Mono.just(ResponseEntity.noContent().<Void>build()));
    }

    /** 保留单参重载以兼容既有单元测试直接调用 */
    public Mono<ResponseEntity<AiConfigResponse.TestResult>> testAiConfig(TestAiConfigRequest body) {
        return testAiConfig(null, body);
    }

    /**
     * 测试指定或当前激活 AI 配置的连通性，并探测上游是否返回 KV Cache 统计字段（接入每分钟 15 次限流防刷）
     */
    @PostMapping("/user/ai-config/test")
    public Mono<ResponseEntity<AiConfigResponse.TestResult>> testAiConfig(
            ServerWebExchange exchange,
            @RequestBody(required = false) TestAiConfigRequest body) {
        UUID configId = body != null ? body.getConfigId() : null;
        String model = body != null ? body.getModel() : null;
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    if (ipRateLimiter != null) {
                        ipRateLimiter.checkLimit(
                                "settings:ai-config-test",
                                exchange != null ? exchange.getRequest() : null,
                                MAX_AI_CONFIG_TEST_PER_MINUTE,
                                AI_CONFIG_TEST_RATE_LIMIT_WINDOW);
                    }
                    return aiConfigService.testConfig(userId, configId, model);
                })
                .map(ResponseEntity::ok);
    }

    // ==================== Token 消耗统计 ====================

    /**
     * 获取近 7 天 Token 消耗统计
     */
    @GetMapping("/user/token-usage")
    public Mono<ResponseEntity<List<AiConfigResponse.TokenUsage>>> getTokenUsage() {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.fromCallable(() -> demoService.getTokenUsage(userId))
                        .subscribeOn(Schedulers.boundedElastic()))
                .map(ResponseEntity::ok);
    }

    // ==================== RAG 指标统计 ====================

    /**
     * 获取近 7 天 RAG 检索指标
     */
    @GetMapping("/user/rag-metrics")
    public Mono<ResponseEntity<List<RagMetricResponse>>> getRagMetrics() {
        return resolveCurrentUserId()
                .flatMap(userId -> Mono.fromCallable(() -> demoService.getRagMetrics(userId))
                        .subscribeOn(Schedulers.boundedElastic()))
                .map(ResponseEntity::ok);
    }

    // ==================== 服务商列表（公开） ====================

    @GetMapping("/providers")
    public Mono<ResponseEntity<List<ProviderInfo>>> getProviders() {
        return Mono.just(ResponseEntity.ok(aiConfigService.getProviders()));
    }

    // ==================== 工具方法 ====================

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

    @Data
    public static class ActivateAiConfigRequest {
        private String model;
    }

    @Data
    public static class TestAiConfigRequest {
        private UUID configId;
        private String model;
    }
}
