package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 站内双向实时客服/开发者对话消息实体。
 * 对应表：support_chat_messages。
 */
@Data
@TableName(value = "support_chat_messages", autoResultMap = true)
public class SupportChatMessage {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID threadId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID senderId;

    /** 发送方角色：USER / ADMIN / SYSTEM */
    private String senderRole;

    private String content;

    private Instant readAt;

    private Instant createdAt;
}
