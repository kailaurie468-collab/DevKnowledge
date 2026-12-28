package com.devknowledge.service.router;

import com.devknowledge.model.UserAiConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 多级意图识别与动态路由漏斗编排服务（纯响应式 {@code Mono<RoutePlan>}）。
 * <p>
 * 串联确定性 Routing Workflow：{@code L0 (RuleRouter) → L1 (SemanticIntentRouter) → L3 (LlmStructuredRouter) → Fallback}，
 * 并维护无锁线程安全的层级命中与目标分布观测指标。
 */
@Service
public class IntentRouterService {

    private static final Logger log = LoggerFactory.getLogger(IntentRouterService.class);

    private final RuleRouter ruleRouter;
    private final SemanticIntentRouter semanticIntentRouter;
    private final LlmStructuredRouter llmStructuredRouter;

    // ==================== 线程安全路由可观测指标 ====================

    private final AtomicLong totalRequests = new AtomicLong(0);
    private final AtomicLong l0Hits = new AtomicLong(0);
    private final AtomicLong l1Hits = new AtomicLong(0);
    private final AtomicLong l3Hits = new AtomicLong(0);
    private final AtomicLong fallbackHits = new AtomicLong(0);
    private final AtomicLong grayZoneEscalations = new AtomicLong(0);
    private final AtomicLong totalLatencyMs = new AtomicLong(0);
    private final EnumMap<IntentTarget, AtomicLong> targetCounters = initTargetCounters();

    @Autowired
    public IntentRouterService(RuleRouter ruleRouter,
                               SemanticIntentRouter semanticIntentRouter,
                               LlmStructuredRouter llmStructuredRouter) {
        this.ruleRouter = ruleRouter;
        this.semanticIntentRouter = semanticIntentRouter;
        this.llmStructuredRouter = llmStructuredRouter;
    }

    /**
     * 便捷重载：按核心参数发起响应式意图路由。
     */
    public Mono<RoutePlan> route(UUID userId, String prompt, String retrievalSource, UUID kbId) {
        return route(new RouteRequest(
                userId, prompt, retrievalSource, kbId,
                null, null, null, null, null, List.of()));
    }

    /**
     * 执行完整多级意图路由漏斗（L0 → L1 → L3 → Fallback）。
     */
    public Mono<RoutePlan> route(RouteRequest request) {
        return Mono.defer(() -> {
            long startNanos = System.nanoTime();
            RouteRequest safeRequest = request != null
                    ? request
                    : new RouteRequest(null, "", null, null, null, null, null, null, null, List.of());

            // 1. L0 确定性规则层（< 1ms，纯内存零 IO）
            Optional<RoutePlan> l0Hit = ruleRouter.tryRoute(safeRequest);
            if (l0Hit.isPresent()) {
                RoutePlan plan = l0Hit.get();
                plan.setLatencyMs(elapsedMs(startNanos));
                recordMetrics(plan, false);
                log.debug("路由命中 L0: target={}, latencyMs={}, reason={}",
                        plan.getTarget(), plan.getLatencyMs(), plan.getReason());
                return Mono.just(plan);
            }

            // 2. L1 语义意图路由层（5–30ms，boundedElastic 异步）
            return semanticIntentRouter.route(safeRequest)
                    .flatMap(l1Plan -> {
                        if (!l1Plan.isGrayZone()) {
                            l1Plan.setLatencyMs(elapsedMs(startNanos));
                            recordMetrics(l1Plan, false);
                            log.debug("路由命中 L1: target={}, conf={}, margin={}, latencyMs={}",
                                    l1Plan.getTarget(), l1Plan.getConfidence(),
                                    l1Plan.getMargin(), l1Plan.getLatencyMs());
                            return Mono.just(l1Plan);
                        }

                        // 3. 落入灰区：升级 L3 轻量 Fast 模型结构化路由（异常自动降级 Fallback）
                        if (llmStructuredRouter == null) {
                            RoutePlan fallback = buildLocalFallback(safeRequest, l1Plan, elapsedMs(startNanos));
                            recordMetrics(fallback, true);
                            return Mono.just(fallback);
                        }

                        return llmStructuredRouter.route(safeRequest, l1Plan)
                                .map(l3OrFallback -> {
                                    l3OrFallback.setLatencyMs(elapsedMs(startNanos));
                                    recordMetrics(l3OrFallback, true);
                                    log.info("路由经 L1 灰区升级至 {}: target={}, conf={}, latencyMs={}",
                                            l3OrFallback.getTier(), l3OrFallback.getTarget(),
                                            l3OrFallback.getConfidence(), l3OrFallback.getLatencyMs());
                                    return l3OrFallback;
                                });
                    });
        });
    }

    /**
     * 获取当前路由漏斗观测指标快照。
     */
    public RouterMetricsSnapshot getMetricsSnapshot() {
        long total = totalRequests.get();
        long l0 = l0Hits.get();
        long l1 = l1Hits.get();
        long l3 = l3Hits.get();
        long fb = fallbackHits.get();
        long gray = grayZoneEscalations.get();
        long latencySum = totalLatencyMs.get();

        Map<IntentTarget, Long> byTarget = new EnumMap<>(IntentTarget.class);
        for (Map.Entry<IntentTarget, AtomicLong> entry : targetCounters.entrySet()) {
            byTarget.put(entry.getKey(), entry.getValue().get());
        }

        return new RouterMetricsSnapshot(
                total,
                l0,
                l1,
                l3,
                fb,
                gray,
                total > 0 ? (double) (l0 + l1) / total : 0.0,
                total > 0 ? (double) latencySum / total : 0.0,
                Map.copyOf(byTarget)
        );
    }

    /**
     * 重置统计计数器（供离线评测或单元测试隔离使用）。
     */
    public void resetMetrics() {
        totalRequests.set(0);
        l0Hits.set(0);
        l1Hits.set(0);
        l3Hits.set(0);
        fallbackHits.set(0);
        grayZoneEscalations.set(0);
        totalLatencyMs.set(0);
        for (AtomicLong counter : targetCounters.values()) {
            counter.set(0);
        }
    }

    private void recordMetrics(RoutePlan plan, boolean escalatedFromGrayZone) {
        totalRequests.incrementAndGet();
        totalLatencyMs.addAndGet(Math.max(0L, plan.getLatencyMs()));
        if (escalatedFromGrayZone) {
            grayZoneEscalations.incrementAndGet();
        }
        RoutePlan.RouteTier tier = plan.getTier();
        if (tier != null) {
            switch (tier) {
                case L0_RULE -> l0Hits.incrementAndGet();
                case L1_SEMANTIC -> l1Hits.incrementAndGet();
                case L3_LLM -> l3Hits.incrementAndGet();
                case FALLBACK -> fallbackHits.incrementAndGet();
            }
        }
        IntentTarget target = plan.getTarget();
        if (target != null) {
            AtomicLong counter = targetCounters.get(target);
            if (counter != null) {
                counter.incrementAndGet();
            }
        }
    }

    private static RoutePlan buildLocalFallback(RouteRequest req, RoutePlan l1Plan, long latencyMs) {
        IntentTarget fallbackTarget;
        if (l1Plan != null
                && l1Plan.getTarget() != null
                && l1Plan.getTarget() != IntentTarget.CLARIFY_OR_REFUSE
                && l1Plan.getConfidence() >= 0.30) {
            fallbackTarget = l1Plan.getTarget();
        } else if (l1Plan != null && l1Plan.getTarget() == IntentTarget.CLARIFY_OR_REFUSE) {
            fallbackTarget = req.kbId() != null ? IntentTarget.KB_RAG : IntentTarget.DIRECT_LLM;
        } else {
            fallbackTarget = req.kbId() != null ? IntentTarget.KB_RAG : IntentTarget.AGENT_DEMO_TOOL;
        }
        return RoutePlan.builder()
                .target(fallbackTarget)
                .tier(RoutePlan.RouteTier.FALLBACK)
                .confidence(l1Plan != null ? l1Plan.getConfidence() : 0.40)
                .margin(l1Plan != null ? l1Plan.getMargin() : 0.0)
                .rewrittenQuery(req.prompt() != null ? req.prompt().trim() : "")
                .latencyMs(latencyMs)
                .grayZone(false)
                .reason("L3 路由器未装配，降级保底 -> " + fallbackTarget.code())
                .build();
    }

    private static EnumMap<IntentTarget, AtomicLong> initTargetCounters() {
        EnumMap<IntentTarget, AtomicLong> map = new EnumMap<>(IntentTarget.class);
        for (IntentTarget target : IntentTarget.values()) {
            map.put(target, new AtomicLong(0));
        }
        return map;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /**
     * 路由入参上下文（不可变值对象）。
     */
    public record RouteRequest(
            UUID userId,
            String prompt,
            String retrievalSource,
            UUID kbId,
            UUID frameworkId,
            String frameworkSlug,
            String language,
            UUID skillId,
            UserAiConfig activeAiConfig,
            List<String> recentHistory
    ) {
        public static RouteRequest ofPrompt(String prompt) {
            return new RouteRequest(null, prompt, "auto", null, null, null, null, null, null, List.of());
        }
    }

    /**
     * 路由器运行观测指标快照。
     */
    public record RouterMetricsSnapshot(
            long totalRequests,
            long l0Hits,
            long l1Hits,
            long l3Hits,
            long fallbackHits,
            long grayZoneEscalations,
            double l0L1InterceptRate,
            double avgLatencyMs,
            Map<IntentTarget, Long> targetCounts
    ) {
    }
}
