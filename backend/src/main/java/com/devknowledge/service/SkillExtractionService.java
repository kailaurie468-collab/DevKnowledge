package com.devknowledge.service;

import com.devknowledge.dto.ExtractSkillRequest;
import com.devknowledge.model.Skill;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.AiChunkType;
import com.devknowledge.service.ai.LlmUsageCapture;
import com.devknowledge.service.ai.ReActAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Skill 提取服务
 * 通过 AiConfigService.getActiveDecryptedConfig 响应式读取并解密配置（不阻塞 Netty 线程），
 * 调用 ReActAgent 从用户描述中提取结构化 Skill，并采集真实 Token 用量落库。
 */
@Service
public class SkillExtractionService {

    private static final Logger log = LoggerFactory.getLogger(SkillExtractionService.class);

    private final ReActAgent reactAgent;
    private final AiConfigService aiConfigService;
    private final SkillService skillService;
    private final ObjectMapper objectMapper;
    private final LlmUsageService llmUsageService;
    private final TokenCounterService tokenCounterService;

    public SkillExtractionService(ReActAgent reactAgent,
                                  AiConfigService aiConfigService,
                                  SkillService skillService,
                                  ObjectMapper objectMapper) {
        this(reactAgent, aiConfigService, skillService, objectMapper, null, new TokenCounterService());
    }

    @Autowired
    public SkillExtractionService(ReActAgent reactAgent,
                                  AiConfigService aiConfigService,
                                  SkillService skillService,
                                  ObjectMapper objectMapper,
                                  LlmUsageService llmUsageService,
                                  TokenCounterService tokenCounterService) {
        this.reactAgent = reactAgent;
        this.aiConfigService = aiConfigService;
        this.skillService = skillService;
        this.objectMapper = objectMapper;
        this.llmUsageService = llmUsageService;
        this.tokenCounterService = tokenCounterService != null ? tokenCounterService : new TokenCounterService();
    }

    /**
     * 响应式流式提取 Skill（maxIterations=1，全程非阻塞）
     */
    public Flux<AiChunk> extractSkill(UUID userId, ExtractSkillRequest req) {
        if (userId == null) {
            return Flux.just(AiChunk.error("请先登录并配置 AI 服务商"), AiChunk.done());
        }

        if (req == null || req.getDescription() == null || req.getDescription().isBlank()) {
            return Flux.just(AiChunk.error("请输入 Skill 描述"), AiChunk.done());
        }

        String systemPrompt = buildExtractionPrompt(req);
        String userMessage = req.getDescription();

        return Flux.deferContextual(ctx -> {
            String requestId = LlmUsageService.extractRequestId(ctx);
            return aiConfigService.getActiveDecryptedConfig(userId)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .flatMapMany(optConfig -> {
                        if (optConfig.isEmpty()) {
                            return Flux.just(AiChunk.error("请先在设置页配置 AI 服务商"), AiChunk.done());
                        }
                        UserAiConfig config = optConfig.get();
                        LlmUsageCapture usageCapture = new LlmUsageCapture();
                        StringBuilder outputCollector = new StringBuilder();
                        AtomicBoolean usageRecorded = new AtomicBoolean(false);

                        return reactAgent.run(systemPrompt, userMessage, List.of(), Map.of(), config, 1)
                                .contextWrite(LlmUsageCapture.attach(usageCapture))
                                .concatMap(chunk -> {
                                    if (chunk == null) {
                                        return Mono.empty();
                                    }
                                    if (chunk.getType() == AiChunkType.TEXT && chunk.getContent() != null) {
                                        outputCollector.append(chunk.getContent());
                                    }
                                    if (chunk.getType() == AiChunkType.DONE
                                            && llmUsageService != null
                                            && usageRecorded.compareAndSet(false, true)) {
                                        String fullOutput = outputCollector.toString();
                                        if (usageCapture.hasActualUsage()
                                                || usageCapture.hasUnreportedRounds()
                                                || !fullOutput.isEmpty()) {
                                            LlmUsageCapture.UsageSnapshot resolved = usageCapture.resolve(
                                                    tokenCounterService,
                                                    config.getModel(),
                                                    systemPrompt,
                                                    userMessage,
                                                    fullOutput);
                                            return llmUsageService.recordUsage(
                                                            userId,
                                                            LlmUsageService.MODULE_SKILLS,
                                                            config.getProvider(),
                                                            config.getModel(),
                                                            resolved,
                                                            requestId)
                                                    .thenReturn(chunk);
                                        }
                                    }
                                    return Mono.just(chunk);
                                });
                    })
                    .onErrorResume(e -> {
                        if (e instanceof ResponseStatusException || e instanceof AccessDeniedException) {
                            log.warn("Skill 提取状态或权限异常直接透传: type={}, msg={}",
                                    e.getClass().getSimpleName(), SensitiveDataSanitizer.sanitize(e.getMessage()));
                            return Flux.error(e);
                        }
                        String sanitized = SensitiveDataSanitizer.sanitize(e.getMessage());
                        log.error("Skill 提取配置或执行异常: {}", sanitized);
                        String msg = (e.getMessage() != null && !e.getMessage().isBlank())
                                ? sanitized
                                : "Skill 提取失败";
                        return Flux.just(AiChunk.error(msg), AiChunk.done());
                    });
        });
    }

    /**
     * 提取完成后在 boundedElastic 解析 JSON 并持久化保存
     */
    public Mono<Skill> parseAndSave(UUID userId, String rawOutput, ExtractSkillRequest req) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return Mono.empty();
        }
        return Mono.fromCallable(() -> parseAndEnrich(rawOutput, req))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(parsed -> {
                    if (parsed == null) {
                        return Mono.empty();
                    }
                    return skillService.createSkill(userId, parsed, parsed.getSteps());
                });
    }

    /**
     * 解析 AI 输出并补充请求中的额外字段（同步方法，在 boundedElastic 执行）
     */
    private Skill parseAndEnrich(String rawOutput, ExtractSkillRequest req) {
        Skill parsed = parseSkillJson(rawOutput);
        if (parsed == null || parsed.getName() == null || parsed.getName().isBlank()) {
            log.warn("Skill JSON 解析失败或缺少 name，原始输出长度: {}", rawOutput != null ? rawOutput.length() : 0);
            return null;
        }
        if (req != null) {
            if (req.getCategory() != null && !req.getCategory().isBlank()) {
                parsed.setCategory(req.getCategory());
            }
            if (req.getFrameworkId() != null && !req.getFrameworkId().isBlank()) {
                try {
                    parsed.setFrameworkId(UUID.fromString(req.getFrameworkId().trim()));
                } catch (IllegalArgumentException e) {
                    log.warn("忽略无效的 frameworkId: {}", req.getFrameworkId());
                }
            }
        }
        return parsed;
    }

    /**
     * 构建 Skill 提取 System Prompt
     */
    private String buildExtractionPrompt(ExtractSkillRequest req) {
        return "你是一个 Skill 提取助手。用户会描述一段工作流程，你需要从中提取结构化的 Skill。\n\n" +
            "请严格输出以下 JSON 格式（不要包含 markdown 代码围栏）：\n" +
            "{\n" +
            "  \"name\": \"Skill 名称\",\n" +
            "  \"description\": \"Skill 描述\",\n" +
            "  \"triggerDescription\": \"触发条件描述\",\n" +
            "  \"steps\": [\n" +
            "    {\n" +
            "      \"title\": \"步骤标题\",\n" +
            "      \"description\": \"步骤详细描述\",\n" +
            "      \"stepType\": \"action|decision|validation|reference\",\n" +
            "      \"codeTemplate\": \"代码模板（如适用）\",\n" +
            "      \"expectedOutput\": \"预期输出（如适用）\",\n" +
            "      \"notes\": \"补充说明（可选）\"\n" +
            "    }\n" +
            "  ]\n" +
            "}\n\n" +
            "要求：\n" +
            "1. steps 至少包含 1 个步骤\n" +
            "2. stepType 必须是 action/decision/validation/reference 之一\n" +
            "3. 为每个步骤生成合理的 codeTemplate 和 expectedOutput\n" +
            "4. 输出纯 JSON，不要包含任何其他文本";
    }

    /**
     * 从 AI 输出中容错解析 Skill JSON
     */
    private Skill parseSkillJson(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return null;
        }
        // 1. 尝试直接解析
        try {
            return objectMapper.readValue(rawOutput, Skill.class);
        } catch (Exception ignored) {
            log.debug("直接 JSON 解析失败，尝试提取 JSON 块");
        }

        // 2. 用正则提取包含 steps 的 JSON 块
        Pattern jsonPattern = Pattern.compile("\\{[\\s\\S]*\"steps\"[\\s\\S]*\\}");
        Matcher matcher = jsonPattern.matcher(rawOutput);
        if (matcher.find()) {
            try {
                return objectMapper.readValue(matcher.group(), Skill.class);
            } catch (Exception e) {
                log.warn("提取的 JSON 块解析失败: {}", e.getMessage());
            }
        }

        // 3. 尝试提取包含 name 的更宽松 JSON 块（AI 省略 steps 时也能提取并在 replaceSteps 安全判空）
        Pattern loosePattern = Pattern.compile("\\{[\\s\\S]*\"name\"[\\s\\S]*\\}");
        Matcher looseMatcher = loosePattern.matcher(rawOutput);
        if (looseMatcher.find()) {
            try {
                return objectMapper.readValue(looseMatcher.group(), Skill.class);
            } catch (Exception e) {
                log.warn("宽松 JSON 块解析失败: {}", e.getMessage());
            }
        }

        return null;
    }
}
