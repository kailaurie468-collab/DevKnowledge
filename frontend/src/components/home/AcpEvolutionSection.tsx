import { useState } from 'react'
import { Link } from 'react-router-dom'
import { FiArrowRight, FiArrowUpRight, FiRefreshCw, FiShield } from 'react-icons/fi'

interface LoopStep {
  num: string
  title: string
  detail: string
  highlight?: boolean
}

interface ReceiptItem {
  dotColor: string
  badge: string
  title: string
  verdict: string
  verdictAccent?: boolean
  summary: string
}

interface AcpLoopTrack {
  id: string
  num: string
  label: string
  sourceLabel: string
  description: string
  steps: LoopStep[]
  receipts: ReceiptItem[]
  ctaLabel?: string
  ctaTo?: string
}

const ACP_LOOP_TRACKS: AcpLoopTrack[] = [
  {
    id: 'error-triage',
    num: '01',
    label: '线上报错先排查',
    sourceLabel: '异常记录 + 链路耗时 + 脱敏日志',
    description:
      '报错了不直接瞎改代码。定时或手动触发 ACP 后，先让 AI 结合报错堆栈、链路耗时和脱敏日志一起分析，看看到底用不用改代码。',
    steps: [
      {
        num: '01',
        title: '收集报错与日志',
        detail:
          '读取后台最近的异常记录，自动拼上当次请求的链路耗时和同时间段的脱敏服务端日志，也可一起参考用户反馈邮件。',
      },
      {
        num: '02',
        title: '先看用不用改代码',
        detail:
          '结合源码定位原因：如果是上游模型限流、网络抖动或用户自己的 Key 过期，直接标成不用改；只有真代码 Bug 才往下走。',
        highlight: true,
      },
      {
        num: '03',
        title: '真 Bug 才起草修复',
        detail:
          '确认是代码问题且能定位清楚，才新建独立分支写出最小修改方案并跑通单元测试，不会为偶发波动制造一堆废分支。',
      },
      {
        num: '04',
        title: '回写后台等你审核',
        detail:
          '把分析结论、日志依据和修改建议写回后台错误详情方便查看；同类错误会自动去重，所有改动都由人审核后再合入。',
      },
    ],
    receipts: [
      {
        dotColor: 'var(--lp-dot-green)',
        badge: '外部波动 · 不用改代码',
        title: '上游模型限流或用户 Key 失效',
        verdict: '无需改代码',
        summary: '结合日志确认是外部服务或凭据问题，直接记录结论并在一段时间内不再重复提醒，不建多余分支。',
      },
      {
        dotColor: 'var(--lp-blue)',
        badge: '代码缺陷 · 准备补丁',
        title: '空指针、并发冲突或流式中断异常',
        verdict: '已起草修复',
        verdictAccent: true,
        summary: '对照日志和代码找到出错位置，在独立分支完成最小修复并通过测试，等待人工审核确认。',
      },
    ],
  },
  {
    id: 'eval-driven',
    num: '02',
    label: '评测跑分自动优化',
    sourceLabel: '用户反馈 + 回归题库 + 历史跑分',
    description:
      '把平时攒下来的用户点赞、点踩和离线题库串起来：每次跑分下降或攒够新反馈，就让 AI 找出短板、提优化方案，用新旧分数对比说话。',
    steps: [
      {
        num: '01',
        title: '同步反馈到回归集',
        detail:
          '定时把管理员整理好的差评案例和优质点赞回答同步进回归测试集，自动去重后发起新一轮离线评测。',
      },
      {
        num: '02',
        title: '定位哪一环拉胯',
        detail:
          '成绩有回退时唤醒 AI，逐层排查是文档切分、检索权重、路由判断、提示词还是评测标准本身出了问题。',
        highlight: true,
      },
      {
        num: '03',
        title: '换一批新题盲测复查',
        detail:
          '在独立分支尝试调优方案，并用 AI 没见过的留存题集重新跑分，确保是真的变好了而不是靠背题刷分。',
      },
      {
        num: '04',
        title: '生成对比报告待确认',
        detail:
          '把改动内容和优化前后的分数对比展示在后台评测页，各项核心指标没有倒退才推荐采纳，由人工决定是否上线。',
      },
    ],
    receipts: [
      {
        dotColor: 'var(--lp-dot-amber)',
        badge: '防止刷分',
        title: '调优题集与留存盲测集分开',
        verdict: '盲测过关才算数',
        summary: 'AI 调优时看不到留存题面；除了查准率，还会盯紧拒答率、响应速度和 Token 花费不能变差。',
      },
      {
        dotColor: 'var(--lp-blue)',
        badge: '有据可查',
        title: '给出清晰改动与分数对比',
        verdict: '指标提升才推荐',
        verdictAccent: true,
        summary: '检索命中率、代码编译通过率和裁判打分同时变好，才会在后台标为推荐采纳。',
      },
    ],
    ctaLabel: '查看当前 RAG 评测指标',
    ctaTo: '/settings/rag-metrics',
  },
  {
    id: 'router-evolve',
    num: '03',
    label: '路由误判自动补充',
    sourceLabel: '误拒提问 + 历史路由题库',
    description:
      '遇到“明明该查库却被当成闲聊或拒答”的提问，不用一条条手动维护规则，由 AI 定期汇总提炼，审核后直接生效。',
    steps: [
      {
        num: '01',
        title: '汇总被误拒的真实提问',
        detail:
          '定期把收件箱里被误拒或拿不准落入兜底的脱敏提问捞出来，找出大家日常最常问的表达方式。',
      },
      {
        num: '02',
        title: '提炼通用示例说法',
        detail:
          '去掉具体业务里的零散专有名词，提炼成清晰、不容易和别的意图撞车的新示例词。',
        highlight: true,
      },
      {
        num: '03',
        title: '跑一遍历史路由题库',
        detail:
          '先用现有的路由基准题库重跑一遍，确认新加的示例不会把原本正常的提问带偏，再整理成建议清单。',
      },
      {
        num: '04',
        title: '后台批准后实时生效',
        detail:
          '把建议清单送到后台待审批列表，管理员点一下批准就自动写入并刷新语义缓存，不用重启服务。',
      },
    ],
    receipts: [
      {
        dotColor: 'var(--lp-dot-green)',
        badge: '不伤旧规则',
        title: '提炼通用表达 + 回归测试兜底',
        verdict: '先测过再推荐',
        summary: '先在历史路由题库里确认准确率和拒答边界都不倒退，再交给管理员审批。',
      },
      {
        dotColor: 'var(--lp-blue)',
        badge: '即时生效',
        title: '审核通过后动态热更新',
        verdict: '免重启生效',
        verdictAccent: true,
        summary: '管理员在后台点批准后立即生效并刷新语义向量，不用重新发版。',
      },
    ],
    ctaLabel: '体验多轮对话路由分流',
    ctaTo: '/conversations',
  },
]

const SAFETY_GUARDRAILS = [
  { label: '先脱敏再分析', desc: '密钥和敏感信息自动抹掉，防止日志或邮件里的恶意内容诱导执行' },
  { label: '盲测防刷分', desc: '调优时看不到留存考题，避免靠背答案虚高分数' },
  { label: '绝不自动推送', desc: '所有改动只留在独立分支，必须经过人工审核才能合入' },
  { label: '同错去重限额', desc: '同类报错冷却去重，单次分析有预算上限，防止死循环' },
]

/**
 * Section 2.5：ACP 读取与自动迭代闭环（Phase 3 规划）
 * 延展暖纸墨线视觉系统，用直白语言说明「报错先排查 / 评测自动优化 / 路由误判补充」三条闭环与四条安全底线
 */
export function AcpEvolutionSection() {
  const [activeId, setActiveId] = useState<string>(ACP_LOOP_TRACKS[0].id)
  const currentTrack = ACP_LOOP_TRACKS.find((t) => t.id === activeId) ?? ACP_LOOP_TRACKS[0]

  return (
    <section id="acp-loop" className="lp-section scroll-mt-20" aria-labelledby="acp-loop-heading">
      <div className="lp-container">
        {/* 标题与规划标识 */}
        <div className="flex flex-col lg:flex-row lg:items-end justify-between gap-5 mb-7 sm:mb-9">
          <div className="space-y-3 max-w-[660px]">
            <div className="flex flex-wrap items-center gap-2">
              <span className="lp-mono text-[10.5px] font-semibold px-2.5 py-1 rounded-full border-[1.5px] border-[var(--lp-ink)] bg-[var(--lp-card)] text-[var(--lp-ink)]">
                Phase 3 规划
              </span>
              <span className="lp-mono text-[10.5px] font-medium px-2.5 py-1 rounded-full border border-[var(--lp-blue-border)] bg-[var(--lp-blue-soft)] text-[var(--lp-blue)]">
                接入 ACP 自动迭代
              </span>
            </div>

            <h2
              id="acp-loop-heading"
              className="lp-serif text-[var(--lp-ink)] font-semibold tracking-[-0.02em] leading-[1.16]"
              style={{ fontSize: 'clamp(28px, 4vw, 40px)' }}
            >
              不止回答问题，还能连上 ACP 自己改进。
            </h2>

            <p className="text-[15px] text-[var(--lp-muted)] leading-[1.65]">
              把后台报错、用户反馈和评测成绩通过 ACP 交给 AI 编程助手：先看日志判断要不要改代码，确认该改再在独立分支写补丁、跑测试，最后由人审核确认。
            </p>
          </div>

          {/* 3 路闭环胶囊切换 */}
          <div
            role="group"
            aria-label="ACP 自动迭代场景"
            className="flex flex-wrap items-center gap-2 shrink-0"
          >
            {ACP_LOOP_TRACKS.map((track) => {
              const selected = track.id === currentTrack.id
              return (
                <button
                  key={track.id}
                  type="button"
                  aria-pressed={selected}
                  onClick={() => setActiveId(track.id)}
                  className="inline-flex items-center gap-2 px-3.5 py-2 rounded-full text-[12.5px] font-medium transition-colors duration-150 cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--lp-blue)] focus-visible:outline-offset-2"
                  style={{
                    border: selected ? '2px solid var(--lp-ink)' : '1.5px solid var(--lp-line-strong)',
                    background: selected ? 'var(--lp-ink)' : 'var(--lp-card)',
                    color: selected ? 'var(--lp-ink-inv)' : 'var(--lp-ink-2)',
                  }}
                >
                  <span
                    className="lp-mono text-[11px]"
                    style={{ opacity: selected ? 0.8 : 0.65 }}
                  >
                    {track.num}
                  </span>
                  <span>{track.label}</span>
                </button>
              )
            })}
          </div>
        </div>

        {/* 主体墨线闭环舞台 */}
        <div className="rounded-[22px] border-2 border-[var(--lp-ink)] bg-[var(--lp-card)] p-5 sm:p-7 space-y-6">
          {/* 顶部元数据条（仅展示易懂的数据来源，不暴露内部 API 路径或表名） */}
          <div className="flex flex-wrap items-center justify-between gap-3 pb-4 border-b border-[var(--lp-line)]">
            <div className="flex items-center gap-2.5 min-w-0">
              <div className="flex items-center gap-1.5 shrink-0" aria-hidden="true">
                <span className="w-2.5 h-2.5 rounded-full border-[1.5px] border-[var(--lp-ink)]" />
                <span className="w-2.5 h-2.5 rounded-full border-[1.5px] border-[var(--lp-line-strong)]" />
                <span className="w-2.5 h-2.5 rounded-full border-[1.5px] border-[var(--lp-line-strong)]" />
              </div>
              <span className="text-[12.5px] font-semibold text-[var(--lp-ink)] truncate">
                {currentTrack.label}
              </span>
              <span className="text-[var(--lp-line-strong)] hidden sm:inline" aria-hidden="true">
                ·
              </span>
              <span className="text-[12px] text-[var(--lp-muted)] truncate hidden sm:inline">
                {currentTrack.sourceLabel}
              </span>
            </div>

            <span className="inline-flex items-center gap-1.5 text-[11.5px] px-2.5 py-0.5 rounded-full bg-[var(--lp-subtle)] text-[var(--lp-ink-2)] shrink-0">
              <FiRefreshCw className="w-3 h-3 text-[var(--lp-blue)]" aria-hidden="true" />
              <span>持续自动迭代</span>
            </span>
          </div>

          {/* 当前闭环概述 + 4 步横向流水线 */}
          <div key={currentTrack.id} className="lp-panel-enter space-y-5">
            <p className="text-[14px] text-[var(--lp-muted)] leading-[1.68] max-w-[780px]">
              {currentTrack.description}
            </p>

            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3">
              {currentTrack.steps.map((step, idx) => (
                <div
                  key={step.num}
                  className="relative rounded-[14px] p-3.5 flex flex-col justify-between gap-2.5 border-[1.5px]"
                  style={{
                    borderColor: step.highlight ? 'var(--lp-blue-border)' : 'var(--lp-line-strong)',
                    background: step.highlight ? 'var(--lp-blue-soft)' : 'var(--lp-art)',
                  }}
                >
                  <div className="space-y-1.5">
                    <div className="flex items-center justify-between gap-2">
                      <span
                        className="lp-mono text-[10.5px] font-semibold"
                        style={{ color: step.highlight ? 'var(--lp-blue)' : 'var(--lp-muted)' }}
                      >
                        第 {step.num} 步
                      </span>
                      {idx < currentTrack.steps.length - 1 ? (
                        <FiArrowRight
                          className="w-3.5 h-3.5 hidden lg:inline text-[var(--lp-muted)] opacity-65"
                          aria-hidden="true"
                        />
                      ) : (
                        <FiRefreshCw
                          className="w-3 h-3 hidden lg:inline text-[var(--lp-blue)] opacity-80"
                          aria-hidden="true"
                        />
                      )}
                    </div>
                    <h3 className="text-[14px] font-semibold text-[var(--lp-ink)] leading-snug">
                      {step.title}
                    </h3>
                    <p className="text-[12.5px] leading-[1.58] text-[var(--lp-muted)]">
                      {step.detail}
                    </p>
                  </div>
                </div>
              ))}
            </div>

            <hr className="lp-dashed-divider" />

            {/* 两种典型处理结果示例 */}
            <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
              {currentTrack.receipts.map((receipt) => (
                <div
                  key={receipt.title}
                  className="rounded-[14px] border-[1.5px] border-[var(--lp-line)] bg-[var(--lp-art)] p-3.5 space-y-2"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="inline-flex items-center gap-1.5 text-[11.5px] font-medium text-[var(--lp-muted)]">
                      <span className="lp-dot" style={{ background: receipt.dotColor }} />
                      <span>{receipt.badge}</span>
                    </span>
                    <span
                      className="text-[11px] font-medium px-2 py-0.5 rounded-full border shrink-0"
                      style={{
                        borderColor: receipt.verdictAccent
                          ? 'var(--lp-blue-border)'
                          : 'var(--lp-line-strong)',
                        background: receipt.verdictAccent
                          ? 'var(--lp-blue-soft)'
                          : 'var(--lp-card)',
                        color: receipt.verdictAccent ? 'var(--lp-blue)' : 'var(--lp-ink-2)',
                      }}
                    >
                      {receipt.verdict}
                    </span>
                  </div>
                  <div className="text-[13.5px] font-semibold text-[var(--lp-ink)] leading-snug">
                    {receipt.title}
                  </div>
                  <p className="text-[12.5px] text-[var(--lp-muted)] leading-[1.58]">
                    {receipt.summary}
                  </p>
                </div>
              ))}
            </div>
          </div>

          {/* 底部四条安全底线 + 普通用户可访问的入口 */}
          <div className="pt-4 border-t border-[var(--lp-line)] flex flex-col lg:flex-row lg:items-center justify-between gap-4">
            <div className="flex flex-wrap items-center gap-x-3 gap-y-2 text-[12px] text-[var(--lp-muted)]">
              <span className="inline-flex items-center gap-1.5 font-medium text-[var(--lp-ink)]">
                <FiShield className="w-3.5 h-3.5 text-[var(--lp-blue)]" aria-hidden="true" />
                <span>安全底线</span>
              </span>
              {SAFETY_GUARDRAILS.map((item) => (
                <span
                  key={item.label}
                  title={item.desc}
                  className="inline-flex items-center gap-1.5 text-[11.5px] px-2.5 py-0.5 rounded-full border border-dashed border-[var(--lp-line-strong)] bg-[var(--lp-art)] text-[var(--lp-ink-2)]"
                >
                  {item.label}
                </span>
              ))}
            </div>

            {currentTrack.ctaTo && currentTrack.ctaLabel && (
              <Link
                to={currentTrack.ctaTo}
                className="inline-flex items-center gap-1.5 text-[13px] font-medium text-[var(--lp-blue)] hover:underline underline-offset-4 shrink-0"
              >
                <span>{currentTrack.ctaLabel}</span>
                <FiArrowUpRight className="w-3.5 h-3.5" aria-hidden="true" />
              </Link>
            )}
          </div>
        </div>
      </div>
    </section>
  )
}
