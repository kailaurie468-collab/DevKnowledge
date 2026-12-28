package com.devknowledge.dto;

import lombok.Data;

import java.util.UUID;

/**
 * 多轮对话发送消息请求体
 */
@Data
public class SendSessionMessageRequest {

    /** 用户当轮输入的原始提问 */
    private String prompt;

    /** 当轮覆盖编程语言（可选，缺省沿用会话配置） */
    private String language;

    /** 当轮覆盖框架 ID（可选） */
    private UUID frameworkId;

    /** 当轮覆盖知识库 ID（可选） */
    private UUID kbId;

    /** 当轮覆盖检索 Top-K（可选） */
    private Integer topK;

    /** 当轮覆盖检索来源：auto | rag | wiki | none（可选） */
    private String retrievalSource;

    /** 当轮覆盖挂载 Skill ID（可选） */
    private UUID skillId;

    /** 显式 CAG 全库缓存注入开关（默认 false） */
    private Boolean cagMode;

    /** 当轮覆盖 AI 配置 ID（可选，缺省沿用会话配置或设置页全局默认配置） */
    private UUID aiConfigId;

    /** 当轮覆盖模型 ID（可选，缺省沿用会话绑定模型或该配置主模型） */
    private String aiModel;

    /** Sandpack 自动修复轮次（服务端硬限 0..2，超出返回 400） */
    private Integer repairRound;

    /** 最大 ReAct 推理轮数（可选，默认 5，范围 1..8） */
    private Integer maxIterations;
}
