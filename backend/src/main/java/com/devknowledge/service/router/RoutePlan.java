package com.devknowledge.service.router;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多级意图路由决策结果 DTO。
 * 记录最终命中目标、漏斗层级、置信度、Top1-Top2 Margin、改写查询、元数据过滤、澄清选项与观测耗时。
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class RoutePlan {

    /** 路由漏斗命中层级 */
    public enum RouteTier {
        /** L0 确定性规则与安全前置层（< 1ms，零模型成本） */
        L0_RULE,
        /** L1 Embedding / 本地词法余弦语义路由层（5-30ms） */
        L1_SEMANTIC,
        /** L3 轻量 Fast LLM 结构化路由与查询理解层 */
        L3_LLM,
        /** 异常或超时降级兜底层 */
        FALLBACK
    }

    /** 最终主路由目标（6 路枚举之一） */
    private IntentTarget target;

    /** 命中的漏斗层级 */
    private RouteTier tier;

    /** 主目标置信度（0.0 ~ 1.0） */
    private double confidence;

    /** Top1 与 Top2 候选得分差值（0.0 ~ 1.0） */
    private double margin;

    /** 改写或规范化后的检索/执行查询（去除 Slash 命令或消解指代） */
    private String rewrittenQuery;

    /** 结构化元数据过滤条件（如 framework、tech_stack、kb_space、error_code、slash_command） */
    @Builder.Default
    private Map<String, Object> metadataFilters = Map.of();

    /** 歧义澄清建议选项（最多 3 条，用于前端可点击确认芯片或文本引导） */
    @Builder.Default
    private List<String> clarifyOptions = List.of();

    /** 路由决策总耗时（毫秒） */
    private long latencyMs;

    /** 是否落入灰区（L1 灰区将升级交由 L3 兜底） */
    private boolean grayZone;

    /** 可读的路由决策依据说明 */
    private String reason;

    /** 可选次级协同路由目标（复合意图场景下提示多路融合） */
    @Builder.Default
    private List<IntentTarget> secondaryTargets = List.of();

    /**
     * 安全返回非空改写查询（为空时回退原始查询）。
     */
    public String effectiveQuery(String originalQuery) {
        if (rewrittenQuery != null && !rewrittenQuery.isBlank()) {
            return rewrittenQuery.trim();
        }
        return originalQuery != null ? originalQuery.trim() : "";
    }

    /**
     * 安全返回不可变元数据过滤映射。
     */
    public Map<String, Object> safeMetadataFilters() {
        return metadataFilters != null ? metadataFilters : Collections.emptyMap();
    }

    /**
     * 安全返回非空澄清选项列表。
     */
    public List<String> safeClarifyOptions() {
        return clarifyOptions != null ? clarifyOptions : List.of();
    }

    /**
     * 安全返回非空次级路由列表。
     */
    public List<IntentTarget> safeSecondaryTargets() {
        return secondaryTargets != null ? secondaryTargets : List.of();
    }

    /**
     * 转为面向前端 SSE `route` 事件的轻量结构化载荷。
     */
    public Map<String, Object> toSsePayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("target", target != null ? target.code() : IntentTarget.DIRECT_LLM.code());
        payload.put("targetLabel", target != null ? target.displayName() : IntentTarget.DIRECT_LLM.displayName());
        payload.put("tier", tier != null ? tier.name() : RouteTier.FALLBACK.name());
        payload.put("confidence", round3(confidence));
        payload.put("margin", round3(margin));
        payload.put("latencyMs", Math.max(0L, latencyMs));
        payload.put("grayZone", grayZone);
        if (rewrittenQuery != null && !rewrittenQuery.isBlank()) {
            payload.put("rewrittenQuery", rewrittenQuery);
        }
        if (metadataFilters != null && !metadataFilters.isEmpty()) {
            payload.put("metadataFilters", metadataFilters);
        }
        if (clarifyOptions != null && !clarifyOptions.isEmpty()) {
            payload.put("clarifyOptions", clarifyOptions);
        }
        if (secondaryTargets != null && !secondaryTargets.isEmpty()) {
            payload.put("secondaryTargets", secondaryTargets.stream().map(IntentTarget::code).toList());
        }
        if (reason != null && !reason.isBlank()) {
            payload.put("reason", reason);
        }
        return payload;
    }

    public static double round3(double v) {
        if (!Double.isFinite(v)) {
            return 0.0;
        }
        return Math.round(v * 1000.0) / 1000.0;
    }
}
