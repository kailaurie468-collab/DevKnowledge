package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.LuckyWheelKeyPool;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

/**
 * 幸运大转盘独立 API Key 奖池 Mapper（lucky_wheel_key_pool）。
 */
@Mapper
public interface LuckyWheelKeyPoolMapper extends BaseMapper<LuckyWheelKeyPool> {

    /**
     * 在当前事务内以 FOR UPDATE SKIP LOCKED 锁定并返回下一条可用 Key，避免并发重复发放同一把 Key。
     */
    @Select("""
            SELECT id,
                   prize_id AS prizeId,
                   encrypted_api_key AS encryptedApiKey,
                   key_mask AS keyMask,
                   status,
                   assigned_user_id AS assignedUserId,
                   assigned_at AS assignedAt,
                   created_at AS createdAt
            FROM lucky_wheel_key_pool
            WHERE prize_id = #{prizeId}
              AND status = 'AVAILABLE'
            ORDER BY created_at ASC
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """)
    LuckyWheelKeyPool lockNextAvailableKey(@Param("prizeId") UUID prizeId);

    /**
     * 将锁定的可用 Key 标记为已发放给指定用户。
     */
    @Update("""
            UPDATE lucky_wheel_key_pool
            SET status = 'ASSIGNED',
                assigned_user_id = #{userId},
                assigned_at = NOW()
            WHERE id = #{id}
              AND status = 'AVAILABLE'
            """)
    int markAssigned(@Param("id") UUID id, @Param("userId") UUID userId);

    /**
     * 统计指定奖项当前可用 Key 数量。
     */
    @Select("""
            SELECT COUNT(*)
            FROM lucky_wheel_key_pool
            WHERE prize_id = #{prizeId}
              AND status = 'AVAILABLE'
            """)
    long countAvailableByPrize(@Param("prizeId") UUID prizeId);

    /**
     * 按奖项聚合 Key 池统计，供管理后台奖项列表一次性装配（避免 N+1 查询）。
     */
    @Select("""
            SELECT prize_id AS prizeId,
                   COUNT(*) AS totalKeys,
                   COALESCE(SUM(CASE WHEN status = 'AVAILABLE' THEN 1 ELSE 0 END), 0) AS availableKeys,
                   COALESCE(SUM(CASE WHEN status = 'ASSIGNED' THEN 1 ELSE 0 END), 0) AS assignedKeys
            FROM lucky_wheel_key_pool
            GROUP BY prize_id
            """)
    List<PrizeKeyPoolStats> countStatsByPrize();

    @Data
    class PrizeKeyPoolStats {
        private UUID prizeId;
        private long totalKeys;
        private long availableKeys;
        private long assignedKeys;
    }
}
