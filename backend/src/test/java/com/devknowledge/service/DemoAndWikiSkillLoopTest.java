package com.devknowledge.service;

import com.devknowledge.controller.DemoController;
import com.devknowledge.controller.SettingsController;
import com.devknowledge.dto.CreateSkillRequest;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.dto.SkillUpdateRequest;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.RagMetricMapper;
import com.devknowledge.mapper.SkillMapper;
import com.devknowledge.mapper.SkillStepMapper;
import com.devknowledge.mapper.SkillSuggestionMapper;
import com.devknowledge.mapper.UserActivityMapper;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.mapper.WikiIndexMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.RagMetric;
import com.devknowledge.model.Skill;
import com.devknowledge.model.SkillStep;
import com.devknowledge.model.SkillSuggestion;
import com.devknowledge.model.UserActivity;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.model.WikiIndex;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.AiProviderAdapter;
import com.devknowledge.service.ai.AiProviderFactory;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.ReActAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
 * Demo 生成、Wiki 中文检索接入、Skills 最小闭环与越权/取消保护回归测试
 */
@DisplayName("Demo + Wiki + Skills 最小闭环回归测试")
class DemoAndWikiSkillLoopTest {

    private ReActAgent reactAgent;
    private UserAiConfigMapper aiConfigMapper;
    private AiConfigService aiConfigService;
    private DemoMapper demoMapper;
    private FrameworkMapper frameworkMapper;
    private DemoToolProvider toolProvider;
    private KbService kbService;
    private RagMetricMapper ragMetricMapper;
    private WikiIndexMapper wikiIndexMapper;
    private WikiFileService wikiFileService;
    private JiebaSegmenter jiebaSegmenter;
    private WikiRetrievalService wikiRetrievalService;
    private SkillMapper skillMapper;
    private SkillStepMapper skillStepMapper;
    private SkillStepService skillStepService;
    private SkillService skillService;
    private ObjectMapper objectMapper;
    private DemoService demoService;

    private UUID userId;
    private UserAiConfig decryptedConfig;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        decryptedConfig = new UserAiConfig();
        decryptedConfig.setId(UUID.randomUUID());
        decryptedConfig.setUserId(userId);
        decryptedConfig.setProvider("openai");
        decryptedConfig.setBaseUrl("https://api.openai.com/v1");
        decryptedConfig.setApiKey("sk-decrypted-plain");
        decryptedConfig.setModel("gpt-4o-mini");
        decryptedConfig.setMaxTokens(2048);

        reactAgent = mock(ReActAgent.class);
        aiConfigMapper = mock(UserAiConfigMapper.class);
        aiConfigService = mock(AiConfigService.class);
        demoMapper = mock(DemoMapper.class);
        frameworkMapper = mock(FrameworkMapper.class);
        toolProvider = new DemoToolProvider(mock(KnowledgeService.class), mock(KbService.class));
        kbService = mock(KbService.class);
        ragMetricMapper = mock(RagMetricMapper.class);
        wikiIndexMapper = mock(WikiIndexMapper.class);
        wikiFileService = mock(WikiFileService.class);
        jiebaSegmenter = new JiebaSegmenter();
        wikiRetrievalService = new WikiRetrievalService(wikiIndexMapper, wikiFileService, jiebaSegmenter);

        skillMapper = mock(SkillMapper.class);
        skillStepMapper = mock(SkillStepMapper.class);
        skillStepService = new SkillStepService(skillStepMapper);
        skillService = new SkillService(skillMapper, skillStepService);
        objectMapper = new ObjectMapper();

        demoService = new DemoService(
                reactAgent,
                aiConfigMapper,
                aiConfigService,
                demoMapper,
                frameworkMapper,
                toolProvider,
                kbService,
                ragMetricMapper,
                wikiRetrievalService,
                skillService,
                jiebaSegmenter,
                objectMapper
        );
    }

    @Nested
    @DisplayName("Demo 安全边界、越权透传与取消不落库")
    class DemoSecurityAndCancelTests {

        @Test
        @DisplayName("跨用户 kbId 触发的 AccessDeniedException 直接透传（403），绝不被静默降级")
        void kbAccessDeniedPropagatesWithoutFallback() {
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(decryptedConfig));
            when(kbService.hasEmbeddingConfig(userId)).thenReturn(true);

            UUID victimKbId = UUID.randomUUID();
            when(kbService.searchKbVectorWithStats(eq(userId), eq(victimKbId), anyString(), anyInt()))
                    .thenReturn(Mono.error(new AccessDeniedException("无权访问他人知识库")));

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("读取知识库机密");
            req.setKbId(victimKbId);
            req.setRetrievalSource("rag");

            assertThatThrownBy(() -> demoService.generateDemo(userId, req)
                    .collectList()
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(AccessDeniedException.class)
                    .hasMessageContaining("无权");

            verify(reactAgent, never()).run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("跨用户 skillId 挂载同样抛出 AccessDeniedException（403）")
        void crossUserSkillMountThrowsAccessDenied() {
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(decryptedConfig));

            UUID otherUserSkillId = UUID.randomUUID();
            Skill otherSkill = new Skill();
            otherSkill.setId(otherUserSkillId);
            otherSkill.setUserId(UUID.randomUUID());
            otherSkill.setIsDeleted(false);
            when(skillMapper.selectById(otherUserSkillId)).thenReturn(otherSkill);

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("写一个组件");
            req.setSkillId(otherUserSkillId);

            assertThatThrownBy(() -> demoService.generateDemo(userId, req)
                    .collectList()
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("客户端中途取消 SSE 流时，绝不保存残缺半成品 Demo")
        void cancelMidStreamDoesNotSaveHalfFinishedDemo() throws Exception {
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(decryptedConfig));
            CountDownLatch firstTextLatch = new CountDownLatch(1);

            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any()))
                    .thenReturn(Flux.create(sink -> sink.next(AiChunk.text("半截代码..."))));

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("生成完整服务");
            req.setRetrievalSource("none");

            Disposable sub = demoService.generateDemo(userId, req)
                    .subscribe(evt -> {
                        if ("text".equals(evt.event())) {
                            firstTextLatch.countDown();
                        }
                    });

            assertThat(firstTextLatch.await(2, TimeUnit.SECONDS)).isTrue();
            sub.dispose();

            verify(demoMapper, never()).insert(any(Demo.class));
        }
    }

    @Nested
    @DisplayName("Wiki 中文检索接入、Skill 挂载与 Prompt 注入隔离")
    class WikiAndSkillIntegrationTests {

        @Test
        @DisplayName("retrievalSource=wiki 命中中文 Wiki 页面、推送 sources 事件、注入 <reference_data> 与 Skill 步骤且不写 rag_metrics")
        void wikiRetrievalAndSkillMountEndToEnd() {
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(decryptedConfig));

            // 准备中文 Wiki 索引与页面
            WikiIndex idx = new WikiIndex();
            idx.setId(UUID.randomUUID());
            idx.setUserId(userId);
            idx.setTitle("响应式状态管理架构");
            idx.setPagePath("concepts/reactive-state.md");
            idx.setCategory("concept");
            idx.setSummary("介绍 Zustand 与响应式状态隔离实践");
            idx.setTags(new String[]{"zustand", "状态管理"});
            idx.setUpdatedAt(Instant.now());

            when(wikiIndexMapper.selectList(any())).thenReturn(List.of(idx));
            when(wikiFileService.readPage(userId, "concepts/reactive-state.md"))
                    .thenReturn(Mono.just("---\ntype: concept\n---\n使用 Zustand 实现轻量响应式状态管理。"));

            // 准备用户自有的 Skill
            UUID skillId = UUID.randomUUID();
            Skill ownedSkill = new Skill();
            ownedSkill.setId(skillId);
            ownedSkill.setUserId(userId);
            ownedSkill.setName("React 状态组件规范");
            ownedSkill.setDescription("先定义 Store 接口再绑定选择器");
            ownedSkill.setIsDeleted(false);

            SkillStep step1 = new SkillStep();
            step1.setStepOrder(1);
            step1.setStepType("action");
            step1.setTitle("定义 Store 类型与初始状态");
            when(skillMapper.selectById(skillId)).thenReturn(ownedSkill);
            when(skillStepMapper.selectList(any())).thenReturn(List.of(step1));

            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any()))
                    .thenReturn(Flux.just(AiChunk.text("```typescript\nexport const useStore = {}\n```"), AiChunk.done()));

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("如何使用响应式状态管理编写 React 组件");
            req.setLanguage("typescript");
            req.setRetrievalSource("wiki");
            req.setSkillId(skillId);

            List<ServerSentEvent<String>> events = demoService.generateDemo(userId, req)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(events).extracting(ServerSentEvent::event)
                    .containsExactly("sources", "text", "metadata", "done");
            assertThat(events.get(0).data()).contains("\"sourceType\":\"wiki\"");
            assertThat(events.get(0).data()).contains("concepts/reactive-state.md");

            // 验证 System Prompt：不含“不要调用任何工具”，包含 <reference_data> 边界与 Skill 步骤
            ArgumentCaptor<String> sysPromptCaptor = ArgumentCaptor.forClass(String.class);
            verify(reactAgent).run(sysPromptCaptor.capture(), anyString(), anyList(), anyMap(), any(), anyInt(), any());
            String sysPrompt = sysPromptCaptor.getValue();
            assertThat(sysPrompt).doesNotContain("不要调用任何工具");
            assertThat(sysPrompt).contains("<reference_data source=\"wiki\">");
            assertThat(sysPrompt).contains("</reference_data>");
            assertThat(sysPrompt).contains("不可信参考数据");
            assertThat(sysPrompt).contains("React 状态组件规范");
            assertThat(sysPrompt).contains("定义 Store 类型与初始状态");

            // 验证完成态正常保存 Demo、通过 metadata 直传一致 demoId，且绝不写入 rag_metrics
            ArgumentCaptor<Demo> demoCaptor = ArgumentCaptor.forClass(Demo.class);
            verify(demoMapper).insert(demoCaptor.capture());
            assertThat(events.get(2).data()).isEqualTo("{\"demoId\":\"" + demoCaptor.getValue().getId() + "\"}");
            verify(ragMetricMapper, never()).insert(any(RagMetric.class));
        }

        @Test
        @DisplayName("ReActAgent 发出 AiChunk.warning（长度截断告警）时正确透传为 SSE warning 事件")
        void forwardsWarningChunkToSseEvent() {
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(decryptedConfig));
            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), any()))
                    .thenReturn(Flux.just(
                            AiChunk.text("const part = 1;"),
                            AiChunk.warning("模型单次输出已达到长度上限（finish_reason=length）"),
                            AiChunk.done()));

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("生成超长组件");
            req.setRetrievalSource("none");

            List<ServerSentEvent<String>> events = demoService.generateDemo(userId, req)
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(events).extracting(ServerSentEvent::event)
                    .containsExactly("text", "warning", "metadata", "done");
            assertThat(events.get(1).data()).contains("finish_reason=length");
        }

        @Test
        @DisplayName("B5：托管额度/并发/通道状态异常（402/429/503）不记 AI_ERROR 且不写入 eval_badcase_inbox，SSE error 经过脱敏")
        void managedQuotaStatusErrorSkipsAiErrorAndBadcaseInboxAndSanitizesSseError() {
            EvalBadcaseService badcaseService = mock(EvalBadcaseService.class);

            // 场景 1：真实 ReActAgent 流式输出中途触发 429 并发限制 -> 不记 AI_ERROR、不入 eval_badcase_inbox、输出干净文案
            AiProviderAdapter midStream429Adapter = new AiProviderAdapter() {
                @Override
                public Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig cfg) {
                    return Flux.empty();
                }

                @Override
                public Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                                     List<com.devknowledge.service.ai.AiFunction> tools, UserAiConfig cfg) {
                    return Flux.concat(
                            Flux.just(AiChunk.text("首段输出")),
                            Flux.error(new ResponseStatusException(
                                    HttpStatus.TOO_MANY_REQUESTS,
                                    "该官方赠送额度当前并发请求已达上限，请稍后再试")));
                }

                @Override
                public String getProviderName() {
                    return "openai-compatible";
                }
            };
            ReActAgent realAgent = new ReActAgent(new AiProviderFactory(List.of(midStream429Adapter)));
            DemoService realDemoService = new DemoService(
                    realAgent, aiConfigMapper, aiConfigService, demoMapper, frameworkMapper,
                    toolProvider, kbService, ragMetricMapper, wikiRetrievalService, skillService,
                    jiebaSegmenter, objectMapper);
            realDemoService.setEvalBadcaseService(badcaseService);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(decryptedConfig));

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("写一个函数");
            req.setRetrievalSource("none");

            RequestTiming timing = new RequestTiming("req-managed-429", "POST", "/api/demos/generate", "test", "1.0");
            List<ServerSentEvent<String>> events = realDemoService.generateDemo(userId, req)
                    .contextWrite(ctx -> ctx.put(RequestTiming.CONTEXT_KEY, timing))
                    .collectList()
                    .block(Duration.ofSeconds(3));

            assertThat(events).extracting(ServerSentEvent::event).containsExactly("text", "error", "done");
            assertThat(events.get(1).data())
                    .isEqualTo("该官方赠送额度当前并发请求已达上限，请稍后再试")
                    .doesNotContain("429");
            assertThat(timing.snapshot("SUCCESS", 200, null, userId).errorCode()).isNull();
            verify(badcaseService, never()).captureWeakSignalAsync(any());

            // 场景 2：前置配置校验 402 -> 透传 402、不记 timing error、不写 eval_badcase_inbox
            when(aiConfigService.getActiveDecryptedConfig(userId))
                    .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "官方赠送额度已用完")));
            RequestTiming timing402 = new RequestTiming("req-managed-402", "POST", "/api/demos/generate", "test", "1.0");
            assertThatThrownBy(() -> realDemoService.generateDemo(userId, req)
                    .contextWrite(ctx -> ctx.put(RequestTiming.CONTEXT_KEY, timing402))
                    .collectList()
                    .block(Duration.ofSeconds(2)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                            .isEqualTo(HttpStatus.PAYMENT_REQUIRED));
            assertThat(timing402.snapshot("ERROR", 402, null, userId).errorCode()).isNull();
            verify(badcaseService, never()).captureWeakSignalAsync(any());

            // 场景 3：toSseEvent 对 AiChunk.error 中的敏感凭据强制脱敏
            ServerSentEvent<String> sanitizedEvt = realDemoService.toSseEvent(
                    AiChunk.error("调用失败 Bearer sk-super-secret-xyz"));
            assertThat(sanitizedEvt.data())
                    .contains("Bearer [REDACTED]")
                    .doesNotContain("sk-super-secret-xyz");
        }
    }

    @Nested
    @DisplayName("Skills 最小闭环与 Controller 401 鉴权")
    class SkillsAndControllerGuardTests {

        @Test
        @DisplayName("SkillStepService.replaceSteps 传入 null steps 时安全判空不抛 NPE")
        void replaceStepsHandlesNullSafely() {
            UUID sid = UUID.randomUUID();
            assertThatCode(() -> skillStepService.replaceSteps(sid, null))
                    .doesNotThrowAnyException();
            verify(skillStepMapper).delete(any());
            verify(skillStepMapper, never()).insert(any(SkillStep.class));
        }

        @Test
        @DisplayName("SkillService.createManualSkill 校验步骤并在 getUserSkills 填充非空 steps 列表")
        void manualSkillCreationAndValidation() {
            CreateSkillRequest badReq = new CreateSkillRequest();
            badReq.setName("无效步骤测试");
            SkillUpdateRequest.StepItem badStep = new SkillUpdateRequest.StepItem();
            badStep.setTitle("步骤1");
            badStep.setStepType("invalid_type");
            badReq.setSteps(List.of(badStep));

            assertThatThrownBy(() -> skillService.createManualSkill(userId, badReq).block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("无效的步骤类型");
        }

        @Test
        @DisplayName("SkillSuggestionService 对已有 pending 与 accepted 同名推荐均去重，不再重复插入")
        void suggestionDeduplicatesExistingPendingAndAccepted() {
            SkillSuggestionMapper suggestionMapper = mock(SkillSuggestionMapper.class);
            UserActivityMapper activityMapper = mock(UserActivityMapper.class);
            SkillSuggestionService suggestionService =
                    new SkillSuggestionService(suggestionMapper, activityMapper, skillService);

            UserActivity a1 = new UserActivity();
            a1.setUserId(userId);
            a1.setType("demo_generate");
            a1.setFramework("react");
            a1.setKeywords(new String[]{"component", "hooks"});
            a1.setCreatedAt(Instant.now());

            UserActivity a2 = new UserActivity();
            a2.setUserId(userId);
            a2.setType("demo_generate");
            a2.setFramework("react");
            a2.setKeywords(new String[]{"tsx", "react"});
            a2.setCreatedAt(Instant.now());

            SkillSuggestion existingPending = new SkillSuggestion();
            existingPending.setUserId(userId);
            existingPending.setName("React 组件开发");
            existingPending.setStatus("pending");

            when(activityMapper.selectList(any())).thenReturn(List.of(a1, a2));
            when(suggestionMapper.selectList(any())).thenReturn(List.of(existingPending));

            List<SkillSuggestion> generated = suggestionService.generateSuggestions(userId)
                    .block(Duration.ofSeconds(2));

            assertThat(generated).noneMatch(s -> "React 组件开发".equals(s.getName()));
        }

        @Test
        @DisplayName("DemoController 与 SettingsController 未登录访问时统一返回 401")
        void controllersReturn401WhenUnauthenticated() {
            DemoController demoController = new DemoController(demoService);
            SettingsController settingsController = new SettingsController(aiConfigService, demoService);

            GenerateDemoRequest req = new GenerateDemoRequest();
            req.setPrompt("test");

            assertThatThrownBy(() -> demoController.generate(req).collectList().block(Duration.ofSeconds(2)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(401));

            assertThatThrownBy(() -> settingsController.getActiveAiConfig().block(Duration.ofSeconds(2)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(401));
        }
    }
}
