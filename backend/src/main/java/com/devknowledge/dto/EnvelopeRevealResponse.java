package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * 显式查看信封内加密 API Key 凭据时返回的一次性解密结果（接口须附带 Cache-Control: no-store）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EnvelopeRevealResponse {

    private UUID envelopeId;
    private String apiKey;
    private String provider;
    private String baseUrl;
    private String modelName;
    private Long tokenAmount;
    private String payloadPreview;
    private Instant claimedAt;
}
