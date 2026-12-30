package com.devknowledge.service.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Sinks;
import reactor.util.concurrent.Queues;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * WebSocket 活跃会话注册中心与实时事件发布实现。
 * <ul>
 *     <li>按 {@code userId -> (sessionId -> SessionHandle)} 跟踪同一用户的多标签页并发连接；</li>
 *     <li>单独维护在线管理员 {@code adminUserIds} 集合，支持毫秒级向管理员广播；</li>
 *     <li>基于有界缓冲 {@link Sinks.Many} 与 {@link Sinks.EmitFailureHandler} 对 {@code FAIL_NON_SERIALIZED} 做短重试，
 *         确保高并发推送零阻塞且不因单客户端异常抛出影响主业务流程。</li>
 * </ul>
 */
@Service
public class WsSessionRegistry implements RealtimeEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(WsSessionRegistry.class);
    private static final int OUTBOUND_BUFFER_CAPACITY = 256;
    private static final int MAX_NON_SERIALIZED_RETRIES = 32;

    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<UUID, ConcurrentHashMap<String, SessionHandle>> userSessions = new ConcurrentHashMap<>();
    private final Set<UUID> adminUserIds = ConcurrentHashMap.newKeySet();

    public WsSessionRegistry(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
    }

    /**
     * 注册一条新的 WebSocket 会话并返回句柄（持有出站 Sink）。
     */
    public SessionHandle register(UUID userId, String sessionId, boolean admin) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("userId 和 sessionId 不能为空");
        }
        Sinks.Many<String> sink = Sinks.many()
                .unicast()
                .onBackpressureBuffer(Queues.<String>get(OUTBOUND_BUFFER_CAPACITY).get());
        SessionHandle handle = new SessionHandle(sessionId, userId, admin, sink);

        userSessions.compute(userId, (uid, existing) -> {
            ConcurrentHashMap<String, SessionHandle> map = existing != null ? existing : new ConcurrentHashMap<>();
            SessionHandle prev = map.put(sessionId, handle);
            if (prev != null && prev != handle) {
                prev.sink().tryEmitComplete();
            }
            if (admin) {
                adminUserIds.add(uid);
            }
            return map;
        });

        log.debug("WS 会话已注册: userId={}, sessionId={}, admin={}", userId, sessionId, admin);
        return handle;
    }

    /**
     * 注销指定会话并安全完结其出站 Sink。
     */
    public void unregister(UUID userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        userSessions.computeIfPresent(userId, (uid, map) -> {
            SessionHandle removed = map.remove(sessionId);
            if (removed != null) {
                removed.sink().tryEmitComplete();
            }
            if (map.isEmpty()) {
                adminUserIds.remove(uid);
                return null;
            }
            boolean stillAdmin = map.values().stream().anyMatch(SessionHandle::admin);
            if (!stillAdmin) {
                adminUserIds.remove(uid);
            }
            return map;
        });
        log.debug("WS 会话已注销: userId={}, sessionId={}", userId, sessionId);
    }

    /**
     * 向指定单条连接推送事件（用于 connected 确认、pong 心跳回应等）。
     */
    public void sendToSession(SessionHandle handle, String type, Object payload) {
        if (handle == null || type == null || type.isBlank()) {
            return;
        }
        String json = serializeEnvelope(type, payload);
        if (json != null) {
            emitToHandle(handle, json);
        }
    }

    @Override
    public void pushToUser(UUID userId, String type, Object payload) {
        if (userId == null || type == null || type.isBlank()) {
            return;
        }
        ConcurrentHashMap<String, SessionHandle> sessions = userSessions.get(userId);
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        String json = serializeEnvelope(type, payload);
        if (json == null) {
            return;
        }
        for (SessionHandle handle : sessions.values()) {
            emitToHandle(handle, json);
        }
    }

    @Override
    public void pushToAdmins(String type, Object payload) {
        if (type == null || type.isBlank() || adminUserIds.isEmpty()) {
            return;
        }
        String json = serializeEnvelope(type, payload);
        if (json == null) {
            return;
        }
        for (UUID adminId : adminUserIds) {
            ConcurrentHashMap<String, SessionHandle> sessions = userSessions.get(adminId);
            if (sessions == null || sessions.isEmpty()) {
                continue;
            }
            for (SessionHandle handle : sessions.values()) {
                if (handle.admin()) {
                    emitToHandle(handle, json);
                }
            }
        }
    }

    @Override
    public boolean isUserOnline(UUID userId) {
        if (userId == null) {
            return false;
        }
        ConcurrentHashMap<String, SessionHandle> sessions = userSessions.get(userId);
        return sessions != null && !sessions.isEmpty();
    }

    public boolean hasOnlineAdmin() {
        return !adminUserIds.isEmpty();
    }

    public int getActiveSessionCount() {
        return userSessions.values().stream().mapToInt(Map::size).sum();
    }

    private String serializeEnvelope(String type, Object payload) {
        try {
            Map<String, Object> envelope = new LinkedHashMap<>(3);
            envelope.put("type", type);
            envelope.put("timestamp", Instant.now().toString());
            envelope.put("payload", payload != null ? payload : Map.of());
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            log.warn("WS 事件序列化失败: type={}, err={}", type, ex.getMessage());
            return null;
        }
    }

    private void emitToHandle(SessionHandle handle, String payloadJson) {
        AtomicInteger retries = new AtomicInteger(0);
        Sinks.EmitFailureHandler retryOnNonSerialized = (signalType, emitResult) -> {
            if (emitResult == Sinks.EmitResult.FAIL_NON_SERIALIZED
                    && retries.incrementAndGet() <= MAX_NON_SERIALIZED_RETRIES) {
                LockSupport.parkNanos(20_000L);
                return true;
            }
            return false;
        };
        try {
            handle.sink().emitNext(payloadJson, retryOnNonSerialized);
        } catch (Sinks.EmissionException ex) {
            Sinks.EmitResult reason = ex.getReason();
            if (reason == Sinks.EmitResult.FAIL_TERMINATED || reason == Sinks.EmitResult.FAIL_CANCELLED) {
                unregister(handle.userId(), handle.sessionId());
            } else {
                log.debug("WS 消息发射跳过: userId={}, sessionId={}, reason={}",
                        handle.userId(), handle.sessionId(), reason);
            }
        }
    }

    /**
     * 活跃 WebSocket 会话句柄。
     */
    public record SessionHandle(
            String sessionId,
            UUID userId,
            boolean admin,
            Sinks.Many<String> sink) {
    }
}
