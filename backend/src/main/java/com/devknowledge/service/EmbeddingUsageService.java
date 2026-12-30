package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.mapper.EmbeddingUsageMapper;
import com.devknowledge.model.EmbeddingUsage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingUsageService {

    private final EmbeddingUsageMapper usageMapper;

    public void recordUsage(UUID userId, UUID configId, int promptTokens) {
        EmbeddingUsage usage = new EmbeddingUsage();
        usage.setId(UUID.randomUUID());
        usage.setUserId(userId);
        usage.setConfigId(configId);
        usage.setPromptTokens(promptTokens);
        usage.setCreatedAt(Instant.now());
        usageMapper.insert(usage);
    }

    public List<AiConfigResponse.TokenUsage> getWeeklyUsage(UUID userId) {
        ZoneId zone = ZoneId.systemDefault();
        Instant now = Instant.now();
        Instant sevenDaysAgo = now.minus(Duration.ofDays(7));

        Map<String, Long> dailyUsage = new LinkedHashMap<>();
        for (int i = 6; i >= 0; i--) {
            String date = now.minus(Duration.ofDays(i))
                    .atZone(zone)
                    .toLocalDate().toString();
            dailyUsage.put(date, 0L);
        }

        if (userId != null) {
            boolean aggregatedViaSql = false;
            try {
                String zoneId = "Z".equals(zone.getId()) ? "UTC" : zone.getId();
                List<EmbeddingUsageMapper.DailyEmbeddingAggregate> rows =
                        usageMapper.sumUserDailyTokens(userId, sevenDaysAgo, zoneId);
                if (rows != null) {
                    aggregatedViaSql = true;
                    for (EmbeddingUsageMapper.DailyEmbeddingAggregate row : rows) {
                        if (row != null && row.getDate() != null && dailyUsage.containsKey(row.getDate())) {
                            dailyUsage.merge(row.getDate(), Math.max(0L, row.getTokens()), Long::sum);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Embedding 周用量 SQL GROUP BY 降级为列投影明细聚合: {}", e.getMessage());
            }

            if (!aggregatedViaSql) {
                List<EmbeddingUsage> usages = usageMapper.selectList(
                        new QueryWrapper<EmbeddingUsage>()
                                .select("created_at", "prompt_tokens")
                                .lambda()
                                .eq(EmbeddingUsage::getUserId, userId)
                                .ge(EmbeddingUsage::getCreatedAt, sevenDaysAgo)
                                .orderByAsc(EmbeddingUsage::getCreatedAt));
                if (usages != null) {
                    for (EmbeddingUsage u : usages) {
                        if (u == null || u.getCreatedAt() == null) continue;
                        String date = u.getCreatedAt().atZone(zone).toLocalDate().toString();
                        if (dailyUsage.containsKey(date)) {
                            dailyUsage.merge(date, u.getPromptTokens() != null ? u.getPromptTokens().longValue() : 0L, Long::sum);
                        }
                    }
                }
            }
        }

        return dailyUsage.entrySet().stream()
                .map(e -> new AiConfigResponse.TokenUsage(e.getKey(), e.getValue()))
                .toList();
    }
}
