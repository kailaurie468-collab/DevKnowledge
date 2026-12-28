package com.devknowledge.service.ai;

/**
 * 标准 OpenAI Function Calling 工具调用结构。
 *
 * @param id        工具调用唯一 ID（如 "call_abc123"，上游缺失时合成 "call_{round}_{idx}"）
 * @param name      工具函数名称
 * @param arguments JSON 对象字符串参数
 */
public record ToolCall(String id, String name, String arguments) {
    public ToolCall {
        arguments = (arguments == null || arguments.isBlank()) ? "{}" : arguments;
    }
}
