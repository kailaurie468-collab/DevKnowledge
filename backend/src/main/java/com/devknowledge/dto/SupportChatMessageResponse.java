package com.devknowledge.dto;

import com.devknowledge.model.SupportChatMessage;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * 站内双向客服/开发者对话单条消息响应 DTO。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SupportChatMessageResponse {

    private UUID id;
    private UUID threadId;
    private UUID senderId;
    private String senderRole;
    private String senderName;
    private String content;
    private Instant readAt;
    private Instant createdAt;

    public static SupportChatMessageResponse fromEntity(SupportChatMessage msg, String senderName) {
        return SupportChatMessageResponse.builder()
                .id(msg.getId())
                .threadId(msg.getThreadId())
                .senderId(msg.getSenderId())
                .senderRole(msg.getSenderRole())
                .senderName(senderName)
                .content(msg.getContent())
                .readAt(msg.getReadAt())
                .createdAt(msg.getCreatedAt())
                .build();
    }
}
