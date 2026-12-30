package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/**
 * 站内 1:1 双向实时客服/开发者对话会话实体。
 * 对应表：support_chat_threads（每用户唯一一条会话）。
 */
@Data
@TableName(value = "support_chat_threads", autoResultMap = true)
public class SupportChatThread {

    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID userId;

    /** 会话状态：OPEN / CLOSED */
    private String status;

    private Instant lastMessageAt;

    private String lastMessagePreview;

    private Integer userUnreadCount;

    private Integer adminUnreadCount;

    private Instant createdAt;

    private Instant updatedAt;
}
