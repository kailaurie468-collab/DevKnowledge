package com.devknowledge.service;

import com.devknowledge.controller.SkillController;
import com.devknowledge.dto.ExtractSkillRequest;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.Skill;
import com.devknowledge.model.SkillStep;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.EncryptionService;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.AiChunkType;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.ReActAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Skill 主链路解密、非阻塞调度与落库时序回归测试
 */
@DisplayName("SkillExtractionService - AES 解密、非阻塞查库与落库时序")
class SkillExtractionServiceDecryptionTest {

    private static final String MASTER_KEY = "skill-test-aes-master-key-2026-ok";
    private static final String PLAIN_API_KEY = "sk-live-decrypted-secret-key-9988";

    private EncryptionService encryptionService;
    private UserAiConfigMapper aiConfigMapper;
    private AiConfigService aiConfigService;
    private ReActAgent reactAgent;
    private SkillService skillService;
    private ObjectMapper objectMapper;
    private SkillExtractionService extractionService;

    private UUID userId;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        encryptionService = new EncryptionService(MASTER_KEY);
        aiConfigMapper = mock(UserAiConfigMapper.class);
        aiConfigService = new AiConfigService(aiConfigMapper, new AiProviderFactory(List.of()), encryptionService);
        reactAgent = mock(ReActAgent.class);
        skillService = mock(SkillService.class);
        objectMapper = new ObjectMapper();
        extractionService = new SkillExtractionService(reactAgent, aiConfigService, skillService, objectMapper);
    }

    @Test
    @DisplayName("extractSkill 通过 getActiveDecryptedConfig 在 boundedElastic 解密 API Key，不在 NonBlocking 调用线程阻塞且不污染原实体")
    void extractSkillDecryptsKeyOnBoundedElasticWithoutBlockingCaller() {
        String cipherApiKey = encryptionService.encrypt(PLAIN_API_KEY);
        UserAiConfig dbEntity = new UserAiConfig();
        dbEntity.setId(UUID.randomUUID());
        dbEntity.setUserId(userId);
        dbEntity.setProvider("openai");
        dbEntity.setBaseUrl("https://api.openai.com/v1");
        dbEntity.setModel("gpt-4o-mini");
        dbEntity.setMaxTokens(2048);
        dbEntity.setIsActive(true);
        dbEntity.setApiKey(cipherApiKey);

        AtomicBoolean mapperCalledBeforeSubscribe = new AtomicBoolean(false);
        AtomicReference<String> dbQueryThreadName = new AtomicReference<>();
        AtomicBoolean dbQueryRanOnNonBlocking = new AtomicBoolean(true);

        when(aiConfigMapper.selectOne(any())).thenAnswer(invocation -> {
            dbQueryThreadName.set(Thread.currentThread().getName());
            dbQueryRanOnNonBlocking.set(Schedulers.isInNonBlockingThread());
            return dbEntity;
        });

        when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(UserAiConfig.class), anyInt()))
                .thenReturn(Flux.just(
                        AiChunk.text("{\"name\":\"自动构建\",\"steps\":[]}"),
                        AiChunk.done()
                ));

        ExtractSkillRequest req = new ExtractSkillRequest();
        req.setDescription("构建并验证 Spring Boot 服务");

        Scheduler nonBlockingCaller = Schedulers.newParallel("netty-eventloop-sim", 1);
        try {
            // 构造流但未订阅前，绝不提前同步查库
            Flux<AiChunk> pipeline = Mono.fromCallable(() -> {
                        Flux<AiChunk> f = extractionService.extractSkill(userId, req);
                        mapperCalledBeforeSubscribe.set(dbQueryThreadName.get() != null);
                        return f;
                    })
                    .subscribeOn(nonBlockingCaller)
                    .flatMapMany(f -> f);

            List<AiChunk> chunks = pipeline.collectList().block(Duration.ofSeconds(3));

            assertThat(mapperCalledBeforeSubscribe.get()).isFalse();
            assertThat(dbQueryRanOnNonBlocking.get()).isFalse();
            assertThat(dbQueryThreadName.get()).contains("boundedElastic");
            assertThat(chunks).extracting(AiChunk::getType)
                    .containsExactly(AiChunkType.TEXT, AiChunkType.DONE);

            // 验证传入 ReActAgent 的是已解密明文副本，而原实体仍保持密文
            ArgumentCaptor<UserAiConfig> configCaptor = ArgumentCaptor.forClass(UserAiConfig.class);
            verify(reactAgent).run(anyString(), eq("构建并验证 Spring Boot 服务"),
                    anyList(), anyMap(), configCaptor.capture(), eq(1));

            UserAiConfig passedConfig = configCaptor.getValue();
            assertThat(passedConfig).isNotSameAs(dbEntity);
            assertThat(passedConfig.getApiKey()).isEqualTo(PLAIN_API_KEY);
            assertThat(dbEntity.getApiKey()).isEqualTo(cipherApiKey);
        } finally {
            nonBlockingCaller.dispose();
        }
    }

    @Test
    @DisplayName("用户未配置 AI 服务商时，extractSkill 返回明确错误与 DONE，不调用 ReActAgent")
    void extractSkillEmitsErrorWhenNoActiveConfig() {
        when(aiConfigMapper.selectOne(any())).thenReturn(null);

        ExtractSkillRequest req = new ExtractSkillRequest();
        req.setDescription("测试无配置场景");

        List<AiChunk> chunks = extractionService.extractSkill(userId, req)
                .collectList()
                .block(Duration.ofSeconds(2));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).getType()).isEqualTo(AiChunkType.ERROR);
        assertThat(chunks.get(0).getContent()).contains("配置 AI 服务商");
        assertThat(chunks.get(1).getType()).isEqualTo(AiChunkType.DONE);
        verify(reactAgent, never()).run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt());
    }

    @Test
    @DisplayName("SkillController.extract 未认证时返回 401；已认证时等待落库完成后严格按 text -> saved -> done 顺序推送")
    void skillControllerExtractWaitsForPersistenceBeforeEmittingDone() {
        SkillSuggestionService suggestionService = mock(SkillSuggestionService.class);
        SkillController controller = new SkillController(skillService, extractionService, suggestionService, objectMapper);

        ExtractSkillRequest req = new ExtractSkillRequest();
        req.setDescription("编写单元测试并校验覆盖率");
        req.setCategory("testing");

        // 1. 未认证 -> 401
        assertThatThrownBy(() -> controller.extract(req).collectList().block(Duration.ofSeconds(2)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(401));

        // 2. 已认证 -> 流式提取 -> 延迟模拟落库 -> saved 在 done 之前发出
        UserAiConfig dbEntity = new UserAiConfig();
        dbEntity.setId(UUID.randomUUID());
        dbEntity.setUserId(userId);
        dbEntity.setProvider("openai");
        dbEntity.setBaseUrl("https://api.openai.com/v1");
        dbEntity.setModel("gpt-4o-mini");
        dbEntity.setIsActive(true);
        dbEntity.setApiKey(encryptionService.encrypt(PLAIN_API_KEY));
        when(aiConfigMapper.selectOne(any())).thenReturn(dbEntity);

        String streamedJson = "{\"name\":\"单元测试规范\",\"description\":\"标准单测流程\",\"steps\":[{\"title\":\"断言验证\",\"stepType\":\"validation\"}]}";
        when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(UserAiConfig.class), anyInt()))
                .thenReturn(Flux.just(AiChunk.text(streamedJson), AiChunk.done()));

        AtomicBoolean persistedBeforeDone = new AtomicBoolean(false);
        UUID savedSkillId = UUID.randomUUID();
        when(skillService.createSkill(eq(userId), any(Skill.class), any())).thenAnswer(inv ->
                Mono.delay(Duration.ofMillis(30)).map(tick -> {
                    Skill saved = new Skill();
                    saved.setId(savedSkillId);
                    saved.setName("单元测试规范");
                    saved.setCategory("testing");
                    SkillStep step = new SkillStep();
                    step.setTitle("断言验证");
                    saved.setSteps(List.of(step));
                    persistedBeforeDone.set(true);
                    return saved;
                }));

        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken(userId, null, List.of());

        List<ServerSentEvent<String>> events = controller.extract(req)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .collectList()
                .block(Duration.ofSeconds(3));

        assertThat(persistedBeforeDone.get()).isTrue();
        assertThat(events).extracting(ServerSentEvent::event)
                .containsExactly("text", "saved", "done");
        assertThat(events.get(1).data()).contains(savedSkillId.toString());
        assertThat(events.get(2).data()).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("B5 + S6：extractSkill 遇 ResponseStatusException/AccessDeniedException 直接透传，其余异常先脱敏")
    void extractSkillPropagatesStatusErrorsAndSanitizesOtherErrors() {
        AiConfigService mockConfigSvc = mock(AiConfigService.class);
        SkillExtractionService svc = new SkillExtractionService(reactAgent, mockConfigSvc, skillService, objectMapper);

        ExtractSkillRequest req = new ExtractSkillRequest();
        req.setDescription("提取 Skill 流程");

        // 1. 402 ResponseStatusException 直接透传
        when(mockConfigSvc.getActiveDecryptedConfig(userId))
                .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "官方赠送额度已用完")));
        assertThatThrownBy(() -> svc.extractSkill(userId, req).collectList().block(Duration.ofSeconds(2)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.PAYMENT_REQUIRED));

        // 2. AccessDeniedException 直接透传
        when(mockConfigSvc.getActiveDecryptedConfig(userId))
                .thenReturn(Mono.error(new AccessDeniedException("无权访问")));
        assertThatThrownBy(() -> svc.extractSkill(userId, req).collectList().block(Duration.ofSeconds(2)))
                .isInstanceOf(AccessDeniedException.class);

        // 3. 普通异常先过 SensitiveDataSanitizer 再发 AiChunk.error
        when(mockConfigSvc.getActiveDecryptedConfig(userId))
                .thenReturn(Mono.error(new RuntimeException("upstream failed api_key=sk-secret-abc123")));
        List<AiChunk> chunks = svc.extractSkill(userId, req).collectList().block(Duration.ofSeconds(2));
        assertThat(chunks).extracting(AiChunk::getType).containsExactly(AiChunkType.ERROR, AiChunkType.DONE);
        assertThat(chunks.get(0).getContent())
                .contains("[REDACTED]")
                .doesNotContain("sk-secret-abc123");
    }
}
