package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinResponse;
import com.devknowledge.model.LuckyWheelSpin;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 幸运大转盘抽奖记录 Mapper（lucky_wheel_spins）。
 */
@Mapper
public interface LuckyWheelSpinMapper extends BaseMapper<LuckyWheelSpin> {

    /**
     * 按用户 ID 查询其唯一抽奖记录。
     */
    @Select("""
            SELECT id,
                   user_id AS userId,
                   prize_id AS prizeId,
                   prize_name AS prizeName,
                   prize_type AS prizeType,
                   token_amount AS tokenAmount,
                   fulfillment_status AS fulfillmentStatus,
                   key_pool_id AS keyPoolId,
                   envelope_id AS envelopeId,
                   grant_id AS grantId,
                   fulfilled_at AS fulfilledAt,
                   fulfilled_by AS fulfilledBy,
                   client_ip AS clientIp,
                   created_at AS createdAt
            FROM lucky_wheel_spins
            WHERE user_id = #{userId}
            LIMIT 1
            """)
    LuckyWheelSpin findByUserId(@Param("userId") UUID userId);

    /**
     * 在当前事务内锁定指定抽奖记录（用于管理员手动发奖防并发重发）。
     */
    @Select("""
            SELECT id,
                   user_id AS userId,
                   prize_id AS prizeId,
                   prize_name AS prizeName,
                   prize_type AS prizeType,
                   token_amount AS tokenAmount,
                   fulfillment_status AS fulfillmentStatus,
                   key_pool_id AS keyPoolId,
                   envelope_id AS envelopeId,
                   grant_id AS grantId,
                   fulfilled_at AS fulfilledAt,
                   fulfilled_by AS fulfilledBy,
                   client_ip AS clientIp,
                   created_at AS createdAt
            FROM lucky_wheel_spins
            WHERE id = #{id}
            FOR UPDATE
            """)
    LuckyWheelSpin lockById(@Param("id") UUID id);

    /**
     * 在当前事务内获取按客户端 IP 分片的事务级咨询锁（事务提交/回滚时自动释放），防止并发多账号绕过 IP 每日抽奖上限。
     * 注意：MyBatis 3.5.16 对返回 void 的 @Select 会尝试实例化 void 抛异常，故显式 SELECT 1 返回 Integer。
     */
    @Select("SELECT 1 FROM pg_advisory_xact_lock(hashtext(#{lockKey}))")
    Integer acquireIpAdvisoryLock(@Param("lockKey") String lockKey);

    /**
     * 统计指定客户端 IP 自指定时间起的抽奖次数（用于每日 IP 频控）。
     */
    @Select("""
            SELECT COUNT(*)
            FROM lucky_wheel_spins
            WHERE client_ip = #{clientIp}
              AND created_at >= #{since}
            """)
    long countByIpSince(@Param("clientIp") String clientIp, @Param("since") Instant since);

    /**
     * 管理员分页查询中奖记录，关联 users 表返回邮箱与昵称。
     */
    @Select("""
            <script>
            SELECT s.id,
                   s.user_id AS userId,
                   u.email AS userEmail,
                   u.display_name AS userDisplayName,
                   s.prize_id AS prizeId,
                   s.prize_name AS prizeName,
                   s.prize_type AS prizeType,
                   s.token_amount AS tokenAmount,
                   s.fulfillment_status AS fulfillmentStatus,
                   s.key_pool_id AS keyPoolId,
                   s.envelope_id AS envelopeId,
                   s.grant_id AS grantId,
                   s.fulfilled_at AS fulfilledAt,
                   s.fulfilled_by AS fulfilledBy,
                   s.client_ip AS clientIp,
                   s.created_at AS createdAt
            FROM lucky_wheel_spins s
            LEFT JOIN users u ON u.id = s.user_id
            <where>
                <if test="fulfillmentStatus != null and fulfillmentStatus != '' and fulfillmentStatus != 'ALL'">
                    s.fulfillment_status = #{fulfillmentStatus}
                </if>
            </where>
            ORDER BY s.created_at DESC
            LIMIT #{size} OFFSET #{offset}
            </script>
            """)
    List<AdminLuckyWheelSpinResponse> listAdminSpins(
            @Param("fulfillmentStatus") String fulfillmentStatus,
            @Param("offset") int offset,
            @Param("size") int size);

    /**
     * 统计符合履约状态筛选条件的中奖记录总数。
     */
    @Select("""
            <script>
            SELECT COUNT(*)
            FROM lucky_wheel_spins s
            <where>
                <if test="fulfillmentStatus != null and fulfillmentStatus != '' and fulfillmentStatus != 'ALL'">
                    s.fulfillment_status = #{fulfillmentStatus}
                </if>
            </where>
            </script>
            """)
    long countAdminSpins(@Param("fulfillmentStatus") String fulfillmentStatus);

    /**
     * 统计待发奖（PENDING）记录总数，供后台角标提示。
     */
    @Select("""
            SELECT COUNT(*)
            FROM lucky_wheel_spins
            WHERE fulfillment_status = 'PENDING'
            """)
    long countPendingSpins();

    /**
     * 仅在记录仍为 PENDING 时原子更新为 FULFILLED，避免重复发奖。
     */
    @Update("""
            UPDATE lucky_wheel_spins
            SET fulfillment_status = 'FULFILLED',
                envelope_id = #{envelopeId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                fulfilled_at = #{fulfilledAt},
                fulfilled_by = #{fulfilledBy, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler}
            WHERE id = #{id}
              AND fulfillment_status = 'PENDING'
            """)
    int markFulfilledIfPending(
            @Param("id") UUID id,
            @Param("envelopeId") UUID envelopeId,
            @Param("fulfilledAt") Instant fulfilledAt,
            @Param("fulfilledBy") UUID fulfilledBy);

    /**
     * 自动发奖成功后回写信封 ID、Key 池 ID 与履约状态。
     */
    @Update("""
            UPDATE lucky_wheel_spins
            SET fulfillment_status = 'FULFILLED',
                key_pool_id = #{keyPoolId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                envelope_id = #{envelopeId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                fulfilled_at = #{fulfilledAt}
            WHERE id = #{id}
            """)
    int markAutoFulfilled(
            @Param("id") UUID id,
            @Param("keyPoolId") UUID keyPoolId,
            @Param("envelopeId") UUID envelopeId,
            @Param("fulfilledAt") Instant fulfilledAt);

    /**
     * 管理员手动发放托管额度后原子更新为 FULFILLED，并记录 grant_id。
     */
    @Update("""
            UPDATE lucky_wheel_spins
            SET fulfillment_status = 'FULFILLED',
                envelope_id = #{envelopeId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                grant_id = #{grantId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                fulfilled_at = #{fulfilledAt},
                fulfilled_by = #{fulfilledBy, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler}
            WHERE id = #{id}
              AND fulfillment_status = 'PENDING'
            """)
    int markFulfilledWithGrantIfPending(
            @Param("id") UUID id,
            @Param("envelopeId") UUID envelopeId,
            @Param("grantId") UUID grantId,
            @Param("fulfilledAt") Instant fulfilledAt,
            @Param("fulfilledBy") UUID fulfilledBy);

    /**
     * 自动发放平台托管额度成功后回写信封 ID、账本 ID 与履约状态。
     */
    @Update("""
            UPDATE lucky_wheel_spins
            SET fulfillment_status = 'FULFILLED',
                envelope_id = #{envelopeId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                grant_id = #{grantId, jdbcType=OTHER, typeHandler=com.devknowledge.model.UuidTypeHandler},
                fulfilled_at = #{fulfilledAt}
            WHERE id = #{id}
            """)
    int markAutoFulfilledWithGrant(
            @Param("id") UUID id,
            @Param("envelopeId") UUID envelopeId,
            @Param("grantId") UUID grantId,
            @Param("fulfilledAt") Instant fulfilledAt);
}
