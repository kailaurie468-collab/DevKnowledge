package com.devknowledge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.devknowledge.dto.CreateSkillRequest;
import com.devknowledge.dto.SkillUpdateRequest;
import com.devknowledge.mapper.SkillMapper;
import com.devknowledge.model.Skill;
import com.devknowledge.model.SkillStep;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.*;

/**
 * Skill 核心服务
 * Skill CRUD（含手工创建与完整 steps 填充）+ 分页搜索 + Markdown 导出
 */
@Service
@RequiredArgsConstructor
public class SkillService {

    private static final Logger log = LoggerFactory.getLogger(SkillService.class);
    private static final Set<String> VALID_STEP_TYPES = Set.of("action", "decision", "validation", "reference");

    private final SkillMapper skillMapper;
    private final SkillStepService skillStepService;

    /**
     * 创建 Skill（含步骤联动插入）
     */
    public Mono<Skill> createSkill(UUID userId, Skill skill, List<SkillStep> steps) {
        return Mono.fromCallable(() -> {
            Instant now = Instant.now();
            skill.setId(UUID.randomUUID());
            skill.setUserId(userId);
            if (skill.getVersion() == null) skill.setVersion(1);
            if (skill.getIsPublic() == null) skill.setIsPublic(false);
            if (skill.getIsDeleted() == null) skill.setIsDeleted(false);
            skill.setCreatedAt(now);
            skill.setUpdatedAt(now);
            skillMapper.insert(skill);

            List<SkillStep> safeSteps = steps != null ? steps : List.of();
            skillStepService.replaceSteps(skill.getId(), safeSteps);
            List<SkillStep> persistedSteps = skillStepService.getStepsBySkillId(skill.getId());
            skill.setSteps(persistedSteps != null ? persistedSteps : new ArrayList<>());

            log.info("Skill 已创建: id={}, name={}, stepCount={}",
                    skill.getId(), skill.getName(), skill.getSteps().size());
            return skill;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 手工创建 Skill（含基础字段与步骤列表合法性校验）
     */
    public Mono<Skill> createManualSkill(UUID userId, CreateSkillRequest req) {
        if (req == null || req.getName() == null || req.getName().isBlank()) {
            return Mono.error(new IllegalArgumentException("Skill 名称不能为空"));
        }

        Skill skill = new Skill();
        skill.setName(req.getName().trim());
        skill.setDescription(req.getDescription() != null ? req.getDescription().trim() : "");
        skill.setCategory(req.getCategory() != null && !req.getCategory().isBlank()
                ? req.getCategory().trim() : "other");
        skill.setFrameworkId(req.getFrameworkId());
        skill.setTriggerDescription(req.getTriggerDescription() != null ? req.getTriggerDescription().trim() : "");

        List<SkillStep> steps;
        try {
            steps = buildValidatedSteps(req.getSteps());
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }

        return createSkill(userId, skill, steps);
    }

    /**
     * 分页查询用户 Skill 列表（批量填充每个 Skill 的完整 steps 列表，消除前端空引用）
     */
    public Mono<com.baomidou.mybatisplus.extension.plugins.pagination.Page<Skill>> getUserSkills(
            UUID userId, String category, String keyword, int page, int size) {
        return Mono.fromCallable(() -> {
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<Skill> pageParam =
                    new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, size);

            // 列表查询显式排除 exported_content 大文本字段
            LambdaQueryWrapper<Skill> wrapper = new QueryWrapper<Skill>()
                    .select("id", "user_id", "name", "description", "category", "framework_id",
                            "trigger_description", "version", "is_public", "is_deleted", "created_at", "updated_at")
                    .lambda()
                    .eq(Skill::getUserId, userId)
                    .eq(Skill::getIsDeleted, false)
                    .orderByDesc(Skill::getUpdatedAt);

            if (category != null && !category.isBlank()) {
                wrapper.eq(Skill::getCategory, category);
            }

            if (keyword != null && !keyword.isBlank()) {
                wrapper.and(w -> w
                        .like(Skill::getName, keyword)
                        .or()
                        .like(Skill::getDescription, keyword));
            }

            com.baomidou.mybatisplus.extension.plugins.pagination.Page<Skill> resultPage =
                    skillMapper.selectPage(pageParam, wrapper);

            List<Skill> records = resultPage.getRecords();
            if (records != null && !records.isEmpty()) {
                List<UUID> skillIds = records.stream()
                        .map(Skill::getId)
                        .filter(Objects::nonNull)
                        .toList();
                Map<UUID, List<SkillStep>> stepsBySkillId = skillStepService.getStepsMapBySkillIds(skillIds);
                for (Skill s : records) {
                    List<SkillStep> loaded = s.getId() != null ? stepsBySkillId.get(s.getId()) : null;
                    s.setSteps(loaded != null ? loaded : new ArrayList<>());
                }
            }
            return resultPage;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 获取 Skill 详情（含所有步骤）
     */
    public Mono<Skill> getSkillById(UUID id, UUID userId) {
        return Mono.fromCallable(() -> {
            Skill skill = skillMapper.selectById(id);
            if (skill == null || Boolean.TRUE.equals(skill.getIsDeleted())) return null;
            if (!skill.getUserId().equals(userId)) return null;

            List<SkillStep> steps = skillStepService.getStepsBySkillId(id);
            skill.setSteps(steps != null ? steps : new ArrayList<>());
            return skill;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 为 Demo 生成查询并校验 Skill 归属权：
     * - 不存在或已软删除：返回 Mono.empty()；
     * - 属于其他用户：抛出 AccessDeniedException（映射 HTTP 403，封堵跨用户 IDOR）；
     * - 属于当前用户：加载完整 steps 返回。
     */
    public Mono<Skill> getOwnedSkillForPrompt(UUID id, UUID userId) {
        if (id == null || userId == null) {
            return Mono.empty();
        }
        return Mono.fromCallable(() -> {
            Skill skill = skillMapper.selectById(id);
            if (skill == null || Boolean.TRUE.equals(skill.getIsDeleted())) {
                return null;
            }
            if (!userId.equals(skill.getUserId())) {
                throw new AccessDeniedException("无权使用该 Skill");
            }
            List<SkillStep> steps = skillStepService.getStepsBySkillId(id);
            skill.setSteps(steps != null ? steps : new ArrayList<>());
            return skill;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 更新 Skill（含步骤替换），每次更新 version + 1
     */
    public Mono<Skill> updateSkill(UUID id, UUID userId, SkillUpdateRequest req) {
        return Mono.fromCallable(() -> {
            Skill skill = skillMapper.selectById(id);
            if (skill == null || Boolean.TRUE.equals(skill.getIsDeleted())) {
                throw new NoSuchElementException("Skill 不存在");
            }
            if (!skill.getUserId().equals(userId)) {
                throw new AccessDeniedException("无权修改此 Skill");
            }

            if (req.getName() != null) {
                if (req.getName().isBlank()) {
                    throw new IllegalArgumentException("Skill 名称不能为空");
                }
                skill.setName(req.getName().trim());
            }
            if (req.getDescription() != null) skill.setDescription(req.getDescription());
            if (req.getCategory() != null) skill.setCategory(req.getCategory());
            if (req.getTriggerDescription() != null) skill.setTriggerDescription(req.getTriggerDescription());
            skill.setVersion((skill.getVersion() != null ? skill.getVersion() : 1) + 1);
            skill.setUpdatedAt(Instant.now());
            skillMapper.updateById(skill);

            if (req.getSteps() != null) {
                List<SkillStep> newSteps = buildValidatedSteps(req.getSteps());
                skillStepService.replaceSteps(id, newSteps);
                skill.setSteps(newSteps);
            } else {
                List<SkillStep> existingSteps = skillStepService.getStepsBySkillId(id);
                skill.setSteps(existingSteps != null ? existingSteps : new ArrayList<>());
            }

            log.info("Skill 已更新: id={}, version={}", skill.getId(), skill.getVersion());
            return skill;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 软删除 Skill
     */
    public Mono<Void> deleteSkill(UUID id, UUID userId) {
        return Mono.fromCallable(() -> {
            Skill skill = skillMapper.selectById(id);
            if (skill == null) throw new NoSuchElementException("Skill 不存在");
            if (!skill.getUserId().equals(userId)) throw new AccessDeniedException("无权删除此 Skill");

            skill.setIsDeleted(true);
            skill.setUpdatedAt(Instant.now());
            skillMapper.updateById(skill);

            log.info("Skill 已软删除: id={}", id);
            return null;
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 导出 Skill 为 Markdown 文档
     */
    public Mono<String> exportToMarkdown(UUID skillId, UUID userId) {
        return Mono.fromCallable(() -> {
            Skill skill = skillMapper.selectById(skillId);
            if (skill == null || Boolean.TRUE.equals(skill.getIsDeleted()) || !skill.getUserId().equals(userId)) {
                throw new AccessDeniedException("无权访问此 Skill");
            }

            List<SkillStep> steps = skillStepService.getStepsBySkillId(skillId);

            StringBuilder md = new StringBuilder();
            md.append("# ").append(skill.getName()).append("\n\n");
            if (skill.getDescription() != null) {
                md.append("**描述**: ").append(skill.getDescription()).append("\n\n");
            }
            if (skill.getTriggerDescription() != null) {
                md.append("**触发条件**: ").append(skill.getTriggerDescription()).append("\n\n");
            }
            if (skill.getCategory() != null) {
                md.append("**分类**: ").append(skill.getCategory()).append("\n\n");
            }

            md.append("## 步骤\n\n");
            if (steps != null) {
                for (SkillStep step : steps) {
                    md.append("### ").append(step.getStepOrder()).append(". ");
                    md.append("[").append(step.getStepType()).append("] ");
                    md.append(step.getTitle()).append("\n\n");
                    if (step.getDescription() != null) {
                        md.append(step.getDescription()).append("\n\n");
                    }
                    if (step.getCodeTemplate() != null) {
                        md.append("```\n").append(step.getCodeTemplate()).append("\n```\n\n");
                    }
                    if (step.getExpectedOutput() != null) {
                        md.append("**预期输出**: ").append(step.getExpectedOutput()).append("\n\n");
                    }
                    if (step.getNotes() != null) {
                        md.append("> ").append(step.getNotes()).append("\n\n");
                    }
                }
            }

            String content = md.toString();
            skill.setExportedContent(content);
            skillMapper.updateById(skill);

            log.info("Skill 已导出: id={}, length={}", skillId, content.length());
            return content;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private List<SkillStep> buildValidatedSteps(List<SkillUpdateRequest.StepItem> stepItems) {
        if (stepItems == null || stepItems.isEmpty()) {
            return new ArrayList<>();
        }
        List<SkillStep> result = new ArrayList<>(stepItems.size());
        for (int i = 0; i < stepItems.size(); i++) {
            SkillUpdateRequest.StepItem item = stepItems.get(i);
            if (item == null) {
                continue;
            }
            if (item.getTitle() == null || item.getTitle().isBlank()) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 个步骤的标题不能为空");
            }
            String stepType = (item.getStepType() != null && !item.getStepType().isBlank())
                    ? item.getStepType().trim().toLowerCase(Locale.ROOT)
                    : "action";
            if (!VALID_STEP_TYPES.contains(stepType)) {
                throw new IllegalArgumentException("无效的步骤类型: " + item.getStepType());
            }

            SkillStep step = new SkillStep();
            step.setTitle(item.getTitle().trim());
            step.setDescription(item.getDescription());
            step.setStepType(stepType);
            step.setCodeTemplate(item.getCodeTemplate());
            step.setExpectedOutput(item.getExpectedOutput());
            step.setNotes(item.getNotes());
            result.add(step);
        }
        return result;
    }
}
