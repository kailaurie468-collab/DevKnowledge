package com.devknowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.UUID;

/**
 * 管理员新增或从评测收件箱采纳动态路由原型的请求体。
 */
@Data
public class RouterPrototypeRequest {

    /** 路由目标：kb_rag / wiki_graph / exact_search / agent_demo_tool / direct_llm / clarify_or_refuse */
    @NotBlank(message = "路由目标 target 不能为空")
    @Size(max = 32, message = "target 长度不能超过 32")
    private String target;

    /** 原型语料文本（4~240 字符） */
    @NotBlank(message = "原型语料 utterance 不能为空")
    @Size(min = 4, max = 240, message = "原型语料长度需在 4~240 字符之间")
    private String utterance;

    /** 可选：来源评测收件箱记录 ID（采纳后自动归因为 routing 并记录关联） */
    private UUID sourceInboxId;

    /** 可选：管理员补充说明 */
    @Size(max = 500, message = "备注长度不能超过 500")
    private String note;
}
