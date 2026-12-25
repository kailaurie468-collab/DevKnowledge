package com.devknowledge.controller;

import com.devknowledge.dto.LinkSearchResult;
import com.devknowledge.model.Framework;
import com.devknowledge.model.KnowledgeLink;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.KnowledgeService;
import com.devknowledge.service.WebSearchService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 知识搜索接口
 * 提供框架浏览、本地搜索和 Web 搜索功能，无需登录即可访问。
 * 接入 IP 滑动窗口限流与参数边界校验，重点保护联网搜索端点不被滥用为代理爬虫。
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class KnowledgeController {

    private static final int MAX_WEB_SEARCH_PER_MINUTE = 15;
    private static final int MAX_LOCAL_SEARCH_PER_MINUTE = 60;
    private static final int MAX_CATALOG_PER_MINUTE = 120;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_QUERY_LENGTH = 200;
    private static final int MAX_WEB_SEARCH_LIMIT = 20;
    private static final Pattern SAFE_SLUG_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,100}$");

    private final KnowledgeService knowledgeService;
    private final WebSearchService webSearchService;
    private final IpRateLimiter ipRateLimiter;

    /**
     * 获取所有框架列表
     * 按分类（frontend/backend/mobile）返回
     */
    @GetMapping("/frameworks")
    public Mono<ResponseEntity<List<Framework>>> getFrameworks(ServerWebExchange exchange) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("knowledge:frameworks", exchange.getRequest(),
                    MAX_CATALOG_PER_MINUTE, RATE_LIMIT_WINDOW);
            return knowledgeService.getFrameworks()
                    .map(ResponseEntity::ok);
        });
    }

    /**
     * 获取指定框架下的知识链接
     * 按热度分降序排列
     */
    @GetMapping("/frameworks/{slug}/links")
    public Mono<ResponseEntity<List<KnowledgeLink>>> getFrameworkLinks(
            ServerWebExchange exchange,
            @PathVariable String slug) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("knowledge:frameworks", exchange.getRequest(),
                    MAX_CATALOG_PER_MINUTE, RATE_LIMIT_WINDOW);
            if (slug == null || !SAFE_SLUG_PATTERN.matcher(slug).matches()) {
                throw new IllegalArgumentException("无效的框架标识");
            }
            return knowledgeService.getFrameworkLinks(slug)
                    .map(ResponseEntity::ok);
        });
    }

    /**
     * 全文搜索本地知识链接
     * 使用 PostgreSQL tsvector 全文索引，返回匹配结果及框架名称
     */
    @GetMapping("/links/search")
    public Mono<ResponseEntity<List<LinkSearchResult>>> searchLinks(
            ServerWebExchange exchange,
            @RequestParam("q") String query,
            @RequestParam(value = "framework", required = false) String framework) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("knowledge:search", exchange.getRequest(),
                    MAX_LOCAL_SEARCH_PER_MINUTE, RATE_LIMIT_WINDOW);
            String safeQuery = validateQuery(query);
            String safeFramework = null;
            if (framework != null && !framework.isBlank()) {
                String trimmed = framework.trim();
                if (!SAFE_SLUG_PATTERN.matcher(trimmed).matches()) {
                    throw new IllegalArgumentException("无效的框架筛选参数");
                }
                safeFramework = trimmed;
            }
            return knowledgeService.searchLinks(safeQuery, safeFramework)
                    .map(ResponseEntity::ok);
        });
    }

    /**
     * Web 搜索（实时联网搜索）
     * 通过 Bing 搜索获取外部网页结果，作为本地知识库的补充
     */
    @GetMapping("/links/web-search")
    public Mono<ResponseEntity<List<WebSearchService.WebSearchResult>>> webSearch(
            ServerWebExchange exchange,
            @RequestParam("q") String query,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        return Mono.defer(() -> {
            ipRateLimiter.checkLimit("knowledge:web-search", exchange.getRequest(),
                    MAX_WEB_SEARCH_PER_MINUTE, RATE_LIMIT_WINDOW);
            String safeQuery = validateQuery(query);
            int safeLimit = Math.min(Math.max(limit, 1), MAX_WEB_SEARCH_LIMIT);
            return webSearchService.search(safeQuery, safeLimit)
                    .map(ResponseEntity::ok);
        });
    }

    private String validateQuery(String query) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("搜索关键词不能为空");
        }
        String trimmed = query.trim();
        if (trimmed.length() > MAX_QUERY_LENGTH) {
            throw new IllegalArgumentException("搜索关键词长度不能超过 " + MAX_QUERY_LENGTH + " 字符");
        }
        return trimmed;
    }
}
