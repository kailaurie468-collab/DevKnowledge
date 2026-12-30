import { memo, useEffect, useMemo, useRef, useState, type KeyboardEvent } from 'react'
import { Link } from 'react-router-dom'
import { FiCheck, FiChevronDown, FiCpu, FiSend, FiSquare } from 'react-icons/fi'
import { Button } from '@/components/ui'
import {
  SlashCommandMenu,
  matchSlashCommands,
  type SlashCommandOption,
} from '@/components/ui/SlashCommandMenu'
import { formatCompactTokens } from './SessionConfigBar'
import { formatGrantTokens, grantStatusMeta } from '@/api/tokenGrants'
import type { AiConfig } from '@/types/api'
import type { CacheEfficiencySummary, ContextUsageSummary } from '@/types/conversation'

/** 格式化 AI 配置的完整可读标签（菜单与 tooltip 展示「配置名 · 模型名」） */
export function formatAiConfigLabel(config: AiConfig, overrideModel?: string): string {
  const title = (config.name || '').trim()
  const model = (overrideModel ?? config.model ?? '').trim()
  if (title && model && title.toLowerCase() !== model.toLowerCase()) {
    return `${title} · ${model}`
  }
  return model || title || config.provider
}

function getSelectableModelsForConfig(config: AiConfig): string[] {
  const seen = new Set<string>()
  const result: string[] = []
  const push = (val?: string | null) => {
    const trimmed = (val || '').trim()
    if (trimmed && !seen.has(trimmed)) {
      seen.add(trimmed)
      result.push(trimmed)
    }
  }
  for (const m of config.models || []) {
    push(m)
  }
  push(config.model)
  return result
}

/** 统一计算托管赠送配置在触发器与下拉列表中的状态徽章（复用 grantStatusMeta 区分 ACTIVE/EXHAUSTED/EXPIRED/REVOKED） */
function getManagedGrantBadge(
  cfg: AiConfig,
  mode: 'trigger' | 'option' | 'group'
): { text: string; className: string } | null {
  if (cfg.sourceType !== 'MANAGED_GRANT') return null
  const rawStatus = (cfg.grantStatus || '').toUpperCase()
  const effectiveStatus =
    rawStatus && rawStatus !== 'ACTIVE'
      ? rawStatus
      : cfg.grantRemainingTokens != null && cfg.grantRemainingTokens <= 0
        ? 'EXHAUSTED'
        : rawStatus || 'ACTIVE'
  const meta = grantStatusMeta(effectiveStatus)
  const toneClass: Record<typeof meta.variant, string> = {
    sage: 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]',
    danger: 'bg-[var(--accent-danger-soft)] text-[var(--accent-danger)]',
    amber: 'bg-[var(--accent-amber-soft)] text-[var(--accent-amber)]',
    neutral: 'bg-[var(--surface-subtle)] text-[var(--text-muted)]',
  }
  if (effectiveStatus === 'ACTIVE') {
    if (cfg.grantRemainingTokens == null) return null
    const remaining = formatGrantTokens(cfg.grantRemainingTokens)
    const text =
      mode === 'trigger'
        ? `余${remaining}`
        : mode === 'group'
          ? `赠 · 余${remaining}`
          : `余 ${remaining}`
    return { text, className: toneClass.sage }
  }
  return { text: meta.label, className: toneClass[meta.variant] }
}

/** 格式化输入框底栏触发器用的精简模型名（去冗保持克制） */
function formatCompactModelName(config: AiConfig, overrideModel?: string): string {
  return (overrideModel || '').trim() || (config.model || '').trim() || (config.name || '').trim() || config.provider
}

function formatPercent(ratio?: number | null): string {
  if (typeof ratio !== 'number' || Number.isNaN(ratio) || ratio <= 0) return '0%'
  const pct = Math.min(100, Math.max(0, ratio * 100))
  return pct >= 10 || Number.isInteger(pct) ? `${Math.round(pct)}%` : `${pct.toFixed(1)}%`
}

export const CONVERSATION_STARTER_PROMPTS = [
  {
    label: 'React 并发防抖 Hook',
    prompt: '帮我用 React 19 + TypeScript 写一个带请求竞态取消的搜索 Hook，之后我可能会继续追问如何加单元测试。',
  },
  {
    label: 'WebFlux SSE 心跳保活',
    prompt: 'Spring Boot 3 WebFlux 的 SSE 端点如何实现心跳保活与客户端断开时释放资源？',
  },
  {
    label: 'RAG 混合检索排障',
    prompt: '当混合检索召回了错误文档时，我应该依次排查分词、向量相似度还是重排阈值？',
  },
]

export interface ChatInputProps {
  value: string
  isStreaming: boolean
  disabled?: boolean
  placeholder?: string
  aiConfigs?: AiConfig[]
  aiConfigsLoaded?: boolean
  activeAiConfigId?: string
  activeAiModel?: string
  switchingAiConfig?: boolean
  contextUsage?: ContextUsageSummary | null
  cacheEfficiency?: CacheEfficiencySummary | null
  onChangeAiConfig?: (configId: string, model?: string) => void
  onChange: (value: string) => void
  onSend: () => void
  onStop: () => void
}

/**
 * 底部自适应多行对话输入框（极简无框底栏：左侧轻模型切换、右侧迷你环形上下文与会话缓存效率浮层 + 发送按钮）
 */
export const ChatInput = memo(function ChatInput({
  value,
  isStreaming,
  disabled = false,
  placeholder = '输入你的问题或键入 / 唤起路由命令…（Enter 发送，Shift + Enter 换行）',
  aiConfigs = [],
  aiConfigsLoaded = false,
  activeAiConfigId = '',
  activeAiModel = '',
  switchingAiConfig = false,
  contextUsage = null,
  cacheEfficiency = null,
  onChangeAiConfig,
  onChange,
  onSend,
  onStop,
}: ChatInputProps) {
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const modelPickerRef = useRef<HTMLDivElement>(null)
  const telemetryRef = useRef<HTMLDivElement>(null)
  const pendingAppliedSlashRef = useRef<string | null>(null)
  const [slashDismissedForValue, setSlashDismissedForValue] = useState<string | null>(null)
  const [activeSlashIndex, setActiveSlashIndex] = useState(0)
  const [modelMenuOpen, setModelMenuOpen] = useState(false)
  const [telemetryPinned, setTelemetryPinned] = useState(false)
  const [telemetryHovered, setTelemetryHovered] = useState(false)

  const selectableAiConfigs = useMemo(
    () => aiConfigs.filter((cfg): cfg is AiConfig & { id: string } => Boolean(cfg.id)),
    [aiConfigs]
  )
  const hasMultiModelConfig = useMemo(
    () => selectableAiConfigs.some((cfg) => getSelectableModelsForConfig(cfg).length > 1),
    [selectableAiConfigs]
  )
  const activeAiConfig = useMemo(
    () => selectableAiConfigs.find((cfg) => cfg.id === activeAiConfigId) || null,
    [activeAiConfigId, selectableAiConfigs]
  )
  const effectiveActiveModel = (activeAiModel || '').trim() || (activeAiConfig?.model || '').trim()
  const activeGrantBadge = activeAiConfig ? getManagedGrantBadge(activeAiConfig, 'trigger') : null

  useEffect(() => {
    if (!modelMenuOpen && !telemetryPinned) return
    const handleClickOutside = (e: MouseEvent) => {
      const target = e.target as Node
      if (modelMenuOpen && modelPickerRef.current && !modelPickerRef.current.contains(target)) {
        setModelMenuOpen(false)
      }
      if (telemetryPinned && telemetryRef.current && !telemetryRef.current.contains(target)) {
        setTelemetryPinned(false)
      }
    }
    const handleKeyDownWindow = (e: globalThis.KeyboardEvent) => {
      if (e.key === 'Escape') {
        setModelMenuOpen(false)
        setTelemetryPinned(false)
      }
    }
    document.addEventListener('mousedown', handleClickOutside)
    document.addEventListener('keydown', handleKeyDownWindow)
    return () => {
      document.removeEventListener('mousedown', handleClickOutside)
      document.removeEventListener('keydown', handleKeyDownWindow)
    }
  }, [modelMenuOpen, telemetryPinned])

  const slashItems = useMemo(() => {
    if (disabled || isStreaming) return null
    if (slashDismissedForValue === value) return null
    return matchSlashCommands(value)
  }, [disabled, isStreaming, slashDismissedForValue, value])

  const slashMenuOpen = Boolean(slashItems && slashItems.length > 0)
  const safeActiveIndex = slashMenuOpen && slashItems ? activeSlashIndex % slashItems.length : 0

  // 实时上下文占用水位与会话缓存效率（迷你 14px SVG 环形进度 + 悬停/点击向上浮层）
  const hasContextUsage = Boolean(contextUsage && contextUsage.inputBudget > 0)
  const hasKvCache = Boolean(cacheEfficiency && cacheEfficiency.measuredTurns > 0)
  const hasRetrievalCache = Boolean(
    cacheEfficiency &&
      (cacheEfficiency.embeddingCalls > 0 || cacheEfficiency.semanticRetrievalCalls > 0)
  )
  const showTelemetry = hasContextUsage || hasKvCache || hasRetrievalCache
  const telemetryOpen = telemetryPinned || telemetryHovered

  const ratioPercent = contextUsage
    ? Math.min(100, Math.max(0, Math.round((contextUsage.usageRatio ?? 0) * 1000) / 10))
    : 0
  const thresholdPercent = Math.round((contextUsage?.warningThreshold ?? 0.7) * 100)
  const isCompressed = Boolean(contextUsage?.folded || contextUsage?.compacted)
  const usageTone =
    ratioPercent >= thresholdPercent ? 'danger' : ratioPercent >= 50 ? 'amber' : 'sage'
  const usageStrokeColor =
    usageTone === 'danger'
      ? 'var(--accent-danger)'
      : usageTone === 'amber'
        ? 'var(--accent-amber)'
        : 'var(--accent-sage)'
  const usageBarColor =
    usageTone === 'danger'
      ? 'bg-[var(--accent-danger)]'
      : usageTone === 'amber'
        ? 'bg-[var(--accent-amber)]'
        : 'bg-[var(--accent-sage)]'
  const usageTextColor =
    usageTone === 'danger'
      ? 'text-[var(--accent-danger)]'
      : usageTone === 'amber'
        ? 'text-[var(--accent-amber)]'
        : 'text-[var(--text-muted)]'

  const ringRadius = 5.2
  const ringCircumference = 2 * Math.PI * ringRadius
  const ringFillRatio = hasContextUsage
    ? Math.max(ratioPercent > 0 ? 0.04 : 0, Math.min(1, ratioPercent / 100))
    : 0
  const ringDashOffset = ringCircumference * (1 - ringFillRatio)

  // 根据内容自适应高度（单行紧凑 30px，多行平滑增高至 180px）
  useEffect(() => {
    const el = textareaRef.current
    if (!el) return
    el.style.height = 'auto'
    el.style.height = `${Math.min(Math.max(el.scrollHeight, 30), 180)}px`
  }, [value])

  const applySlashCommand = (option: SlashCommandOption) => {
    const nextValue = `${option.command} `
    pendingAppliedSlashRef.current = nextValue
    setSlashDismissedForValue(null)
    setActiveSlashIndex(0)
    onChange(nextValue)
    window.requestAnimationFrame(() => {
      pendingAppliedSlashRef.current = null
      const el = textareaRef.current
      if (el) {
        el.focus()
        el.setSelectionRange(nextValue.length, nextValue.length)
      }
    })
  }

  const handleKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (slashMenuOpen && slashItems && !e.nativeEvent.isComposing) {
      if (e.key === 'ArrowDown') {
        e.preventDefault()
        setActiveSlashIndex((prev) => (prev + 1) % slashItems.length)
        return
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault()
        setActiveSlashIndex((prev) => (prev - 1 + slashItems.length) % slashItems.length)
        return
      }
      if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey)) {
        e.preventDefault()
        applySlashCommand(slashItems[safeActiveIndex])
        return
      }
      if (e.key === 'Escape') {
        e.preventDefault()
        setSlashDismissedForValue(value)
        return
      }
    }

    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
      e.preventDefault()
      if (!isStreaming && !disabled && value.trim()) {
        onSend()
      }
    }
  }

  return (
    <div className="shrink-0 border-t border-[var(--border-subtle)] bg-[var(--surface-elevated)]/90 px-3.5 sm:px-5 pt-2 pb-2.5">
      <div className="max-w-[920px] mx-auto">
        <div className="relative">
          {slashMenuOpen && slashItems && (
            <SlashCommandMenu
              items={slashItems}
              activeIndex={safeActiveIndex}
              onSelect={applySlashCommand}
              onHoverIndex={setActiveSlashIndex}
              placement="top"
            />
          )}

          <div
            data-tour="conversation-composer"
            className="rounded-xl border border-[var(--border-default)] bg-[var(--surface-card)] px-3 pt-2 pb-1.5 shadow-[var(--shadow-card)] focus-within:border-[var(--accent-primary)] focus-within:ring-2 focus-within:ring-[var(--accent-primary)]/15 transition-all"
          >
            <textarea
              ref={textareaRef}
              rows={1}
              value={value}
              disabled={disabled}
              onChange={(e) => {
                const rawNext = e.target.value
                // 防止部分浏览器/自动化环境在 Enter 补全命令后紧随插入尾随换行符
                if (
                  pendingAppliedSlashRef.current &&
                  rawNext === `${pendingAppliedSlashRef.current}\n`
                ) {
                  return
                }
                pendingAppliedSlashRef.current = null
                setSlashDismissedForValue(null)
                setActiveSlashIndex(0)
                onChange(rawNext)
              }}
              onKeyDown={handleKeyDown}
              placeholder={placeholder}
              aria-label="多轮对话输入框"
              aria-expanded={slashMenuOpen}
              className="block w-full bg-transparent text-[13.5px] leading-snug text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none resize-none max-h-[180px] overflow-y-auto"
            />

            {/* 极简无框内嵌底栏：左侧纯文字模型切换，右侧迷你 14px 环形上下文/会话总缓存 + 发送按钮 */}
            <div
              data-testid="chat-input-toolbar"
              className="mt-1.5 flex items-center justify-between gap-2"
            >
              <div className="flex items-center gap-1.5 min-w-0">
                {onChangeAiConfig && selectableAiConfigs.length > 0 && (
                  <div
                    ref={modelPickerRef}
                    data-testid="session-ai-config-select"
                    className="relative min-w-0"
                  >
                    <button
                      type="button"
                      disabled={disabled || isStreaming || switchingAiConfig}
                      aria-haspopup="listbox"
                      aria-expanded={modelMenuOpen}
                      title={
                        activeAiConfig
                          ? `当前会话模型：${formatAiConfigLabel(activeAiConfig, effectiveActiveModel)}（点击切换当前会话模型，不影响全局默认）`
                          : '选择已配置的 AI 模型'
                      }
                      onClick={() => setModelMenuOpen((prev) => !prev)}
                      className="inline-flex items-center gap-1 h-6 max-w-[170px] sm:max-w-[230px] px-1.5 -ml-1 rounded-md text-[11.5px] font-medium text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)]/80 transition-colors cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
                    >
                      <FiCpu className="w-3 h-3 shrink-0 opacity-80" aria-hidden="true" />
                      <span className="truncate font-mono">
                        {switchingAiConfig
                          ? '切换中…'
                          : activeAiConfig
                            ? formatCompactModelName(activeAiConfig, effectiveActiveModel)
                            : '选择模型'}
                      </span>
                      {activeGrantBadge && (
                        <span
                          className={`shrink-0 px-1 py-0.2 rounded text-[10px] font-mono tabular-nums ${activeGrantBadge.className}`}
                        >
                          {activeGrantBadge.text}
                        </span>
                      )}
                      <FiChevronDown
                        className={`w-3 h-3 shrink-0 opacity-70 transition-transform duration-150 ${
                          modelMenuOpen ? 'rotate-180' : ''
                        }`}
                        aria-hidden="true"
                      />
                    </button>

                    {modelMenuOpen && (
                      <div
                        role="listbox"
                        aria-label="选择 AI 模型配置"
                        className="absolute left-0 bottom-full mb-2 z-40 w-[264px] sm:w-[292px] rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] shadow-[var(--shadow-popover)] overflow-hidden animate-editorial-in"
                      >
                        <div className="px-3 py-2 text-[11px] text-[var(--text-muted)] flex items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--surface-subtle)]/35">
                          <span className="font-medium text-[var(--text-secondary)]">切换模型</span>
                          <span className="text-[10.5px]">仅当前会话</span>
                        </div>

                        <div className="max-h-72 overflow-y-auto p-1.5 space-y-1">
                          {selectableAiConfigs.map((cfg, cfgIdx) => {
                            const cfgModels = getSelectableModelsForConfig(cfg)
                            if (!hasMultiModelConfig) {
                              const selected = cfg.id === activeAiConfigId
                              const label = formatAiConfigLabel(cfg)
                              const optionBadge = getManagedGrantBadge(cfg, 'option')
                              return (
                                <button
                                  key={cfg.id}
                                  type="button"
                                  role="option"
                                  aria-selected={selected}
                                  onClick={() => {
                                    setModelMenuOpen(false)
                                    onChangeAiConfig(cfg.id, (cfg.model || '').trim() || undefined)
                                  }}
                                  className={`w-full flex items-center justify-between gap-2 px-2.5 py-1.5 rounded-lg text-left text-[12.5px] transition-colors cursor-pointer ${
                                    selected
                                      ? 'bg-[var(--accent-primary-soft)]/75 text-[var(--accent-primary)] font-medium'
                                      : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]'
                                  }`}
                                >
                                  <span className="truncate">{label}</span>
                                  <span className="inline-flex items-center gap-1.5 shrink-0">
                                    {optionBadge && (
                                      <span
                                        className={`text-[10px] font-mono px-1.5 py-0.5 rounded tabular-nums ${optionBadge.className}`}
                                      >
                                        {optionBadge.text}
                                      </span>
                                    )}
                                    {selected && (
                                      <FiCheck className="w-3.5 h-3.5 shrink-0 text-[var(--accent-primary)]" />
                                    )}
                                  </span>
                                </button>
                              )
                            }

                            const groupTitle = (cfg.name || '').trim() || cfg.provider
                            const groupBadge = getManagedGrantBadge(cfg, 'group')
                            return (
                              <div
                                key={cfg.id}
                                className={
                                  cfgIdx > 0
                                    ? 'pt-1.5 mt-1 border-t border-[var(--border-subtle)]/70'
                                    : ''
                                }
                              >
                                <div className="px-2.5 pt-0.5 pb-1 flex items-center justify-between gap-2">
                                  <span className="text-[10.5px] font-medium text-[var(--text-muted)] truncate">
                                    {groupTitle}
                                  </span>
                                  <span className="inline-flex items-center gap-1.5 shrink-0">
                                    {groupBadge && (
                                      <span
                                        className={`text-[10px] font-mono px-1.5 py-0.2 rounded tabular-nums ${groupBadge.className}`}
                                      >
                                        {groupBadge.text}
                                      </span>
                                    )}
                                    {cfgModels.length > 1 && (
                                      <span className="text-[10px] font-mono tabular-nums text-[var(--text-muted)]/80">
                                        {cfgModels.length}
                                      </span>
                                    )}
                                  </span>
                                </div>
                                <div className="space-y-0.5">
                                  {cfgModels.map((modelId) => {
                                    const selected =
                                      cfg.id === activeAiConfigId &&
                                      effectiveActiveModel === modelId
                                    return (
                                      <button
                                        key={`${cfg.id}:${modelId}`}
                                        type="button"
                                        role="option"
                                        aria-selected={selected}
                                        onClick={() => {
                                          setModelMenuOpen(false)
                                          onChangeAiConfig(cfg.id, modelId)
                                        }}
                                        className={`w-full flex items-center justify-between gap-2 px-2.5 py-1.5 rounded-lg text-left text-[12.5px] tracking-[-0.01em] transition-colors cursor-pointer ${
                                          selected
                                            ? 'bg-[var(--accent-primary-soft)]/75 text-[var(--accent-primary)] font-medium'
                                            : 'text-[var(--text-primary)]/85 hover:bg-[var(--surface-subtle)] hover:text-[var(--text-primary)]'
                                        }`}
                                      >
                                        <span className="flex items-center gap-2 min-w-0">
                                          <span
                                            className={`w-1.5 h-1.5 rounded-full shrink-0 ${
                                              selected
                                                ? 'bg-[var(--accent-primary)]'
                                                : 'bg-[var(--border-strong)]/70'
                                            }`}
                                            aria-hidden="true"
                                          />
                                          <span className="truncate">{modelId}</span>
                                        </span>
                                        {selected && (
                                          <FiCheck className="w-3.5 h-3.5 shrink-0 text-[var(--accent-primary)]" />
                                        )}
                                      </button>
                                    )
                                  })}
                                </div>
                              </div>
                            )
                          })}
                        </div>

                        <div className="px-3 py-2 border-t border-[var(--border-subtle)] bg-[var(--surface-subtle)]/25">
                          <Link
                            to="/settings/ai"
                            onClick={() => setModelMenuOpen(false)}
                            className="inline-flex items-center gap-1 text-[11.5px] text-[var(--text-muted)] hover:text-[var(--accent-primary)] transition-colors"
                          >
                            <span>管理 AI 配置</span>
                            <span aria-hidden="true">→</span>
                          </Link>
                        </div>
                      </div>
                    )}
                  </div>
                )}

                {onChangeAiConfig && aiConfigsLoaded && selectableAiConfigs.length === 0 && (
                  <Link
                    to="/settings/ai"
                    className="inline-flex items-center gap-1 h-6 px-1.5 -ml-1 rounded-md text-[11.5px] text-[var(--accent-amber)] hover:bg-[var(--accent-amber-soft)]/70 transition-colors"
                  >
                    <FiCpu className="w-3 h-3 shrink-0" aria-hidden="true" />
                    <span>未配置 AI · 前往设置</span>
                  </Link>
                )}
              </div>

              <div className="flex items-center gap-1.5 shrink-0">
                {showTelemetry && (
                  <div
                    ref={telemetryRef}
                    className="relative"
                    onMouseEnter={() => setTelemetryHovered(true)}
                    onMouseLeave={() => setTelemetryHovered(false)}
                  >
                    <button
                      type="button"
                      data-testid="context-usage-meter"
                      aria-expanded={telemetryOpen}
                      aria-label="查看上下文占用与会话缓存效率"
                      onClick={() => setTelemetryPinned((prev) => !prev)}
                      className="inline-flex items-center gap-1.5 h-6 px-1.5 rounded-md text-[11px] font-mono tabular-nums text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-subtle)]/80 transition-colors cursor-pointer"
                    >
                      {hasContextUsage && (
                        <>
                          <span className="relative inline-flex items-center justify-center w-3.5 h-3.5 shrink-0">
                            <svg
                              className="w-3.5 h-3.5 -rotate-90"
                              viewBox="0 0 14 14"
                              aria-hidden="true"
                            >
                              <circle
                                cx="7"
                                cy="7"
                                r={ringRadius}
                                fill="none"
                                stroke="var(--border-default)"
                                strokeWidth="1.8"
                              />
                              <circle
                                cx="7"
                                cy="7"
                                r={ringRadius}
                                fill="none"
                                stroke={usageStrokeColor}
                                strokeWidth="1.8"
                                strokeLinecap="round"
                                strokeDasharray={ringCircumference}
                                strokeDashoffset={ringDashOffset}
                              />
                            </svg>
                            {isCompressed && (
                              <span
                                className="absolute -top-0.5 -right-0.5 w-1.5 h-1.5 rounded-full bg-[var(--accent-amber)]"
                                aria-hidden="true"
                              />
                            )}
                          </span>
                          <span className={usageTextColor}>
                            {ratioPercent.toFixed(ratioPercent >= 10 || ratioPercent === 0 ? 0 : 1)}%
                          </span>
                        </>
                      )}

                      {hasKvCache && cacheEfficiency && (
                        <span
                          data-testid="session-kv-cache-rate"
                          className={`inline-flex items-center gap-1 ${
                            cacheEfficiency.kvCacheHitRate >= 0.5
                              ? 'text-[var(--accent-sage)]'
                              : 'text-[var(--text-muted)]'
                          }`}
                        >
                          {hasContextUsage && <span className="opacity-45">·</span>}
                          <span>KV {formatPercent(cacheEfficiency.kvCacheHitRate)}</span>
                        </span>
                      )}
                    </button>

                    {telemetryOpen && (
                      <div
                        data-testid="session-telemetry-popover"
                        className="absolute right-0 bottom-full mb-2 z-40 w-[276px] rounded-xl border border-[var(--border-default)] bg-[var(--surface-elevated)] shadow-[var(--shadow-popover)] p-3 text-xs space-y-2.5 animate-editorial-in"
                      >
                        {hasContextUsage && contextUsage && (
                          <div className="space-y-1.5">
                            <div className="flex items-center justify-between gap-2">
                              <span className="text-[11px] font-medium text-[var(--text-secondary)]">
                                上下文占用
                              </span>
                              <span className="font-mono tabular-nums text-[11px] font-medium text-[var(--text-primary)]">
                                {formatCompactTokens(contextUsage.usedTokens)} /{' '}
                                {formatCompactTokens(contextUsage.inputBudget)} ·{' '}
                                {ratioPercent.toFixed(ratioPercent >= 10 ? 0 : 1)}%
                              </span>
                            </div>
                            <div className="w-full h-1.5 rounded-full bg-[var(--surface-subtle)] overflow-hidden">
                              <div
                                className={`h-full rounded-full transition-all duration-200 ${usageBarColor}`}
                                style={{
                                  width: `${Math.max(ratioPercent > 0 ? 4 : 0, Math.min(100, ratioPercent))}%`,
                                }}
                              />
                            </div>
                            <div className="flex items-center justify-between gap-2 text-[10.5px] text-[var(--text-muted)]">
                              <span className="truncate">
                                窗口 {formatCompactTokens(contextUsage.contextWindow)}（满{' '}
                                {thresholdPercent}% 自动压缩）
                              </span>
                              {isCompressed && (
                                <span className="shrink-0 text-[var(--accent-amber)] font-medium">
                                  已自动压缩
                                </span>
                              )}
                            </div>
                          </div>
                        )}

                        {hasKvCache && cacheEfficiency && (
                          <div
                            className={`space-y-1 ${
                              hasContextUsage ? 'pt-2 border-t border-[var(--border-subtle)]/75' : ''
                            }`}
                          >
                            <div className="flex items-center justify-between gap-2">
                              <span className="text-[11px] font-medium text-[var(--text-secondary)]">
                                会话 KV 缓存效率
                              </span>
                              <span
                                className={`font-mono tabular-nums text-[11px] font-semibold ${
                                  cacheEfficiency.kvCacheHitRate >= 0.5
                                    ? 'text-[var(--accent-sage)]'
                                    : 'text-[var(--text-primary)]'
                                }`}
                              >
                                {formatPercent(cacheEfficiency.kvCacheHitRate)}
                              </span>
                            </div>
                            <div className="flex items-center justify-between text-[10.5px] text-[var(--text-muted)] font-mono tabular-nums">
                              <span>累计命中（{cacheEfficiency.measuredTurns} 轮）</span>
                              <span>
                                {formatCompactTokens(cacheEfficiency.totalCachedTokens)} /{' '}
                                {formatCompactTokens(cacheEfficiency.totalPromptTokens)}
                              </span>
                            </div>
                            <div className="flex items-center justify-between text-[10.5px] text-[var(--text-muted)] font-mono tabular-nums">
                              <span>热轮次（第 2+ 轮）</span>
                              <span>
                                {cacheEfficiency.warmTurns > 0
                                  ? `${formatPercent(cacheEfficiency.warmKvCacheHitRate)} (${formatCompactTokens(cacheEfficiency.warmCachedTokens)} / ${formatCompactTokens(cacheEfficiency.warmPromptTokens)})`
                                  : '首轮冷写'}
                              </span>
                            </div>
                          </div>
                        )}

                        {hasRetrievalCache && cacheEfficiency && (
                          <div className="pt-2 border-t border-[var(--border-subtle)]/75 space-y-1">
                            <div className="text-[11px] font-medium text-[var(--text-secondary)]">
                              检索层缓存
                            </div>
                            {cacheEfficiency.embeddingCalls > 0 && (
                              <div className="flex items-center justify-between text-[10.5px] text-[var(--text-muted)] font-mono tabular-nums">
                                <span>向量缓存 (Embedding)</span>
                                <span>
                                  {cacheEfficiency.embeddingCacheHits}/
                                  {cacheEfficiency.embeddingCalls} (
                                  {formatPercent(cacheEfficiency.embeddingCacheHitRate)})
                                </span>
                              </div>
                            )}
                            {cacheEfficiency.semanticRetrievalCalls > 0 && (
                              <div className="flex items-center justify-between text-[10.5px] text-[var(--text-muted)] font-mono tabular-nums">
                                <span>语义缓存 (PG)</span>
                                <span>
                                  {cacheEfficiency.semanticCacheHits}/
                                  {cacheEfficiency.semanticRetrievalCalls} (
                                  {formatPercent(cacheEfficiency.semanticCacheHitRate)})
                                </span>
                              </div>
                            )}
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                )}

                {isStreaming ? (
                  <Button
                    variant="secondary"
                    size="sm"
                    onClick={onStop}
                    icon={<FiSquare className="w-3 h-3 fill-current text-[var(--accent-danger)]" />}
                    className="!h-7 !px-2.5 text-xs shrink-0 border-[var(--accent-danger-border)] text-[var(--accent-danger)] hover:bg-[var(--accent-danger-soft)] hover:border-[var(--accent-danger)]"
                  >
                    停止生成
                  </Button>
                ) : (
                  <Button
                    variant="primary"
                    size="sm"
                    disabled={disabled || !value.trim()}
                    onClick={onSend}
                    icon={<FiSend className="w-3 h-3" />}
                    className="!h-7 !px-2.5 text-xs"
                  >
                    发送
                  </Button>
                )}
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  )
})
