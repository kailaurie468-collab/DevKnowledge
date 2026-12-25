import { useCallback, useEffect, useState } from 'react'
import {
  FiArrowDown,
  FiArrowUp,
  FiArrowUpRight,
  FiChevronDown,
  FiChevronRight,
  FiCode,
  FiDownload,
  FiPlus,
  FiSave,
  FiTrash2,
  FiX,
} from 'react-icons/fi'
import { SKILL_CATEGORIES, STEP_TYPE_LABELS } from '@/types/skills'
import type {
  CreateSkillRequest,
  Skill,
  SkillStep,
  SkillStepUpdate,
  SkillUpdateRequest,
} from '@/types/skills'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { Badge, Button, Card } from '@/components/ui'
import type { BadgeVariant } from '@/components/ui'
import { SKILL_CATEGORY_LABELS } from './SkillCard'

export interface SkillEditorProps {
  /** 'edit' 编辑已有 Skill；'create' 手工新建 Skill */
  mode?: 'edit' | 'create'
  skill?: Skill | null
  /** 拉取完整步骤详情时的加载态 */
  loading?: boolean
  onSaveEdit?: (id: string, data: SkillUpdateRequest) => Promise<void>
  onSaveCreate?: (data: CreateSkillRequest) => Promise<void>
  onCancel?: () => void
  onExport?: (id: string, name?: string) => void
  onDelete?: (skill: Skill) => void
  onUseInDemo?: (skill: Skill) => void
}

type EditStep = {
  localKey: string
  id?: string
  stepOrder: number
  title: string
  description: string
  stepType: SkillStep['stepType']
  codeTemplate: string
  expectedOutput: string
  notes: string
  expanded: boolean
}

const STEP_TYPE_BADGE: Record<string, BadgeVariant> = {
  action: 'accent',
  decision: 'amber',
  validation: 'sage',
  reference: 'slate',
}

const CATEGORY_OPTIONS = [
  { value: '', label: '未分类' },
  ...SKILL_CATEGORIES.map((cat) => ({
    value: cat,
    label: SKILL_CATEGORY_LABELS[cat]?.label ? `${SKILL_CATEGORY_LABELS[cat].label} (${cat})` : cat,
  })),
]

const STEP_TYPE_OPTIONS = Object.entries(STEP_TYPE_LABELS).map(([value, label]) => ({
  value,
  label,
}))

function createBlankStep(order: number, expanded = true): EditStep {
  return {
    localKey: `new-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
    stepOrder: order,
    title: '',
    description: '',
    stepType: 'action',
    codeTemplate: '',
    expectedOutput: '',
    notes: '',
    expanded,
  }
}

function toEditSteps(rawSteps?: SkillStep[]): EditStep[] {
  if (!Array.isArray(rawSteps) || rawSteps.length === 0) return []
  return [...rawSteps]
    .sort((a, b) => a.stepOrder - b.stepOrder)
    .map((s, idx) => ({
      localKey: s.id || `step-${idx}`,
      id: s.id || undefined,
      stepOrder: idx + 1,
      title: s.title || '',
      description: s.description || '',
      stepType: s.stepType || 'action',
      codeTemplate: s.codeTemplate || '',
      expectedOutput: s.expectedOutput || '',
      notes: s.notes || '',
      expanded: false,
    }))
}

/**
 * Skill 详情与在线编辑器组件（兼容查看步骤、在线编辑及弹窗新建）
 */
export function SkillEditor({
  mode = 'edit',
  skill,
  loading = false,
  onSaveEdit,
  onSaveCreate,
  onCancel,
  onExport,
  onDelete,
  onUseInDemo,
}: SkillEditorProps) {
  const isCreate = mode === 'create'

  const [name, setName] = useState(skill?.name || '')
  const [description, setDescription] = useState(skill?.description || '')
  const [category, setCategory] = useState(skill?.category || '')
  const [triggerDescription, setTriggerDescription] = useState(skill?.triggerDescription || '')
  const [steps, setSteps] = useState<EditStep[]>(() =>
    isCreate ? [createBlankStep(1, true)] : toEditSteps(skill?.steps)
  )
  const [saving, setSaving] = useState(false)

  // 当选中 Skill 或完整步骤异步加载返回时同步表单状态
  useEffect(() => {
    if (isCreate) return
    setName(skill?.name || '')
    setDescription(skill?.description || '')
    setCategory(skill?.category || '')
    setTriggerDescription(skill?.triggerDescription || '')
    setSteps(toEditSteps(skill?.steps))
  }, [isCreate, skill])

  const updateStep = useCallback(
    <K extends keyof EditStep>(index: number, field: K, value: EditStep[K]) => {
      setSteps((prev) => prev.map((s, i) => (i === index ? { ...s, [field]: value } : s)))
    },
    []
  )

  const addStep = useCallback(() => {
    setSteps((prev) => [...prev, createBlankStep(prev.length + 1, true)])
  }, [])

  const removeStep = useCallback((index: number) => {
    setSteps((prev) =>
      prev.filter((_, i) => i !== index).map((s, i) => ({ ...s, stepOrder: i + 1 }))
    )
  }, [])

  const moveStep = useCallback((index: number, direction: -1 | 1) => {
    setSteps((prev) => {
      const target = index + direction
      if (target < 0 || target >= prev.length) return prev
      const next = [...prev]
      const temp = next[index]
      next[index] = next[target]
      next[target] = temp
      return next.map((s, i) => ({ ...s, stepOrder: i + 1 }))
    })
  }, [])

  const toggleStepExpand = useCallback((index: number) => {
    setSteps((prev) =>
      prev.map((s, i) => (i === index ? { ...s, expanded: !s.expanded } : s))
    )
  }, [])

  const handleSave = async () => {
    const trimmedName = name.trim()
    if (!trimmedName) return

    const serializedSteps: SkillStepUpdate[] = steps
      .filter((s) => s.title.trim() || s.description.trim() || s.codeTemplate.trim())
      .map((s, i) => ({
        ...(s.id ? { id: s.id } : {}),
        stepOrder: i + 1,
        title: s.title.trim() || `步骤 ${i + 1}`,
        description: s.description.trim(),
        stepType: s.stepType,
        codeTemplate: s.codeTemplate.trim() || undefined,
        expectedOutput: s.expectedOutput.trim() || undefined,
        notes: s.notes.trim() || undefined,
      }))

    setSaving(true)
    try {
      if (isCreate && onSaveCreate) {
        await onSaveCreate({
          name: trimmedName,
          description: description.trim() || undefined,
          category: category || undefined,
          triggerDescription: triggerDescription.trim() || undefined,
          steps: serializedSteps,
        })
      } else if (!isCreate && skill && onSaveEdit) {
        await onSaveEdit(skill.id, {
          name: trimmedName,
          description: description.trim(),
          category: category || undefined,
          triggerDescription: triggerDescription.trim(),
          steps: serializedSteps,
        })
      }
    } finally {
      setSaving(false)
    }
  }

  return (
    <Card padding="none" className="overflow-hidden flex flex-col">
      {/* 头部操作栏 */}
      <div className="flex flex-wrap items-center justify-between gap-2 px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
        <div className="flex items-center gap-2 min-w-0">
          <h2 className="text-sm font-semibold text-[var(--text-primary)] truncate">
            {isCreate ? '新建 Skill 工作流' : skill?.name || '编辑 Skill'}
          </h2>
          {!isCreate && skill && (
            <Badge variant="neutral" pill>
              v{skill.version ?? 1}
            </Badge>
          )}
        </div>

        <div className="flex items-center gap-1.5 flex-wrap">
          {!isCreate && skill && onUseInDemo && (
            <Button
              variant="primary"
              size="sm"
              onClick={() => onUseInDemo(skill)}
            >
              <span>在 Demo 中使用</span>
              <FiArrowUpRight className="w-3.5 h-3.5" />
            </Button>
          )}

          {!isCreate && skill && onExport && (
            <Button
              variant="secondary"
              size="sm"
              onClick={() => onExport(skill.id, skill.name)}
              icon={<FiDownload className="w-3.5 h-3.5" />}
            >
              导出 .md
            </Button>
          )}

          {!isCreate && skill && onDelete && (
            <Button
              variant="ghost"
              size="sm"
              onClick={() => onDelete(skill)}
              className="hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)]"
              icon={<FiTrash2 className="w-3.5 h-3.5" />}
            >
              删除
            </Button>
          )}

          {onCancel && (
            <button
              type="button"
              onClick={onCancel}
              aria-label="关闭编辑器"
              className="p-1.5 rounded-md text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
            >
              <FiX className="w-4 h-4" />
            </button>
          )}
        </div>
      </div>

      {/* 主体表单 */}
      <div className="p-5 space-y-5 overflow-y-auto max-h-[72vh]">
        {loading ? (
          <div className="py-10 space-y-3 animate-pulse">
            <div className="h-4 w-1/3 rounded bg-[var(--surface-subtle)]" />
            <div className="h-9 w-full rounded-lg bg-[var(--surface-subtle)]" />
            <div className="h-20 w-full rounded-lg bg-[var(--surface-subtle)]" />
            <div className="h-24 w-full rounded-lg bg-[var(--surface-subtle)]" />
          </div>
        ) : (
          <>
            {/* 基本信息 */}
            <div className="space-y-3.5">
              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  名称 <span className="text-[var(--accent-danger)]">*</span>
                </label>
                <input
                  type="text"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder="例如：React 表单组件标准开发流程"
                  className="w-full px-3 py-2 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 transition-all"
                />
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div>
                  <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                    分类
                  </label>
                  <CustomSelect
                    value={category}
                    onChange={setCategory}
                    placeholder="选择分类"
                    options={CATEGORY_OPTIONS}
                  />
                </div>
                <div>
                  <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                    触发条件
                  </label>
                  <input
                    type="text"
                    value={triggerDescription}
                    onChange={(e) => setTriggerDescription(e.target.value)}
                    placeholder="例如：需要编写新业务表单时"
                    className="w-full px-3 py-2 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 transition-all"
                  />
                </div>
              </div>

              <div>
                <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
                  描述
                </label>
                <textarea
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                  rows={2}
                  placeholder="简要说明该 Skill 解决什么问题、产出什么标准结果…"
                  className="w-full px-3 py-2 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 resize-none leading-relaxed transition-all"
                />
              </div>
            </div>

            {/* 步骤编排 */}
            <div className="space-y-2.5 pt-1">
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <span className="text-xs font-semibold text-[var(--text-primary)]">
                    执行步骤
                  </span>
                  <Badge variant="neutral" pill>
                    {steps.length}
                  </Badge>
                </div>
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={addStep}
                  icon={<FiPlus className="w-3.5 h-3.5" />}
                >
                  添加步骤
                </Button>
              </div>

              {steps.length === 0 ? (
                <div className="rounded-xl border border-dashed border-[var(--border-default)] bg-[var(--surface-elevated)] py-6 text-center space-y-2">
                  <p className="text-xs text-[var(--text-muted)]">
                    尚未定义具体步骤，添加步骤后挂载到 Demo 时将按顺序约束 AI 输出。
                  </p>
                  <Button
                    variant="ghost"
                    size="sm"
                    onClick={addStep}
                    icon={<FiPlus className="w-3.5 h-3.5" />}
                  >
                    添加第 1 个步骤
                  </Button>
                </div>
              ) : (
                <div className="space-y-2.5">
                  {steps.map((step, i) => (
                    <div
                      key={step.localKey}
                      className="rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] overflow-hidden transition-colors"
                    >
                      {/* 步骤头（可展开/收起编辑） */}
                      <div className="flex items-center gap-2 px-3.5 py-2.5">
                        <button
                          type="button"
                          onClick={() => toggleStepExpand(i)}
                          className="flex-1 min-w-0 flex items-center gap-2 text-left cursor-pointer"
                        >
                          {step.expanded ? (
                            <FiChevronDown className="w-3.5 h-3.5 text-[var(--text-muted)] shrink-0" />
                          ) : (
                            <FiChevronRight className="w-3.5 h-3.5 text-[var(--text-muted)] shrink-0" />
                          )}
                          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)] shrink-0">
                            #{step.stepOrder}
                          </span>
                          <Badge variant={STEP_TYPE_BADGE[step.stepType] || 'neutral'}>
                            {STEP_TYPE_LABELS[step.stepType] || step.stepType}
                          </Badge>
                          <span className="text-[13.5px] font-medium text-[var(--text-primary)] truncate">
                            {step.title || '（未命名步骤）'}
                          </span>
                          {step.codeTemplate && !step.expanded && (
                            <span
                              title="包含代码模板"
                              className="inline-flex items-center text-[var(--text-muted)] shrink-0"
                            >
                              <FiCode className="w-3 h-3" />
                            </span>
                          )}
                        </button>

                        <div className="flex items-center gap-0.5 shrink-0">
                          <button
                            type="button"
                            disabled={i === 0}
                            onClick={() => moveStep(i, -1)}
                            title="上移"
                            aria-label="上移步骤"
                            className="p-1 rounded text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] disabled:opacity-30 cursor-pointer"
                          >
                            <FiArrowUp className="w-3.5 h-3.5" />
                          </button>
                          <button
                            type="button"
                            disabled={i === steps.length - 1}
                            onClick={() => moveStep(i, 1)}
                            title="下移"
                            aria-label="下移步骤"
                            className="p-1 rounded text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] disabled:opacity-30 cursor-pointer"
                          >
                            <FiArrowDown className="w-3.5 h-3.5" />
                          </button>
                          <button
                            type="button"
                            onClick={() => removeStep(i)}
                            title="删除步骤"
                            aria-label="删除步骤"
                            className="p-1 rounded text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] cursor-pointer"
                          >
                            <FiTrash2 className="w-3.5 h-3.5" />
                          </button>
                        </div>
                      </div>

                      {/* 折叠态下也展示精简描述与代码预览，方便直接阅读完整步骤 */}
                      {!step.expanded && (step.description || step.codeTemplate || step.expectedOutput) && (
                        <div
                          onClick={() => toggleStepExpand(i)}
                          className="px-3.5 pb-3 pt-0.5 pl-9 space-y-1.5 cursor-pointer"
                        >
                          {step.description && (
                            <p className="text-xs text-[var(--text-secondary)] leading-relaxed whitespace-pre-wrap">
                              {step.description}
                            </p>
                          )}
                          {step.codeTemplate && (
                            <pre className="p-2.5 rounded-lg bg-[var(--surface-code)] border border-[var(--border-subtle)] text-[11.5px] font-mono text-[var(--text-primary)] overflow-x-auto max-h-32 whitespace-pre">
                              {step.codeTemplate}
                            </pre>
                          )}
                          {step.expectedOutput && (
                            <p className="text-[11.5px] text-[var(--text-muted)]">
                              预期输出：{step.expectedOutput}
                            </p>
                          )}
                        </div>
                      )}

                      {/* 展开态完整表单编辑 */}
                      {step.expanded && (
                        <div className="px-3.5 py-3.5 border-t border-[var(--border-subtle)] bg-[var(--surface-card)] space-y-2.5">
                          <div className="grid grid-cols-1 sm:grid-cols-[minmax(0,1fr)_140px] gap-2">
                            <input
                              type="text"
                              value={step.title}
                              onChange={(e) => updateStep(i, 'title', e.target.value)}
                              placeholder="步骤标题"
                              className="px-2.5 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                            />
                            <CustomSelect
                              value={step.stepType}
                              onChange={(val) =>
                                updateStep(i, 'stepType', val as SkillStep['stepType'])
                              }
                              options={STEP_TYPE_OPTIONS}
                            />
                          </div>

                          <textarea
                            value={step.description}
                            onChange={(e) => updateStep(i, 'description', e.target.value)}
                            placeholder="步骤说明与执行要求"
                            rows={2}
                            className="w-full px-2.5 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] resize-y leading-relaxed"
                          />

                          <textarea
                            value={step.codeTemplate}
                            onChange={(e) => updateStep(i, 'codeTemplate', e.target.value)}
                            placeholder="代码模板 / 命令片段（可选）"
                            rows={3}
                            className="w-full px-2.5 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-code)] text-xs font-mono text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] resize-y leading-relaxed"
                          />

                          <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                            <input
                              type="text"
                              value={step.expectedOutput}
                              onChange={(e) => updateStep(i, 'expectedOutput', e.target.value)}
                              placeholder="预期输出（可选）"
                              className="px-2.5 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                            />
                            <input
                              type="text"
                              value={step.notes}
                              onChange={(e) => updateStep(i, 'notes', e.target.value)}
                              placeholder="注意事项 / 补充说明（可选）"
                              className="px-2.5 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)]"
                            />
                          </div>
                        </div>
                      )}
                    </div>
                  ))}
                </div>
              )}
            </div>
          </>
        )}
      </div>

      {/* 底部保存栏 */}
      <div className="flex items-center justify-between gap-3 px-5 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
        <span className="text-[11px] text-[var(--text-muted)]">
          点击任意步骤可展开修改代码模板与说明
        </span>
        <div className="flex items-center gap-2">
          {onCancel && (
            <Button variant="secondary" size="sm" disabled={saving} onClick={onCancel}>
              取消
            </Button>
          )}
          <Button
            variant="primary"
            size="sm"
            loading={saving}
            disabled={loading || !name.trim()}
            onClick={handleSave}
            icon={<FiSave className="w-3.5 h-3.5" />}
          >
            {isCreate ? '创建 Skill' : '保存更改'}
          </Button>
        </div>
      </div>
    </Card>
  )
}
