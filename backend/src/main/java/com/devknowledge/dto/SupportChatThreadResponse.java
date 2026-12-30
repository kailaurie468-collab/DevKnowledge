package com.devknowledge.dto;

import com.devknowledge.model.SupportChatThread;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * 站内双向客服/开发者对话会话响应 DTO。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SupportChatThreadResponse {

    private UUID id;
    private UUID userId;
    private String userEmail;
    private String userDisplayName;
    private String status;
    private Instant lastMessageAt;
    private String lastMessagePreview;
    private int userUnreadCount;
    private int adminUnreadCount;
    private boolean userOnline;
    private Instant createdAt;
    private Instant updatedAt;

    public static SupportChatThreadResponse fromEntity(
            SupportChatThread thread,
            String userEmail,
            String userDisplayName,
            boolean userOnline) {
        return SupportChatThreadResponse.builder()
                .id(thread.getId())
                .userId(thread.getUserId())
                .userEmail(userEmail)
                .userDisplayName(userDisplayName)
                .status(thread.getStatus())
                .lastMessageAt(thread.getLastMessageAt())
                .lastMessagePreview(thread.getLastMessagePreview())
                .userUnreadCount(thread.getUserUnreadCount() != null ? thread.getUserUnreadCount() : 0)
                .adminUnreadCount(thread.getAdminUnreadCount() != null ? thread.getAdminUnreadCount() : 0)
                .userOnline(userOnline)
                .createdAt(thread.getCreatedAt())
                .updatedAt(thread.getUpdatedAt())
                .build();
    }
}
