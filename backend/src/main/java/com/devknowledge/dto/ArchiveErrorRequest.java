package com.devknowledge.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 单条错误归档或恢复请求。
 */
@Data
public class ArchiveErrorRequest {

    /** true 表示归档，false 表示恢复为待处理；省略时默认 true */
    private Boolean archived = Boolean.TRUE;

    /** 可选归档备注（最长 500 字符） */
    @Size(max = 500, message = "归档备注不能超过 500 字符")
    private String note;
}
