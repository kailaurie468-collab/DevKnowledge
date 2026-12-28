package com.devknowledge.dto;

import com.devknowledge.model.RouterPrototype;

import java.util.List;
import java.util.Map;

/**
 * 管理员动态路由原型库概览响应。
 */
public record RouterPrototypeOverviewResponse(
        Map<String, Integer> builtInCounts,
        Map<String, Integer> activeCounts,
        List<RouterPrototype> dynamicPrototypes,
        int cachedEmbeddingModels
) {
}
