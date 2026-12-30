package com.devknowledge.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Redis 实时连通性测试（PING）请求体。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RedisTestRequest {

    @NotBlank(message = "Redis 主机地址不能为空")
    private String host;

    @Min(value = 1, message = "Redis 端口须在 1-65535 之间")
    @Max(value = 65535, message = "Redis 端口须在 1-65535 之间")
    private Integer port = 6379;

    /** 明文测试密码；为空且 useSavedPassword=true 时回退使用当前已保存的加密密码 */
    private String password;

    /** 未输入新密码时是否复用当前已保存的 Redis 密码进行测试 */
    private Boolean useSavedPassword = Boolean.TRUE;

    @Min(value = 0, message = "Redis 数据库编号须在 0-15 之间")
    @Max(value = 15, message = "Redis 数据库编号须在 0-15 之间")
    private Integer database = 0;

    @Min(value = 200, message = "超时时间须在 200-30000 毫秒之间")
    @Max(value = 30000, message = "超时时间须在 200-30000 毫秒之间")
    private Integer timeoutMs = 2000;
}
