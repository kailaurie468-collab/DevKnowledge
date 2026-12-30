package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Redis 运行时实时状态响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RedisRuntimeStatusResponse {

    /** 当前是否已连上并启用 Redis L2 */
    private boolean active;

    /** 运行模式：REDIS / LOCAL_FALLBACK */
    private String mode;

    private String host;

    private int port;

    private int database;

    /** 最近一次切换或探测时间戳 */
    private Instant lastSwitchedAt;

    /** 最近一次连接/切换失败的脱敏错误原因（正常时为 null） */
    private String lastError;
}
