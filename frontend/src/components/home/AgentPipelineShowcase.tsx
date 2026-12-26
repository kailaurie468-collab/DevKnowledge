import {
  Fragment,
  useEffect,
  useState,
  type ComponentType,
  type CSSProperties,
  type KeyboardEvent,
} from 'react'
import { Link } from 'react-router-dom'
import {
  FiActivity,
  FiArrowRight,
  FiCheckCircle,
  FiCpu,
  FiDatabase,
  FiGitBranch,
  FiPause,
  FiPlay,
  FiShuffle,
  FiTerminal,
  FiZap,
} from 'react-icons/fi'
import { Badge, type BadgeVariant } from '@/components/ui/Badge'

interface TraceLogLine {
  ts: string
  tag: string
  message: string
}

interface PipelineNode {
  id: string
  step: string
  shortTitle: string
  title: string
  subtitle: string
  badgeVariant: BadgeVariant
  toneColorVar: string
  toneSoftVar: string
  toneBorderVar: string
  icon: ComponentType<{ className?: string; strokeWidth?: number; style?: CSSProperties }>
  latencyBudget: string
  stageTag: string
  summary: string
  stack: string[]
  highlights: string[]
  traceLines: TraceLogLine[]
  ctaLabel: string
  route: string
}

const AUTOPLAY_INTERVAL_MS = 5500

const PIPELINE_NODES: PipelineNode[] = [
  {
    id: 'intent-router',
    step: '01',
    shortTitle: '多级意图路由',
    title: '01 多级意图路由',
    subtitle: '规则预判 · 语义分流 · 按需检索',
    badgeVariant: 'accent',
    toneColorVar: 'var(--accent-primary)',
    toneSoftVar: 'var(--accent-primary-soft)',
    toneBorderVar: 'var(--accent-primary-border)',
    icon: FiShuffle,
    latencyBudget: '规则 < 5ms · 语义 ~30ms',
    stageTag: 'Stage 01 · Intent Router',
    summary:
      '先判断问题难度——简单寒暄直接答、查文档再翻库、写代码再调工具，避免每次提问都盲目翻全库，既降延迟又省 Token。',
    stack: [
      '规则快速匹配',
      'Embedding 语义分流',
      '多意图自动拆解',
      '闲聊直出降本',
    ],
    highlights: [
      '高频指令与简单问答毫秒级直判，不必每次都等检索与重排走完全程。',
      '同时涉及查文档与写代码的复合问题，自动拆成清晰步骤再交给对应模块。',
      '将与知识库无关的寒暄提前分流，避免无关上下文污染回答、浪费 Token。',
    ],
    traceLines: [
      { ts: '00:00.002', tag: 'QUERY', message: '“ViewModel 如何避免内存泄漏？”' },
      { ts: '00:00.028', tag: 'ROUTE', message: '命中语义路由 -> KB_RAG (conf=0.94, 26ms)' },
      { ts: '00:00.030', tag: 'NEXT', message: '跳过直答通道，转入 Hybrid RAG 混合检索' },
    ],
    ctaLabel: '体验知识检索',
    route: '/knowledge',
  },
  {
    id: 'hybrid-rag',
    step: '02',
    shortTitle: 'Hybrid RAG 混合检索',
    title: '02 Hybrid RAG 混合检索',
    subtitle: 'BM25 关键词 + 向量语义 · Reranker 精排',
    badgeVariant: 'sage',
    toneColorVar: 'var(--accent-sage)',
    toneSoftVar: 'var(--accent-sage-soft)',
    toneBorderVar: 'var(--accent-sage-border)',
    icon: FiDatabase,
    latencyBudget: '双路初筛 ~45ms · 精排 ~180ms',
    stageTag: 'Stage 02 · Hybrid RAG',
    summary:
      '关键词搜索（不错过精确类名和报错码）+ 向量语义搜索（理解换说法的提问）双路并行，经 RRF 融合后再由 Reranker 挑出最相关的 5 段。',
    stack: [
      'Jieba 中文/代码分词',
      'PG16 全文检索',
      'pgvector 向量检索',
      'RRF 双路融合',
      'Reranker 精排打分',
      '代码块防截断切分',
    ],
    highlights: [
      '全文检索盯紧精确报错码、API 与类名，向量检索理解同义改写，双路互补查得更准。',
      'Reranker 对候选片段二次打分，低于相关性阈值宁可如实拒答，不硬塞无关段落凑数。',
      '文档入库切分自动保护 Markdown 代码块和表格结构，避免代码示例被拦腰截断。',
    ],
    traceLines: [
      { ts: '00:00.044', tag: 'RECALL', message: 'BM25 召回 24 条 + pgvector 召回 24 条 (42ms)' },
      { ts: '00:00.051', tag: 'MERGE', message: 'RRF 去重合并 18 段 -> 送入 Reranker 精排' },
      { ts: '00:00.218', tag: 'TOP_K', message: '精选 Top 5 片段 (max_score=0.91, 代码块完整)' },
    ],
    ctaLabel: '体验知识库 RAG',
    route: '/kb',
  },
  {
    id: 'llm-wiki',
    step: '03',
    shortTitle: 'LLM Wiki 知识图谱',
    title: '03 LLM Wiki 知识图谱',
    subtitle: '结构化概念页 · 双向跳转 · 3D 脉络',
    badgeVariant: 'amber',
    toneColorVar: 'var(--accent-amber)',
    toneSoftVar: 'var(--accent-amber-soft)',
    toneBorderVar: 'var(--accent-amber-border)',
    icon: FiGitBranch,
    latencyBudget: '关联扩展 < 20ms · 3D 按需加载',
    stageTag: 'Stage 03 · LLM Wiki',
    summary:
      '把零散文档提前梳理成互相关联的结构化概念页，支持 [[双链]] 双向跳转和 3D 图谱查看知识脉络，跨文档的技术关系一目了然。',
    stack: [
      'LLM 概念抽取',
      '[[双链]] 双向跳转',
      '1-Hop 关联扩展',
      'PG16 关系存储',
      'Three.js 3D 懒加载',
    ],
    highlights: [
      '借鉴 Karpathy LLM Wiki 思路，上传文档自动沉淀为可维护的概念页，而非孤立文本块。',
      '命中核心知识点时沿双链向外多查一层，自动补齐上下游关联文档上下文。',
      'Three.js 3D 渲染引擎独立拆包按需加载，首页与常规页面零首屏体积负担。',
    ],
    traceLines: [
      { ts: '00:00.224', tag: 'MATCH', message: '[[ViewModel]] <-> [[SavedStateHandle]] <-> [[CoroutineScope]]' },
      { ts: '00:00.237', tag: 'GRAPH', message: '顺双链扩展 1 跳，带出 6 篇关联概念页 (13ms)' },
      { ts: '00:00.238', tag: 'CHUNK', message: 'WikiGraph3D 独立懒加载 · 展示页开销 0 KB' },
    ],
    ctaLabel: '浏览 Wiki 3D 图谱',
    route: '/wiki',
  },
  {
    id: 'react-harness',
    step: '04',
    shortTitle: 'ReAct Harness 执行',
    title: '04 ReAct Harness 执行',
    subtitle: '主动查库补资料 · SSE 流式 · 断连即停',
    badgeVariant: 'accent',
    toneColorVar: 'var(--accent-primary)',
    toneSoftVar: 'var(--accent-primary-soft)',
    toneBorderVar: 'var(--accent-primary-border)',
    icon: FiCpu,
    latencyBudget: 'TTFT < 600ms · 停止即断连',
    stageTag: 'Stage 04 · ReAct Harness',
    summary:
      '回答把握不足时主动查库补资料、边想边流式输出；点“停止”或关闭页面立刻取消后台连接，绝不空转烧 Token。',
    stack: [
      'ReAct 思考-查库-生成',
      'Spring Boot WebFlux',
      'boundedElastic 隔离',
      'SSE 取消信号联动',
      '步数与预算护栏',
    ],
    highlights: [
      '面对不确定的技术细节不靠硬编，主动调用检索工具翻查项目文档，有依据再下笔。',
      '页面点击“停止”或关闭标签页时，WebFlux 响应式流立即 cancel 上游请求停止计费。',
      '阻塞式数据库查询隔离在独立线程池，多用户并发流式生成也不会拖慢整站响应。',
    ],
    traceLines: [
      { ts: '00:00.410', tag: 'REACT', message: 'Step 2 把握不足 -> 调用 search_kb("ViewModel 泄漏示例")' },
      { ts: '00:00.562', tag: 'GROUND', message: '读取 3 段依据笔记 -> 启动流式 Demo 代码输出' },
      { ts: '00:00.598', tag: 'STREAM', message: 'SSE 首字 598ms · abort_guard=active (断连即停)' },
    ],
    ctaLabel: '启动 AI Demo 生成',
    route: '/demos',
  },
  {
    id: 'eval-suite',
    step: '05',
    shortTitle: '自动化评测体系',
    title: '05 自动化评测体系',
    subtitle: '标准真题集 · 编译器校验 · 回归对比',
    badgeVariant: 'slate',
    toneColorVar: 'var(--accent-slate)',
    toneSoftVar: 'var(--accent-slate-soft)',
    toneBorderVar: 'var(--accent-slate-border)',
    icon: FiActivity,
    latencyBudget: '回归集 < 30s · 改动即验',
    stageTag: 'Stage 05 · Auto Eval',
    summary:
      '用带标准答案的真题集 + 编译器自动校验生成代码，每次改动跑一次对比，防止修好一个 bug 搞坏旧功能。',
    stack: [
      'Golden 真题回归集',
      'Promptfoo 自动评测',
      '编译器静态校验',
      '跨模型交叉打分',
      '线上指标看板',
    ],
    highlights: [
      '评测集覆盖单点事实、跨文档推理、代码生成与库中无收录时的拒答四类真实场景。',
      '能靠程序客观判定的绝不靠猜：召回看分数、代码块是否完整且可编译由编译器把关。',
      '线上反馈的答偏案例经脱敏归因后可一键导出加入真题集，保证同类问题不再复发。',
    ],
    traceLines: [
      { ts: '00:12.400', tag: 'RECALL', message: '真题检索 Recall@5=92.0% · MRR=0.87 (基线 +4.2%)' },
      { ts: '00:18.920', tag: 'BUILD', message: '生成代码编译器校验 18/18 PASS · 0 截断报错' },
      { ts: '00:19.010', tag: 'DIFF', message: '回归对比 PASS · 旧用例 0 退化，允许合并' },
    ],
    ctaLabel: '查看 RAG 指标看板',
    route: '/settings/rag-metrics',
  },
]

/**
 * 首页交互式 5 阶段核心架构演示组件
 * 支持 5 节点点击切换、自动轮播（悬停/手动交互自动暂停）、键盘左右切换与流动数据光点动效
 */
export function AgentPipelineShowcase() {
  const [activeIndex, setActiveIndex] = useState(0)
  const [isAutoPlay, setIsAutoPlay] = useState(true)
  const [isHovered, setIsHovered] = useState(false)

  const activeNode = PIPELINE_NODES[activeIndex]
  const ActiveIcon = activeNode.icon
  const effectivePlaying = isAutoPlay && !isHovered

  useEffect(() => {
    if (!effectivePlaying) return
    const timer = window.setInterval(() => {
      setActiveIndex((prev) => (prev + 1) % PIPELINE_NODES.length)
    }, AUTOPLAY_INTERVAL_MS)
    return () => window.clearInterval(timer)
  }, [effectivePlaying])

  const handleSelectNode = (index: number) => {
    setActiveIndex(index)
    // 用户主动点击某个节点后暂停自动轮播，方便安心阅读检视面板
    setIsAutoPlay(false)
  }

  const handleKeyNav = (e: KeyboardEvent<HTMLDivElement>) => {
    if (e.key === 'ArrowRight') {
      e.preventDefault()
      setIsAutoPlay(false)
      setActiveIndex((prev) => (prev + 1) % PIPELINE_NODES.length)
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault()
      setIsAutoPlay(false)
      setActiveIndex((prev) => (prev - 1 + PIPELINE_NODES.length) % PIPELINE_NODES.length)
    }
  }

  return (
    <section
      aria-label="核心架构执行流程"
      className="space-y-4"
      onMouseEnter={() => setIsHovered(true)}
      onMouseLeave={() => setIsHovered(false)}
    >
      {/* 区块抬头与轮播控制 */}
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div className="space-y-1 min-w-0">
          <div className="inline-flex items-center gap-2 font-mono text-[11.5px] font-medium tracking-wide text-[var(--accent-primary)]">
            <FiZap className="w-3.5 h-3.5 shrink-0" />
            <span>CORE ARCHITECTURE · 5-STAGE PIPELINE</span>
          </div>
          <h2 className="font-editorial text-[22px] sm:text-[26px] font-medium tracking-[-0.02em] text-[var(--text-primary)]">
            一次提问的 5 阶段执行架构
          </h2>
          <p className="text-[13.5px] text-[var(--text-secondary)]">
            从意图分流、混合检索、知识图谱关联到 ReAct 执行与自动评测——点击任意节点，查看工程原理与实时运行日志。
          </p>
        </div>

        <div className="flex items-center gap-2 shrink-0">
          <span className="hidden sm:inline font-mono text-[11.5px] tabular-nums text-[var(--text-muted)]">
            {String(activeIndex + 1).padStart(2, '0')} / {String(PIPELINE_NODES.length).padStart(2, '0')}
          </span>
          <button
            type="button"
            onClick={() => setIsAutoPlay((prev) => !prev)}
            className="inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] hover:border-[var(--border-strong)] text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] transition-colors duration-150 cursor-pointer"
          >
            {isAutoPlay ? (
              <>
                <FiPause className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
                <span>{isHovered ? '悬停暂停' : '自动轮播'}</span>
              </>
            ) : (
              <>
                <FiPlay className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
                <span>继续轮播</span>
              </>
            )}
          </button>
        </div>
      </div>

      {/* 架构主舞台卡片 */}
      <div
        className="rounded-2xl border border-[var(--border-default)] bg-[var(--surface-card)] shadow-[var(--shadow-card)] overflow-hidden"
        onKeyDown={handleKeyNav}
      >
        {/* 上半区：5 节点拓扑与流动光点连接管线 */}
        <div className="relative px-3.5 py-4 sm:px-5 sm:py-5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] home-blueprint-grid">
          {/* 宽屏桌面端（xl+）：5 节点水平全展开轨道（Fragment 平铺，确保 5 张卡片像素级等宽） */}
          <div
            role="tablist"
            aria-label="架构执行阶段"
            className="hidden xl:flex items-stretch"
          >
            {PIPELINE_NODES.map((node, idx) => {
              const Icon = node.icon
              const isActive = idx === activeIndex
              const isPassed = idx < activeIndex
              const isLast = idx === PIPELINE_NODES.length - 1

              return (
                <Fragment key={node.id}>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={isActive}
                    onClick={() => handleSelectNode(idx)}
                    className={[
                      'group relative flex-1 min-w-0 text-left rounded-xl border p-3 transition-all duration-150 ease-[var(--ease-editorial)] cursor-pointer overflow-hidden',
                      isActive
                        ? 'bg-[var(--surface-card)] border-[var(--accent-primary)] shadow-[var(--shadow-card-hover)] animate-home-pulse'
                        : 'bg-[var(--surface-card)]/90 border-[var(--border-default)] hover:border-[var(--border-strong)] hover:bg-[var(--surface-card)]',
                    ].join(' ')}
                  >
                    {/* 顶部自动轮播进度细线 */}
                    {isActive && (
                      <span
                        key={`${node.id}-${effectivePlaying ? 'play' : 'pause'}`}
                        className={`absolute top-0 left-0 right-0 h-[2px] bg-[var(--accent-primary)] ${
                          effectivePlaying ? 'animate-home-progress' : 'opacity-75'
                        }`}
                        aria-hidden="true"
                      />
                    )}

                    <div className="flex items-center justify-between gap-2 mb-2">
                      <span
                        className="w-7 h-7 rounded-lg border inline-flex items-center justify-center shrink-0 transition-colors"
                        style={
                          isActive
                            ? {
                                backgroundColor: node.toneSoftVar,
                                borderColor: node.toneBorderVar,
                                color: node.toneColorVar,
                              }
                            : {
                                backgroundColor: 'var(--surface-subtle)',
                                borderColor: 'var(--border-subtle)',
                                color: 'var(--text-secondary)',
                              }
                        }
                      >
                        <Icon className="w-3.5 h-3.5" strokeWidth={1.9} />
                      </span>
                      <span
                        className={`font-mono text-[11px] font-medium tabular-nums ${
                          isActive ? 'text-[var(--accent-primary)]' : 'text-[var(--text-muted)]'
                        }`}
                      >
                        {node.step}
                      </span>
                    </div>

                    <div
                      className={`text-[13px] font-semibold leading-snug truncate ${
                        isActive
                          ? 'text-[var(--text-primary)]'
                          : 'text-[var(--text-primary)]/90 group-hover:text-[var(--accent-primary)]'
                      }`}
                    >
                      {node.shortTitle}
                    </div>
                    <div className="mt-0.5 text-[11px] text-[var(--text-muted)] truncate">
                      {node.subtitle}
                    </div>
                  </button>

                  {/* 节点间流动数据光点连接轨道 */}
                  {!isLast && (
                    <div
                      className="relative w-7 shrink-0 self-center h-6 flex items-center mx-0.5"
                      aria-hidden="true"
                    >
                      <div
                        className="relative w-full h-[2px] rounded-full overflow-hidden"
                        style={{
                          backgroundColor:
                            isPassed || isActive
                              ? 'color-mix(in srgb, var(--accent-primary) 32%, var(--border-default))'
                              : 'var(--border-default)',
                        }}
                      >
                        <span
                          className={`absolute top-0 bottom-0 w-4 rounded-full ${
                            idx % 2 === 0 ? 'animate-home-packet' : 'animate-home-packet-delayed'
                          }`}
                          style={{
                            background:
                              isPassed || isActive
                                ? 'linear-gradient(90deg, transparent, var(--accent-primary), transparent)'
                                : 'linear-gradient(90deg, transparent, var(--text-muted), transparent)',
                          }}
                        />
                      </div>
                      <svg
                        className="w-2.5 h-2.5 -ml-1 shrink-0"
                        viewBox="0 0 10 10"
                        fill="none"
                        style={{
                          color:
                            isPassed || isActive
                              ? 'var(--accent-primary)'
                              : 'var(--border-strong)',
                        }}
                      >
                        <path
                          d="M2.5 2L6.5 5L2.5 8"
                          stroke="currentColor"
                          strokeWidth="1.5"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                        />
                      </svg>
                    </div>
                  )}
                </Fragment>
              )
            })}
          </div>

          {/* 移动端 & 中等屏（< xl）：紧凑 5 节点连线索引条，适配 390px–1279px 零横向溢出 */}
          <div className="xl:hidden space-y-3" role="tablist" aria-label="架构执行阶段">
            <div className="flex items-center">
              {PIPELINE_NODES.map((node, idx) => {
                const Icon = node.icon
                const isActive = idx === activeIndex
                const isPassed = idx < activeIndex
                const isLast = idx === PIPELINE_NODES.length - 1

                return (
                  <Fragment key={node.id}>
                    <button
                      type="button"
                      role="tab"
                      aria-selected={isActive}
                      aria-label={node.title}
                      onClick={() => handleSelectNode(idx)}
                      className={[
                        'relative w-11 h-11 sm:w-[96px] md:w-[116px] lg:w-[156px] sm:h-auto sm:px-2 sm:py-2 rounded-xl border inline-flex flex-col items-center justify-center shrink-0 transition-all duration-150 cursor-pointer overflow-hidden',
                        isActive
                          ? 'bg-[var(--surface-card)] border-[var(--accent-primary)] shadow-[var(--shadow-card)] animate-home-pulse'
                          : 'bg-[var(--surface-card)]/90 border-[var(--border-default)] hover:border-[var(--border-strong)]',
                      ].join(' ')}
                    >
                      {isActive && (
                        <span
                          key={`compact-${node.id}-${effectivePlaying ? 'play' : 'pause'}`}
                          className={`absolute top-0 left-0 right-0 h-[2px] bg-[var(--accent-primary)] ${
                            effectivePlaying ? 'animate-home-progress' : 'opacity-75'
                          }`}
                          aria-hidden="true"
                        />
                      )}
                      <div className="inline-flex items-center gap-1">
                        <Icon
                          className="w-3.5 h-3.5 sm:w-4 sm:h-4"
                          strokeWidth={1.8}
                          style={{
                            color: isActive ? node.toneColorVar : 'var(--text-secondary)',
                          }}
                        />
                        <span
                          className={`font-mono text-[9px] sm:text-[10.5px] leading-none tabular-nums ${
                            isActive
                              ? 'text-[var(--accent-primary)] font-semibold'
                              : 'text-[var(--text-muted)]'
                          }`}
                        >
                          {node.step}
                        </span>
                      </div>
                      <span className="hidden sm:block mt-1 text-[11px] font-medium text-[var(--text-primary)] truncate max-w-full">
                        {node.shortTitle}
                      </span>
                    </button>

                    {!isLast && (
                      <div
                        className="relative flex-1 min-w-[8px] h-[2px] mx-0.5 sm:mx-1 rounded-full overflow-hidden"
                        style={{
                          backgroundColor:
                            isPassed || isActive
                              ? 'color-mix(in srgb, var(--accent-primary) 34%, var(--border-default))'
                              : 'var(--border-default)',
                        }}
                        aria-hidden="true"
                      >
                        <span
                          className={`absolute top-0 bottom-0 w-4 rounded-full ${
                            idx % 2 === 0 ? 'animate-home-packet' : 'animate-home-packet-delayed'
                          }`}
                          style={{
                            background:
                              isPassed || isActive
                                ? 'linear-gradient(90deg, transparent, var(--accent-primary), transparent)'
                                : 'linear-gradient(90deg, transparent, var(--text-muted), transparent)',
                          }}
                        />
                      </div>
                    )}
                  </Fragment>
                )
              })}
            </div>

            {/* 极小屏（< sm）当前节点胶囊提示 */}
            <div className="sm:hidden flex items-center justify-between gap-2 px-3 py-2 rounded-lg bg-[var(--surface-card)] border border-[var(--border-subtle)] text-xs">
              <span className="font-medium text-[var(--text-primary)] truncate">
                {activeNode.title}
              </span>
              <span className="text-[11px] text-[var(--text-muted)] shrink-0">
                点击节点切换
              </span>
            </div>
          </div>
        </div>

        {/* 下半区：Inspector 实时检视面板 */}
        <div
          key={activeNode.id}
          role="tabpanel"
          aria-label={activeNode.title}
          className="p-4 sm:p-6 grid grid-cols-1 lg:grid-cols-12 gap-5 lg:gap-6 animate-editorial-in"
        >
          {/* 左栏：工程原理解释与痛点解法 */}
          <div className="lg:col-span-7 space-y-4 min-w-0">
            <div className="flex flex-wrap items-center gap-2">
              <Badge variant={activeNode.badgeVariant} dot>
                {activeNode.stageTag}
              </Badge>
              <span className="inline-flex items-center gap-1.5 px-2.5 py-0.5 rounded-[6px] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[11.5px] text-[var(--text-secondary)]">
                <span>耗时预算：</span>
                <strong className="font-mono font-medium text-[var(--text-primary)]">
                  {activeNode.latencyBudget}
                </strong>
              </span>
            </div>

            <div className="space-y-1.5">
              <div className="flex items-center gap-2.5">
                <span
                  className="w-8 h-8 rounded-lg border inline-flex items-center justify-center shrink-0"
                  style={{
                    backgroundColor: activeNode.toneSoftVar,
                    borderColor: activeNode.toneBorderVar,
                    color: activeNode.toneColorVar,
                  }}
                >
                  <ActiveIcon className="w-4 h-4" strokeWidth={1.85} />
                </span>
                <h3 className="text-[17px] sm:text-[18px] font-semibold tracking-[-0.015em] text-[var(--text-primary)] leading-snug">
                  {activeNode.title}
                </h3>
              </div>
              <p className="text-[13.5px] sm:text-[14px] text-[var(--text-secondary)] leading-relaxed">
                {activeNode.summary}
              </p>
            </div>

            <div className="space-y-2 pt-0.5">
              <div className="text-[12px] font-medium text-[var(--text-muted)]">
                关键设计与解决的痛点
              </div>
              <ul className="space-y-2">
                {activeNode.highlights.map((item) => (
                  <li
                    key={item}
                    className="flex items-start gap-2 text-[13px] sm:text-[13.5px] text-[var(--text-primary)]/90 leading-relaxed"
                  >
                    <FiCheckCircle
                      className="w-3.5 h-3.5 mt-1 shrink-0"
                      style={{ color: activeNode.toneColorVar }}
                    />
                    <span className="min-w-0">{item}</span>
                  </li>
                ))}
              </ul>
            </div>
          </div>

          {/* 右栏：核心技术栈 + 终端 trace.log 预览 + 直达入口 */}
          <div className="lg:col-span-5 flex flex-col justify-between gap-4 min-w-0">
            <div className="space-y-4">
              {/* 技术栈标签组 */}
              <div className="space-y-2">
                <div className="text-[12px] font-medium text-[var(--text-muted)]">
                  核心技术组件
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {activeNode.stack.map((tech) => (
                    <span
                      key={tech}
                      className="px-2.5 py-1 rounded-md text-[11.5px] font-medium bg-[var(--surface-elevated)] border border-[var(--border-default)] text-[var(--text-secondary)]"
                    >
                      {tech}
                    </span>
                  ))}
                </div>
              </div>

              {/* 精致终端日志预览卡片 */}
              <div className="rounded-xl border border-[var(--border-default)] bg-[var(--surface-code)] overflow-hidden">
                <div className="flex items-center justify-between px-3 py-2 border-b border-[var(--border-subtle)] bg-[var(--surface-subtle)]/65">
                  <div className="inline-flex items-center gap-1.5 font-mono text-[11px] font-medium text-[var(--text-secondary)]">
                    <FiTerminal className="w-3 h-3 text-[var(--accent-primary)] shrink-0" />
                    <span>trace.log</span>
                  </div>
                  <span className="inline-flex items-center gap-1.5 font-mono text-[10.5px] font-medium text-[var(--accent-sage)]">
                    <span className="w-1.5 h-1.5 rounded-full bg-[var(--accent-sage)]" />
                    <span>OK · TRACE</span>
                  </span>
                </div>
                <div className="p-3 space-y-2 font-mono text-[11.5px] leading-relaxed">
                  {activeNode.traceLines.map((line) => (
                    <div key={`${line.ts}-${line.tag}`} className="flex items-start gap-2 min-w-0">
                      <span className="text-[var(--text-muted)] tabular-nums shrink-0 select-none">
                        {line.ts}
                      </span>
                      <span
                        className="px-1.5 py-0.5 rounded text-[10px] font-semibold leading-none mt-0.5 shrink-0 select-none"
                        style={{
                          color: activeNode.toneColorVar,
                          backgroundColor: activeNode.toneSoftVar,
                        }}
                      >
                        {line.tag}
                      </span>
                      <span className="font-sans text-[12px] text-[var(--text-primary)]/90 break-words min-w-0">
                        {line.message}
                      </span>
                    </div>
                  ))}
                </div>
              </div>
            </div>

            {/* 直达体验按钮与前后步骤快速切换 */}
            <div className="flex flex-wrap items-center justify-between gap-3 pt-2 border-t border-[var(--border-subtle)]">
              <div className="flex items-center gap-1.5">
                {PIPELINE_NODES.map((node, idx) => (
                  <button
                    key={node.id}
                    type="button"
                    aria-label={`切换到 ${node.title}`}
                    onClick={() => handleSelectNode(idx)}
                    className={`h-1.5 rounded-full transition-all duration-150 cursor-pointer ${
                      idx === activeIndex
                        ? 'w-5 bg-[var(--accent-primary)]'
                        : 'w-1.5 bg-[var(--border-strong)] hover:bg-[var(--text-muted)]'
                    }`}
                  />
                ))}
              </div>

              <Link
                to={activeNode.route}
                className="group inline-flex items-center gap-1.5 px-3.5 py-2 rounded-lg bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-[var(--text-inverse)] text-xs font-medium transition-colors duration-150"
              >
                <span>{activeNode.ctaLabel}</span>
                <FiArrowRight className="w-3.5 h-3.5 transition-transform duration-150 group-hover:translate-x-0.5" />
              </Link>
            </div>
          </div>
        </div>
      </div>
    </section>
  )
}
