package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.dto.UserEnvelopeResponse;
import com.devknowledge.model.UserEnvelope;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

/**
 * 开发者信封/收件箱 Mapper（user_envelopes）。
 * 列表查询严格不投影 {@code encrypted_payload}，仅返回布尔标记 {@code hasPayload} 与脱敏 {@code payloadPreview}。
 */
@Mapper
public interface UserEnvelopeMapper extends BaseMapper<UserEnvelope> {

    @Select("""
            SELECT e.id,
                   e.recipient_user_id AS recipientUserId,
                   e.sender_user_id AS senderUserId,
                   e.sender_name AS senderName,
                   e.category,
                   e.title,
                   e.body,
                   (e.encrypted_payload IS NOT NULL AND e.encrypted_payload <> '') AS hasPayload,
                   e.payload_preview AS payloadPreview,
                   e.grant_id AS grantId,
                   (e.grant_id IS NOT NULL) AS hasGrant,
                   e.is_read AS isRead,
                   e.read_at AS readAt,
                   e.claimed_at AS claimedAt,
                   e.created_at AS createdAt
            FROM user_envelopes e
            WHERE e.recipient_user_id = #{recipientUserId}::uuid
              AND e.user_deleted_at IS NULL
            ORDER BY e.created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<UserEnvelopeResponse> listUserEnvelopes(
            @Param("recipientUserId") UUID recipientUserId,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("""
            SELECT COUNT(*)
            FROM user_envelopes
            WHERE recipient_user_id = #{recipientUserId}::uuid
              AND user_deleted_at IS NULL
            """)
    long countUserEnvelopes(@Param("recipientUserId") UUID recipientUserId);

    @Select("""
            SELECT COUNT(*)
            FROM user_envelopes
            WHERE recipient_user_id = #{recipientUserId}::uuid
              AND is_read = FALSE
              AND user_deleted_at IS NULL
            """)
    long countUserUnread(@Param("recipientUserId") UUID recipientUserId);

    @Update("""
            UPDATE user_envelopes
            SET is_read = TRUE,
                read_at = COALESCE(read_at, NOW())
            WHERE recipient_user_id = #{recipientUserId}::uuid
              AND is_read = FALSE
              AND user_deleted_at IS NULL
            """)
    int markAllReadByRecipient(@Param("recipientUserId") UUID recipientUserId);

    @Select("""
            SELECT e.id,
                   e.recipient_user_id AS recipientUserId,
                   u.email AS recipientEmail,
                   u.display_name AS recipientDisplayName,
                   e.sender_user_id AS senderUserId,
                   e.sender_name AS senderName,
                   e.category,
                   e.title,
                   e.body,
                   (e.encrypted_payload IS NOT NULL AND e.encrypted_payload <> '') AS hasPayload,
                   e.payload_preview AS payloadPreview,
                   e.grant_id AS grantId,
                   (e.grant_id IS NOT NULL) AS hasGrant,
                   e.is_read AS isRead,
                   e.read_at AS readAt,
                   e.claimed_at AS claimedAt,
                   e.created_at AS createdAt
            FROM user_envelopes e
            LEFT JOIN users u ON u.id = e.recipient_user_id
            WHERE e.admin_deleted_at IS NULL
            ORDER BY e.created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<UserEnvelopeResponse> listSentEnvelopes(
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM user_envelopes WHERE admin_deleted_at IS NULL")
    long countAllEnvelopes();

    @Update("""
            UPDATE user_envelopes
            SET user_deleted_at = NOW()
            WHERE id = #{id}::uuid
              AND recipient_user_id = #{userId}::uuid
              AND is_read = TRUE
              AND user_deleted_at IS NULL
            """)
    int softDeleteByUser(@Param("id") UUID id, @Param("userId") UUID userId);

    @Update("""
            UPDATE user_envelopes
            SET user_deleted_at = NOW()
            WHERE recipient_user_id = #{userId}::uuid
              AND is_read = TRUE
              AND user_deleted_at IS NULL
            """)
    int softDeleteAllReadByUser(@Param("userId") UUID userId);

    @Update("""
            UPDATE user_envelopes
            SET admin_deleted_at = NOW()
            WHERE id = #{id}::uuid
              AND is_read = TRUE
              AND admin_deleted_at IS NULL
            """)
    int softDeleteByAdmin(@Param("id") UUID id);

    @Update("""
            UPDATE user_envelopes
            SET admin_deleted_at = NOW()
            WHERE is_read = TRUE
              AND admin_deleted_at IS NULL
            """)
    int softDeleteAllReadByAdmin();

    @Delete("""
            DELETE FROM user_envelopes
            WHERE id = #{id}::uuid
              AND user_deleted_at IS NOT NULL
              AND admin_deleted_at IS NOT NULL
            """)
    int purgeMutuallyDeletedById(@Param("id") UUID id);

    @Delete("""
            DELETE FROM user_envelopes
            WHERE recipient_user_id = #{userId}::uuid
              AND user_deleted_at IS NOT NULL
              AND admin_deleted_at IS NOT NULL
            """)
    int purgeMutuallyDeletedByRecipient(@Param("userId") UUID userId);

    @Delete("""
            DELETE FROM user_envelopes
            WHERE user_deleted_at IS NOT NULL
              AND admin_deleted_at IS NOT NULL
            """)
    int purgeMutuallyDeletedAll();
}
