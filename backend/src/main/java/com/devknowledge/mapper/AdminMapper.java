package com.devknowledge.mapper;

import com.devknowledge.dto.AdminErrorResponse;
import com.devknowledge.dto.AdminFeedbackResponse;
import com.devknowledge.dto.AdminRequestTraceResponse;
import com.devknowledge.dto.AdminSpanResponse;
import com.devknowledge.dto.AdminUserResponse;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;

/**
 * 开发者后台聚合查询。
 * 查询只返回统计数据和已经脱敏的错误/反馈记录。
 */
@Mapper
public interface AdminMapper {

    @Select("SELECT COUNT(*) FROM users")
    long countUsers();

    /**
     * 独立统计全模块 LLM Token 总消耗（基于统一 llm_usage 表，不再与 embedding_usage 或 demos 估算值混加）。
     */
    @Select("SELECT COALESCE(SUM(COALESCE(total_tokens, 0)), 0) FROM llm_usage")
    long sumTokens();

    @Select("SELECT COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) FROM llm_usage")
    long sumLlmPromptTokens();

    @Select("SELECT COALESCE(SUM(COALESCE(completion_tokens, 0)), 0) FROM llm_usage")
    long sumLlmCompletionTokens();

    @Select("SELECT COALESCE(SUM(COALESCE(cached_tokens, 0)), 0) FROM llm_usage")
    long sumLlmCachedTokens();

    @Select("SELECT COALESCE(SUM(CASE WHEN NOT estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) FROM llm_usage")
    long sumActualLlmTokens();

    @Select("SELECT COALESCE(SUM(CASE WHEN estimated THEN COALESCE(total_tokens, 0) ELSE 0 END), 0) FROM llm_usage")
    long sumEstimatedLlmTokens();

    /**
     * 独立统计 Embedding Token 消耗（与 LLM Token 账单分离）。
     */
    @Select("SELECT COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) FROM embedding_usage")
    long sumEmbeddingTokens();

    @Select("SELECT COUNT(*) FROM request_traces")
    long countRequests();

    @Select("SELECT COUNT(*) FROM request_traces WHERE outcome = 'SUCCESS'")
    long countSuccessfulRequests();

    @Select("SELECT COUNT(*) FROM request_traces")
    long countTraces();

    @Select("SELECT COALESCE(AVG(total_ms), 0) FROM request_traces")
    double averageLatencyMs();

    @Select("""
            SELECT COALESCE(
                percentile_cont(0.95) WITHIN GROUP (ORDER BY total_ms), 0
            ) FROM request_traces
            """)
    double p95LatencyMs();

    @Select("SELECT COUNT(*) FROM error_reports WHERE archived = FALSE")
    long countErrors();

    @Select("SELECT COUNT(*) FROM user_feedback")
    long countFeedback();

    @Select("""
            SELECT request_id AS requestId, method, path,
                   status_code AS statusCode, outcome,
                   total_ms AS totalMs, first_event_ms AS firstEventMs,
                   first_text_ms AS firstTextMs, created_at AS createdAt
            FROM request_traces
            ORDER BY created_at DESC
            LIMIT #{size} OFFSET #{offset}
            """)
    List<AdminRequestTraceResponse> listTraces(
            @Param("offset") int offset,
            @Param("size") int size);

    /** 支持按异常/慢请求/AI核心接口与关键词过滤的分页请求追踪 */
    @Select("""
            <script>
            SELECT request_id AS requestId, method, path,
                   status_code AS statusCode, outcome,
                   total_ms AS totalMs, first_event_ms AS firstEventMs,
                   first_text_ms AS firstTextMs, created_at AS createdAt
            FROM request_traces
            <where>
                <if test="filter == 'issues'">
                    (outcome != 'SUCCESS' OR COALESCE(status_code, 0) &gt;= 400 OR COALESCE(total_ms, 0) &gt;= #{slowThresholdMs})
                </if>
                <if test="filter == 'error'">
                    (outcome != 'SUCCESS' OR COALESCE(status_code, 0) &gt;= 400)
                </if>
                <if test="filter == 'slow'">
                    COALESCE(total_ms, 0) &gt;= #{slowThresholdMs}
                </if>
                <if test="filter == 'ai'">
                    (path LIKE '/api/demos/generate%'
                     OR path LIKE '/api/kb/%/search%'
                     OR path LIKE '/api/wiki/%'
                     OR path LIKE '/api/skills/extract%')
                </if>
                <if test="keywordPattern != null and keywordPattern != ''">
                    AND (path ILIKE #{keywordPattern} OR request_id ILIKE #{keywordPattern})
                </if>
            </where>
            ORDER BY created_at DESC
            LIMIT #{size} OFFSET #{offset}
            </script>
            """)
    List<AdminRequestTraceResponse> listTracesFiltered(
            @Param("filter") String filter,
            @Param("slowThresholdMs") int slowThresholdMs,
            @Param("keywordPattern") String keywordPattern,
            @Param("offset") int offset,
            @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM request_traces
            <where>
                <if test="filter == 'issues'">
                    (outcome != 'SUCCESS' OR COALESCE(status_code, 0) &gt;= 400 OR COALESCE(total_ms, 0) &gt;= #{slowThresholdMs})
                </if>
                <if test="filter == 'error'">
                    (outcome != 'SUCCESS' OR COALESCE(status_code, 0) &gt;= 400)
                </if>
                <if test="filter == 'slow'">
                    COALESCE(total_ms, 0) &gt;= #{slowThresholdMs}
                </if>
                <if test="filter == 'ai'">
                    (path LIKE '/api/demos/generate%'
                     OR path LIKE '/api/kb/%/search%'
                     OR path LIKE '/api/wiki/%'
                     OR path LIKE '/api/skills/extract%')
                </if>
                <if test="keywordPattern != null and keywordPattern != ''">
                    AND (path ILIKE #{keywordPattern} OR request_id ILIKE #{keywordPattern})
                </if>
            </where>
            </script>
            """)
    long countTracesFiltered(
            @Param("filter") String filter,
            @Param("slowThresholdMs") int slowThresholdMs,
            @Param("keywordPattern") String keywordPattern);

    @Select("""
            SELECT id, request_id AS requestId, user_id AS userId, source, stage,
                   error_type AS errorType, error_summary AS errorSummary,
                   method, path, page, app_version AS appVersion,
                   user_agent AS userAgent, environment,
                   duration_ms AS durationMs, created_at AS createdAt,
                   archived, archived_at AS archivedAt,
                   archived_by AS archivedBy, archive_note AS archiveNote
            FROM error_reports
            WHERE archived = FALSE
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    List<AdminErrorResponse> listErrors(@Param("limit") int limit);

    /** 支持按归档状态、来源、错误类型、关键词、requestId 组合筛选的分页错误列表 */
    @Select("""
            <script>
            SELECT id, request_id AS requestId, user_id AS userId, source, stage,
                   error_type AS errorType, error_summary AS errorSummary,
                   method, path, page, app_version AS appVersion,
                   user_agent AS userAgent, environment,
                   duration_ms AS durationMs, created_at AS createdAt,
                   archived, archived_at AS archivedAt,
                   archived_by AS archivedBy, archive_note AS archiveNote
            FROM error_reports
            <where>
                <if test="archivedFilter == 'active'">
                    AND archived = FALSE
                </if>
                <if test="archivedFilter == 'archived'">
                    AND archived = TRUE
                </if>
                <if test="source != null and source != ''">
                    AND source = #{source}
                </if>
                <if test="errorType != null and errorType != ''">
                    AND error_type = #{errorType}
                </if>
                <if test="requestId != null and requestId != ''">
                    AND request_id = #{requestId}
                </if>
                <if test="keywordPattern != null and keywordPattern != ''">
                    AND (
                        error_summary ILIKE #{keywordPattern}
                        OR COALESCE(error_type, '') ILIKE #{keywordPattern}
                        OR COALESCE(path, '') ILIKE #{keywordPattern}
                        OR COALESCE(page, '') ILIKE #{keywordPattern}
                        OR COALESCE(request_id, '') ILIKE #{keywordPattern}
                        OR COALESCE(archive_note, '') ILIKE #{keywordPattern}
                    )
                </if>
            </where>
            ORDER BY created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<AdminErrorResponse> listErrorsFiltered(
            @Param("archivedFilter") String archivedFilter,
            @Param("source") String source,
            @Param("errorType") String errorType,
            @Param("keywordPattern") String keywordPattern,
            @Param("requestId") String requestId,
            @Param("limit") int limit,
            @Param("offset") int offset);

    /** 与 listErrorsFiltered 匹配的总数统计 */
    @Select("""
            <script>
            SELECT COUNT(*)
            FROM error_reports
            <where>
                <if test="archivedFilter == 'active'">
                    AND archived = FALSE
                </if>
                <if test="archivedFilter == 'archived'">
                    AND archived = TRUE
                </if>
                <if test="source != null and source != ''">
                    AND source = #{source}
                </if>
                <if test="errorType != null and errorType != ''">
                    AND error_type = #{errorType}
                </if>
                <if test="requestId != null and requestId != ''">
                    AND request_id = #{requestId}
                </if>
                <if test="keywordPattern != null and keywordPattern != ''">
                    AND (
                        error_summary ILIKE #{keywordPattern}
                        OR COALESCE(error_type, '') ILIKE #{keywordPattern}
                        OR COALESCE(path, '') ILIKE #{keywordPattern}
                        OR COALESCE(page, '') ILIKE #{keywordPattern}
                        OR COALESCE(request_id, '') ILIKE #{keywordPattern}
                        OR COALESCE(archive_note, '') ILIKE #{keywordPattern}
                    )
                </if>
            </where>
            </script>
            """)
    long countErrorsFiltered(
            @Param("archivedFilter") String archivedFilter,
            @Param("source") String source,
            @Param("errorType") String errorType,
            @Param("keywordPattern") String keywordPattern,
            @Param("requestId") String requestId);

    /** 单条错误归档或取消归档 */
    @Update("""
            <script>
            UPDATE error_reports
            <choose>
                <when test="archived">
                    SET archived = TRUE,
                        archived_at = NOW(),
                        archived_by = CAST(#{archivedBy, jdbcType=VARCHAR} AS uuid),
                        archive_note = #{archiveNote, jdbcType=VARCHAR}
                </when>
                <otherwise>
                    SET archived = FALSE,
                        archived_at = NULL,
                        archived_by = NULL,
                        archive_note = NULL
                </otherwise>
            </choose>
            WHERE id = CAST(#{id, jdbcType=VARCHAR} AS uuid)
            </script>
            """)
    int archiveErrorById(
            @Param("id") String id,
            @Param("archived") boolean archived,
            @Param("archivedBy") String archivedBy,
            @Param("archiveNote") String archiveNote);

    /** 批量归档未处理错误（支持按 ids 或 before + 可选 source） */
    @Update("""
            <script>
            UPDATE error_reports
            SET archived = TRUE,
                archived_at = NOW(),
                archived_by = CAST(#{archivedBy, jdbcType=VARCHAR} AS uuid),
                archive_note = #{archiveNote, jdbcType=VARCHAR}
            <where>
                archived = FALSE
                <if test="ids != null and !ids.isEmpty()">
                    AND id IN
                    <foreach collection="ids" item="itemId" open="(" separator="," close=")">
                        CAST(#{itemId, jdbcType=VARCHAR} AS uuid)
                    </foreach>
                </if>
                <if test="before != null">
                    AND created_at &lt; #{before}
                </if>
                <if test="source != null and source != ''">
                    AND source = #{source}
                </if>
            </where>
            </script>
            """)
    int batchArchiveErrors(
            @Param("ids") List<String> ids,
            @Param("before") Instant before,
            @Param("source") String source,
            @Param("archivedBy") String archivedBy,
            @Param("archiveNote") String archiveNote);

    /** 错误详情（含完整堆栈与归档信息） */
    @Select("""
            SELECT id, request_id AS requestId, user_id AS userId, source, stage,
                   error_type AS errorType, error_summary AS errorSummary,
                   error_detail AS errorDetail,
                   method, path, page, app_version AS appVersion,
                   user_agent AS userAgent, environment,
                   duration_ms AS durationMs, created_at AS createdAt,
                   archived, archived_at AS archivedAt,
                   archived_by AS archivedBy, archive_note AS archiveNote
            FROM error_reports
            WHERE id = #{id}::uuid
            """)
    AdminErrorResponse findErrorById(@Param("id") String id);

    /** 按 requestId 过滤错误列表 */
    @Select("""
            SELECT id, request_id AS requestId, user_id AS userId, source, stage,
                   error_type AS errorType, error_summary AS errorSummary,
                   error_detail AS errorDetail,
                   method, path, page, app_version AS appVersion,
                   user_agent AS userAgent, environment,
                   duration_ms AS durationMs, created_at AS createdAt,
                   archived, archived_at AS archivedAt,
                   archived_by AS archivedBy, archive_note AS archiveNote
            FROM error_reports
            WHERE request_id = #{requestId}
            ORDER BY created_at DESC
            """)
    List<AdminErrorResponse> listErrorsByRequestId(@Param("requestId") String requestId);

    /** requestId 对应的请求记录（链路追溯，取最新一条） */
    @Select("""
            SELECT request_id AS requestId, method, path,
                   status_code AS statusCode, outcome,
                   total_ms AS totalMs, first_event_ms AS firstEventMs,
                   first_text_ms AS firstTextMs, created_at AS createdAt
            FROM request_traces
            WHERE request_id = #{requestId}
            ORDER BY created_at DESC
            LIMIT 1
            """)
    AdminRequestTraceResponse findTraceByRequestId(@Param("requestId") String requestId);

    /** requestId 对应的阶段耗时（spans） */
    @Select("""
            SELECT stage, status, duration_ms AS durationMs, created_at AS createdAt
            FROM request_spans
            WHERE request_id = #{requestId}
            ORDER BY created_at ASC
            """)
    List<AdminSpanResponse> listSpansByRequestId(@Param("requestId") String requestId);

    /** 用户列表（含活跃时间、客户端 IP 与 llm_usage 用量聚合；标量子查询，当前用户量小无性能问题） */
    @Select("""
            SELECT u.id, u.email, u.display_name AS displayName, u.created_at AS createdAt,
                   u.register_ip AS registerIp, u.last_login_ip AS lastLoginIp, u.last_login_at AS lastLoginAt,
                   (SELECT MAX(t.created_at) FROM request_traces t WHERE t.user_id = u.id) AS lastActiveAt,
                   (SELECT COALESCE(SUM(COALESCE(l.total_tokens, 0)), 0) FROM llm_usage l WHERE l.user_id = u.id) AS totalTokens,
                   (SELECT COUNT(*) FROM demos d WHERE d.user_id = u.id) AS demoCount,
                   (SELECT COUNT(*) FROM user_feedback f WHERE f.user_id = u.id) AS feedbackCount
            FROM users u
            ORDER BY u.created_at DESC
            LIMIT #{size} OFFSET #{offset}
            """)
    List<AdminUserResponse> listUsers(@Param("offset") int offset, @Param("size") int size);

    @Select("SELECT COUNT(*) FROM users")
    long countUsersForPage();

    /** 用户列表关键词检索（按邮箱 / 昵称 / UUID 模糊匹配，兼容超 100 用户场景） */
    @Select("""
            SELECT u.id, u.email, u.display_name AS displayName, u.created_at AS createdAt,
                   u.register_ip AS registerIp, u.last_login_ip AS lastLoginIp, u.last_login_at AS lastLoginAt,
                   (SELECT MAX(t.created_at) FROM request_traces t WHERE t.user_id = u.id) AS lastActiveAt,
                   (SELECT COALESCE(SUM(COALESCE(l.total_tokens, 0)), 0) FROM llm_usage l WHERE l.user_id = u.id) AS totalTokens,
                   (SELECT COUNT(*) FROM demos d WHERE d.user_id = u.id) AS demoCount,
                   (SELECT COUNT(*) FROM user_feedback f WHERE f.user_id = u.id) AS feedbackCount
            FROM users u
            WHERE COALESCE(u.email, '') ILIKE #{keywordPattern} ESCAPE '\\'
               OR COALESCE(u.display_name, '') ILIKE #{keywordPattern} ESCAPE '\\'
               OR CAST(u.id AS TEXT) ILIKE #{keywordPattern} ESCAPE '\\'
            ORDER BY u.created_at DESC
            LIMIT #{size} OFFSET #{offset}
            """)
    List<AdminUserResponse> listUsersFiltered(
            @Param("keywordPattern") String keywordPattern,
            @Param("offset") int offset,
            @Param("size") int size);

    @Select("""
            SELECT COUNT(*)
            FROM users u
            WHERE COALESCE(u.email, '') ILIKE #{keywordPattern} ESCAPE '\\'
               OR COALESCE(u.display_name, '') ILIKE #{keywordPattern} ESCAPE '\\'
               OR CAST(u.id AS TEXT) ILIKE #{keywordPattern} ESCAPE '\\'
            """)
    long countUsersFiltered(@Param("keywordPattern") String keywordPattern);

    /** 反馈分页 + 可选状态过滤（status 为 null 时不过滤） */
    @Select("""
            <script>
            SELECT id, request_id AS requestId, user_id AS userId,
                   feedback_type AS feedbackType, content, contact, page,
                   status, created_at AS createdAt
            FROM user_feedback
            <where>
                <if test="status != null and status != ''">status = #{status}</if>
            </where>
            ORDER BY created_at DESC
            LIMIT #{size} OFFSET #{offset}
            </script>
            """)
    List<AdminFeedbackResponse> listFeedbackPage(
            @Param("status") String status,
            @Param("offset") int offset,
            @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM user_feedback
            <where>
                <if test="status != null and status != ''">status = #{status}</if>
            </where>
            </script>
            """)
    long countFeedbackByStatus(@Param("status") String status);

    /** 单 SQL 聚合 request_traces 总请求数、成功数、平均耗时与 P95 耗时 */
    @Select("""
            SELECT COUNT(*) AS totalRequests,
                   COUNT(*) FILTER (WHERE outcome = 'SUCCESS') AS successfulRequests,
                   COALESCE(AVG(total_ms), 0) AS averageLatencyMs,
                   COALESCE(percentile_cont(0.95) WITHIN GROUP (ORDER BY total_ms), 0) AS p95LatencyMs
            FROM request_traces
            """)
    TraceOverviewAggregate aggregateTraceOverview();

    /** 单 SQL 汇总用户数、待处理错误数、反馈数与 Embedding Token 总消耗 */
    @Select("""
            SELECT (SELECT COUNT(*) FROM users) AS totalUsers,
                   (SELECT COUNT(*) FROM error_reports WHERE archived = FALSE) AS errorCount,
                   (SELECT COUNT(*) FROM user_feedback) AS feedbackCount,
                   (SELECT COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) FROM embedding_usage) AS embeddingTokens
            """)
    OverviewCountsAggregate aggregateOverviewCounts();

    @Data
    class TraceOverviewAggregate {
        private long totalRequests;
        private long successfulRequests;
        private double averageLatencyMs;
        private double p95LatencyMs;
    }

    @Data
    class OverviewCountsAggregate {
        private long totalUsers;
        private long errorCount;
        private long feedbackCount;
        private long embeddingTokens;
    }

    /** 反馈状态流转 */
    @Update("UPDATE user_feedback SET status = #{status} WHERE id = #{id}::uuid")
    int updateFeedbackStatus(@Param("id") String id, @Param("status") String status);
}
