package com.devknowledge.dto;

import lombok.Data;

import java.util.UUID;

/**
 * 创建多轮对话会话请求体
 */
@Data
public class CreateDemoSessionRequest {

    /** 会话标题（可选，默认“新对话”） */
    private String title;

    /** 默认编程语言（可选） */
    private String language;

    /** 关联框架 ID（可选） */
    private UUID frameworkId;

    /** 关联知识库 ID（可选） */
    private UUID kbId;

    /** 关联 Skill ID（可选） */
    private UUID skillId;

    /** 预检索数量（可选，默认 5） */
    private Integer topK;

    /** 检索来源：auto | rag | wiki | none（默认 auto） */
    private String retrievalSource;

    /** 显式 CAG 模式开关（默认 false） */
    private Boolean cagMode;

    /** 会话独立绑定的 AI 配置 ID（可选，缺省使用设置页全局默认配置） */
    private UUID aiConfigId;

    /** 会话独立绑定的模型 ID（可选，需属于 aiConfigId 的模型列表） */
    private String aiModel;
}
