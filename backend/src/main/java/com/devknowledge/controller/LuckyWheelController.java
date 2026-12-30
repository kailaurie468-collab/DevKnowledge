package com.devknowledge.controller;

import com.devknowledge.dto.LuckyWheelDtos.AdminFulfillSpinRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminImportKeyPoolRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminImportKeyPoolResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelPrizeRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelPrizeResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinPageResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinResponse;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelSpinResponse;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelStatusResponse;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.devknowledge.service.wheel.LuckyWheelService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;

/**
 * 新人幸运大转盘用户端与管理端接口：
 * <ul>
 *     <li>用户接口（JWT 认证）：{@code GET /api/lucky-wheel/status}、{@code POST /api/lucky-wheel/spin}</li>
 *     <li>管理接口（JWT + {@link AdminAccessService} 邮箱白名单强校验）：奖项 CRUD、Key 池导入、中奖记录与信封发奖</li>
 * </ul>
 */
@RestController
public class LuckyWheelController {

    private static final String CONFIG_TRUST_FORWARDED_HEADERS = "security.trust_forwarded_headers";

    private final LuckyWheelService luckyWheelService;
    private final AdminAccessService adminAccessService;
    private final RuntimeConfigReader runtimeConfigReader;
    private volatile IpRateLimiter ipRateLimiter;

    @Autowired
    public LuckyWheelController(
            LuckyWheelService luckyWheelService,
            AdminAccessService adminAccessService,
            @Autowired(required = false) RuntimeConfigReader runtimeConfigReader) {
        this.luckyWheelService = luckyWheelService;
        this.adminAccessService = adminAccessService;
        this.runtimeConfigReader = runtimeConfigReader;
    }

    /**
     * 可选注入 IpRateLimiter 统一复用客户端 IP 提取与代理头清洗逻辑（保留原构造器兼容单测）。
     */
    @Autowired(required = false)
    public void setIpRateLimiter(IpRateLimiter ipRateLimiter) {
        this.ipRateLimiter = ipRateLimiter;
    }

    // =========================================================================
    // 用户端端点
    // =========================================================================

    /** 查询当前用户参与资格、展示奖品与已抽奖结果 */
    @GetMapping("/api/lucky-wheel/status")
    public Mono<ResponseEntity<LuckyWheelStatusResponse>> getStatus() {
        return resolveCurrentUserId()
                .flatMap(luckyWheelService::getStatus)
                .map(ResponseEntity::ok);
    }

    /** 执行一次大转盘抽奖（每用户限抽 1 次） */
    @PostMapping("/api/lucky-wheel/spin")
    public Mono<ResponseEntity<LuckyWheelSpinResponse>> spin(ServerWebExchange exchange) {
        String clientIp = extractClientIp(exchange != null ? exchange.getRequest() : null);
        return resolveCurrentUserId()
                .flatMap(userId -> luckyWheelService.spin(userId, clientIp))
                .map(ResponseEntity::ok);
    }

    // =========================================================================
    // 管理后台端点（全部经 AdminAccessService 校验管理员身份）
    // =========================================================================

    @GetMapping("/api/admin/lucky-wheel/prizes")
    public Mono<ResponseEntity<List<AdminLuckyWheelPrizeResponse>>> listAdminPrizes(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return requireAdmin(authorization)
                .flatMap(ignored -> luckyWheelService.listAdminPrizes())
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/admin/lucky-wheel/prizes")
    public Mono<ResponseEntity<AdminLuckyWheelPrizeResponse>> createPrize(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody AdminLuckyWheelPrizeRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> luckyWheelService.createPrize(request))
                .map(created -> ResponseEntity.status(HttpStatus.CREATED).body(created));
    }

    @PutMapping("/api/admin/lucky-wheel/prizes/{id}")
    public Mono<ResponseEntity<AdminLuckyWheelPrizeResponse>> updatePrize(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @Valid @RequestBody AdminLuckyWheelPrizeRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> luckyWheelService.updatePrize(id, request))
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/api/admin/lucky-wheel/prizes/{id}")
    public Mono<ResponseEntity<Void>> deletePrize(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        return requireAdmin(authorization)
                .flatMap(ignored -> luckyWheelService.deletePrize(id))
                .map(deleted -> deleted
                        ? ResponseEntity.noContent().<Void>build()
                        : ResponseEntity.status(HttpStatus.NOT_FOUND).<Void>build());
    }

    @PostMapping("/api/admin/lucky-wheel/prizes/{id}/keys")
    public Mono<ResponseEntity<AdminImportKeyPoolResponse>> importKeys(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @Valid @RequestBody AdminImportKeyPoolRequest request) {
        return requireAdmin(authorization)
                .flatMap(ignored -> luckyWheelService.importKeyPool(id, request))
                .map(ResponseEntity::ok);
    }

    @GetMapping("/api/admin/lucky-wheel/spins")
    public Mono<ResponseEntity<AdminLuckyWheelSpinPageResponse>> listAdminSpins(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "ALL") String fulfillmentStatus,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return requireAdmin(authorization)
                .flatMap(ignored -> luckyWheelService.listAdminSpins(fulfillmentStatus, page, size))
                .map(ResponseEntity::ok);
    }

    @PostMapping("/api/admin/lucky-wheel/spins/{id}/fulfill")
    public Mono<ResponseEntity<AdminLuckyWheelSpinResponse>> fulfillSpin(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @Valid @RequestBody AdminFulfillSpinRequest request) {
        return requireAdmin(authorization)
                .flatMap(adminId -> luckyWheelService.fulfillSpin(adminId, id, request))
                .map(ResponseEntity::ok);
    }

    // =========================================================================
    // 鉴权与安全客户端 IP 提取（独立实现，不耦合 IpRateLimiter）
    // =========================================================================

    private Mono<UUID> requireAdmin(String authorization) {
        return resolveCurrentUserId()
                .flatMap(userId -> {
                    if (!adminAccessService.isAdmin(authorization)) {
                        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理员权限"));
                    }
                    return Mono.just(userId);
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

    /**
     * 安全提取并清洗客户端 IP：优先委托 {@link IpRateLimiter#extractClientIp(ServerHttpRequest)}，
     * 兜底逻辑默认不信任代理转发头（仅当显式配置 {@code security.trust_forwarded_headers=true} 时读取），
     * 并严格校验 IPv4（含 '.'）或 IPv6（含 ':'）格式，拒绝非法伪造串。
     */
    String extractClientIp(ServerHttpRequest request) {
        if (request == null) {
            return "unknown";
        }
        IpRateLimiter limiter = this.ipRateLimiter;
        if (limiter != null) {
            return limiter.extractClientIp(request);
        }

        boolean trustForwarded = runtimeConfigReader != null
                && runtimeConfigReader.getBoolean(CONFIG_TRUST_FORWARDED_HEADERS, false);

        if (trustForwarded) {
            String cfIp = sanitizeIpCandidate(request.getHeaders().getFirst("CF-Connecting-IP"));
            if (cfIp != null) {
                return cfIp;
            }
            String trueClientIp = sanitizeIpCandidate(request.getHeaders().getFirst("True-Client-IP"));
            if (trueClientIp != null) {
                return trueClientIp;
            }
            String xff = request.getHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                for (String hop : xff.split(",")) {
                    String candidate = sanitizeIpCandidate(hop);
                    if (candidate != null) {
                        return candidate;
                    }
                }
            }
            String realIp = sanitizeIpCandidate(request.getHeaders().getFirst("X-Real-IP"));
            if (realIp != null) {
                return realIp;
            }
        }

        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        String host = remoteAddress.getAddress() != null
                ? remoteAddress.getAddress().getHostAddress()
                : remoteAddress.getHostString();
        String sanitized = sanitizeIpCandidate(host);
        return sanitized != null ? sanitized : "unknown";
    }

    static String sanitizeIpCandidate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String candidate = raw.trim();
        if (candidate.length() >= 2 && candidate.startsWith("\"") && candidate.endsWith("\"")) {
            candidate = candidate.substring(1, candidate.length() - 1).trim();
        }
        // 剥离可能的 IPv6 方括号或 IPv4:port 形式
        if (candidate.startsWith("[")) {
            int close = candidate.indexOf(']');
            if (close <= 1) {
                return null;
            }
            candidate = candidate.substring(1, close).trim();
        } else if (candidate.indexOf('.') >= 0) {
            int firstColon = candidate.indexOf(':');
            if (firstColon > 0 && firstColon == candidate.lastIndexOf(':')) {
                candidate = candidate.substring(0, firstColon).trim();
            }
        }
        int zoneIdx = candidate.indexOf('%');
        if (zoneIdx > 0) {
            candidate = candidate.substring(0, zoneIdx);
        }
        if (candidate.isEmpty()) {
            return null;
        }
        boolean hasDot = false;
        boolean hasColon = false;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean valid = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == '.'
                    || c == ':';
            if (!valid) {
                return null;
            }
            if (c == '.') {
                hasDot = true;
            } else if (c == ':') {
                hasColon = true;
            }
        }
        // 必须包含 '.'（IPv4）或 ':'（IPv6），拒绝 "deadbeef" 等无分隔符非法串
        if (!hasDot && !hasColon) {
            return null;
        }
        // 纯 IPv4（含 '.' 且不含 ':'）禁止出现十六进制字母
        if (hasDot && !hasColon) {
            for (int i = 0; i < candidate.length(); i++) {
                char c = candidate.charAt(i);
                if (!((c >= '0' && c <= '9') || c == '.')) {
                    return null;
                }
            }
        }
        return candidate.length() > 64 ? candidate.substring(0, 64) : candidate;
    }
}
