package com.devknowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;
import java.util.UUID;

/**
 * 手工创建 Skill 请求体
 * POST /api/skills
 */
@Data
public class CreateSkillRequest {

    /** Skill 名称（必填） */
    @NotBlank(message = "Skill 名称不能为空")
    @Size(max = 200, message = "Skill 名称不能超过 200 字符")
    private String name;

    /** Skill 描述 */
    private String description;

    /** 分类标签 */
    private String category;

    /** 关联框架 ID（可选） */
    private UUID frameworkId;

    /** 触发条件描述 */
    private String triggerDescription;

    /** 步骤列表（可选） */
    private List<SkillUpdateRequest.StepItem> steps;
}
