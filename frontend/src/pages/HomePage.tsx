import { useEffect, useState, type FormEvent, type KeyboardEvent } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import {
  FiAlertCircle,
  FiArrowRight,
  FiArrowUpRight,
  FiCode,
  FiDatabase,
  FiGift,
  FiGitBranch,
  FiLayers,
  FiSearch,
  FiSliders,
} from 'react-icons/fi'
import { useAuthStore } from '@/stores/authStore'
import { useFeatureConfigStore } from '@/stores/featureConfigStore'
import { settingsApi } from '@/api/settings'
import { demosApi } from '@/api/demos'
import { kbApi } from '@/api/kb'
import { luckyWheelApi } from '@/api/luckyWheel'
import { Badge } from '@/components/ui/Badge'
import { Card } from '@/components/ui/Card'
import { onAiConfigsChanged } from '@/utils/aiConfigEvents'
import type { Demo, KnowledgeBase } from '@/types/api'

type ComposerMode = 'demo' | 'search'

const FEATURE_CARDS = [
  {
    to: '/demos',
    title: 'Demo 生成',
    badge: 'ReAct Agent',
    badgeVariant: 'accent' as const,
    icon: FiCode,
    description: '一句话描述需求，自动结合知识库与 Wiki 推理，流式输出带解释的可运行示例。',
  },
  {
    to: '/knowledge',
    title: '知识搜索',
    badge: '本地 + Web',
    badgeVariant: 'slate' as const,
    icon: FiSearch,
    description: '快速检索主流技术框架文档索引，并按需融合联网搜索结果。',
  },
  {
    to: '/kb',
    title: '知识库 RAG',
    badge: '向量召回',
    badgeVariant: 'sage' as const,
    icon: FiDatabase,
    description: '上传 Markdown、PDF 或 DOCX 文档自动切片与向量化，为代码生成注入私有上下文。',
  },
  {
    to: '/wiki',
    title: 'Wiki 知识图谱',
    badge: '双链 · 3D',
    badgeVariant: 'amber' as const,
    icon: FiGitBranch,
    description: '沉淀实体与概念关系为结构化双链笔记，按需开启 3D 图谱纵览知识脉络。',
  },
]

const QUICK_START_STEPS = [
  {
    step: '01',
    title: '配置 AI 服务',
    desc: '接入 OpenAI、Anthropic、DeepSeek 或自建兼容接口。',
    to: '/settings/ai',
  },
  {
    step: '02',
    title: '沉淀知识资产',
    desc: '在知识库上传技术文档，或整理为可跳转的 Wiki 双链页。',
    to: '/kb',
  },
  {
    step: '03',
    title: '生成并复用工作流',
    desc: '在 Demo 工作台挂载知识或提炼 Skills 模板，反复高效复用。',
    to: '/skills',
  },
]

function getTimeGreeting(): string {
  const hour = new Date().getHours()
  if (hour < 6) return '夜深了'
  if (hour < 12) return '早安'
  if (hour < 18) return '下午好'
  return '晚上好'
}

export function HomePage() {
  const navigate = useNavigate()
  const user = useAuthStore((s) => s.user)
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const luckyWheelEnabled = useFeatureConfigStore((s) => s.luckyWheelEnabled)

  const [mode, setMode] = useState<ComposerMode>('demo')
  const [input, setInput] = useState('')
  const [missingAiConfig, setMissingAiConfig] = useState(false)
  const [showWheelBanner, setShowWheelBanner] = useState(false)
  const [recentDemos, setRecentDemos] = useState<Demo[]>([])
  const [recentKbs, setRecentKbs] = useState<KnowledgeBase[]>([])

  useEffect(() => {
    if (!isAuthenticated) {
      setMissingAiConfig(false)
      setRecentDemos([])
      setRecentKbs([])
      return
    }

    let cancelled = false
    settingsApi
      .getAllConfigs()
      .then((configs) => {
        if (!cancelled) setMissingAiConfig(configs.length === 0)
      })
      .catch(() => {})

    demosApi
      .getDemos({ page: 1, size: 3 })
      .then((res) => {
        if (!cancelled) setRecentDemos(res.records || [])
      })
      .catch(() => {})

    kbApi
      .getKbs()
      .then((list) => {
        if (!cancelled) setRecentKbs((list || []).slice(0, 3))
      })
      .catch(() => {})

    return () => {
      cancelled = true
    }
  }, [isAuthenticated])

  // 监听跨组件 AI 配置变更（如信封领取托管额度/导入 Key），实时更新缺失提示条
  useEffect(() => {
    if (!isAuthenticated) return
    let active = true
    const unsub = onAiConfigsChanged(() => {
      settingsApi
        .getAllConfigs()
        .then((configs) => {
          if (active) setMissingAiConfig(configs.length === 0)
        })
        .catch(() => {})
    })
    return () => {
      active = false
      unsub()
    }
  }, [isAuthenticated])

  // 登录后若新人转盘开启，单次探测参与资格以决定是否展示邀请横幅
  useEffect(() => {
    if (!isAuthenticated || !luckyWheelEnabled) {
      const timer = window.setTimeout(() => setShowWheelBanner(false), 0)
      return () => window.clearTimeout(timer)
    }
    let cancelled = false
    luckyWheelApi
      .getStatus()
      .then((status) => {
        if (!cancelled) {
          setShowWheelBanner(Boolean(status.enabled && status.eligible && !status.hasSpun))
        }
      })
      .catch(() => {
        if (!cancelled) setShowWheelBanner(false)
      })
    return () => {
      cancelled = true
    }
  }, [isAuthenticated, luckyWheelEnabled])

  // 完成抽奖后即时收起横幅，无需刷新页面
  useEffect(() => {
    const handleSpun = () => setShowWheelBanner(false)
    window.addEventListener('devknowledge:lucky-wheel-spun', handleSpun)
    return () => window.removeEventListener('devknowledge:lucky-wheel-spun', handleSpun)
  }, [])

  const submitQuery = () => {
    const trimmed = input.trim()
    if (!trimmed) {
      navigate(mode === 'demo' ? '/demos' : '/knowledge')
      return
    }
    if (mode === 'demo') {
      navigate('/demos', { state: { initialPrompt: trimmed } })
    } else {
      navigate(`/knowledge?q=${encodeURIComponent(trimmed)}`, {
        state: { initialQuery: trimmed },
      })
    }
  }

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault()
    submitQuery()
  }

  const handleKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      submitQuery()
    }
  }

  const greetingName = user?.displayName?.trim()
  const headline = greetingName
    ? `${getTimeGreeting()}，${greetingName}`
    : '今天想探索什么技术知识？'

  return (
    <div className="max-w-[840px] mx-auto py-4 sm:py-8 space-y-9 animate-editorial-in">
      {/* 未配置 AI 服务时的温和提醒条 */}
      {isAuthenticated && missingAiConfig && (
        <div className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-sm">
          <div className="flex items-center gap-2.5 text-[var(--accent-amber)] min-w-0">
            <FiAlertCircle className="w-4 h-4 shrink-0" />
            <span>尚未配置 AI 模型服务，配置后即可开启 Demo 流式生成与 Wiki 实体抽取。</span>
          </div>
          <Link
            to="/settings/ai"
            className="inline-flex items-center gap-1 text-xs font-medium text-[var(--accent-amber)] hover:underline shrink-0"
          >
            <span>前往配置</span>
            <FiArrowRight className="w-3.5 h-3.5" />
          </Link>
        </div>
      )}

      {/* 新人幸运大转盘温和邀请条 */}
      {isAuthenticated && luckyWheelEnabled && showWheelBanner && (
        <div className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 rounded-xl bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-sm">
          <div className="flex items-center gap-2.5 text-[var(--text-primary)] min-w-0">
            <span className="inline-flex items-center justify-center w-6 h-6 rounded-md bg-[var(--surface-card)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] shrink-0">
              <FiGift className="w-3.5 h-3.5" />
            </span>
            <span className="leading-snug">
              新人转盘活动：抽最高 1 亿 Token API Key，中奖后通过右上角信封发放
            </span>
          </div>
          <button
            type="button"
            onClick={() => window.dispatchEvent(new CustomEvent('devknowledge:open-lucky-wheel'))}
            className="inline-flex items-center gap-1 px-3 py-1 rounded-lg text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-[var(--text-inverse)] transition-colors duration-150 shrink-0 cursor-pointer"
          >
            <span>去抽奖</span>
            <FiArrowRight className="w-3.5 h-3.5" />
          </button>
        </div>
      )}

      {/* 静谧欢迎抬头 + 返回独立技术展示页的小巧入口 */}
      <section className="text-center space-y-3 pt-2">
        <div className="inline-flex flex-wrap items-center justify-center gap-2 px-3 py-1 rounded-full bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-xs text-[var(--text-secondary)]">
          <span className="inline-flex items-center gap-2">
            <span className="w-1.5 h-1.5 rounded-full bg-[var(--accent-primary)]" aria-hidden="true" />
            <span>DevKnowledge 个人 AI 知识工作台</span>
          </span>
          <span className="text-[var(--border-strong)]" aria-hidden="true">
            ·
          </span>
          <Link
            to="/"
            className="inline-flex items-center gap-0.5 font-medium text-[var(--accent-primary)] hover:underline"
          >
            <span>查看技术架构展示</span>
            <FiArrowUpRight className="w-3.5 h-3.5 shrink-0" />
          </Link>
        </div>

        <h1 className="font-editorial text-[30px] sm:text-[34px] font-medium tracking-[-0.025em] leading-[1.2] text-[var(--text-primary)]">
          {headline}
        </h1>

        <p className="text-[15px] text-[var(--text-secondary)] max-w-[540px] mx-auto leading-relaxed">
          沉淀技术文档、构建可检索知识库与双链 Wiki，让每一次代码生成都有据可依。
        </p>
      </section>

      {/* 类 Claude 温暖纸面快捷输入卡 */}
      <section>
        <form
          onSubmit={handleSubmit}
          className="rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-card)] focus-within:border-[var(--accent-primary)] focus-within:ring-2 focus-within:ring-[var(--accent-primary)]/15 transition-all duration-150 overflow-hidden"
        >
          <textarea
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={handleKeyDown}
            rows={3}
            placeholder={
              mode === 'demo'
                ? '描述你想生成的代码示例… 例如：用 React 19 + TypeScript 写一个带取消功能的搜索 Hook'
                : '输入框架名或技术关键词，检索本地文档与联网资料…'
            }
            className="w-full px-5 pt-4 pb-2 bg-transparent text-[15px] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] resize-none focus:outline-none leading-relaxed"
          />

          <div className="flex items-center justify-between gap-3 px-4 py-3 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)]/60">
            {/* 模式切换胶囊 */}
            <div className="inline-flex items-center p-0.5 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
              <button
                type="button"
                onClick={() => setMode('demo')}
                className={`px-3 py-1 rounded-[6px] text-xs font-medium transition-colors duration-150 cursor-pointer ${
                  mode === 'demo'
                    ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                }`}
              >
                生成 Demo
              </button>
              <button
                type="button"
                onClick={() => setMode('search')}
                className={`px-3 py-1 rounded-[6px] text-xs font-medium transition-colors duration-150 cursor-pointer ${
                  mode === 'search'
                    ? 'bg-[var(--surface-card)] text-[var(--text-primary)] shadow-[var(--shadow-card)]'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                }`}
              >
                搜索知识
              </button>
            </div>

            <div className="flex items-center gap-3">
              <span className="hidden sm:inline text-[11px] text-[var(--text-muted)]">
                Enter 发送 · Shift+Enter 换行
              </span>
              <button
                type="submit"
                className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-lg bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-[var(--text-inverse)] text-xs font-medium transition-colors duration-150 cursor-pointer"
              >
                <span>{mode === 'demo' ? '开始生成' : '立即检索'}</span>
                <FiArrowUpRight className="w-3.5 h-3.5" />
              </button>
            </div>
          </div>
        </form>
      </section>

      {/* 核心功能卡片网格（1px 暖灰描边，克制 hover） */}
      <section className="space-y-3.5">
        <div className="flex items-center justify-between">
          <h2 className="text-sm font-semibold text-[var(--text-primary)]">核心模块</h2>
          <Link
            to="/skills"
            className="inline-flex items-center gap-1.5 text-xs text-[var(--text-secondary)] hover:text-[var(--accent-primary)] transition-colors"
          >
            <FiLayers className="w-3.5 h-3.5" />
            <span>Skills 工作流构建</span>
            <FiArrowRight className="w-3 h-3" />
          </Link>
        </div>

        <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
          {FEATURE_CARDS.map((item) => {
            const Icon = item.icon
            return (
              <Link key={item.to} to={item.to} className="group block">
                <Card hover padding="md" className="h-full flex flex-col justify-between gap-3">
                  <div className="space-y-2.5">
                    <div className="flex items-center justify-between gap-2">
                      <div className="w-9 h-9 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--text-primary)] inline-flex items-center justify-center group-hover:border-[var(--border-default)] transition-colors">
                        <Icon className="w-[18px] h-[18px]" strokeWidth={1.75} />
                      </div>
                      <Badge variant={item.badgeVariant}>{item.badge}</Badge>
                    </div>

                    <div>
                      <h3 className="text-[15px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors duration-150">
                        {item.title}
                      </h3>
                      <p className="mt-1 text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
                        {item.description}
                      </p>
                    </div>
                  </div>

                  <div className="inline-flex items-center gap-1 text-xs font-medium text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] transition-colors duration-150">
                    <span>打开</span>
                    <FiArrowRight className="w-3.5 h-3.5 transition-transform duration-150 group-hover:translate-x-0.5" />
                  </div>
                </Card>
              </Link>
            )
          })}
        </div>
      </section>

      {/* 快速开始三步提示 */}
      <section className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-5">
        <div className="flex items-center justify-between mb-4">
          <div className="flex items-center gap-2">
            <FiSliders className="w-4 h-4 text-[var(--accent-primary)]" strokeWidth={1.75} />
            <h2 className="text-sm font-semibold text-[var(--text-primary)]">快速开始</h2>
          </div>
          {!isAuthenticated && (
            <Link
              to="/login"
              className="text-xs font-medium text-[var(--accent-primary)] hover:underline"
            >
              登录保存个人资产 →
            </Link>
          )}
        </div>

        <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
          {QUICK_START_STEPS.map((item) => (
            <Link
              key={item.step}
              to={item.to}
              className="group p-3.5 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] hover:border-[var(--border-strong)] transition-colors duration-150"
            >
              <div className="flex items-center justify-between mb-1.5">
                <span className="font-mono text-[11px] font-medium text-[var(--accent-primary)]">
                  STEP {item.step}
                </span>
                <FiArrowUpRight className="w-3.5 h-3.5 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] transition-colors" />
              </div>
              <div className="text-[13.5px] font-medium text-[var(--text-primary)]">
                {item.title}
              </div>
              <p className="mt-1 text-xs text-[var(--text-secondary)] leading-relaxed">
                {item.desc}
              </p>
            </Link>
          ))}
        </div>
      </section>

      {/* 已登录且有历史记录时展示静谧最近动态 */}
      {isAuthenticated && (recentDemos.length > 0 || recentKbs.length > 0) && (
        <section className="grid grid-cols-1 sm:grid-cols-2 gap-4">
          <Card padding="md">
            <div className="flex items-center justify-between mb-3">
              <h2 className="text-sm font-semibold text-[var(--text-primary)]">最近 Demo</h2>
              <Link
                to="/demos"
                className="text-xs text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors"
              >
                全部 →
              </Link>
            </div>
            {recentDemos.length > 0 ? (
              <div className="divide-y divide-[var(--border-subtle)]">
                {recentDemos.map((demo) => (
                  <Link
                    key={demo.id}
                    to={`/demos?demoId=${encodeURIComponent(demo.id)}`}
                    className="flex items-center justify-between gap-2 py-2.5 first:pt-0 last:pb-0 group"
                  >
                    <span className="text-[13.5px] text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] truncate transition-colors">
                      {demo.title || demo.prompt}
                    </span>
                    {demo.language && (
                      <Badge variant="neutral" className="shrink-0">
                        {demo.language}
                      </Badge>
                    )}
                  </Link>
                ))}
              </div>
            ) : (
              <p className="text-xs text-[var(--text-muted)]">暂无 Demo 记录。</p>
            )}
          </Card>

          <Card padding="md">
            <div className="flex items-center justify-between mb-3">
              <h2 className="text-sm font-semibold text-[var(--text-primary)]">我的知识库</h2>
              <Link
                to="/kb"
                className="text-xs text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors"
              >
                管理 →
              </Link>
            </div>
            {recentKbs.length > 0 ? (
              <div className="divide-y divide-[var(--border-subtle)]">
                {recentKbs.map((kb) => (
                  <Link
                    key={kb.id}
                    to={`/kb?kbId=${encodeURIComponent(kb.id)}`}
                    className="flex items-center justify-between gap-2 py-2.5 first:pt-0 last:pb-0 group"
                  >
                    <span className="text-[13.5px] text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] truncate transition-colors">
                      {kb.name}
                    </span>
                    <span className="text-xs font-mono tabular-nums text-[var(--text-muted)] shrink-0">
                      {kb.documentCount ?? 0} 篇
                    </span>
                  </Link>
                ))}
              </div>
            ) : (
              <p className="text-xs text-[var(--text-muted)]">还没有知识库，前往新建。</p>
            )}
          </Card>
        </section>
      )}
    </div>
  )
}
