package com.devknowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.controller.InboxController;
import com.devknowledge.controller.WsTicketController;
import com.devknowledge.dto.AdminPageResponse;
import com.devknowledge.dto.AdminSendEnvelopeRequest;
import com.devknowledge.dto.AiConfigRequest;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.EnvelopeRevealResponse;
import com.devknowledge.dto.ProviderInfo;
import com.devknowledge.dto.SupportChatMessageResponse;
import com.devknowledge.dto.SupportChatThreadResponse;
import com.devknowledge.dto.UserEnvelopeResponse;
import com.devknowledge.mapper.SupportChatMessageMapper;
import com.devknowledge.mapper.SupportChatThreadMapper;
import com.devknowledge.mapper.UserEnvelopeMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.PlatformAiChannel;
import com.devknowledge.model.SupportChatMessage;
import com.devknowledge.model.SupportChatThread;
import com.devknowledge.model.User;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.UserEnvelope;
import com.devknowledge.model.UserTokenGrant;
import com.devknowledge.model.UuidTypeHandler;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.chat.SupportChatService;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import com.devknowledge.service.inbox.EnvelopeDeliverRequest;
import com.devknowledge.service.inbox.InboxService;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.ws.AppWebSocketHandler;
import com.devknowledge.service.ws.RealtimeEventPublisher;
import com.devknowledge.service.ws.WsSessionRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 实时通信（WebSocket 基础设施 + 双向客服聊天 + 开发者信封收件箱）核心单元测试。
 */
@ExtendWith(MockitoExtension.class)
class CommunicationAndInboxTest {

    private static final String TEST_AES_KEY = "devknowledge-test-master-key-32bytes!";

    private ObjectMapper objectMapper;
    private EncryptionService encryptionService;
    private ReactiveCacheClient cacheClient;
    private WsSessionRegistry sessionRegistry;

    @Mock
    private SupportChatThreadMapper threadMapper;
    @Mock
    private SupportChatMessageMapper messageMapper;
    @Mock
    private UserEnvelopeMapper envelopeMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private AiConfigService aiConfigService;
    @Mock
    private AdminAccessService adminAccessService;
    @Mock
    private RealtimeEventPublisher mockPublisher;

    @BeforeAll
    static void initMyBatisTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, SupportChatThread.class);
        TableInfoHelper.initTableInfo(assistant, SupportChatMessage.class);
        TableInfoHelper.initTableInfo(assistant, UserEnvelope.class);
        TableInfoHelper.initTableInfo(assistant, User.class);
    }

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().findAndRegisterModules();
        encryptionService = new EncryptionService(TEST_AES_KEY);
        cacheClient = new ReactiveCacheClient((org.springframework.data.redis.core.ReactiveStringRedisTemplate) null, objectMapper);
        sessionRegistry = new WsSessionRegistry(objectMapper);
    }

    // ==================== 1. WebSocket Session Registry ====================

    @Test
    void wsSessionRegistryTracksMultiTabUsersAdminsAndConcurrentEmits() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();

        WsSessionRegistry.SessionHandle userTab1 = sessionRegistry.register(userId, "u-tab-1", false);
        WsSessionRegistry.SessionHandle userTab2 = sessionRegistry.register(userId, "u-tab-2", false);
        WsSessionRegistry.SessionHandle adminTab = sessionRegistry.register(adminId, "a-tab-1", true);

        assertTrue(sessionRegistry.isUserOnline(userId));
        assertTrue(sessionRegistry.isUserOnline(adminId));
        assertTrue(sessionRegistry.hasOnlineAdmin());
        assertEquals(3, sessionRegistry.getActiveSessionCount());

        List<String> tab1Msgs = new CopyOnWriteArrayList<>();
        List<String> tab2Msgs = new CopyOnWriteArrayList<>();
        List<String> adminMsgs = new CopyOnWriteArrayList<>();
        userTab1.sink().asFlux().subscribe(tab1Msgs::add);
        userTab2.sink().asFlux().subscribe(tab2Msgs::add);
        adminTab.sink().asFlux().subscribe(adminMsgs::add);

        sessionRegistry.pushToUser(userId, "inbox.new", Map.of("title", "欢迎"));
        assertEquals(1, tab1Msgs.size());
        assertEquals(1, tab2Msgs.size());
        assertTrue(adminMsgs.isEmpty());

        JsonNode parsed = objectMapper.readTree(tab1Msgs.get(0));
        assertEquals("inbox.new", parsed.path("type").asText());
        assertEquals("欢迎", parsed.path("payload").path("title").asText());

        sessionRegistry.pushToAdmins("chat.message", Map.of("content", "你好开发者"));
        assertEquals(1, adminMsgs.size());
        assertEquals(1, tab1Msgs.size());

        // 并发推送验证 EmitFailureHandler 线程安全无丢包/异常
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch latch = new CountDownLatch(20);
        for (int i = 0; i < 20; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    sessionRegistry.pushToUser(userId, "chat.message", Map.of("seq", idx));
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(21, tab1Msgs.size());

        sessionRegistry.unregister(userId, "u-tab-1");
        assertTrue(sessionRegistry.isUserOnline(userId));
        sessionRegistry.unregister(userId, "u-tab-2");
        assertFalse(sessionRegistry.isUserOnline(userId));
        sessionRegistry.unregister(adminId, "a-tab-1");
        assertFalse(sessionRegistry.hasOnlineAdmin());
    }

    // ==================== 2. AppWebSocketHandler 安全与心跳 ====================

    @Test
    void wsHandlerRejectsDisallowedOriginWith4001() {
        AppWebSocketHandler handler = new AppWebSocketHandler(
                sessionRegistry, cacheClient, objectMapper, List.of("http://localhost:5173"));

        WebSocketSession session = mockWebSocketSession(
                "sess-bad-origin",
                "ws://localhost:8080/api/ws/connect?ticket=abc",
                "https://evil.example.com",
                Flux.empty(),
                new ArrayList<>());

        handler.handle(session).block(Duration.ofSeconds(3));

        ArgumentCaptor<CloseStatus> statusCaptor = ArgumentCaptor.forClass(CloseStatus.class);
        verify(session).close(statusCaptor.capture());
        assertEquals(4001, statusCaptor.getValue().getCode());
        assertEquals(0, sessionRegistry.getActiveSessionCount());
    }

    @Test
    void wsHandlerAllowsProxyStrippedOriginWithValidTicketAndForwardedHostSameOrigin() throws Exception {
        AppWebSocketHandler handler = new AppWebSocketHandler(
                sessionRegistry, cacheClient, objectMapper, List.of("http://localhost:5173"));

        // 场景 A：反向代理（Caddy/Cloudflare）剥离 Origin 头，但持有合法 30s 一次性 Ticket -> 应正常放行
        UUID userId = UUID.randomUUID();
        String ticket = "proxy-stripped-origin-ticket";
        cacheClient.put(
                AppWebSocketHandler.TICKET_CACHE_PREFIX + ticket,
                new AppWebSocketHandler.TicketPrincipal(userId, false),
                Duration.ofSeconds(30)).block();

        Sinks.Many<WebSocketMessage> inbound = Sinks.many().unicast().onBackpressureBuffer();
        List<String> sentFrames = new CopyOnWriteArrayList<>();
        WebSocketSession session = mockWebSocketSession(
                "sess-null-origin",
                "ws://127.0.0.1:8080/api/ws/connect?ticket=" + ticket,
                null,
                inbound.asFlux(),
                sentFrames);

        var sub = handler.handle(session).subscribe();
        long deadline = System.currentTimeMillis() + 2000;
        while (!sessionRegistry.isUserOnline(userId) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(sessionRegistry.isUserOnline(userId));
        assertTrue(sentFrames.stream().anyMatch(f -> f.contains("\"type\":\"connected\"")));
        inbound.tryEmitComplete();
        sub.dispose();

        // 场景 B：代理改写 Host 为 127.0.0.1:8080 但透传 X-Forwarded-Host + X-Forwarded-Proto -> 同源应放行
        HttpHeaders proxyHeaders = new HttpHeaders();
        proxyHeaders.set(HttpHeaders.HOST, "127.0.0.1:8080");
        proxyHeaders.set("X-Forwarded-Host", "demo.trycloudflare.com");
        proxyHeaders.set("X-Forwarded-Proto", "https");
        assertTrue(handler.isOriginAllowed(
                "https://demo.trycloudflare.com",
                URI.create("ws://127.0.0.1:8080/api/ws/connect"),
                proxyHeaders));
        assertFalse(handler.isOriginAllowed(
                "https://evil.example.com",
                URI.create("ws://127.0.0.1:8080/api/ws/connect"),
                proxyHeaders));
    }

    @Test
    void wsHandlerConsumesTicketSingleUseAndRepliesPong() throws Exception {
        AppWebSocketHandler handler = new AppWebSocketHandler(
                sessionRegistry, cacheClient, objectMapper, List.of("http://localhost:5173"));

        UUID userId = UUID.randomUUID();
        String ticket = "valid-one-time-ticket-123";
        cacheClient.put(
                AppWebSocketHandler.TICKET_CACHE_PREFIX + ticket,
                new AppWebSocketHandler.TicketPrincipal(userId, true),
                Duration.ofSeconds(30)).block();

        Sinks.Many<WebSocketMessage> inbound = Sinks.many().unicast().onBackpressureBuffer();
        List<String> sentFrames = new CopyOnWriteArrayList<>();

        WebSocketSession session1 = mockWebSocketSession(
                "sess-ok-1",
                "ws://localhost:8080/api/ws/connect?ticket=" + ticket,
                "http://localhost:5173",
                inbound.asFlux(),
                sentFrames);

        // 模拟客户端发送 ping 后关闭连接
        var sub = handler.handle(session1).subscribe();
        long connectDeadline = System.currentTimeMillis() + 2000;
        while (!sessionRegistry.isUserOnline(userId) && System.currentTimeMillis() < connectDeadline) {
            Thread.sleep(10);
        }
        assertTrue(sessionRegistry.isUserOnline(userId));
        assertTrue(sessionRegistry.hasOnlineAdmin());

        inbound.tryEmitNext(textMessage("{\"type\":\"ping\"}"));
        inbound.tryEmitComplete();

        // 等待 Reactor 结束清理
        long deadline = System.currentTimeMillis() + 2000;
        while (!sub.isDisposed() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }

        assertFalse(sessionRegistry.isUserOnline(userId));
        assertTrue(sentFrames.stream().anyMatch(f -> f.contains("\"type\":\"connected\"")));
        assertTrue(sentFrames.stream().anyMatch(f -> f.contains("\"type\":\"pong\"")));

        // 同一 ticket 二次重放必须被 4001 拒绝
        WebSocketSession session2 = mockWebSocketSession(
                "sess-replay-2",
                "ws://localhost:8080/api/ws/connect?ticket=" + ticket,
                "http://localhost:5173",
                Flux.empty(),
                new ArrayList<>());
        handler.handle(session2).block(Duration.ofSeconds(3));

        ArgumentCaptor<CloseStatus> statusCaptor = ArgumentCaptor.forClass(CloseStatus.class);
        verify(session2).close(statusCaptor.capture());
        assertEquals(4001, statusCaptor.getValue().getCode());
    }

    @Test
    void wsTicketControllerIssuesRandomTicketStoredInCache() {
        UUID userId = UUID.randomUUID();
        when(adminAccessService.isAdmin("Bearer admin-jwt")).thenReturn(true);

        WsTicketController controller = new WsTicketController(cacheClient, adminAccessService);
        var auth = new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList());

        var response = controller.issueTicket("Bearer admin-jwt")
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block(Duration.ofSeconds(3));

        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertNotNull(response.getBody());
        String ticket = (String) response.getBody().get("ticket");
        assertNotNull(ticket);
        assertTrue(ticket.length() >= 40);

        AppWebSocketHandler.TicketPrincipal stored = cacheClient
                .get(AppWebSocketHandler.TICKET_CACHE_PREFIX + ticket, AppWebSocketHandler.TicketPrincipal.class)
                .block(Duration.ofSeconds(3));
        assertNotNull(stored);
        assertEquals(userId, stored.userId());
        assertTrue(stored.admin());
    }

    // ==================== 3. SupportChatService ====================

    @Test
    void supportChatServiceSendUserMessageAndAdminReplyPushRealtimeEvents() {
        UUID userId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID threadId = UUID.randomUUID();

        SupportChatThread existingThread = new SupportChatThread();
        existingThread.setId(threadId);
        existingThread.setUserId(userId);
        existingThread.setStatus("OPEN");
        existingThread.setUserUnreadCount(0);
        existingThread.setAdminUnreadCount(0);
        existingThread.setCreatedAt(Instant.now());
        existingThread.setUpdatedAt(Instant.now());

        User user = new User();
        user.setId(userId);
        user.setEmail("alice@example.com");
        user.setDisplayName("Alice");

        User admin = new User();
        admin.setId(adminId);
        admin.setEmail("dev@example.com");
        admin.setDisplayName("主开发者");

        when(threadMapper.selectOne(any())).thenReturn(existingThread);
        when(threadMapper.selectById(threadId)).thenReturn(existingThread);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(userMapper.selectById(adminId)).thenReturn(admin);

        SupportChatService service = new SupportChatService(
                threadMapper, messageMapper, userMapper, mockPublisher);

        SupportChatMessageResponse userMsg = service.sendUserMessage(userId, "请问支持私有部署吗？")
                .block(Duration.ofSeconds(3));
        assertNotNull(userMsg);
        assertEquals("USER", userMsg.getSenderRole());
        assertEquals("Alice", userMsg.getSenderName());
        verify(messageMapper, times(1)).insert(any(SupportChatMessage.class));
        verify(threadMapper, times(1)).incrementAdminUnreadAndUpdatePreview(eq(threadId), eq("请问支持私有部署吗？"));
        verify(mockPublisher, times(1)).pushToAdmins(eq("chat.message"), any());
        verify(mockPublisher, times(1)).pushToUser(eq(userId), eq("chat.message"), any());

        SupportChatMessageResponse adminMsg = service.sendAdminReply(adminId, threadId, "支持的，提供 Docker Compose 一键部署")
                .block(Duration.ofSeconds(3));
        assertNotNull(adminMsg);
        assertEquals("ADMIN", adminMsg.getSenderRole());
        assertEquals("主开发者", adminMsg.getSenderName());
        verify(threadMapper, times(1)).incrementUserUnreadAndUpdatePreview(eq(threadId), contains("Docker Compose"));
        verify(mockPublisher, times(2)).pushToUser(eq(userId), eq("chat.message"), any());
        verify(mockPublisher, times(2)).pushToAdmins(eq("chat.message"), any());

        service.markMyThreadRead(userId).block(Duration.ofSeconds(3));
        verify(threadMapper).resetUserUnread(threadId);
        verify(messageMapper).markMessagesReadByRole(threadId, "ADMIN");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> userReadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mockPublisher).pushToUser(eq(userId), eq("chat.read"), userReadCaptor.capture());
        assertEquals("USER", userReadCaptor.getValue().get("readBy"));
        assertNotNull(userReadCaptor.getValue().get("readAt"));
        assertDoesNotThrow(() -> Instant.parse(String.valueOf(userReadCaptor.getValue().get("readAt"))));

        service.markAdminThreadRead(threadId).block(Duration.ofSeconds(3));
        verify(threadMapper).resetAdminUnread(threadId);
        verify(messageMapper).markMessagesReadByRole(threadId, "USER");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> adminReadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mockPublisher, times(2)).pushToUser(eq(userId), eq("chat.read"), adminReadCaptor.capture());
        Map<String, Object> adminReadPayload = adminReadCaptor.getAllValues().get(1);
        assertEquals("ADMIN", adminReadPayload.get("readBy"));
        assertNotNull(adminReadPayload.get("readAt"));
        assertDoesNotThrow(() -> Instant.parse(String.valueOf(adminReadPayload.get("readAt"))));
    }

    @Test
    void supportChatListAdminThreadsEnrichesOnlineStatus() {
        UUID onlineUser = UUID.randomUUID();
        UUID offlineUser = UUID.randomUUID();
        SupportChatThreadResponse t1 = SupportChatThreadResponse.builder()
                .id(UUID.randomUUID()).userId(onlineUser).userEmail("online@test.com").build();
        SupportChatThreadResponse t2 = SupportChatThreadResponse.builder()
                .id(UUID.randomUUID()).userId(offlineUser).userEmail("offline@test.com").build();

        when(threadMapper.listAdminThreads(isNull(), eq(20), eq(0))).thenReturn(List.of(t1, t2));
        when(threadMapper.countAdminThreads(isNull())).thenReturn(2L);
        when(mockPublisher.isUserOnline(onlineUser)).thenReturn(true);
        when(mockPublisher.isUserOnline(offlineUser)).thenReturn(false);

        SupportChatService service = new SupportChatService(
                threadMapper, messageMapper, userMapper, mockPublisher);

        AdminPageResponse<SupportChatThreadResponse> page = service.listAdminThreads(null, 1, 20)
                .block(Duration.ofSeconds(3));
        assertNotNull(page);
        assertEquals(2, page.getItems().size());
        assertTrue(page.getItems().get(0).isUserOnline());
        assertFalse(page.getItems().get(1).isUserOnline());
    }

    // ==================== 4. InboxService ====================

    @Test
    void inboxDeliverEnvelopeEncryptsApiKeyMasksPreviewAndPushesWsEvent() {
        UUID recipientId = UUID.randomUUID();
        String plainKey = "sk-deepseek-secret-9876543210abcd";

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);

        UUID envelopeId = service.deliverEnvelopeSync(EnvelopeDeliverRequest.builder()
                .recipientUserId(recipientId)
                .senderName("DevKnowledge 团队")
                .category("PRIZE")
                .title("恭喜抽中 100K 体验额度")
                .body("您的体验 API Key 已送达，请点击一键导入。")
                .apiKey(plainKey)
                .provider("deepseek")
                .baseUrl("https://api.deepseek.com/v1")
                .modelName("deepseek-chat")
                .tokenAmount(100_000L)
                .build());

        assertNotNull(envelopeId);

        ArgumentCaptor<UserEnvelope> envCaptor = ArgumentCaptor.forClass(UserEnvelope.class);
        verify(envelopeMapper).insert(envCaptor.capture());
        UserEnvelope saved = envCaptor.getValue();

        assertEquals(envelopeId, saved.getId());
        assertEquals(recipientId, saved.getRecipientUserId());
        assertNotNull(saved.getEncryptedPayload());
        // 密文绝不能包含明文 Key
        assertFalse(saved.getEncryptedPayload().contains(plainKey));
        // 脱敏预览必须包含额度、厂商和掩码且不含明文 Key
        assertNotNull(saved.getPayloadPreview());
        assertTrue(saved.getPayloadPreview().contains("100K Token"));
        assertTrue(saved.getPayloadPreview().contains("deepseek"));
        assertFalse(saved.getPayloadPreview().contains(plainKey));

        // WS 推送的 inbox.new 载荷中绝不含明文 Key
        ArgumentCaptor<Object> wsCaptor = ArgumentCaptor.forClass(Object.class);
        verify(mockPublisher).pushToUser(eq(recipientId), eq("inbox.new"), wsCaptor.capture());
        String wsJson = assertDoesNotThrow(() -> objectMapper.writeValueAsString(wsCaptor.getValue()));
        assertFalse(wsJson.contains(plainKey));
        assertTrue(wsJson.contains("\"hasPayload\":true"));
    }

    @Test
    void inboxListNeverDecryptsAndRevealEnforcesOwnership() {
        UUID ownerId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID envelopeId = UUID.randomUUID();
        String plainKey = "sk-live-secret-abcdef123456";

        EncryptionService spyEncryption = spy(encryptionService);
        InboxService service = new InboxService(
                envelopeMapper, userMapper, spyEncryption, aiConfigService, mockPublisher, objectMapper);

        // 列表接口绝不触发解密
        UserEnvelopeResponse listRow = UserEnvelopeResponse.builder()
                .id(envelopeId)
                .recipientUserId(ownerId)
                .title("测试信封")
                .body("正文")
                .hasPayload(true)
                .payloadPreview("deepseek · sk-****3456")
                .isRead(false)
                .createdAt(Instant.now())
                .build();
        when(envelopeMapper.listUserEnvelopes(ownerId, 20, 0)).thenReturn(List.of(listRow));
        when(envelopeMapper.countUserEnvelopes(ownerId)).thenReturn(1L);

        AdminPageResponse<UserEnvelopeResponse> page = service.listEnvelopes(ownerId, 1, 20)
                .block(Duration.ofSeconds(3));
        assertNotNull(page);
        assertEquals(1, page.getItems().size());
        verify(spyEncryption, never()).decrypt(any());

        // 准备一条真实加密的信封实体
        String cipher = encryptionService.encrypt(
                "{\"apiKey\":\"" + plainKey + "\",\"provider\":\"deepseek\",\"baseUrl\":\"https://api.deepseek.com/v1\",\"modelName\":\"deepseek-chat\",\"tokenAmount\":200000}");
        UserEnvelope stored = new UserEnvelope();
        stored.setId(envelopeId);
        stored.setRecipientUserId(ownerId);
        stored.setTitle("奖品信封");
        stored.setBody("正文");
        stored.setEncryptedPayload(cipher);
        stored.setPayloadPreview("200K Token · deepseek · sk-****3456");
        stored.setIsRead(false);
        when(envelopeMapper.selectById(envelopeId)).thenReturn(stored);

        // 非收件人查看 -> 403 AccessDeniedException
        assertThrows(AccessDeniedException.class,
                () -> service.revealPayload(otherUserId, envelopeId).block(Duration.ofSeconds(3)));

        // 不存在的信封 -> 404 NoSuchElementException
        UUID missingId = UUID.randomUUID();
        when(envelopeMapper.selectById(missingId)).thenReturn(null);
        assertThrows(NoSuchElementException.class,
                () -> service.revealPayload(ownerId, missingId).block(Duration.ofSeconds(3)));

        // 收件人本人查看 -> 正确解密并自动标已读
        EnvelopeRevealResponse revealed = service.revealPayload(ownerId, envelopeId)
                .block(Duration.ofSeconds(3));
        assertNotNull(revealed);
        assertEquals(plainKey, revealed.getApiKey());
        assertEquals("deepseek", revealed.getProvider());
        assertEquals(200_000L, revealed.getTokenAmount());
        verify(envelopeMapper, times(1)).updateById(any(UserEnvelope.class));
    }

    @Test
    void inboxImportToAiConfigPreservesExistingActiveWhenActivateIsFalse() {
        UUID userId = UUID.randomUUID();
        UUID envelopeId = UUID.randomUUID();
        UUID existingConfigId = UUID.randomUUID();
        UUID newConfigId = UUID.randomUUID();
        String plainKey = "sk-prize-key-000111222333";

        String cipher = encryptionService.encrypt(
                "{\"apiKey\":\"" + plainKey + "\",\"provider\":\"deepseek\",\"baseUrl\":\"https://api.deepseek.com/v1\",\"modelName\":\"deepseek-chat\",\"tokenAmount\":1000000}");

        UserEnvelope stored = new UserEnvelope();
        stored.setId(envelopeId);
        stored.setRecipientUserId(userId);
        stored.setTitle("1M 进阶额度奖励");
        stored.setBody("请查收");
        stored.setEncryptedPayload(cipher);
        stored.setIsRead(true);

        UserAiConfig prevActive = new UserAiConfig();
        prevActive.setId(existingConfigId);
        prevActive.setUserId(userId);
        prevActive.setIsActive(true);

        AiConfigResponse created = new AiConfigResponse();
        created.setId(newConfigId);
        created.setProvider("deepseek");
        created.setModel("deepseek-chat");
        created.setIsActive(true);

        when(envelopeMapper.selectById(envelopeId)).thenReturn(stored);
        when(aiConfigService.getProviders()).thenReturn(List.of(
                new ProviderInfo("deepseek", "https://api.deepseek.com/v1", List.of("deepseek-chat"))));
        when(aiConfigService.getActiveConfigEntity(userId)).thenReturn(prevActive);
        when(aiConfigService.updateConfig(eq(userId), any(AiConfigRequest.class))).thenReturn(Mono.just(created));
        when(aiConfigService.switchConfig(userId, existingConfigId)).thenReturn(Mono.empty());

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);

        InboxService.ImportAiConfigResult result = service
                .importPayloadToAiConfig(userId, envelopeId, false, null)
                .block(Duration.ofSeconds(3));

        assertNotNull(result);
        assertEquals(envelopeId, result.getEnvelopeId());
        assertNotNull(result.getClaimedAt());
        assertEquals(Boolean.FALSE, result.getAiConfig().getIsActive());

        ArgumentCaptor<AiConfigRequest> reqCaptor = ArgumentCaptor.forClass(AiConfigRequest.class);
        verify(aiConfigService).updateConfig(eq(userId), reqCaptor.capture());
        assertEquals(plainKey, reqCaptor.getValue().getApiKey());
        assertEquals("deepseek", reqCaptor.getValue().getProvider());
        verify(aiConfigService).switchConfig(userId, existingConfigId);
        verify(envelopeMapper).updateById(argThat((UserEnvelope patch) ->
                envelopeId.equals(patch.getId()) && patch.getClaimedAt() != null));
    }

    @Test
    void inboxAdminBroadcastInsertsForAllUsersAndPushesOnlyToOnlineUsers() {
        UUID adminId = UUID.randomUUID();
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();

        User user1 = new User();
        user1.setId(u1);
        User user2 = new User();
        user2.setId(u2);

        when(userMapper.selectList(any())).thenReturn(List.of(user1, user2));
        when(mockPublisher.isUserOnline(u1)).thenReturn(true);
        when(mockPublisher.isUserOnline(u2)).thenReturn(false);

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);

        AdminSendEnvelopeRequest req = AdminSendEnvelopeRequest.builder()
                .broadcastAll(true)
                .title("版本更新公告")
                .body("新增站内实时对话与开发者信封功能。")
                .build();

        InboxService.AdminSendResult result = service.sendFromAdmin(adminId, req)
                .block(Duration.ofSeconds(3));

        assertNotNull(result);
        assertEquals(2, result.getSentCount());
        assertTrue(result.isBroadcast());
        verify(envelopeMapper, times(2)).insert(any(UserEnvelope.class));
        verify(mockPublisher, times(1)).pushToUser(eq(u1), eq("inbox.new"), any());
        verify(mockPublisher, never()).pushToUser(eq(u2), anyString(), any());
    }

    @Test
    void inboxDeliverEnvelopeDefersWsPushToAfterCommitAndSkipsOnRollback() {
        UUID recipientId = UUID.randomUUID();
        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);

        // 1. 事务提交场景：事务内不立即推 WS，afterCommit 触发后才推送
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.deliverEnvelopeSync(EnvelopeDeliverRequest.builder()
                    .recipientUserId(recipientId)
                    .title("事务提交测试")
                    .body("正文")
                    .build());

            verify(envelopeMapper, times(1)).insert(any(UserEnvelope.class));
            verify(mockPublisher, never()).pushToUser(any(), anyString(), any());

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(TransactionSynchronization::afterCommit);
            verify(mockPublisher, times(1)).pushToUser(eq(recipientId), eq("inbox.new"), any());
        } finally {
            TransactionSynchronizationManager.clear();
        }

        // 2. 事务回滚场景：不触发 afterCommit 则绝不发出幽灵 WS 通知
        UUID rolledBackRecipient = UUID.randomUUID();
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.deliverEnvelopeSync(EnvelopeDeliverRequest.builder()
                    .recipientUserId(rolledBackRecipient)
                    .title("事务回滚测试")
                    .body("正文")
                    .build());
            // 模拟事务回滚（跳过 afterCommit 直接清理同步器）
        } finally {
            TransactionSynchronizationManager.clear();
        }
        verify(mockPublisher, never()).pushToUser(eq(rolledBackRecipient), anyString(), any());
    }

    @Test
    void inboxAdminManagedBroadcastUsesPreloadedChannelBatchIdAndSkipsSingleUserFailure() {
        UUID adminId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        UUID u3 = UUID.randomUUID();

        User user1 = new User();
        user1.setId(u1);
        User user2 = new User();
        user2.setId(u2);
        User user3 = new User();
        user3.setId(u3);

        PlatformAiChannel channel = new PlatformAiChannel();
        channel.setId(channelId);
        channel.setProvider("deepseek");
        channel.setDefaultModel("deepseek-chat");
        channel.setEnabled(true);

        PlatformTokenGrantService grantService = mock(PlatformTokenGrantService.class);
        when(grantService.findEnabledChannelSync(channelId)).thenReturn(channel);

        List<UUID> capturedBatchIds = new ArrayList<>();
        when(grantService.issueGrantForPreloadedChannelSync(
                any(UUID.class), eq(channel), eq("全员福利"), eq(500_000L),
                eq(PlatformTokenGrantService.SOURCE_ADMIN_GIFT), any(UUID.class),
                isNull(), eq(30), eq(adminId), eq("管理员信封广播赠送")))
                .thenAnswer(inv -> {
                    UUID recipientId = inv.getArgument(0);
                    UUID batchId = inv.getArgument(5);
                    capturedBatchIds.add(batchId);
                    if (u2.equals(recipientId)) {
                        throw new RuntimeException("simulated single user grant error");
                    }
                    UserTokenGrant g = new UserTokenGrant();
                    g.setId(UUID.randomUUID());
                    g.setUserId(recipientId);
                    g.setChannelId(channelId);
                    return g;
                });

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        SimpleTransactionStatus batchStatus = new SimpleTransactionStatus();
        List<SimpleTransactionStatus> nestedStatuses = new ArrayList<>();
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(inv -> {
            TransactionDefinition def = inv.getArgument(0);
            if (def.getPropagationBehavior() == TransactionDefinition.PROPAGATION_NESTED) {
                SimpleTransactionStatus ns = new SimpleTransactionStatus();
                nestedStatuses.add(ns);
                return ns;
            }
            return batchStatus;
        });

        when(userMapper.selectList(any())).thenReturn(List.of(user1, user2, user3));
        when(mockPublisher.isUserOnline(u1)).thenReturn(true);
        when(mockPublisher.isUserOnline(u3)).thenReturn(true);

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);
        service.setPlatformTokenGrantService(grantService);
        service.setTransactionManager(txManager);

        AdminSendEnvelopeRequest req = AdminSendEnvelopeRequest.builder()
                .broadcastAll(true)
                .title("全员福利")
                .body("每人赠送 500K 托管额度")
                .grantManagedTokens(true)
                .grantChannelId(channelId)
                .tokenAmount(500_000L)
                .grantExpiresInDays(30)
                .build();

        InboxService.AdminSendResult result = service.sendFromAdmin(adminId, req)
                .block(Duration.ofSeconds(3));

        assertNotNull(result);
        assertTrue(result.isBroadcast());
        assertEquals(2, result.getSentCount());
        assertEquals(3, capturedBatchIds.size());
        assertNotNull(capturedBatchIds.get(0));
        assertEquals(capturedBatchIds.get(0), capturedBatchIds.get(1));
        assertEquals(capturedBatchIds.get(0), capturedBatchIds.get(2));

        // 消除每用户 N+1：广播必须走 issueGrantForPreloadedChannelSync 而非 issueGrantSync
        verify(grantService, never()).issueGrantSync(any(), any(), any(), anyLong(), any(), any(), any(), any(), any(), any());
        verify(envelopeMapper, times(2)).insert(any(UserEnvelope.class));
        // u2 的 savepoint 回滚，但整批外层事务照常提交
        assertEquals(3, nestedStatuses.size());
        verify(txManager).rollback(nestedStatuses.get(1));
        verify(txManager).commit(batchStatus);
        // 仅成功投递的在线用户收到 WS 通知，失败用户 u2 绝不发通知
        verify(mockPublisher, times(1)).pushToUser(eq(u1), eq("inbox.new"), any());
        verify(mockPublisher, times(1)).pushToUser(eq(u3), eq("inbox.new"), any());
        verify(mockPublisher, never()).pushToUser(eq(u2), anyString(), any());
    }

    @Test
    void inboxAdminBroadcastEnforcesIdempotencyKeyDedupAndReleasesLockOnPrePersistenceError() {
        UUID adminId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();

        User user1 = new User();
        user1.setId(u1);
        User user2 = new User();
        user2.setId(u2);

        PlatformAiChannel channel = new PlatformAiChannel();
        channel.setId(channelId);
        channel.setProvider("deepseek");
        channel.setDefaultModel("deepseek-chat");
        channel.setEnabled(true);

        PlatformTokenGrantService grantService = mock(PlatformTokenGrantService.class);
        when(grantService.findEnabledChannelSync(channelId)).thenReturn(channel);
        List<UUID> issuedBatchIds = new ArrayList<>();
        when(grantService.issueGrantForPreloadedChannelSync(
                any(UUID.class), eq(channel), anyString(), eq(200_000L),
                eq(PlatformTokenGrantService.SOURCE_ADMIN_GIFT), any(UUID.class),
                isNull(), isNull(), eq(adminId), eq("管理员信封广播赠送")))
                .thenAnswer(inv -> {
                    issuedBatchIds.add(inv.getArgument(5));
                    UserTokenGrant g = new UserTokenGrant();
                    g.setId(UUID.randomUUID());
                    g.setUserId(inv.getArgument(0));
                    g.setChannelId(channelId);
                    return g;
                });

        when(userMapper.selectList(any())).thenReturn(List.of(user1, user2));
        when(mockPublisher.isUserOnline(any())).thenReturn(false);

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);
        service.setPlatformTokenGrantService(grantService);
        service.setReactiveCacheClient(cacheClient);

        // 1. 携带同 idempotencyKey：首次成功并映射到确定性 UUID batchId，二次重复直接返回 409 CONFLICT
        String clientKey = "550e8400-e29b-41d4-a716-446655440000";
        AdminSendEnvelopeRequest withKeyReq = AdminSendEnvelopeRequest.builder()
                .broadcastAll(true)
                .idempotencyKey(clientKey)
                .title("双十一全员福利")
                .body("赠送 200K 托管额度")
                .grantManagedTokens(true)
                .grantChannelId(channelId)
                .tokenAmount(200_000L)
                .build();

        InboxService.AdminSendResult first = service.sendFromAdmin(adminId, withKeyReq).block(Duration.ofSeconds(3));
        assertNotNull(first);
        assertEquals(2, first.getSentCount());
        assertEquals(List.of(UUID.fromString(clientKey), UUID.fromString(clientKey)), issuedBatchIds);

        ResponseStatusException dupKeyEx = assertThrows(ResponseStatusException.class,
                () -> service.sendFromAdmin(adminId, withKeyReq).block(Duration.ofSeconds(3)));
        assertEquals(HttpStatus.CONFLICT, dupKeyEx.getStatusCode());
        assertTrue(dupKeyEx.getReason() != null && dupKeyEx.getReason().contains("请勿重复操作"));
        verify(envelopeMapper, times(2)).insert(any(UserEnvelope.class));

        // 2. 不传 idempotencyKey：120s 内容哈希防重拦截重复提交返回 409
        AdminSendEnvelopeRequest noKeyReq = AdminSendEnvelopeRequest.builder()
                .broadcastAll(true)
                .title("系统维护公告")
                .body("今晚 23:00 升级数据库")
                .build();
        InboxService.AdminSendResult firstNoKey = service.sendFromAdmin(adminId, noKeyReq).block(Duration.ofSeconds(3));
        assertNotNull(firstNoKey);
        assertEquals(2, firstNoKey.getSentCount());

        ResponseStatusException dupNoKeyEx = assertThrows(ResponseStatusException.class,
                () -> service.sendFromAdmin(adminId, noKeyReq).block(Duration.ofSeconds(3)));
        assertEquals(HttpStatus.CONFLICT, dupNoKeyEx.getStatusCode());
        verify(envelopeMapper, times(4)).insert(any(UserEnvelope.class));

        // 3. 入库前发生非预期异常时释放幂等锁，允许同 idempotencyKey 重试成功
        when(userMapper.selectList(any()))
                .thenThrow(new RuntimeException("transient db hiccup"))
                .thenReturn(List.of(user1));
        AdminSendEnvelopeRequest retryReq = AdminSendEnvelopeRequest.builder()
                .broadcastAll(true)
                .idempotencyKey("campaign-retry-key-001")
                .title("重试公告")
                .body("验证入库前异常释放锁")
                .build();
        assertThrows(RuntimeException.class,
                () -> service.sendFromAdmin(adminId, retryReq).block(Duration.ofSeconds(3)));

        InboxService.AdminSendResult retried = service.sendFromAdmin(adminId, retryReq).block(Duration.ofSeconds(3));
        assertNotNull(retried);
        assertEquals(1, retried.getSentCount());
    }

    @Test
    void inboxUserDeleteEnforcesReadOwnershipSoftDeleteAndMutuallyDeletedPurge() {
        UUID ownerId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID unreadId = UUID.randomUUID();
        UUID readId = UUID.randomUUID();
        UUID deletedId = UUID.randomUUID();

        String cipher = encryptionService.encrypt(
                "{\"apiKey\":\"sk-deleted-test-123456\",\"provider\":\"deepseek\",\"baseUrl\":\"https://api.deepseek.com/v1\",\"modelName\":\"deepseek-chat\"}");

        UserEnvelope unread = new UserEnvelope();
        unread.setId(unreadId);
        unread.setRecipientUserId(ownerId);
        unread.setTitle("未读信封");
        unread.setBody("正文");
        unread.setIsRead(false);

        UserEnvelope read = new UserEnvelope();
        read.setId(readId);
        read.setRecipientUserId(ownerId);
        read.setTitle("已读信封");
        read.setBody("正文");
        read.setIsRead(true);

        UserEnvelope userDeleted = new UserEnvelope();
        userDeleted.setId(deletedId);
        userDeleted.setRecipientUserId(ownerId);
        userDeleted.setTitle("已删除信封");
        userDeleted.setBody("正文");
        userDeleted.setEncryptedPayload(cipher);
        userDeleted.setIsRead(true);
        userDeleted.setUserDeletedAt(Instant.now());

        when(envelopeMapper.selectById(unreadId)).thenReturn(unread);
        when(envelopeMapper.selectById(readId)).thenReturn(read);
        when(envelopeMapper.selectById(deletedId)).thenReturn(userDeleted);
        when(envelopeMapper.softDeleteByUser(readId, ownerId)).thenReturn(1);
        when(envelopeMapper.softDeleteAllReadByUser(ownerId)).thenReturn(3);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(inv -> new SimpleTransactionStatus());

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);
        service.setTransactionManager(txManager);

        // 1. 删除未读信封 -> 409 CONFLICT
        ResponseStatusException unreadEx = assertThrows(ResponseStatusException.class,
                () -> service.deleteUserEnvelope(ownerId, unreadId).block(Duration.ofSeconds(3)));
        assertEquals(HttpStatus.CONFLICT, unreadEx.getStatusCode());
        verify(envelopeMapper, never()).softDeleteByUser(eq(unreadId), any());

        // 2. 删除他人信封 -> 403 AccessDeniedException
        assertThrows(AccessDeniedException.class,
                () -> service.deleteUserEnvelope(otherUserId, readId).block(Duration.ofSeconds(3)));
        verify(envelopeMapper, never()).softDeleteByUser(eq(readId), eq(otherUserId));

        // 3. 删除本人已读信封 -> 事务内先软删用户侧再触发互删物理清理
        service.deleteUserEnvelope(ownerId, readId).block(Duration.ofSeconds(3));
        InOrder order = inOrder(envelopeMapper);
        order.verify(envelopeMapper).softDeleteByUser(readId, ownerId);
        order.verify(envelopeMapper).purgeMutuallyDeletedById(readId);

        // 4. 并发更新 0 行 -> 404 NoSuchElementException，且不调用互删物理清理
        UUID raceId = UUID.randomUUID();
        UserEnvelope raceEnv = new UserEnvelope();
        raceEnv.setId(raceId);
        raceEnv.setRecipientUserId(ownerId);
        raceEnv.setIsRead(true);
        when(envelopeMapper.selectById(raceId)).thenReturn(raceEnv);
        when(envelopeMapper.softDeleteByUser(raceId, ownerId)).thenReturn(0);
        assertThrows(NoSuchElementException.class,
                () -> service.deleteUserEnvelope(ownerId, raceId).block(Duration.ofSeconds(3)));
        verify(envelopeMapper, never()).purgeMutuallyDeletedById(raceId);

        // 5. 一键清空全部已读 -> 返回正确计数并按收件人清理双方均已删记录
        Integer clearedCount = service.deleteAllReadUserEnvelopes(ownerId).block(Duration.ofSeconds(3));
        assertEquals(3, clearedCount);
        InOrder clearOrder = inOrder(envelopeMapper);
        clearOrder.verify(envelopeMapper).softDeleteAllReadByUser(ownerId);
        clearOrder.verify(envelopeMapper).purgeMutuallyDeletedByRecipient(ownerId);

        // 6. 已软删信封无法 reveal / import / markRead / 重复删除 -> 均报 404 NoSuchElementException
        assertThrows(NoSuchElementException.class,
                () -> service.revealPayload(ownerId, deletedId).block(Duration.ofSeconds(3)));
        assertThrows(NoSuchElementException.class,
                () -> service.importPayloadToAiConfig(ownerId, deletedId, true, null).block(Duration.ofSeconds(3)));
        assertThrows(NoSuchElementException.class,
                () -> service.markRead(ownerId, deletedId).block(Duration.ofSeconds(3)));
        assertThrows(NoSuchElementException.class,
                () -> service.deleteUserEnvelope(ownerId, deletedId).block(Duration.ofSeconds(3)));
    }

    @Test
    void inboxAdminDeleteEnforcesReadStateSoftDeletePurgeAndNotFound() {
        UUID unreadId = UUID.randomUUID();
        UUID readId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();
        UUID alreadyDeletedId = UUID.randomUUID();

        UserEnvelope unread = new UserEnvelope();
        unread.setId(unreadId);
        unread.setRecipientUserId(UUID.randomUUID());
        unread.setIsRead(false);

        UserEnvelope read = new UserEnvelope();
        read.setId(readId);
        read.setRecipientUserId(UUID.randomUUID());
        read.setIsRead(true);

        UserEnvelope adminDeleted = new UserEnvelope();
        adminDeleted.setId(alreadyDeletedId);
        adminDeleted.setRecipientUserId(UUID.randomUUID());
        adminDeleted.setIsRead(true);
        adminDeleted.setAdminDeletedAt(Instant.now());

        when(envelopeMapper.selectById(unreadId)).thenReturn(unread);
        when(envelopeMapper.selectById(readId)).thenReturn(read);
        when(envelopeMapper.selectById(missingId)).thenReturn(null);
        when(envelopeMapper.selectById(alreadyDeletedId)).thenReturn(adminDeleted);
        when(envelopeMapper.softDeleteByAdmin(readId)).thenReturn(1);
        when(envelopeMapper.softDeleteAllReadByAdmin()).thenReturn(5);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(inv -> new SimpleTransactionStatus());

        InboxService service = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, mockPublisher, objectMapper);
        service.setTransactionManager(txManager);

        // 1. 删除收件人未读发件记录 -> 409 CONFLICT
        ResponseStatusException unreadEx = assertThrows(ResponseStatusException.class,
                () -> service.deleteAdminSentEnvelope(unreadId).block(Duration.ofSeconds(3)));
        assertEquals(HttpStatus.CONFLICT, unreadEx.getStatusCode());
        verify(envelopeMapper, never()).softDeleteByAdmin(unreadId);

        // 2. 删除收件人已读发件记录 -> 事务内先软删管理侧再触发互删物理清理
        service.deleteAdminSentEnvelope(readId).block(Duration.ofSeconds(3));
        InOrder order = inOrder(envelopeMapper);
        order.verify(envelopeMapper).softDeleteByAdmin(readId);
        order.verify(envelopeMapper).purgeMutuallyDeletedById(readId);

        // 3. 删除不存在或已被管理员软删的记录 -> 404 NoSuchElementException
        assertThrows(NoSuchElementException.class,
                () -> service.deleteAdminSentEnvelope(missingId).block(Duration.ofSeconds(3)));
        assertThrows(NoSuchElementException.class,
                () -> service.deleteAdminSentEnvelope(alreadyDeletedId).block(Duration.ofSeconds(3)));

        // 4. 一键清空全部已读发件记录 -> 返回正确计数并触发全表互删物理清理
        Integer clearedCount = service.deleteAllReadAdminSentEnvelopes().block(Duration.ofSeconds(3));
        assertEquals(5, clearedCount);
        InOrder clearOrder = inOrder(envelopeMapper);
        clearOrder.verify(envelopeMapper).softDeleteAllReadByAdmin();
        clearOrder.verify(envelopeMapper).purgeMutuallyDeletedAll();
    }

    @Test
    void inboxControllerDeleteEndpointsReturnExpectedBodiesAndRequireAdmin() {
        UUID userId = UUID.randomUUID();
        UUID envelopeId = UUID.randomUUID();
        var userAuth = new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList());

        InboxService mockInboxService = mock(InboxService.class);
        when(mockInboxService.deleteUserEnvelope(userId, envelopeId)).thenReturn(Mono.empty());
        when(mockInboxService.deleteAllReadUserEnvelopes(userId)).thenReturn(Mono.just(2));
        when(mockInboxService.deleteAdminSentEnvelope(envelopeId)).thenReturn(Mono.empty());
        when(mockInboxService.deleteAllReadAdminSentEnvelopes()).thenReturn(Mono.just(4));
        when(adminAccessService.isAdmin("Bearer admin-jwt")).thenReturn(true);
        when(adminAccessService.isAdmin("Bearer user-jwt")).thenReturn(false);

        InboxController controller = new InboxController(mockInboxService, adminAccessService);

        var userDelResp = controller.deleteEnvelope(envelopeId)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth))
                .block(Duration.ofSeconds(3));
        assertNotNull(userDelResp);
        assertEquals(HttpStatus.OK, userDelResp.getStatusCode());
        assertEquals(Map.of("deleted", true), userDelResp.getBody());

        var userClearResp = controller.deleteAllReadEnvelopes()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth))
                .block(Duration.ofSeconds(3));
        assertNotNull(userClearResp);
        assertEquals(HttpStatus.OK, userClearResp.getStatusCode());
        assertEquals(Map.of("deletedCount", 2), userClearResp.getBody());

        var adminDelResp = controller.deleteAdminSentEnvelope("Bearer admin-jwt", envelopeId)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth))
                .block(Duration.ofSeconds(3));
        assertNotNull(adminDelResp);
        assertEquals(HttpStatus.OK, adminDelResp.getStatusCode());
        assertEquals(Map.of("deleted", true), adminDelResp.getBody());

        var adminClearResp = controller.deleteAllReadAdminSentEnvelopes("Bearer admin-jwt")
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth))
                .block(Duration.ofSeconds(3));
        assertNotNull(adminClearResp);
        assertEquals(HttpStatus.OK, adminClearResp.getStatusCode());
        assertEquals(Map.of("deletedCount", 4), adminClearResp.getBody());

        // 非管理员访问管理员删除端点 -> 403 FORBIDDEN
        ResponseStatusException forbiddenDel = assertThrows(ResponseStatusException.class,
                () -> controller.deleteAdminSentEnvelope("Bearer user-jwt", envelopeId)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth))
                        .block(Duration.ofSeconds(3)));
        assertEquals(HttpStatus.FORBIDDEN, forbiddenDel.getStatusCode());

        ResponseStatusException forbiddenClear = assertThrows(ResponseStatusException.class,
                () -> controller.deleteAllReadAdminSentEnvelopes("Bearer user-jwt")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth))
                        .block(Duration.ofSeconds(3)));
        assertEquals(HttpStatus.FORBIDDEN, forbiddenClear.getStatusCode());
    }

    // ==================== 测试辅助 ====================

    private WebSocketSession mockWebSocketSession(
            String sessionId,
            String uri,
            String origin,
            Flux<WebSocketMessage> inbound,
            List<String> sentSink) {
        WebSocketSession session = mock(WebSocketSession.class);
        HttpHeaders headers = new HttpHeaders();
        if (origin != null) {
            headers.setOrigin(origin);
        }
        HandshakeInfo handshakeInfo = new HandshakeInfo(URI.create(uri), headers, Mono.empty(), null);
        lenient().when(session.getId()).thenReturn(sessionId);
        lenient().when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
        lenient().when(session.receive()).thenReturn(inbound);
        lenient().when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());
        lenient().when(session.textMessage(anyString())).thenAnswer(inv -> textMessage(inv.getArgument(0)));
        lenient().when(session.send(any())).thenAnswer(inv -> {
            org.reactivestreams.Publisher<WebSocketMessage> publisher = inv.getArgument(0);
            return Flux.from(publisher)
                    .doOnNext(msg -> sentSink.add(msg.getPayloadAsText()))
                    .then();
        });
        return session;
    }

    private WebSocketMessage textMessage(String text) {
        return new WebSocketMessage(
                WebSocketMessage.Type.TEXT,
                DefaultDataBufferFactory.sharedInstance.wrap(text.getBytes(StandardCharsets.UTF_8)));
    }
}
