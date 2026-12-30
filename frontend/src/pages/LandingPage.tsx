import { useEffect, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import { FiArrowRight, FiArrowUpRight, FiCheck, FiGithub, FiMeh, FiSmile } from 'react-icons/fi'
import { landingApi } from '@/api/landing'
import { useAuthStore } from '@/stores/authStore'
import { ThemeToggle } from '@/components/effects/ThemeToggle'
import { HeroInkPortal, InkPortalMark } from '@/components/home/InkPortalGraphic'
import { BentoFeaturesSection } from '@/components/home/BentoFeaturesSection'
import { InteractiveShowcaseSection } from '@/components/home/InteractiveShowcaseSection'
import { AcpEvolutionSection } from '@/components/home/AcpEvolutionSection'
import { LandingSideNav } from '@/components/home/LandingSideNav'

const MARQUEE_ITEMS = [
  'Spring Boot 3.3 WebFlux',
  'PostgreSQL 16',
  'pgvector',
  'Jieba',
  'ReAct Harness',
  'Promptfoo',
  'ACP',
  'JTokkit',
  'React 19',
  'Tailwind v4',
  'Three.js',
  'AES-256-GCM',
]

interface FaqEntry {
  id: string
  question: string
  answer: string
}

const FAQ_ENTRIES: FaqEntry[] = [
  {
    id: 'pg16-single-db',
    question: '为什么只用一个 PostgreSQL 16 单库，同时扛下全文和向量检索？',
    answer:
      '百万切片以内的知识库完全不需要再养一套独立向量库或 Elasticsearch。单库方案同时拥有 ACID 事务、级联删除和关系型 JOIN，配合 pg_trgm、预分词 simple 倒排索引和 pgvector HNSW，个人或中小团队自托管少维护两个有状态容器，排障也直白得多。',
  },
  {
    id: 'three-stage-router',
    question: 'L0 规则、L1 语义和 L3 轻量模型三级路由怎么配合？',
    answer:
      '先过 L0 规则（显式模式开关、Slash 命令、精确报错正则），毫秒级直接拦截；没命中再走 L1 Embedding 原型簇与置信差判定；只有落在灰区的模糊提问才升级给 L3 Fast 模型输出严格结构化路由。70 题中英混合基准实测 Top-1 准确率 100%，前两层直接拦截 92.86%，既省 Token 也避免寒暄硬查库。',
  },
  {
    id: 'rag-vs-wiki',
    question: 'RAG 混合检索和 LLM Wiki 双链图谱各管什么，为什么要并存？',
    answer:
      'RAG 擅长从原始切片里精准捞出一段 API 说明或报错代码；LLM Wiki 则把散落在多篇文档里的概念抽成结构化实体和双向链接，适合顺藤摸瓜看清整体脉络。工作台支持按需求切换检索源，或者直接从知识库文档一键抽取并导入 Wiki 图谱。',
  },
  {
    id: 'eval-feedback-loop',
    question: '离线真题评测和线上用户点踩收件箱怎么形成闭环？',
    answer:
      '离线侧备有 40 题冷启动基线（golden-v1）和覆盖 14 篇文档的 160 题黄金集（golden-v2），配合 Promptfoo 与代码语法校验盯紧回归；线上侧把用户点踩与低分检索等弱信号脱敏写入评测收件箱，管理员归因后可导出 JSONL 并入回归集，与冻结的静态基准池严格隔离。',
  },
  {
    id: 'byok-and-cancel',
    question: '自带 API Key 安全吗？点击「停止生成」后端真的会停吗？',
    answer:
      '用户的 API Key 走独立主密钥 AES-256-GCM 加密存库，接口返回一律脱敏，出站 Base URL 经防 SSRF 校验。生成链路基于 Spring WebFlux 纯响应式管道，前端点停止或断开连接时 cancel 信号会直接传播到上游 WebClient 请求，不再后台空转烧额度，也不会写入残缺记录。',
  },
  {
    id: 'acp-auto-iteration',
    question: '接入 ACP 之后怎么自动排查错误和迭代？AI 会乱改代码吗？',
    answer:
      '不会乱改。Phase 3 规划通过 ACP 连接 AI 编程助手，核心原则是「先看日志判用不用改，再决定动不动手」：读取后台最近异常、链路耗时和脱敏日志后，先由 AI 判断是不是真代码问题——上游模型限流、网络抖动或用户 Key 失效这类外部波动会直接记录原因、不建多余分支；只有确认是代码缺陷，或者评测优化在盲测题集上确实跑出正向提升时，才在独立分支草拟最小改动，最终必须经过人工审核才会生效。',
  },
  {
    id: 'phase-status',
    question: 'Phase 0 / 1 / 2 已经上线了什么，Phase 3 又打算怎么做？',
    answer:
      'Phase 0（安全底盘、加密 BYOK、IDOR/SSRF 防护、流式取消传播）、Phase 1（多级意图路由、中文双通道检索、JTokkit 真实账单、160 题真题集、离线校准与反馈收件箱）与 Phase 2（标准 ReAct 工具协议与上下文编排、多轮对话与指代消解、AST 父子章节拆表与显式 CAG、四分值解耦与 PG 单主 Wiki、响应式 Redis 工具类、Sandpack 实时预览与零 RCE 编译校验自修复）均已上线；Phase 3 规划双向 MCP 协议、人工审批断点、分层长期记忆、全链路追踪，以及接入 ACP 的报错排查与自动迭代闭环。注：云端异构 LLM Judge 实调需配置外部 Judge API Key 后触发。',
  },
]

const GITHUB_REPO_URL = 'https://github.com/kailaurie468-collab/DevKnowledge'

const QUICK_MODULE_LINKS = [
  { to: '/demos', label: 'AI Demo 生成' },
  { to: '/conversations', label: '多轮对话' },
  { to: '/knowledge', label: '知识检索' },
  { to: '/kb', label: '知识库 RAG' },
  { to: '/wiki', label: 'Wiki 3D 图谱' },
  { to: '/skills', label: 'Skills 构建' },
]

/**
 * DevKnowledge 独立展示首页（路由 `/`）
 * 暖纸与墨线视觉系统（Warm Paper & Crisp Ink），共 7 段编辑风结构，直通 `/workspace` 工作台。
 */
export function LandingPage() {
  const user = useAuthStore((s) => s.user)
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const [funTotalCount, setFunTotalCount] = useState<number | null>(null)
  const [funClickedToday, setFunClickedToday] = useState(false)
  const [funSubmitting, setFunSubmitting] = useState(false)
  const [notFunHovered, setNotFunHovered] = useState(false)
  const [notFunClicked, setNotFunClicked] = useState(false)
  const [notFunWiggling, setNotFunWiggling] = useState(false)
  const notFunTimerRef = useRef<number | null>(null)
  const notFunWiggleTimerRef = useRef<number | null>(null)
  const [openFaqId, setOpenFaqId] = useState<string | null>(FAQ_ENTRIES[0].id)

  // 直接打开 `/` 且已有登录态时，静默同步用户展示名
  useEffect(() => {
    if (isAuthenticated && !user) {
      useAuthStore.getState().loadProfile().catch(() => {})
    }
  }, [isAuthenticated, user])

  // 同步全站「确实好玩」总点击数与当前用户/访客今日点击状态（后端不可达时静默兜底）
  // 已有令牌但 profile 尚未水合完成时等待稳定，避免登录态水合前后重复触发两次请求
  const userId = user?.id ?? null
  const isProfileHydrating = isAuthenticated && !user
  useEffect(() => {
    if (isProfileHydrating) return
    let cancelled = false
    landingApi
      .getFunClicks()
      .then((res) => {
        if (cancelled) return
        setFunTotalCount(typeof res.totalCount === 'number' ? res.totalCount : 0)
        setFunClickedToday(Boolean(res.clickedToday))
      })
      .catch(() => {
        // 静态预览或后端未启动时保持静默，不打断展示页浏览
      })
    return () => {
      cancelled = true
    }
  }, [isAuthenticated, isProfileHydrating, userId])

  const handleFunClick = async () => {
    if (funClickedToday || funSubmitting) return
    setFunSubmitting(true)
    try {
      const res = await landingApi.clickFun()
      setFunTotalCount(typeof res.totalCount === 'number' ? res.totalCount : (funTotalCount ?? 0) + 1)
      setFunClickedToday(Boolean(res.clickedToday))
    } catch {
      // 网络异常时退化为本地当日已点提示，避免重复狂点
      setFunTotalCount((prev) => (prev ?? 0) + 1)
      setFunClickedToday(true)
    } finally {
      setFunSubmitting(false)
    }
  }

  // 组件卸载时清理「不好玩」恶搞按钮定时器，避免内存泄漏
  useEffect(() => {
    return () => {
      if (notFunTimerRef.current !== null) {
        window.clearTimeout(notFunTimerRef.current)
      }
      if (notFunWiggleTimerRef.current !== null) {
        window.clearTimeout(notFunWiggleTimerRef.current)
      }
    }
  }, [])

  // 恶搞彩蛋按钮：不触发任何后端请求，点击后维持调侃文案约 1.8 秒并轻度俏皮抖动
  const handleNotFunClick = () => {
    if (notFunTimerRef.current !== null) {
      window.clearTimeout(notFunTimerRef.current)
    }
    if (notFunWiggleTimerRef.current !== null) {
      window.clearTimeout(notFunWiggleTimerRef.current)
    }
    setNotFunClicked(true)
    setNotFunWiggling(true)
    notFunWiggleTimerRef.current = window.setTimeout(() => {
      setNotFunWiggling(false)
      notFunWiggleTimerRef.current = null
    }, 460)
    notFunTimerRef.current = window.setTimeout(() => {
      setNotFunClicked(false)
      notFunTimerRef.current = null
    }, 1800)
  }

  const isNotFunTeased = notFunHovered || notFunClicked

  const displayName = user?.displayName || user?.email || '已登录'
  const userInitial = (user?.displayName || user?.email || 'U').trim().charAt(0).toUpperCase()

  const scrollToTop = () => {
    window.scrollTo({ top: 0, behavior: 'smooth' })
  }

  const toggleFaq = (id: string) => {
    setOpenFaqId((prev) => (prev === id ? null : id))
  }

  return (
    <div className="lp-root">
      {/* ① 56px 粘性毛玻璃顶栏 */}
      <header className="lp-header">
        <div className="lp-container h-full flex items-center justify-between gap-2 sm:gap-3">
          <button
            type="button"
            onClick={scrollToTop}
            className="inline-flex items-center gap-1.5 sm:gap-2.5 shrink-0 cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--lp-blue)] focus-visible:outline-offset-4 rounded-lg"
          >
            <InkPortalMark size={24} className="shrink-0" />
            <span className="lp-serif text-[17px] sm:text-[20px] font-semibold tracking-[-0.02em] text-[var(--lp-ink)] whitespace-nowrap leading-none">
              DevKnowledge
            </span>
          </button>

          <div className="flex items-center gap-1.5 sm:gap-2.5 shrink-0">
            <ThemeToggle />

            {isAuthenticated ? (
              <Link
                to="/workspace"
                title={`已登录：${displayName}`}
                className="lp-btn-outline hidden sm:inline-flex pl-1 pr-3 py-1 text-[12.5px]"
              >
                <span className="w-5 h-5 rounded-full bg-[var(--lp-subtle)] border border-[var(--lp-line-strong)] text-[var(--lp-ink)] text-[10.5px] font-semibold inline-flex items-center justify-center shrink-0">
                  {userInitial}
                </span>
                <span className="max-w-[92px] truncate">{displayName}</span>
              </Link>
            ) : (
              <Link
                to="/login"
                className="lp-btn-outline px-2.5 sm:px-3.5 py-1 sm:py-1.5 text-[12px] sm:text-[12.5px] whitespace-nowrap"
              >
                登录
              </Link>
            )}

            <Link
              to="/workspace"
              className="lp-btn-ink px-3 sm:px-4 py-1 sm:py-1.5 text-[12px] sm:text-[12.5px] whitespace-nowrap"
            >
              进入工作台
            </Link>
          </div>
        </div>
      </header>

      {/* 左侧「歪七扭八」手绘便签章节导航 */}
      <LandingSideNav />

      <main>
        {/* ② Hero 首屏 */}
        <section id="top" className="lp-container pt-14 sm:pt-20 md:pt-24 pb-6 text-center scroll-mt-20">
          <div className="max-w-[820px] mx-auto space-y-5 sm:space-y-6">
            <h1
              className="lp-serif text-[var(--lp-ink)] font-medium tracking-[-0.028em] [text-wrap:balance]"
              style={{ fontSize: 'clamp(31px, 7.2vw, 72px)', lineHeight: 1.08 }}
            >
              看得见每一步推理的
              <br />
              知识实验工作台
            </h1>

            <p className="text-[15.5px] sm:text-[17px] text-[var(--lp-muted)] leading-[1.65] max-w-[580px] mx-auto [text-wrap:balance]">
              把多级意图路由、Hybrid RAG、LLM Wiki 双链与 ReAct 执行流放进一个极简单库系统，过程透明、改动可测。
            </p>

            {/* 调侃金句签条 + 「确实好玩 +N」与「不好玩」恶搞彩蛋按钮 */}
            <div className="pt-1 flex justify-center">
              <div className="lp-note-strip">
                <span className="text-[13px] sm:text-[14.5px] text-[var(--lp-ink)] font-medium leading-[1.55] [text-wrap:balance]">
                  在现代各种harness下，本站虽然没啥用，但是很好玩
                </span>
                <div className="inline-flex flex-wrap items-center justify-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => void handleFunClick()}
                    disabled={funClickedToday || funSubmitting}
                    data-clicked={funClickedToday ? 'true' : 'false'}
                    className="lp-fun-btn shrink-0"
                    title={
                      funClickedToday
                        ? '今天已经点过啦，每人每天限点 1 次，明天再来玩'
                        : '觉得好玩就点一下（每人每天限点 1 次，计入全站总数）'
                    }
                  >
                    {funClickedToday ? (
                      <FiCheck className="w-3.5 h-3.5" aria-hidden="true" />
                    ) : (
                      <FiSmile className="w-3.5 h-3.5" aria-hidden="true" />
                    )}
                    <span className="lp-mono">
                      {funClickedToday
                        ? funTotalCount !== null
                          ? `今日已赞 · ${funTotalCount}`
                          : '今日已赞'
                        : funTotalCount !== null && funTotalCount > 0
                          ? `确实好玩 · ${funTotalCount}`
                          : '确实好玩'}
                    </span>
                  </button>
                  <button
                    type="button"
                    onMouseEnter={() => setNotFunHovered(true)}
                    onMouseLeave={() => setNotFunHovered(false)}
                    onFocus={() => setNotFunHovered(true)}
                    onBlur={() => setNotFunHovered(false)}
                    onClick={handleNotFunClick}
                    data-teased={isNotFunTeased ? 'true' : 'false'}
                    data-wiggle={notFunWiggling ? 'true' : 'false'}
                    className="lp-not-fun-btn shrink-0"
                    title="你还真想点啊？"
                  >
                    <FiMeh className="w-3.5 h-3.5" aria-hidden="true" />
                    <span className="lp-mono">{isNotFunTeased ? '你还真想点啊？' : '不好玩'}</span>
                  </button>
                </div>
              </div>
            </div>
          </div>

          {/* 核心原创手绘墨水交互 SVG：DevKnowledge 知识实验传送门 */}
          <div className="mt-10 sm:mt-12">
            <HeroInkPortal />
          </div>

          {/* 克制的双操作入口 */}
          <div className="mt-8 sm:mt-10 flex flex-wrap items-center justify-center gap-3">
            <Link to="/workspace" className="lp-btn-ink px-7 py-3 text-[15px]">
              <span>进入工作台</span>
              <FiArrowRight className="w-4 h-4" aria-hidden="true" />
            </Link>
            <Link to="/conversations" className="lp-btn-outline px-6 py-3 text-[15px]">
              <span>多轮对话</span>
              <FiArrowUpRight className="w-4 h-4" aria-hidden="true" />
            </Link>
          </div>
        </section>

        {/* ③ Section 1：3 列墨线 Bento 卡片 + 居中衬线过渡句 */}
        <BentoFeaturesSection />

        {/* ④ Section 2：左 5 步堆叠墨线 Tab + 右侧底部淡出实时实验视窗 */}
        <InteractiveShowcaseSection />

        {/* ④.5 Section 2.5：ACP 读取与自动迭代闭环（Phase 3 演进规划） */}
        <AcpEvolutionSection />

        {/* ⑤ Section 3：全宽边缘渐隐技术栈跑马灯横带 */}
        <section id="stack" className="lp-section scroll-mt-20" aria-label="核心技术栈">
          <div className="lp-marquee-band">
            <div className="lp-marquee-track">
              {[0, 1].map((dup) => (
                <div key={dup} className="flex items-center shrink-0" aria-hidden={dup === 1}>
                  {MARQUEE_ITEMS.map((item) => (
                    <span
                      key={`${dup}-${item}`}
                      className="inline-flex items-center lp-serif text-[20px] sm:text-[23px] text-[var(--lp-muted)] tracking-[-0.01em] whitespace-nowrap"
                    >
                      <span className="px-5 sm:px-7">{item}</span>
                      <span className="text-[var(--lp-line-strong)] select-none" aria-hidden="true">
                        ·
                      </span>
                    </span>
                  ))}
                </div>
              ))}
            </div>
          </div>
        </section>

        {/* ⑥ Section 4：编辑风全宽墨线手风琴（核心设计直白问答） */}
        <section id="faq" className="lp-section scroll-mt-20">
          <div className="lp-container">
            <h2
              className="lp-serif text-[var(--lp-ink)] font-semibold tracking-[-0.02em] leading-[1.16] mb-8 sm:mb-10"
              style={{ fontSize: 'clamp(28px, 4vw, 40px)' }}
            >
              几个你可能想问的技术问题
            </h2>

            <div className="lp-faq-list">
              {FAQ_ENTRIES.map((item) => {
                const isOpen = openFaqId === item.id
                return (
                  <div key={item.id} className="lp-faq-item" data-open={isOpen}>
                    <button
                      type="button"
                      id={`lp-faq-btn-${item.id}`}
                      aria-expanded={isOpen}
                      aria-controls={`lp-faq-panel-${item.id}`}
                      onClick={() => toggleFaq(item.id)}
                      className="lp-faq-trigger"
                    >
                      <span className="lp-serif text-[20px] sm:text-[23px] font-medium leading-[1.35] tracking-[-0.015em]">
                        {item.question}
                      </span>
                      <span className="lp-faq-plus" aria-hidden="true">
                        +
                      </span>
                    </button>

                    <div
                      id={`lp-faq-panel-${item.id}`}
                      role="region"
                      aria-labelledby={`lp-faq-btn-${item.id}`}
                      className="lp-faq-panel"
                    >
                      <div className="lp-faq-panel-inner">
                        <p className="pb-6 pr-8 text-[15px] leading-[1.72] text-[var(--lp-muted)] max-w-[760px]">
                          {item.answer}
                        </p>
                      </div>
                    </div>
                  </div>
                )
              })}
            </div>
          </div>
        </section>

        {/* ⑦ Section 5：柔光居中 Closing CTA */}
        <section id="start" className="lp-closing-glow pt-20 pb-20 sm:pt-28 sm:pb-28 text-center scroll-mt-20">
          <div className="lp-container flex flex-col items-center">
            <InkPortalMark size={52} />

            <h2
              className="lp-serif text-[var(--lp-ink)] font-semibold tracking-[-0.025em] leading-[1.14] mt-6 max-w-[560px]"
              style={{ fontSize: 'clamp(30px, 4.6vw, 44px)' }}
            >
              推开门，进工作台亲手试试
            </h2>

            <p className="mt-3 text-[15.5px] text-[var(--lp-muted)] max-w-[460px] leading-[1.65]">
              上传一篇技术笔记、看一次意图分流轨迹，或者让 ReAct Agent 查完库再写段能跑的 Demo。
            </p>

            <Link
              to="/workspace"
              className="lp-btn-ink mt-8 w-full max-w-[320px] py-3.5 text-[15.5px]"
            >
              <span>进入工作台</span>
              <FiArrowRight className="w-4 h-4" aria-hidden="true" />
            </Link>

            {/* 5 个模块快捷入口链接 */}
            <nav
              aria-label="工作台模块快捷入口"
              className="mt-8 flex flex-wrap items-center justify-center gap-x-5 gap-y-2.5 text-[13.5px] text-[var(--lp-muted)]"
            >
              {QUICK_MODULE_LINKS.map((link) => (
                <Link
                  key={link.to}
                  to={link.to}
                  className="inline-flex items-center gap-1 hover:text-[var(--lp-ink)] transition-colors"
                >
                  <span>{link.label}</span>
                  <FiArrowUpRight className="w-3.5 h-3.5 opacity-65" aria-hidden="true" />
                </Link>
              ))}
            </nav>
          </div>
        </section>
      </main>

      {/* 极简单行 Footer */}
      <footer className="border-t border-[var(--lp-line)]">
        <div className="lp-container py-6 flex flex-col sm:flex-row items-center justify-between gap-3 text-[12.5px] text-[var(--lp-muted)]">
          <div className="flex items-center gap-2">
            <InkPortalMark size={20} className="shrink-0" />
            <span className="lp-serif text-[15px] font-semibold text-[var(--lp-ink)]">
              DevKnowledge
            </span>
            <span className="text-[var(--lp-line-strong)]" aria-hidden="true">
              ·
            </span>
            <span className="lp-mono text-[11px]">PG16 · WebFlux · React 19</span>
          </div>

          <div className="flex flex-wrap items-center justify-center gap-x-4 gap-y-2">
            <Link to="/workspace" className="hover:text-[var(--lp-ink)] transition-colors">
              工作台
            </Link>
            <Link to="/settings/rag-metrics" className="hover:text-[var(--lp-ink)] transition-colors">
              RAG 指标
            </Link>
            {!isAuthenticated && (
              <Link to="/login" className="hover:text-[var(--lp-ink)] transition-colors">
                登录
              </Link>
            )}
            <a
              href={GITHUB_REPO_URL}
              target="_blank"
              rel="noopener noreferrer"
              title={GITHUB_REPO_URL}
              className="inline-flex items-center gap-1.5 hover:text-[var(--lp-ink)] transition-colors"
            >
              <FiGithub className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
              <span className="lp-mono text-[12px]">github</span>
              <FiArrowUpRight className="w-3.5 h-3.5 opacity-65 shrink-0" aria-hidden="true" />
            </a>
          </div>
        </div>
      </footer>
    </div>
  )
}
