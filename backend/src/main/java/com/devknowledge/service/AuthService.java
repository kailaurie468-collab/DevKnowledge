package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.AuthResponse;
import com.devknowledge.dto.LoginRequest;
import com.devknowledge.dto.RegisterRequest;
import com.devknowledge.dto.UserResponse;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.User;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.security.JwtTokenProvider;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final int MAX_IP_LENGTH = 64;

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final AdminAccessService adminAccessService;

    public Mono<AuthResponse> register(RegisterRequest req) {
        return register(req, null);
    }

    public Mono<AuthResponse> register(RegisterRequest req, String clientIp) {
        String normalizedIp = normalizeClientIp(clientIp);
        return Mono.fromCallable(() -> {
            // 检查邮箱是否已存在
            Long count = userMapper.selectCount(
                    new LambdaQueryWrapper<User>().eq(User::getEmail, req.getEmail()));
            if (count > 0) {
                throw new IllegalArgumentException("邮箱已被注册");
            }

            Instant now = Instant.now();
            User user = new User();
            user.setId(UUID.randomUUID());
            user.setEmail(req.getEmail());
            user.setPasswordHash(passwordEncoder.encode(req.getPassword()));
            user.setDisplayName(req.getDisplayName());
            user.setRegisterIp(normalizedIp);
            user.setLastLoginIp(normalizedIp);
            user.setLastLoginAt(now);
            user.setCreatedAt(now);
            user.setUpdatedAt(now);
            userMapper.insert(user);

            return buildAuthResponse(user);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<AuthResponse> login(LoginRequest req) {
        return login(req, null);
    }

    public Mono<AuthResponse> login(LoginRequest req, String clientIp) {
        String normalizedIp = normalizeClientIp(clientIp);
        return Mono.fromCallable(() -> {
            User user = userMapper.selectOne(
                    new LambdaQueryWrapper<User>().eq(User::getEmail, req.getEmail()));
            if (user == null || !passwordEncoder.matches(req.getPassword(), user.getPasswordHash())) {
                throw new IllegalArgumentException("邮箱或密码错误");
            }
            recordLoginMetadata(user.getId(), normalizedIp);
            return buildAuthResponse(user);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<AuthResponse> refresh(String refreshToken) {
        return refresh(refreshToken, null);
    }

    public Mono<AuthResponse> refresh(String refreshToken, String clientIp) {
        String normalizedIp = normalizeClientIp(clientIp);
        return Mono.fromCallable(() -> {
            // 仅接受 type=refresh 的刷新令牌，拒绝使用 access token 无限续期
            if (refreshToken == null || refreshToken.isBlank()
                    || !jwtTokenProvider.isRefreshToken(refreshToken)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Refresh token 无效或已过期");
            }
            UUID userId = jwtTokenProvider.getUserId(refreshToken);
            String email = jwtTokenProvider.getEmail(refreshToken);
            if (normalizedIp != null) {
                recordLoginMetadata(userId, normalizedIp);
            }
            return new AuthResponse(
                    jwtTokenProvider.generateAccessToken(userId, email),
                    jwtTokenProvider.generateRefreshToken(userId, email),
                    jwtTokenProvider.getAccessTokenExpiration()
            );
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<UserResponse> getProfile(UUID userId) {
        return getProfile(userId, null);
    }

    public Mono<UserResponse> getProfile(UUID userId, String clientIp) {
        String normalizedIp = normalizeClientIp(clientIp);
        return Mono.fromCallable(() -> {
            User user = userMapper.selectById(userId);
            if (user == null) {
                throw new NoSuchElementException("用户不存在");
            }
            boolean needsIpBackfill = normalizedIp != null
                    && (user.getLastLoginIp() == null || user.getLastLoginIp().isBlank());
            boolean needsLoginAtBackfill = user.getLastLoginAt() == null;
            UserResponse resp = new UserResponse();
            resp.setId(user.getId());
            resp.setEmail(user.getEmail());
            resp.setDisplayName(user.getDisplayName());
            // 邮箱白名单判定，前端据此渲染后台入口
            resp.setAdmin(adminAccessService.isAdminEmail(user.getEmail()));
            if (needsIpBackfill) {
                scheduleLastLoginIpBackfill(user.getId(), normalizedIp, needsLoginAtBackfill);
            }
            return resp;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void recordLoginMetadata(UUID userId, String normalizedIp) {
        if (userId == null) {
            return;
        }
        try {
            User patch = new User();
            patch.setId(userId);
            patch.setLastLoginAt(Instant.now());
            if (normalizedIp != null) {
                patch.setLastLoginIp(normalizedIp);
            }
            userMapper.updateById(patch);
        } catch (Exception ex) {
            // 登录/刷新 IP 记录失败不阻断认证主流程
            log.warn("更新用户最近登录 IP 失败: userId={}, err={}", userId, ex.getMessage());
        }
    }

    private void scheduleLastLoginIpBackfill(UUID userId, String normalizedIp, boolean backfillLoginAt) {
        Mono.fromRunnable(() -> {
                    User patch = new User();
                    patch.setId(userId);
                    patch.setLastLoginIp(normalizedIp);
                    if (backfillLoginAt) {
                        patch.setLastLoginAt(Instant.now());
                    }
                    userMapper.updateById(patch);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        ignored -> {},
                        ex -> log.warn("异步补录用户最近登录 IP 失败: userId={}, err={}", userId, ex.getMessage())
                );
    }

    private String normalizeClientIp(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return null;
        }
        String trimmed = clientIp.trim();
        if ("unknown".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed.length() > MAX_IP_LENGTH ? trimmed.substring(0, MAX_IP_LENGTH) : trimmed;
    }

    private AuthResponse buildAuthResponse(User user) {
        String accessToken = jwtTokenProvider.generateAccessToken(user.getId(), user.getEmail());
        String refreshToken = jwtTokenProvider.generateRefreshToken(user.getId(), user.getEmail());
        return new AuthResponse(accessToken, refreshToken, jwtTokenProvider.getAccessTokenExpiration());
    }
}
