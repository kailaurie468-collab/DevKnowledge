package com.devknowledge.service;

import com.devknowledge.mapper.SemanticCacheMapper;
import com.devknowledge.service.config.RuntimeConfigReader;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 后台数据保留策略：定期清理过期的请求观测数据与过期语义检索缓存。
 * error_reports 与 user_feedback 有长期排查价值，永久保留，不参与清理。
 */
@Service
@Slf4j
public class AdminHousekeepingService {

    private final HousekeepingMapper housekeepingMapper;
    private final SemanticCacheMapper semanticCacheMapper;

    @Value("${observability.trace-retention-days:14}")
    private int retentionDays;

    private volatile RuntimeConfigReader configReader;

    public AdminHousekeepingService(HousekeepingMapper housekeepingMapper) {
        this(housekeepingMapper, null);
    }

    @Autowired
    public AdminHousekeepingService(
            HousekeepingMapper housekeepingMapper,
            @Autowired(required = false) SemanticCacheMapper semanticCacheMapper) {
        this.housekeepingMapper = housekeepingMapper;
        this.semanticCacheMapper = semanticCacheMapper;
    }

    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader configReader) {
        this.configReader = configReader;
    }

    /**
     * 获取当前生效的链路追踪保留天数（优先读取动态运行配置中心）。
     */
    public int getEffectiveRetentionDays() {
        int fallback = retentionDays > 0 ? retentionDays : 14;
        RuntimeConfigReader reader = this.configReader;
        if (reader == null) {
            return fallback;
        }
        int configured = reader.getInt("observability.trace_retention_days", fallback);
        return configured > 0 ? configured : fallback;
    }

    /**
     * 每天凌晨 3:30 清理过期 traces、spans 与过期 semantic_cache 条目。
     * 删除失败只记日志，不影响服务，次日任务重试。
     */
    @Scheduled(cron = "0 30 3 * * *")
    public void cleanupExpiredTraces() {
        try {
            int effectiveDays = getEffectiveRetentionDays();
            int traces = housekeepingMapper.deleteExpiredTraces(effectiveDays);
            int spans = housekeepingMapper.deleteExpiredSpans(effectiveDays);
            int expiredSemantic = 0;
            if (semanticCacheMapper != null) {
                try {
                    expiredSemantic = semanticCacheMapper.deleteExpired();
                } catch (Exception cacheEx) {
                    log.warn("过期 semantic_cache 清理失败（不影响观测清理）: {}", cacheEx.getMessage());
                }
            }
            log.info("观测数据与语义缓存清理完成：traces 删除 {} 行，spans 删除 {} 行（保留 {} 天），semantic_cache 过期清理 {} 行",
                    traces, spans, effectiveDays, expiredSemantic);
        } catch (Exception e) {
            log.warn("观测数据清理失败，将于次日重试: {}", e.getMessage());
        }
    }

    /** 清理用 Mapper（独立于 AdminMapper，职责单一） */
    @Mapper
    public interface HousekeepingMapper {

        @Select("SELECT COUNT(*) FROM request_traces WHERE created_at < NOW() - (${retentionDays} || ' days')::interval")
        long countExpiredTraces(@Param("retentionDays") int retentionDays);

        @Delete("DELETE FROM request_traces WHERE created_at < NOW() - (${retentionDays} || ' days')::interval")
        int deleteExpiredTraces(@Param("retentionDays") int retentionDays);

        @Delete("DELETE FROM request_spans WHERE created_at < NOW() - (${retentionDays} || ' days')::interval")
        int deleteExpiredSpans(@Param("retentionDays") int retentionDays);
    }
}
