import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import {
  FiArrowRight,
  FiArrowUpRight,
  FiCode,
  FiCompass,
  FiCpu,
  FiDatabase,
  FiGitBranch,
  FiLayers,
  FiShield,
  FiSmile,
  FiTerminal,
} from 'react-icons/fi'
import { useAuthStore } from '@/stores/authStore'
import { ThemeToggle } from '@/components/effects/ThemeToggle'
import { AgentPipelineShowcase } from '@/components/home/AgentPipelineShowcase'
import { FrontierTechGrid } from '@/components/home/FrontierTechGrid'

interface NavAnchor {
  id: string
  label: string
}

const NAV_ANCHORS: NavAnchor[] = [
  { id: 'pipeline', label: '核心架构' },
  { id: 'matrix', label: '技术矩阵' },
  { id: 'evolution', label: '演进路线' },
]

const HERO_SPECS = [
  {
    code: '01',
    title: 'Multi-Stage Router',
    desc: '寒暄直答、查文档才翻库、写代码再调工具，避免盲目检索消耗 Token',
    icon: FiCpu,
  },
  {
    code: '02',
    title: 'Single-DB PG16',
    desc: '单个 PostgreSQL 16 同时扛下全文检索与 pgvector 向量存储，架构极简',
    icon: FiDatabase,
  },
  {
    code: '03',
    title: 'Reactive WebFlux',
    desc: '全链路 SSE 实时流式输出，点停止或断连立刻取消上游生成，绝不空转',
    icon: FiTerminal,
  },
  {
    code: '04',
    title: 'AES-256-GCM BYOK',
    desc: '自带 API Key 全程加密存库、接口严格脱敏，密钥始终握在自己手里',
    icon: FiShield,
  },
]

const EVOLUTION_PHASES = [
  {
    phase: 'Phase 0',
    title: '安全底盘与响应式流控',
    tag: '已上线 · 基建加固',
    tone: 'var(--accent-sage)',
    soft: 'var(--accent-sage-soft)',
    border: 'var(--accent-sage-border)',
    desc: '夯实生产级底线：单库承载全文与向量检索、BYOK 密钥全程加密入库、前端点击停止即时取消上游模型流，杜绝后台空转消耗。',
    points: [
      'PostgreSQL 16 单库统一管理全文索引与 pgvector 向量存储',
      'API Key 采用 AES-256-GCM 加密落盘，前后端返回严格脱敏',
      '阻塞型 DB 访问隔离至 boundedElastic，保障并发流式不阻塞',
    ],
  },
  {
    phase: 'Phase 1',
    title: '多级路由、自动化评测与成本可观测',
    tag: '进行中 · 质量度量',
    tone: 'var(--accent-primary)',
    soft: 'var(--accent-primary-soft)',
    border: 'var(--accent-primary-border)',
    desc: '告别凭感觉调优：建立带标准答案的回归真题集与编译器自动校验，叠加轻量意图分流与真实 Token 计量，每次改动都有客观对比。',
    points: [
      '多级意图路由前置分流，简单寒暄跳过检索直出响应，降低延迟与成本',
      '召回率用标准真题集量化、代码交给编译器自动校验，防止改动回归',
      '真实采集 LLM 与 Embedding Token 消耗，用量与成本透明可查',
    ],
  },
  {
    phase: 'Phase 2–3',
    title: '多轮对话、在线沙箱与 MCP 接入',
    tag: '规划中 · 能力演进',
    tone: 'var(--accent-slate)',
    soft: 'var(--accent-slate-soft)',
    border: 'var(--accent-slate-border)',
    desc: '围绕开发者日常工作流持续扩展：让 Demo 生成支持多轮追问修改与在线预览运行，并开放标准 MCP 协议无缝接入常用 IDE。',
    points: [
      '支持多轮上下文追问迭代代码，报错可直接修复无需重述需求',
      '内置在线预览沙箱，生成的 Demo 支持即时运行验证与效果观察',
      '开放 MCP Server 协议，在 Cursor / Claude 等客户端直接检索本站知识库',
    ],
  },
]

const QUICK_WORKSPACE_LINKS = [
  { to: '/demos', label: 'AI Demo 生成' },
  { to: '/knowledge', label: '知识检索' },
  { to: '/kb', label: '知识库 RAG' },
  { to: '/wiki', label: 'Wiki 3D 图谱' },
  { to: '/skills', label: 'Skills 构建' },
]

/** 独立展示页几何品牌标识（与工作台 Sidebar 视觉统一，保持独立 Chunk 零耦合） */
function LandingBrandMark() {
  return (
    <span
      className="w-7 h-7 rounded-lg bg-[var(--accent-primary)] text-[var(--text-inverse)] inline-flex items-center justify-center shrink-0 shadow-[var(--shadow-card)]"
      aria-hidden="true"
    >
      <svg className="w-4 h-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={2}>
        <path
          strokeLinecap="round"
          strokeLinejoin="round"
          d="M4 6.5C4 5.67 4.67 5 5.5 5H11c1.66 0 3 1.34 3 3v11c-.9-.6-2-1-3.2-1H5.5A1.5 1.5 0 014 16.5v-10z"
        />
        <path
          strokeLinecap="round"
          strokeLinejoin="round"
          d="M20 6.5c0-.83-.67-1.5-1.5-1.5H14c-1.66 0-3 1.34-3 3v11c.9-.6 2-1 3.2-1h4.3c.83 0 1.5-.67 1.5-1.5v-10z"
        />
      </svg>
    </span>
  )
}

/**
 * DevKnowledge 独立全宽展示页（路由 `/`）
 * 位于工作台 <Layout> 之外，无侧边栏遮挡，呈现核心架构交互演示、六大技术矩阵与分阶段演进路线，
 * 并提供多处直达入口进入清爽的 `/workspace` 工作台。
 */
export function LandingPage() {
  const { user, isAuthenticated } = useAuthStore()
  const [funCount, setFunCount] = useState(0)

  // 直接打开或刷新 `/` 时，若已有登录态则静默同步用户昵称
  useEffect(() => {
    if (isAuthenticated && !user) {
      useAuthStore.getState().loadProfile().catch(() => {})
    }
  }, [isAuthenticated, user])

  const scrollToSection = (id: string) => {
    const el = document.getElementById(id)
    if (el) {
      el.scrollIntoView({ behavior: 'smooth', block: 'start' })
    }
  }

  const scrollToTop = () => {
    window.scrollTo({ top: 0, behavior: 'smooth' })
  }

  const displayName = user?.displayName || user?.email || '已登录'
  const userInitial = (user?.displayName || user?.email || 'U').trim().charAt(0).toUpperCase()

  return (
    <div className="min-h-screen bg-[var(--surface-canvas)] text-[var(--text-primary)] overflow-x-clip selection:bg-[var(--accent-primary-soft)]">
      {/* 顶部粘性全宽导航栏 */}
      <header className="sticky top-0 z-40 h-16 border-b border-[var(--border-subtle)] bg-[var(--surface-canvas)]/88 backdrop-blur-md transition-colors duration-150">
        <div className="max-w-[1200px] mx-auto h-full px-4 sm:px-8 flex items-center justify-between gap-3">
          {/* 左侧品牌 */}
          <button
            type="button"
            onClick={scrollToTop}
            className="flex items-center gap-2.5 min-w-0 group cursor-pointer"
          >
            <LandingBrandMark />
            <span className="font-editorial text-[17.5px] font-semibold tracking-[-0.02em] text-[var(--text-primary)] truncate">
              DevKnowledge
            </span>
            <span className="inline-flex items-center px-2 py-0.5 rounded-full bg-[var(--surface-elevated)] border border-[var(--border-default)] font-mono text-[10.5px] font-medium tracking-wide text-[var(--text-muted)]">
              Lab
            </span>
          </button>

          {/* 中间平滑锚点导航 */}
          <nav aria-label="页面章节导航" className="hidden md:flex items-center gap-1">
            {NAV_ANCHORS.map((item) => (
              <button
                key={item.id}
                type="button"
                onClick={() => scrollToSection(item.id)}
                className="px-3 py-1.5 rounded-lg text-[13.5px] font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150 cursor-pointer"
              >
                {item.label}
              </button>
            ))}
          </nav>

          {/* 右侧主题切换 + 登录态 + 主行动按钮 */}
          <div className="flex items-center gap-1.5 sm:gap-2.5 shrink-0">
            <ThemeToggle />

            {isAuthenticated ? (
              <Link
                to="/workspace"
                title={`已登录：${displayName}`}
                className="hidden sm:inline-flex items-center gap-2 pl-1 pr-2.5 py-1 rounded-full bg-[var(--surface-elevated)] border border-[var(--border-default)] hover:border-[var(--border-strong)] transition-colors duration-150"
              >
                <span className="w-6 h-6 rounded-full bg-[var(--surface-active)] border border-[var(--border-default)] text-[var(--text-primary)] text-[11px] font-semibold inline-flex items-center justify-center shrink-0">
                  {userInitial}
                </span>
                <span className="text-xs font-medium text-[var(--text-secondary)] max-w-[96px] truncate">
                  {displayName}
                </span>
              </Link>
            ) : (
              <Link
                to="/login"
                className="px-3 py-1.5 rounded-lg text-xs sm:text-[13px] font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors duration-150"
              >
                登录
              </Link>
            )}

            <Link
              to="/workspace"
              className="group inline-flex items-center gap-1.5 px-3.5 sm:px-4 py-2 rounded-xl bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-[var(--text-inverse)] text-xs sm:text-[13px] font-medium shadow-[var(--shadow-card)] transition-colors duration-150"
            >
              <span>进入工作台</span>
              <FiArrowRight className="w-3.5 h-3.5 transition-transform duration-150 group-hover:translate-x-0.5" />
            </Link>
          </div>
        </div>
      </header>

      {/* 全宽沉浸式 Hero 舞台 */}
      <section className="relative isolate border-b border-[var(--border-subtle)]">
        {/* 纯 CSS 暖陶光晕与渐隐工程点阵底纹（无重特效库） */}
        <div
          className="pointer-events-none absolute inset-0 -z-10 home-blueprint-grid opacity-65 [mask-image:radial-gradient(ellipse_78%_70%_at_50%_20%,#000_35%,transparent_100%)]"
          aria-hidden="true"
        />
        <div
          className="pointer-events-none absolute inset-x-0 top-0 h-[440px] -z-10"
          style={{
            background:
              'radial-gradient(ellipse 68% 58% at 50% 0%, color-mix(in srgb, var(--accent-primary) 12%, transparent), transparent 74%)',
          }}
          aria-hidden="true"
        />

        <div className="max-w-[1200px] mx-auto px-4 sm:px-8 pt-12 pb-14 sm:pt-18 sm:pb-20 space-y-8 sm:space-y-10 animate-editorial-in">
          {/* 居中抬头 */}
          <div className="text-center space-y-5 max-w-[840px] mx-auto">
            <div className="inline-flex flex-wrap items-center justify-center gap-2 px-3.5 py-1.5 rounded-full bg-[var(--surface-card)]/90 border border-[var(--border-default)] shadow-[var(--shadow-card)] text-xs text-[var(--text-secondary)]">
              <span className="relative flex h-2 w-2 shrink-0" aria-hidden="true">
                <span className="animate-ping motion-reduce:animate-none absolute inline-flex h-full w-full rounded-full bg-[var(--accent-primary)] opacity-55" />
                <span className="relative inline-flex rounded-full h-2 w-2 bg-[var(--accent-primary)]" />
              </span>
              <span className="font-mono font-medium text-[var(--text-primary)]">
                DevKnowledge Lab
              </span>
              <span className="text-[var(--border-strong)]" aria-hidden="true">
                ·
              </span>
              <span className="font-mono text-[11.5px]">
                AI Agent × Hybrid RAG × LLM Wiki
              </span>
            </div>

            <h1 className="font-editorial text-[34px] sm:text-[48px] lg:text-[56px] font-medium tracking-[-0.03em] leading-[1.13] text-[var(--text-primary)]">
              看得见每一步推理的
              <br className="hidden sm:inline" /> AI Agent{' '}
              <span className="text-[var(--accent-primary)]">知识实验室</span>
            </h1>

            <p className="text-[15px] sm:text-[17px] text-[var(--text-secondary)] max-w-[680px] mx-auto leading-relaxed">
              集成多级意图路由、Hybrid RAG 混合检索、LLM Wiki 知识图谱、ReAct Harness 与自动化评测——全栈透明可拆解，每一步检索、推理与代码生成都清晰可见。
            </p>
          </div>

          {/* 醒目调侃金句签条 + 「确实好玩 +N」互动彩蛋 */}
          <div className="max-w-[820px] mx-auto">
            <div className="relative rounded-2xl border border-[var(--accent-primary-border)] bg-[var(--surface-card)] shadow-[var(--shadow-card-hover)] overflow-hidden home-blueprint-grid">
              {/* 左侧赤陶装订竖条 */}
              <div
                className="absolute inset-y-0 left-0 w-1.5 bg-[var(--accent-primary)]"
                aria-hidden="true"
              />
              {/* 克制斜向微光扫过 */}
              <div
                className="pointer-events-none absolute inset-y-0 -left-1/3 w-1/3 bg-gradient-to-r from-transparent via-[var(--accent-primary)]/[0.07] to-transparent home-sheen-bar"
                aria-hidden="true"
              />

              <div className="relative px-5 py-4 sm:px-7 sm:py-5 pl-6 sm:pl-8 flex flex-col sm:flex-row sm:items-center sm:justify-between gap-4">
                <div className="space-y-1.5 min-w-0">
                  <div className="flex flex-wrap items-center gap-2 text-[11.5px] text-[var(--text-muted)]">
                    <span className="inline-flex items-center gap-1.5 font-mono tracking-[0.12em] text-[var(--accent-primary)] font-semibold">
                      <span
                        className="w-1.5 h-1.5 rounded-full bg-[var(--accent-primary)] shrink-0"
                        aria-hidden="true"
                      />
                      <span>HARNESS.NOTE</span>
                    </span>
                    <span className="text-[var(--border-strong)]" aria-hidden="true">
                      ·
                    </span>
                    <span>工程实验手记</span>
                  </div>

                  <blockquote className="font-editorial text-[18px] sm:text-[21px] font-medium leading-[1.45] tracking-[-0.015em] text-[var(--text-primary)]">
                    <span className="text-[var(--accent-primary)] select-none mr-0.5">「</span>
                    在现代各种harness下，本站虽然没啥用，但是很好玩
                    <span className="text-[var(--accent-primary)] select-none ml-0.5">」</span>
                  </blockquote>
                </div>

                <button
                  type="button"
                  onClick={() => setFunCount((c) => c + 1)}
                  title="点击给好玩指数 +1"
                  className="self-start sm:self-center shrink-0 inline-flex items-center gap-1.5 px-3.5 py-2 rounded-full border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] hover:bg-[var(--accent-primary)] hover:text-[var(--text-inverse)] text-[var(--accent-primary)] text-xs font-medium transition-all duration-150 active:scale-95 cursor-pointer"
                >
                  <FiSmile className="w-3.5 h-3.5 shrink-0" />
                  <span className="tabular-nums">
                    {funCount === 0 ? '确实好玩' : `确实好玩 +${funCount}`}
                  </span>
                </button>
              </div>
            </div>
          </div>

          {/* 双行动按钮 */}
          <div className="flex flex-wrap items-center justify-center gap-3.5">
            <Link
              to="/workspace"
              className="group inline-flex items-center gap-2 px-6 py-3 rounded-xl bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-[var(--text-inverse)] text-[14.5px] font-medium shadow-[var(--shadow-card-hover)] transition-all duration-150"
            >
              <span>进入工作台</span>
              <FiArrowRight className="w-4 h-4 transition-transform duration-150 group-hover:translate-x-0.5" />
            </Link>

            <Link
              to="/demos"
              className="group inline-flex items-center gap-2 px-6 py-3 rounded-xl bg-[var(--surface-card)] hover:bg-[var(--surface-elevated)] border border-[var(--border-default)] hover:border-[var(--border-strong)] text-[var(--text-primary)] text-[14.5px] font-medium shadow-[var(--shadow-card)] transition-all duration-150"
            >
              <FiCode className="w-4 h-4 text-[var(--accent-primary)]" />
              <span>体验 AI Demo 生成</span>
              <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] transition-colors" />
            </Link>
          </div>

          {/* 移动端锚点速达胶囊 */}
          <div className="flex md:hidden flex-wrap items-center justify-center gap-2 pt-1">
            {NAV_ANCHORS.map((item) => (
              <button
                key={item.id}
                type="button"
                onClick={() => scrollToSection(item.id)}
                className="px-3 py-1 rounded-full bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] cursor-pointer"
              >
                {item.label}
              </button>
            ))}
          </div>

          {/* 四个核心架构指标小卡 */}
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3 pt-2">
            {HERO_SPECS.map((spec) => {
              const Icon = spec.icon
              return (
                <div
                  key={spec.code}
                  className="rounded-xl bg-[var(--surface-card)]/85 border border-[var(--border-subtle)] px-4 py-3.5 flex items-start gap-3"
                >
                  <span className="w-8 h-8 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center shrink-0 mt-0.5">
                    <Icon className="w-4 h-4" strokeWidth={1.75} />
                  </span>
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5">
                      <span className="font-mono text-[10.5px] font-medium text-[var(--accent-primary)] tabular-nums shrink-0">
                        {spec.code}
                      </span>
                      <span className="font-mono text-[12.5px] font-semibold tracking-[-0.01em] text-[var(--text-primary)] truncate">
                        {spec.title}
                      </span>
                    </div>
                    <p className="mt-1 text-[12px] text-[var(--text-secondary)] leading-snug">
                      {spec.desc}
                    </p>
                  </div>
                </div>
              )
            })}
          </div>
        </div>
      </section>

      {/* 全宽主体展示内容区 */}
      <main className="max-w-[1200px] mx-auto px-4 sm:px-8 py-14 sm:py-20 space-y-20 sm:space-y-24">
        {/* 1. 交互式 5 阶段核心架构图 */}
        <div id="pipeline" className="scroll-mt-24">
          <AgentPipelineShowcase />
        </div>

        {/* 2. 六大核心技术矩阵 */}
        <div id="matrix" className="scroll-mt-24">
          <FrontierTechGrid />
        </div>

        {/* 3. 分阶段演进路线 */}
        <section id="evolution" aria-label="演进路线" className="scroll-mt-24 space-y-5">
          <div className="flex flex-wrap items-end justify-between gap-3">
            <div className="space-y-1 min-w-0">
              <div className="inline-flex items-center gap-2 font-mono text-[11.5px] font-medium tracking-wide text-[var(--accent-primary)]">
                <FiGitBranch className="w-3.5 h-3.5 shrink-0" />
                <span>ROADMAP · 演进路线</span>
              </div>
              <h2 className="font-editorial text-[22px] sm:text-[26px] font-medium tracking-[-0.02em] text-[var(--text-primary)]">
                开源演进路线
              </h2>
              <p className="text-[13.5px] text-[var(--text-secondary)] max-w-[680px]">
                从安全底盘加固、质量评测度量到多轮交互与协议开放，按阶段持续沉淀可复用的 AI 工程实践。
              </p>
            </div>

            <Link
              to="/settings/rag-metrics"
              className="inline-flex items-center gap-1 text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--accent-primary)] transition-colors"
            >
              <span>查看 RAG 指标看板</span>
              <FiArrowUpRight className="w-3.5 h-3.5" />
            </Link>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
            {EVOLUTION_PHASES.map((item) => (
              <div
                key={item.phase}
                className="rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] flex flex-col justify-between gap-4"
              >
                <div className="space-y-3">
                  <div className="flex items-center justify-between gap-2">
                    <span
                      className="inline-flex items-center px-2.5 py-0.5 rounded-md font-mono text-[11.5px] font-semibold border"
                      style={{
                        color: item.tone,
                        backgroundColor: item.soft,
                        borderColor: item.border,
                      }}
                    >
                      {item.phase}
                    </span>
                    <span className="text-[11.5px] text-[var(--text-muted)]">
                      {item.tag}
                    </span>
                  </div>

                  <div>
                    <h3 className="text-[16px] font-semibold text-[var(--text-primary)]">
                      {item.title}
                    </h3>
                    <p className="mt-1.5 text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
                      {item.desc}
                    </p>
                  </div>
                </div>

                <ul className="space-y-2 pt-3 border-t border-[var(--border-subtle)] text-[12px] text-[var(--text-secondary)] leading-relaxed">
                  {item.points.map((point) => (
                    <li key={point} className="flex items-start gap-2">
                      <span
                        className="w-1.5 h-1.5 rounded-full shrink-0 mt-1.5"
                        style={{ backgroundColor: item.tone }}
                        aria-hidden="true"
                      />
                      <span>{point}</span>
                    </li>
                  ))}
                </ul>
              </div>
            ))}
          </div>
        </section>

        {/* 4. 收尾行动召唤 */}
        <section aria-label="进入工作台">
          <div className="relative rounded-3xl border border-[var(--accent-primary-border)] bg-[var(--surface-card)] shadow-[var(--shadow-card-hover)] overflow-hidden home-blueprint-grid px-6 py-10 sm:px-12 sm:py-14 text-center">
            <div
              className="pointer-events-none absolute inset-0"
              style={{
                background:
                  'radial-gradient(ellipse 60% 70% at 50% 100%, color-mix(in srgb, var(--accent-primary) 10%, transparent), transparent 75%)',
              }}
              aria-hidden="true"
            />

            <div className="relative max-w-[660px] mx-auto space-y-5">
              <div className="inline-flex items-center gap-2 px-3 py-1 rounded-full bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] font-mono text-[11.5px] font-medium text-[var(--accent-primary)]">
                <FiCompass className="w-3.5 h-3.5" />
                <span>WORKSPACE READY</span>
              </div>

              <h2 className="font-editorial text-[26px] sm:text-[34px] font-medium tracking-[-0.025em] leading-[1.2] text-[var(--text-primary)]">
                走进工作台，亲手验证每一处架构
              </h2>

              <p className="text-[14.5px] sm:text-[15.5px] text-[var(--text-secondary)] leading-relaxed">
                进入独立无干扰的工作台：上传技术文档测试 Hybrid RAG 检索、在 3D Wiki 图谱中浏览知识脉络，或启动 ReAct Agent 边查资料边生成可运行 Demo。
              </p>

              <div className="pt-1 flex flex-wrap items-center justify-center gap-3">
                <Link
                  to="/workspace"
                  className="group inline-flex items-center gap-2 px-6 py-3 rounded-xl bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-[var(--text-inverse)] text-[14.5px] font-medium shadow-[var(--shadow-card-hover)] transition-colors duration-150"
                >
                  <span>进入 DevKnowledge 工作台</span>
                  <FiArrowRight className="w-4 h-4 transition-transform duration-150 group-hover:translate-x-0.5" />
                </Link>
              </div>

              {/* 模块直达胶囊 */}
              <div className="pt-3 flex flex-wrap items-center justify-center gap-2">
                {QUICK_WORKSPACE_LINKS.map((item) => (
                  <Link
                    key={item.to}
                    to={item.to}
                    className="inline-flex items-center gap-1 px-3 py-1 rounded-full bg-[var(--surface-elevated)] border border-[var(--border-subtle)] hover:border-[var(--border-strong)] text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] transition-colors duration-150"
                  >
                    <span>{item.label}</span>
                    <FiArrowUpRight className="w-3 h-3 text-[var(--text-muted)]" />
                  </Link>
                ))}
              </div>
            </div>
          </div>
        </section>
      </main>

      {/* 极简底部栏 */}
      <footer className="border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)]/70">
        <div className="max-w-[1200px] mx-auto px-4 sm:px-8 py-6 flex flex-col sm:flex-row items-center justify-between gap-4 text-xs text-[var(--text-muted)]">
          <div className="flex items-center gap-2.5">
            <LandingBrandMark />
            <span className="font-editorial text-sm font-semibold text-[var(--text-primary)]">
              DevKnowledge Lab
            </span>
            <span className="text-[var(--border-strong)]" aria-hidden="true">
              ·
            </span>
            <span className="font-mono text-[11px]">
              React 19 · Spring Boot WebFlux · PostgreSQL 16
            </span>
          </div>

          <div className="flex flex-wrap items-center gap-4">
            <Link
              to="/workspace"
              className="hover:text-[var(--accent-primary)] transition-colors inline-flex items-center gap-1"
            >
              <FiLayers className="w-3.5 h-3.5" />
              <span>进入工作台</span>
            </Link>
            <Link to="/demos" className="hover:text-[var(--text-primary)] transition-colors">
              AI Demo
            </Link>
            <Link to="/wiki" className="hover:text-[var(--text-primary)] transition-colors">
              Wiki 图谱
            </Link>
            {!isAuthenticated && (
              <Link to="/login" className="hover:text-[var(--text-primary)] transition-colors">
                登录 / 注册
              </Link>
            )}
          </div>
        </div>
      </footer>
    </div>
  )
}
