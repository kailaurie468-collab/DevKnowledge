package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.EvalFeedbackRequest;
import com.devknowledge.dto.EvalInboxPageResponse;
import com.devknowledge.dto.EvalInboxTriageRequest;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.EvalBadcaseInboxMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.EvalBadcaseInbox;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("EvalBadcaseService - 反馈脱敏、隔离校验、弱信号采集与 JSONL 导出")
class EvalBadcaseServiceTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().findAndRegisterModules();

    private static final Set<String> ROOT_ALLOWED_KEYS = Set.of(
            "sample_id", "version", "category", "difficulty", "source",
            "kb_scope", "turns", "ground_truth", "tags", "notes", "created_by", "verified_by"
    );
    private static final Set<String> KB_SCOPE_ALLOWED_KEYS = Set.of("docs", "language", "framework");
    private static final Set<String> TURN_ALLOWED_KEYS = Set.of("turn_index", "user_query");
    private static final Set<String> GROUND_TRUTH_ALLOWED_KEYS = Set.of(
            "should_abstain", "expected_sources", "reference_answer",
            "required_facts", "forbidden_claims", "code_expectations", "agent_expectations"
    );
    private static final Set<String> EXPECTED_SOURCE_ALLOWED_KEYS = Set.of(
            "filename", "heading", "evidence_quote", "relevance_grade"
    );
    private static final Set<String> CODE_EXPECTATION_ALLOWED_KEYS = Set.of(
            "language", "must_compile_or_parse", "required_symbols", "forbidden_symbols"
    );
    private static final Set<String> VALID_CATEGORIES = Set.of(
            "single_hop_fact", "multi_hop_reasoning", "code_generation", "negative_abstention", "multi_turn_agentic"
    );
    private static final Set<String> VALID_DIFFICULTIES = Set.of("easy", "medium", "hard");
    private static final Set<String> VALID_SOURCES = Set.of("human_authored", "ragas_synthetic_verified", "prod_badcase");
    private static final Set<String> VALID_CODE_LANGUAGES = Set.of("java", "typescript", "tsx", "kotlin", "none");

    @Mock
    private EvalBadcaseInboxMapper inboxMapper;

    @Mock
    private DemoMapper demoMapper;

    private EvalBadcaseService service;

    @BeforeEach
    void setUp() {
        service = new EvalBadcaseService(inboxMapper, demoMapper, true);
    }

    @Nested
    @DisplayName("用户反馈提交与隐私隔离")
    class SubmitFeedbackTests {

        @Test
        @DisplayName("剥离 API Key、Bearer Token、邮箱、手机号与内网 IP，并按 thumbs_down 入箱")
        void sanitizesSensitiveDataAndInsertsThumbsDown() {
            UUID userId = UUID.randomUUID();
            UUID demoId = UUID.randomUUID();

            Demo demo = new Demo();
            demo.setId(demoId);
            demo.setUserId(userId);
            demo.setLanguage("java");
            demo.setTokensUsed(320);
            demo.setPrompt("请帮我排查 192.168.1.25:8080 报错，联系 alice@example.com 或 13812345678，key 是 sk-proj-abcd1234efgh5678ijkl");
            demo.setCodeContent("");
            demo.setExplanation("Authorization: Bearer eyJhbGciOi.abc.def\napi_key=top-secret-999\n内网节点 10.20.30.40 超时，备用 172.16.8.9");
            when(demoMapper.selectById(demoId)).thenReturn(demo);

            EvalFeedbackRequest req = new EvalFeedbackRequest();
            req.setDemoId(demoId);
            req.setRating("thumbs_down");
            req.setReasonTag("code_error");
            req.setConsentForEval(true);
            req.setComment("补充联系 +86 139-0000-1111，参考 @react-navigation/native");

            EvalBadcaseInbox saved = service.submitUserFeedback(userId, req).block();

            assertThat(saved).isNotNull();
            assertThat(saved.getSourceType()).isEqualTo("user_thumbs_down");
            assertThat(saved.getUserReason()).isEqualTo("code_error");
            assertThat(saved.getConsentForEval()).isTrue();
            assertThat(saved.getStatus()).isEqualTo("pending");
            assertThat(saved.getAnonymizedQuery())
                    .doesNotContain("192.168.1.25", "alice@example.com", "13812345678", "sk-proj-abcd1234efgh5678ijkl")
                    .contains("[REDACTED_IP]", "[REDACTED_EMAIL]", "[REDACTED_PHONE]", "[REDACTED_KEY]");
            assertThat(saved.getAnonymizedAnswer())
                    .doesNotContain("eyJhbGciOi.abc.def", "top-secret-999", "10.20.30.40", "172.16.8.9")
                    .contains("[REDACTED]", "[REDACTED_IP]");
            assertThat(saved.getMetricsJson().get("userComment").toString())
                    .doesNotContain("139-0000-1111")
                    .contains("[REDACTED_PHONE]")
                    .contains("@react-navigation/native");

            verify(inboxMapper).insert(saved);
        }

        @Test
        @DisplayName("跨用户提交反馈抛出 AccessDeniedException (403)，不写入收件箱")
        void crossUserFeedbackThrowsForbidden() {
            UUID ownerId = UUID.randomUUID();
            UUID attackerId = UUID.randomUUID();
            UUID demoId = UUID.randomUUID();

            Demo demo = new Demo();
            demo.setId(demoId);
            demo.setUserId(ownerId);
            demo.setPrompt("正常问题");
            when(demoMapper.selectById(demoId)).thenReturn(demo);

            EvalFeedbackRequest req = new EvalFeedbackRequest();
            req.setDemoId(demoId);
            req.setRating("thumbs_down");

            assertThatThrownBy(() -> service.submitUserFeedback(attackerId, req).block())
                    .isInstanceOf(AccessDeniedException.class);
            verify(inboxMapper, never()).insert(any(EvalBadcaseInbox.class));
        }

        @Test
        @DisplayName("Demo 不存在时抛出 NoSuchElementException (404)")
        void missingDemoThrowsNotFound() {
            UUID demoId = UUID.randomUUID();
            when(demoMapper.selectById(demoId)).thenReturn(null);

            EvalFeedbackRequest req = new EvalFeedbackRequest();
            req.setDemoId(demoId);
            req.setRating("thumbs_up");

            assertThatThrownBy(() -> service.submitUserFeedback(UUID.randomUUID(), req).block())
                    .isInstanceOf(NoSuchElementException.class);
        }

        @Test
        @DisplayName("无误伤：合法包名 @react-navigation/native、task-executor-rule 与公网版本串保留原样")
        void preservesNonSensitiveDeveloperStrings() {
            String raw = "使用 @react-navigation/native 和 task-executor-rule，公网 DNS 8.8.8.8，版本 172.32.0.1";
            String sanitized = EvalBadcaseService.sanitizeForEval(raw, 2000);

            assertThat(sanitized).isEqualTo(raw);
        }
    }

    @Nested
    @DisplayName("弱信号阈值、开关控制与异常静默兜底")
    class WeakSignalTests {

        @Test
        @DisplayName("准确识别全部 5 类弱信号及边界阈值")
        void detectsAllFiveWeakSignalsAtThresholds() {
            EvalBadcaseService.WeakSignalCommand allHit = EvalBadcaseService.WeakSignalCommand.builder()
                    .userId(UUID.randomUUID())
                    .rerankUsed(true)
                    .maxRerankScore(0.249)
                    .bm25Count(0)
                    .avgSimilarity(0.399)
                    .toolCallCount(3)
                    .routerGrayZone(true)
                    .errorTerminated(true)
                    .build();

            assertThat(service.detectWeakSignals(allHit))
                    .containsExactly("error_terminated", "low_rerank", "zero_bm25", "tool_loop", "route_fallback");

            EvalBadcaseService.WeakSignalCommand noneHit = EvalBadcaseService.WeakSignalCommand.builder()
                    .userId(UUID.randomUUID())
                    .rerankUsed(true)
                    .maxRerankScore(0.25)
                    .bm25Count(0)
                    .avgSimilarity(0.40)
                    .toolCallCount(2)
                    .routerGrayZone(false)
                    .errorTerminated(false)
                    .build();

            assertThat(service.detectWeakSignals(noneHit)).isEmpty();
        }

        @Test
        @DisplayName("开关关闭时完全跳过弱信号入箱")
        void respectsDisabledFlag() {
            EvalBadcaseService disabledService = new EvalBadcaseService(inboxMapper, demoMapper, false);

            disabledService.captureWeakSignalAsync(EvalBadcaseService.WeakSignalCommand.builder()
                    .userId(UUID.randomUUID())
                    .query("失败提问")
                    .errorTerminated(true)
                    .build());

            verify(inboxMapper, never()).insert(any(EvalBadcaseInbox.class));
        }

        @Test
        @DisplayName("异步弱信号入箱自动脱敏、默认 consentForEval=false，且 DB 异常静默不抛出")
        void asyncCaptureSanitizesAndSwallowsErrors() {
            UUID userId = UUID.randomUUID();
            EvalBadcaseService.WeakSignalCommand cmd = EvalBadcaseService.WeakSignalCommand.builder()
                    .userId(userId)
                    .query("查询 127.0.0.1:5432 失败，邮箱 dev@internal.io")
                    .answer("token=Bearer abcdef.ghijkl.mnop")
                    .rerankUsed(true)
                    .maxRerankScore(0.12)
                    .build();

            ArgumentCaptor<EvalBadcaseInbox> captor = ArgumentCaptor.forClass(EvalBadcaseInbox.class);
            service.captureWeakSignalAsync(cmd);

            verify(inboxMapper, timeout(2000)).insert(captor.capture());
            EvalBadcaseInbox captured = captor.getValue();
            assertThat(captured.getSourceType()).isEqualTo("low_rerank");
            assertThat(captured.getConsentForEval()).isFalse();
            assertThat(captured.getAnonymizedQuery())
                    .doesNotContain("127.0.0.1", "dev@internal.io")
                    .contains("[REDACTED_IP]", "[REDACTED_EMAIL]");

            // DB 抛出异常时不得向主线程抛出
            doThrow(new RuntimeException("DB down")).when(inboxMapper).insert(any(EvalBadcaseInbox.class));
            service.captureWeakSignalAsync(cmd);
            verify(inboxMapper, timeout(2000).times(2)).insert(any(EvalBadcaseInbox.class));
        }
    }

    @Nested
    @DisplayName("分页查询、归因流转与 Golden JSONL 导出")
    class TriageAndExportTests {

        @Test
        @DisplayName("分页查询返回规范化页码与总数元数据")
        void listInboxReturnsPageMetadata() {
            EvalBadcaseInbox row = new EvalBadcaseInbox();
            row.setId(UUID.randomUUID());
            row.setStatus("pending");
            when(inboxMapper.selectCount(any(LambdaQueryWrapper.class))).thenReturn(25L);
            when(inboxMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(row));

            EvalInboxPageResponse page = service.listInbox("pending", "low_rerank", 2, 10).block();

            assertThat(page).isNotNull();
            assertThat(page.getPage()).isEqualTo(2);
            assertThat(page.getSize()).isEqualTo(10);
            assertThat(page.getTotal()).isEqualTo(25L);
            assertThat(page.getTotalPages()).isEqualTo(3);
            assertThat(page.isHasPrevious()).isTrue();
            assertThat(page.isHasNext()).isTrue();
            assertThat(page.getItems()).hasSize(1);
        }

        @Test
        @DisplayName("归因打标同步脱敏 referenceAnswer 与 expectedSources 并更新状态")
        void triageUpdatesAndSanitizesItem() {
            UUID id = UUID.randomUUID();
            EvalBadcaseInbox existing = new EvalBadcaseInbox();
            existing.setId(id);
            existing.setStatus("pending");
            existing.setAnonymizedQuery("如何处理 SingleLiveEvent？");
            when(inboxMapper.selectById(id)).thenReturn(existing);

            EvalInboxTriageRequest req = new EvalInboxTriageRequest();
            req.setAttributionTag("rerank");
            req.setStatus("triaged");
            req.setReferenceAnswer("参考文档即可，禁止暴露 bob@corp.com");
            req.setExpectedSources(List.of(Map.of(
                    "filename", "android-jetpack-viewmodel.md",
                    "heading", "3.4 SingleLiveEvent",
                    "evidence_quote", "Bearer secret.jwt.token AtomicBoolean pending",
                    "relevance_grade", 5
            )));

            EvalBadcaseInbox updated = service.triageItem(id, req).block();

            assertThat(updated).isNotNull();
            assertThat(updated.getAttributionTag()).isEqualTo("rerank");
            assertThat(updated.getStatus()).isEqualTo("triaged");
            assertThat(updated.getReferenceAnswer()).doesNotContain("bob@corp.com").contains("[REDACTED_EMAIL]");
            @SuppressWarnings("unchecked")
            Map<String, Object> src = (Map<String, Object>) updated.getExpectedSourcesJson().get(0);
            assertThat(src.get("evidence_quote").toString()).doesNotContain("secret.jwt.token").contains("[REDACTED]");
            assertThat(src.get("relevance_grade")).isEqualTo(3);
            verify(inboxMapper).updateById(existing);
        }

        @Test
        @DisplayName("未授权且未经管理员归因的记录禁止显式导出")
        void exportRejectsUnconsentedUntriagedItem() {
            UUID id = UUID.randomUUID();
            EvalBadcaseInbox item = new EvalBadcaseInbox();
            item.setId(id);
            item.setStatus("pending");
            item.setConsentForEval(false);
            item.setAnonymizedQuery("敏感提问");
            item.setCreatedAt(Instant.now());
            when(inboxMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(item));

            Mono<String> mono = service.exportAsGoldenJsonl(List.of(id));
            assertThatThrownBy(mono::block)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("禁止导出");
            verify(inboxMapper, never()).updateById(any(EvalBadcaseInbox.class));
        }

        @Test
        @DisplayName("导出 JSONL 100% 符合 eval-sample.schema.json 必填字段、枚举与条件约束并置为 exported")
        void exportProducesSchemaCompliantJsonlAndMarksExported() throws Exception {
            UUID id1 = UUID.randomUUID();
            EvalBadcaseInbox codeItem = new EvalBadcaseInbox();
            codeItem.setId(id1);
            codeItem.setSourceType("user_thumbs_down");
            codeItem.setUserReason("code_error");
            codeItem.setAttributionTag("rerank");
            codeItem.setStatus("triaged");
            codeItem.setConsentForEval(false);
            codeItem.setAnonymizedQuery("如何用 SingleLiveEvent 发送一次性 Toast？联系 ops@demo.cn");
            codeItem.setKbScopeJson(Map.of("docs", List.of("android-jetpack-viewmodel.md"), "language", "java", "framework", "android-jetpack"));
            codeItem.setExpectedSourcesJson(List.of(Map.of(
                    "filename", "android-jetpack-viewmodel.md",
                    "heading", "3.4 SingleLiveEvent",
                    "evidence_quote", "private final AtomicBoolean pending = new AtomicBoolean(false);",
                    "relevance_grade", 3
            )));
            codeItem.setReferenceAnswer("使用继承 MutableLiveData 的 SingleLiveEvent 与 AtomicBoolean。");
            codeItem.setCreatedAt(Instant.now());

            UUID id2 = UUID.randomUUID();
            EvalBadcaseInbox missingDocItem = new EvalBadcaseInbox();
            missingDocItem.setId(id2);
            missingDocItem.setSourceType("zero_bm25");
            missingDocItem.setAttributionTag("missing_doc");
            missingDocItem.setStatus("triaged");
            missingDocItem.setConsentForEval(true);
            missingDocItem.setAnonymizedQuery("知识库里有没有 Flutter 3.24 Impeller 源码？");
            missingDocItem.setKbScopeJson(Map.of("docs", List.of(), "language", "zh-cn"));
            missingDocItem.setExpectedSourcesJson(List.of());
            missingDocItem.setCreatedAt(Instant.now());

            when(inboxMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(codeItem, missingDocItem));

            String jsonl = service.exportAsGoldenJsonl(null).block();
            assertThat(jsonl).isNotBlank();
            String[] lines = jsonl.split("\n");
            assertThat(lines).hasSize(2);

            for (String line : lines) {
                assertValidEvalSampleSchema(OBJECT_MAPPER.readTree(line));
            }
            assertThat(jsonl).doesNotContain("ops@demo.cn").contains("[REDACTED_EMAIL]");

            JsonNode first = OBJECT_MAPPER.readTree(lines[0]);
            assertThat(first.get("source").asText()).isEqualTo("prod_badcase");
            assertThat(first.get("category").asText()).isEqualTo("code_generation");
            assertThat(first.get("ground_truth").get("should_abstain").asBoolean()).isFalse();
            assertThat(first.get("ground_truth").get("code_expectations").get("language").asText()).isEqualTo("java");

            JsonNode second = OBJECT_MAPPER.readTree(lines[1]);
            assertThat(second.get("category").asText()).isEqualTo("negative_abstention");
            assertThat(second.get("ground_truth").get("should_abstain").asBoolean()).isTrue();
            assertThat(second.get("ground_truth").get("expected_sources")).isEmpty();

            assertThat(codeItem.getStatus()).isEqualTo("exported");
            assertThat(missingDocItem.getStatus()).isEqualTo("exported");
            verify(inboxMapper).updateById(codeItem);
            verify(inboxMapper).updateById(missingDocItem);
        }

        @Test
        @DisplayName("已归因（非空 attributionTag）或已授权的 exported 记录允许按 ids 二次导出")
        void exportAllowsReExportOfAttributedOrConsentedExportedItems() throws Exception {
            UUID id1 = UUID.randomUUID();
            EvalBadcaseInbox attributedExported = new EvalBadcaseInbox();
            attributedExported.setId(id1);
            attributedExported.setSourceType("low_rerank");
            attributedExported.setAttributionTag("rerank");
            attributedExported.setStatus("exported");
            attributedExported.setConsentForEval(false);
            attributedExported.setAnonymizedQuery("如何排查 Reranker 低分？");
            attributedExported.setKbScopeJson(Map.of("docs", List.of(), "language", "java"));
            attributedExported.setExpectedSourcesJson(List.of());
            attributedExported.setCreatedAt(Instant.now());

            UUID id2 = UUID.randomUUID();
            EvalBadcaseInbox consentedExported = new EvalBadcaseInbox();
            consentedExported.setId(id2);
            consentedExported.setSourceType("user_thumbs_down");
            consentedExported.setStatus("exported");
            consentedExported.setConsentForEval(true);
            consentedExported.setAnonymizedQuery("React Navigation 怎么传参？");
            consentedExported.setKbScopeJson(Map.of("docs", List.of(), "language", "tsx"));
            consentedExported.setExpectedSourcesJson(List.of());
            consentedExported.setCreatedAt(Instant.now());

            when(inboxMapper.selectList(any(LambdaQueryWrapper.class)))
                    .thenReturn(List.of(attributedExported, consentedExported));

            String jsonl = service.exportAsGoldenJsonl(List.of(id1, id2)).block();
            assertThat(jsonl).isNotBlank();
            String[] lines = jsonl.split("\n");
            assertThat(lines).hasSize(2);
            assertThat(OBJECT_MAPPER.readTree(lines[0]).get("verified_by").asText()).isEqualTo("admin-triaged");
            assertThat(OBJECT_MAPPER.readTree(lines[1]).get("verified_by").asText()).isEqualTo("user-consented");
        }

        @Test
        @DisplayName("用户点赞正样本无需故障归因标签，收编为 triaged 即可导出为合法正样本 JSONL")
        void positiveThumbsUpCuratesAndExportsWithoutFaultAttribution() throws Exception {
            UUID id = UUID.randomUUID();
            EvalBadcaseInbox positive = new EvalBadcaseInbox();
            positive.setId(id);
            positive.setSourceType("user_thumbs_up");
            positive.setStatus("pending");
            positive.setConsentForEval(false);
            positive.setAnonymizedQuery("Spring WebFlux 如何避免在 EventLoop 上阻塞？");
            positive.setAnonymizedAnswer("使用 Schedulers.boundedElastic() 包装阻塞 IO 调用。");
            positive.setKbScopeJson(Map.of("docs", List.of("webflux-guide.md"), "language", "java"));
            positive.setExpectedSourcesJson(List.of(Map.of(
                    "filename", "webflux-guide.md",
                    "heading", "线程模型",
                    "evidence_quote", "阻塞调用必须切到 Schedulers.boundedElastic()",
                    "relevance_grade", 3)));
            positive.setCreatedAt(Instant.now());

            when(inboxMapper.selectById(id)).thenReturn(positive);
            when(inboxMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(positive));

            // 1. 收编正样本时即使传入其他字段，也不强制故障归因标签并清空可能误传的归因
            EvalInboxTriageRequest curateReq = new EvalInboxTriageRequest();
            curateReq.setStatus("triaged");
            curateReq.setAttributionTag("chunking");
            curateReq.setReferenceAnswer("使用 Schedulers.boundedElastic() 包装阻塞操作，避免占用 Netty EventLoop。");

            EvalBadcaseInbox curated = service.triageItem(id, curateReq).block();
            assertThat(curated).isNotNull();
            assertThat(curated.getStatus()).isEqualTo("triaged");
            assertThat(curated.getAttributionTag()).isNull();

            // 2. 无故障归因标签且未勾选 user consent，仍允许管理员导出已收编的正样本
            String jsonl = service.exportAsGoldenJsonl(List.of(id)).block();
            assertThat(jsonl).isNotBlank();
            JsonNode root = OBJECT_MAPPER.readTree(jsonl);
            assertValidEvalSampleSchema(root);
            assertThat(root.get("verified_by").asText()).isEqualTo("admin-curated-positive");
            assertThat(root.get("ground_truth").get("should_abstain").asBoolean()).isFalse();
            List<String> tags = new java.util.ArrayList<>();
            root.get("tags").forEach(n -> tags.add(n.asText()));
            assertThat(tags).contains("positive-sample", "user-thumbs-up").doesNotContain("prod-badcase");
        }
    }

    private void assertValidEvalSampleSchema(JsonNode root) {
        assertThat(root.isObject()).isTrue();
        root.fieldNames().forEachRemaining(k -> assertThat(ROOT_ALLOWED_KEYS).contains(k));
        assertThat(root.get("sample_id").asText()).matches("^dk-prod-[a-z0-9]+$");
        assertThat(root.get("version").asText()).isNotBlank();
        assertThat(VALID_CATEGORIES).contains(root.get("category").asText());
        assertThat(VALID_DIFFICULTIES).contains(root.get("difficulty").asText());
        assertThat(VALID_SOURCES).contains(root.get("source").asText());

        JsonNode kbScope = root.get("kb_scope");
        assertThat(kbScope).isNotNull();
        kbScope.fieldNames().forEachRemaining(k -> assertThat(KB_SCOPE_ALLOWED_KEYS).contains(k));
        assertThat(kbScope.get("docs").isArray()).isTrue();
        assertThat(kbScope.get("language").asText()).isNotBlank();
        if (kbScope.has("framework")) {
            assertThat(kbScope.get("framework").isTextual()).isTrue();
        }

        JsonNode turns = root.get("turns");
        assertThat(turns.isArray()).isTrue();
        assertThat(turns.size()).isGreaterThanOrEqualTo(1);
        for (JsonNode turn : turns) {
            turn.fieldNames().forEachRemaining(k -> assertThat(TURN_ALLOWED_KEYS).contains(k));
            assertThat(turn.get("turn_index").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(turn.get("user_query").asText()).isNotBlank();
        }

        JsonNode gt = root.get("ground_truth");
        assertThat(gt).isNotNull();
        gt.fieldNames().forEachRemaining(k -> assertThat(GROUND_TRUTH_ALLOWED_KEYS).contains(k));
        boolean shouldAbstain = gt.get("should_abstain").asBoolean();
        JsonNode expectedSources = gt.get("expected_sources");
        assertThat(expectedSources.isArray()).isTrue();
        assertThat(gt.get("reference_answer").asText()).isNotBlank();

        if (shouldAbstain) {
            assertThat(expectedSources.size()).isEqualTo(0);
        } else {
            assertThat(expectedSources.size()).isGreaterThanOrEqualTo(1);
            for (JsonNode src : expectedSources) {
                src.fieldNames().forEachRemaining(k -> assertThat(EXPECTED_SOURCE_ALLOWED_KEYS).contains(k));
                assertThat(src.get("filename").asText()).isNotBlank();
                assertThat(src.get("heading").asText()).isNotBlank();
                assertThat(src.get("evidence_quote").asText()).isNotBlank();
                assertThat(src.get("relevance_grade").asInt()).isBetween(1, 3);
            }
        }

        if ("code_generation".equals(root.get("category").asText())) {
            JsonNode codeExp = gt.get("code_expectations");
            assertThat(codeExp).isNotNull();
            codeExp.fieldNames().forEachRemaining(k -> assertThat(CODE_EXPECTATION_ALLOWED_KEYS).contains(k));
            assertThat(VALID_CODE_LANGUAGES).contains(codeExp.get("language").asText());
            assertThat(codeExp.get("must_compile_or_parse").isBoolean()).isTrue();
        }
    }
}
