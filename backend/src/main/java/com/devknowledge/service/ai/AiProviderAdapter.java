package com.devknowledge.service.ai;

import com.devknowledge.model.UserAiConfig;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * AI 服务商统一适配器接口
 * 屏蔽不同服务商 API 格式差异，提供统一的流式与结构化非流式调用入口
 */
public interface AiProviderAdapter {

    /**
     * 流式对话（普通文本输出）
     *
     * @param systemPrompt 系统提示词
     * @param userMessage  用户输入
     * @param config       用户的 AI 配置
     * @return 文本片段流
     */
    Flux<String> streamCompletion(String systemPrompt, String userMessage, UserAiConfig config);

    /**
     * 支持 Function Calling 的流式对话
     * AI 可以自主决定调用哪些工具，后端执行工具后将结果注入对话继续推理
     *
     * @param systemPrompt 系统提示词
     * @param messages     完整对话历史（包含 system/user/assistant/tool 消息）
     * @param tools        AI 可调用的工具列表
     * @param config       用户的 AI 配置
     * @return AI 输出块流（文本 / 思考 / 工具调用请求 / 告警）
     */
    Flux<AiChunk> streamWithTools(String systemPrompt, List<ChatMessage> messages,
                                   List<AiFunction> tools, UserAiConfig config);

    /**
     * 非流式结构化输出调用（供 StructuredOutputHelper 三级降级与路由/改写/Wiki 复用）。
     *
     * @param config         用户 AI 配置（已解密）
     * @param messages       完整对话消息列表（含 system/user 等）
     * @param responseFormat 可选 response_format 载荷（null 或空 Map 时省略）
     * @param maxTokens      单次最大输出 Token 数（<=0 时回退使用 config.getMaxTokens()）
     * @param timeout        单次调用超时时间（null 时使用适配器默认超时）
     * @return 模型完整文本输出 Mono
     */
    default Mono<String> completeStructured(UserAiConfig config,
                                            List<ChatMessage> messages,
                                            Map<String, Object> responseFormat,
                                            int maxTokens,
                                            Duration timeout) {
        return Mono.error(new UnsupportedOperationException(
                "当前 AI 适配器不支持非流式结构化输出: " + getProviderName()));
    }

    /** 获取该适配器支持的 provider 名称 */
    String getProviderName();

    /**
     * 对话消息（兼容标准 OpenAI tool_calls / tool_call_id 协议及 DeepSeek reasoning_content 保真）
     *
     * @param role             角色：system / user / assistant / tool
     * @param content          消息内容
     * @param name             工具名（仅用于内部展示/统计；OpenAI 线协议 role=tool 省略该键防严格网关 400）
     * @param reasoningContent 思考过程（role=assistant 时保留；null 表示非思考态或已剥离，"" 表示思考模式空串）
     * @param toolCallId       工具调用关联 ID（role=tool 时必填）
     * @param toolCalls        工具调用列表（role=assistant 发起工具调用时非空）
     * @param isError          是否为工具执行报错轨迹（role=tool 为 true 时 ContextOrchestrator 严禁折叠或裁剪）
     */
    record ChatMessage(
            String role,
            String content,
            String name,
            String reasoningContent,
            String toolCallId,
            List<ToolCall> toolCalls,
            boolean isError
    ) {
        public ChatMessage {
            toolCalls = (toolCalls == null || toolCalls.isEmpty()) ? List.of() : List.copyOf(toolCalls);
        }

        public ChatMessage(String role, String content) {
            this(role, content, null, null, null, List.of(), false);
        }

        public ChatMessage(String role, String content, String name) {
            this(role, content, name, null, null, List.of(), false);
        }

        public ChatMessage(String role, String content, String name, String reasoningContent) {
            this(role, content, name, reasoningContent, null, List.of(), false);
        }

        public ChatMessage(String role, String content, String name, String reasoningContent,
                           String toolCallId, List<ToolCall> toolCalls) {
            this(role, content, name, reasoningContent, toolCallId, toolCalls, false);
        }

        public static ChatMessage system(String content) {
            return new ChatMessage("system", content);
        }

        public static ChatMessage user(String content) {
            return new ChatMessage("user", content);
        }

        public static ChatMessage assistant(String content) {
            return new ChatMessage("assistant", content);
        }

        public static ChatMessage assistant(String content, String reasoningContent, List<ToolCall> toolCalls) {
            return new ChatMessage("assistant", content, null, reasoningContent, null, toolCalls, false);
        }

        public static ChatMessage tool(String toolCallId, String name, String content) {
            return new ChatMessage("tool", content, name, null, toolCallId, List.of(), false);
        }

        public static ChatMessage tool(String toolCallId, String name, String content, boolean isError) {
            return new ChatMessage("tool", content, name, null, toolCallId, List.of(), isError);
        }

        public static ChatMessage toolError(String toolCallId, String name, String errorContent) {
            return new ChatMessage("tool", errorContent, name, null, toolCallId, List.of(), true);
        }

        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }
}
