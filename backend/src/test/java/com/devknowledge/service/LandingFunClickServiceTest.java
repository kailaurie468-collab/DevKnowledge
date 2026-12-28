package com.devknowledge.service;

import com.devknowledge.controller.LandingPublicController;
import com.devknowledge.mapper.LandingFunClickMapper;
import com.devknowledge.security.IpRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LandingFunClickServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void authenticatedUserCanClickOncePerDayAndResetsNextDay() {
        Set<String> store = new HashSet<>();
        LandingFunClickMapper mapper = mockInMemoryMapper(store);

        Clock day1 = Clock.fixed(Instant.parse("2026-12-26T08:00:00Z"), SHANGHAI);
        LandingFunClickService day1Service = new LandingFunClickService(mapper, day1);
        UUID userId = UUID.randomUUID();

        // 首次点击成功 +1
        LandingFunClickService.FunClickStatus first = day1Service.recordClick(userId, "10.0.0.1").block();
        assertThat(first).isNotNull();
        assertThat(first.totalCount()).isEqualTo(1L);
        assertThat(first.clickedToday()).isTrue();
        assertThat(first.alreadyClicked()).isFalse();

        // 同日再次点击被幂等忽略，总数不涨
        LandingFunClickService.FunClickStatus dup = day1Service.recordClick(userId, "10.0.0.2").block();
        assertThat(dup).isNotNull();
        assertThat(dup.totalCount()).isEqualTo(1L);
        assertThat(dup.clickedToday()).isTrue();
        assertThat(dup.alreadyClicked()).isTrue();

        // 次日可重新点击 1 次，全站总数累计为 2
        Clock day2 = Clock.fixed(Instant.parse("2026-12-27T01:00:00Z"), SHANGHAI);
        LandingFunClickService day2Service = new LandingFunClickService(mapper, day2);
        LandingFunClickService.FunClickStatus day2Status = day2Service.getStatus(userId, "10.0.0.1").block();
        assertThat(day2Status).isNotNull();
        assertThat(day2Status.totalCount()).isEqualTo(1L);
        assertThat(day2Status.clickedToday()).isFalse();

        LandingFunClickService.FunClickStatus day2Click = day2Service.recordClick(userId, "10.0.0.1").block();
        assertThat(day2Click).isNotNull();
        assertThat(day2Click.totalCount()).isEqualTo(2L);
        assertThat(day2Click.clickedToday()).isTrue();
        assertThat(day2Click.alreadyClicked()).isFalse();
    }

    @Test
    void anonymousVisitorUsesHashedIpAndSharesGlobalTotal() {
        Set<String> store = new HashSet<>();
        LandingFunClickMapper mapper = mockInMemoryMapper(store);
        Clock clock = Clock.fixed(Instant.parse("2026-12-26T10:00:00Z"), SHANGHAI);
        LandingFunClickService service = new LandingFunClickService(mapper, clock);

        String actorKey = LandingFunClickService.buildActorKey(null, "203.0.113.8");
        assertThat(actorKey).startsWith("ip:").doesNotContain("203.0.113.8");

        LandingFunClickService.FunClickStatus v1 = service.recordClick(null, "203.0.113.8").block();
        assertThat(v1).isNotNull();
        assertThat(v1.totalCount()).isEqualTo(1L);
        assertThat(v1.alreadyClicked()).isFalse();

        // 另一访客点击后全站总数变 2
        LandingFunClickService.FunClickStatus v2 = service.recordClick(null, "203.0.113.9").block();
        assertThat(v2).isNotNull();
        assertThat(v2.totalCount()).isEqualTo(2L);
        assertThat(v2.alreadyClicked()).isFalse();

        // 原访客当日重复点总数保持 2
        LandingFunClickService.FunClickStatus v1Dup = service.recordClick(null, "203.0.113.8").block();
        assertThat(v1Dup).isNotNull();
        assertThat(v1Dup.totalCount()).isEqualTo(2L);
        assertThat(v1Dup.alreadyClicked()).isTrue();
    }

    @Test
    void controllerSupportsPublicAndAuthenticatedAndRateLimitsBurst() {
        Set<String> store = new HashSet<>();
        LandingFunClickMapper mapper = mockInMemoryMapper(store);
        Clock clock = Clock.fixed(Instant.parse("2026-12-26T10:00:00Z"), SHANGHAI);
        LandingFunClickService service = new LandingFunClickService(mapper, clock);
        IpRateLimiter rateLimiter = new IpRateLimiter(clock, false);
        LandingPublicController controller = new LandingPublicController(service, rateLimiter);

        MockServerWebExchange anonExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/public/landing/fun-clicks")
                        .remoteAddress(new InetSocketAddress("198.51.100.20", 12345))
                        .build()
        );
        LandingFunClickService.FunClickStatus anonRes = controller.clickFun(anonExchange).block();
        assertThat(anonRes).isNotNull();
        assertThat(anonRes.totalCount()).isEqualTo(1L);

        // 已登录用户即使同 IP 也独立按 userId 计数
        UUID userId = UUID.randomUUID();
        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList());
        LandingFunClickService.FunClickStatus authRes = controller.clickFun(anonExchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block();
        assertThat(authRes).isNotNull();
        assertThat(authRes.totalCount()).isEqualTo(2L);
        assertThat(authRes.alreadyClicked()).isFalse();

        // 超过 15 次/分钟触发 429
        for (int i = 0; i < 13; i++) {
            controller.clickFun(anonExchange).block();
        }
        assertThatThrownBy(() -> controller.clickFun(anonExchange).block())
                .isInstanceOf(ResponseStatusException.class);
    }

    private LandingFunClickMapper mockInMemoryMapper(Set<String> store) {
        LandingFunClickMapper mapper = mock(LandingFunClickMapper.class);
        when(mapper.insertIgnoreConflict(any(UUID.class), any(String.class), any(LocalDate.class)))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(1, String.class) + "|" + inv.getArgument(2, LocalDate.class);
                    return store.add(key) ? 1 : 0;
                });
        when(mapper.countTotal()).thenAnswer(inv -> (long) store.size());
        when(mapper.countByActorAndDate(any(String.class), any(LocalDate.class)))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(0, String.class) + "|" + inv.getArgument(1, LocalDate.class);
                    return store.contains(key) ? 1 : 0;
                });
        return mapper;
    }
}
