package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.dto.SupportChatThreadResponse;
import com.devknowledge.model.SupportChatThread;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

/**
 * 站内双向客服/开发者对话会话 Mapper（support_chat_threads）。
 */
@Mapper
public interface SupportChatThreadMapper extends BaseMapper<SupportChatThread> {

    @Select("""
            <script>
            SELECT t.id,
                   t.user_id AS userId,
                   u.email AS userEmail,
                   u.display_name AS userDisplayName,
                   t.status,
                   t.last_message_at AS lastMessageAt,
                   t.last_message_preview AS lastMessagePreview,
                   t.user_unread_count AS userUnreadCount,
                   t.admin_unread_count AS adminUnreadCount,
                   t.created_at AS createdAt,
                   t.updated_at AS updatedAt
            FROM support_chat_threads t
            LEFT JOIN users u ON u.id = t.user_id
            <where>
                <if test="keywordPattern != null and keywordPattern != ''">
                    (u.email ILIKE #{keywordPattern}
                     OR COALESCE(u.display_name, '') ILIKE #{keywordPattern}
                     OR COALESCE(t.last_message_preview, '') ILIKE #{keywordPattern})
                </if>
            </where>
            ORDER BY t.last_message_at DESC NULLS LAST, t.created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SupportChatThreadResponse> listAdminThreads(
            @Param("keywordPattern") String keywordPattern,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM support_chat_threads t
            LEFT JOIN users u ON u.id = t.user_id
            <where>
                <if test="keywordPattern != null and keywordPattern != ''">
                    (u.email ILIKE #{keywordPattern}
                     OR COALESCE(u.display_name, '') ILIKE #{keywordPattern}
                     OR COALESCE(t.last_message_preview, '') ILIKE #{keywordPattern})
                </if>
            </where>
            </script>
            """)
    long countAdminThreads(@Param("keywordPattern") String keywordPattern);

    @Select("SELECT COALESCE(SUM(admin_unread_count), 0) FROM support_chat_threads")
    long sumAdminUnreadCount();

    @Update("""
            UPDATE support_chat_threads
            SET last_message_at = NOW(),
                last_message_preview = #{preview},
                admin_unread_count = admin_unread_count + 1,
                updated_at = NOW()
            WHERE id = #{threadId}::uuid
            """)
    int incrementAdminUnreadAndUpdatePreview(
            @Param("threadId") UUID threadId,
            @Param("preview") String preview);

    @Update("""
            UPDATE support_chat_threads
            SET last_message_at = NOW(),
                last_message_preview = #{preview},
                user_unread_count = user_unread_count + 1,
                updated_at = NOW()
            WHERE id = #{threadId}::uuid
            """)
    int incrementUserUnreadAndUpdatePreview(
            @Param("threadId") UUID threadId,
            @Param("preview") String preview);

    @Update("""
            UPDATE support_chat_threads
            SET user_unread_count = 0,
                updated_at = NOW()
            WHERE id = #{threadId}::uuid
            """)
    int resetUserUnread(@Param("threadId") UUID threadId);

    @Update("""
            UPDATE support_chat_threads
            SET admin_unread_count = 0,
                updated_at = NOW()
            WHERE id = #{threadId}::uuid
            """)
    int resetAdminUnread(@Param("threadId") UUID threadId);
}
