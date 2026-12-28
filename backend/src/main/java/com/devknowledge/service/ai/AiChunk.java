package com.devknowledge.service.ai;

/**
 * AI 输出块
 * 表示流式输出中的一个片段，可以是思考、文本、工具调用请求、工具执行结果、来源、告警或结束标记。
 */
public class AiChunk {

    /** 块类型 */
    private final AiChunkType type;

    /** 文本内容（type = TEXT / THOUGHT / TOOL_RESULT / SOURCES / WARNING / ERROR 时） */
    private final String content;

    /** 工具调用的函数名（type = TOOL_CALL / TOOL_RESULT 时） */
    private final String functionName;

    /** 工具调用的 JSON 参数（type = TOOL_CALL 时） */
    private final String arguments;

    /** 思考过程（type = THOUGHT 时，或多轮工具调用中传递 reasoning_content） */
    private final String reasoningContent;

    /** 工具调用唯一 ID（type = TOOL_CALL / TOOL_RESULT 时，供并发乱序场景精确配对） */
    private final String toolCallId;

    /** 工具执行是否出错（type = TOOL_RESULT 时标识自愈报错轨迹） */
    private final boolean error;

    private AiChunk(AiChunkType type,
                    String content,
                    String functionName,
                    String arguments,
                    String reasoningContent,
                    String toolCallId,
                    boolean error) {
        this.type = type;
        this.content = content;
        this.functionName = functionName;
        this.arguments = arguments;
        this.reasoningContent = reasoningContent;
        this.toolCallId = toolCallId;
        this.error = error;
    }

    /** 创建思考过程块 */
    public static AiChunk thought(String content) {
        return new AiChunk(AiChunkType.THOUGHT, content, null, null, content, null, false);
    }

    /** 创建文本块 */
    public static AiChunk text(String content) {
        return new AiChunk(AiChunkType.TEXT, content, null, null, null, null, false);
    }

    /** 创建工具调用块（向后兼容旧工厂） */
    public static AiChunk toolCall(String functionName, String arguments) {
        return new AiChunk(AiChunkType.TOOL_CALL, null, functionName, arguments, null, null, false);
    }

    /** 创建工具调用块（思考模式下带 reasoning_content，向后兼容旧工厂） */
    public static AiChunk toolCall(String functionName, String arguments, String reasoningContent) {
        return new AiChunk(AiChunkType.TOOL_CALL, null, functionName, arguments, reasoningContent, null, false);
    }

    /** 创建标准工具调用块（携带 toolCallId 与可选 reasoning_content） */
    public static AiChunk toolCall(String toolCallId, String functionName, String arguments, String reasoningContent) {
        return new AiChunk(AiChunkType.TOOL_CALL, null, functionName, arguments, reasoningContent, toolCallId, false);
    }

    /** 创建工具执行结果块（向后兼容旧工厂） */
    public static AiChunk toolResult(String functionName, String content) {
        return new AiChunk(AiChunkType.TOOL_RESULT, content, functionName, null, null, null, false);
    }

    /** 创建标准工具执行结果块（携带 toolCallId） */
    public static AiChunk toolResult(String toolCallId, String functionName, String content) {
        return new AiChunk(AiChunkType.TOOL_RESULT, content, functionName, null, null, toolCallId, false);
    }

    /** 创建标准工具执行结果块（携带 toolCallId 与 isError 标记） */
    public static AiChunk toolResult(String toolCallId, String functionName, String content, boolean isError) {
        return new AiChunk(AiChunkType.TOOL_RESULT, content, functionName, null, null, toolCallId, isError);
    }

    /** 创建引用来源列表块（JSON 数组字符串） */
    public static AiChunk sources(String sourcesJson) {
        return new AiChunk(AiChunkType.SOURCES, sourcesJson, null, null, null, null, false);
    }

    /** 创建非阻断性告警块（如输出长度截断提示） */
    public static AiChunk warning(String message) {
        return new AiChunk(AiChunkType.WARNING, message, null, null, null, null, false);
    }

    /** 创建完成标记块 */
    public static AiChunk done() {
        return new AiChunk(AiChunkType.DONE, null, null, null, null, null, false);
    }

    /** 创建错误块 */
    public static AiChunk error(String message) {
        return new AiChunk(AiChunkType.ERROR, message, null, null, null, null, true);
    }

    public AiChunkType getType() { return type; }
    public String getContent() { return content; }
    public String getFunctionName() { return functionName; }
    public String getArguments() { return arguments; }
    public String getReasoningContent() { return reasoningContent; }
    public String getToolCallId() { return toolCallId; }
    public boolean isError() { return error; }
}
