package com.devknowledge.service.ai;

import com.devknowledge.service.TokenCounterService;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 跨单轮/多轮 ReAct 流式调用的线程安全 Token Usage 采集器。
 * 支持通过 Reactor Context 自动从 OpenAiCompatibleAdapter 汇总每轮真实 usage；
 * 若某轮上游未返回 usage，则保留该轮输入/输出快照供调用方以 JTokkit 精准兜底并标记 estimated=true。
 */
public final class LlmUsageCapture {

    /** Reactor Context 中保存采集器的键 */
    public static final String CONTEXT_KEY = LlmUsageCapture.class.getName();

    private final AtomicInteger actualCallCount = new AtomicInteger(0);
    private final AtomicInteger promptTokens = new AtomicInteger(0);
    private final AtomicInteger completionTokens = new AtomicInteger(0);
    private final AtomicInteger totalTokens = new AtomicInteger(0);
    private final AtomicInteger cachedTokens = new AtomicInteger(0);
    private final List<UnreportedRound> unreportedRounds = Collections.synchronizedList(new ArrayList<>());

    public static Function<Context, Context> attach(LlmUsageCapture capture) {
        return ctx -> capture == null ? ctx : ctx.put(CONTEXT_KEY, capture);
    }

    public static LlmUsageCapture fromContext(ContextView ctx) {
        if (ctx == null || !ctx.hasKey(CONTEXT_KEY)) {
            return null;
        }
        Object raw = ctx.get(CONTEXT_KEY);
        return raw instanceof LlmUsageCapture capture ? capture : null;
    }

    /** 记录上游真实返回的 usage */
    public void recordActual(UsageSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        int p = Math.max(0, snapshot.promptTokens());
        int c = Math.max(0, snapshot.completionTokens());
        int t = snapshot.totalTokens() > 0 ? snapshot.totalTokens() : (p + c);
        int cached = Math.max(0, snapshot.cachedTokens());
        if (p == 0 && c == 0 && t == 0) {
            return;
        }
        actualCallCount.incrementAndGet();
        promptTokens.addAndGet(p);
        completionTokens.addAndGet(c);
        totalTokens.addAndGet(t);
        cachedTokens.addAndGet(cached);
    }

    /** 记录未返回 usage 的单轮文本上下文，供调用方按轮次用 JTokkit 精准估算 */
    public void recordUnreportedRound(String systemPrompt,
                                      List<AiProviderAdapter.ChatMessage> messages,
                                      String outputText) {
        List<AiProviderAdapter.ChatMessage> snapshot = messages == null ? List.of() : List.copyOf(messages);
        unreportedRounds.add(new UnreportedRound(
                systemPrompt != null ? systemPrompt : "",
                snapshot,
                outputText != null ? outputText : ""
        ));
    }

    public boolean hasActualUsage() {
        return actualCallCount.get() > 0;
    }

    public boolean hasUnreportedRounds() {
        return !unreportedRounds.isEmpty();
    }

    /**
     * 汇总最终 Token 用量：
     * 1) 全部轮次均有上游真实 usage -> estimated=false；
     * 2) 存在上游未返回 usage 的轮次 -> 对缺失轮次逐轮用 JTokkit 计数并叠加，estimated=true；
     * 3) 无任何适配器上报（如单测 Mock 场景）-> 基于调用方传入的回退文本估算，estimated=true。
     */
    public UsageSnapshot resolve(TokenCounterService counter,
                                 String model,
                                 String fallbackSystemPrompt,
                                 String fallbackUserPrompt,
                                 String fallbackOutput) {
        List<UnreportedRound> missingCopy;
        synchronized (unreportedRounds) {
            missingCopy = new ArrayList<>(unreportedRounds);
        }

        if (actualCallCount.get() > 0 && missingCopy.isEmpty()) {
            int p = promptTokens.get();
            int c = completionTokens.get();
            int t = totalTokens.get();
            return new UsageSnapshot(p, c, t > 0 ? t : (p + c), cachedTokens.get(), false);
        }

        TokenCounterService effectiveCounter = counter != null ? counter : new TokenCounterService();

        if (!missingCopy.isEmpty()) {
            int p = promptTokens.get();
            int c = completionTokens.get();
            int t = totalTokens.get();
            for (UnreportedRound round : missingCopy) {
                int rp = effectiveCounter.countMessagesTokens(round.systemPrompt(), round.messages(), model);
                int rc = effectiveCounter.countTokens(round.outputText(), model);
                p += rp;
                c += rc;
                t += (rp + rc);
            }
            return new UsageSnapshot(p, c, t > 0 ? t : (p + c), cachedTokens.get(), true);
        }

        int p = effectiveCounter.countMessagesTokens(fallbackSystemPrompt, fallbackUserPrompt, model);
        int c = effectiveCounter.countTokens(fallbackOutput, model);
        return new UsageSnapshot(p, c, p + c, 0, true);
    }

    /** 单次或汇总后的 Token 用量快照 */
    public record UsageSnapshot(
            int promptTokens,
            int completionTokens,
            int totalTokens,
            int cachedTokens,
            boolean estimated) {

        public boolean isEmpty() {
            return promptTokens <= 0 && completionTokens <= 0 && totalTokens <= 0;
        }
    }

    /** 上游未返回 usage 时的轮次文本快照 */
    public record UnreportedRound(
            String systemPrompt,
            List<AiProviderAdapter.ChatMessage> messages,
            String outputText) {
    }
}
