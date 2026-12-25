package com.devknowledge.controller;

import com.devknowledge.dto.ActivityRequest;
import com.devknowledge.model.UserActivity;
import com.devknowledge.service.ActivityService;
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
 * 用户行为记录 REST API
 * 为推荐引擎提供数据采集入口
 */
@RestController
@RequestMapping("/api/activities")
@RequiredArgsConstructor
public class ActivityController {

    private final ActivityService activityService;

    /**
     * 记录用户行为
     * 内置 5 分钟去重，异步写入不阻塞主流程
     */
    @PostMapping
    public Mono<ResponseEntity<Void>> recordActivity(@RequestBody ActivityRequest req) {
        return resolveCurrentUserId()
                .flatMap(userId -> activityService.recordActivity(userId, req))
                .then(Mono.just(ResponseEntity.ok().<Void>build()));
    }

    /**
     * 分页查询用户行为记录（按时间倒序）
     */
    @GetMapping
    public Mono<ResponseEntity<List<UserActivity>>> getActivities(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return resolveCurrentUserId()
                .flatMap(userId -> activityService.getUserActivities(userId, page, size))
                .map(ResponseEntity::ok);
    }

    /**
     * 清理过期行为记录
     *
     * @param keepDays 保留天数（默认 90）
     * @return 删除的记录数
     */
    @DeleteMapping("/cleanup")
    public Mono<ResponseEntity<Integer>> cleanup(@RequestParam(defaultValue = "90") int keepDays) {
        return resolveCurrentUserId()
                .flatMap(userId -> activityService.cleanup(userId, keepDays))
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
