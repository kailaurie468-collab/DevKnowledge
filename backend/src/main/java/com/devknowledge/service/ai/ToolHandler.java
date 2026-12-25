package com.devknowledge.service.ai;

import reactor.core.publisher.Mono;

/**
 * 响应式工具调用处理器
 * AI 发出工具调用请求后，由该接口非阻塞执行实际逻辑并返回结果 Mono
 */
@FunctionalInterface
public interface ToolHandler {

    /**
     * 响应式执行工具调用（严禁在实现中调用 block()）
     *
     * @param argumentsJson JSON 格式的参数字符串
     * @return 工具执行结果（响应式文本 Mono）
     */
    Mono<String> execute(String argumentsJson);
}
