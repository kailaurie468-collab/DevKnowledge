package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.LlmUsage;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 统一 LLM Token 用量 Mapper
 */
@Mapper
public interface LlmUsageMapper extends BaseMapper<LlmUsage> {

    @Select("""
            SELECT COUNT(*) AS callCount,
                   COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) AS promptTokens,
                   COALESCE(SUM(COALESCE(completion_tokens, 0)), 0) AS completionTokens,
                   COALESCE(SUM(COALESCE(total_tokens, 0)), 0) AS totalTokens,
                   COALESCE(SUM(COALESCE(cached_tokens, 0)), 0) AS cachedTokens,
                   COALESCE(SUM(CASE WHEN NOT estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS actualTokens,
                   COALESCE(SUM(CASE WHEN estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS estimatedTokens,
                   COUNT(*) FILTER (WHERE NOT estimated) AS actualCalls,
                   COUNT(*) FILTER (WHERE estimated) AS estimatedCalls
            FROM llm_usage
            """)
    UsageAggregate sumGlobalStats();

    @Select("""
            SELECT COUNT(*) AS callCount,
                   COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) AS promptTokens,
                   COALESCE(SUM(COALESCE(completion_tokens, 0)), 0) AS completionTokens,
                   COALESCE(SUM(COALESCE(total_tokens, 0)), 0) AS totalTokens,
                   COALESCE(SUM(COALESCE(cached_tokens, 0)), 0) AS cachedTokens,
                   COALESCE(SUM(CASE WHEN NOT estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS actualTokens,
                   COALESCE(SUM(CASE WHEN estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS estimatedTokens,
                   COUNT(*) FILTER (WHERE NOT estimated) AS actualCalls,
                   COUNT(*) FILTER (WHERE estimated) AS estimatedCalls
            FROM llm_usage
            WHERE user_id = #{userId}
            """)
    UsageAggregate sumUserStats(@Param("userId") UUID userId);

    @Select("""
            SELECT module,
                   COUNT(*) AS callCount,
                   COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) AS promptTokens,
                   COALESCE(SUM(COALESCE(completion_tokens, 0)), 0) AS completionTokens,
                   COALESCE(SUM(COALESCE(total_tokens, 0)), 0) AS totalTokens,
                   COALESCE(SUM(COALESCE(cached_tokens, 0)), 0) AS cachedTokens,
                   COALESCE(SUM(CASE WHEN NOT estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS actualTokens,
                   COALESCE(SUM(CASE WHEN estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS estimatedTokens
            FROM llm_usage
            GROUP BY module
            ORDER BY totalTokens DESC, module ASC
            """)
    List<ModuleUsageAggregate> sumGlobalByModule();

    @Select("""
            SELECT module,
                   COUNT(*) AS callCount,
                   COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) AS promptTokens,
                   COALESCE(SUM(COALESCE(completion_tokens, 0)), 0) AS completionTokens,
                   COALESCE(SUM(COALESCE(total_tokens, 0)), 0) AS totalTokens,
                   COALESCE(SUM(COALESCE(cached_tokens, 0)), 0) AS cachedTokens,
                   COALESCE(SUM(CASE WHEN NOT estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS actualTokens,
                   COALESCE(SUM(CASE WHEN estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) AS estimatedTokens
            FROM llm_usage
            WHERE user_id = #{userId}
            GROUP BY module
            ORDER BY totalTokens DESC, module ASC
            """)
    List<ModuleUsageAggregate> sumUserByModule(@Param("userId") UUID userId);

    @Select("SELECT MIN(created_at) FROM llm_usage WHERE user_id = #{userId}")
    Instant findEarliestCreatedAtByUserId(@Param("userId") UUID userId);

    @Data
    class UsageAggregate {
        private long callCount;
        private long promptTokens;
        private long completionTokens;
        private long totalTokens;
        private long cachedTokens;
        private long actualTokens;
        private long estimatedTokens;
        private long actualCalls;
        private long estimatedCalls;
    }

    @Data
    class ModuleUsageAggregate {
        private String module;
        private long callCount;
        private long promptTokens;
        private long completionTokens;
        private long totalTokens;
        private long cachedTokens;
        private long actualTokens;
        private long estimatedTokens;
    }
}
