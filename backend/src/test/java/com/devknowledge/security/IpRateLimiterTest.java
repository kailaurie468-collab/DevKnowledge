package com.devknowledge.security;

import com.devknowledge.controller.FeedbackController;
import com.devknowledge.controller.KnowledgeController;
import com.devknowledge.controller.TelemetryController;
import com.devknowledge.dto.ClientErrorReportRequest;
import com.devknowledge.dto.FeedbackRequest;
import com.devknowledge.service.KnowledgeService;
import com.devknowledge.service.RequestObservabilityService;
import com.devknowledge.service.WebSearchService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("IpRateLimiter - IP 滑动窗口限流器与公开接口保护")
class IpRateLimiterTest {

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @Nested
    @DisplayName("滑动窗口核心逻辑")
    class SlidingWindowBehavior {

        @Test
        @DisplayName("窗口内允许不超过上限的请求，超限返回 false 并抛出 429")
        void enforceMaxRequestsWithinWindow() {
            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            IpRateLimiter limiter = new IpRateLimiter(clock, false);
            Duration window = Duration.ofMinutes(1);

            assertThat(limiter.tryAcquire("web-search", "10.0.0.1", 3, window)).isTrue();
            assertThat(limiter.tryAcquire("web-search", "10.0.0.1", 3, window)).isTrue();
            assertThat(limiter.tryAcquire("web-search", "10.0.0.1", 3, window)).isTrue();
            assertThat(limiter.tryAcquire("web-search", "10.0.0.1", 3, window)).isFalse();

            MockServerHttpRequest req = MockServerHttpRequest.get("/api/links/web-search")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 54321))
                    .build();
            assertThatThrownBy(() -> limiter.checkLimit("web-search", req, 3, window))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        }

        @Test
        @DisplayName("滑动窗口随时间推进逐条释放最早配额")
        void slidingWindowGraduallyReleasesOldestEntries() {
            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            IpRateLimiter limiter = new IpRateLimiter(clock, false);
            Duration window = Duration.ofSeconds(10);

            assertThat(limiter.tryAcquire("bucket", "1.2.3.4", 2, window)).isTrue(); // t=0s
            clock.advance(Duration.ofSeconds(4));
            assertThat(limiter.tryAcquire("bucket", "1.2.3.4", 2, window)).isTrue(); // t=4s
            clock.advance(Duration.ofSeconds(4));
            assertThat(limiter.tryAcquire("bucket", "1.2.3.4", 2, window)).isFalse(); // t=8s, 仍有2条在窗口内

            // 推进至 t=10s，t=0s 的记录过期释放 1 个名额
            clock.advance(Duration.ofSeconds(2));
            assertThat(limiter.tryAcquire("bucket", "1.2.3.4", 2, window)).isTrue(); // t=10s
            assertThat(limiter.tryAcquire("bucket", "1.2.3.4", 2, window)).isFalse(); // t=10s, 已满(t=4s, t=10s)
        }

        @Test
        @DisplayName("不同 IP 与不同业务桶之间完全隔离")
        void isolateByIpAndBucket() {
            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            IpRateLimiter limiter = new IpRateLimiter(clock, false);
            Duration window = Duration.ofMinutes(1);

            assertThat(limiter.tryAcquire("bucket-a", "1.1.1.1", 1, window)).isTrue();
            assertThat(limiter.tryAcquire("bucket-a", "1.1.1.1", 1, window)).isFalse();
            assertThat(limiter.tryAcquire("bucket-a", "2.2.2.2", 1, window)).isTrue();
            assertThat(limiter.tryAcquire("bucket-b", "1.1.1.1", 1, window)).isTrue();
        }
    }

    @Nested
    @DisplayName("客户端 IP 提取防伪造")
    class ClientIpExtraction {

        @Test
        @DisplayName("默认不信任 X-Forwarded-For，防止攻击者伪造请求头绕过限流")
        void ignoreSpoofedForwardedHeaderByDefault() {
            IpRateLimiter limiter = new IpRateLimiter(Clock.systemUTC(), false);
            MockServerHttpRequest req = MockServerHttpRequest.get("/api/feedback")
                    .header("X-Forwarded-For", "8.8.8.8")
                    .header("X-Real-IP", "9.9.9.9")
                    .remoteAddress(new InetSocketAddress("198.51.100.20", 12345))
                    .build();

            assertThat(limiter.extractClientIp(req)).isEqualTo("198.51.100.20");
        }

        @Test
        @DisplayName("显式开启 trustForwardedHeaders 时才读取 X-Forwarded-For 首跳 IP")
        void respectForwardedHeaderWhenExplicitlyEnabled() {
            IpRateLimiter limiter = new IpRateLimiter(Clock.systemUTC(), true);
            MockServerHttpRequest req = MockServerHttpRequest.get("/api/feedback")
                    .header("X-Forwarded-For", "203.0.113.5, 10.0.0.1")
                    .remoteAddress(new InetSocketAddress("10.0.0.1", 12345))
                    .build();

            assertThat(limiter.extractClientIp(req)).isEqualTo("203.0.113.5");
        }
    }

    @Nested
    @DisplayName("公开接口限流与参数清洗集成验证")
    class PublicControllerProtection {

        @Test
        @DisplayName("KnowledgeController 联网搜索超限返回 429 并拒绝空查询")
        void webSearchRateLimitedAndValidated() {
            KnowledgeService knowledgeService = mock(KnowledgeService.class);
            WebSearchService webSearchService = mock(WebSearchService.class);
            when(webSearchService.search(anyString(), anyInt())).thenReturn(Mono.just(List.of()));

            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            IpRateLimiter limiter = new IpRateLimiter(clock, false);
            KnowledgeController controller = new KnowledgeController(knowledgeService, webSearchService, limiter);

            // 空查询返回 IllegalArgumentException (400)
            MockServerWebExchange badExchange = MockServerWebExchange.from(
                    MockServerHttpRequest.get("/api/links/web-search?q=")
                            .remoteAddress(new InetSocketAddress("203.0.113.99", 40000)));
            assertThatThrownBy(() -> controller.webSearch(badExchange, "   ", 10).block())
                    .isInstanceOf(IllegalArgumentException.class);

            // 连续 15 次正常请求放行，第 16 次返回 429
            for (int i = 0; i < 15; i++) {
                MockServerWebExchange exchange = MockServerWebExchange.from(
                        MockServerHttpRequest.get("/api/links/web-search?q=spring")
                                .remoteAddress(new InetSocketAddress("203.0.113.10", 40000 + i)));
                assertThat(controller.webSearch(exchange, "spring", 10).block().getStatusCode())
                        .isEqualTo(HttpStatus.OK);
            }
            MockServerWebExchange overflow = MockServerWebExchange.from(
                    MockServerHttpRequest.get("/api/links/web-search?q=spring")
                            .remoteAddress(new InetSocketAddress("203.0.113.10", 49999)));
            assertThatThrownBy(() -> controller.webSearch(overflow, "spring", 10).block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        }

        @Test
        @DisplayName("FeedbackController 拒绝非法反馈类型并在超限时返回 429")
        void feedbackValidatesTypeAndEnforcesRateLimit() {
            RequestObservabilityService observabilityService = mock(RequestObservabilityService.class);
            when(observabilityService.submitFeedback(any())).thenReturn(Mono.empty());

            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            IpRateLimiter limiter = new IpRateLimiter(clock, false);
            FeedbackController controller = new FeedbackController(observabilityService, limiter);

            FeedbackRequest invalidTypeReq = new FeedbackRequest();
            invalidTypeReq.setFeedbackType("INJECTED\r\nBcc: victim@example.com");
            invalidTypeReq.setContent("test");
            MockServerWebExchange badExchange = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/api/feedback")
                            .remoteAddress(new InetSocketAddress("203.0.113.88", 1111)));
            assertThatThrownBy(() -> controller.submit(badExchange, invalidTypeReq).block())
                    .isInstanceOf(IllegalArgumentException.class);

            FeedbackRequest validReq = new FeedbackRequest();
            validReq.setFeedbackType("FEATURE");
            validReq.setContent("希望支持更多文档格式");
            for (int i = 0; i < 10; i++) {
                MockServerWebExchange exchange = MockServerWebExchange.from(
                        MockServerHttpRequest.post("/api/feedback")
                                .remoteAddress(new InetSocketAddress("203.0.113.20", 2000 + i)));
                assertThat(controller.submit(exchange, validReq).block().getStatusCode())
                        .isEqualTo(HttpStatus.ACCEPTED);
            }
            MockServerWebExchange overflow = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/api/feedback")
                            .remoteAddress(new InetSocketAddress("203.0.113.20", 2999)));
            assertThatThrownBy(() -> controller.submit(overflow, validReq).block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        }

        @Test
        @DisplayName("TelemetryController 超限返回 429 并清洗非法 requestId 与负数 durationMs")
        void telemetryEnforcesRateLimit() {
            RequestObservabilityService observabilityService = mock(RequestObservabilityService.class);
            when(observabilityService.reportError(any())).thenReturn(Mono.empty());

            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            IpRateLimiter limiter = new IpRateLimiter(clock, false);
            TelemetryController controller = new TelemetryController(observabilityService, limiter);

            ClientErrorReportRequest req = new ClientErrorReportRequest();
            req.setErrorSummary("TypeError: undefined");
            req.setRequestId("not-a-valid-uuid");
            req.setDurationMs(-500L);

            for (int i = 0; i < 30; i++) {
                MockServerWebExchange exchange = MockServerWebExchange.from(
                        MockServerHttpRequest.post("/api/telemetry/errors")
                                .remoteAddress(new InetSocketAddress("203.0.113.30", 3000 + i)));
                assertThat(controller.reportError(exchange, req).block().getStatusCode())
                        .isEqualTo(HttpStatus.ACCEPTED);
            }
            MockServerWebExchange overflow = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/api/telemetry/errors")
                            .remoteAddress(new InetSocketAddress("203.0.113.30", 3999)));
            assertThatThrownBy(() -> controller.reportError(overflow, req).block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        }
    }
}
