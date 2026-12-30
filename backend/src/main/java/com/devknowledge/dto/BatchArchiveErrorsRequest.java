package com.devknowledge.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 批量归档错误请求。
 * 支持按错误 ID 列表或按时间阈值（早于 before，可选叠加 source）归档未处理错误。
 */
@Data
public class BatchArchiveErrorsRequest {

    /** 指定归档的错误 ID 列表（可选，单次上限 200 条） */
    @Size(max = 200, message = "单次最多批量归档 200 条错误记录")
    private List<UUID> ids;

    /** 归档创建时间早于该时间点的未归档错误（ISO-8601，可选） */
    private Instant before;

    /** 可选来源过滤（如 FRONTEND / BACKEND） */
    @Size(max = 32, message = "source 长度不能超过 32 字符")
    private String source;

    /** 可选归档备注（最长 500 字符） */
    @Size(max = 500, message = "归档备注不能超过 500 字符")
    private String note;
}
