package com.devknowledge.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 管理员对评测收件箱记录进行归因打标与状态流转的请求。
 */
@Data
public class EvalInboxTriageRequest {

    /** 归因标签：chunking / tokenization / rerank / routing / prompt / missing_doc / other */
    @Pattern(
            regexp = "^$|chunking|tokenization|rerank|routing|prompt|missing_doc|other",
            message = "attributionTag 仅允许 chunking / tokenization / rerank / routing / prompt / missing_doc / other"
    )
    private String attributionTag;

    /** 标注的期望证据来源列表，导出时会严格对齐 eval-sample.schema.json */
    private List<Map<String, Object>> expectedSources;

    /** 标注的参考答案（入箱前会经过严格脱敏） */
    @Size(max = 8000, message = "referenceAnswer 长度不能超过 8000")
    private String referenceAnswer;

    /** 允许管理员流转的状态：pending / triaged / dismissed（exported 仅由导出接口写入） */
    @Pattern(
            regexp = "^$|pending|triaged|dismissed",
            message = "status 仅允许 pending / triaged / dismissed"
    )
    private String status;
}
