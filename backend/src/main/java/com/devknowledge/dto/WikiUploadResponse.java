package com.devknowledge.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.UUID;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class WikiUploadResponse {
    private UUID docId;
    private UUID kbDocId;
    private String filename;
    private String status;
    private String message;
    /** 显式编译入 Wiki 的预估输入+输出 Token 消耗（供前端确认与成本透明展示） */
    private Integer estimatedTokens;
    /** 本次编译产出/更新的实体数 */
    private Integer entityCount;
    /** 本次编译产出的关系数 */
    private Integer relationCount;
}
