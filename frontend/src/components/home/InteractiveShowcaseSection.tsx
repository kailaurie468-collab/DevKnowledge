import { useEffect, useRef, useState, type KeyboardEvent } from 'react'
import { Link } from 'react-router-dom'
import { FiArrowUpRight, FiPause, FiPlay } from 'react-icons/fi'

interface ShowcaseTab {
  id: string
  num: string
  title: string
  subtitle: string
  status: string
  ctaLabel: string
  ctaTo: string
}

const SHOWCASE_TABS: ShowcaseTab[] = [
  {
    id: 'rewrite-route',
    num: '01',
    title: '提问改写与三级意图路由',
    subtitle: '会话锁防并发、指代消解改写追问，L0 规则 / L1 语义 / L3 兜底分流',
    status: '已上线',
    ctaLabel: '体验多轮对话',
    ctaTo: '/conversations',
  },
  {
    id: 'retrieval-cag',
    num: '02',
    title: '多通道召回与安全隔离',
    subtitle: 'AST 父子拆表混合检索、PG 单主 Wiki 双链，或显式全库精读 CAG',
    status: '已上线',
    ctaLabel: '打开知识库与图谱',
    ctaTo: '/kb',
  },
  {
    id: 'context-kv',
    num: '03',
    title: '上下文编排与 KV Cache 护航',
    subtitle: '静态前缀 + 固定工具 + 尾置轮次提示，配合 70% 水位两级减负稳住缓存',
    status: '已上线',
    ctaLabel: '查看会话缓存效率',
    ctaTo: '/conversations',
  },
  {
    id: 'react-sse',
    num: '04',
    title: 'ReAct 执行与流式防卡死',
    subtitle: '多工具并发原序回注、WebFlux 断连即停与全链路 SSE 心跳看门狗',
    status: '已上线',
    ctaLabel: '体验 AI Demo 生成',
    ctaTo: '/demos',
  },
  {
    id: 'verify-eval',
    num: '05',
    title: '沙箱自修复与评测闭环',
    subtitle: 'Sandpack 预览 + 静态编译有界自修，真实 KV 账单与 160 题黄金集回归',
    status: 'P0–P2 已上线',
    ctaLabel: '查看 RAG 与评测指标',
    ctaTo: '/settings/rag-metrics',
  },
]

const AUTO_INTERVAL_MS = 5600

function PreviewContent({ tab }: { tab: ShowcaseTab }) {
  if (tab.id === 'rewrite-route') {
    return (
      <div className="space-y-3.5">
        <div className="rounded-xl border-[1.5px] border-[var(--lp-ink)] bg-[var(--lp-art)] px-3.5 py-2.5 space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <span className="lp-mono text-[10px] text-[var(--lp-muted)] tracking-[0.06em]">
              FOLLOW-UP · 指代消解
            </span>
            <span className="lp-mono text-[9.5px] px-1.5 py-0.5 rounded bg-[var(--lp-subtle)] text-[var(--lp-ink-2)]">
              会话锁互斥
            </span>
          </div>
          <div className="text-[12.5px] text-[var(--lp-muted)]">
            原追问：「把它改成 Hilt 注入，怎么避免泄漏？」
          </div>
          <div className="text-[13px] font-medium text-[var(--lp-ink)] leading-snug">
            改写为：Android ViewModel 改用 @HiltViewModel 注入并避免 Activity 泄漏
          </div>
        </div>

        <hr className="lp-dashed-divider" />

        <div className="space-y-2">
          <div className="flex items-center justify-between text-[11px]">
            <span className="lp-mono text-[var(--lp-muted)]">ROUTING FUNNEL</span>
            <span className="lp-mono font-semibold text-[var(--lp-blue)]">
              L1 命中 · 92.9% 直截
            </span>
          </div>
          <div className="space-y-1.5">
            {[
              { step: 'L0 规则', detail: 'Slash / 显式模式 / 报错正则毫秒直判', state: '跳过', active: false },
              { step: 'L1 语义', detail: '原型向量匹配 -> kb_rag (0.94)', state: '命中', active: true },
              { step: 'L3 兜底', detail: '仅灰区升级 Fast 模型输出结构化路由', state: '省流', active: false },
              { step: '检索缓存', detail: 'Query 向量缓存 + PG semantic_cache', state: '就绪', active: false },
            ].map((row) => (
              <div
                key={row.step}
                className="flex items-center justify-between gap-2.5 rounded-[10px] px-3 py-2 border-[1.5px]"
                style={{
                  borderColor: row.active ? 'var(--lp-blue-border)' : 'var(--lp-line)',
                  background: row.active ? 'var(--lp-blue-soft)' : 'transparent',
                }}
              >
                <div className="min-w-0">
                  <div className="lp-mono text-[11px] font-semibold text-[var(--lp-ink)]">
                    {row.step}
                  </div>
                  <div className="text-[11.5px] text-[var(--lp-muted)] truncate">
                    {row.detail}
                  </div>
                </div>
                <span
                  className="lp-mono text-[10px] px-1.5 py-0.5 rounded shrink-0"
                  style={{
                    color: row.active ? 'var(--lp-blue)' : 'var(--lp-muted)',
                    background: row.active ? 'var(--lp-card)' : 'var(--lp-subtle)',
                  }}
                >
                  {row.state}
                </span>
              </div>
            ))}
          </div>
        </div>
      </div>
    )
  }

  if (tab.id === 'retrieval-cag') {
    return (
      <div className="space-y-3.5">
        <div className="flex flex-wrap items-center gap-1.5">
          <span className="lp-mono text-[10px] px-2.5 py-1 rounded-full bg-[var(--lp-blue-soft)] text-[var(--lp-blue)] border border-[var(--lp-blue-border)] font-semibold">
            AST 父子 RAG
          </span>
          <span className="lp-mono text-[10px] px-2.5 py-1 rounded-full bg-[var(--lp-subtle)] text-[var(--lp-ink-2)] border border-[var(--lp-line-strong)]">
            PG 单主 Wiki 双链
          </span>
          <span className="lp-mono text-[10px] px-2.5 py-1 rounded-full bg-[var(--lp-subtle)] text-[var(--lp-ink-2)] border border-[var(--lp-line-strong)]">
            显式全库 CAG
          </span>
        </div>

        <div className="space-y-1.5">
          {[
            { step: '双路召回', detail: 'Jieba BM25 全文 + pgvector 向量并行', state: '并行', active: true },
            { step: '子打分回父', detail: 'RRF + Reranker 精排，回溯完整父章节防断章', state: '命中', active: true },
            { step: 'Wiki 邻接', detail: '[[ViewModel]] 1-hop 双链扩展，3D 图谱懒加载', state: '可选', active: false },
            { step: '安全边界', detail: '包进 <reference_data> 不可信标签，防提示注入', state: '隔离', active: false },
          ].map((row) => (
            <div
              key={row.step}
              className="flex items-center justify-between gap-2.5 rounded-[10px] px-3 py-2 border-[1.5px]"
              style={{
                borderColor: row.active ? 'var(--lp-blue-border)' : 'var(--lp-line)',
                background: row.active ? 'var(--lp-blue-soft)' : 'transparent',
              }}
            >
              <div className="min-w-0">
                <div className="lp-mono text-[11px] font-semibold text-[var(--lp-ink)]">
                  {row.step}
                </div>
                <div className="text-[11.5px] text-[var(--lp-muted)] truncate">
                  {row.detail}
                </div>
              </div>
              <span
                className="lp-mono text-[10px] px-1.5 py-0.5 rounded shrink-0"
                style={{
                  color: row.active ? 'var(--lp-blue)' : 'var(--lp-muted)',
                  background: row.active ? 'var(--lp-card)' : 'var(--lp-subtle)',
                }}
              >
                {row.state}
              </span>
            </div>
          ))}
        </div>

        <hr className="lp-dashed-divider" />

        <div className="rounded-[10px] border-[1.5px] border-[var(--lp-ink)] bg-[var(--lp-art)] px-3 py-2.5 space-y-1">
          <div className="flex items-center justify-between gap-2">
            <span className="text-[12px] font-semibold text-[var(--lp-ink)]">
              小库直开全库精读 CAG
            </span>
            <span className="lp-mono text-[10px] text-[var(--lp-blue)]">零切片遗漏</span>
          </div>
          <p className="text-[11.5px] text-[var(--lp-muted)] leading-relaxed">
            整库正文确定性固化进静态前缀，首轮写入缓存，后续多轮追问直接复用前缀降本。
          </p>
        </div>
      </div>
    )
  }

  if (tab.id === 'context-kv') {
    return (
      <div className="space-y-3.5">
        <div className="flex items-center justify-between gap-2">
          <span className="lp-mono text-[10px] text-[var(--lp-muted)] tracking-[0.06em]">
            PREFIX KV CACHE · 静态在前
          </span>
          <span className="lp-mono text-[10px] px-2 py-0.5 rounded-full bg-[var(--lp-blue-soft)] text-[var(--lp-blue)] border border-[var(--lp-blue-border)]">
            云端 Action Masking
          </span>
        </div>

        {/* 静态缓存命中前缀区 */}
        <div className="rounded-xl border-[1.5px] border-[var(--lp-blue-border)] bg-[var(--lp-blue-soft)] p-3 space-y-1.5">
          <div className="flex items-center justify-between text-[10px] lp-mono text-[var(--lp-blue)] font-semibold">
            <span>缓存复用前缀（跨路由/模式逐字节不变）</span>
            <span>HIT</span>
          </div>
          {[
            { tag: 'tools', text: '固定声明 [search_knowledge_links, search_kb]' },
            { tag: 'system', text: '恒定规范 + 可选 Skill 方法论（无时间戳）' },
            { tag: 'history', text: 'Append-Only 纯净多轮对话（不含旧检索块）' },
          ].map((row) => (
            <div key={row.tag} className="flex items-baseline gap-2 text-[11.5px] leading-snug">
              <span className="lp-mono text-[10px] font-semibold text-[var(--lp-blue)] w-[46px] shrink-0">
                {row.tag}
              </span>
              <span className="text-[var(--lp-ink)]">{row.text}</span>
            </div>
          ))}
        </div>

        {/* 当轮动态尾部区 */}
        <div className="rounded-xl border-[1.5px] border-[var(--lp-ink)] bg-[var(--lp-art)] p-3 space-y-1.5">
          <div className="flex items-center justify-between text-[10px] lp-mono text-[var(--lp-muted)]">
            <span>当轮动态尾部（绝不落库）</span>
            <span>EPHEMERAL</span>
          </div>
          <div className="text-[11.5px] text-[var(--lp-ink-2)] leading-snug">
            <span className="lp-mono text-[10px] font-semibold text-[var(--lp-ink)] mr-1.5">
              turn_context
            </span>
            紧跟 reference_data 之后，按当轮策略引导模型精准取舍工具；禁用工具挂零 IO Handler 兜底。
          </div>
        </div>

        <hr className="lp-dashed-divider" />

        <div className="flex items-center justify-between gap-2 rounded-[10px] border border-[var(--lp-line-strong)] px-3 py-2 text-[11.5px]">
          <span className="text-[var(--lp-muted)]">
            <strong className="text-[var(--lp-ink)] font-semibold">70% 水位两级减负：</strong>
            先折叠超长旧工具输出，再按原子组压缩，报错轨迹永不裁剪。
          </span>
          <span className="lp-mono text-[10px] text-[var(--lp-ink)] shrink-0">JTokkit</span>
        </div>
      </div>
    )
  }

  if (tab.id === 'react-sse') {
    return (
      <div className="space-y-3.5">
        <div className="flex items-center justify-between">
          <span className="lp-mono text-[10.5px] text-[var(--lp-muted)] tracking-[0.06em]">
            SSE TRACE · LIVE STREAM
          </span>
          <span className="inline-flex items-center gap-1.5 lp-mono text-[10px] px-2 py-0.5 rounded-full bg-[var(--lp-blue-soft)] text-[var(--lp-blue)] border border-[var(--lp-blue-border)]">
            <span className="lp-dot" style={{ background: 'var(--lp-blue)' }} />
            WebFlux Mono/Flux
          </span>
        </div>

        <div className="rounded-xl border-[1.5px] border-[var(--lp-line-strong)] bg-[var(--lp-art)] p-3 space-y-2 lp-mono text-[11px]">
          {[
            { tag: 'route', msg: 'auto -> kb_rag (L1 · 0.94)', blue: true },
            { tag: 'tool', msg: '多工具并发调用 + 原序回注（零 .block()）', blue: false },
            { tag: 'ping', msg: '15s : ping 心跳保活 · 45s 有效载荷超时', blue: false },
            { tag: 'delta', msg: '安全 Markdown + KaTeX 公式流式输出', blue: true },
            { tag: 'usage', msg: '真实 prompt / cached_tokens 落库计量', blue: false },
          ].map((line) => (
            <div key={line.tag} className="flex items-start gap-2.5 leading-[1.45]">
              <span
                className="shrink-0 w-[42px] text-right font-semibold"
                style={{ color: line.blue ? 'var(--lp-blue)' : 'var(--lp-muted)' }}
              >
                {line.tag}
              </span>
              <span className="text-[var(--lp-ink-2)]">{line.msg}</span>
            </div>
          ))}
        </div>

        <hr className="lp-dashed-divider" />

        <div className="grid grid-cols-2 gap-2">
          <div className="rounded-[10px] border-[1.5px] border-[var(--lp-ink)] px-2.5 py-2 space-y-0.5">
            <div className="flex items-center justify-between gap-1">
              <span className="text-[11.5px] font-semibold text-[var(--lp-ink)]">断连即停</span>
              <span className="lp-mono text-[9.5px] px-1.5 py-0.5 rounded bg-[var(--lp-subtle)] text-[var(--lp-ink)]">
                ABORT
              </span>
            </div>
            <p className="text-[11px] text-[var(--lp-muted)] leading-snug">
              cancel 直传上游，不后台空转烧额度
            </p>
          </div>
          <div className="rounded-[10px] border-[1.5px] border-[var(--lp-line-strong)] px-2.5 py-2 space-y-0.5">
            <div className="flex items-center justify-between gap-1">
              <span className="text-[11.5px] font-semibold text-[var(--lp-ink)]">75s 看门狗</span>
              <span className="lp-mono text-[9.5px] px-1.5 py-0.5 rounded bg-[var(--lp-blue-soft)] text-[var(--lp-blue)]">
                RETRY
              </span>
            </div>
            <p className="text-[11px] text-[var(--lp-muted)] leading-snug">
              中途断流保留半成品并支持一键重试
            </p>
          </div>
        </div>
      </div>
    )
  }

  // verify-eval
  return (
    <div className="space-y-3.5">
      <div className="grid grid-cols-2 gap-2.5">
        <div className="rounded-xl border-[1.5px] border-[var(--lp-ink)] bg-[var(--lp-art)] px-3 py-2">
          <div className="lp-mono text-[9.5px] text-[var(--lp-muted)]">Hit@5 (v1 基线)</div>
          <div className="lp-mono text-[19px] font-semibold text-[var(--lp-blue)] leading-tight mt-0.5">
            0.9706
          </div>
        </div>
        <div className="rounded-xl border-[1.5px] border-[var(--lp-line-strong)] bg-[var(--lp-art)] px-3 py-2">
          <div className="lp-mono text-[9.5px] text-[var(--lp-muted)]">离线校准 Kappa</div>
          <div className="lp-mono text-[19px] font-semibold text-[var(--lp-ink)] leading-tight mt-0.5">
            0.9087
          </div>
        </div>
      </div>

      <div className="rounded-xl border-[1.5px] border-[var(--lp-line-strong)] bg-[var(--lp-art)] p-3 space-y-2 text-[11.5px]">
        <div className="flex items-start justify-between gap-2">
          <span className="font-semibold text-[var(--lp-ink)]">Sandpack 预览 + 静态编译自修</span>
          <span className="lp-mono text-[9.5px] text-[var(--lp-blue)] shrink-0">≤ 2 轮</span>
        </div>
        <p className="text-[var(--lp-muted)] leading-relaxed">
          前端懒加载 Sandpack 实时运行，后端 JavaParser / tsc 静态校验（不执行用户代码），报错一键回传自修；点踩与低分检索进收件箱反哺 160 题黄金集。
        </p>
      </div>

      <hr className="lp-dashed-divider" />

      <div className="space-y-1.5 text-[11.5px]">
        {[
          { phase: 'Phase 0', desc: '安全底盘 · 加密 BYOK · 断连即停', tag: '已上线', live: true },
          { phase: 'Phase 1', desc: '三级路由 · 160 题黄金集 · 收件箱', tag: '已上线', live: true },
          { phase: 'Phase 2', desc: '多轮对话 · KV 编排 · AST/CAG · 沙箱', tag: '已上线', live: true },
          { phase: 'Phase 3', desc: '双向 MCP · HITL · 记忆 · ACP 闭环', tag: '演进规划', live: false },
        ].map((item) => (
          <div key={item.phase} className="flex items-center justify-between gap-2">
            <div className="min-w-0 truncate">
              <span className="lp-mono font-semibold text-[var(--lp-ink)] mr-1.5">
                {item.phase}
              </span>
              <span className="text-[var(--lp-muted)]">{item.desc}</span>
            </div>
            <span
              className="lp-mono text-[9.5px] px-1.5 py-0.5 rounded-full shrink-0 border"
              style={{
                borderColor: item.live ? 'var(--lp-blue-border)' : 'var(--lp-line-strong)',
                color: item.live ? 'var(--lp-blue)' : 'var(--lp-muted)',
                background: item.live ? 'var(--lp-blue-soft)' : 'transparent',
              }}
            >
              {item.tag}
            </span>
          </div>
        ))}
      </div>
    </div>
  )
}

/**
 * Section 2：左 5 步堆叠链路墨线 Tab（01-05）+ 右侧粗墨框底部淡出实时实验视窗
 */
export function InteractiveShowcaseSection() {
  const [activeIndex, setActiveIndex] = useState(0)
  const [isPlaying, setIsPlaying] = useState(true)
  const [isHovering, setIsHovering] = useState(false)
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([])

  const effectivePlaying = isPlaying && !isHovering
  const currentTab = SHOWCASE_TABS[activeIndex]
  const totalStepsText = String(SHOWCASE_TABS.length).padStart(2, '0')

  useEffect(() => {
    if (!effectivePlaying) return
    const mq = window.matchMedia?.('(prefers-reduced-motion: reduce)')
    if (mq?.matches) return

    const timer = window.setInterval(() => {
      setActiveIndex((prev) => (prev + 1) % SHOWCASE_TABS.length)
    }, AUTO_INTERVAL_MS)
    return () => window.clearInterval(timer)
  }, [effectivePlaying, activeIndex])

  const handleSelect = (idx: number) => {
    setActiveIndex(idx)
    setIsPlaying(false)
  }

  const handleKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    let nextIdx: number | null = null
    if (e.key === 'ArrowDown' || e.key === 'ArrowRight') {
      nextIdx = (activeIndex + 1) % SHOWCASE_TABS.length
    } else if (e.key === 'ArrowUp' || e.key === 'ArrowLeft') {
      nextIdx = (activeIndex - 1 + SHOWCASE_TABS.length) % SHOWCASE_TABS.length
    } else if (e.key === 'Home') {
      nextIdx = 0
    } else if (e.key === 'End') {
      nextIdx = SHOWCASE_TABS.length - 1
    }
    if (nextIdx !== null) {
      e.preventDefault()
      setIsPlaying(false)
      setActiveIndex(nextIdx)
      tabRefs.current[nextIdx]?.focus()
    }
  }

  return (
    <section id="architecture" className="lp-section scroll-mt-20">
      <div className="lp-container">
        <div className="flex flex-wrap items-end justify-between gap-4 mb-8 sm:mb-10">
          <div className="space-y-2">
            <h2
              className="lp-serif text-[var(--lp-ink)] font-semibold tracking-[-0.02em] leading-[1.16]"
              style={{ fontSize: 'clamp(28px, 4vw, 40px)' }}
            >
              一次提问，内部发生了什么
            </h2>
            <p className="text-[15px] text-[var(--lp-muted)] max-w-[580px]">
              从收到追问到沙箱验证落库，点选左侧任意一步查看内部流水线；Phase 0–2 均已上线，Phase 3 清晰标注。
            </p>
          </div>

          <button
            type="button"
            onClick={() => setIsPlaying((p) => !p)}
            aria-label={isPlaying ? '暂停自动轮播' : '恢复自动轮播'}
            className="lp-btn-outline px-3.5 py-1.5 text-[12px] lp-mono shrink-0"
          >
            {isPlaying ? (
              <>
                <FiPause className="w-3.5 h-3.5" />
                <span>自动轮播</span>
              </>
            ) : (
              <>
                <FiPlay className="w-3.5 h-3.5" />
                <span>已暂停</span>
              </>
            )}
          </button>
        </div>

        <div
          className="lp-showcase-grid"
          onMouseEnter={() => setIsHovering(true)}
          onMouseLeave={() => setIsHovering(false)}
        >
          {/* 左侧 5 步堆叠链路 Tab */}
          <div
            role="tablist"
            aria-label="架构流程演示"
            aria-orientation="vertical"
            onKeyDown={handleKeyDown}
            className="flex flex-col gap-2.5"
          >
            {SHOWCASE_TABS.map((tab, idx) => {
              const selected = idx === activeIndex
              return (
                <button
                  key={tab.id}
                  ref={(el) => {
                    tabRefs.current[idx] = el
                  }}
                  id={`lp-tab-${tab.id}`}
                  type="button"
                  role="tab"
                  aria-selected={selected}
                  aria-controls={`lp-panel-${tab.id}`}
                  tabIndex={selected ? 0 : -1}
                  onClick={() => handleSelect(idx)}
                  className="lp-tab-item"
                >
                  <div className="flex items-baseline justify-between gap-3">
                    <div className="flex items-baseline gap-2.5 min-w-0">
                      <span
                        className="lp-mono text-[12px] font-semibold shrink-0"
                        style={{ color: selected ? 'var(--lp-blue)' : 'var(--lp-muted)' }}
                      >
                        {tab.num}
                      </span>
                      <span className="text-[15px] font-semibold tracking-[-0.015em] truncate">
                        {tab.title}
                      </span>
                    </div>
                    <span className="lp-mono text-[10.5px] text-[var(--lp-muted)] shrink-0">
                      {tab.status}
                    </span>
                  </div>
                  <p className="mt-1 pl-[27px] text-[13px] leading-[1.5] text-[var(--lp-muted)]">
                    {tab.subtitle}
                  </p>
                  {selected && isPlaying && (
                    <span
                      key={`${tab.id}-${activeIndex}`}
                      className={`lp-tab-progress-bar${isHovering ? ' is-paused' : ''}`}
                      aria-hidden="true"
                    />
                  )}
                </button>
              )
            })}
          </div>

          {/* 右侧顶部大圆角 3px 粗墨框、底部自然淡入背景的实时视窗 */}
          <div
            id={`lp-panel-${currentTab.id}`}
            role="tabpanel"
            aria-labelledby={`lp-tab-${currentTab.id}`}
            className="lp-preview-frame"
          >
            {/* 顶部装饰状态条 */}
            <div className="flex items-center justify-between gap-2 pb-3.5 mb-4 border-b border-[var(--lp-line)]">
              <div className="flex items-center gap-1.5" aria-hidden="true">
                <span className="w-2.5 h-2.5 rounded-full border-[1.5px] border-[var(--lp-ink)]" />
                <span className="w-2.5 h-2.5 rounded-full border-[1.5px] border-[var(--lp-line-strong)]" />
                <span className="w-2.5 h-2.5 rounded-full border-[1.5px] border-[var(--lp-line-strong)]" />
              </div>
              <span className="lp-mono text-[10.5px] text-[var(--lp-muted)]">
                STEP {currentTab.num} / {totalStepsText}
              </span>
            </div>

            <div key={currentTab.id} className="lp-panel-enter space-y-4">
              <div className="flex items-center justify-between gap-2">
                <div className="lp-serif text-[20px] font-semibold leading-tight text-[var(--lp-ink)]">
                  {currentTab.title}
                </div>
                <span className="w-1.5 h-6 rounded-full bg-[var(--lp-blue)] shrink-0" aria-hidden="true" />
              </div>

              <PreviewContent tab={currentTab} />

              <div className="pt-1.5">
                <Link
                  to={currentTab.ctaTo}
                  className="inline-flex items-center gap-1.5 text-[13px] font-medium text-[var(--lp-blue)] hover:underline underline-offset-4"
                >
                  <span>{currentTab.ctaLabel}</span>
                  <FiArrowUpRight className="w-3.5 h-3.5" />
                </Link>
              </div>

              {/* 装饰性占位行，让底部渐隐遮罩自然溶解而非裁切真实按钮 */}
              <div className="pt-3 space-y-2.5 opacity-45 pointer-events-none" aria-hidden="true">
                <hr className="lp-dashed-divider" />
                <div className="h-2.5 w-3/4 rounded-full bg-[var(--lp-subtle)]" />
                <div className="h-2.5 w-1/2 rounded-full bg-[var(--lp-subtle)]" />
              </div>
            </div>
          </div>
        </div>
      </div>
    </section>
  )
}
