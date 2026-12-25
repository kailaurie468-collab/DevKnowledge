import { useState } from 'react'
import { FiCheck, FiEdit2, FiPlus, FiTrash2, FiX } from 'react-icons/fi'
import { STEP_TYPE_LABELS } from '@/types/skills'
import type { SkillStep, SkillSuggestion } from '@/types/api'
import { Badge, Button, Card } from '@/components/ui'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { SKILL_CATEGORY_LABELS } from './SkillCard'

export interface SkillSuggestionCardProps {
  suggestion: SkillSuggestion
  onAccept: (id: string) => Promise<void> | void
  onDismiss: (id: string) => Promise<void> | void
  onUpdate: (id: string, data: Partial<SkillSuggestion>) => Promise<void> | void
}

const STEP_TYPE_OPTIONS = Object.entries(STEP_TYPE_LABELS).map(([value, label]) => ({
  value,
  label,
}))

export function SkillSuggestionCard({
  suggestion,
  onAccept,
  onDismiss,
  onUpdate,
}: SkillSuggestionCardProps) {
  const initialSteps = Array.isArray(suggestion.suggestedSteps) ? suggestion.suggestedSteps : []

  const [editing, setEditing] = useState(false)
  const [busyAction, setBusyAction] = useState<'accept' | 'dismiss' | 'save' | null>(null)
  const [name, setName] = useState(suggestion.name)
  const [description, setDescription] = useState(suggestion.description || '')
  const [triggerDescription, setTriggerDescription] = useState(suggestion.triggerDescription || '')
  const [steps, setSteps] = useState(initialSteps)

  const catMeta = suggestion.category
    ? SKILL_CATEGORY_LABELS[suggestion.category] || {
        label: suggestion.category,
        variant: 'neutral' as const,
      }
    : null

  const handleSave = async () => {
    if (!name.trim()) return
    setBusyAction('save')
    try {
      await onUpdate(suggestion.id, {
        name: name.trim(),
        description: description.trim(),
        triggerDescription: triggerDescription.trim(),
        suggestedSteps: steps,
      })
      setEditing(false)
    } finally {
      setBusyAction(null)
    }
  }

  const startEditing = () => {
    setName(suggestion.name)
    setDescription(suggestion.description || '')
    setTriggerDescription(suggestion.triggerDescription || '')
    setSteps(Array.isArray(suggestion.suggestedSteps) ? suggestion.suggestedSteps : [])
    setEditing(true)
  }

  const handleCancel = () => {
    setName(suggestion.name)
    setDescription(suggestion.description || '')
    setTriggerDescription(suggestion.triggerDescription || '')
    setSteps(initialSteps)
    setEditing(false)
  }

  const handleAccept = async () => {
    setBusyAction('accept')
    try {
      await onAccept(suggestion.id)
    } finally {
      setBusyAction(null)
    }
  }

  const handleDismiss = async () => {
    setBusyAction('dismiss')
    try {
      await onDismiss(suggestion.id)
    } finally {
      setBusyAction(null)
    }
  }

  const updateStep = (index: number, field: keyof Omit<SkillStep, 'id'>, value: string) => {
    setSteps((prev) => prev.map((s, i) => (i === index ? { ...s, [field]: value } : s)))
  }

  const addStep = () => {
    setSteps((prev) => [
      ...prev,
      {
        title: '',
        description: '',
        stepType: 'action' as const,
        stepOrder: prev.length + 1,
      },
    ])
  }

  const removeStep = (index: number) => {
    setSteps((prev) =>
      prev.filter((_, i) => i !== index).map((s, i) => ({ ...s, stepOrder: i + 1 }))
    )
  }

  return (
    <Card padding="md" className="space-y-3.5">
      {editing ? (
        <div className="space-y-3.5">
          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1">
              名称
            </label>
            <input
              type="text"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full px-3 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1">
              描述
            </label>
            <textarea
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              rows={2}
              className="w-full px-3 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)] resize-none"
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1">
              触发条件
            </label>
            <input
              type="text"
              value={triggerDescription}
              onChange={(e) => setTriggerDescription(e.target.value)}
              className="w-full px-3 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
            />
          </div>

          <div className="space-y-2">
            <div className="flex items-center justify-between">
              <label className="text-xs font-medium text-[var(--text-secondary)]">建议步骤</label>
              <Button
                variant="ghost"
                size="sm"
                onClick={addStep}
                icon={<FiPlus className="w-3.5 h-3.5" />}
              >
                添加步骤
              </Button>
            </div>

            <div className="space-y-2">
              {steps.map((step, i) => (
                <div
                  key={i}
                  className="p-3 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-elevated)] space-y-2"
                >
                  <div className="flex items-center gap-2">
                    <span className="text-xs font-mono text-[var(--text-muted)] shrink-0">
                      #{i + 1}
                    </span>
                    <input
                      type="text"
                      value={step.title}
                      onChange={(e) => updateStep(i, 'title', e.target.value)}
                      placeholder="步骤标题"
                      className="flex-1 min-w-0 px-2.5 py-1 rounded-md border border-[var(--border-default)] bg-[var(--surface-card)] text-sm text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                    />
                    <div className="w-28 shrink-0">
                      <CustomSelect
                        value={step.stepType}
                        onChange={(val) => updateStep(i, 'stepType', val)}
                        options={STEP_TYPE_OPTIONS}
                      />
                    </div>
                    <button
                      type="button"
                      onClick={() => removeStep(i)}
                      aria-label="删除步骤"
                      className="p-1 rounded text-[var(--text-muted)] hover:text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] cursor-pointer"
                    >
                      <FiTrash2 className="w-3.5 h-3.5" />
                    </button>
                  </div>
                  <input
                    type="text"
                    value={step.description}
                    onChange={(e) => updateStep(i, 'description', e.target.value)}
                    placeholder="步骤描述"
                    className="w-full px-2.5 py-1 rounded-md border border-[var(--border-default)] bg-[var(--surface-card)] text-xs text-[var(--text-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                  />
                </div>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-end gap-2 pt-2 border-t border-[var(--border-subtle)]">
            <Button variant="secondary" size="sm" onClick={handleCancel}>
              取消
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={busyAction === 'save'}
              disabled={!name.trim()}
              onClick={handleSave}
            >
              保存修改
            </Button>
          </div>
        </div>
      ) : (
        <>
          <div className="flex items-start justify-between gap-3">
            <div className="space-y-1 min-w-0">
              <div className="flex items-center gap-2 flex-wrap">
                <h3 className="text-[15px] font-semibold text-[var(--text-primary)]">
                  {suggestion.name}
                </h3>
                {catMeta && <Badge variant={catMeta.variant}>{catMeta.label}</Badge>}
              </div>
              {suggestion.description && (
                <p className="text-sm text-[var(--text-secondary)] leading-relaxed">
                  {suggestion.description}
                </p>
              )}
            </div>
            <Badge variant="amber" className="shrink-0">
              实验性模板
            </Badge>
          </div>

          {suggestion.triggerDescription && (
            <p className="text-xs text-[var(--text-muted)]">
              触发条件：<span className="text-[var(--text-secondary)]">{suggestion.triggerDescription}</span>
            </p>
          )}

          {initialSteps.length > 0 && (
            <div className="space-y-1.5 rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-3">
              {initialSteps.map((step, i) => (
                <div key={i} className="flex items-start gap-2 text-xs leading-relaxed">
                  <span className="font-mono tabular-nums text-[var(--text-muted)] shrink-0 mt-0.5">
                    #{i + 1}
                  </span>
                  <Badge variant="neutral" className="shrink-0">
                    {STEP_TYPE_LABELS[step.stepType] || step.stepType}
                  </Badge>
                  <div className="min-w-0">
                    <span className="font-medium text-[var(--text-primary)]">{step.title}</span>
                    {step.description && (
                      <span className="text-[var(--text-secondary)]"> — {step.description}</span>
                    )}
                  </div>
                </div>
              ))}
            </div>
          )}

          {suggestion.sourceSummary && (
            <div className="px-3 py-2 rounded-lg bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
              <span className="font-medium text-[var(--text-primary)]">推荐依据：</span>
              {suggestion.sourceSummary}
            </div>
          )}

          <div className="flex items-center gap-2 pt-1 flex-wrap">
            <Button
              variant="primary"
              size="sm"
              loading={busyAction === 'accept'}
              disabled={busyAction !== null && busyAction !== 'accept'}
              onClick={handleAccept}
              icon={<FiCheck className="w-3.5 h-3.5" />}
            >
              采纳为 Skill
            </Button>
            <Button
              variant="secondary"
              size="sm"
              disabled={busyAction !== null}
              onClick={startEditing}
              icon={<FiEdit2 className="w-3.5 h-3.5" />}
            >
              编辑
            </Button>
            <Button
              variant="ghost"
              size="sm"
              loading={busyAction === 'dismiss'}
              disabled={busyAction !== null && busyAction !== 'dismiss'}
              onClick={handleDismiss}
              icon={<FiX className="w-3.5 h-3.5" />}
            >
              忽略
            </Button>
          </div>
        </>
      )}
    </Card>
  )
}
