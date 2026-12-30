package com.devknowledge.service.wheel;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.devknowledge.controller.LuckyWheelController;
import com.devknowledge.dto.LuckyWheelDtos.AdminFulfillSpinRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminImportKeyPoolRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminImportKeyPoolResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelPrizeRequest;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelPrizeResponse;
import com.devknowledge.dto.LuckyWheelDtos.AdminLuckyWheelSpinResponse;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelSpinResponse;
import com.devknowledge.dto.LuckyWheelDtos.LuckyWheelStatusResponse;
import com.devknowledge.mapper.LuckyWheelKeyPoolMapper;
import com.devknowledge.mapper.LuckyWheelPrizeMapper;
import com.devknowledge.mapper.LuckyWheelSpinMapper;
import com.devknowledge.mapper.UserEnvelopeMapper;
import com.devknowledge.mapper.UserMapper;
import com.devknowledge.model.LuckyWheelKeyPool;
import com.devknowledge.model.LuckyWheelPrize;
import com.devknowledge.model.LuckyWheelSpin;
import com.devknowledge.model.PlatformAiChannel;
import com.devknowledge.model.User;
import com.devknowledge.model.UserEnvelope;
import com.devknowledge.model.UserTokenGrant;
import com.devknowledge.model.UuidTypeHandler;
import com.devknowledge.security.AdminAccessService;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.config.RuntimeConfigReader;
import com.devknowledge.service.grant.PlatformTokenGrantService;
import com.devknowledge.service.inbox.EnvelopeDeliverRequest;
import com.devknowledge.service.inbox.EnvelopeDeliveryService;
import com.devknowledge.service.inbox.InboxService;
import com.devknowledge.service.ws.RealtimeEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.executor.SimpleExecutor;
import org.apache.ibatis.session.defaults.DefaultSqlSession;
import org.apache.ibatis.transaction.Transaction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("LuckyWheelService - 新人幸运大转盘与信封发奖")
class LuckyWheelServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-29T08:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Mock
    private LuckyWheelPrizeMapper prizeMapper;

    @Mock
    private LuckyWheelKeyPoolMapper keyPoolMapper;

    @Mock
    private LuckyWheelSpinMapper spinMapper;

    @Mock
    private UserMapper userMapper;

    @Mock
    private EnvelopeDeliveryService envelopeDeliveryService;

    @Mock
    private RuntimeConfigReader runtimeConfigReader;

    private EncryptionService encryptionService;

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, LuckyWheelPrize.class);
        TableInfoHelper.initTableInfo(assistant, LuckyWheelKeyPool.class);
        TableInfoHelper.initTableInfo(assistant, LuckyWheelSpin.class);
    }

    @BeforeEach
    void setUp() {
        encryptionService = new EncryptionService("test-lucky-wheel-aes-master-key-32bytes!");
        lenient().when(runtimeConfigReader.getBoolean(LuckyWheelService.CONFIG_KEY_ENABLED, true)).thenReturn(true);
        lenient().when(runtimeConfigReader.getBoolean(LuckyWheelService.CONFIG_KEY_ONLY_NEW_USERS, false)).thenReturn(false);
        lenient().when(runtimeConfigReader.getInt(LuckyWheelService.CONFIG_KEY_MAX_SPINS_PER_IP, 10)).thenReturn(10);
    }

    private LuckyWheelService buildService(int fixedRoll) {
        return new LuckyWheelService(
                prizeMapper,
                keyPoolMapper,
                spinMapper,
                userMapper,
                encryptionService,
                envelopeDeliveryService,
                runtimeConfigReader,
                null,
                FIXED_CLOCK,
                bound -> Math.min(fixedRoll, Math.max(0, bound - 1))
        );
    }

    private User buildUser(UUID userId, Instant createdAt) {
        User u = new User();
        u.setId(userId);
        u.setEmail("player@example.com");
        u.setDisplayName("测试玩家");
        u.setCreatedAt(createdAt);
        return u;
    }

    private LuckyWheelPrize buildPrize(String name, String type, int weight, long tokens, int sortOrder) {
        LuckyWheelPrize p = new LuckyWheelPrize();
        p.setId(UUID.randomUUID());
        p.setName(name);
        p.setPrizeType(type);
        p.setWeight(weight);
        p.setTotalStock(-1);
        p.setRemainingStock(-1);
        p.setTokenAmount(tokens);
        p.setEnabled(true);
        p.setSortOrder(sortOrder);
        p.setCreatedAt(FIXED_NOW);
        p.setUpdatedAt(FIXED_NOW);
        return p;
    }

    @Test
    @DisplayName("默认 only_new_users=false 时，存量老用户未抽过也可参与并看到正确概率")
    void statusAllowsExistingUserByDefault() {
        UUID userId = UUID.randomUUID();
        LuckyWheelPrize thanks = buildPrize("谢谢参与", LuckyWheelService.PRIZE_TYPE_THANKS, 30, 0L, 1);
        LuckyWheelPrize pack100k = buildPrize("100K 体验额度", LuckyWheelService.PRIZE_TYPE_API_KEY, 70, 100_000L, 2);

        when(prizeMapper.selectList(any())).thenReturn(List.of(thanks, pack100k));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW.minus(Duration.ofDays(90))));

        LuckyWheelStatusResponse status = buildService(0).getStatus(userId).block();

        assertThat(status).isNotNull();
        assertThat(status.isEnabled()).isTrue();
        assertThat(status.isEligible()).isTrue();
        assertThat(status.isHasSpun()).isFalse();
        assertThat(status.isOnlyNewUsers()).isFalse();
        assertThat(status.getPrizes()).hasSize(2);
        assertThat(status.getPrizes().get(0).getProbability()).isEqualTo(30.0);
        assertThat(status.getPrizes().get(1).getProbability()).isEqualTo(70.0);
    }

    @Test
    @DisplayName("开启 only_new_users=true 时，超过 7 天注册的老用户无参与资格，近 7 天新用户可参与")
    void statusEnforcesOnlyNewUsersToggle() {
        when(runtimeConfigReader.getBoolean(LuckyWheelService.CONFIG_KEY_ONLY_NEW_USERS, false)).thenReturn(true);
        LuckyWheelPrize pack = buildPrize("100K 体验额度", LuckyWheelService.PRIZE_TYPE_API_KEY, 100, 100_000L, 1);
        when(prizeMapper.selectList(any())).thenReturn(List.of(pack));

        UUID oldUserId = UUID.randomUUID();
        when(spinMapper.findByUserId(oldUserId)).thenReturn(null);
        when(userMapper.selectById(oldUserId)).thenReturn(buildUser(oldUserId, FIXED_NOW.minus(Duration.ofDays(10))));

        LuckyWheelStatusResponse oldStatus = buildService(0).getStatus(oldUserId).block();
        assertThat(oldStatus).isNotNull();
        assertThat(oldStatus.isEligible()).isFalse();
        assertThat(oldStatus.isOnlyNewUsers()).isTrue();
        assertThat(oldStatus.getIneligibleReason()).contains("新注册用户");

        UUID newUserId = UUID.randomUUID();
        when(spinMapper.findByUserId(newUserId)).thenReturn(null);
        when(userMapper.selectById(newUserId)).thenReturn(buildUser(newUserId, FIXED_NOW.minus(Duration.ofDays(2))));

        LuckyWheelStatusResponse newStatus = buildService(0).getStatus(newUserId).block();
        assertThat(newStatus).isNotNull();
        assertThat(newStatus.isEligible()).isTrue();
    }

    @Test
    @DisplayName("抽中 API_KEY 且无 Key 池/兜底 Key 时（默认主流程），落入 PENDING 等待管理员信封发奖")
    void spinWithoutKeyPoolLandsInPendingFulfillment() {
        UUID userId = UUID.randomUUID();
        LuckyWheelPrize thanks = buildPrize("谢谢参与", LuckyWheelService.PRIZE_TYPE_THANKS, 30, 0L, 1);
        LuckyWheelPrize pack1M = buildPrize("1M 进阶额度", LuckyWheelService.PRIZE_TYPE_API_KEY, 70, 1_000_000L, 2);

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW.minus(Duration.ofDays(1))));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("203.0.113.10"), any())).thenReturn(0L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(thanks, pack1M));
        when(prizeMapper.decrementStockAtomically(pack1M.getId())).thenReturn(1);
        when(keyPoolMapper.lockNextAvailableKey(pack1M.getId())).thenReturn(null);

        // roll = 50 -> 落在第二个奖品（1M 进阶额度，区间 [30, 100)）
        LuckyWheelSpinResponse res = buildService(50).spin(userId, "203.0.113.10").block();

        assertThat(res).isNotNull();
        assertThat(res.isWon()).isTrue();
        assertThat(res.getPrizeId()).isEqualTo(pack1M.getId());
        assertThat(res.getPrizeName()).isEqualTo("1M 进阶额度");
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_PENDING);
        assertThat(res.getEnvelopeId()).isNull();
        assertThat(res.getMessage()).contains("恭喜抽中 1M 进阶额度").contains("右上角信封");
        verify(spinMapper).insert(any(LuckyWheelSpin.class));
        verify(envelopeDeliveryService, never()).deliverEnvelopeSync(any());
    }

    @Test
    @DisplayName("抽中 API_KEY 且 Key 池存在可用 Key 时，自动锁定发放并通过信封投递")
    void spinAutoFulfillsFromKeyPool() {
        UUID userId = UUID.randomUUID();
        UUID envelopeId = UUID.randomUUID();
        LuckyWheelPrize prize = buildPrize("200K 标准额度", LuckyWheelService.PRIZE_TYPE_API_KEY, 100, 200_000L, 1);
        prize.setProvider("deepseek");
        prize.setBaseUrl("https://api.deepseek.com/v1");
        prize.setModelName("deepseek-chat");

        LuckyWheelKeyPool poolEntry = new LuckyWheelKeyPool();
        poolEntry.setId(UUID.randomUUID());
        poolEntry.setPrizeId(prize.getId());
        poolEntry.setEncryptedApiKey(encryptionService.encrypt("sk-pool-secret-12345678"));
        poolEntry.setKeyMask("sk-p****5678");
        poolEntry.setStatus(LuckyWheelService.KEY_STATUS_AVAILABLE);

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("198.51.100.5"), any())).thenReturn(1L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(prize));
        when(prizeMapper.decrementStockAtomically(prize.getId())).thenReturn(1);
        when(keyPoolMapper.lockNextAvailableKey(prize.getId())).thenReturn(poolEntry);
        when(keyPoolMapper.markAssigned(poolEntry.getId(), userId)).thenReturn(1);
        when(envelopeDeliveryService.deliverEnvelopeSync(any())).thenReturn(envelopeId);

        LuckyWheelSpinResponse res = buildService(0).spin(userId, "198.51.100.5").block();

        assertThat(res).isNotNull();
        assertThat(res.isWon()).isTrue();
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_FULFILLED);
        assertThat(res.getEnvelopeId()).isEqualTo(envelopeId);

        ArgumentCaptor<EnvelopeDeliverRequest> reqCaptor = ArgumentCaptor.forClass(EnvelopeDeliverRequest.class);
        verify(envelopeDeliveryService).deliverEnvelopeSync(reqCaptor.capture());
        assertThat(reqCaptor.getValue().getRecipientUserId()).isEqualTo(userId);
        assertThat(reqCaptor.getValue().getCategory()).isEqualTo("PRIZE");
        assertThat(reqCaptor.getValue().getApiKey()).isEqualTo("sk-pool-secret-12345678");
        assertThat(reqCaptor.getValue().getProvider()).isEqualTo("deepseek");
        assertThat(reqCaptor.getValue().getTokenAmount()).isEqualTo(200_000L);
        verify(spinMapper).markAutoFulfilled(any(UUID.class), eq(poolEntry.getId()), eq(envelopeId), eq(FIXED_NOW));
    }

    @Test
    @DisplayName("Key 池为空但奖项配置兜底共享 Key 时，自动通过信封投递兜底 Key")
    void spinAutoFulfillsFromSharedFallbackKey() {
        UUID userId = UUID.randomUUID();
        UUID envelopeId = UUID.randomUUID();
        LuckyWheelPrize prize = buildPrize("100K 体验额度", LuckyWheelService.PRIZE_TYPE_API_KEY, 100, 100_000L, 1);
        prize.setEncryptedApiKey(encryptionService.encrypt("sk-shared-fallback-key-9999"));

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("10.0.0.1"), any())).thenReturn(0L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(prize));
        when(prizeMapper.decrementStockAtomically(prize.getId())).thenReturn(1);
        when(keyPoolMapper.lockNextAvailableKey(prize.getId())).thenReturn(null);
        when(envelopeDeliveryService.deliverEnvelopeSync(any())).thenReturn(envelopeId);

        LuckyWheelSpinResponse res = buildService(0).spin(userId, "10.0.0.1").block();

        assertThat(res).isNotNull();
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_FULFILLED);
        assertThat(res.getEnvelopeId()).isEqualTo(envelopeId);
        verify(spinMapper).markAutoFulfilled(any(UUID.class), eq(null), eq(envelopeId), eq(FIXED_NOW));
    }

    @Test
    @DisplayName("并发重复抽奖触发 UNIQUE(user_id) 约束时，干净映射为 HTTP 409")
    void duplicateUserConstraintMapsToHttp409() {
        UUID userId = UUID.randomUUID();
        LuckyWheelPrize thanks = buildPrize("谢谢参与", LuckyWheelService.PRIZE_TYPE_THANKS, 100, 0L, 1);

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("10.0.0.2"), any())).thenReturn(0L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(thanks));
        when(prizeMapper.decrementStockAtomically(thanks.getId())).thenReturn(1);
        doThrow(new DataIntegrityViolationException("duplicate key value violates unique constraint lucky_wheel_spins_user_id_key"))
                .when(spinMapper).insert(any(LuckyWheelSpin.class));

        assertThatThrownBy(() -> buildService(0).spin(userId, "10.0.0.2").block())
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> {
                    ResponseStatusException rse = (ResponseStatusException) ex;
                    assertThat(rse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(rse.getReason()).contains("您已经参与过新人转盘抽奖了");
                });
    }

    @Test
    @DisplayName("IP 今日抽奖次数超限时返回 HTTP 429")
    void ipDailyLimitReturns429() {
        UUID userId = UUID.randomUUID();
        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("203.0.113.99"), any())).thenReturn(10L);

        assertThatThrownBy(() -> buildService(0).spin(userId, "203.0.113.99").block())
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }

    @Test
    @DisplayName("限量奖品并发抢空时自动重试下一可用奖项")
    void spinRetriesWhenLimitedStockDepletesConcurrently() {
        UUID userId = UUID.randomUUID();
        LuckyWheelPrize rare = buildPrize("1 亿锦鲤大奖", LuckyWheelService.PRIZE_TYPE_API_KEY, 50, 100_000_000L, 1);
        rare.setTotalStock(1);
        rare.setRemainingStock(1);
        LuckyWheelPrize thanks = buildPrize("谢谢参与", LuckyWheelService.PRIZE_TYPE_THANKS, 50, 0L, 2);

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("10.0.0.8"), any())).thenReturn(0L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(rare, thanks));
        // 首次选中 rare 但原子扣减返回 0（被其他请求抢光），第二次回落到 thanks
        when(prizeMapper.decrementStockAtomically(rare.getId())).thenReturn(0);
        when(prizeMapper.decrementStockAtomically(thanks.getId())).thenReturn(1);

        LuckyWheelSpinResponse res = buildService(0).spin(userId, "10.0.0.8").block();

        assertThat(res).isNotNull();
        assertThat(res.getPrizeId()).isEqualTo(thanks.getId());
        assertThat(res.isWon()).isFalse();
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_NONE);
    }

    @Test
    @DisplayName("管理员手动通过信封发奖：投递加密信封并标记 FULFILLED，重复发奖返回 409")
    void adminFulfillSpinDeliversEnvelopeAndPreventsDoubleFulfill() {
        UUID adminId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID spinId = UUID.randomUUID();
        UUID prizeId = UUID.randomUUID();
        UUID envelopeId = UUID.randomUUID();

        LuckyWheelSpin pendingSpin = new LuckyWheelSpin();
        pendingSpin.setId(spinId);
        pendingSpin.setUserId(userId);
        pendingSpin.setPrizeId(prizeId);
        pendingSpin.setPrizeName("5M 高能额度");
        pendingSpin.setPrizeType(LuckyWheelService.PRIZE_TYPE_API_KEY);
        pendingSpin.setTokenAmount(5_000_000L);
        pendingSpin.setFulfillmentStatus(LuckyWheelService.FULFILLMENT_PENDING);
        pendingSpin.setCreatedAt(FIXED_NOW);

        when(spinMapper.lockById(spinId)).thenReturn(pendingSpin);
        when(prizeMapper.selectById(prizeId)).thenReturn(null);
        when(envelopeDeliveryService.deliverEnvelopeSync(any())).thenReturn(envelopeId);
        when(spinMapper.markFulfilledIfPending(spinId, envelopeId, FIXED_NOW, adminId)).thenReturn(1);
        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));

        AdminFulfillSpinRequest req = AdminFulfillSpinRequest.builder()
                .apiKey("sk-manual-gift-abcdef1234")
                .provider("openai")
                .baseUrl("https://api.openai.com/v1")
                .modelName("gpt-4o-mini")
                .customMessage("欢迎体验 DevKnowledge！")
                .build();

        AdminLuckyWheelSpinResponse res = buildService(0).fulfillSpin(adminId, spinId, req).block();

        assertThat(res).isNotNull();
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_FULFILLED);
        assertThat(res.getEnvelopeId()).isEqualTo(envelopeId);
        assertThat(res.getFulfilledBy()).isEqualTo(adminId);
        assertThat(res.getUserEmail()).isEqualTo("player@example.com");

        ArgumentCaptor<EnvelopeDeliverRequest> captor = ArgumentCaptor.forClass(EnvelopeDeliverRequest.class);
        verify(envelopeDeliveryService).deliverEnvelopeSync(captor.capture());
        assertThat(captor.getValue().getApiKey()).isEqualTo("sk-manual-gift-abcdef1234");
        assertThat(captor.getValue().getBody()).contains("欢迎体验 DevKnowledge！");

        // 再次发奖 -> 已 FULFILLED，抛 409
        assertThatThrownBy(() -> buildService(0).fulfillSpin(adminId, spinId, req).block())
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    @DisplayName("管理员新增奖项与批量导入 Key 池：仅加密存储并脱敏展示，不泄露明文")
    void adminCreatePrizeAndImportKeyPoolEncryptAndMaskKeys() {
        when(prizeMapper.selectList(any())).thenReturn(List.of());

        AdminLuckyWheelPrizeRequest createReq = AdminLuckyWheelPrizeRequest.builder()
                .name("10M 旗舰额度")
                .prizeType("API_KEY")
                .description("旗舰模型体验")
                .weight(5)
                .totalStock(20)
                .provider("deepseek")
                .baseUrl("https://api.deepseek.com/v1")
                .modelName("deepseek-chat")
                .apiKey("sk-top-secret-flagship-8888")
                .tokenAmount(10_000_000L)
                .enabled(true)
                .sortOrder(6)
                .build();

        AdminLuckyWheelPrizeResponse created = buildService(0).createPrize(createReq).block();

        assertThat(created).isNotNull();
        assertThat(created.isHasSharedApiKey()).isTrue();
        assertThat(created.getSharedApiKeyMask()).isNotEqualTo("sk-top-secret-flagship-8888");
        assertThat(created.getSharedApiKeyMask()).contains("****");

        ArgumentCaptor<LuckyWheelPrize> prizeCaptor = ArgumentCaptor.forClass(LuckyWheelPrize.class);
        verify(prizeMapper).insert(prizeCaptor.capture());
        assertThat(prizeCaptor.getValue().getEncryptedApiKey()).isNotEqualTo("sk-top-secret-flagship-8888");
        assertThat(encryptionService.decrypt(prizeCaptor.getValue().getEncryptedApiKey()))
                .isEqualTo("sk-top-secret-flagship-8888");

        // 批量导入 Key 池（含空行与重复行）
        UUID prizeId = created.getId();
        when(prizeMapper.selectById(prizeId)).thenReturn(prizeCaptor.getValue());
        when(keyPoolMapper.countAvailableByPrize(prizeId)).thenReturn(2L);

        AdminImportKeyPoolResponse importRes = buildService(0).importKeyPool(
                prizeId,
                AdminImportKeyPoolRequest.builder()
                        .apiKeys(List.of("sk-pool-key-1111", "  ", "sk-pool-key-2222", "sk-pool-key-1111"))
                        .build()
        ).block();

        assertThat(importRes).isNotNull();
        assertThat(importRes.getImportedCount()).isEqualTo(2);
        assertThat(importRes.getSkippedCount()).isEqualTo(2);
        assertThat(importRes.getAvailableCount()).isEqualTo(2L);
        verify(keyPoolMapper, times(2)).insert(any(LuckyWheelKeyPool.class));
    }

    @Test
    @DisplayName("管理员更新奖项支持清空兜底共享 API Key 并按状态筛选分页查看中奖记录")
    void adminUpdatePrizeClearsSharedKeyAndListsSpins() {
        LuckyWheelPrize existing = buildPrize("1M 进阶额度", LuckyWheelService.PRIZE_TYPE_API_KEY, 12, 1_000_000L, 4);
        existing.setEncryptedApiKey(encryptionService.encrypt("sk-old-shared-key-1234"));

        when(prizeMapper.selectById(existing.getId())).thenReturn(existing);
        when(prizeMapper.selectList(any())).thenReturn(List.of(existing));
        when(keyPoolMapper.countStatsByPrize()).thenReturn(List.of());

        AdminLuckyWheelPrizeRequest updateReq = AdminLuckyWheelPrizeRequest.builder()
                .name("1M 进阶额度（更新）")
                .prizeType("API_KEY")
                .weight(20)
                .totalStock(-1)
                .tokenAmount(1_000_000L)
                .clearApiKey(true)
                .enabled(true)
                .sortOrder(4)
                .build();

        AdminLuckyWheelPrizeResponse updated = buildService(0).updatePrize(existing.getId(), updateReq).block();

        assertThat(updated).isNotNull();
        assertThat(updated.getName()).isEqualTo("1M 进阶额度（更新）");
        assertThat(updated.isHasSharedApiKey()).isFalse();
        assertThat(updated.getSharedApiKeyMask()).isNull();
        verify(prizeMapper).update(eq(null), any());

        when(spinMapper.countAdminSpins("PENDING")).thenReturn(1L);
        when(spinMapper.countPendingSpins()).thenReturn(1L);
        when(spinMapper.listAdminSpins("PENDING", 0, 20)).thenReturn(List.of(
                AdminLuckyWheelSpinResponse.builder()
                        .id(UUID.randomUUID())
                        .userEmail("winner@example.com")
                        .prizeName("1M 进阶额度（更新）")
                        .fulfillmentStatus(LuckyWheelService.FULFILLMENT_PENDING)
                        .build()
        ));

        var page = buildService(0).listAdminSpins("pending", 1, 20).block();
        assertThat(page).isNotNull();
        assertThat(page.getTotal()).isEqualTo(1L);
        assertThat(page.getPendingCount()).isEqualTo(1L);
        assertThat(page.getItems()).hasSize(1);
    }

    @Test
    @DisplayName("S8 + S11：抽奖事务内对有效 IP 先加咨询锁再查日频控，且托管额度自动发奖使用 PROPAGATION_NESTED 隔离异常")
    void spinAcquiresIpAdvisoryLockAndUsesNestedSavepointForManagedGrantAutoFulfill() {
        UUID userId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();

        LuckyWheelPrize prize = buildPrize("500K 托管额度", LuckyWheelService.PRIZE_TYPE_TOKEN_PACK, 100, 500_000L, 1);
        prize.setChannelId(channelId);

        PlatformAiChannel channel = new PlatformAiChannel();
        channel.setId(channelId);
        channel.setProvider("deepseek");
        channel.setDefaultModel("deepseek-chat");
        channel.setEnabled(true);

        PlatformTokenGrantService grantService = mock(PlatformTokenGrantService.class);
        when(grantService.findEnabledChannelSync(channelId)).thenReturn(channel);
        when(grantService.issueGrantSync(
                eq(userId), eq(channelId), any(), eq(500_000L),
                eq(PlatformTokenGrantService.SOURCE_LUCKY_WHEEL), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("simulated savepoint failure"));

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        List<Integer> recordedPropagations = new ArrayList<>();
        SimpleTransactionStatus outerStatus = new SimpleTransactionStatus();
        SimpleTransactionStatus nestedStatus = new SimpleTransactionStatus();
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(inv -> {
            TransactionDefinition def = inv.getArgument(0);
            recordedPropagations.add(def.getPropagationBehavior());
            return def.getPropagationBehavior() == TransactionDefinition.PROPAGATION_NESTED
                    ? nestedStatus
                    : outerStatus;
        });

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("203.0.113.10"), any())).thenReturn(0L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(prize));
        when(prizeMapper.decrementStockAtomically(prize.getId())).thenReturn(1);
        when(keyPoolMapper.lockNextAvailableKey(prize.getId())).thenReturn(null);

        LuckyWheelService txService = new LuckyWheelService(
                prizeMapper,
                keyPoolMapper,
                spinMapper,
                userMapper,
                encryptionService,
                envelopeDeliveryService,
                runtimeConfigReader,
                new TransactionTemplate(txManager),
                FIXED_CLOCK,
                bound -> 0
        );
        txService.setPlatformTokenGrantService(grantService);

        LuckyWheelSpinResponse res = txService.spin(userId, "203.0.113.10").block();

        assertThat(res).isNotNull();
        assertThat(res.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_PENDING);
        assertThat(recordedPropagations).containsExactly(
                TransactionDefinition.PROPAGATION_REQUIRED,
                TransactionDefinition.PROPAGATION_NESTED);

        // 验证事务内先加 IP 咨询锁再查当日频控并落盘
        InOrder order = inOrder(spinMapper);
        order.verify(spinMapper).acquireIpAdvisoryLock("lucky_wheel_ip:203.0.113.10");
        order.verify(spinMapper).countByIpSince(eq("203.0.113.10"), any());
        order.verify(spinMapper).insert(any(LuckyWheelSpin.class));

        // 验证内层 Savepoint 回滚而外层事务正常提交，未污染外层 PG 事务
        verify(txManager).rollback(nestedStatus);
        verify(txManager).commit(outerStatus);
    }

    @Test
    @DisplayName("B4：LuckyWheelController 默认不信任代理头、拒绝 deadbeef 等非法 IP 串，并优先委托 IpRateLimiter")
    void luckyWheelControllerSecureClientIpExtractionAndDelegation() {
        UUID userId = UUID.randomUUID();
        LuckyWheelService mockWheelService = mock(LuckyWheelService.class);
        AdminAccessService mockAdminAccess = mock(AdminAccessService.class);
        LuckyWheelSpinResponse stubResp = LuckyWheelSpinResponse.builder()
                .spinId(UUID.randomUUID())
                .prizeName("谢谢参与")
                .prizeType(LuckyWheelService.PRIZE_TYPE_THANKS)
                .fulfillmentStatus(LuckyWheelService.FULFILLMENT_NONE)
                .build();
        when(mockWheelService.spin(eq(userId), any())).thenReturn(Mono.just(stubResp));

        var auth = new UsernamePasswordAuthenticationToken(userId, null, List.of());

        // 1. 无 IpRateLimiter 且无配置时默认不信任代理头（false），忽略伪造 X-Forwarded-For
        LuckyWheelController defaultCtrl = new LuckyWheelController(mockWheelService, mockAdminAccess, null);
        MockServerWebExchange spoofedExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/lucky-wheel/spin")
                        .header("X-Forwarded-For", "1.2.3.4")
                        .remoteAddress(new InetSocketAddress("198.51.100.7", 8080))
                        .build());
        defaultCtrl.spin(spoofedExchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block();
        verify(mockWheelService).spin(userId, "198.51.100.7");

        // 2. 开启信任代理头时拒绝 "deadbeef" 等不含 ./: 的非法串，回退到合法 X-Forwarded-For
        RuntimeConfigReader trustReader = mock(RuntimeConfigReader.class);
        when(trustReader.getBoolean("security.trust_forwarded_headers", false)).thenReturn(true);
        LuckyWheelController trustedCtrl = new LuckyWheelController(mockWheelService, mockAdminAccess, trustReader);
        MockServerWebExchange invalidHeaderExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/lucky-wheel/spin")
                        .header("CF-Connecting-IP", "deadbeef")
                        .header("X-Forwarded-For", "deadbeef, 203.0.113.42:54321")
                        .remoteAddress(new InetSocketAddress("10.0.0.1", 8080))
                        .build());
        trustedCtrl.spin(invalidHeaderExchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block();
        verify(mockWheelService).spin(userId, "203.0.113.42");

        // 3. 注入 IpRateLimiter 时优先委托其提取客户端 IP
        IpRateLimiter rateLimiter = new IpRateLimiter(FIXED_CLOCK, true);
        defaultCtrl.setIpRateLimiter(rateLimiter);
        MockServerWebExchange delegatedExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/lucky-wheel/spin")
                        .header("CF-Connecting-IP", "203.0.113.88")
                        .remoteAddress(new InetSocketAddress("10.0.0.1", 8080))
                        .build());
        defaultCtrl.spin(delegatedExchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block();
        verify(mockWheelService).spin(userId, "203.0.113.88");
    }

    @Test
    @DisplayName("P0 回归（S8）：真实 MyBatis DefaultSqlSession 执行 acquireIpAdvisoryLock 返回 Integer(1)，不触发 void 构造异常")
    void mybatisSqlSessionExecutesAcquireIpAdvisoryLockReturningInteger() throws Exception {
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.getTypeHandlerRegistry().register(UUID.class, UuidTypeHandler.class);
        cfg.addMapper(LuckyWheelSpinMapper.class);

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);

        when(conn.prepareStatement(anyString())).thenReturn(ps);
        lenient().when(ps.execute()).thenReturn(true);
        lenient().when(ps.getResultSet()).thenReturn(rs);
        lenient().when(ps.getMoreResults()).thenReturn(false);
        lenient().when(ps.getUpdateCount()).thenReturn(-1);
        lenient().when(rs.getMetaData()).thenReturn(meta);
        lenient().when(meta.getColumnCount()).thenReturn(1);
        lenient().when(meta.getColumnLabel(1)).thenReturn("?column?");
        lenient().when(meta.getColumnName(1)).thenReturn("?column?");
        lenient().when(meta.getColumnType(1)).thenReturn(Types.INTEGER);
        lenient().when(meta.getColumnClassName(1)).thenReturn(Integer.class.getName());
        lenient().when(rs.next()).thenReturn(true, false);
        lenient().when(rs.getInt("?column?")).thenReturn(1);
        lenient().when(rs.getInt(1)).thenReturn(1);
        lenient().when(rs.wasNull()).thenReturn(false);

        Transaction tx = mock(Transaction.class);
        when(tx.getConnection()).thenReturn(conn);
        SimpleExecutor executor = new SimpleExecutor(cfg, tx);
        try (DefaultSqlSession sqlSession = new DefaultSqlSession(cfg, executor, false)) {
            LuckyWheelSpinMapper realMapper = sqlSession.getMapper(LuckyWheelSpinMapper.class);
            Integer lockResult = realMapper.acquireIpAdvisoryLock("lucky_wheel_ip:203.0.113.10");
            assertThat(lockResult).isEqualTo(1);
        }

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertThat(sqlCaptor.getValue()).contains("SELECT 1 FROM pg_advisory_xact_lock(hashtext(?))");
        verify(ps).setString(1, "lucky_wheel_ip:203.0.113.10");
    }

    @Test
    @DisplayName("R3 回归：嵌套 Savepoint 内投递信封后发生回滚绝不推送幽灵 inbox.new，仅 Savepoint 与外层均提交后推送")
    void nestedSavepointRollbackSuppressesGhostInboxWsPushWhileSuccessPushesAfterCommit() {
        UUID userId = UUID.randomUUID();
        UUID channelId = UUID.randomUUID();

        LuckyWheelPrize prize = buildPrize("500K 托管额度", LuckyWheelService.PRIZE_TYPE_TOKEN_PACK, 100, 500_000L, 1);
        prize.setChannelId(channelId);

        PlatformAiChannel channel = new PlatformAiChannel();
        channel.setId(channelId);
        channel.setProvider("deepseek");
        channel.setDefaultModel("deepseek-chat");
        channel.setEnabled(true);

        UserTokenGrant issuedGrant = new UserTokenGrant();
        issuedGrant.setId(UUID.randomUUID());
        issuedGrant.setUserId(userId);
        issuedGrant.setChannelId(channelId);

        PlatformTokenGrantService grantService = mock(PlatformTokenGrantService.class);
        when(grantService.findEnabledChannelSync(channelId)).thenReturn(channel);
        when(grantService.issueGrantSync(
                eq(userId), eq(channelId), any(), eq(500_000L),
                eq(PlatformTokenGrantService.SOURCE_LUCKY_WHEEL), any(), any(), any(), any(), any()))
                .thenReturn(issuedGrant);

        UserEnvelopeMapper envelopeMapper = mock(UserEnvelopeMapper.class);
        RealtimeEventPublisher wsPublisher = mock(RealtimeEventPublisher.class);
        List<UserEnvelope> insertedEnvelopes = new ArrayList<>();
        when(envelopeMapper.insert(any(UserEnvelope.class))).thenAnswer(inv -> {
            UserEnvelope env = inv.getArgument(0);
            insertedEnvelopes.add(env);
            return 1;
        });

        InboxService realInbox = new InboxService(
                envelopeMapper, userMapper, encryptionService, mock(AiConfigService.class),
                wsPublisher, new ObjectMapper().findAndRegisterModules());
        realInbox.setPlatformTokenGrantService(grantService);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        SimpleTransactionStatus outerStatus = new SimpleTransactionStatus();
        SimpleTransactionStatus nestedStatus = new SimpleTransactionStatus();
        List<Integer> syncCountAtOuterCommit = new ArrayList<>();
        List<Boolean> wsPushedBeforeOuterCommit = new ArrayList<>();

        when(txManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(inv -> {
            TransactionDefinition def = inv.getArgument(0);
            if (def.getPropagationBehavior() == TransactionDefinition.PROPAGATION_NESTED) {
                return nestedStatus;
            }
            // 在真实的 boundedElastic 执行线程上激活 TransactionSynchronizationManager（与 DataSourceTransactionManager 一致）
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(true);
            return outerStatus;
        });
        org.mockito.Mockito.doAnswer(inv -> {
            if (inv.getArgument(0) == outerStatus) {
                try {
                    List<TransactionSynchronization> syncs =
                            new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
                    syncCountAtOuterCommit.add(syncs.size());
                    wsPushedBeforeOuterCommit.add(
                            !org.mockito.Mockito.mockingDetails(wsPublisher).getInvocations().isEmpty());
                    syncs.forEach(TransactionSynchronization::afterCommit);
                } finally {
                    TransactionSynchronizationManager.clear();
                }
            }
            return null;
        }).when(txManager).commit(any());
        org.mockito.Mockito.doAnswer(inv -> {
            if (inv.getArgument(0) == outerStatus) {
                TransactionSynchronizationManager.clear();
            }
            return null;
        }).when(txManager).rollback(any());

        when(userMapper.selectById(userId)).thenReturn(buildUser(userId, FIXED_NOW));
        when(spinMapper.findByUserId(userId)).thenReturn(null);
        when(spinMapper.countByIpSince(eq("203.0.113.55"), any())).thenReturn(0L);
        when(prizeMapper.selectList(any())).thenReturn(List.of(prize));
        when(prizeMapper.decrementStockAtomically(prize.getId())).thenReturn(1);
        when(keyPoolMapper.lockNextAvailableKey(prize.getId())).thenReturn(null);

        LuckyWheelService wheelWithRealInbox = new LuckyWheelService(
                prizeMapper, keyPoolMapper, spinMapper, userMapper, encryptionService,
                realInbox, runtimeConfigReader, new TransactionTemplate(txManager), FIXED_CLOCK, bound -> 0);
        wheelWithRealInbox.setPlatformTokenGrantService(grantService);

        // 1. Savepoint 在 deliverEnvelopeSync 之后失败回滚 -> 绝不注册 afterCommit，外层提交后不发幽灵 WS 推送
        when(spinMapper.markAutoFulfilledWithGrant(any(UUID.class), any(UUID.class), eq(issuedGrant.getId()), eq(FIXED_NOW)))
                .thenThrow(new RuntimeException("simulated markAutoFulfilledWithGrant failure"));

        LuckyWheelSpinResponse rolledBackRes = wheelWithRealInbox.spin(userId, "203.0.113.55").block();
        assertThat(rolledBackRes).isNotNull();
        assertThat(rolledBackRes.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_PENDING);
        assertThat(syncCountAtOuterCommit).containsExactly(0);
        verify(wsPublisher, never()).pushToUser(eq(userId), eq("inbox.new"), any());

        // 2. Savepoint 成功 -> 外层调度 scheduleWsPushAfterCommit，外层 commit 前不推送，afterCommit 后精准推送 1 次 inbox.new
        when(spinMapper.markAutoFulfilledWithGrant(any(UUID.class), any(UUID.class), eq(issuedGrant.getId()), eq(FIXED_NOW)))
                .thenReturn(1);
        when(envelopeMapper.selectById(any(UUID.class))).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            return insertedEnvelopes.stream().filter(e -> id.equals(e.getId())).findFirst().orElse(null);
        });

        LuckyWheelSpinResponse okRes = wheelWithRealInbox.spin(userId, "203.0.113.55").block();
        assertThat(okRes).isNotNull();
        assertThat(okRes.getFulfillmentStatus()).isEqualTo(LuckyWheelService.FULFILLMENT_FULFILLED);
        assertThat(syncCountAtOuterCommit).containsExactly(0, 1);
        assertThat(wsPushedBeforeOuterCommit).containsExactly(false, false);
        verify(wsPublisher, times(1)).pushToUser(eq(userId), eq("inbox.new"), any());
    }
}
