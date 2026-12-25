package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.mapper.SkillStepMapper;
import com.devknowledge.model.SkillStep;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Skill 步骤服务
 * 管理 Skill 的有序步骤列表
 * 注意：所有方法均为同步调用，调用方需在 Schedulers.boundedElastic() 线程中执行
 */
@Service
@RequiredArgsConstructor
public class SkillStepService {

    private final SkillStepMapper stepMapper;

    /**
     * 查询某个 Skill 的所有步骤（按 stepOrder 排序）
     */
    public List<SkillStep> getStepsBySkillId(UUID skillId) {
        if (skillId == null) {
            return List.of();
        }
        return stepMapper.selectList(
            new LambdaQueryWrapper<SkillStep>()
                .eq(SkillStep::getSkillId, skillId)
                .orderByAsc(SkillStep::getStepOrder));
    }

    /**
     * 批量按 skillIds 查询步骤并按 skillId 分组（避免列表查询 N+1）
     */
    public Map<UUID, List<SkillStep>> getStepsMapBySkillIds(Collection<UUID> skillIds) {
        if (skillIds == null || skillIds.isEmpty()) {
            return Map.of();
        }
        List<SkillStep> allSteps = stepMapper.selectList(
            new LambdaQueryWrapper<SkillStep>()
                .in(SkillStep::getSkillId, skillIds)
                .orderByAsc(SkillStep::getStepOrder));
        if (allSteps == null || allSteps.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<SkillStep>> grouped = new LinkedHashMap<>();
        for (SkillStep step : allSteps) {
            if (step != null && step.getSkillId() != null) {
                grouped.computeIfAbsent(step.getSkillId(), k -> new ArrayList<>()).add(step);
            }
        }
        return grouped;
    }

    /**
     * 替换 Skill 的所有步骤（先删后插，事务保护，对 null 安全判空防 NPE）
     */
    @Transactional
    public void replaceSteps(UUID skillId, List<SkillStep> newSteps) {
        // 1. 删除旧步骤
        stepMapper.delete(
            new LambdaQueryWrapper<SkillStep>()
                .eq(SkillStep::getSkillId, skillId));

        // 2. null 或空列表安全返回，防止 AI 省略 steps 字段时触发 NPE
        if (newSteps == null || newSteps.isEmpty()) {
            return;
        }

        // 3. 插入新步骤，自动从 1 递增维护 stepOrder
        int order = 1;
        for (SkillStep step : newSteps) {
            if (step == null) {
                continue;
            }
            Instant now = Instant.now();
            step.setId(UUID.randomUUID());
            step.setSkillId(skillId);
            step.setStepOrder(order++);
            if (step.getStepType() == null || step.getStepType().isBlank()) {
                step.setStepType("action");
            }
            step.setCreatedAt(now);
            step.setUpdatedAt(now);
            stepMapper.insert(step);
        }
    }

    /**
     * 批量插入步骤（对 null 安全判空）
     */
    public void insertSteps(UUID skillId, List<SkillStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return;
        }
        int order = 1;
        for (SkillStep step : steps) {
            if (step == null) {
                continue;
            }
            if (step.getId() == null) step.setId(UUID.randomUUID());
            step.setSkillId(skillId);
            step.setStepOrder(order++);
            if (step.getStepType() == null || step.getStepType().isBlank()) {
                step.setStepType("action");
            }
            if (step.getCreatedAt() == null) step.setCreatedAt(Instant.now());
            if (step.getUpdatedAt() == null) step.setUpdatedAt(Instant.now());
            stepMapper.insert(step);
        }
    }

    /**
     * 删除某个 Skill 的所有步骤
     */
    public void deleteBySkillId(UUID skillId) {
        if (skillId == null) {
            return;
        }
        stepMapper.delete(
            new LambdaQueryWrapper<SkillStep>()
                .eq(SkillStep::getSkillId, skillId));
    }
}
