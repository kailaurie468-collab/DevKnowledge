package com.devknowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.controller.AdminController;
import com.devknowledge.controller.AuthController;
import com.devknowledge.dto.AdminErrorResponse;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.ArchiveErrorRequest;
import com.devknowledge.dto.AuthResponse;
import com.devknowledge.dto.BatchArchiveErrorsRequest;
import com.devknowledge.dto.LoginRequest;
import com.devknowledge.dto.RegisterRequest;
import com.devknowledge.dto.UserResponse;
import com.devknowledge.mapper.AdminMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.ErrorReport;
import com.devknowledge.model.User;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.security.JwtTokenProvider;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Admin Operations - 错误归档筛选与用户客户端 IP 采集")
class AdminOpsArchiveAndIpTest {

    private static final String TEST_JWT_SECRET = "admin-ops-test-jwt-secret-key-at-least-32-bytes";

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, User.class);
        TableInfoHelper.initTableInfo(assistant, ErrorReport.class);
    }

    @Nested
    @DisplayName("Feature #3: 最近错误分页筛选、归档/恢复与批量归档")
    class ErrorArchivingTests {

        @Test
        @DisplayName("getErrorsPage 默认过滤 active、标准化 source 并转义关键词通配符")
        void getErrorsPageNormalizesFiltersAndEscapesKeyword() {
            AdminMapper mapper = mock(AdminMapper.class);
            AdminService service = new AdminService(mapper);

            AdminErrorResponse item = new AdminErrorResponse();
            item.setId(UUID.randomUUID());
            item.setSource("FRONTEND");
            item.setErrorSummary("TypeError: 100%_fail");
            item.setArchived(false);

            when(mapper.countErrorsFiltered("active", "FRONTEND", "TypeError", "%100\\%\\_fail%", "req-1"))
                    .thenReturn(25L);
            when(mapper.listErrorsFiltered("active", "FRONTEND", "TypeError", "%100\\%\\_fail%", "req-1", 10, 20))
                    .thenReturn(List.of(item));

            AdminPageResponse<AdminErrorResponse> page = service
                    .getErrorsPage(null, "frontend", " TypeError ", "100%_fail", " req-1 ", 99, 10)
                    .block(Duration.ofSeconds(2));

            assertThat(page).isNotNull();
            assertThat(page.getTotal()).isEqualTo(25L);
            assertThat(page.getTotalPages()).isEqualTo(3);
            assertThat(page.getPage()).isEqualTo(3);
            assertThat(page.isHasPrevious()).isTrue();
            assertThat(page.isHasNext()).isFalse();
            assertThat(page.getItems()).hasSize(1);
            assertThat(page.getItems().get(0).getArchived()).isFalse();
        }

        @Test
        @DisplayName("archiveError 单条归档与恢复时立即失效概览缓存，记录不存在返回空")
        void archiveAndRestoreEvictOverviewCache() {
            AdminMapper mapper = mock(AdminMapper.class);
            ReactiveCacheClient cacheClient = new ReactiveCacheClient(
                    (ReactiveStringRedisTemplate) null, new ObjectMapper().findAndRegisterModules());
            AdminService service = new AdminService(mapper, null, null, cacheClient);

            AdminMapper.TraceOverviewAggregate traceAgg = new AdminMapper.TraceOverviewAggregate();
            AdminMapper.OverviewCountsAggregate countsBefore = new AdminMapper.OverviewCountsAggregate();
            countsBefore.setErrorCount(5L);
            AdminMapper.OverviewCountsAggregate countsAfter = new AdminMapper.OverviewCountsAggregate();
            countsAfter.setErrorCount(4L);

            when(mapper.aggregateTraceOverview()).thenReturn(traceAgg);
            when(mapper.aggregateOverviewCounts()).thenReturn(countsBefore, countsAfter);

            // 首次读取写入 15s 缓存
            assertThat(service.getOverview().block().getErrorCount()).isEqualTo(5L);
            assertThat(service.getOverview().block().getErrorCount()).isEqualTo(5L);
            verify(mapper, times(1)).aggregateOverviewCounts();

            UUID errorId = UUID.randomUUID();
            UUID adminId = UUID.randomUUID();
            AdminErrorResponse archivedResp = new AdminErrorResponse();
            archivedResp.setId(errorId);
            archivedResp.setArchived(true);
            archivedResp.setArchivedBy(adminId);
            archivedResp.setArchiveNote("已修复");
            archivedResp.setArchivedAt(Instant.now());

            when(mapper.archiveErrorById(errorId.toString(), true, adminId.toString(), "已修复"))
                    .thenReturn(1);
            when(mapper.findErrorById(errorId.toString())).thenReturn(archivedResp);

            AdminErrorResponse result = service.archiveError(errorId, true, adminId, "  已修复  ")
                    .block(Duration.ofSeconds(2));

            assertThat(result).isNotNull();
            assertThat(result.getArchived()).isTrue();
            assertThat(result.getArchiveNote()).isEqualTo("已修复");

            // 归档后缓存已被失效，重新读取概览立即看到最新错误数 4
            assertThat(service.getOverview().block().getErrorCount()).isEqualTo(4L);
            verify(mapper, times(2)).aggregateOverviewCounts();

            // 恢复操作清空 note
            AdminErrorResponse restoredResp = new AdminErrorResponse();
            restoredResp.setId(errorId);
            restoredResp.setArchived(false);
            when(mapper.archiveErrorById(errorId.toString(), false, adminId.toString(), null))
                    .thenReturn(1);
            when(mapper.findErrorById(errorId.toString())).thenReturn(restoredResp);

            AdminErrorResponse restored = service.archiveError(errorId, false, adminId, "ignored-note")
                    .block(Duration.ofSeconds(2));
            assertThat(restored).isNotNull();
            assertThat(restored.getArchived()).isFalse();

            // 不存在的记录返回 empty
            UUID missingId = UUID.randomUUID();
            when(mapper.archiveErrorById(missingId.toString(), true, adminId.toString(), null))
                    .thenReturn(0);
            assertThat(service.archiveError(missingId, true, adminId, null).block()).isNull();
        }

        @Test
        @DisplayName("batchArchiveErrors 支持 ids / before+source，拒绝空条件并在命中时失效缓存")
        void batchArchiveValidatesInputAndEvictsCache() {
            AdminMapper mapper = mock(AdminMapper.class);
            ReactiveCacheClient cacheClient = mock(ReactiveCacheClient.class);
            when(cacheClient.evict("admin:overview:v1")).thenReturn(Mono.empty());
            AdminService service = new AdminService(mapper, null, null, cacheClient);
            UUID adminId = UUID.randomUUID();

            // 空条件直接拒绝
            BatchArchiveErrorsRequest emptyReq = new BatchArchiveErrorsRequest();
            assertThatThrownBy(() -> service.batchArchiveErrors(emptyReq, adminId).block())
                    .isInstanceOf(IllegalArgumentException.class);

            // 按 ids 批量归档并去重
            UUID id1 = UUID.randomUUID();
            UUID id2 = UUID.randomUUID();
            BatchArchiveErrorsRequest byIds = new BatchArchiveErrorsRequest();
            byIds.setIds(List.of(id1, id2, id1));
            byIds.setNote("批量清理");
            when(mapper.batchArchiveErrors(
                    eq(List.of(id1.toString(), id2.toString())),
                    isNull(),
                    isNull(),
                    eq(adminId.toString()),
                    eq("批量清理"))).thenReturn(2);

            Integer archivedByIds = service.batchArchiveErrors(byIds, adminId).block(Duration.ofSeconds(2));
            assertThat(archivedByIds).isEqualTo(2);
            verify(cacheClient, times(1)).evict("admin:overview:v1");

            // 按 before + source 归档且更新 0 条时不触发无效缓存淘汰
            Instant cutoff = Instant.parse("2026-12-20T00:00:00Z");
            BatchArchiveErrorsRequest byBefore = new BatchArchiveErrorsRequest();
            byBefore.setBefore(cutoff);
            byBefore.setSource("backend");
            when(mapper.batchArchiveErrors(isNull(), eq(cutoff), eq("BACKEND"), eq(adminId.toString()), isNull()))
                    .thenReturn(0);

            Integer archivedByBefore = service.batchArchiveErrors(byBefore, adminId).block(Duration.ofSeconds(2));
            assertThat(archivedByBefore).isEqualTo(0);
            verify(cacheClient, times(1)).evict("admin:overview:v1");
        }

        @Test
        @DisplayName("AdminController 鉴权守卫与错误分页/归档/批量归档路由契约")
        void adminControllerRoutesAndAuthorization() {
            AdminAccessService adminAccess = mock(AdminAccessService.class);
            AdminService adminService = mock(AdminService.class);
            UUID adminUserId = UUID.randomUUID();
            UUID errorId = UUID.randomUUID();

            when(adminAccess.isAdmin("Bearer admin-token")).thenReturn(true);
            when(adminAccess.isAdmin("Bearer user-token")).thenReturn(false);

            AdminErrorResponse sample = new AdminErrorResponse();
            sample.setId(errorId);
            sample.setSource("BACKEND");
            sample.setErrorSummary("NPE");
            sample.setArchived(true);
            sample.setArchiveNote("fixed");

            when(adminService.getErrorsPage("archived", "BACKEND", null, "NPE", null, 2, 15))
                    .thenReturn(Mono.just(new AdminPageResponse<>(List.of(sample), 2, 15, 20, 2, false, true)));
            when(adminService.archiveError(errorId, true, adminUserId, "fixed"))
                    .thenReturn(Mono.just(sample));
            when(adminService.batchArchiveErrors(any(BatchArchiveErrorsRequest.class), eq(adminUserId)))
                    .thenReturn(Mono.just(3));

            AdminController controller = new AdminController(adminAccess, adminService);
            WebTestClient client = WebTestClient.bindToController(controller)
                    .controllerAdvice(new GlobalExceptionHandler())
                    .webFilter((exchange, chain) -> {
                        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
                        if (authHeader == null) {
                            return chain.filter(exchange);
                        }
                        return chain.filter(exchange)
                                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                        new UsernamePasswordAuthenticationToken(
                                                adminUserId, null, Collections.emptyList())));
                    })
                    .build();

            // 未登录 -> 401
            client.get().uri("/api/admin/errors/page")
                    .exchange()
                    .expectStatus().isUnauthorized();

            // 非管理员 -> 403
            client.get().uri("/api/admin/errors/page")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer user-token")
                    .exchange()
                    .expectStatus().isForbidden();

            // 管理员分页查询 -> 200
            client.get().uri("/api/admin/errors/page?archived=archived&source=BACKEND&keyword=NPE&page=2&size=15")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.total").isEqualTo(20)
                    .jsonPath("$.items[0].archived").isEqualTo(true)
                    .jsonPath("$.items[0].archiveNote").isEqualTo("fixed");

            // 单条归档 -> 200
            ArchiveErrorRequest archiveReq = new ArchiveErrorRequest();
            archiveReq.setArchived(true);
            archiveReq.setNote("fixed");
            client.patch().uri("/api/admin/errors/" + errorId + "/archive")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(archiveReq)
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.archived").isEqualTo(true);

            // 非法 UUID -> 400
            client.patch().uri("/api/admin/errors/bad-uuid/archive")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(archiveReq)
                    .exchange()
                    .expectStatus().isBadRequest();

            // 批量归档 -> 200
            client.post().uri("/api/admin/errors/archive-batch")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("ids", List.of(errorId.toString())))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.archivedCount").isEqualTo(3);
        }
    }

    @Nested
    @DisplayName("Feature #6: IpRateLimiter 代理头优先级、清洗与动态配置")
    class ClientIpExtractionTests {

        @Test
        @DisplayName("开启信任代理头时按 CF-Connecting-IP → True-Client-IP → X-Forwarded-For → X-Real-IP → RemoteAddress 优先提取")
        void headerPriorityOrderWhenTrusted() {
            IpRateLimiter limiter = new IpRateLimiter(Clock.systemUTC(), true);

            MockServerHttpRequest withCf = MockServerHttpRequest.get("/api/auth/login")
                    .header("CF-Connecting-IP", "198.51.100.1")
                    .header("True-Client-IP", "198.51.100.2")
                    .header("X-Forwarded-For", "198.51.100.3, 10.0.0.1")
                    .header("X-Real-IP", "198.51.100.4")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 1234))
                    .build();
            assertThat(limiter.extractClientIp(withCf)).isEqualTo("198.51.100.1");

            MockServerHttpRequest withTrueClient = MockServerHttpRequest.get("/api/auth/login")
                    .header("True-Client-IP", "[2001:db8::2]:8443")
                    .header("X-Forwarded-For", "198.51.100.3")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 1234))
                    .build();
            assertThat(limiter.extractClientIp(withTrueClient)).isEqualTo("2001:db8::2");

            MockServerHttpRequest withXff = MockServerHttpRequest.get("/api/auth/login")
                    .header("X-Forwarded-For", "203.0.113.9:54321, 10.0.0.1")
                    .header("X-Real-IP", "198.51.100.4")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 1234))
                    .build();
            assertThat(limiter.extractClientIp(withXff)).isEqualTo("203.0.113.9");

            MockServerHttpRequest withRealIp = MockServerHttpRequest.get("/api/auth/login")
                    .header("X-Real-IP", "203.0.113.77")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 1234))
                    .build();
            assertThat(limiter.extractClientIp(withRealIp)).isEqualTo("203.0.113.77");
        }

        @Test
        @DisplayName("拒绝非法注入代理头并截断超长 IP 至 64 字符以内")
        void sanitizesMaliciousHeadersAndTruncatesOverlongIp() {
            IpRateLimiter limiter = new IpRateLimiter(Clock.systemUTC(), true);

            MockServerHttpRequest malicious = MockServerHttpRequest.get("/api/auth/login")
                    .header("CF-Connecting-IP", "1.2.3.4; DROP TABLE users")
                    .header("True-Client-IP", "<script>alert(1)</script>")
                    .header("X-Forwarded-For", "unknown, 203.0.113.88")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 1234))
                    .build();
            assertThat(limiter.extractClientIp(malicious)).isEqualTo("203.0.113.88");

            String overlongIpv6 = "2001:0db8:0000:0000:0000:0000:0000:0001:aaaa:bbbb:cccc:dddd:eeee:ffff:1111";
            assertThat(overlongIpv6.length()).isGreaterThan(64);
            MockServerHttpRequest longReq = MockServerHttpRequest.get("/api/auth/login")
                    .header("CF-Connecting-IP", overlongIpv6)
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 1234))
                    .build();
            String extracted = limiter.extractClientIp(longReq);
            assertThat(extracted).hasSize(64).isEqualTo(overlongIpv6.substring(0, 64));
        }

        @Test
        @DisplayName("注入 RuntimeConfigReader 后可运行期热切换 security.trust_forwarded_headers")
        void runtimeConfigReaderDynamicallyControlsTrustFlag() {
            AtomicBoolean dynamicTrust = new AtomicBoolean(false);
            RuntimeConfigReader reader = new RuntimeConfigReader() {
                @Override
                public boolean getBoolean(String key, boolean defaultValue) {
                    return "security.trust_forwarded_headers".equals(key) ? dynamicTrust.get() : defaultValue;
                }

                @Override
                public int getInt(String key, int defaultValue) {
                    return defaultValue;
                }

                @Override
                public long getLong(String key, long defaultValue) {
                    return defaultValue;
                }

                @Override
                public double getDouble(String key, double defaultValue) {
                    return defaultValue;
                }

                @Override
                public String getString(String key, String defaultValue) {
                    return defaultValue;
                }

                @Override
                public void registerListener(String prefix, Runnable onChange) {
                }
            };

            IpRateLimiter limiter = new IpRateLimiter(Clock.systemUTC(), false);
            limiter.setRuntimeConfigReader(reader);

            MockServerHttpRequest req = MockServerHttpRequest.get("/api/auth/login")
                    .header("CF-Connecting-IP", "203.0.113.50")
                    .remoteAddress(new InetSocketAddress("127.0.0.1", 9999))
                    .build();

            assertThat(limiter.extractClientIp(req)).isEqualTo("127.0.0.1");

            dynamicTrust.set(true);
            assertThat(limiter.extractClientIp(req)).isEqualTo("203.0.113.50");
        }
    }

    @Nested
    @DisplayName("Feature #6: AuthService & AuthController 记录注册/登录/刷新与补录 IP")
    class AuthClientIpRecordingTests {

        @Test
        @DisplayName("register / login / refresh 持久化客户端 IP，getProfile 仅在 lastLoginIp 为空时异步补录")
        void authServicePersistsAndBackfillsClientIp() {
            UserMapper userMapper = mock(UserMapper.class);
            PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
            JwtTokenProvider jwtProvider = new JwtTokenProvider(TEST_JWT_SECRET, 3_600_000L, 604_800_000L);
            AdminAccessService adminAccess = new AdminAccessService(jwtProvider, "");
            AuthService authService = new AuthService(userMapper, passwordEncoder, jwtProvider, adminAccess);

            // 1. Register writes registerIp, lastLoginIp, lastLoginAt
            when(userMapper.selectCount(any())).thenReturn(0L);
            when(passwordEncoder.encode("secret123")).thenReturn("hashed");
            RegisterRequest regReq = new RegisterRequest();
            regReq.setEmail("newuser@example.com");
            regReq.setPassword("secret123");
            regReq.setDisplayName("New User");

            AuthResponse regResp = authService.register(regReq, "203.0.113.11").block(Duration.ofSeconds(2));
            assertThat(regResp).isNotNull();

            ArgumentCaptor<User> insertedCaptor = ArgumentCaptor.forClass(User.class);
            verify(userMapper).insert(insertedCaptor.capture());
            User inserted = insertedCaptor.getValue();
            assertThat(inserted.getRegisterIp()).isEqualTo("203.0.113.11");
            assertThat(inserted.getLastLoginIp()).isEqualTo("203.0.113.11");
            assertThat(inserted.getLastLoginAt()).isNotNull();

            // 2. Login updates lastLoginIp & lastLoginAt
            UUID existingUserId = inserted.getId();
            when(userMapper.selectOne(any())).thenReturn(inserted);
            when(passwordEncoder.matches("secret123", "hashed")).thenReturn(true);
            LoginRequest loginReq = new LoginRequest();
            loginReq.setEmail("newuser@example.com");
            loginReq.setPassword("secret123");

            authService.login(loginReq, "198.51.100.42").block(Duration.ofSeconds(2));

            ArgumentCaptor<User> loginUpdateCaptor = ArgumentCaptor.forClass(User.class);
            verify(userMapper, times(1)).updateById(loginUpdateCaptor.capture());
            assertThat(loginUpdateCaptor.getValue().getId()).isEqualTo(existingUserId);
            assertThat(loginUpdateCaptor.getValue().getLastLoginIp()).isEqualTo("198.51.100.42");
            assertThat(loginUpdateCaptor.getValue().getLastLoginAt()).isNotNull();

            // 3. Refresh updates lastLoginIp & lastLoginAt
            String refreshToken = jwtProvider.generateRefreshToken(existingUserId, "newuser@example.com");
            authService.refresh(refreshToken, "198.51.100.99").block(Duration.ofSeconds(2));

            ArgumentCaptor<User> refreshCaptor = ArgumentCaptor.forClass(User.class);
            verify(userMapper, times(2)).updateById(refreshCaptor.capture());
            assertThat(refreshCaptor.getAllValues().get(1).getLastLoginIp()).isEqualTo("198.51.100.99");

            // 4. getProfile: already has lastLoginIp -> no backfill write
            inserted.setLastLoginIp("198.51.100.99");
            when(userMapper.selectById(existingUserId)).thenReturn(inserted);
            UserResponse profile1 = authService.getProfile(existingUserId, "203.0.113.200")
                    .block(Duration.ofSeconds(2));
            assertThat(profile1).isNotNull();
            verify(userMapper, times(2)).updateById(any(User.class));

            // 5. getProfile: lastLoginIp is null -> async backfill triggers once
            User legacyUser = new User();
            UUID legacyId = UUID.randomUUID();
            legacyUser.setId(legacyId);
            legacyUser.setEmail("legacy@example.com");
            legacyUser.setDisplayName("Legacy");
            legacyUser.setLastLoginIp(null);
            legacyUser.setLastLoginAt(null);
            when(userMapper.selectById(legacyId)).thenReturn(legacyUser);

            UserResponse profile2 = authService.getProfile(legacyId, "203.0.113.201")
                    .block(Duration.ofSeconds(2));
            assertThat(profile2).isNotNull();
            assertThat(profile2.getEmail()).isEqualTo("legacy@example.com");

            ArgumentCaptor<User> backfillCaptor = ArgumentCaptor.forClass(User.class);
            verify(userMapper, timeout(2000).times(3)).updateById(backfillCaptor.capture());
            User backfilled = backfillCaptor.getAllValues().get(2);
            assertThat(backfilled.getId()).isEqualTo(legacyId);
            assertThat(backfilled.getLastLoginIp()).isEqualTo("203.0.113.201");
            assertThat(backfilled.getLastLoginAt()).isNotNull();
        }

        @Test
        @DisplayName("AuthController 提取 CF-Connecting-IP 并传递给 AuthService 的 register/login/refresh/getProfile")
        void authControllerForwardsExtractedClientIp() {
            AuthService authService = mock(AuthService.class);
            IpRateLimiter limiter = new IpRateLimiter(Clock.systemUTC(), true);
            AuthController controller = new AuthController(authService, limiter);

            UUID userId = UUID.randomUUID();
            AuthResponse tokenResp = new AuthResponse("a", "r", 3600L);
            UserResponse profileResp = new UserResponse();
            profileResp.setId(userId);
            profileResp.setEmail("u@example.com");

            when(authService.register(any(RegisterRequest.class), eq("203.0.113.66")))
                    .thenReturn(Mono.just(tokenResp));
            when(authService.login(any(LoginRequest.class), eq("203.0.113.66")))
                    .thenReturn(Mono.just(tokenResp));
            when(authService.refresh(eq("rt-token"), eq("203.0.113.66")))
                    .thenReturn(Mono.just(tokenResp));
            when(authService.getProfile(eq(userId), eq("203.0.113.66")))
                    .thenReturn(Mono.just(profileResp));

            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/api/auth/login")
                            .header("CF-Connecting-IP", "203.0.113.66")
                            .remoteAddress(new InetSocketAddress("10.0.0.1", 4321))
                            .build());

            RegisterRequest regReq = new RegisterRequest();
            regReq.setEmail("u@example.com");
            regReq.setPassword("secret123");
            regReq.setDisplayName("U");
            assertThat(controller.register(exchange, regReq).block().getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(authService).register(regReq, "203.0.113.66");

            LoginRequest loginReq = new LoginRequest();
            loginReq.setEmail("u@example.com");
            loginReq.setPassword("secret123");
            assertThat(controller.login(exchange, loginReq).block().getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(authService).login(loginReq, "203.0.113.66");

            assertThat(controller.refresh(exchange, Map.of("refreshToken", "rt-token")).block().getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            verify(authService).refresh("rt-token", "203.0.113.66");

            UsernamePasswordAuthenticationToken auth =
                    new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList());
            ResponseEntity<UserResponse> profileEntity = controller.getProfile(exchange)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block();
            assertThat(profileEntity).isNotNull();
            assertThat(profileEntity.getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(authService).getProfile(userId, "203.0.113.66");
            verify(authService, never()).getProfile(userId);
        }
    }
}
