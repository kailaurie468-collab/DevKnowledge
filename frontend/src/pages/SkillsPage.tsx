import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { useLocation, useNavigate } from 'react-router-dom'
import {
  FiAlertTriangle,
  FiArrowUpRight,
  FiCheckCircle,
  FiCompass,
  FiCopy,
  FiCpu,
  FiLayers,
  FiPlus,
  FiRefreshCw,
  FiSearch,
  FiSquare,
  FiX,
} from 'react-icons/fi'
import { skillsApi } from '@/api/skills'
import { useLocalSSE } from '@/hooks/useSSE'
import { useAuthStore } from '@/stores/authStore'
import { useNotify } from '@/stores/notify'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { SkillCard, SKILL_CATEGORY_LABELS } from '@/components/skills/SkillCard'
import { SkillEditor } from '@/components/skills/SkillEditor'
import { SkillSuggestionCard } from '@/components/skills/SkillSuggestionCard'
import {
  Badge,
  Button,
  Card,
  ConfirmDialog,
} from '@/components/ui'
import { MarkdownView } from '@/components/ui/MarkdownView'
import { SKILL_CATEGORIES } from '@/types/skills'
import type {
  CreateSkillRequest,
  Skill,
  SkillSuggestion,
  SkillUpdateRequest,
} from '@/types/skills'

type SkillsTab = 'mine' | 'extract' | 'suggested'

const SKILL_EXTRACT_DRAFT_KEY = 'devknowledge.skills.extractDraft'

function readSkillExtractDraft(): string {
  try {
    return sessionStorage.getItem(SKILL_EXTRACT_DRAFT_KEY) || ''
  } catch {
    return ''
  }
}

const EXTRACT_CATEGORY_OPTIONS = [
  { value: '', label: '自动推断分类' },
  ...SKILL_CATEGORIES.map((cat) => ({
    value: cat,
    label: SKILL_CATEGORY_LABELS[cat]?.label ? `${SKILL_CATEGORY_LABELS[cat].label} (${cat})` : cat,
  })),
]

/** 容错解析后端 event: saved 下发的 Skill ID */
function extractSavedSkillId(raw: string): string | null {
  const trimmed = raw.trim()
  if (!trimmed) return null
  try {
    const parsed: unknown = JSON.parse(trimmed)
    if (parsed && typeof parsed === 'object') {
      const rec = parsed as Record<string, unknown>
      if (typeof rec.skillId === 'string' && rec.skillId.trim()) return rec.skillId.trim()
      if (typeof rec.id === 'string' && rec.id.trim()) return rec.id.trim()
    }
    if (typeof parsed === 'string' && parsed.trim()) return parsed.trim()
  } catch {
    // 非 JSON 时若形似 UUID 直接返回
    if (/^[0-9a-f-]{32,36}$/i.test(trimmed)) return trimmed
  }
  return null
}

export function SkillsPage() {
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const { notify } = useNotify()
  const navigate = useNavigate()
  const location = useLocation()
  const loginReturnFrom = location.pathname + location.search

  const [tab, setTab] = useState<SkillsTab>('mine')

  // 「我的 Skills」列表与详情编辑
  const [skills, setSkills] = useState<Skill[]>([])
  const [skillsLoading, setSkillsLoading] = useState(false)
  const [selectedSkill, setSelectedSkill] = useState<Skill | null>(null)
  const [detailLoading, setDetailLoading] = useState(false)
  const [searchKeyword, setSearchKeyword] = useState('')
  const [categoryFilter, setCategoryFilter] = useState<string>('all')

  // 手工新建弹窗 & 删除确认弹窗
  const [createModalOpen, setCreateModalOpen] = useState(false)
  const [deleteTarget, setDeleteTarget] = useState<Skill | null>(null)
  const [deleting, setDeleting] = useState(false)

  // 「AI 提取」隔离流（严格使用 useLocalSSE，不干扰 DemoPage）
  const [description, setDescription] = useState<string>(() => readSkillExtractDraft())
  const [extractCategory, setExtractCategory] = useState('')
  const [savedSkillId, setSavedSkillId] = useState<string | null>(null)
  const [extractWarning, setExtractWarning] = useState<string | null>(null)
  const [copiedExtract, setCopiedExtract] = useState(false)
  const savedHandledRef = useRef(false)
  const selectedSkillIdRef = useRef<string | null>(null)
  const { isStreaming, output, stream, cancel, reset } = useLocalSSE()

  // 「智能推荐」状态
  const [suggestions, setSuggestions] = useState<SkillSuggestion[]>([])
  const [refreshing, setRefreshing] = useState(false)

  const loadSkills = useCallback(async () => {
    if (!isAuthenticated) {
      setSkills([])
      setSelectedSkill(null)
      return []
    }
    setSkillsLoading(true)
    try {
      const list = await skillsApi.getSkills({ page: 1, size: 100 })
      const normalized = list || []
      setSkills(normalized)
      return normalized
    } catch (err) {
      notify(err instanceof Error ? err.message : '加载 Skills 失败', 'error')
      return []
    } finally {
      setSkillsLoading(false)
    }
  }, [isAuthenticated, notify])

  const loadSuggestions = useCallback(async () => {
    if (!isAuthenticated) {
      setSuggestions([])
      return
    }
    try {
      const data = await skillsApi.getSuggestions()
      setSuggestions(data || [])
    } catch (err) {
      console.error('加载推荐失败:', err)
    }
  }, [isAuthenticated])

  useEffect(() => {
    loadSkills()
    loadSuggestions()
  }, [loadSkills, loadSuggestions])

  // Esc 关闭新建 Skill 弹窗
  useEffect(() => {
    if (!createModalOpen) return
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setCreateModalOpen(false)
    }
    window.addEventListener('keydown', handleKey)
    return () => window.removeEventListener('keydown', handleKey)
  }, [createModalOpen])

  // 选中卡片时拉取完整 Skill（确保 steps 完整加载，避免空指针与并发竞态）
  const handleSelectSkill = useCallback(
    async (skill: Skill) => {
      selectedSkillIdRef.current = skill.id
      setSelectedSkill(skill)
      setDetailLoading(true)
      try {
        const detail = await skillsApi.getSkill(skill.id)
        if (selectedSkillIdRef.current !== skill.id) return
        if (detail) {
          const safeDetail: Skill = {
            ...detail,
            steps: Array.isArray(detail.steps) ? detail.steps : [],
          }
          setSelectedSkill(safeDetail)
          setSkills((prev) => prev.map((s) => (s.id === safeDetail.id ? safeDetail : s)))
        }
      } catch (err) {
        if (selectedSkillIdRef.current !== skill.id) return
        notify(err instanceof Error ? err.message : '加载 Skill 详情失败', 'error')
      } finally {
        if (selectedSkillIdRef.current === skill.id) {
          setDetailLoading(false)
        }
      }
    },
    [notify]
  )

  // 跳转到 Demo 工作台并挂载此 Skill
  const handleUseInDemo = useCallback(
    (skill: Pick<Skill, 'id' | 'name'>) => {
      navigate(`/demos?skillId=${encodeURIComponent(skill.id)}`, {
        state: { skillId: skill.id, skillName: skill.name },
      })
    },
    [navigate]
  )

  // 手工新建 Skill（POST /api/skills）
  const handleCreateSkill = async (data: CreateSkillRequest) => {
    try {
      const created = await skillsApi.createSkill(data)
      const safeCreated: Skill = {
        ...created,
        steps: Array.isArray(created.steps) ? created.steps : [],
      }
      setSkills((prev) => [safeCreated, ...prev])
      setSelectedSkill(safeCreated)
      setCreateModalOpen(false)
      setTab('mine')
      notify(`已创建 Skill「${safeCreated.name}」`, 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建 Skill 失败', 'error')
      throw err
    }
  }

  // 在线保存编辑（PUT /api/skills/{id}）
  const handleUpdateSkill = async (id: string, data: SkillUpdateRequest) => {
    try {
      const updated = await skillsApi.updateSkill(id, data)
      const safeUpdated: Skill = {
        ...updated,
        steps: Array.isArray(updated.steps) ? updated.steps : [],
      }
      setSkills((prev) => prev.map((s) => (s.id === id ? safeUpdated : s)))
      setSelectedSkill(safeUpdated)
      notify('Skill 已保存', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存失败', 'error')
      throw err
    }
  }

  // 确认删除 Skill（走 ConfirmDialog）
  const handleConfirmDelete = async () => {
    if (!deleteTarget) return
    setDeleting(true)
    try {
      await skillsApi.deleteSkill(deleteTarget.id)
      setSkills((prev) => prev.filter((s) => s.id !== deleteTarget.id))
      if (selectedSkill?.id === deleteTarget.id) {
        setSelectedSkill(null)
      }
      setDeleteTarget(null)
      notify('Skill 已删除', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '删除失败', 'error')
    } finally {
      setDeleting(false)
    }
  }

  // 导出为 .md（通过 POST /api/skills/{id}/export 并在前端 Blob 下载，无 query token 泄露）
  const handleExport = async (id: string, name?: string) => {
    try {
      const res = await skillsApi.exportSkill(id)
      const blob = new Blob([res.content], { type: 'text/markdown;charset=utf-8' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      const safeFileName = (name || `skill-${id}`).replace(/[\\/:*?"<>|]+/g, '-').trim()
      a.href = url
      a.download = `${safeFileName || 'skill'}.md`
      a.click()
      URL.revokeObjectURL(url)
      notify('已导出 Markdown 文件', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '导出失败', 'error')
    }
  }

  // AI 流式提取 Skill（监听 saved / warning / error / done）
  const handleExtract = async () => {
    if (!description.trim() || isStreaming) return
    if (!isAuthenticated) {
      try {
        sessionStorage.setItem(SKILL_EXTRACT_DRAFT_KEY, description)
      } catch {
        // 忽略存储异常
      }
      notify('请先登录后再提取 Skill，当前描述已为你保留', 'info')
      return
    }
    try {
      sessionStorage.removeItem(SKILL_EXTRACT_DRAFT_KEY)
    } catch {
      // 忽略存储异常
    }
    reset()
    setSavedSkillId(null)
    setExtractWarning(null)
    savedHandledRef.current = false

    try {
      await stream(
        (signal) =>
          skillsApi.extract({
            description: description.trim(),
            category: extractCategory || undefined,
          })(signal),
        {
          onChunk: (chunk) => {
            if (chunk.event === 'saved') {
              savedHandledRef.current = true
              const newId = extractSavedSkillId(chunk.data)
              if (newId) setSavedSkillId(newId)
              if (isAuthenticated) {
                loadSkills()
              }
              notify('工作流已提取并自动保存到「我的 Skills」', 'success')
            } else if (chunk.event === 'warning') {
              setExtractWarning(chunk.data)
              notify(chunk.data, 'warning')
            } else if (chunk.event === 'error' || chunk.data.startsWith('[ERROR]')) {
              notify(chunk.data.replace(/^\[ERROR\]/, '').trim() || '提取失败', 'error')
            }
          },
          onDone: () => {
            if (isAuthenticated && !savedHandledRef.current) {
              loadSkills()
            }
          },
        }
      )
    } catch (err) {
      notify(err instanceof Error ? err.message : '提取失败，请检查 AI 配置', 'error')
    }
  }

  const handleOpenSavedSkill = async () => {
    if (!savedSkillId) {
      setTab('mine')
      return
    }
    setTab('mine')
    const existing = skills.find((s) => s.id === savedSkillId)
    if (existing) {
      await handleSelectSkill(existing)
      return
    }
    try {
      const detail = await skillsApi.getSkill(savedSkillId)
      if (detail) {
        const safeDetail: Skill = {
          ...detail,
          steps: Array.isArray(detail.steps) ? detail.steps : [],
        }
        setSkills((prev) =>
          prev.some((s) => s.id === safeDetail.id) ? prev : [safeDetail, ...prev]
        )
        setSelectedSkill(safeDetail)
      }
    } catch {
      await loadSkills()
    }
  }

  // 智能推荐操作
  const handleRefreshSuggestions = async () => {
    if (!isAuthenticated) {
      navigate('/login', { state: { from: loginReturnFrom } })
      return
    }
    setRefreshing(true)
    try {
      await skillsApi.refreshSuggestions()
      await loadSuggestions()
      notify('推荐列表已刷新', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '刷新推荐失败', 'error')
    } finally {
      setRefreshing(false)
    }
  }

  const handleAcceptSuggestion = async (id: string) => {
    if (!isAuthenticated) {
      navigate('/login', { state: { from: loginReturnFrom } })
      return
    }
    try {
      const skill = await skillsApi.acceptSuggestion(id)
      const safeSkill: Skill = {
        ...skill,
        steps: Array.isArray(skill.steps) ? skill.steps : [],
      }
      setSkills((prev) => [safeSkill, ...prev])
      setSuggestions((prev) => prev.filter((s) => s.id !== id))
      setSelectedSkill(safeSkill)
      notify(`已采纳为 Skill「${safeSkill.name}」`, 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '采纳失败', 'error')
    }
  }

  const handleDismissSuggestion = async (id: string) => {
    if (!isAuthenticated) {
      navigate('/login', { state: { from: loginReturnFrom } })
      return
    }
    try {
      await skillsApi.dismissSuggestion(id)
      setSuggestions((prev) => prev.filter((s) => s.id !== id))
      notify('已忽略该条推荐', 'info')
    } catch (err) {
      notify(err instanceof Error ? err.message : '忽略失败', 'error')
    }
  }

  const handleUpdateSuggestion = async (id: string, data: Partial<SkillSuggestion>) => {
    if (!isAuthenticated) {
      navigate('/login', { state: { from: loginReturnFrom } })
      return
    }
    try {
      const updated = await skillsApi.updateSuggestion(id, data)
      setSuggestions((prev) => prev.map((s) => (s.id === id ? updated : s)))
      notify('推荐内容已更新', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '更新失败', 'error')
    }
  }

  // 过滤「我的 Skills」
  const filteredSkills = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase()
    return skills.filter((s) => {
      if (categoryFilter !== 'all' && s.category !== categoryFilter) return false
      if (!kw) return true
      return (
        s.name.toLowerCase().includes(kw) ||
        (s.description || '').toLowerCase().includes(kw) ||
        (s.triggerDescription || '').toLowerCase().includes(kw)
      )
    })
  }, [categoryFilter, searchKeyword, skills])

  const pendingSuggestions = useMemo(
    () => suggestions.filter((s) => s.status === 'pending'),
    [suggestions]
  )

  return (
    <div className="max-w-[1360px] mx-auto space-y-6 animate-editorial-in">
      {/* 顶部标题与「新建 Skill」主按钮 */}
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <h1 className="font-editorial text-2xl font-semibold tracking-[-0.02em] text-[var(--text-primary)]">
            Skills 工作流
          </h1>
          <p className="mt-0.5 text-sm text-[var(--text-secondary)]">
            将高频工程步骤沉淀为可复用模板，在线编排步骤并一键挂载到 Demo 工作台。
          </p>
        </div>

        <Button
          variant="primary"
          size="md"
          icon={<FiPlus className="w-4 h-4" />}
          onClick={() => {
            if (!isAuthenticated) {
              notify('请先登录后再创建 Skill', 'info')
              navigate('/login', { state: { from: loginReturnFrom } })
              return
            }
            setCreateModalOpen(true)
          }}
        >
          新建 Skill
        </Button>
      </div>

      {/* 温暖纸感标签页：「我的 Skills」「AI 提取」「智能推荐」 */}
      <div className="border-b border-[var(--border-subtle)] flex items-center gap-1 overflow-x-auto">
        {(
          [
            {
              key: 'mine' as const,
              label: '我的 Skills',
              icon: FiLayers,
              count: isAuthenticated ? skills.length : null,
            },
            {
              key: 'extract' as const,
              label: 'AI 提取',
              icon: FiCpu,
              count: null,
            },
            {
              key: 'suggested' as const,
              label: '智能推荐',
              icon: FiCompass,
              count: pendingSuggestions.length > 0 ? pendingSuggestions.length : null,
            },
          ] as const
        ).map((item) => {
          const Icon = item.icon
          const active = tab === item.key
          return (
            <button
              key={item.key}
              type="button"
              onClick={() => setTab(item.key)}
              className={`relative px-4 py-2.5 inline-flex items-center gap-2 text-sm font-medium whitespace-nowrap transition-colors cursor-pointer ${
                active
                  ? 'text-[var(--text-primary)]'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
              }`}
            >
              <Icon className="w-4 h-4 shrink-0" />
              <span>{item.label}</span>
              {item.count !== null && (
                <Badge variant={active ? 'accent' : 'neutral'} pill>
                  {item.count}
                </Badge>
              )}
              {active && (
                <span className="absolute inset-x-2 bottom-0 h-[2px] rounded-full bg-[var(--accent-primary)]" />
              )}
            </button>
          )
        })}
      </div>

      {/* ================= Tab 1: 我的 Skills ================= */}
      {tab === 'mine' && (
        <>
          {!isAuthenticated ? (
            <Card padding="lg" className="max-w-lg mx-auto text-center space-y-3">
              <div className="w-11 h-11 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center mx-auto">
                <FiLayers className="w-5 h-5" />
              </div>
              <h2 className="text-base font-semibold text-[var(--text-primary)]">
                登录后管理你的个人 Skills
              </h2>
              <p className="text-sm text-[var(--text-secondary)]">
                你可以手动编排工程步骤或使用 AI 提取工作流，并在 Demo 生成时随时挂载复用。
              </p>
              <div className="pt-1">
                <Button
                  variant="primary"
                  size="md"
                  onClick={() => navigate('/login', { state: { from: loginReturnFrom } })}
                >
                  前往登录
                </Button>
              </div>
            </Card>
          ) : (
            <div className="grid grid-cols-1 lg:grid-cols-[minmax(320px,39%)_minmax(0,1fr)] gap-6 items-start">
              {/* 左侧：筛选栏 + SkillCard 列表 */}
              <div className="space-y-3.5 min-w-0">
                <div className="relative">
                  <FiSearch className="w-4 h-4 text-[var(--text-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
                  <input
                    type="text"
                    value={searchKeyword}
                    onChange={(e) => setSearchKeyword(e.target.value)}
                    placeholder="搜索 Skill 名称、描述或触发条件…"
                    className="w-full pl-9 pr-8 py-2 rounded-xl border border-[var(--border-default)] bg-[var(--surface-card)] text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
                  />
                  {searchKeyword && (
                    <button
                      type="button"
                      onClick={() => setSearchKeyword('')}
                      aria-label="清空搜索"
                      className="absolute right-2.5 top-1/2 -translate-y-1/2 text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
                    >
                      <FiX className="w-4 h-4" />
                    </button>
                  )}
                </div>

                {/* 分类胶囊筛选 */}
                <div className="flex items-center gap-1.5 flex-wrap">
                  <button
                    type="button"
                    onClick={() => setCategoryFilter('all')}
                    className={`px-2.5 py-1 rounded-md text-xs font-medium transition-colors cursor-pointer ${
                      categoryFilter === 'all'
                        ? 'bg-[var(--surface-active)] text-[var(--text-primary)]'
                        : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)]'
                    }`}
                  >
                    全部 ({skills.length})
                  </button>
                  {SKILL_CATEGORIES.map((cat) => {
                    const count = skills.filter((s) => s.category === cat).length
                    const active = categoryFilter === cat
                    return (
                      <button
                        key={cat}
                        type="button"
                        onClick={() => setCategoryFilter(cat)}
                        className={`px-2.5 py-1 rounded-md text-xs font-medium transition-colors cursor-pointer ${
                          active
                            ? 'bg-[var(--surface-active)] text-[var(--text-primary)]'
                            : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)]'
                        }`}
                      >
                        {SKILL_CATEGORY_LABELS[cat]?.label || cat}
                        {count > 0 && (
                          <span className="ml-1 text-[var(--text-muted)] tabular-nums">
                            {count}
                          </span>
                        )}
                      </button>
                    )
                  })}
                </div>

                {/* 卡片列表 */}
                {skillsLoading ? (
                  <div className="space-y-3">
                    {[1, 2, 3].map((idx) => (
                      <Card key={idx} padding="md" className="animate-pulse space-y-2.5">
                        <div className="h-4 w-1/2 rounded bg-[var(--surface-subtle)]" />
                        <div className="h-3 w-full rounded bg-[var(--surface-subtle)]" />
                        <div className="h-3 w-2/3 rounded bg-[var(--surface-subtle)]" />
                      </Card>
                    ))}
                  </div>
                ) : filteredSkills.length > 0 ? (
                  <div className="space-y-3">
                    {filteredSkills.map((skill) => (
                      <SkillCard
                        key={skill.id}
                        skill={skill}
                        selected={selectedSkill?.id === skill.id}
                        onSelect={handleSelectSkill}
                        onUseInDemo={handleUseInDemo}
                        onExport={handleExport}
                        onDelete={setDeleteTarget}
                      />
                    ))}
                  </div>
                ) : (
                  <Card padding="lg" className="text-center space-y-3">
                    <p className="text-sm font-medium text-[var(--text-primary)]">
                      {skills.length === 0 ? '还没有任何 Skill' : '没有匹配的 Skill'}
                    </p>
                    <p className="text-xs text-[var(--text-muted)] leading-relaxed">
                      {skills.length === 0
                        ? '点击右上角「新建 Skill」手工编写，或切到「AI 提取」让模型帮你整理步骤。'
                        : '试试清空搜索词或切换分类筛选。'}
                    </p>
                    {skills.length === 0 && (
                      <div className="flex items-center justify-center gap-2 pt-1">
                        <Button
                          variant="primary"
                          size="sm"
                          onClick={() => setCreateModalOpen(true)}
                          icon={<FiPlus className="w-3.5 h-3.5" />}
                        >
                          新建 Skill
                        </Button>
                        <Button
                          variant="secondary"
                          size="sm"
                          onClick={() => setTab('extract')}
                          icon={<FiCpu className="w-3.5 h-3.5" />}
                        >
                          去 AI 提取
                        </Button>
                      </div>
                    )}
                  </Card>
                )}
              </div>

              {/* 右侧：在线详情与步骤编辑器 */}
              <div className="min-w-0 lg:sticky lg:top-0">
                {selectedSkill ? (
                  <SkillEditor
                    key={selectedSkill.id}
                    mode="edit"
                    skill={selectedSkill}
                    loading={detailLoading}
                    onSaveEdit={handleUpdateSkill}
                    onCancel={() => setSelectedSkill(null)}
                    onExport={handleExport}
                    onDelete={setDeleteTarget}
                    onUseInDemo={handleUseInDemo}
                  />
                ) : (
                  <Card padding="lg" className="min-h-[380px] flex flex-col items-center justify-center text-center space-y-4">
                    <div className="w-12 h-12 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center">
                      <FiLayers className="w-5 h-5" />
                    </div>
                    <div className="space-y-1.5 max-w-sm">
                      <h2 className="font-editorial text-lg font-medium text-[var(--text-primary)]">
                        选择左侧 Skill 查看并编排步骤
                      </h2>
                      <p className="text-sm text-[var(--text-secondary)] leading-relaxed">
                        支持在线修改名称、触发条件、逐步代码模板与预期输出，并可一键挂载至 Demo 工作台指导代码生成。
                      </p>
                    </div>
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => setCreateModalOpen(true)}
                      icon={<FiPlus className="w-3.5 h-3.5" />}
                    >
                      手工新建一个 Skill
                    </Button>
                  </Card>
                )}
              </div>
            </div>
          )}
        </>
      )}

      {/* ================= Tab 2: AI 提取（严格使用 useLocalSSE 隔离） ================= */}
      {tab === 'extract' && (
        <div className="max-w-[820px] space-y-5">
          <Card padding="md" className="space-y-4">
            <div>
              <h2 className="text-base font-semibold text-[var(--text-primary)]">
                从自然语言描述中提取标准 Skill
              </h2>
              <p className="mt-1 text-xs text-[var(--text-secondary)] leading-relaxed">
                描述你反复执行的一类研发流程，AI 会将其拆解为可复用的结构化步骤并自动保存到「我的 Skills」（与 Demo 生成流完全隔离）。
              </p>
            </div>

            {!isAuthenticated && (
              <div className="flex flex-wrap items-center justify-between gap-3 px-3.5 py-2.5 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)]">
                <span>
                  提取并保存 Skill 需先登录；你在此填写的描述会自动保留，登录后直接返回继续。
                </span>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    try {
                      if (description.trim()) {
                        sessionStorage.setItem(SKILL_EXTRACT_DRAFT_KEY, description)
                      }
                    } catch {
                      // 忽略存储异常
                    }
                    navigate('/login', { state: { from: loginReturnFrom } })
                  }}
                >
                  前往登录
                </Button>
              </div>
            )}

            <textarea
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              rows={4}
              placeholder="例如：新建 React 业务组件的标准流程——先定义 Props 接口与错误边界，再编写组件实现与 Tailwind 暖色样式，最后补齐 Vitest 单元测试与导出索引…"
              className="w-full px-3.5 py-2.5 rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none focus:border-[var(--accent-primary)] focus:ring-2 focus:ring-[var(--accent-primary)]/15 resize-y leading-relaxed transition-all"
            />

            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="w-48">
                <CustomSelect
                  value={extractCategory}
                  onChange={setExtractCategory}
                  placeholder="自动推断分类"
                  options={EXTRACT_CATEGORY_OPTIONS}
                />
              </div>

              <div className="flex items-center gap-2">
                {isStreaming ? (
                  <Button
                    variant="secondary"
                    size="md"
                    onClick={() => {
                      cancel()
                      notify('已停止 Skill 提取', 'info')
                    }}
                    icon={<FiSquare className="w-3.5 h-3.5 fill-current text-[var(--accent-danger)]" />}
                    className="border-[var(--accent-danger-border)] text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)]"
                  >
                    停止提取
                  </Button>
                ) : (
                  <Button
                    variant="primary"
                    size="md"
                    disabled={!description.trim()}
                    onClick={handleExtract}
                    icon={<FiCpu className="w-4 h-4" />}
                  >
                    开始提取
                  </Button>
                )}
              </div>
            </div>
          </Card>

          {/* 后端发出 saved 事件后的成功闭环条 */}
          {savedSkillId && (
            <div className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 rounded-xl bg-[var(--accent-sage-soft)] border border-[var(--accent-sage-border)] text-sm">
              <div className="flex items-center gap-2 text-[var(--accent-sage)]">
                <FiCheckCircle className="w-4 h-4 shrink-0" />
                <span>已自动保存到「我的 Skills」，现在即可编辑步骤或直接在 Demo 中挂载使用。</span>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                <Button variant="secondary" size="sm" onClick={handleOpenSavedSkill}>
                  查看与编辑
                </Button>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() =>
                    handleUseInDemo({
                      id: savedSkillId,
                      name: skills.find((s) => s.id === savedSkillId)?.name || '新提取 Skill',
                    })
                  }
                >
                  <span>在 Demo 中使用</span>
                  <FiArrowUpRight className="w-3.5 h-3.5" />
                </Button>
              </div>
            </div>
          )}

          {/* 后端 warning 提示（如自动解析保存失败时允许用户手动新建） */}
          {extractWarning && (
            <div className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)]">
              <div className="flex items-start gap-2 min-w-0">
                <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                <span>{extractWarning}</span>
              </div>
              {isAuthenticated && (
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={() => setCreateModalOpen(true)}
                  icon={<FiPlus className="w-3.5 h-3.5" />}
                >
                  手动创建 Skill
                </Button>
              )}
            </div>
          )}

          {/* 流式提取结果阅读卡 */}
          {(output || isStreaming) && (
            <Card padding="none" className="overflow-hidden">
              <div className="flex items-center justify-between gap-2 px-5 py-3 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
                <div className="flex items-center gap-2">
                  <span className="text-sm font-medium text-[var(--text-primary)]">提取结果</span>
                  {isStreaming ? (
                    <Badge variant="accent" dot pill>
                      提取中
                    </Badge>
                  ) : (
                    <Badge variant="sage" dot pill>
                      已完成
                    </Badge>
                  )}
                </div>
                <div className="flex items-center gap-1.5">
                  {output && (
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={async () => {
                        try {
                          await navigator.clipboard.writeText(output)
                          setCopiedExtract(true)
                          window.setTimeout(() => setCopiedExtract(false), 1600)
                        } catch {
                          notify('无法访问剪贴板', 'warning')
                        }
                      }}
                      icon={<FiCopy className="w-3.5 h-3.5" />}
                    >
                      {copiedExtract ? '已复制' : '复制'}
                    </Button>
                  )}
                  {!isStreaming && output && (
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => {
                        reset()
                        setSavedSkillId(null)
                        setExtractWarning(null)
                      }}
                      icon={<FiX className="w-3.5 h-3.5" />}
                    >
                      清空
                    </Button>
                  )}
                </div>
              </div>

              <div className="p-6 max-h-[560px] overflow-y-auto">
                {output ? (
                  <MarkdownView content={output} />
                ) : (
                  <p className="text-sm text-[var(--text-muted)] py-6 text-center">
                    正在分析描述并生成结构化步骤…
                  </p>
                )}
              </div>
            </Card>
          )}
        </div>
      )}

      {/* ================= Tab 3: 智能推荐（实验性规则模板） ================= */}
      {tab === 'suggested' && (
        <div className="max-w-[860px] space-y-4">
          {/* 如实标注实验性规则模板提示 */}
          <div className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-xs text-[var(--accent-amber)] leading-relaxed">
            <div className="flex items-start gap-2.5 min-w-0 flex-1">
              <FiAlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
              <div>
                <span className="font-semibold">实验性规则模板：</span>
                当前推荐基于内置规则模板生成，尚未接入全站行为分析挖掘引擎。你可以在采纳前自由编辑步骤内容，采纳后将转为正式 Skill。
              </div>
            </div>
            <Button
              variant="secondary"
              size="sm"
              loading={refreshing}
              onClick={handleRefreshSuggestions}
              icon={<FiRefreshCw className="w-3.5 h-3.5" />}
              className="shrink-0"
            >
              刷新推荐
            </Button>
          </div>

          {!isAuthenticated && (
            <Card padding="md" className="flex items-center justify-between gap-3">
              <span className="text-sm text-[var(--text-secondary)]">
                登录后可刷新并采纳推荐模板到「我的 Skills」。
              </span>
              <Button
                variant="primary"
                size="sm"
                onClick={() => navigate('/login', { state: { from: loginReturnFrom } })}
              >
                去登录
              </Button>
            </Card>
          )}

          {pendingSuggestions.length > 0 ? (
            <div className="space-y-3.5">
              {pendingSuggestions.map((suggestion) => (
                <SkillSuggestionCard
                  key={suggestion.id}
                  suggestion={suggestion}
                  onAccept={handleAcceptSuggestion}
                  onDismiss={handleDismissSuggestion}
                  onUpdate={handleUpdateSuggestion}
                />
              ))}
            </div>
          ) : (
            <Card padding="lg" className="text-center space-y-3">
              <div className="w-11 h-11 rounded-2xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--text-muted)] inline-flex items-center justify-center mx-auto">
                <FiCompass className="w-5 h-5" />
              </div>
              <div className="space-y-1">
                <p className="text-sm font-medium text-[var(--text-primary)]">暂无待处理推荐</p>
                <p className="text-xs text-[var(--text-muted)]">
                  可点击上方「刷新推荐」重新生成实验性规则模板，或直接新建自定义 Skill。
                </p>
              </div>
            </Card>
          )}
        </div>
      )}

      {/* 手工新建 Skill 弹窗（Portal 挂载，调用 POST /api/skills） */}
      {createModalOpen &&
        createPortal(
          <div
            className="fixed inset-0 z-[210] flex items-center justify-center p-4 bg-black/35 dark:bg-black/55 backdrop-blur-[2px] animate-editorial-in"
            role="presentation"
            onMouseDown={() => setCreateModalOpen(false)}
          >
            <div
              role="dialog"
              aria-modal="true"
              aria-label="新建 Skill"
              onMouseDown={(e) => e.stopPropagation()}
              className="w-full max-w-[680px]"
            >
              <SkillEditor
                mode="create"
                onSaveCreate={handleCreateSkill}
                onCancel={() => setCreateModalOpen(false)}
              />
            </div>
          </div>,
          document.body
        )}

      {/* 删除 Skill 确认弹窗（替代原生 confirm） */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title="删除此 Skill？"
        description={
          deleteTarget
            ? `确定删除「${deleteTarget.name}」及其所有步骤吗？删除后将无法恢复。`
            : undefined
        }
        confirmText="确认删除"
        cancelText="取消"
        variant="danger"
        loading={deleting}
        onConfirm={handleConfirmDelete}
        onCancel={() => {
          if (!deleting) setDeleteTarget(null)
        }}
      />
    </div>
  )
}
