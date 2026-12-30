package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.EmbeddingUsage;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Mapper
public interface EmbeddingUsageMapper extends BaseMapper<EmbeddingUsage> {

    /**
     * 按用户与时区在 PostgreSQL 侧直接按自然日 GROUP BY 聚合 Embedding Token，避免拉取近 7 天全部明细行。
     */
    @Select("""
            SELECT to_char(created_at AT TIME ZONE #{zoneId}, 'YYYY-MM-DD') AS date,
                   COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) AS tokens
            FROM embedding_usage
            WHERE user_id = #{userId}::uuid
              AND created_at >= #{since}
            GROUP BY 1
            ORDER BY 1 ASC
            """)
    List<DailyEmbeddingAggregate> sumUserDailyTokens(
            @Param("userId") UUID userId,
            @Param("since") Instant since,
            @Param("zoneId") String zoneId);

    @Data
    class DailyEmbeddingAggregate {
        private String date;
        private long tokens;
    }
}
