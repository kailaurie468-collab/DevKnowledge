package com.devknowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.UUID;

/**
 * 线上用户点赞/点踩评测反馈请求。
 */
@Data
public class EvalFeedbackRequest {

    @NotNull(message = "demoId 不能为空")
    private UUID demoId;

    @NotBlank(message = "rating 不能为空")
    @Pattern(regexp = "thumbs_up|thumbs_down", message = "rating 仅允许 thumbs_up / thumbs_down")
    private String rating;

    /** 点踩可选原因标签 */
    @Pattern(
            regexp = "^$|missed_doc|hallucination|code_error|other",
            message = "reasonTag 仅允许 missed_doc / hallucination / code_error / other"
    )
    private String reasonTag;

    /** 用户是否授权匿名脱敏后用于系统评测集改进 */
    private Boolean consentForEval;

    /** 可选关联知识库 ID */
    private UUID kbId;

    /** 可选关联请求 ID */
    @Size(max = 64, message = "requestId 长度不能超过 64")
    private String requestId;

    /** 可选补充说明（入箱前会经过严格脱敏） */
    @Size(max = 1000, message = "comment 长度不能超过 1000")
    private String comment;
}
