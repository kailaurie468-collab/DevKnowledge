import { Link } from 'react-router-dom'

/**
 * Section 1：3 列墨线 Bento 卡片 + 居中衬线过渡句
 * 顶部嵌入 128px 微缩画框，直白讲清路由检索、客观评测与双链技能网三大设计
 */
export function BentoFeaturesSection() {
  return (
    <section id="capabilities" className="lp-section scroll-mt-20">
      <div className="lp-container">
        <h2
          className="lp-serif text-[var(--lp-ink)] font-semibold tracking-[-0.02em] leading-[1.16] max-w-[640px]"
          style={{ fontSize: 'clamp(28px, 4vw, 40px)' }}
        >
          不靠玄学堆提示词，
          <br />
          把每一步做成看得见的工程。
        </h2>

        <div className="mt-8 sm:mt-10 grid grid-cols-1 md:grid-cols-3 gap-[14px]">
          {/* 卡 1：倾斜虚线标签云 — 多级路由与混合检索 */}
          <Link to="/knowledge" className="lp-bento-card group">
            <div className="lp-art" aria-hidden="true">
              <div className="relative w-full h-full flex flex-col items-center justify-center gap-2.5 p-3">
                <div className="flex items-center gap-2">
                  <span
                    className="lp-dashed-chip lp-dashed-chip--a"
                    style={{ transform: 'rotate(-3deg)' }}
                  >
                    L0 规则
                  </span>
                  <span
                    className="lp-dashed-chip lp-dashed-chip--b lp-dashed-chip--blue"
                    style={{ transform: 'rotate(2.2deg)' }}
                  >
                    pgvector
                  </span>
                </div>
                <div className="flex items-center gap-2">
                  <span
                    className="lp-dashed-chip lp-dashed-chip--c"
                    style={{ transform: 'rotate(1.8deg)' }}
                  >
                    L1 语义
                  </span>
                  <span
                    className="lp-dashed-chip lp-dashed-chip--a"
                    style={{ transform: 'rotate(-2.4deg)' }}
                  >
                    BM25
                  </span>
                  <span
                    className="lp-dashed-chip lp-dashed-chip--b"
                    style={{ transform: 'rotate(2.6deg)' }}
                  >
                    Reranker
                  </span>
                </div>
              </div>
            </div>

            <div className="pt-4 px-1 flex flex-col gap-1.5 flex-1">
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-[16px] font-semibold tracking-[-0.015em] text-[var(--lp-ink)]">
                  多级路由与混合检索
                </h3>
                <span className="lp-mono text-[11px] text-[var(--lp-muted)]">01</span>
              </div>
              <p className="text-[14px] leading-[1.6] text-[var(--lp-muted)]">
                简单问题直答，查资料才翻库。关键词和向量双路并行召回，精确类名与换说法提问都不漏掉。
              </p>
            </div>
          </Link>

          {/* 卡 2：错位叠层通知卡 — 自动化评测与成本可观测 */}
          <Link to="/settings/rag-metrics" className="lp-bento-card group">
            <div className="lp-art" aria-hidden="true">
              <div className="w-full h-full flex flex-col items-center justify-center gap-1.5 px-2.5 py-2">
                {/* 顶层主卡：纵向流式排列防止窄中宽互相压字 */}
                <div
                  className="w-[94%] rounded-[9px] border-[1.5px] border-[var(--lp-ink)] bg-[var(--lp-card)] px-2.5 py-1.5 flex items-center justify-between gap-2 transition-transform duration-200 group-hover:-translate-y-0.5"
                  style={{ transform: 'translateX(-4px) rotate(-0.8deg)' }}
                >
                  <span className="inline-flex items-center gap-1.5 text-[10px] font-medium text-[var(--lp-ink)] min-w-0 truncate">
                    <span className="lp-dot" style={{ background: 'var(--lp-dot-green)' }} />
                    <span className="truncate">golden-v1</span>
                  </span>
                  <span className="lp-mono text-[9.5px] font-semibold text-[var(--lp-blue)] shrink-0 whitespace-nowrap">
                    Hit@5 97%
                  </span>
                </div>

                {/* 中层卡 */}
                <div
                  className="w-[94%] rounded-[9px] border-[1.5px] border-[var(--lp-line-strong)] bg-[var(--lp-card)] px-2.5 py-1.5 flex items-center justify-between gap-2 transition-transform duration-200 group-hover:translate-x-1"
                  style={{ transform: 'translateX(5px) rotate(0.7deg)' }}
                >
                  <span className="inline-flex items-center gap-1.5 text-[10px] text-[var(--lp-ink-2)] min-w-0 truncate">
                    <span className="lp-dot" style={{ background: 'var(--lp-dot-amber)' }} />
                    <span className="truncate">160 题校准</span>
                  </span>
                  <span className="lp-mono text-[9.5px] font-medium text-[var(--lp-ink)] shrink-0 whitespace-nowrap">
                    Kappa 0.91
                  </span>
                </div>

                {/* 底层错位卡 */}
                <div
                  className="w-[92%] rounded-[9px] border-[1.5px] border-[var(--lp-line-strong)] bg-[var(--lp-paper)] px-2.5 py-1.5 flex items-center justify-between gap-2 transition-transform duration-200 group-hover:translate-y-0.5"
                  style={{ transform: 'translateX(-2px) rotate(-0.5deg)' }}
                >
                  <span className="inline-flex items-center gap-1.5 text-[10px] text-[var(--lp-muted)] min-w-0 truncate">
                    <span className="lp-dot" style={{ background: 'var(--lp-dot-red)' }} />
                    <span className="truncate">JTokkit 账单</span>
                  </span>
                  <span className="lp-mono text-[9.5px] text-[var(--lp-muted)] shrink-0 whitespace-nowrap">
                    已接入
                  </span>
                </div>
              </div>
            </div>

            <div className="pt-4 px-1 flex flex-col gap-1.5 flex-1">
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-[16px] font-semibold tracking-[-0.015em] text-[var(--lp-ink)]">
                  自动化评测与成本账单
                </h3>
                <span className="lp-mono text-[11px] text-[var(--lp-muted)]">02</span>
              </div>
              <p className="text-[14px] leading-[1.6] text-[var(--lp-muted)]">
                优化不靠猜，每次改动看客观对比。真题集回归、离线校准与真实 Token 账单分开算得清清楚楚。
              </p>
            </div>
          </Link>

          {/* 卡 3：手绘墨线双链小图 + 分层胶囊 — LLM Wiki 双链与 Skills */}
          <Link to="/wiki" className="lp-bento-card group">
            <div className="lp-art" aria-hidden="true">
              <div className="relative w-full h-full flex flex-col items-center justify-center px-3 py-2 gap-1">
                <svg
                  viewBox="0 0 260 76"
                  fill="none"
                  className="w-full max-w-[250px] h-[74px]"
                >
                  {/* 手绘双链连线 */}
                  <path
                    d="M52 38C82 22 104 20 130 34C156 48 180 42 208 24"
                    stroke="var(--lp-ink)"
                    strokeWidth="1.6"
                    strokeDasharray="4 3"
                    strokeLinecap="round"
                  />
                  <path
                    d="M52 38C84 56 108 60 130 34C152 14 182 58 212 54"
                    stroke="var(--lp-line-strong)"
                    strokeWidth="1.4"
                    strokeLinecap="round"
                  />
                  {/* 左节点 */}
                  <rect
                    x="10"
                    y="24"
                    width="64"
                    height="26"
                    rx="13"
                    fill="var(--lp-card)"
                    stroke="var(--lp-ink)"
                    strokeWidth="1.6"
                  />
                  <text
                    x="42"
                    y="41"
                    textAnchor="middle"
                    fill="var(--lp-ink)"
                    fontSize="9.5"
                    fontFamily="var(--lp-font-mono)"
                  >
                    KB 文档
                  </text>
                  {/* 中心蓝标节点 */}
                  <rect
                    x="94"
                    y="20"
                    width="72"
                    height="28"
                    rx="14"
                    fill="var(--lp-blue-soft)"
                    stroke="var(--lp-blue)"
                    strokeWidth="1.8"
                  />
                  <text
                    x="130"
                    y="38"
                    textAnchor="middle"
                    fill="var(--lp-blue)"
                    fontSize="9.5"
                    fontWeight="600"
                    fontFamily="var(--lp-font-mono)"
                  >
                    [[Wiki]]
                  </text>
                  {/* 右上节点 */}
                  <rect
                    x="182"
                    y="10"
                    width="66"
                    height="24"
                    rx="12"
                    fill="var(--lp-card)"
                    stroke="var(--lp-ink)"
                    strokeWidth="1.5"
                  />
                  <text
                    x="215"
                    y="25.5"
                    textAnchor="middle"
                    fill="var(--lp-ink)"
                    fontSize="9"
                    fontFamily="var(--lp-font-mono)"
                  >
                    SKILL.md
                  </text>
                  {/* 右下节点 */}
                  <circle
                    cx="212"
                    cy="54"
                    r="8"
                    fill="var(--lp-paper)"
                    stroke="var(--lp-ink)"
                    strokeWidth="1.5"
                  />
                  <circle cx="212" cy="54" r="2.5" fill="var(--lp-blue)" />
                </svg>

                <div className="flex items-center gap-1.5">
                  <span className="lp-mono text-[9.5px] px-2 py-0.5 rounded-full border border-[var(--lp-line-strong)] bg-[var(--lp-card)] text-[var(--lp-muted)]">
                    知识图谱
                  </span>
                  <span className="lp-mono text-[9.5px] px-2 py-0.5 rounded-full border border-[var(--lp-ink)] bg-[var(--lp-card)] text-[var(--lp-ink)]">
                    按需加载
                  </span>
                  <span className="lp-mono text-[9.5px] px-2 py-0.5 rounded-full border border-[var(--lp-line-strong)] bg-[var(--lp-card)] text-[var(--lp-muted)]">
                    零冗余窗口
                  </span>
                </div>
              </div>
            </div>

            <div className="pt-4 px-1 flex flex-col gap-1.5 flex-1">
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-[16px] font-semibold tracking-[-0.015em] text-[var(--lp-ink)]">
                  LLM Wiki 双链与 Skills
                </h3>
                <span className="lp-mono text-[11px] text-[var(--lp-muted)]">03</span>
              </div>
              <p className="text-[14px] leading-[1.6] text-[var(--lp-muted)]">
                把零散文档织成可漫游的知识网，再把高频流程沉淀为技能卡片，按需加载不烧窗口。
              </p>
            </div>
          </Link>
        </div>

        {/* 居中 20px 衬线过渡句 */}
        <p className="lp-serif text-[20px] sm:text-[22px] text-[var(--lp-ink-2)] text-center mt-12 sm:mt-16 tracking-[-0.01em] leading-[1.45]">
          一个 PostgreSQL 16 单库，配上每步可见的 ReAct 引擎。
        </p>
      </div>
    </section>
  )
}
