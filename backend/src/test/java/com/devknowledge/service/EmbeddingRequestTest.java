package com.devknowledge.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Embedding API 联调测试（仅在显式配置环境变量时执行，严禁在源码硬编码密钥）。
 * <p>
 * 环境变量：
 * - EMBEDDING_TEST_API_KEY（必填；未设置时测试自动跳过）
 * - EMBEDDING_TEST_BASE_URL（可选，默认 https://api.openai.com/v1）
 * - EMBEDDING_TEST_MODEL（可选，默认 text-embedding-3-small）
 */
@DisplayName("EmbeddingRequestTest - 在线 Embedding API 联调（按环境变量启用）")
public class EmbeddingRequestTest {

    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final String DEFAULT_MODEL = "text-embedding-3-small";

    @Test
    @DisplayName("通过环境变量配置执行真实 Embedding 请求")
    void liveEmbeddingRequest() throws Exception {
        String apiKey = System.getenv("EMBEDDING_TEST_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "未设置 EMBEDDING_TEST_API_KEY，跳过在线 Embedding 联调测试");

        String baseUrl = envOrDefault("EMBEDDING_TEST_BASE_URL", DEFAULT_BASE_URL);
        String model = envOrDefault("EMBEDDING_TEST_MODEL", DEFAULT_MODEL);

        JsonNode root = executeEmbeddingRequest(baseUrl, apiKey.trim(), model);
        JsonNode data = root != null ? root.get("data") : null;
        assertThat(data).isNotNull();
        assertThat(data.isArray()).isTrue();
        assertThat(data.size()).isEqualTo(3);
    }

    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("EMBEDDING_TEST_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("请先设置环境变量 EMBEDDING_TEST_API_KEY（可选：EMBEDDING_TEST_BASE_URL、EMBEDDING_TEST_MODEL）");
            return;
        }
        String baseUrl = envOrDefault("EMBEDDING_TEST_BASE_URL", DEFAULT_BASE_URL);
        String model = envOrDefault("EMBEDDING_TEST_MODEL", DEFAULT_MODEL);

        System.out.println("========== Embedding 请求测试 ==========");
        System.out.println("BASE_URL : " + baseUrl);
        System.out.println("MODEL    : " + model);

        JsonNode root = executeEmbeddingRequest(baseUrl, apiKey.trim(), model);
        JsonNode data = root != null ? root.get("data") : null;
        int promptTokens = root != null && root.has("usage") && root.get("usage").has("prompt_tokens")
                ? root.get("usage").get("prompt_tokens").asInt()
                : -1;

        System.out.println("promptTokens : " + promptTokens);
        System.out.println("返回向量数   : " + (data != null ? data.size() : 0));

        if (data != null) {
            for (JsonNode item : data) {
                int index = item.get("index").asInt();
                int dim = item.get("embedding").size();
                List<Double> preview = new ArrayList<>();
                for (int i = 0; i < Math.min(5, dim); i++) {
                    preview.add(item.get("embedding").get(i).asDouble());
                }
                System.out.printf("  [%d] 维度=%d  预览=%s...%n", index, dim, preview);
            }
        }
        System.out.println("========== 测试完成 ==========");
    }

    private static JsonNode executeEmbeddingRequest(String baseUrl, String apiKey, String model) throws Exception {
        List<String> texts = List.of(
                "Spring Boot 是一个快速开发框架",
                "React 是前端 UI 库",
                "PostgreSQL 支持 JSONB 类型"
        );

        WebClient client = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + apiKey)
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .build();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", texts);
        body.put("dimensions", 1024);

        String responseStr = client.post()
                .uri("/embeddings")
                .bodyValue(body)
                .retrieve()
                .bodyToMono(String.class)
                .block();

        ObjectMapper mapper = new ObjectMapper();
        return mapper.readTree(responseStr);
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return (value != null && !value.isBlank()) ? value.trim() : defaultValue;
    }
}
