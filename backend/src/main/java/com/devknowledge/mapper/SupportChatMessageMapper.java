package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.SupportChatMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.util.UUID;

/**
 * 站内双向客服/开发者对话消息 Mapper（support_chat_messages）。
 */
@Mapper
public interface SupportChatMessageMapper extends BaseMapper<SupportChatMessage> {

    @Update("""
            UPDATE support_chat_messages
            SET read_at = NOW()
            WHERE thread_id = #{threadId}::uuid
              AND sender_role = #{senderRole}
              AND read_at IS NULL
            """)
    int markMessagesReadByRole(
            @Param("threadId") UUID threadId,
            @Param("senderRole") String senderRole);
}
