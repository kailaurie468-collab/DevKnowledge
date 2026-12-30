package com.devknowledge.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 批量更新动态运行配置请求体。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RuntimeConfigUpdateRequest {

    @NotEmpty(message = "待更新配置列表不能为空")
    @Valid
    private List<ConfigUpdateEntry> items;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConfigUpdateEntry {

        @NotBlank(message = "配置键不能为空")
        private String configKey;

        /** 新值；敏感项留空且 clearSecret!=true 时表示保留原已加密凭据 */
        private String value;

        /** 显式清空敏感凭据（例如清空已保存的 Redis 密码） */
        private Boolean clearSecret;

        public ConfigUpdateEntry(String configKey, String value) {
            this(configKey, value, Boolean.FALSE);
        }
    }
}
