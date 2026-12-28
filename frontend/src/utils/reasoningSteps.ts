import type { SSEChunk } from '@/hooks/useSSE'
import type { ToolTrajectoryEntry } from '@/types/conversation'

export interface ReasoningStepItem {
  id: string
  type: 'thought' | 'tool_call' | 'tool_result' | 'info'
  title: string
  summary: string
  detail: string
  toolCallId?: string
  toolName?: string
  toolResult?: string
  isError?: boolean
  durationMs?: number
}

export const ROUTE_TIER_LABELS: Record<string, string> = {
  l0_rule: '快速规则层',
  l0: '快速规则层',
  rule: '快速规则层',
  rules: '快速规则层',
  l1_semantic: '语义判断层',
  l1: '语义判断层',
  l2: '语义判断层',
  semantic: '语义判断层',
  vector: '语义判断层',
  l3_llm: '模型判别层',
  l3: '模型判别层',
  llm: '模型判别层',
  fallback: '兜底规则层',
}

export const ROUTE_TARGET_LABELS: Record<string, string> = {
  kb_rag: '知识库混合检索',
  wiki_graph: 'Wiki 知识图谱导航',
  exact_search: '精准符号与文档检索',
  agent_demo_tool: 'Agent 工具与 Demo 代码生成',
  direct_llm: '直接轻量回答',
  clarify_or_refuse: '主动澄清或安全拒答',
  // 兼容旧简写别名
  none: '直接轻量回答',
  direct: '直接轻量回答',
  rag: '知识库混合检索',
  kb: '知识库混合检索',
  wiki: 'Wiki 知识图谱导航',
  exact: '精准符号与文档检索',
  search: '精准符号与文档检索',
  demo: 'Agent 工具与 Demo 代码生成',
  hybrid: '知识库与图谱混合检索',
  both: '知识库与图谱混合检索',
  auto: '混合检索',
}

export function truncateText(text: string, maxLen = 84): string {
  const singleLine = text.replace(/\s+/g, ' ').trim()
  if (singleLine.length <= maxLen) return singleLine
  return `${singleLine.slice(0, maxLen)}…`
}

function tryParseJsonObject(raw: string): Record<string, unknown> | null {
  const trimmed = raw.trim()
  if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return null
  try {
    const parsed: unknown = JSON.parse(trimmed)
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>
    }
  } catch {
    // 非合法 JSON，交由旧字符串格式回退处理
  }
  return null
}

function formatPayloadValue(value: unknown): { detail: string; summary: string } {
  if (value === undefined || value === null) {
    return { detail: '', summary: '' }
  }
  if (typeof value === 'string') {
    const trimmed = value.trim()
    return { detail: value, summary: trimmed }
  }
  try {
    return {
      detail: JSON.stringify(value, null, 2),
      summary: JSON.stringify(value),
    }
  } catch {
    const text = String(value)
    return { detail: text, summary: text }
  }
}

function parseToolCallPayload(raw: string): {
  toolCallId?: string
  name: string
  argsDetail: string
  argsSummary: string
} {
  const obj = tryParseJsonObject(raw)
  if (obj && ('toolCallId' in obj || 'name' in obj || 'arguments' in obj)) {
    const toolCallId =
      typeof obj.toolCallId === 'string' && obj.toolCallId.trim()
        ? obj.toolCallId.trim()
        : undefined
    const name = typeof obj.name === 'string' ? obj.name.trim() : ''
    const formatted = formatPayloadValue(obj.arguments)
    return {
      toolCallId,
      name,
      argsDetail: formatted.detail.trim(),
      argsSummary: formatted.summary.trim(),
    }
  }

  // 兼容旧字符串格式："fnName:rawArgs"
  const colonIdx = raw.indexOf(':')
  const fnName = colonIdx === -1 ? raw.trim() : raw.slice(0, colonIdx).trim()
  const rawArgs = colonIdx === -1 ? '' : raw.slice(colonIdx + 1).trim()
  return {
    name: fnName,
    argsDetail: rawArgs,
    argsSummary: rawArgs,
  }
}

function parseToolResultPayload(raw: string): {
  toolCallId?: string
  name?: string
  result: string
  isError: boolean
  durationMs?: number
} {
  const obj = tryParseJsonObject(raw)
  // 仅当包含结构化契约键时按新 JSON 格式解包，避免误解包旧格式下的普通 JSON 结果文本
  if (obj && ('toolCallId' in obj || 'result' in obj || 'isError' in obj)) {
    const toolCallId =
      typeof obj.toolCallId === 'string' && obj.toolCallId.trim()
        ? obj.toolCallId.trim()
        : undefined
    const name =
      typeof obj.name === 'string' && obj.name.trim() ? obj.name.trim() : undefined
    const isError = Boolean(obj.isError)
    const formatted = formatPayloadValue(obj.result)
    const rawLatency = obj.durationMs ?? obj.latencyMs ?? obj.elapsedMs
    const durationMs =
      typeof rawLatency === 'number' && Number.isFinite(rawLatency) && rawLatency >= 0
        ? rawLatency
        : undefined
    return {
      toolCallId,
      name,
      result: formatted.detail,
      isError,
      durationMs,
    }
  }

  return {
    result: raw,
    isError: false,
  }
}

/** 将后端 SSE route 事件解析为友好中文摘要与明细（优先展示 targetLabel，兼容全量标准枚举） */
export function parseRouteStep(raw: string, id: string): ReasoningStepItem {
  let tierLabel = ''
  let targetLabel = ''
  let durationMs: number | undefined
  let isGrayZone = false
  const detailLines: string[] = []

  const parsed = tryParseJsonObject(raw)
  if (parsed) {
    const rawTier = String(parsed.tier ?? parsed.layer ?? parsed.level ?? parsed.stage ?? '')
      .trim()
      .toLowerCase()
    const rawTarget = String(
      parsed.target ?? parsed.route ?? parsed.destination ?? parsed.retrievalSource ?? parsed.source ?? ''
    )
      .trim()
      .toLowerCase()
    const rawTargetLabel = typeof parsed.targetLabel === 'string' ? parsed.targetLabel.trim() : ''
    const rawLatency = parsed.latencyMs ?? parsed.durationMs ?? parsed.elapsedMs ?? parsed.costMs
    if (typeof rawLatency === 'number' && Number.isFinite(rawLatency) && rawLatency >= 0) {
      durationMs = rawLatency
    }

    isGrayZone = Boolean(parsed.grayZone)
    if (rawTier) tierLabel = ROUTE_TIER_LABELS[rawTier] || '自动判断层'
    if (rawTargetLabel) {
      targetLabel = rawTargetLabel
    } else if (rawTarget) {
      targetLabel = ROUTE_TARGET_LABELS[rawTarget] || '混合检索'
    }

    if (tierLabel) {
      detailLines.push(`命中层级：${tierLabel}${isGrayZone ? '（灰区复核）' : ''}`)
    }
    if (targetLabel) detailLines.push(`分流目标：${targetLabel}`)
    if (durationMs !== undefined) detailLines.push(`判断耗时：${Math.round(durationMs)} 毫秒`)
    if (typeof parsed.confidence === 'number' && Number.isFinite(parsed.confidence)) {
      const pct =
        parsed.confidence <= 1 ? Math.round(parsed.confidence * 100) : Math.round(parsed.confidence)
      detailLines.push(`判断把握：${pct}%`)
    }
    if (typeof parsed.rewrittenQuery === 'string' && parsed.rewrittenQuery.trim()) {
      detailLines.push(`改写查询：${parsed.rewrittenQuery.trim()}`)
    }
    if (typeof parsed.reason === 'string' && parsed.reason.trim()) {
      detailLines.push(`判断说明：${parsed.reason.trim()}`)
    }
    if (Array.isArray(parsed.clarifyOptions) && parsed.clarifyOptions.length > 0) {
      const optionsText = parsed.clarifyOptions
        .filter((item): item is string => typeof item === 'string' && Boolean(item.trim()))
        .join(' / ')
      if (optionsText) detailLines.push(`建议澄清：${optionsText}`)
    }
  } else {
    const trimmed = raw.trim()
    const lower = trimmed.toLowerCase()
    for (const [k, label] of Object.entries(ROUTE_TARGET_LABELS)) {
      if (lower.includes(k)) {
        targetLabel = label
        break
      }
    }
    if (trimmed) detailLines.push(`分流说明：${trimmed}`)
  }

  const summaryParts = [
    tierLabel ? `层级：${tierLabel}${isGrayZone ? '（灰区）' : ''}` : '',
    targetLabel ? `目标：${targetLabel}` : '',
    durationMs !== undefined ? `耗时 ${Math.round(durationMs)}ms` : '',
  ].filter(Boolean)

  return {
    id,
    type: 'info',
    title: '智能分流路由',
    summary: summaryParts.length > 0 ? summaryParts.join(' · ') : '已自动选择检索策略',
    detail:
      detailLines.length > 0
        ? detailLines.join('\n')
        : '系统已完成问题意图判断并分流检索策略。',
    durationMs,
  }
}

/**
 * 将 SSE 路由与推理事件整理为 CollapsibleStep 胶囊列表：
 * 1) 同时兼容新结构化 JSON（tool_call/tool_result 含 toolCallId/name/arguments/result/isError）
 *    与旧字符串格式（"fnName:rawArgs"）；
 * 2) 合并同轮相邻流式 thought 增量，防止逐 token 胶囊爆炸；
 * 3) tool_result 优先按 toolCallId 精确匹配对应 tool_call（无 toolCallId 时回退匹配首个未填充的 tool_call）。
 */
export function buildReasoningSteps(events: SSEChunk[]): ReasoningStepItem[] {
  const steps: ReasoningStepItem[] = []
  events.forEach((evt, idx) => {
    if (evt.event === 'route' && evt.data.trim()) {
      steps.push(parseRouteStep(evt.data, `route-${idx}`))
    } else if (evt.event === 'thought') {
      const prev = steps[steps.length - 1]
      if (prev && prev.type === 'thought') {
        prev.detail += evt.data
        prev.summary = truncateText(prev.detail, 76)
      } else if (evt.data.trim()) {
        steps.push({
          id: `thought-${idx}`,
          type: 'thought',
          title: '推理思考',
          summary: truncateText(evt.data, 76),
          detail: evt.data,
        })
      }
    } else if (evt.event === 'tool_call') {
      const parsed = parseToolCallPayload(evt.data)
      steps.push({
        id: parsed.toolCallId ? `tool-${parsed.toolCallId}` : `tool-${idx}`,
        type: 'tool_call',
        title: parsed.name ? `调用工具 · ${parsed.name}` : '调用工具',
        summary: parsed.argsSummary ? truncateText(parsed.argsSummary, 72) : '执行检索查询',
        detail: parsed.argsDetail || '（无附加参数）',
        toolCallId: parsed.toolCallId,
        toolName: parsed.name || undefined,
      })
    } else if (evt.event === 'tool_result' && evt.data.trim()) {
      const parsed = parseToolResultPayload(evt.data)
      const resultText =
        parsed.result.trim() || parsed.isError
          ? parsed.result || '（工具执行失败，无返回详情）'
          : ''
      if (!resultText) return

      let matchedToolStep: ReasoningStepItem | undefined
      if (parsed.toolCallId) {
        // 新协议：严格按 toolCallId 精确匹配，避免并发乱序返回串位
        matchedToolStep = steps.find(
          (step) =>
            step.type === 'tool_call' &&
            step.toolCallId === parsed.toolCallId &&
            step.toolResult === undefined
        )
      } else {
        // 旧协议回退：优先匹配同名未填充步骤，再回退到首个未填充 toolResult 的 tool_call
        if (parsed.name) {
          matchedToolStep = steps.find(
            (step) =>
              step.type === 'tool_call' &&
              step.toolName === parsed.name &&
              step.toolResult === undefined
          )
        }
        if (!matchedToolStep) {
          matchedToolStep = steps.find(
            (step) => step.type === 'tool_call' && step.toolResult === undefined
          )
        }
      }

      if (matchedToolStep) {
        matchedToolStep.toolResult = resultText
        if (parsed.isError) {
          matchedToolStep.isError = true
        }
        if (parsed.durationMs !== undefined && matchedToolStep.durationMs === undefined) {
          matchedToolStep.durationMs = parsed.durationMs
        }
      } else {
        const titlePrefix = parsed.isError ? '工具执行失败' : '工具返回'
        steps.push({
          id: parsed.toolCallId ? `result-${parsed.toolCallId}-${idx}` : `result-${idx}`,
          type: 'tool_result',
          title: parsed.name ? `${titlePrefix} · ${parsed.name}` : titlePrefix,
          summary: truncateText(resultText, 76),
          detail: resultText,
          toolCallId: parsed.toolCallId,
          toolName: parsed.name,
          isError: parsed.isError || undefined,
          durationMs: parsed.durationMs,
        })
      }
    }
  })
  return steps
}

/**
 * 将后端持久化的历史消息 routeInfo 与 toolTrajectory 转为统一的 ReasoningStepItem 列表。
 * 兼容 SSEChunk 数组、{type, content} 数组以及 {toolCallId, name, arguments, result, isError} 结构化条目。
 */
export function buildReasoningStepsFromTrajectory(
  trajectory?: ToolTrajectoryEntry[] | null,
  routeInfo?: Record<string, unknown> | null
): ReasoningStepItem[] {
  const chunks: SSEChunk[] = []

  if (routeInfo && Object.keys(routeInfo).length > 0) {
    chunks.push({ event: 'route', data: JSON.stringify(routeInfo) })
  }

  if (Array.isArray(trajectory)) {
    for (const entry of trajectory) {
      if (!entry || typeof entry !== 'object') continue
      const kind = (entry.event || entry.type || '').trim()
      if (kind === 'route' || kind === 'thought' || kind === 'tool_call' || kind === 'tool_result') {
        const rawData =
          typeof entry.data === 'string'
            ? entry.data
            : typeof entry.content === 'string'
              ? entry.content
              : JSON.stringify(entry)
        chunks.push({ event: kind, data: rawData })
        continue
      }

      // 扁平结构化调用记录（单条同时含 arguments 与 result）
      if (entry.name || entry.toolCallId) {
        chunks.push({
          event: 'tool_call',
          data: JSON.stringify({
            ...(entry.toolCallId ? { toolCallId: entry.toolCallId } : {}),
            ...(entry.name ? { name: entry.name } : {}),
            ...(entry.arguments !== undefined ? { arguments: entry.arguments } : {}),
          }),
        })
        if (entry.result !== undefined || entry.isError) {
          chunks.push({
            event: 'tool_result',
            data: JSON.stringify({
              ...(entry.toolCallId ? { toolCallId: entry.toolCallId } : {}),
              ...(entry.name ? { name: entry.name } : {}),
              result: entry.result ?? '',
              ...(entry.isError ? { isError: true } : {}),
              ...(entry.durationMs !== undefined ? { durationMs: entry.durationMs } : {}),
            }),
          })
        }
      }
    }
  }

  return buildReasoningSteps(chunks)
}

/** 从最近一条 route 事件提取后端下发的 clarifyOptions 快捷追问建议 */
export function extractRouteClarifyOptions(events: SSEChunk[]): string[] {
  for (let i = events.length - 1; i >= 0; i -= 1) {
    const evt = events[i]
    if (evt.event !== 'route' || !evt.data.trim()) continue
    const parsed = tryParseJsonObject(evt.data)
    if (!parsed) continue
    const rawOpts = parsed.clarifyOptions
    if (Array.isArray(rawOpts)) {
      const seen = new Set<string>()
      const list: string[] = []
      for (const item of rawOpts) {
        if (typeof item === 'string') {
          const trimmed = item.trim()
          if (trimmed && !seen.has(trimmed)) {
            seen.add(trimmed)
            list.push(trimmed)
          }
        }
      }
      return list
    }
  }
  return []
}
