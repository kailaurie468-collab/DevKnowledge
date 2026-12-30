package com.devknowledge.service.ws;

import java.util.UUID;

/**
 * 实时 WebSocket 事件发布契约（跨模块共享接口，由 WebSocket 会话管理模块提供具体实现）。
 */
public interface RealtimeEventPublisher {

    /**
     * 向指定用户的活跃 WebSocket 连接推送事件。
     *
     * @param userId  目标用户 ID
     * @param type    事件类型（如 {@code "chat.message"}、{@code "inbox.new"}）
     * @param payload 事件载荷对象
     */
    void pushToUser(UUID userId, String type, Object payload);

    /**
     * 向所有在线管理员的 WebSocket 连接广播事件。
     *
     * @param type    事件类型
     * @param payload 事件载荷对象
     */
    void pushToAdmins(String type, Object payload);

    /**
     * 判断指定用户当前是否存在活跃的 WebSocket 连接。
     *
     * @param userId 用户 ID
     * @return 是否在线
     */
    boolean isUserOnline(UUID userId);
}
