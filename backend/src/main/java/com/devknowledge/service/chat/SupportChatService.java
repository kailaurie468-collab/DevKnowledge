package com.devknowledge.service.chat;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.SupportChatMessageResponse;
import com.devknowledge.dto.SupportChatThreadResponse;
import com.devknowledge.mapper.SupportChatMessageMapper;
import com.devknowledge.mapper.SupportChatThreadMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.SupportChatMessage;
import com.devknowledge.model.SupportChatThread;
import com.devknowledge.model.User;
import com.devknowledge.service.ws.RealtimeEventPublisher;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 站内双向实时客服/开发者对话服务。
 * 所有数据库访问均包装在 {@link Schedulers#boundedElastic()} 中，严禁阻塞 Netty 事件循环；
 * 消息落库后通过 {@link RealtimeEventPublisher} 推送至在线对端及同账号多标签页。
 */
@Service
@RequiredArgsConstructor
public class SupportChatService {

    private static final Logger log = LoggerFactory.getLogger(SupportChatService.class);

    public static final String ROLE_USER = "USER";
    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_SYSTEM = "SYSTEM";
    public static final String STATUS_OPEN = "OPEN";

    private static final int MAX_MESSAGE_LENGTH = 4000;
    private static final int MAX_PREVIEW_LENGTH = 180;
    private static final int DEFAULT_MESSAGE_LIMIT = 50;
    private static final int MAX_MESSAGE_LIMIT = 100;
    private static final int MAX_PAGE_SIZE = 100;

    private final SupportChatThreadMapper threadMapper;
    private final SupportChatMessageMapper messageMapper;
    private final UserMapper userMapper;
    private final RealtimeEventPublisher realtimeEventPublisher;

    // ==================== 用户端 API ====================

    /**
     * 获取或自动创建当前用户的 1:1 开发者对话会话。
     */
    public Mono<SupportChatThreadResponse> getOrCreateMyThread(UUID userId) {
        return Mono.fromCallable(() -> {
            SupportChatThread thread = getOrCreateThreadSync(userId);
            User user = userMapper.selectById(userId);
            return SupportChatThreadResponse.fromEntity(
                    thread,
                    user != null ? user.getEmail() : null,
                    user != null ? user.getDisplayName() : null,
                    realtimeEventPublisher.isUserOnline(userId));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询当前用户会话的历史消息（按时间升序返回，支持 beforeId 向上翻页）。
     */
    public Mono<List<SupportChatMessageResponse>> listMyMessages(UUID userId, int limit, UUID beforeId) {
        return Mono.fromCallable(() -> {
            SupportChatThread thread = getOrCreateThreadSync(userId);
            return listMessagesForThreadSync(thread.getId(), limit, beforeId);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 用户发送消息：落库、更新会话预览与管理员未读数，并实时推送至在线管理员与用户其他标签页。
     */
    public Mono<SupportChatMessageResponse> sendUserMessage(UUID userId, String rawContent) {
        String content = validateMessageContent(rawContent);
        return Mono.fromCallable(() -> {
            SupportChatThread thread = getOrCreateThreadSync(userId);
            Instant now = Instant.now();

            SupportChatMessage msg = new SupportChatMessage();
            msg.setId(UUID.randomUUID());
            msg.setThreadId(thread.getId());
            msg.setSenderId(userId);
            msg.setSenderRole(ROLE_USER);
            msg.setContent(content);
            msg.setCreatedAt(now);
            messageMapper.insert(msg);

            String preview = buildPreview(content);
            threadMapper.incrementAdminUnreadAndUpdatePreview(thread.getId(), preview);

            int nextAdminUnread = (thread.getAdminUnreadCount() != null ? thread.getAdminUnreadCount() : 0) + 1;
            int currentUserUnread = thread.getUserUnreadCount() != null ? thread.getUserUnreadCount() : 0;

            User user = userMapper.selectById(userId);
            String senderName = resolveUserDisplayName(user, "用户");
            SupportChatMessageResponse response = SupportChatMessageResponse.fromEntity(msg, senderName);

            Map<String, Object> wsPayload = buildChatMessageEventPayload(
                    thread.getId(),
                    userId,
                    user != null ? user.getEmail() : null,
                    user != null ? user.getDisplayName() : null,
                    response,
                    preview,
                    now,
                    currentUserUnread,
                    nextAdminUnread);

            publishSafely(() -> realtimeEventPublisher.pushToAdmins("chat.message", wsPayload));
            publishSafely(() -> realtimeEventPublisher.pushToUser(userId, "chat.message", wsPayload));
            return response;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 用户标记自己会话为已读：清零 user_unread_count 并同步推送 chat.read 事件。
     */
    public Mono<Void> markMyThreadRead(UUID userId) {
        return Mono.fromRunnable(() -> {
            SupportChatThread thread = findThreadByUserIdSync(userId);
            if (thread == null) {
                return;
            }
            threadMapper.resetUserUnread(thread.getId());
            messageMapper.markMessagesReadByRole(thread.getId(), ROLE_ADMIN);

            Map<String, Object> payload = Map.of(
                    "threadId", thread.getId().toString(),
                    "userId", userId.toString(),
                    "readBy", ROLE_USER,
                    "userUnreadCount", 0,
                    "readAt", Instant.now().toString()
            );
            publishSafely(() -> realtimeEventPublisher.pushToUser(userId, "chat.read", payload));
            publishSafely(() -> realtimeEventPublisher.pushToAdmins("chat.read", payload));
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    // ==================== 管理员端 API ====================

    /**
     * 管理员分页查询全部用户对话会话列表（支持按邮箱/昵称/最新消息预览搜索，含实时在线态）。
     */
    public Mono<AdminPageResponse<SupportChatThreadResponse>> listAdminThreads(String keyword, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        int offset = (safePage - 1) * safeSize;
        String keywordPattern = buildLikePattern(keyword);

        return Mono.fromCallable(() -> {
            List<SupportChatThreadResponse> items = threadMapper.listAdminThreads(keywordPattern, safeSize, offset);
            long total = threadMapper.countAdminThreads(keywordPattern);
            for (SupportChatThreadResponse item : items) {
                item.setUserOnline(realtimeEventPublisher.isUserOnline(item.getUserId()));
            }
            int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
            return new AdminPageResponse<>(
                    items,
                    safePage,
                    safeSize,
                    total,
                    totalPages,
                    safePage < totalPages,
                    safePage > 1);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员查看指定会话的消息列表。
     */
    public Mono<List<SupportChatMessageResponse>> listThreadMessages(UUID threadId, int limit, UUID beforeId) {
        return Mono.fromCallable(() -> {
            requireThreadSync(threadId);
            return listMessagesForThreadSync(threadId, limit, beforeId);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员回复指定会话：落库、递增用户未读数，并实时推送至目标用户及管理员其他标签页。
     */
    public Mono<SupportChatMessageResponse> sendAdminReply(UUID adminUserId, UUID threadId, String rawContent) {
        String content = validateMessageContent(rawContent);
        return Mono.fromCallable(() -> {
            SupportChatThread thread = requireThreadSync(threadId);
            Instant now = Instant.now();

            SupportChatMessage msg = new SupportChatMessage();
            msg.setId(UUID.randomUUID());
            msg.setThreadId(thread.getId());
            msg.setSenderId(adminUserId);
            msg.setSenderRole(ROLE_ADMIN);
            msg.setContent(content);
            msg.setCreatedAt(now);
            messageMapper.insert(msg);

            String preview = buildPreview(content);
            threadMapper.incrementUserUnreadAndUpdatePreview(thread.getId(), preview);

            int nextUserUnread = (thread.getUserUnreadCount() != null ? thread.getUserUnreadCount() : 0) + 1;
            int currentAdminUnread = thread.getAdminUnreadCount() != null ? thread.getAdminUnreadCount() : 0;

            User admin = adminUserId != null ? userMapper.selectById(adminUserId) : null;
            User targetUser = userMapper.selectById(thread.getUserId());
            String senderName = resolveAdminDisplayName(admin);
            SupportChatMessageResponse response = SupportChatMessageResponse.fromEntity(msg, senderName);

            Map<String, Object> wsPayload = buildChatMessageEventPayload(
                    thread.getId(),
                    thread.getUserId(),
                    targetUser != null ? targetUser.getEmail() : null,
                    targetUser != null ? targetUser.getDisplayName() : null,
                    response,
                    preview,
                    now,
                    nextUserUnread,
                    currentAdminUnread);

            publishSafely(() -> realtimeEventPublisher.pushToUser(thread.getUserId(), "chat.message", wsPayload));
            publishSafely(() -> realtimeEventPublisher.pushToAdmins("chat.message", wsPayload));
            return response;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 管理员将指定会话标记已读：清零 admin_unread_count 并同步已读回执。
     */
    public Mono<Void> markAdminThreadRead(UUID threadId) {
        return Mono.fromRunnable(() -> {
            SupportChatThread thread = requireThreadSync(threadId);
            threadMapper.resetAdminUnread(thread.getId());
            messageMapper.markMessagesReadByRole(thread.getId(), ROLE_USER);

            Map<String, Object> payload = Map.of(
                    "threadId", thread.getId().toString(),
                    "userId", thread.getUserId().toString(),
                    "readBy", ROLE_ADMIN,
                    "adminUnreadCount", 0,
                    "readAt", Instant.now().toString()
            );
            publishSafely(() -> realtimeEventPublisher.pushToAdmins("chat.read", payload));
            publishSafely(() -> realtimeEventPublisher.pushToUser(thread.getUserId(), "chat.read", payload));
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 管理员侧所有会话未读消息总数（用于后台角标展示）。
     */
    public Mono<Long> getAdminTotalUnreadCount() {
        return Mono.fromCallable(threadMapper::sumAdminUnreadCount)
                .subscribeOn(Schedulers.boundedElastic());
    }

    // ==================== 内部辅助 ====================

    private SupportChatThread findThreadByUserIdSync(UUID userId) {
        return threadMapper.selectOne(
                new LambdaQueryWrapper<SupportChatThread>()
                        .eq(SupportChatThread::getUserId, userId));
    }

    private SupportChatThread getOrCreateThreadSync(UUID userId) {
        SupportChatThread existing = findThreadByUserIdSync(userId);
        if (existing != null) {
            return existing;
        }
        Instant now = Instant.now();
        SupportChatThread created = new SupportChatThread();
        created.setId(UUID.randomUUID());
        created.setUserId(userId);
        created.setStatus(STATUS_OPEN);
        created.setUserUnreadCount(0);
        created.setAdminUnreadCount(0);
        created.setCreatedAt(now);
        created.setUpdatedAt(now);
        try {
            threadMapper.insert(created);
            return created;
        } catch (DuplicateKeyException race) {
            SupportChatThread concurrent = findThreadByUserIdSync(userId);
            if (concurrent != null) {
                return concurrent;
            }
            throw race;
        }
    }

    private SupportChatThread requireThreadSync(UUID threadId) {
        SupportChatThread thread = threadMapper.selectById(threadId);
        if (thread == null) {
            throw new NoSuchElementException("对话会话不存在");
        }
        return thread;
    }

    private List<SupportChatMessageResponse> listMessagesForThreadSync(UUID threadId, int rawLimit, UUID beforeId) {
        int limit = rawLimit <= 0 ? DEFAULT_MESSAGE_LIMIT : Math.min(rawLimit, MAX_MESSAGE_LIMIT);

        LambdaQueryWrapper<SupportChatMessage> wrapper = new LambdaQueryWrapper<SupportChatMessage>()
                .eq(SupportChatMessage::getThreadId, threadId);

        if (beforeId != null) {
            SupportChatMessage cursor = messageMapper.selectById(beforeId);
            if (cursor != null && threadId.equals(cursor.getThreadId()) && cursor.getCreatedAt() != null) {
                wrapper.lt(SupportChatMessage::getCreatedAt, cursor.getCreatedAt());
            }
        }

        wrapper.orderByDesc(SupportChatMessage::getCreatedAt)
                .last("LIMIT " + limit);

        List<SupportChatMessage> descMessages = messageMapper.selectList(wrapper);
        if (descMessages == null || descMessages.isEmpty()) {
            return List.of();
        }

        Map<UUID, User> senderMap = loadSenderMap(descMessages);
        List<SupportChatMessageResponse> result = new ArrayList<>(descMessages.size());
        for (SupportChatMessage msg : descMessages) {
            User sender = msg.getSenderId() != null ? senderMap.get(msg.getSenderId()) : null;
            String senderName = ROLE_ADMIN.equalsIgnoreCase(msg.getSenderRole())
                    ? resolveAdminDisplayName(sender)
                    : ROLE_SYSTEM.equalsIgnoreCase(msg.getSenderRole())
                            ? "系统"
                            : resolveUserDisplayName(sender, "用户");
            result.add(SupportChatMessageResponse.fromEntity(msg, senderName));
        }
        Collections.reverse(result);
        return result;
    }

    private Map<UUID, User> loadSenderMap(List<SupportChatMessage> messages) {
        Set<UUID> senderIds = messages.stream()
                .map(SupportChatMessage::getSenderId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (senderIds.isEmpty()) {
            return Map.of();
        }
        List<User> users = userMapper.selectBatchIds(senderIds);
        if (users == null || users.isEmpty()) {
            return Map.of();
        }
        Map<UUID, User> map = new HashMap<>(users.size());
        for (User u : users) {
            if (u != null && u.getId() != null) {
                map.put(u.getId(), u);
            }
        }
        return map;
    }

    private static Map<String, Object> buildChatMessageEventPayload(
            UUID threadId,
            UUID userId,
            String userEmail,
            String userDisplayName,
            SupportChatMessageResponse message,
            String preview,
            Instant lastMessageAt,
            int userUnreadCount,
            int adminUnreadCount) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("threadId", threadId.toString());
        payload.put("userId", userId.toString());
        payload.put("userEmail", userEmail);
        payload.put("userDisplayName", userDisplayName);
        payload.put("message", message);
        payload.put("lastMessagePreview", preview);
        payload.put("lastMessageAt", lastMessageAt.toString());
        payload.put("userUnreadCount", userUnreadCount);
        payload.put("adminUnreadCount", adminUnreadCount);
        return payload;
    }

    private static String validateMessageContent(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            throw new IllegalArgumentException("消息内容不能为空");
        }
        String trimmed = rawContent.trim();
        if (trimmed.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("消息长度不能超过 " + MAX_MESSAGE_LENGTH + " 字符");
        }
        return trimmed;
    }

    private static String buildPreview(String content) {
        String singleLine = content.replaceAll("\\s+", " ").trim();
        if (singleLine.length() <= MAX_PREVIEW_LENGTH) {
            return singleLine;
        }
        return singleLine.substring(0, MAX_PREVIEW_LENGTH) + "…";
    }

    private static String buildLikePattern(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String escaped = keyword.trim()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static String resolveUserDisplayName(User user, String fallback) {
        if (user == null) {
            return fallback;
        }
        if (user.getDisplayName() != null && !user.getDisplayName().isBlank()) {
            return user.getDisplayName().trim();
        }
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            return user.getEmail().trim();
        }
        return fallback;
    }

    private static String resolveAdminDisplayName(User admin) {
        if (admin != null && admin.getDisplayName() != null && !admin.getDisplayName().isBlank()) {
            return admin.getDisplayName().trim();
        }
        return "开发者";
    }

    private void publishSafely(Runnable action) {
        try {
            action.run();
        } catch (Exception ex) {
            log.warn("实时聊天 WS 事件推送失败(已忽略，消息已落库): err={}", ex.getMessage());
        }
    }
}
