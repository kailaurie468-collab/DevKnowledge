package com.devknowledge.service;

import com.devknowledge.mapper.LandingFunClickMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * 独立展示页「确实好玩」全站总计与每日每人限点 1 次服务。
 * - 已登录用户按 user:{userId} 维度按自然日限 1 次（跨设备生效）；
 * - 未登录访客按 ip:{sha256(clientIp)} 维度按自然日限 1 次（不落明文 IP）；
 * - 所有数据库查询均运行在 Schedulers.boundedElastic()，绝不阻塞 Netty EventLoop。
 */
@Service
public class LandingFunClickService {

    static final ZoneId CLICK_ZONE = ZoneId.of("Asia/Shanghai");

    private final LandingFunClickMapper funClickMapper;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public LandingFunClickService(LandingFunClickMapper funClickMapper) {
        this(funClickMapper, Clock.system(CLICK_ZONE));
    }

    public LandingFunClickService(LandingFunClickMapper funClickMapper, Clock clock) {
        this.funClickMapper = Objects.requireNonNull(funClickMapper, "funClickMapper 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    public record FunClickStatus(long totalCount, boolean clickedToday, boolean alreadyClicked) {}

    public Mono<FunClickStatus> getStatus(UUID userId, String clientIp) {
        String actorKey = buildActorKey(userId, clientIp);
        LocalDate today = LocalDate.now(clock.withZone(CLICK_ZONE));
        return Mono.fromCallable(() -> {
            long total = funClickMapper.countTotal();
            boolean clickedToday = funClickMapper.countByActorAndDate(actorKey, today) > 0;
            return new FunClickStatus(total, clickedToday, false);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<FunClickStatus> recordClick(UUID userId, String clientIp) {
        String actorKey = buildActorKey(userId, clientIp);
        LocalDate today = LocalDate.now(clock.withZone(CLICK_ZONE));
        return Mono.fromCallable(() -> {
            int inserted = funClickMapper.insertIgnoreConflict(UUID.randomUUID(), actorKey, today);
            long total = funClickMapper.countTotal();
            boolean alreadyClicked = inserted == 0;
            return new FunClickStatus(total, true, alreadyClicked);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    static String buildActorKey(UUID userId, String clientIp) {
        if (userId != null) {
            return "user:" + userId;
        }
        String normalizedIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        return "ip:" + sha256Hex(normalizedIp);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
