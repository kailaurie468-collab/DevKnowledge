package com.devknowledge.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * 管理后台展示的单个动态运行配置项（敏感项仅返回脱敏掩码）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RuntimeConfigItemResponse {

    private String configKey;

    private String category;

    private String valueType;

    /** 当前生效展示值；isSecret=true 时返回脱敏掩码或空串，绝不返回明文或密文 */
    private String value;

    @JsonProperty("isSecret")
    private boolean secret;

    /** 是否已配置有效值（主要用于敏感凭据判断是否存在已保存密码） */
    private boolean hasValue;

    private String description;

    /** 默认兜底值（敏感项留空） */
    private String defaultValue;

    /** 当前值来源：DB / ENV / DEFAULT */
    private String source;

    private UUID updatedBy;

    private Instant updatedAt;
}
