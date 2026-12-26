import { Link } from 'react-router-dom'
import {
  FiActivity,
  FiArrowUpRight,
  FiCpu,
  FiDatabase,
  FiGitBranch,
  FiLayers,
  FiLock,
  FiServer,
} from 'react-icons/fi'
import { Badge } from '@/components/ui/Badge'

/**
 * 首页核心技术矩阵卡片区（Bento Grid）
 * 以 12 列非对称卡片布局展示 DevKnowledge 六大工程能力：
 * 保留专业准确的技术标题与 Tag，正文直白讲透痛点，每张卡片内置纯 CSS / 轻量 SVG 微缩示意图。
 */
export function FrontierTechGrid() {
  return (
    <section aria-label="核心技术矩阵" className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div className="space-y-1 min-w-0">
          <div className="inline-flex items-center gap-2 font-mono text-[11.5px] font-medium tracking-wide text-[var(--accent-primary)]">
            <FiLayers className="w-3.5 h-3.5 shrink-0" />
            <span>TECH MATRIX · 6 CORE CAPABILITIES</span>
          </div>
          <h2 className="font-editorial text-[22px] sm:text-[26px] font-medium tracking-[-0.02em] text-[var(--text-primary)]">
            六大核心技术矩阵
          </h2>
          <p className="text-[13.5px] text-[var(--text-secondary)]">
            每一项能力都对应真实开发痛点，不堆砌空泛概念——点击任意卡片即可直接进入工作台实测。
          </p>
        </div>

        <Link
          to="/demos"
          className="inline-flex items-center gap-1 text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--accent-primary)] transition-colors"
        >
          <span>进入工作台实测</span>
          <FiArrowUpRight className="w-3.5 h-3.5" />
        </Link>
      </div>

      {/* 12 列非对称 Bento Grid */}
      <div className="grid grid-cols-1 md:grid-cols-12 gap-4">
        {/* 卡片 1（7 列）：ReAct Harness & 上下文预算控制 */}
        <Link
          to="/demos"
          className="group md:col-span-7 rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] hover:border-[var(--accent-primary-border)] hover:shadow-[var(--shadow-card-hover)] transition-all duration-150 ease-[var(--ease-editorial)] flex flex-col justify-between gap-4 min-w-0"
        >
          <div className="space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="inline-flex items-center gap-2.5 min-w-0">
                <span className="w-9 h-9 rounded-lg bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] inline-flex items-center justify-center shrink-0">
                  <FiCpu className="w-[18px] h-[18px]" strokeWidth={1.75} />
                </span>
                <div className="min-w-0">
                  <h3 className="text-[15.5px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors truncate">
                    ReAct Harness & 上下文预算控制
                  </h3>
                  <div className="text-[11.5px] text-[var(--text-muted)]">
                    主动查库补资料 · SSE 流式吐字 · 停止即断连
                  </div>
                </div>
              </div>
              <div className="flex items-center gap-1.5">
                <Badge variant="accent" dot>
                  ReAct Agent
                </Badge>
                <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] group-hover:translate-x-0.5 group-hover:-translate-y-0.5 transition-transform duration-150" />
              </div>
            </div>

            <p className="text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
              回答把握不足时不硬编，先调用工具查知识库补齐依据，再边思考边流式输出；同时把大模型有限的上下文窗口分块控预算，避免长内容挤丢关键规则。
            </p>
          </div>

          {/* 微可视化：上下文窗口预算分配 */}
          <div className="space-y-2.5 pt-1">
            <div className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-3 space-y-2">
              <div className="flex items-center justify-between gap-2 text-[11px] text-[var(--text-muted)]">
                <span className="font-mono font-medium text-[var(--text-secondary)]">
                  Context Budget 窗口分配
                </span>
                <span className="tabular-nums text-[var(--text-muted)]">
                  固定系统前缀可复用缓存
                </span>
              </div>
              <div className="h-2.5 w-full rounded-full bg-[var(--surface-subtle)] overflow-hidden flex gap-0.5 p-[1px]">
                <div
                  className="h-full rounded-l-full bg-[var(--accent-primary)]/85 transition-opacity group-hover:opacity-100"
                  style={{ width: '24%' }}
                  title="系统规则"
                />
                <div
                  className="h-full bg-[var(--accent-sage)]/85"
                  style={{ width: '36%' }}
                  title="检索召回片段"
                />
                <div
                  className="h-full bg-[var(--accent-amber)]/85"
                  style={{ width: '22%' }}
                  title="工具返回观测"
                />
                <div
                  className="h-full rounded-r-full bg-[var(--accent-slate)]/45"
                  style={{ width: '18%' }}
                  title="生成输出预留"
                />
              </div>
              <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-[var(--text-muted)]">
                <span className="inline-flex items-center gap-1">
                  <span className="w-2 h-2 rounded-full bg-[var(--accent-primary)]/85" />
                  系统规则 24%
                </span>
                <span className="inline-flex items-center gap-1">
                  <span className="w-2 h-2 rounded-full bg-[var(--accent-sage)]/85" />
                  知识召回 36%
                </span>
                <span className="inline-flex items-center gap-1">
                  <span className="w-2 h-2 rounded-full bg-[var(--accent-amber)]/85" />
                  工具结果 22%
                </span>
                <span className="inline-flex items-center gap-1">
                  <span className="w-2 h-2 rounded-full bg-[var(--accent-slate)]/55" />
                  输出预留 18%
                </span>
              </div>
            </div>
          </div>
        </Link>

        {/* 卡片 2（5 列）：Hybrid RAG 混合检索与精排 */}
        <Link
          to="/kb"
          className="group md:col-span-5 rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] hover:border-[var(--accent-sage-border)] hover:shadow-[var(--shadow-card-hover)] transition-all duration-150 ease-[var(--ease-editorial)] flex flex-col justify-between gap-4 min-w-0"
        >
          <div className="space-y-3">
            <div className="flex items-start justify-between gap-2">
              <span className="w-9 h-9 rounded-lg bg-[var(--accent-sage-soft)] border border-[var(--accent-sage-border)] text-[var(--accent-sage)] inline-flex items-center justify-center shrink-0">
                <FiDatabase className="w-[18px] h-[18px]" strokeWidth={1.75} />
              </span>
              <div className="flex items-center gap-1.5">
                <Badge variant="sage">Hybrid RAG</Badge>
                <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-sage)] group-hover:translate-x-0.5 group-hover:-translate-y-0.5 transition-transform duration-150" />
              </div>
            </div>

            <div>
              <h3 className="text-[15.5px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-sage)] transition-colors">
                Hybrid RAG 混合检索与精排
              </h3>
              <p className="mt-1 text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
                只靠语义容易漏掉精确报错码和类名，只靠关键词又听不懂换说法的提问。Jieba 全文检索与 pgvector 向量检索双路并行，再经 RRF 融合与 Reranker 精排挑准。
              </p>
            </div>
          </div>

          {/* 微可视化：双路召回与精排增益 */}
          <div className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-3 space-y-2 text-[11.5px]">
            <div className="flex items-center justify-between gap-2">
              <span className="text-[var(--text-muted)] shrink-0">BM25 关键词</span>
              <div className="flex-1 min-w-[36px] max-w-[110px] h-1.5 rounded-full bg-[var(--surface-subtle)] overflow-hidden">
                <div className="h-full w-[78%] rounded-full bg-[var(--accent-slate)]/75" />
              </div>
              <span className="font-mono tabular-nums text-[var(--text-secondary)] shrink-0">0.78</span>
            </div>
            <div className="flex items-center justify-between gap-2">
              <span className="text-[var(--text-muted)] shrink-0">pgvector 语义</span>
              <div className="flex-1 min-w-[36px] max-w-[110px] h-1.5 rounded-full bg-[var(--surface-subtle)] overflow-hidden">
                <div className="h-full w-[85%] rounded-full bg-[var(--accent-amber)]/75" />
              </div>
              <span className="font-mono tabular-nums text-[var(--text-secondary)] shrink-0">0.85</span>
            </div>
            <div className="flex items-center justify-between gap-2 pt-1 border-t border-[var(--border-subtle)]">
              <span className="font-mono text-[var(--accent-sage)] font-medium shrink-0">RRF + Reranker</span>
              <div className="flex-1 min-w-[36px] max-w-[110px] h-1.5 rounded-full bg-[var(--surface-subtle)] overflow-hidden">
                <div className="h-full w-[94%] rounded-full bg-[var(--accent-sage)]" />
              </div>
              <span className="font-mono tabular-nums font-semibold text-[var(--accent-sage)] shrink-0">0.94</span>
            </div>
          </div>
        </Link>

        {/* 卡片 3（5 列）：LLM Wiki 双链与 3D 知识图谱 */}
        <Link
          to="/wiki"
          className="group md:col-span-5 rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] hover:border-[var(--accent-amber-border)] hover:shadow-[var(--shadow-card-hover)] transition-all duration-150 ease-[var(--ease-editorial)] flex flex-col justify-between gap-4 min-w-0"
        >
          <div className="space-y-3">
            <div className="flex items-start justify-between gap-2">
              <span className="w-9 h-9 rounded-lg bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-[var(--accent-amber)] inline-flex items-center justify-center shrink-0">
                <FiGitBranch className="w-[18px] h-[18px]" strokeWidth={1.75} />
              </span>
              <div className="flex items-center gap-1.5">
                <Badge variant="amber">LLM Wiki</Badge>
                <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-amber)] group-hover:translate-x-0.5 group-hover:-translate-y-0.5 transition-transform duration-150" />
              </div>
            </div>

            <div>
              <h3 className="text-[15.5px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-amber)] transition-colors">
                LLM Wiki 双链与 3D 知识图谱
              </h3>
              <p className="mt-1 text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
                把零散上传的文档自动梳理成带 [[双链]] 的结构化概念页，查一个概念即可顺带拉出上下游关联，还支持切换到 Three.js 3D 视图查看知识脉络。
              </p>
            </div>
          </div>

          {/* 微可视化：纯 SVG 轻量迷你双链拓扑图（零 Three.js 首屏成本） */}
          <div className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] px-3 py-2.5 flex items-center justify-between gap-2.5 min-w-0">
            <svg
              viewBox="0 0 180 68"
              className="flex-1 min-w-0 max-w-[175px] h-[60px]"
              fill="none"
              aria-hidden="true"
            >
              {/* 连边 */}
              <g stroke="var(--border-strong)" strokeWidth="1.2" strokeDasharray="3 3">
                <line x1="28" y1="36" x2="84" y2="30" />
                <line x1="84" y1="30" x2="144" y2="18" />
                <line x1="84" y1="30" x2="150" y2="50" />
                <line x1="84" y1="30" x2="54" y2="56" />
                <line x1="28" y1="36" x2="54" y2="56" />
                <line x1="144" y1="18" x2="150" y2="50" />
              </g>
              {/* 普通节点 */}
              <circle cx="28" cy="36" r="5" fill="var(--surface-card)" stroke="var(--accent-slate)" strokeWidth="1.6" />
              <circle cx="54" cy="56" r="4.5" fill="var(--surface-card)" stroke="var(--accent-sage)" strokeWidth="1.6" />
              <circle cx="144" cy="18" r="5.5" fill="var(--surface-card)" stroke="var(--accent-amber)" strokeWidth="1.6" />
              <circle cx="150" cy="50" r="4.5" fill="var(--surface-card)" stroke="var(--accent-primary)" strokeWidth="1.6" />
              {/* 中心核心节点 */}
              <g className="animate-home-float">
                <circle cx="84" cy="30" r="12" fill="var(--accent-amber-soft)" />
                <circle cx="84" cy="30" r="6.5" fill="var(--accent-amber)" />
              </g>
            </svg>
            <div className="text-right space-y-1 text-[11px] text-[var(--text-muted)] shrink-0">
              <div className="font-mono text-[var(--text-primary)] font-medium">[[WikiLinks]] 双向跳转</div>
              <div>1-Hop 关联扩展</div>
              <div className="text-[var(--accent-amber)]">Three.js 按需懒加载</div>
            </div>
          </div>
        </Link>

        {/* 卡片 4（7 列）：自动化评测与回归检验 */}
        <Link
          to="/settings/rag-metrics"
          className="group md:col-span-7 rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] hover:border-[var(--accent-slate-border)] hover:shadow-[var(--shadow-card-hover)] transition-all duration-150 ease-[var(--ease-editorial)] flex flex-col justify-between gap-4 min-w-0"
        >
          <div className="space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="inline-flex items-center gap-2.5 min-w-0">
                <span className="w-9 h-9 rounded-lg bg-[var(--accent-slate-soft)] border border-[var(--accent-slate-border)] text-[var(--accent-slate)] inline-flex items-center justify-center shrink-0">
                  <FiActivity className="w-[18px] h-[18px]" strokeWidth={1.75} />
                </span>
                <div className="min-w-0">
                  <h3 className="text-[15.5px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-slate)] transition-colors truncate">
                    自动化评测与回归检验
                  </h3>
                  <div className="text-[11.5px] text-[var(--text-muted)]">
                    Golden 真题集 · Promptfoo 评测驱动 · 编译器自动把关
                  </div>
                </div>
              </div>
              <div className="flex items-center gap-1.5">
                <Badge variant="slate" dot>
                  Auto Eval
                </Badge>
                <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-slate)] group-hover:translate-x-0.5 group-hover:-translate-y-0.5 transition-transform duration-150" />
              </div>
            </div>

            <p className="text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
              优化 AI 不靠主观感觉：用带标准答案的真题集衡量检索召回与排序，用编译器校验生成代码能否编过，每次改动跑一次对比，防止修好一个 bug 弄坏旧功能。
            </p>
          </div>

          {/* 微可视化：四类核心评测维度 */}
          <div className="grid grid-cols-2 sm:grid-cols-4 gap-2">
            {[
              { tag: '单点事实', metric: 'Recall@5 召回', tone: 'var(--accent-slate)' },
              { tag: '跨文档推理', metric: 'MRR 排序精度', tone: 'var(--accent-amber)' },
              { tag: '代码生成', metric: '编译器自动校验', tone: 'var(--accent-primary)' },
              { tag: '无依据提问', metric: '诚实拒答不编造', tone: 'var(--accent-sage)' },
            ].map((item) => (
              <div
                key={item.tag}
                className="rounded-lg bg-[var(--surface-elevated)] border border-[var(--border-subtle)] px-2.5 py-2 space-y-0.5"
              >
                <div className="text-[11px] font-medium text-[var(--text-primary)] truncate">
                  {item.tag}
                </div>
                <div
                  className="text-[11px] font-medium truncate"
                  style={{ color: item.tone }}
                >
                  {item.metric}
                </div>
              </div>
            ))}
          </div>
        </Link>

        {/* 卡片 5（6 列）：Skills 模块化按需加载 */}
        <Link
          to="/skills"
          className="group md:col-span-6 rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] hover:border-[var(--border-strong)] hover:shadow-[var(--shadow-card-hover)] transition-all duration-150 ease-[var(--ease-editorial)] flex flex-col justify-between gap-4 min-w-0"
        >
          <div className="space-y-3">
            <div className="flex items-start justify-between gap-2">
              <span className="w-9 h-9 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--text-primary)] inline-flex items-center justify-center shrink-0">
                <FiLayers className="w-[18px] h-[18px]" strokeWidth={1.75} />
              </span>
              <div className="flex items-center gap-1.5">
                <Badge variant="neutral">SKILL.md</Badge>
                <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] group-hover:translate-x-0.5 group-hover:-translate-y-0.5 transition-transform duration-150" />
              </div>
            </div>

            <div>
              <h3 className="text-[15.5px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors">
                Skills 模块化按需加载
              </h3>
              <p className="mt-1 text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
                把几十份领域规范一次塞进提示词既烧 Token 又容易让模型分心。借鉴 SKILL.md 机制，平时仅保留轻量技能清单，命中具体任务再按需展开操作步骤。
              </p>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-1.5 text-[11.5px]">
            <span className="px-2.5 py-1 rounded-md bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--text-secondary)]">
              轻量清单常驻
            </span>
            <span className="text-[var(--text-muted)]">→</span>
            <span className="px-2.5 py-1 rounded-md bg-[var(--surface-elevated)] border border-[var(--border-subtle)] text-[var(--text-secondary)]">
              命中任务触发
            </span>
            <span className="text-[var(--text-muted)]">→</span>
            <span className="px-2.5 py-1 rounded-md bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] font-medium">
              按需加载完整步骤
            </span>
          </div>
        </Link>

        {/* 卡片 6（6 列）：Single-DB PG16 与 Reactive 全栈 */}
        <Link
          to="/settings/ai"
          className="group md:col-span-6 rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] p-5 shadow-[var(--shadow-card)] hover:border-[var(--border-strong)] hover:shadow-[var(--shadow-card-hover)] transition-all duration-150 ease-[var(--ease-editorial)] flex flex-col justify-between gap-4 min-w-0"
        >
          <div className="space-y-3">
            <div className="flex items-start justify-between gap-2">
              <span className="w-9 h-9 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--text-primary)] inline-flex items-center justify-center shrink-0">
                <FiServer className="w-[18px] h-[18px]" strokeWidth={1.75} />
              </span>
              <div className="flex items-center gap-1.5">
                <Badge variant="neutral">Full-Stack</Badge>
                <FiArrowUpRight className="w-4 h-4 text-[var(--text-muted)] group-hover:text-[var(--accent-primary)] group-hover:translate-x-0.5 group-hover:-translate-y-0.5 transition-transform duration-150" />
              </div>
            </div>

            <div>
              <h3 className="text-[15.5px] font-semibold text-[var(--text-primary)] group-hover:text-[var(--accent-primary)] transition-colors">
                Single-DB PG16 与 Reactive 全栈
              </h3>
              <p className="mt-1 text-[13.5px] text-[var(--text-secondary)] leading-relaxed">
                单个 PostgreSQL 16 同时扛下业务数据、全文搜索与 pgvector 向量存储，省去额外中间件；后端采用 Spring Boot WebFlux 跑流式推送，自带 API Key 全程 AES-256-GCM 加密。
              </p>
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 pt-1 text-[11px] text-[var(--text-muted)]">
            <div className="flex flex-wrap items-center gap-1.5 font-mono">
              <span className="px-2 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-secondary)]">
                WebFlux SSE
              </span>
              <span className="px-2 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-secondary)]">
                PG16 + pgvector
              </span>
              <span className="px-2 py-0.5 rounded bg-[var(--surface-subtle)] text-[var(--text-secondary)]">
                React 19
              </span>
            </div>
            <span className="inline-flex items-center gap-1 font-mono text-[var(--accent-sage)] font-medium">
              <FiLock className="w-3 h-3 shrink-0" />
              <span>BYOK · AES-256-GCM</span>
            </span>
          </div>
        </Link>
      </div>
    </section>
  )
}
