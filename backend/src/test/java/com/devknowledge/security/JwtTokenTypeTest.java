package com.devknowledge.security;

import com.devknowledge.controller.AuthController;
import com.devknowledge.dto.AuthResponse;
import com.devknowledge.dto.UserResponse;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.service.AuthService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("JWT 双令牌类型校验、过滤器去重与刷新安全测试")
class JwtTokenTypeTest {

    private static final String TEST_SECRET = "test-jwt-secret-key-at-least-32-bytes-long-for-hs256";
    private JwtTokenProvider tokenProvider;
    private UUID userId;

    @BeforeEach
    void setUp() {
        tokenProvider = new JwtTokenProvider(TEST_SECRET, 3_600_000L, 604_800_000L);
        userId = UUID.randomUUID();
    }

    @Nested
    @DisplayName("JwtTokenProvider 密钥与令牌类型")
    class TokenProviderTests {

        @Test
        @DisplayName("jwt.secret 为空或长度不足 32 字节时启动快速失败")
        void rejectWeakOrEmptySecret() {
            assertThatThrownBy(() -> new JwtTokenProvider(null, 1000, 2000))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new JwtTokenProvider("   ", 1000, 2000))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new JwtTokenProvider("too-short-secret", 1000, 2000))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("Access Token 携带 type=access 且不被误判为 Refresh Token")
        void accessTokenHasAccessType() {
            String token = tokenProvider.generateAccessToken(userId, "alice@example.com");

            assertThat(tokenProvider.validateToken(token)).isTrue();
            assertThat(tokenProvider.getTokenType(token)).isEqualTo("access");
            assertThat(tokenProvider.isAccessToken(token)).isTrue();
            assertThat(tokenProvider.isRefreshToken(token)).isFalse();
            assertThat(tokenProvider.getUserId(token)).isEqualTo(userId);
            assertThat(tokenProvider.getEmail(token)).isEqualTo("alice@example.com");
        }

        @Test
        @DisplayName("Refresh Token 携带 type=refresh 且不被误判为 Access Token")
        void refreshTokenHasRefreshType() {
            String token = tokenProvider.generateRefreshToken(userId, "alice@example.com");

            assertThat(tokenProvider.validateToken(token)).isTrue();
            assertThat(tokenProvider.getTokenType(token)).isEqualTo("refresh");
            assertThat(tokenProvider.isRefreshToken(token)).isTrue();
            assertThat(tokenProvider.isAccessToken(token)).isFalse();
        }

        @Test
        @DisplayName("缺少 type 声明的旧版令牌既不视为 access 也不视为 refresh（fail-closed）")
        void legacyTokenWithoutTypeRejected() {
            String legacyToken = Jwts.builder()
                    .subject(userId.toString())
                    .claim("email", "alice@example.com")
                    .issuedAt(new Date())
                    .expiration(new Date(System.currentTimeMillis() + 60_000L))
                    .signWith(Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8)))
                    .compact();

            assertThat(tokenProvider.getTokenType(legacyToken)).isNull();
            assertThat(tokenProvider.isAccessToken(legacyToken)).isFalse();
            assertThat(tokenProvider.isRefreshToken(legacyToken)).isFalse();
        }

        @Test
        @DisplayName("非法、篡改或已过期令牌均返回 false")
        void invalidOrExpiredTokenReturnsFalse() {
            JwtTokenProvider expiredProvider = new JwtTokenProvider(TEST_SECRET, -1000L, -1000L);
            String expiredAccess = expiredProvider.generateAccessToken(userId, "alice@example.com");

            assertThat(tokenProvider.isAccessToken(expiredAccess)).isFalse();
            assertThat(tokenProvider.isRefreshToken(expiredAccess)).isFalse();
            assertThat(tokenProvider.isAccessToken("invalid.jwt.token")).isFalse();
            assertThat(tokenProvider.isRefreshToken(null)).isFalse();
            assertThat(tokenProvider.isAccessToken("   ")).isFalse();
        }
    }

    @Nested
    @DisplayName("JwtAuthenticationFilter 鉴权与防重复注册")
    class AuthenticationFilterTests {

        @Test
        @DisplayName("JwtAuthenticationFilter 未标注 @Component，防止 WebFlux 全局链重复执行两次")
        void filterNotAnnotatedWithComponent() {
            assertThat(JwtAuthenticationFilter.class.isAnnotationPresent(Component.class)).isFalse();
        }

        @Test
        @DisplayName("携带 Access Token 时注入安全上下文与 userId 属性")
        void authenticateAccessToken() {
            JwtAuthenticationFilter filter = new JwtAuthenticationFilter(tokenProvider);
            String accessToken = tokenProvider.generateAccessToken(userId, "alice@example.com");

            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.get("/api/user/profile")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken));

            AtomicReference<Authentication> capturedAuth = new AtomicReference<>();
            filter.filter(exchange, ex -> ReactiveSecurityContextHolder.getContext()
                    .doOnNext(ctx -> capturedAuth.set(ctx.getAuthentication()))
                    .then()).block();

            assertThat(capturedAuth.get()).isNotNull();
            assertThat(capturedAuth.get().getPrincipal()).isEqualTo(userId);
            assertThat((String) exchange.getAttribute("userId")).isEqualTo(userId.toString());
        }

        @Test
        @DisplayName("携带 Refresh Token 访问业务接口时拒绝写入安全上下文")
        void rejectRefreshTokenInAuthenticationFilter() {
            JwtAuthenticationFilter filter = new JwtAuthenticationFilter(tokenProvider);
            String refreshToken = tokenProvider.generateRefreshToken(userId, "alice@example.com");

            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.get("/api/user/profile")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + refreshToken));

            AtomicReference<Authentication> capturedAuth = new AtomicReference<>();
            filter.filter(exchange, ex -> ReactiveSecurityContextHolder.getContext()
                    .doOnNext(ctx -> capturedAuth.set(ctx.getAuthentication()))
                    .then()).block();

            assertThat(capturedAuth.get()).isNull();
            assertThat((Object) exchange.getAttribute("userId")).isNull();
        }
    }

    @Nested
    @DisplayName("AuthService.refresh 与 AuthController 安全上下文鉴权")
    class RefreshAndProfileSecurityTests {

        @Test
        @DisplayName("使用 Refresh Token 刷新成功并签发双新令牌")
        void refreshSucceedsWithRefreshToken() {
            AuthService authService = new AuthService(
                    mock(UserMapper.class),
                    mock(PasswordEncoder.class),
                    tokenProvider,
                    new AdminAccessService(tokenProvider, ""));

            String refreshToken = tokenProvider.generateRefreshToken(userId, "alice@example.com");
            AuthResponse response = authService.refresh(refreshToken).block();

            assertThat(response).isNotNull();
            assertThat(tokenProvider.isAccessToken(response.getAccessToken())).isTrue();
            assertThat(tokenProvider.isRefreshToken(response.getRefreshToken())).isTrue();
        }

        @Test
        @DisplayName("使用 Access Token 调用 refresh 返回 401 UNAUTHORIZED")
        void refreshRejectsAccessTokenWith401() {
            AuthService authService = new AuthService(
                    mock(UserMapper.class),
                    mock(PasswordEncoder.class),
                    tokenProvider,
                    new AdminAccessService(tokenProvider, ""));

            String accessToken = tokenProvider.generateAccessToken(userId, "alice@example.com");

            assertThatThrownBy(() -> authService.refresh(accessToken).block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.UNAUTHORIZED));
        }

        @Test
        @DisplayName("AuthController.getProfile 从安全上下文获取 userId，未登录返回 401")
        void profileReadsFromSecurityContextAndReturns401WhenAnonymous() {
            AuthService authService = mock(AuthService.class);
            UserResponse mockProfile = new UserResponse();
            mockProfile.setId(userId);
            mockProfile.setEmail("alice@example.com");
            when(authService.getProfile(userId)).thenReturn(Mono.just(mockProfile));

            AuthController controller = new AuthController(authService);

            // 未登录调用 -> 401
            assertThatThrownBy(() -> controller.getProfile().block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.UNAUTHORIZED));

            // 已认证调用 -> 200
            UsernamePasswordAuthenticationToken auth =
                    new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList());
            ResponseEntity<UserResponse> response = controller.getProfile()
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block();

            assertThat(response).isNotNull();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().getId()).isEqualTo(userId);
        }
    }
}
