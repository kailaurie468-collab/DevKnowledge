package com.devknowledge.service;

import com.devknowledge.service.ai.AiProviderAdapter;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 基于 JTokkit 的单例 BPE Token 计数服务。
 * 用于在上游服务商未返回真实 usage 时提供高精度兜底估算（替代失真的 char * 1.5）。
 */
@Service
public class TokenCounterService {

    /** OpenAI Chat Completions 消息模板固定开销（每条消息 role/分隔符约 3 tokens） */
    private static final int TOKENS_PER_MESSAGE = 3;
    /** 带 name 字段时的额外开销 */
    private static final int TOKENS_PER_NAME = 1;
    /** assistant 回复起始引导固定开销 */
    private static final int REPLY_PRIMING_TOKENS = 3;

    private final EncodingRegistry registry;

    public TokenCounterService() {
        this.registry = Encodings.newLazyEncodingRegistry();
    }

    /**
     * 计算单段文本的 Token 数（使用 countTokensOrdinary 避免特殊标记文本触发异常）。
     */
    public int countTokens(String text, String model) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return resolveEncoding(model).countTokensOrdinary(text);
    }

    /**
     * 按 OpenAI Chat Completions 消息结构计算多条对话消息的总输入 Token 数。
     */
    public int countMessagesTokens(List<AiProviderAdapter.ChatMessage> messages, String model) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        Encoding encoding = resolveEncoding(model);
        int total = 0;
        int effectiveCount = 0;
        for (AiProviderAdapter.ChatMessage msg : messages) {
            if (msg == null) {
                continue;
            }
            effectiveCount++;
            total += TOKENS_PER_MESSAGE;
            if (msg.role() != null && !msg.role().isEmpty()) {
                total += encoding.countTokensOrdinary(msg.role());
            }
            if (msg.content() != null && !msg.content().isEmpty()) {
                total += encoding.countTokensOrdinary(msg.content());
            }
            if (msg.name() != null && !msg.name().isEmpty()) {
                total += TOKENS_PER_NAME + encoding.countTokensOrdinary(msg.name());
            }
            if (msg.reasoningContent() != null && !msg.reasoningContent().isEmpty()) {
                total += encoding.countTokensOrdinary(msg.reasoningContent());
            }
        }
        return effectiveCount == 0 ? 0 : total + REPLY_PRIMING_TOKENS;
    }

    /**
     * 计算 systemPrompt + 对话历史消息列表的总输入 Token 数。
     */
    public int countMessagesTokens(String systemPrompt,
                                   List<AiProviderAdapter.ChatMessage> messages,
                                   String model) {
        List<AiProviderAdapter.ChatMessage> all = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            all.add(new AiProviderAdapter.ChatMessage("system", systemPrompt, null, null));
        }
        if (messages != null && !messages.isEmpty()) {
            all.addAll(messages);
        }
        return countMessagesTokens(all, model);
    }

    /**
     * 计算单轮 systemPrompt + userMessage 的总输入 Token 数。
     */
    public int countMessagesTokens(String systemPrompt, String userMessage, String model) {
        List<AiProviderAdapter.ChatMessage> all = new ArrayList<>(2);
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            all.add(new AiProviderAdapter.ChatMessage("system", systemPrompt, null, null));
        }
        if (userMessage != null && !userMessage.isEmpty()) {
            all.add(new AiProviderAdapter.ChatMessage("user", userMessage, null, null));
        }
        return countMessagesTokens(all, model);
    }

    /**
     * 解析模型名对应的 BPE 编码类型：优先识别 o200k_base 现代模型家族（避免 gpt-4.1 等被旧前缀表误判为 gpt-4），
     * 其次匹配 JTokkit 内置模型表，未知模型默认 cl100k_base 兜底。
     */
    public EncodingType resolveEncodingType(String model) {
        String normalized = normalizeModelName(model);
        if (normalized.isEmpty()) {
            return EncodingType.CL100K_BASE;
        }

        if (isO200kModel(normalized)) {
            return EncodingType.O200K_BASE;
        }

        Optional<Encoding> direct = registry.getEncodingForModel(normalized);
        if (direct.isPresent()) {
            return EncodingType.fromName(direct.get().getName()).orElse(EncodingType.CL100K_BASE);
        }

        return EncodingType.CL100K_BASE;
    }

    private Encoding resolveEncoding(String model) {
        String normalized = normalizeModelName(model);
        if (!normalized.isEmpty() && isO200kModel(normalized)) {
            return registry.getEncoding(EncodingType.O200K_BASE);
        }
        if (!normalized.isEmpty()) {
            Optional<Encoding> direct = registry.getEncodingForModel(normalized);
            if (direct.isPresent()) {
                return direct.get();
            }
        }
        return registry.getEncoding(resolveEncodingType(model));
    }

    private static String normalizeModelName(String model) {
        if (model == null) {
            return "";
        }
        String trimmed = model.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return "";
        }
        // 兼容 OpenRouter / 网关常见的 "provider/model" 命名格式
        int slashIdx = trimmed.lastIndexOf('/');
        return slashIdx >= 0 && slashIdx < trimmed.length() - 1
                ? trimmed.substring(slashIdx + 1)
                : trimmed;
    }

    private static boolean isO200kModel(String normalizedModel) {
        return matchesPrefix(normalizedModel, "gpt-4o")
                || matchesPrefix(normalizedModel, "gpt-4.1")
                || matchesPrefix(normalizedModel, "gpt-4.5")
                || matchesPrefix(normalizedModel, "gpt-5")
                || matchesPrefix(normalizedModel, "o1")
                || matchesPrefix(normalizedModel, "o3")
                || matchesPrefix(normalizedModel, "o4");
    }

    private static boolean matchesPrefix(String value, String prefix) {
        if (value.equals(prefix)) {
            return true;
        }
        if (!value.startsWith(prefix) || value.length() <= prefix.length()) {
            return false;
        }
        char next = value.charAt(prefix.length());
        return next == '-' || next == '.' || next == ':' || next == '_';
    }
}
