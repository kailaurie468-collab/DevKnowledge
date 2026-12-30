package com.devknowledge.service.grant;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.controller.SettingsController;
import com.devknowledge.dto.AiConfigRequest;
import com.devknowledge.dto.AiConfigResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminFulfillSpinRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinResponse;
import com.devknowledge.dto.TokenGrantDtos.AdminCreateGrantRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminPlatformChannelRequest;
import com.devknowledge.dto.TokenGrantDtos.AdminPlatformChannelResponse;
import com.devknowledge.mapper.LuckyWheelKeyPoolMapper;
import com.devknowledge.mapper.LuckyWheelPrizeMapper;
import com.devknowledge.mapper.LuckyWheelSpinMapper;
import com.devknowledge.mapper.PlatformAiChannelMapper;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.mapper.UserEnvelopeMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.mapper.UserTokenGrantMapper;
import com.devknowledge.model.LuckyWheelPrize;
import com.devknowledge.model.LuckyWheelSpin;
import com.devknowledge.model.PgJsonbTypeHandler;
import com.devknowledge.model.PlatformAiChannel;
import com.devknowledge.model.User;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.UserEnvelope;
import com.devknowledge.model.UserTokenGrant;
import com.devknowledge.model.UuidTypeHandler;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.security.OutboundUrlValidator;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.DemoService;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.LlmUsageCapture;
import com.devknowledge.service.ai.OpenAiCompatibleAdapter;
import com.devknowledge.service.inbox.EnvelopeDeliverRequest;
import com.devknowledge.service.inbox.EnvelopeDeliveryService;
import com.devknowledge.service.inbox.InboxService;
import com.devknowledge.service.redis.ReactiveCacheClient;
import com.devknowledge.service.wheel.LuckyWheelService;
import com.devknowledge.service.ws.RealtimeEventPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.validation.constraints.NotBlank;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import org.xml.sax.InputSource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.OutputStream;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PlatformTokenGrantService - 平台托管 Token 额度与全链路计费闭环")
class PlatformTokenGrantServiceTest {

    @Mock
    private PlatformAiChannelMapper channelMapper;

    @Mock
    private UserTokenGrantMapper grantMapper;

    @Mock
    private UserMapper userMapper;

    private EncryptionService encryptionService;
    private PlatformTokenGrantService grantService;

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, PlatformAiChannel.class);
        TableInfoHelper.initTableInfo(assistant, UserTokenGrant.class);
        TableInfoHelper.initTableInfo(assistant, UserAiConfig.class);
        TableInfoHelper.initTableInfo(assistant, UserEnvelope.class);
        TableInfoHelper.initTableInfo(assistant, LuckyWheelPrize.class);
        TableInfoHelper.initTableInfo(assistant, LuckyWheelSpin.class);
    }

    @BeforeEach
    void setUp() {
        encryptionService = new EncryptionService("test-managed-grant-aes-master-key-32b!");
        grantService = new PlatformTokenGrantService(
                channelMapper, grantMapper, userMapper, encryptionService, null, null);
    }

    private PlatformAiChannel buildChannel(UUID id, String rawApiKey, boolean enabled) {
        PlatformAiChannel ch = new PlatformAiChannel();
        ch.setId(id);
        ch.setName("DeepSeek 平台赞助池");
        ch.setProvider("deepseek");
        ch.setBaseUrl("https://api.deepseek.com/v1");
        ch.setEncryptedApiKey(encryptionService.encrypt(rawApiKey));
        ch.setDefaultModel("deepseek-chat");
        ch.setModels(List.of("deepseek-chat", "deepseek-reasoner"));
        ch.setMaxTokens(8192);
        ch.setEnabled(enabled);
        ch.setIsDefault(true);
        ch.setCreatedAt(Instant.now());
        ch.setUpdatedAt(Instant.now());
        return ch;
    }

    private UserTokenGrant buildGrant(UUID id, UUID userId, UUID channelId, long total, long used, String status, Instant expiresAt) {
        UserTokenGrant g = new UserTokenGrant();
        g.setId(id);
        g.setUserId(userId);
        g.setChannelId(channelId);
        g.setName("幸运转盘 · 1M 进阶额度");
        g.setTotalTokens(total);
        g.setUsedTokens(used);
        g.setStatus(status);
        g.setSource(PlatformTokenGrantService.SOURCE_LUCKY_WHEEL);
        g.setExpiresAt(expiresAt);
        g.setCreatedAt(Instant.now());
        g.setUpdatedAt(Instant.now());
        return g;
    }

    @Test
    @DisplayName("创建平台赞助通道时加密存储 API Key 且响应仅返回脱敏掩码；存在账本时禁止物理删除")
    void createChannelEncryptsKeyAndGuardsDelete() {
        when(channelMapper.listAllOrdered()).thenReturn(List.of());

        AdminPlatformChannelRequest req = new AdminPlatformChannelRequest();
        req.setName("官方 DeepSeek 赞助通道");
        req.setProvider("deepseek");
        req.setBaseUrl("https://api.deepseek.com/v1");
        req.setApiKey("sk-platform-master-key-987654321");
        req.setDefaultModel("deepseek-chat");
        req.setModels(List.of("deepseek-chat", "deepseek-reasoner"));
        req.setMaxTokens(8192);

        AdminPlatformChannelResponse created = grantService.createChannel(req).block();

        assertThat(created).isNotNull();
        assertThat(created.getApiKeyMasked()).doesNotContain("master-key-987654321");
        assertThat(created.isDefault()).isTrue();
        assertThat(created.getModels()).containsExactly("deepseek-chat", "deepseek-reasoner");

        ArgumentCaptor<PlatformAiChannel> captor = ArgumentCaptor.forClass(PlatformAiChannel.class);
        verify(channelMapper).insert(captor.capture());
        assertThat(captor.getValue().getEncryptedApiKey()).isNotEqualTo("sk-platform-master-key-987654321");
        assertThat(encryptionService.decrypt(captor.getValue().getEncryptedApiKey()))
                .isEqualTo("sk-platform-master-key-987654321");

        // 存在生效中账本时禁止物理删除
        UUID chId = captor.getValue().getId();
        when(channelMapper.selectById(chId)).thenReturn(captor.getValue());
        when(channelMapper.countActiveGrantsByChannel(chId)).thenReturn(2L);

        assertThatThrownBy(() -> grantService.deleteChannel(chId).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生效中的赠送额度");
        verify(channelMapper, never()).deleteById(chId);
    }

    @Test
    @DisplayName("AdminPlatformChannelResponse Jackson 序列化保留 isDefault 字段且不输出 default")
    void adminPlatformChannelResponseSerializesIsDefaultWithoutDefaultKey() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.findAndRegisterModules();

        AdminPlatformChannelResponse response = AdminPlatformChannelResponse.builder()
                .id(UUID.randomUUID())
                .name("DeepSeek 默认通道")
                .provider("deepseek")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyMasked("sk-****1234")
                .defaultModel("deepseek-chat")
                .models(List.of("deepseek-chat"))
                .maxTokens(8192)
                .enabled(true)
                .isDefault(true)
                .activeGrantCount(3L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        String json = objectMapper.writeValueAsString(response);
        assertThat(json).contains("\"isDefault\":true");
        assertThat(json).doesNotContain("\"default\":");

        AdminPlatformChannelResponse nonDefault = AdminPlatformChannelResponse.builder()
                .id(UUID.randomUUID())
                .name("备用通道")
                .enabled(true)
                .isDefault(false)
                .build();
        String nonDefaultJson = objectMapper.writeValueAsString(nonDefault);
        assertThat(nonDefaultJson).contains("\"isDefault\":false");
        assertThat(nonDefaultJson).doesNotContain("\"default\":");
    }

    @Test
    @DisplayName("运行时通道解析严格校验归属(IDOR)、停用、过期、耗尽(402)与通道启用状态")
    void resolveDecryptedChannelEnforcesAllGuards() {
        UUID ownerId = UUID.randomUUID();
        UUID strangerId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();

        PlatformAiChannel ch = buildChannel(channelId, "sk-real-platform-secret-0001", true);

        // 1. 正常生效 -> 解析出真实解密 Key 与授权模型
        UserTokenGrant active = buildGrant(grantId, ownerId, channelId, 1_000_000L, 120_000L, "ACTIVE", Instant.now().plus(Duration.ofDays(30)));
        when(grantMapper.selectById(grantId)).thenReturn(active);
        when(channelMapper.selectById(channelId)).thenReturn(ch);

        PlatformTokenGrantService.ResolvedManagedChannel resolved =
                grantService.resolveDecryptedChannelForGrantSync(ownerId, grantId, "deepseek-reasoner");
        assertThat(resolved.decryptedApiKey()).isEqualTo("sk-real-platform-secret-0001");
        assertThat(resolved.defaultModel()).isEqualTo("deepseek-reasoner");
        assertThat(resolved.remainingTokens()).isEqualTo(880_000L);

        // 2. 越权使用他人额度 -> 403 AccessDeniedException
        assertThatThrownBy(() -> grantService.resolveDecryptedChannelForGrantSync(strangerId, grantId, null))
                .isInstanceOf(AccessDeniedException.class);

        // 3. 已停用 -> 403
        UserTokenGrant revoked = buildGrant(grantId, ownerId, channelId, 1_000_000L, 0L, "REVOKED", null);
        when(grantMapper.selectById(grantId)).thenReturn(revoked);
        assertThatThrownBy(() -> grantService.resolveDecryptedChannelForGrantSync(ownerId, grantId, null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        // 4. 已过期 -> 自动标 EXPIRED 并抛 403
        UserTokenGrant expired = buildGrant(grantId, ownerId, channelId, 1_000_000L, 0L, "ACTIVE", Instant.now().minus(Duration.ofMinutes(5)));
        when(grantMapper.selectById(grantId)).thenReturn(expired);
        assertThatThrownBy(() -> grantService.resolveDecryptedChannelForGrantSync(ownerId, grantId, null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(grantMapper).updateStatus(grantId, PlatformTokenGrantService.STATUS_EXPIRED);

        // 5. 额度耗尽 -> 自动标 EXHAUSTED 并抛 402 PAYMENT_REQUIRED
        UserTokenGrant exhausted = buildGrant(grantId, ownerId, channelId, 100_000L, 100_000L, "ACTIVE", null);
        when(grantMapper.selectById(grantId)).thenReturn(exhausted);
        assertThatThrownBy(() -> grantService.resolveDecryptedChannelForGrantSync(ownerId, grantId, null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED));
        verify(grantMapper).updateStatus(grantId, PlatformTokenGrantService.STATUS_EXHAUSTED);

        // 6. 通道已停用 -> 503 SERVICE_UNAVAILABLE
        UserTokenGrant active2 = buildGrant(grantId, ownerId, channelId, 100_000L, 0L, "ACTIVE", null);
        PlatformAiChannel disabledCh = buildChannel(channelId, "sk-real-platform-secret-0001", false);
        when(grantMapper.selectById(grantId)).thenReturn(active2);
        when(channelMapper.selectById(channelId)).thenReturn(disabledCh);
        assertThatThrownBy(() -> grantService.resolveDecryptedChannelForGrantSync(ownerId, grantId, null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    @DisplayName("并发在途槽限制单账本最多同时 2 个请求，释放后恢复可用")
    void inFlightSlotCapsConcurrencyPerGrant() {
        UUID grantId = UUID.randomUUID();
        assertThat(grantService.acquireInFlightSlot(grantId)).isTrue();
        assertThat(grantService.acquireInFlightSlot(grantId)).isTrue();
        assertThat(grantService.acquireInFlightSlot(grantId)).isFalse();

        grantService.releaseInFlightSlot(grantId);
        assertThat(grantService.acquireInFlightSlot(grantId)).isTrue();
        grantService.releaseInFlightSlot(grantId);
        grantService.releaseInFlightSlot(grantId);
    }

    @Test
    @DisplayName("AiConfigService 挂载托管额度仅存 MANAGED 占位符、掩码隐藏地址与 Key、禁止篡改并实时解密平台通道")
    void aiConfigServiceMountsProtectsAndResolvesManagedGrant() {
        UserAiConfigMapper aiConfigMapper = mock(UserAiConfigMapper.class);
        AiProviderFactory providerFactory = mock(AiProviderFactory.class);
        AiConfigService aiConfigService = new AiConfigService(aiConfigMapper, providerFactory, encryptionService);
        aiConfigService.setPlatformTokenGrantService(grantService);

        UUID userId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();

        PlatformAiChannel ch = buildChannel(channelId, "sk-platform-never-leaked-7777", true);
        UserTokenGrant grant = buildGrant(grantId, userId, channelId, 1_000_000L, 250_000L, "ACTIVE", null);

        when(grantMapper.selectById(grantId)).thenReturn(grant);
        when(channelMapper.selectById(channelId)).thenReturn(ch);
        when(aiConfigMapper.selectOne(any())).thenReturn(null);

        AiConfigResponse mounted = aiConfigService.mountManagedGrantConfig(userId, grantId, true, null).block();
        assertThat(mounted).isNotNull();
        assertThat(mounted.getSourceType()).isEqualTo(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        assertThat(mounted.getGrantId()).isEqualTo(grantId);
        assertThat(mounted.getBaseUrl()).isEqualTo("平台安全托管");
        assertThat(mounted.getApiKeyMasked()).contains("平台托管额度");
        assertThat(mounted.getGrantRemainingTokens()).isEqualTo(750_000L);

        ArgumentCaptor<UserAiConfig> insertCaptor = ArgumentCaptor.forClass(UserAiConfig.class);
        verify(aiConfigMapper).insert(insertCaptor.capture());
        UserAiConfig persisted = insertCaptor.getValue();
        assertThat(persisted.getApiKey()).isEqualTo("MANAGED");
        assertThat(persisted.getBaseUrl()).isEmpty();
        assertThat(persisted.getSourceType()).isEqualTo(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);

        // 运行时解密返回平台真实 Key
        when(aiConfigMapper.selectOne(any())).thenReturn(persisted);
        UserAiConfig runtime = aiConfigService.getActiveDecryptedConfig(userId).block();
        assertThat(runtime).isNotNull();
        assertThat(runtime.getApiKey()).isEqualTo("sk-platform-never-leaked-7777");
        assertThat(runtime.getBaseUrl()).isEqualTo("https://api.deepseek.com/v1");
        assertThat(runtime.getGrantId()).isEqualTo(grantId);

        // 修改托管配置：禁止切换到未授权模型，且忽略外部 apiKey/baseUrl 注入
        when(aiConfigMapper.selectById(persisted.getId())).thenReturn(persisted);
        when(grantMapper.selectBatchIds(any())).thenReturn(List.of(grant));
        when(channelMapper.selectBatchIds(any())).thenReturn(List.of(ch));

        AiConfigRequest illegalModelReq = new AiConfigRequest();
        illegalModelReq.setConfigId(persisted.getId());
        illegalModelReq.setModel("gpt-5-unauthorized");
        assertThatThrownBy(() -> aiConfigService.updateConfig(userId, illegalModelReq).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("授权模型列表");

        AiConfigRequest safeEditReq = new AiConfigRequest();
        safeEditReq.setConfigId(persisted.getId());
        safeEditReq.setName("我的官方赠送配置");
        safeEditReq.setModel("deepseek-reasoner");
        safeEditReq.setApiKey("sk-attacker-override");
        safeEditReq.setBaseUrl("https://evil.example.com/v1");
        safeEditReq.setMaxTokens(999_999);

        AiConfigResponse updated = aiConfigService.updateConfig(userId, safeEditReq).block();
        assertThat(updated).isNotNull();
        assertThat(updated.getName()).isEqualTo("我的官方赠送配置");
        assertThat(updated.getModel()).isEqualTo("deepseek-reasoner");
        assertThat(updated.getBaseUrl()).isEqualTo("平台安全托管");
        assertThat(updated.getMaxTokens()).isEqualTo(8192);
        assertThat(persisted.getApiKey()).isEqualTo("MANAGED");
        assertThat(persisted.getBaseUrl()).isEmpty();
    }

    @Test
    @DisplayName("OpenAiCompatibleAdapter 使用托管额度调用时按真实 usage 自动扣减，超并发直接返回 429")
    void adapterDeductsUsageAndEnforcesConcurrencyForManagedGrant() throws Exception {
        String sseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":30,\"total_tokens\":150}}\n\n"
                + "data: [DONE]\n\n";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = sseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            OutboundUrlValidator validator = mock(OutboundUrlValidator.class);
            PlatformTokenGrantService mockGrantService = mock(PlatformTokenGrantService.class);
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(validator, Duration.ofSeconds(10));
            adapter.setPlatformTokenGrantService(mockGrantService);
            adapter.setTokenCounterService(new TokenCounterService());

            UUID grantId = UUID.randomUUID();
            UserAiConfig cfg = new UserAiConfig();
            cfg.setProvider("deepseek");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            cfg.setApiKey("sk-platform-test");
            cfg.setModel("deepseek-chat");
            cfg.setMaxTokens(1024);
            cfg.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
            cfg.setGrantId(grantId);

            when(mockGrantService.verifyGrantUsableBeforeRoundSync(grantId)).thenReturn(50_000L);
            when(mockGrantService.acquireInFlightSlot(grantId)).thenReturn(true);

            List<String> chunks = adapter.streamCompletion("sys", "hi", cfg).collectList().block();
            assertThat(chunks).containsExactly("Hello");
            verify(mockGrantService).verifyGrantUsableBeforeRoundSync(grantId);
            verify(mockGrantService).acquireInFlightSlot(grantId);
            verify(mockGrantService).releaseInFlightSlot(grantId);
            ArgumentCaptor<LlmUsageCapture.UsageSnapshot> usageCaptor =
                    ArgumentCaptor.forClass(LlmUsageCapture.UsageSnapshot.class);
            verify(mockGrantService).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), usageCaptor.capture(), eq("sys"), any(), eq("Hello"), any());
            assertThat(usageCaptor.getValue().totalTokens()).isEqualTo(150);

            // 并发超限时直接抛出 429 且不释放未申请到的槽
            when(mockGrantService.acquireInFlightSlot(grantId)).thenReturn(false);
            assertThatThrownBy(() -> adapter.streamCompletion("sys", "hi", cfg).collectList().block())
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
            verify(mockGrantService, times(1)).releaseInFlightSlot(grantId);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("InboxService 托管额度信封不落盘密钥、禁止 reveal，点击导入自动挂载托管配置")
    void inboxServiceDeliversBlocksRevealAndMountsGrantEnvelope() {
        UserEnvelopeMapper envelopeMapper = mock(UserEnvelopeMapper.class);
        AiConfigService aiConfigService = mock(AiConfigService.class);
        RealtimeEventPublisher publisher = mock(RealtimeEventPublisher.class);
        InboxService inboxService = new InboxService(
                envelopeMapper, userMapper, encryptionService, aiConfigService, publisher, new ObjectMapper());
        inboxService.setPlatformTokenGrantService(grantService);

        UUID userId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        when(grantMapper.selectBatchIds(any())).thenReturn(List.of());

        UUID envId = inboxService.deliverEnvelopeSync(EnvelopeDeliverRequest.builder()
                .recipientUserId(userId)
                .senderName("开发者")
                .category("PRIZE")
                .title("1M 体验额度")
                .body("点击一键领取即可使用")
                .grantId(grantId)
                .apiKey("sk-should-be-ignored")
                .modelName("deepseek-chat")
                .tokenAmount(1_000_000L)
                .build());

        ArgumentCaptor<UserEnvelope> envCaptor = ArgumentCaptor.forClass(UserEnvelope.class);
        verify(envelopeMapper).insert(envCaptor.capture());
        UserEnvelope saved = envCaptor.getValue();
        assertThat(saved.getId()).isEqualTo(envId);
        assertThat(saved.getGrantId()).isEqualTo(grantId);
        assertThat(saved.getEncryptedPayload()).isNull();
        assertThat(saved.getPayloadPreview()).contains("官方托管额度").contains("1M Token");

        when(envelopeMapper.selectById(envId)).thenReturn(saved);
        assertThatThrownBy(() -> inboxService.revealPayload(userId, envId).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无需查看 API Key");

        AiConfigResponse mountedResp = new AiConfigResponse();
        mountedResp.setId(UUID.randomUUID());
        mountedResp.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        mountedResp.setGrantId(grantId);
        when(aiConfigService.mountManagedGrantConfig(userId, grantId, true, null))
                .thenReturn(reactor.core.publisher.Mono.just(mountedResp));

        InboxService.ImportAiConfigResult imported =
                inboxService.importPayloadToAiConfig(userId, envId, true, null).block();
        assertThat(imported).isNotNull();
        assertThat(imported.getAiConfig().getGrantId()).isEqualTo(grantId);
        verify(aiConfigService).mountManagedGrantConfig(userId, grantId, true, null);
    }

    @Test
    @DisplayName("LuckyWheelService 管理员采用托管额度发奖时签发账本、投递托管信封并记录 grant_id")
    void luckyWheelFulfillsSpinWithManagedGrant() {
        LuckyWheelPrizeMapper prizeMapper = mock(LuckyWheelPrizeMapper.class);
        LuckyWheelKeyPoolMapper keyPoolMapper = mock(LuckyWheelKeyPoolMapper.class);
        LuckyWheelSpinMapper spinMapper = mock(LuckyWheelSpinMapper.class);
        EnvelopeDeliveryService envelopeDelivery = mock(EnvelopeDeliveryService.class);

        LuckyWheelService wheelService = new LuckyWheelService(
                prizeMapper, keyPoolMapper, spinMapper, userMapper,
                encryptionService, envelopeDelivery, null, null);
        wheelService.setPlatformTokenGrantService(grantService);

        UUID adminId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID spinId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID envId = UUID.randomUUID();

        User user = new User();
        user.setId(userId);
        user.setEmail("winner@example.com");
        user.setDisplayName("中奖者");

        PlatformAiChannel ch = buildChannel(channelId, "sk-platform-wheel-key", true);

        LuckyWheelSpin spin = new LuckyWheelSpin();
        spin.setId(spinId);
        spin.setUserId(userId);
        spin.setPrizeName("1M 进阶额度");
        spin.setPrizeType(LuckyWheelService.PRIZE_TYPE_API_KEY);
        spin.setTokenAmount(1_000_000L);
        spin.setFulfillmentStatus(LuckyWheelService.FULFILLMENT_PENDING);

        when(spinMapper.lockById(spinId)).thenReturn(spin);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(channelMapper.selectById(channelId)).thenReturn(ch);
        when(envelopeDelivery.deliverEnvelopeSync(any())).thenReturn(envId);
        when(spinMapper.markFulfilledWithGrantIfPending(eq(spinId), eq(envId), any(UUID.class), any(), eq(adminId)))
                .thenReturn(1);

        AdminFulfillSpinRequest req = AdminFulfillSpinRequest.builder()
                .fulfillMode("MANAGED_GRANT")
                .channelId(channelId)
                .expiresInDays(30)
                .customMessage("恭喜中奖！")
                .build();

        AdminLuckyWheelSpinResponse res = wheelService.fulfillSpin(adminId, spinId, req).block();

        assertThat(res).isNotNull();
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_FULFILLED);
        assertThat(res.getGrantId()).isNotNull();
        assertThat(res.getEnvelopeId()).isEqualTo(envId);

        ArgumentCaptor<EnvelopeDeliverRequest> deliverCaptor = ArgumentCaptor.forClass(EnvelopeDeliverRequest.class);
        verify(envelopeDelivery).deliverEnvelopeSync(deliverCaptor.capture());
        assertThat(deliverCaptor.getValue().getGrantId()).isEqualTo(res.getGrantId());
        assertThat(deliverCaptor.getValue().getApiKey()).isNull();
    }

    // =========================================================================
    // 审计加固回归单测：B1 / B7 / S3 / S4 / B6 / S9 / S13 / S12 / B10 / B12 / S1 / B2 / B3 / B8 / S15 / S5 / S6 / S10
    // =========================================================================

    @Test
    @DisplayName("B1 + B7 + S3: Mapper 注解正确绑定 autoResultMap、实时生效语义与不丢账原子扣减 SQL")
    void mapperAnnotationsEnforceResultMapRealtimeStatusAndLosslessDeduction() throws Exception {
        // B1: PlatformAiChannel 启用 autoResultMap 且 models 绑定 PgJsonbTypeHandler
        TableName tableName = PlatformAiChannel.class.getAnnotation(TableName.class);
        assertThat(tableName).isNotNull();
        assertThat(tableName.autoResultMap()).isTrue();
        Field modelsField = PlatformAiChannel.class.getDeclaredField("models");
        TableField tableField = modelsField.getAnnotation(TableField.class);
        assertThat(tableField).isNotNull();
        assertThat(tableField.typeHandler()).isEqualTo(PgJsonbTypeHandler.class);

        Method listAll = PlatformAiChannelMapper.class.getMethod("listAllOrdered");
        ResultMap listAllMap = listAll.getAnnotation(ResultMap.class);
        assertThat(listAllMap).isNotNull();
        assertThat(listAllMap.value()).containsExactly("mybatis-plus_PlatformAiChannel");

        Method findDefault = PlatformAiChannelMapper.class.getMethod("findDefaultEnabledChannel");
        ResultMap findDefaultMap = findDefault.getAnnotation(ResultMap.class);
        assertThat(findDefaultMap).isNotNull();
        assertThat(findDefaultMap.value()).containsExactly("mybatis-plus_PlatformAiChannel");

        // B7: countActiveGrantsByChannel 排除已耗尽与已过期账本
        Method countActive = PlatformAiChannelMapper.class.getMethod("countActiveGrantsByChannel", UUID.class);
        String countActiveSql = String.join("\n", countActive.getAnnotation(Select.class).value());
        assertThat(countActiveSql)
                .contains("status = 'ACTIVE'")
                .contains("used_tokens < total_tokens")
                .contains("expires_at IS NULL OR expires_at > NOW()");

        // S3: deductTokensAtomically 不在 WHERE 限制 status='ACTIVE'，避免并发/跨轮丢账
        Method deductMethod = UserTokenGrantMapper.class.getMethod("deductTokensAtomically", UUID.class, long.class);
        String deductSql = String.join("\n", deductMethod.getAnnotation(Update.class).value());
        assertThat(deductSql)
                .contains("status = CASE WHEN status = 'ACTIVE' AND used_tokens + #{delta} >= total_tokens THEN 'EXHAUSTED' ELSE status END")
                .doesNotContain("AND status = 'ACTIVE'");

        // B7 + F17: listAdminGrants 与 countAdminGrants 的 <script> 动态 SQL 可合法 XML 解析且含四态实时语义
        Method listAdmin = UserTokenGrantMapper.class.getMethod(
                "listAdminGrants", String.class, String.class, int.class, int.class);
        Method countAdmin = UserTokenGrantMapper.class.getMethod(
                "countAdminGrants", String.class, String.class);
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        for (Method m : List.of(listAdmin, countAdmin)) {
            String scriptSql = String.join("\n", m.getAnnotation(Select.class).value());
            dbf.newDocumentBuilder().parse(new InputSource(new StringReader(scriptSql)));
            assertThat(scriptSql)
                    .contains("status == 'ACTIVE'")
                    .contains("status == 'EXPIRED'")
                    .contains("status == 'EXHAUSTED'")
                    .contains("status == 'REVOKED'")
                    .contains("g.used_tokens &lt; g.total_tokens")
                    .contains("g.expires_at &lt;= NOW()")
                    .contains("g.used_tokens &gt;= g.total_tokens");
        }
    }

    @Test
    @DisplayName("S4 + B6: verifyGrantUsableBeforeRoundSync 实时复检余量、过期/耗尽懒更新并按余量限幅 max_tokens")
    void verifyGrantUsableBeforeRoundAndClampMaxTokens() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();

        // 1. 正常生效返回实时剩余额度
        UserTokenGrant active = buildGrant(grantId, userId, channelId, 1000L, 700L, "ACTIVE", Instant.now().plus(Duration.ofHours(1)));
        when(grantMapper.selectById(grantId)).thenReturn(active);
        assertThat(grantService.verifyGrantUsableBeforeRoundSync(grantId)).isEqualTo(300L);

        // 2. 空 ID / 不存在 -> 403 / 404
        assertThatThrownBy(() -> grantService.verifyGrantUsableBeforeRoundSync(null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        when(grantMapper.selectById(grantId)).thenReturn(null);
        assertThatThrownBy(() -> grantService.verifyGrantUsableBeforeRoundSync(grantId))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));

        // 3. REVOKED -> 403
        when(grantMapper.selectById(grantId)).thenReturn(buildGrant(grantId, userId, channelId, 1000L, 0L, "REVOKED", null));
        assertThatThrownBy(() -> grantService.verifyGrantUsableBeforeRoundSync(grantId))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        // 4. 已过期 -> 懒更新 EXPIRED 并抛 403
        when(grantMapper.selectById(grantId)).thenReturn(
                buildGrant(grantId, userId, channelId, 1000L, 100L, "ACTIVE", Instant.now().minus(Duration.ofSeconds(5))));
        assertThatThrownBy(() -> grantService.verifyGrantUsableBeforeRoundSync(grantId))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(grantMapper).updateStatus(grantId, PlatformTokenGrantService.STATUS_EXPIRED);

        // 5. 已耗尽 -> 懒更新 EXHAUSTED 并抛 402
        when(grantMapper.selectById(grantId)).thenReturn(buildGrant(grantId, userId, channelId, 1000L, 1000L, "ACTIVE", null));
        assertThatThrownBy(() -> grantService.verifyGrantUsableBeforeRoundSync(grantId))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED));
        verify(grantMapper).updateStatus(grantId, PlatformTokenGrantService.STATUS_EXHAUSTED);

        // 6. OpenAiCompatibleAdapter 限幅 max_tokens = min(maxTokens, max(64, remaining))
        List<Integer> capturedMaxTokens = new ArrayList<>();
        ObjectMapper om = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode root = om.readTree(reqBody);
            capturedMaxTokens.add(root.get("max_tokens").asInt());
            byte[] bytes = ("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            OutboundUrlValidator validator = mock(OutboundUrlValidator.class);
            PlatformTokenGrantService mockGrantService = mock(PlatformTokenGrantService.class);
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(validator, Duration.ofSeconds(10));
            adapter.setPlatformTokenGrantService(mockGrantService);

            UserAiConfig cfg = new UserAiConfig();
            cfg.setProvider("deepseek");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            cfg.setApiKey("sk-test");
            cfg.setModel("deepseek-chat");
            cfg.setMaxTokens(4096);
            cfg.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
            cfg.setGrantId(grantId);

            when(mockGrantService.acquireInFlightSlot(grantId)).thenReturn(true);
            when(mockGrantService.verifyGrantUsableBeforeRoundSync(grantId)).thenReturn(250L, 20L);

            adapter.streamCompletion("sys", "r1", cfg).collectList().block(Duration.ofSeconds(3));
            adapter.streamCompletion("sys", "r2", cfg).collectList().block(Duration.ofSeconds(3));

            assertThat(capturedMaxTokens).containsExactly(250, 64);
            // 原配置对象未被原地篡改
            assertThat(cfg.getMaxTokens()).isEqualTo(4096);

            // 第 3 轮额度已耗尽 -> 直接抛 402，不申请槽位、不发 HTTP 请求
            when(mockGrantService.verifyGrantUsableBeforeRoundSync(grantId))
                    .thenThrow(new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "官方赠送额度已用完"));
            assertThatThrownBy(() -> adapter.streamCompletion("sys", "r3", cfg).collectList().block(Duration.ofSeconds(3)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED));
            verify(mockGrantService, times(2)).acquireInFlightSlot(grantId);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("S9: acquireInFlightSlot / releaseInFlightSlot 在高并发下严守上限 2 且归零后自动清理 Map 条目")
    void inFlightSlotIsRaceFreeUnderHighConcurrencyAndAutoCleans() throws Exception {
        UUID grantId = UUID.randomUUID();
        int threads = 16;
        int rounds = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        AtomicInteger activeNow = new AtomicInteger(0);
        AtomicInteger maxObserved = new AtomicInteger(0);
        AtomicInteger totalAcquired = new AtomicInteger(0);

        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        startLatch.await();
                        for (int i = 0; i < rounds; i++) {
                            if (grantService.acquireInFlightSlot(grantId)) {
                                int current = activeNow.incrementAndGet();
                                maxObserved.accumulateAndGet(current, Math::max);
                                totalAcquired.incrementAndGet();
                                Thread.yield();
                                activeNow.decrementAndGet();
                                grantService.releaseInFlightSlot(grantId);
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }
            startLatch.countDown();
            assertThat(doneLatch.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(totalAcquired.get()).isGreaterThan(0);
            assertThat(maxObserved.get()).isLessThanOrEqualTo(2);
            assertThat(grantService.getInFlightCount(grantId)).isZero();
            assertThat(grantService.hasInFlightEntry(grantId)).isFalse();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("S13: deductUsageOrEstimateAsync 将 JTokkit 估算与扣减全量卸载到 boundedElastic，不阻塞非阻塞线程")
    void deductUsageOrEstimateAsyncOffloadsJTokkitToBoundedElastic() throws Exception {
        UUID grantId = UUID.randomUUID();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> counterThread = new AtomicReference<>();
        AtomicReference<String> mapperThread = new AtomicReference<>();
        AtomicReference<Long> deductedDelta = new AtomicReference<>();

        TokenCounterService spyCounter = new TokenCounterService() {
            @Override
            public int countMessagesTokens(String systemPrompt, List<AiProviderAdapter.ChatMessage> messages, String model) {
                counterThread.set(Thread.currentThread().getName());
                return super.countMessagesTokens(systemPrompt, messages, model);
            }
        };

        when(grantMapper.deductTokensAtomically(eq(grantId), anyLong())).thenAnswer(inv -> {
            mapperThread.set(Thread.currentThread().getName());
            deductedDelta.set(inv.getArgument(1));
            latch.countDown();
            return 1;
        });

        Scheduler nonBlocking = Schedulers.newParallel("test-eventloop", 1);
        try {
            Mono.fromRunnable(() -> grantService.deductUsageOrEstimateAsync(
                            grantId,
                            "gpt-4o-mini",
                            null,
                            "You are a helpful assistant.",
                            List.of(AiProviderAdapter.ChatMessage.user("Explain Reactor boundedElastic")),
                            "Use Schedulers.boundedElastic() for blocking work.",
                            spyCounter))
                    .subscribeOn(nonBlocking)
                    .block(Duration.ofSeconds(2));

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(counterThread.get()).contains("boundedElastic");
            assertThat(mapperThread.get()).contains("boundedElastic");
            assertThat(deductedDelta.get()).isGreaterThan(0L);
        } finally {
            nonBlocking.dispose();
        }

        // deductUsageSync 未命中记录返回 0 且不抛异常
        UUID missingGrantId = UUID.randomUUID();
        when(grantMapper.deductTokensAtomically(missingGrantId, 42L)).thenReturn(0);
        assertThat(grantService.deductUsageSync(missingGrantId, 42L)).isZero();
    }

    @Test
    @DisplayName("S12 + B10 + B12: 管理员直发事务回滚、通道 URL 规范化/SSRF 校验与预加载通道无 N+1 签发")
    void adminGrantTransactionChannelUrlValidationAndPreloadedIssuance() {
        // B10: 剥离末尾 /chat/completions 并触发 OutboundUrlValidator
        OutboundUrlValidator validator = mock(OutboundUrlValidator.class);
        grantService.setOutboundUrlValidator(validator);
        when(channelMapper.listAllOrdered()).thenReturn(List.of());

        AdminPlatformChannelRequest chReq = new AdminPlatformChannelRequest();
        chReq.setName("规范化通道");
        chReq.setProvider("deepseek");
        chReq.setBaseUrl("https://api.deepseek.com/v1/chat/completions/");
        chReq.setApiKey("sk-channel-url-test");
        chReq.setDefaultModel("deepseek-chat");

        AdminPlatformChannelResponse chResp = grantService.createChannel(chReq).block();
        assertThat(chResp).isNotNull();
        assertThat(chResp.getBaseUrl()).isEqualTo("https://api.deepseek.com/v1");
        verify(validator).validate("https://api.deepseek.com/v1");

        // B12: 预加载通道签发不触发 userMapper.selectById / channelMapper.selectById（消除 N+1）
        UUID userId = UUID.randomUUID();
        UUID batchId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        PlatformAiChannel preloaded = buildChannel(UUID.randomUUID(), "sk-preloaded", true);
        UserTokenGrant issued = grantService.issueGrantForPreloadedChannelSync(
                userId, preloaded, "全员活动福利", 500_000L,
                PlatformTokenGrantService.SOURCE_ADMIN_GIFT, batchId, null, 7, adminId, "广播");
        assertThat(issued.getSourceRefId()).isEqualTo(batchId);
        assertThat(issued.getChannelId()).isEqualTo(preloaded.getId());
        verify(userMapper, never()).selectById(userId);
        verify(channelMapper, never()).selectById(preloaded.getId());

        // S12: createGrantFromAdmin 在 TransactionTemplate 中包裹签发与投递，投递异常时触发事务回滚
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = new SimpleTransactionStatus();
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(txStatus);

        EnvelopeDeliveryService failingDelivery = mock(EnvelopeDeliveryService.class);
        doThrow(new IllegalStateException("信封落库失败")).when(failingDelivery).deliverEnvelopeSync(any());
        @SuppressWarnings("unchecked")
        ObjectProvider<EnvelopeDeliveryService> deliveryProvider = mock(ObjectProvider.class);
        when(deliveryProvider.getIfAvailable()).thenReturn(failingDelivery);

        PlatformTokenGrantService txGrantService = new PlatformTokenGrantService(
                channelMapper, grantMapper, userMapper, encryptionService, null, deliveryProvider);
        txGrantService.setTransactionManager(txManager);

        User targetUser = new User();
        targetUser.setId(userId);
        when(userMapper.selectById(userId)).thenReturn(targetUser);
        when(channelMapper.selectById(preloaded.getId())).thenReturn(preloaded);

        AdminCreateGrantRequest grantReq = new AdminCreateGrantRequest();
        grantReq.setUserId(userId);
        grantReq.setChannelId(preloaded.getId());
        grantReq.setTotalTokens(100_000L);
        grantReq.setSendEnvelope(true);

        assertThatThrownBy(() -> txGrantService.createGrantFromAdmin(adminId, grantReq).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("信封落库失败");
        verify(txManager).rollback(txStatus);
        verify(txManager, never()).commit(txStatus);
    }

    @Test
    @DisplayName("S1 + B2: testConfig 拒绝托管越权模型、透传 grantId 计费槽、脱敏上游 Host 且 Controller 接入 15/min 限流")
    void managedTestConfigGuardsModelPassesGrantIdMasksHostAndRateLimits() {
        UserAiConfigMapper aiConfigMapper = mock(UserAiConfigMapper.class);
        AiProviderAdapter mockAdapter = mock(AiProviderAdapter.class);
        when(mockAdapter.getProviderName()).thenReturn("openai-compatible");
        AiProviderFactory providerFactory = new AiProviderFactory(List.of(mockAdapter));
        AiConfigService aiConfigService = new AiConfigService(aiConfigMapper, providerFactory, encryptionService);
        aiConfigService.setPlatformTokenGrantService(grantService);

        UUID userId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();

        PlatformAiChannel ch = buildChannel(channelId, "sk-managed-test-secret", true);
        ch.setBaseUrl("https://secret-upstream-gateway.internal/v1");
        UserTokenGrant grant = buildGrant(grantId, userId, channelId, 1_000_000L, 10_000L, "ACTIVE", null);

        UserAiConfig managedCfg = new UserAiConfig();
        managedCfg.setId(configId);
        managedCfg.setUserId(userId);
        managedCfg.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        managedCfg.setGrantId(grantId);
        managedCfg.setProvider("deepseek");
        managedCfg.setApiKey("MANAGED");
        managedCfg.setBaseUrl("");
        managedCfg.setModel("deepseek-chat");
        managedCfg.setModels(List.of("deepseek-chat", "deepseek-reasoner"));

        when(aiConfigMapper.selectById(configId)).thenReturn(managedCfg);
        when(grantMapper.selectById(grantId)).thenReturn(grant);
        when(channelMapper.selectById(channelId)).thenReturn(ch);

        // (a) 越权模型直接抛出 IllegalArgumentException（不被吞为 TestResult）
        assertThatThrownBy(() -> aiConfigService.testConfig(userId, configId, "gpt-5-forbidden").block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("授权模型列表");
        verify(mockAdapter, never()).streamCompletion(anyString(), anyString(), any());

        // (b) 授权模型探活必须携带 grantId 与 sourceType=MANAGED_GRANT
        ArgumentCaptor<UserAiConfig> probeCaptor = ArgumentCaptor.forClass(UserAiConfig.class);
        when(mockAdapter.streamCompletion(anyString(), anyString(), probeCaptor.capture()))
                .thenReturn(Flux.just("OK"));

        AiConfigResponse.TestResult okRes = aiConfigService.testConfig(userId, configId, "deepseek-reasoner").block();
        assertThat(okRes).isNotNull();
        assertThat(okRes.isSuccess()).isTrue();
        assertThat(probeCaptor.getValue().getGrantId()).isEqualTo(grantId);
        assertThat(probeCaptor.getValue().getSourceType()).isEqualTo(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        assertThat(probeCaptor.getValue().getModel()).isEqualTo("deepseek-reasoner");

        // (d) 探活失败不泄露托管通道真实 URL/Host
        when(mockAdapter.streamCompletion(anyString(), anyString(), any()))
                .thenReturn(Flux.error(new RuntimeException(
                        "502 Bad Gateway from POST https://secret-upstream-gateway.internal/v1/chat/completions")));
        AiConfigResponse.TestResult failRes = aiConfigService.testConfig(userId, configId, "deepseek-chat").block();
        assertThat(failRes).isNotNull();
        assertThat(failRes.isSuccess()).isFalse();
        assertThat(failRes.getMessage())
                .doesNotContain("secret-upstream-gateway.internal")
                .doesNotContain("/v1/chat/completions");

        // SettingsController.testAiConfig 接入 IpRateLimiter（每分钟 15 次，第 16 次 429）
        AiConfigService mockConfigService = mock(AiConfigService.class);
        when(mockConfigService.testConfig(eq(userId), any(), any()))
                .thenReturn(Mono.just(new AiConfigResponse.TestResult(true, "OK")));
        IpRateLimiter rateLimiter = new IpRateLimiter(Clock.systemUTC(), false);
        SettingsController controller = new SettingsController(mockConfigService, mock(DemoService.class), rateLimiter);
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(userId, null, List.of());

        for (int i = 0; i < 15; i++) {
            assertThat(controller.testAiConfig(null, null)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                    .block()).isNotNull();
        }
        assertThatThrownBy(() -> controller.testAiConfig(null, null)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block())
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }

    @Test
    @DisplayName("B3(1) + B8 + S15: 托管配置编辑免 baseUrl、删除失效唯一托管配置、切主驱逐缓存与并发挂载幂等")
    void aiConfigBaseUrlValidationCacheEvictionDeleteInvalidManagedAndDuplicateMount() throws Exception {
        // B3(1): AiConfigRequest.baseUrl 移除 @NotBlank，自有配置由 updateConfig 显式校验
        Field baseUrlField = AiConfigRequest.class.getDeclaredField("baseUrl");
        assertThat(baseUrlField.getAnnotation(NotBlank.class)).isNull();

        UserAiConfigMapper aiConfigMapper = mock(UserAiConfigMapper.class);
        ReactiveCacheClient cacheClient = new ReactiveCacheClient(
                (ReactiveStringRedisTemplate) null, new ObjectMapper().findAndRegisterModules());
        AiConfigService aiConfigService = new AiConfigService(
                aiConfigMapper, new AiProviderFactory(List.of()), encryptionService, cacheClient);
        aiConfigService.setPlatformTokenGrantService(grantService);

        UUID userId = UUID.randomUUID();
        AiConfigRequest userMissingBaseUrl = new AiConfigRequest();
        userMissingBaseUrl.setProvider("openai");
        userMissingBaseUrl.setApiKey("sk-user-key");
        userMissingBaseUrl.setModel("gpt-4o-mini");
        userMissingBaseUrl.setBaseUrl("   ");
        assertThatThrownBy(() -> aiConfigService.updateConfig(userId, userMissingBaseUrl).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("API 基础地址不能为空");

        // B8: 允许删除唯一但已失效（EXHAUSTED）的 MANAGED_GRANT 配置；禁止删除唯一生效中托管配置
        UUID channelId = UUID.randomUUID();
        UUID exhaustedGrantId = UUID.randomUUID();
        UUID activeGrantId = UUID.randomUUID();
        UUID soleCfgId = UUID.randomUUID();

        PlatformAiChannel ch = buildChannel(channelId, "sk-platform-del", true);
        UserTokenGrant exhaustedGrant = buildGrant(exhaustedGrantId, userId, channelId, 1000L, 1000L, "EXHAUSTED", null);
        UserTokenGrant activeGrant = buildGrant(activeGrantId, userId, channelId, 1000L, 100L, "ACTIVE", null);

        UserAiConfig soleManaged = new UserAiConfig();
        soleManaged.setId(soleCfgId);
        soleManaged.setUserId(userId);
        soleManaged.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        soleManaged.setGrantId(exhaustedGrantId);
        soleManaged.setIsActive(true);

        when(aiConfigMapper.selectById(soleCfgId)).thenReturn(soleManaged);
        when(aiConfigMapper.selectCount(any())).thenReturn(1L);
        when(grantMapper.selectBatchIds(any())).thenReturn(List.of(exhaustedGrant));
        when(channelMapper.selectBatchIds(any())).thenReturn(List.of(ch));
        when(aiConfigMapper.selectList(any())).thenReturn(List.of());

        aiConfigService.deleteConfig(userId, soleCfgId).block();
        verify(aiConfigMapper).deleteById(soleCfgId);

        // 唯一但 ACTIVE 的托管配置不允许删除
        soleManaged.setGrantId(activeGrantId);
        when(grantMapper.selectBatchIds(any())).thenReturn(List.of(activeGrant));
        assertThatThrownBy(() -> aiConfigService.deleteConfig(userId, soleCfgId).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("至少保留一个 AI 配置");

        // B8: 删除激活配置时优先自有配置（排除失效托管配置）并同步驱逐旧配置与 next 配置的 ai:config:id:* 缓存
        UUID oldActiveId = UUID.randomUUID();
        UUID invalidManagedId = UUID.randomUUID();
        UUID userOwnId = UUID.randomUUID();

        UserAiConfig oldActive = new UserAiConfig();
        oldActive.setId(oldActiveId);
        oldActive.setUserId(userId);
        oldActive.setSourceType(AiConfigService.SOURCE_TYPE_USER);
        oldActive.setIsActive(true);

        UserAiConfig invalidManaged = new UserAiConfig();
        invalidManaged.setId(invalidManagedId);
        invalidManaged.setUserId(userId);
        invalidManaged.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        invalidManaged.setGrantId(exhaustedGrantId);
        invalidManaged.setIsActive(false);
        invalidManaged.setUpdatedAt(Instant.now());

        UserAiConfig userOwn = new UserAiConfig();
        userOwn.setId(userOwnId);
        userOwn.setUserId(userId);
        userOwn.setSourceType(AiConfigService.SOURCE_TYPE_USER);
        userOwn.setIsActive(false);
        userOwn.setUpdatedAt(Instant.now().minus(Duration.ofHours(1)));

        cacheClient.put("ai:config:active:" + userId, oldActive, Duration.ofMinutes(3)).block();
        cacheClient.put("ai:config:id:" + oldActiveId, oldActive, Duration.ofMinutes(3)).block();
        cacheClient.put("ai:config:id:" + userOwnId, userOwn, Duration.ofMinutes(3)).block();

        when(aiConfigMapper.selectById(oldActiveId)).thenReturn(oldActive);
        when(aiConfigMapper.selectCount(any())).thenReturn(3L);
        when(aiConfigMapper.selectList(any())).thenReturn(List.of(invalidManaged, userOwn));

        aiConfigService.deleteConfig(userId, oldActiveId).block();

        ArgumentCaptor<UserAiConfig> activateCaptor = ArgumentCaptor.forClass(UserAiConfig.class);
        verify(aiConfigMapper, atLeastOnce()).updateById(activateCaptor.capture());
        assertThat(activateCaptor.getAllValues())
                .anySatisfy(u -> {
                    assertThat(u.getId()).isEqualTo(userOwnId);
                    assertThat(u.getIsActive()).isTrue();
                });
        assertThat(cacheClient.get("ai:config:active:" + userId, UserAiConfig.class).block()).isNull();
        assertThat(cacheClient.get("ai:config:id:" + oldActiveId, UserAiConfig.class).block()).isNull();
        assertThat(cacheClient.get("ai:config:id:" + userOwnId, UserAiConfig.class).block()).isNull();

        // B8: switchConfig 时 deactivateAll 同步驱逐旧激活配置的 ai:config:id:* 缓存
        UserAiConfig currentActiveBeforeSwitch = new UserAiConfig();
        currentActiveBeforeSwitch.setId(userOwnId);
        currentActiveBeforeSwitch.setUserId(userId);
        currentActiveBeforeSwitch.setSourceType(AiConfigService.SOURCE_TYPE_USER);
        currentActiveBeforeSwitch.setIsActive(true);

        UUID switchTargetId = UUID.randomUUID();
        UserAiConfig switchTarget = new UserAiConfig();
        switchTarget.setId(switchTargetId);
        switchTarget.setUserId(userId);
        switchTarget.setSourceType(AiConfigService.SOURCE_TYPE_USER);
        switchTarget.setModel("gpt-4o");
        switchTarget.setModels(List.of("gpt-4o"));
        switchTarget.setIsActive(false);

        cacheClient.put("ai:config:id:" + userOwnId, currentActiveBeforeSwitch, Duration.ofMinutes(3)).block();
        cacheClient.put("ai:config:id:" + switchTargetId, switchTarget, Duration.ofMinutes(3)).block();
        when(aiConfigMapper.selectById(switchTargetId)).thenReturn(switchTarget);
        when(aiConfigMapper.selectList(any())).thenReturn(List.of(currentActiveBeforeSwitch));

        aiConfigService.switchConfig(userId, switchTargetId).block();
        assertThat(cacheClient.get("ai:config:id:" + userOwnId, UserAiConfig.class).block()).isNull();
        assertThat(cacheClient.get("ai:config:id:" + switchTargetId, UserAiConfig.class).block()).isNull();

        // S15: mountManagedGrantConfig 并发插入命中 DuplicateKeyException 时回查已挂载记录幂等返回
        UUID concurrentCfgId = UUID.randomUUID();
        UserAiConfig concurrentRow = new UserAiConfig();
        concurrentRow.setId(concurrentCfgId);
        concurrentRow.setUserId(userId);
        concurrentRow.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
        concurrentRow.setGrantId(activeGrantId);
        concurrentRow.setProvider("deepseek");
        concurrentRow.setModel("deepseek-chat");
        concurrentRow.setIsActive(true);

        when(grantMapper.selectById(activeGrantId)).thenReturn(activeGrant);
        when(channelMapper.selectById(channelId)).thenReturn(ch);
        when(aiConfigMapper.selectOne(any())).thenReturn(null, null, concurrentRow);
        when(aiConfigMapper.insert(any(UserAiConfig.class)))
                .thenThrow(new DuplicateKeyException("idx_user_ai_configs_user_grant"));

        AiConfigResponse mounted = aiConfigService.mountManagedGrantConfig(userId, activeGrantId, true, null).block();
        assertThat(mounted).isNotNull();
        assertThat(mounted.getId()).isEqualTo(concurrentCfgId);
        assertThat(mounted.getGrantId()).isEqualTo(activeGrantId);
    }

    @Test
    @DisplayName("S5 + S6 + S10: 握手 5xx 拒收不扣费且隐藏上游 Host、取消/中途异常必补扣、异常绝不漏槽")
    void adapterHandlesHandshakeErrorCancelPreFirstTokenMidStreamErrorAndHostMasking() throws Exception {
        AtomicInteger scenario = new AtomicInteger(1);
        CountDownLatch slowRequestArrived = new CountDownLatch(1);
        CountDownLatch releaseSlowRequest = new CountDownLatch(1);
        CountDownLatch slowStructuredArrived = new CountDownLatch(1);
        CountDownLatch releaseSlowStructured = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            int mode = scenario.get();
            if (mode == 1) {
                // 场景 1: 上游握手 HTTP 500 拒收（0 输出）
                byte[] errBody = "{\"error\":\"upstream overloaded\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(500, errBody.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(errBody);
                }
            } else if (mode == 2) {
                // 场景 2: 首 Token 前挂起，等待客户端取消
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                slowRequestArrived.countDown();
                try {
                    releaseSlowRequest.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            } else if (mode == 3) {
                // 场景 3: 流式先输出部分文本后返回 HTTP 200 上游 error（含 org-ID 敏感信息，R1 需脱敏、R2 有输出需补扣）
                String body = "data: {\"choices\":[{\"delta\":{\"content\":\"partial text\"}}]}\n\n"
                        + "data: {\"error\":{\"message\":\"midstream fail for org-secret-777 key sk-proj-****999\"}}\n\n";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } else if (mode == 4) {
                // 场景 4: completeStructured 挂起等待取消
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                slowStructuredArrived.countDown();
                try {
                    releaseSlowStructured.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            } else if (mode == 5) {
                // 场景 5: completeStructured 返回非 JSON（非握手拒收）
                byte[] bytes = "NOT_VALID_JSON".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } else {
                // 场景 6: HTTP 200 直接返回业务 error（0 输出，含 org-ID/掩码 Key/Host，测试 R1 脱敏与 R2 不误扣费）
                byte[] bytes = ("{\"error\":{\"message\":\"Incorrect API key sk-proj-****abcd for org-secret-999 at https://internal.gateway.corp/v1\"}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            }
        });
        server.start();
        try {
            OutboundUrlValidator validator = mock(OutboundUrlValidator.class);
            PlatformTokenGrantService mockGrantService = mock(PlatformTokenGrantService.class);
            OpenAiCompatibleAdapter adapter = new OpenAiCompatibleAdapter(validator, Duration.ofSeconds(10));
            adapter.setPlatformTokenGrantService(mockGrantService);
            adapter.setTokenCounterService(new TokenCounterService());

            UUID grantId = UUID.randomUUID();
            UserAiConfig cfg = new UserAiConfig();
            cfg.setProvider("deepseek");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            cfg.setApiKey("sk-platform-secret");
            cfg.setModel("deepseek-chat");
            cfg.setMaxTokens(512);
            cfg.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
            cfg.setGrantId(grantId);

            when(mockGrantService.verifyGrantUsableBeforeRoundSync(grantId)).thenReturn(10_000L);
            when(mockGrantService.acquireInFlightSlot(grantId)).thenReturn(true);

            // 1) 握手 HTTP 500：不扣费（S5a）、错误文案剥离 127.0.0.1 与路径（S6）、释放槽位（S10）
            scenario.set(1);
            assertThatThrownBy(() -> adapter.streamCompletion("sys", "hello", cfg).collectList().block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道")
                    .hasMessageNotContaining("127.0.0.1")
                    .hasMessageNotContaining("/v1/chat/completions");
            verify(mockGrantService, never()).deductUsageOrEstimateAsync(any(), any(), any(), any(), any(), any(), any());
            verify(mockGrantService, times(1)).releaseInFlightSlot(grantId);

            // completeStructured 握手 HTTP 500：同样不扣费且脱敏 Host
            assertThatThrownBy(() -> adapter.completeStructured(
                            cfg, List.of(AiProviderAdapter.ChatMessage.user("hi")), null, 128, Duration.ofSeconds(3))
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道")
                    .hasMessageNotContaining("127.0.0.1");
            verify(mockGrantService, never()).deductUsageOrEstimateAsync(any(), any(), any(), any(), any(), any(), any());
            verify(mockGrantService, times(2)).releaseInFlightSlot(grantId);

            // 2) 托管配置在首 Token 前取消：仍按 prompt prefill 补扣（S5b）且释放槽位
            scenario.set(2);
            Disposable disp = adapter.streamCompletion("system prompt", "user prompt", cfg)
                    .subscribe(ignored -> {}, ignored -> {});
            assertThat(slowRequestArrived.await(5, TimeUnit.SECONDS)).isTrue();
            disp.dispose();
            releaseSlowRequest.countDown();
            verify(mockGrantService, times(1)).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), eq(null), eq("system prompt"), any(), eq(""), any());
            verify(mockGrantService, times(3)).releaseInFlightSlot(grantId);

            // 3) streamWithTools 中途报错（有部分输出）：按已累积内容补扣（S5a），且 R1 剥离上游 org-ID/掩码 Key
            scenario.set(3);
            assertThatThrownBy(() -> adapter.streamWithTools(
                            "sys", List.of(AiProviderAdapter.ChatMessage.user("hi")), List.of(), cfg)
                    .collectList()
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道上游服务返回错误")
                    .hasMessageNotContaining("org-secret-777")
                    .hasMessageNotContaining("sk-proj-");
            verify(mockGrantService, times(1)).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), eq(null), eq("sys"), any(), eq("partial text"), any());
            verify(mockGrantService, times(4)).releaseInFlightSlot(grantId);

            // 4) completeStructured 取消补扣（S5c）
            scenario.set(4);
            Disposable structuredDisp = adapter.completeStructured(
                            cfg, List.of(AiProviderAdapter.ChatMessage.user("structured prompt")), null, 128, Duration.ofSeconds(5))
                    .subscribe(ignored -> {}, ignored -> {});
            assertThat(slowStructuredArrived.await(5, TimeUnit.SECONDS)).isTrue();
            structuredDisp.dispose();
            releaseSlowStructured.countDown();
            verify(mockGrantService, times(1)).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), eq(null), eq(""), any(), eq(""), any());
            verify(mockGrantService, times(5)).releaseInFlightSlot(grantId);

            // 5) completeStructured 非 JSON 响应体（非业务拒收）补扣（S5c）
            scenario.set(5);
            assertThatThrownBy(() -> adapter.completeStructured(
                            cfg, List.of(AiProviderAdapter.ChatMessage.user("bad json")), null, 128, Duration.ofSeconds(3))
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class);
            verify(mockGrantService, times(2)).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), eq(null), eq(""), any(), eq(""), any());
            verify(mockGrantService, times(6)).releaseInFlightSlot(grantId);

            // 6) R1 + R2: HTTP 200 直接返回业务 {"error": ...} 且 0 输出（流式与结构化均脱敏且不误扣费）
            scenario.set(6);
            assertThatThrownBy(() -> adapter.streamCompletion("sys-r1", "hi-r1", cfg)
                    .collectList()
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道上游服务返回错误")
                    .hasMessageNotContaining("org-secret-999")
                    .hasMessageNotContaining("sk-proj-")
                    .hasMessageNotContaining("internal.gateway.corp");
            verify(mockGrantService, never()).deductUsageOrEstimateAsync(
                    eq(grantId), any(), any(), eq("sys-r1"), any(), any(), any());
            verify(mockGrantService, times(7)).releaseInFlightSlot(grantId);

            assertThatThrownBy(() -> adapter.completeStructured(
                            cfg, List.of(AiProviderAdapter.ChatMessage.user("r1-structured")), null, 128, Duration.ofSeconds(3))
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道上游服务返回错误")
                    .hasMessageNotContaining("org-secret-999")
                    .hasMessageNotContaining("internal.gateway.corp");
            // 与场景 5 结束时持平（仍为 2 次），证明 0 输出 HTTP 200 业务 error 不误扣费
            verify(mockGrantService, times(2)).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), eq(null), eq(""), any(), eq(""), any());
            verify(mockGrantService, times(8)).releaseInFlightSlot(grantId);

            // 7) R2 + S6: 连接拒绝（WebClientRequestException）隐藏上游 Host/端口、不误扣费且释放槽位
            int closedPort;
            try (ServerSocket tmp = new ServerSocket(0)) {
                closedPort = tmp.getLocalPort();
            }
            UserAiConfig unreachableCfg = new UserAiConfig();
            unreachableCfg.setProvider("deepseek");
            unreachableCfg.setBaseUrl("http://127.0.0.1:" + closedPort + "/v1");
            unreachableCfg.setApiKey("sk-platform-secret");
            unreachableCfg.setModel("deepseek-chat");
            unreachableCfg.setMaxTokens(128);
            unreachableCfg.setSourceType(AiConfigService.SOURCE_TYPE_MANAGED_GRANT);
            unreachableCfg.setGrantId(grantId);

            assertThatThrownBy(() -> adapter.streamCompletion("sys-refused", "hi", unreachableCfg)
                    .collectList()
                    .block(Duration.ofSeconds(5)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道网络连接异常")
                    .hasMessageNotContaining("127.0.0.1")
                    .hasMessageNotContaining(String.valueOf(closedPort));
            verify(mockGrantService, never()).deductUsageOrEstimateAsync(
                    eq(grantId), any(), any(), eq("sys-refused"), any(), any(), any());
            verify(mockGrantService, times(9)).releaseInFlightSlot(grantId);

            assertThatThrownBy(() -> adapter.completeStructured(
                            unreachableCfg, List.of(AiProviderAdapter.ChatMessage.user("refused")), null, 128, Duration.ofSeconds(5))
                    .block(Duration.ofSeconds(5)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("平台赞助通道网络连接异常")
                    .hasMessageNotContaining("127.0.0.1")
                    .hasMessageNotContaining(String.valueOf(closedPort));
            verify(mockGrantService, times(2)).deductUsageOrEstimateAsync(
                    eq(grantId), eq("deepseek-chat"), eq(null), eq(""), any(), eq(""), any());
            verify(mockGrantService, times(10)).releaseInFlightSlot(grantId);

            // 8) S10: 构造请求体/URI 阶段抛异常时不提前占槽、绝不漏槽
            UserAiConfig badUriCfg = new UserAiConfig();
            badUriCfg.setProvider("deepseek");
            badUriCfg.setBaseUrl("http://bad host with spaces");
            badUriCfg.setApiKey("sk-platform-secret");
            badUriCfg.setModel("deepseek-chat");
            badUriCfg.setGrantId(grantId);
            assertThatThrownBy(() -> adapter.streamCompletion("sys", "hi", badUriCfg)
                    .collectList()
                    .block(Duration.ofSeconds(3)))
                    .isInstanceOf(IllegalArgumentException.class);
            verify(mockGrantService, times(10)).acquireInFlightSlot(grantId);
            verify(mockGrantService, times(10)).releaseInFlightSlot(grantId);
        } finally {
            server.stop(0);
        }
    }
}
