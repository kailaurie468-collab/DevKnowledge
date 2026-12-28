package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.DemoMessageMapper;
import com.devknowledge.mapper.DemoSessionMapper;
import com.devknowledge.model.Demo;
import com.devknowledge.model.DemoMessage;
import com.devknowledge.model.DemoSession;
import com.devknowledge.service.ai.AiProviderAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 多轮对话消息持久化与历史转换服务
 * <p>
 * 核心职责：
 * 1. 按时间正序读取会话消息并剥离任何潜在的外部 {@code <reference_data>} 片段后组装为 {@link AiProviderAdapter.ChatMessage} 历史；
 * 2. 仅在流式生成正常完成时，在 {@code boundedElastic} 线程（及可选数据库事务内）原子持久化用户消息、助手消息、{@link Demo} 记录与会话统计；
 * 3. 在 {@code regenerate} 重新生成正常完成时，在事务内原子替换目标 {@code assistant} 消息并写入新关联 {@link Demo}，客户端中途取消绝不破坏旧回答。
 */
@Service
public class DemoMessageService {

    private static final Logger log = LoggerFactory.getLogger(DemoMessageService.class);
    private static final String DEFAULT_SESSION_TITLE = "新对话";

    /** 防御性剥离历史消息中可能混入的 <reference_data>...</reference_data> 块，防止多轮历史检索块重复膨胀 */
    private static final Pattern REFERENCE_DATA_BLOCK_PATTERN = Pattern.compile(
            "(?:\\n*以下是从用户(?:知识库|Wiki)[^<]*?)?<reference_data\\b[^>]*>[\\s\\S]*?</reference_data>\\s*",
            Pattern.CASE_INSENSITIVE);

    /** 防御性剥离可能混入的临时轮次调度提示 <turn_context>...</turn_context>，确保绝不落库或进入历史回放 */
    private static final Pattern TURN_CONTEXT_BLOCK_PATTERN = Pattern.compile(
            "\\s*<turn_context\\b[^>]*>[\\s\\S]*?</turn_context>\\s*",
            Pattern.CASE_INSENSITIVE);

    private final DemoMessageMapper demoMessageMapper;
    private final DemoSessionMapper demoSessionMapper;
    private final DemoMapper demoMapper;
    private final TransactionTemplate transactionTemplate;

    public DemoMessageService(DemoMessageMapper demoMessageMapper,
                              DemoSessionMapper demoSessionMapper,
                              DemoMapper demoMapper) {
        this(demoMessageMapper, demoSessionMapper, demoMapper, null);
    }

    @Autowired
    public DemoMessageService(DemoMessageMapper demoMessageMapper,
                              DemoSessionMapper demoSessionMapper,
                              DemoMapper demoMapper,
                              @Autowired(required = false) TransactionTemplate transactionTemplate) {
        this.demoMessageMapper = demoMessageMapper;
        this.demoSessionMapper = demoSessionMapper;
        this.demoMapper = demoMapper;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 响应式加载指定会话的全部历史消息（按 created_at ASC 排序）。
     */
    public Mono<List<DemoMessage>> listMessagesBySession(UUID sessionId) {
        if (sessionId == null) {
            return Mono.just(List.of());
        }
        return Mono.fromCallable(() -> listMessagesBySessionSync(sessionId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 同步加载指定会话的全部历史消息（仅限已在 boundedElastic 线程内调用）。
     */
    public List<DemoMessage> listMessagesBySessionSync(UUID sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        List<DemoMessage> list = demoMessageMapper.selectList(
                new LambdaQueryWrapper<DemoMessage>()
                        .eq(DemoMessage::getSessionId, sessionId)
                        .orderByAsc(DemoMessage::getCreatedAt));
        return list != null ? list : List.of();
    }

    /**
     * 定位重新生成（regenerate）所需的目标助手消息、其前序触发用户消息以及更早的上下文历史（同步，在 boundedElastic 内调用）。
     */
    public RegenerateContext resolveRegenerateContextSync(UUID sessionId, UUID assistantMessageId) {
        List<DemoMessage> allMessages = listMessagesBySessionSync(sessionId);
        int targetIndex = -1;
        for (int i = 0; i < allMessages.size(); i++) {
            DemoMessage m = allMessages.get(i);
            if (m != null && assistantMessageId.equals(m.getId())) {
                targetIndex = i;
                break;
            }
        }
        if (targetIndex < 0) {
            throw new NoSuchElementException("目标消息不存在");
        }

        DemoMessage targetAssistant = allMessages.get(targetIndex);
        if (!"assistant".equalsIgnoreCase(targetAssistant.getRole())) {
            throw new IllegalArgumentException("仅支持对助手回答消息执行重新生成");
        }

        int triggerUserIdx = -1;
        for (int i = targetIndex - 1; i >= 0; i--) {
            DemoMessage candidate = allMessages.get(i);
            if (candidate != null && "user".equalsIgnoreCase(candidate.getRole())) {
                triggerUserIdx = i;
                break;
            }
        }
        if (triggerUserIdx < 0) {
            throw new IllegalArgumentException("未找到该助手回答对应的前序用户提问，无法重新生成");
        }

        DemoMessage triggerUser = allMessages.get(triggerUserIdx);
        List<DemoMessage> historyBeforeTurn = triggerUserIdx > 0
                ? List.copyOf(allMessages.subList(0, triggerUserIdx))
                : List.of();

        return new RegenerateContext(triggerUser, targetAssistant, historyBeforeTurn);
    }

    /**
     * 将已持久化的历史消息转换为发送给 ReActAgent.runWithHistory 的纯净对话历史。
     * 严格剥离任何 <reference_data> 片段，避免多轮历史上下文膨胀与破坏缓存。
     */
    public List<AiProviderAdapter.ChatMessage> toChatHistory(List<DemoMessage> historyMessages) {
        if (historyMessages == null || historyMessages.isEmpty()) {
            return List.of();
        }
        List<AiProviderAdapter.ChatMessage> result = new ArrayList<>(historyMessages.size());
        for (DemoMessage msg : historyMessages) {
            if (msg == null || msg.getContent() == null) {
                continue;
            }
            String role = msg.getRole() != null ? msg.getRole().trim().toLowerCase() : "user";
            if (!"user".equals(role) && !"assistant".equals(role)) {
                continue;
            }
            String cleanContent = stripReferenceData(msg.getContent());
            if ("user".equals(role)) {
                result.add(AiProviderAdapter.ChatMessage.user(cleanContent));
            } else {
                result.add(AiProviderAdapter.ChatMessage.assistant(cleanContent));
            }
        }
        return result;
    }

    /**
     * 剥离文本中的 <reference_data> 外部参考块与临时 <turn_context> 轮次提示，确保落库与历史回放仅保留纯净原文。
     */
    public static String stripReferenceData(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cleaned = text;
        boolean modified = false;
        if (cleaned.contains("<reference_data") || cleaned.contains("<REFERENCE_DATA")) {
            cleaned = REFERENCE_DATA_BLOCK_PATTERN.matcher(cleaned).replaceAll("");
            modified = true;
        }
        if (cleaned.contains("<turn_context") || cleaned.contains("<TURN_CONTEXT")) {
            cleaned = TURN_CONTEXT_BLOCK_PATTERN.matcher(cleaned).replaceAll("");
            modified = true;
        }
        return modified ? cleaned.trim() : text;
    }

    /**
     * 新发送消息流式正常完成时，在事务内原子落库 user 消息、assistant 消息、可选 Demo 记录并更新会话统计。
     */
    public PersistedTurn persistCompletedTurnSync(TurnPersistCommand cmd) {
        return executeInTransaction(() -> {
            Instant userCreatedAt = cmd.turnStartedAt() != null ? cmd.turnStartedAt() : Instant.now();
            Instant assistantCreatedAt = Instant.now();
            if (!assistantCreatedAt.isAfter(userCreatedAt)) {
                assistantCreatedAt = userCreatedAt.plusMillis(1);
            }

            String cleanRawPrompt = stripReferenceData(cmd.rawUserPrompt());

            // 1. 落库纯净用户消息（严禁写入 <reference_data>）
            DemoMessage userMsg = new DemoMessage();
            userMsg.setId(cmd.userMessageId() != null ? cmd.userMessageId() : UUID.randomUUID());
            userMsg.setSessionId(cmd.session().getId());
            userMsg.setRole("user");
            userMsg.setContent(cleanRawPrompt);
            userMsg.setRewrittenQuery(cmd.rewrittenQuery());
            userMsg.setContentType("markdown");
            userMsg.setSources(List.of());
            userMsg.setToolTrajectory(List.of());
            userMsg.setRouteInfo(Map.of());
            userMsg.setMetadata(cmd.repairRound() != null && cmd.repairRound() > 0
                    ? Map.of("repairRound", cmd.repairRound())
                    : Map.of());
            userMsg.setCreatedAt(userCreatedAt);
            demoMessageMapper.insert(userMsg);

            // 2. 落库助手回答消息
            DemoMessage assistantMsg = new DemoMessage();
            assistantMsg.setId(cmd.assistantMessageId() != null ? cmd.assistantMessageId() : UUID.randomUUID());
            assistantMsg.setSessionId(cmd.session().getId());
            assistantMsg.setRole("assistant");
            assistantMsg.setContent(cmd.assistantAnswer());
            assistantMsg.setRewrittenQuery(cmd.rewrittenQuery());
            assistantMsg.setContentType("markdown");
            assistantMsg.setSources(cmd.sources() != null ? cmd.sources() : List.of());
            assistantMsg.setToolTrajectory(cmd.toolTrajectory() != null ? cmd.toolTrajectory() : List.of());
            assistantMsg.setRouteInfo(cmd.routeInfo() != null ? cmd.routeInfo() : Map.of());
            assistantMsg.setMetadata(buildAssistantMetadata(cmd));
            assistantMsg.setCreatedAt(assistantCreatedAt);
            demoMessageMapper.insert(assistantMsg);

            // 3. 落库关联 Demo 记录（澄清/拒答短路时不写 demos 表，保持与 DemoService 一致）
            if (cmd.persistDemoRecord() && cmd.demoId() != null) {
                Demo demo = buildDemoEntity(cmd, cleanRawPrompt, assistantMsg.getId(), assistantCreatedAt);
                demoMapper.insert(demo);
            }

            // 4. 更新会话消息计数、更新时间与首轮自动标题
            DemoSession session = cmd.session();
            int currentCount = session.getMessageCount() != null ? Math.max(0, session.getMessageCount()) : 0;
            int nextCount = currentCount + 2;
            String nextTitle = session.getTitle();
            if (currentCount == 0 && (nextTitle == null || nextTitle.isBlank() || DEFAULT_SESSION_TITLE.equals(nextTitle.trim()))) {
                nextTitle = buildAutoSessionTitle(cleanRawPrompt);
            }
            session.setMessageCount(nextCount);
            session.setTitle(nextTitle);
            session.setUpdatedAt(assistantCreatedAt);

            demoSessionMapper.update(null, new LambdaUpdateWrapper<DemoSession>()
                    .eq(DemoSession::getId, session.getId())
                    .set(DemoSession::getTitle, nextTitle)
                    .set(DemoSession::getMessageCount, nextCount)
                    .set(DemoSession::getUpdatedAt, assistantCreatedAt));

            log.info("多轮会话消息已落库: sessionId={}, userMsgId={}, assistantMsgId={}, demoId={}, tokens={}",
                    session.getId(), userMsg.getId(), assistantMsg.getId(), cmd.demoId(), cmd.tokensUsed());
            return new PersistedTurn(userMsg, assistantMsg);
        });
    }

    /**
     * 重新生成（regenerate）流式正常完成时，在事务内原子替换原助手消息并写入新关联 Demo。
     * 客户端中途取消时绝不调用本方法，确保原助手消息与旧 Demo 零丢失。
     */
    public DemoMessage replaceRegeneratedTurnSync(
            DemoMessage triggerUserMsg,
            DemoMessage existingAssistantMsg,
            TurnPersistCommand cmd) {
        return executeInTransaction(() -> {
            Instant now = Instant.now();

            // 1. 如本次指代消解产出更新后的 rewrittenQuery，同步回写前序用户消息
            if (triggerUserMsg != null && triggerUserMsg.getId() != null) {
                triggerUserMsg.setRewrittenQuery(cmd.rewrittenQuery());
                demoMessageMapper.update(null, new LambdaUpdateWrapper<DemoMessage>()
                        .eq(DemoMessage::getId, triggerUserMsg.getId())
                        .set(DemoMessage::getRewrittenQuery, cmd.rewrittenQuery()));
            }

            // 2. 原地更新目标助手消息（保持原 messageId 与 createdAt，绝不打乱会话消息时序）
            existingAssistantMsg.setContent(cmd.assistantAnswer());
            existingAssistantMsg.setRewrittenQuery(cmd.rewrittenQuery());
            existingAssistantMsg.setContentType("markdown");
            existingAssistantMsg.setSources(cmd.sources() != null ? cmd.sources() : List.of());
            existingAssistantMsg.setToolTrajectory(cmd.toolTrajectory() != null ? cmd.toolTrajectory() : List.of());
            existingAssistantMsg.setRouteInfo(cmd.routeInfo() != null ? cmd.routeInfo() : Map.of());
            existingAssistantMsg.setMetadata(buildAssistantMetadata(cmd));
            demoMessageMapper.updateById(existingAssistantMsg);

            // 3. 插入新的 Demo 快照记录并绑定 sessionId + messageId，供前端对新回答点赞/点踩反馈
            if (cmd.persistDemoRecord() && cmd.demoId() != null) {
                String cleanRawPrompt = stripReferenceData(cmd.rawUserPrompt());
                Demo demo = buildDemoEntity(cmd, cleanRawPrompt, existingAssistantMsg.getId(), now);
                demoMapper.insert(demo);
            }

            // 4. 刷新会话 updatedAt（messageCount 保持不变）
            cmd.session().setUpdatedAt(now);
            demoSessionMapper.update(null, new LambdaUpdateWrapper<DemoSession>()
                    .eq(DemoSession::getId, cmd.session().getId())
                    .set(DemoSession::getUpdatedAt, now));

            log.info("多轮会话回答已原子重生成替换: sessionId={}, assistantMsgId={}, newDemoId={}, tokens={}",
                    cmd.session().getId(), existingAssistantMsg.getId(), cmd.demoId(), cmd.tokensUsed());
            return existingAssistantMsg;
        });
    }

    private Map<String, Object> buildAssistantMetadata(TurnPersistCommand cmd) {
        Map<String, Object> meta = new LinkedHashMap<>();
        if (cmd.demoId() != null && cmd.persistDemoRecord()) {
            meta.put("demoId", cmd.demoId().toString());
        }
        meta.put("tokensUsed", Math.max(0, cmd.tokensUsed()));
        if (cmd.promptTokens() > 0 || cmd.completionTokens() > 0 || cmd.cachedTokens() > 0) {
            int prompt = Math.max(0, cmd.promptTokens());
            int completion = Math.max(0, cmd.completionTokens());
            int cached = Math.min(prompt, Math.max(0, cmd.cachedTokens()));
            meta.put("promptTokens", prompt);
            meta.put("completionTokens", completion);
            meta.put("cachedTokens", cached);
            meta.put("usageEstimated", cmd.usageEstimated());
            if (!cmd.usageEstimated() && prompt > 0) {
                double rate = Math.round(((double) cached / prompt) * 10000.0) / 10000.0;
                meta.put("kvCacheHitRate", rate);
            }
        }
        if (cmd.embeddingCacheHit() != null) {
            meta.put("embeddingCacheHit", cmd.embeddingCacheHit());
        }
        if (cmd.semanticCacheHit() != null) {
            meta.put("semanticCacheHit", cmd.semanticCacheHit());
        }
        if (cmd.modelName() != null && !cmd.modelName().isBlank()) {
            meta.put("model", cmd.modelName());
        }
        meta.put("reactRounds", Math.max(1, cmd.reactRounds()));
        meta.put("repairRound", cmd.repairRound() != null ? cmd.repairRound() : 0);
        if (cmd.durationMs() >= 0) {
            meta.put("durationMs", cmd.durationMs());
        }
        return meta;
    }

    private Demo buildDemoEntity(TurnPersistCommand cmd,
                                 String cleanPrompt,
                                 UUID assistantMessageId,
                                 Instant createdAt) {
        Demo demo = new Demo();
        demo.setId(cmd.demoId());
        demo.setUserId(cmd.userId());
        demo.setSessionId(cmd.session().getId());
        demo.setMessageId(assistantMessageId);
        demo.setTitle(buildAutoSessionTitle(cleanPrompt));
        demo.setPrompt(cleanPrompt);
        demo.setFrameworkId(cmd.frameworkId());
        demo.setCodeContent("");
        demo.setExplanation(cmd.assistantAnswer());
        demo.setLanguage(cmd.language() != null && !cmd.language().isBlank() ? cmd.language() : "auto");
        demo.setTags(cmd.tags() != null ? cmd.tags() : new String[0]);
        demo.setTokensUsed(Math.max(0, cmd.tokensUsed()));
        demo.setModelVersion(cmd.modelName());
        demo.setCreatedAt(createdAt);
        return demo;
    }

    static String buildAutoSessionTitle(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return DEFAULT_SESSION_TITLE;
        }
        String compact = prompt.replaceAll("\\s+", " ").trim();
        return compact.length() <= 30 ? compact : compact.substring(0, 30) + "...";
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate == null) {
            return action.get();
        }
        return transactionTemplate.execute(status -> action.get());
    }

    public record RegenerateContext(
            DemoMessage triggerUserMessage,
            DemoMessage targetAssistantMessage,
            List<DemoMessage> historyBeforeTurn) {
    }

    public record PersistedTurn(
            DemoMessage userMessage,
            DemoMessage assistantMessage) {
    }

    public record TurnPersistCommand(
            UUID userId,
            DemoSession session,
            UUID userMessageId,
            UUID assistantMessageId,
            UUID demoId,
            boolean persistDemoRecord,
            String rawUserPrompt,
            String rewrittenQuery,
            String assistantAnswer,
            String language,
            UUID frameworkId,
            String modelName,
            int tokensUsed,
            int reactRounds,
            Integer repairRound,
            long durationMs,
            String[] tags,
            List<Map<String, Object>> sources,
            List<Map<String, Object>> toolTrajectory,
            Map<String, Object> routeInfo,
            Instant turnStartedAt,
            int promptTokens,
            int completionTokens,
            int cachedTokens,
            boolean usageEstimated,
            Boolean embeddingCacheHit,
            Boolean semanticCacheHit) {

        public TurnPersistCommand(
                UUID userId,
                DemoSession session,
                UUID userMessageId,
                UUID assistantMessageId,
                UUID demoId,
                boolean persistDemoRecord,
                String rawUserPrompt,
                String rewrittenQuery,
                String assistantAnswer,
                String language,
                UUID frameworkId,
                String modelName,
                int tokensUsed,
                int reactRounds,
                Integer repairRound,
                long durationMs,
                String[] tags,
                List<Map<String, Object>> sources,
                List<Map<String, Object>> toolTrajectory,
                Map<String, Object> routeInfo,
                Instant turnStartedAt) {
            this(userId, session, userMessageId, assistantMessageId, demoId, persistDemoRecord,
                    rawUserPrompt, rewrittenQuery, assistantAnswer, language, frameworkId,
                    modelName, tokensUsed, reactRounds, repairRound, durationMs, tags,
                    sources, toolTrajectory, routeInfo, turnStartedAt,
                    0, 0, 0, true, null, null);
        }
    }
}
