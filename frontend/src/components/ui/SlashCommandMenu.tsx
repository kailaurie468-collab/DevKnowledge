import { useEffect, useRef } from 'react'
import { FiCode, FiCpu, FiDatabase, FiGitBranch, FiSearch } from 'react-icons/fi'
import type { ComponentType } from 'react'

export interface SlashCommandOption {
  command: string
  aliases: string[]
  label: string
  description: string
  badge: string
  icon: ComponentType<{ className?: string }>
}

/**
 * 与后端 RuleRouter (L0 规则层) 100% 对齐的 5 组显式 Slash 路由命令
 */
export const SLASH_COMMANDS: SlashCommandOption[] = [
  {
    command: '/kb',
    aliases: ['/rag'],
    label: '知识库混合检索',
    description: '强制查当前知识库（BM25 + 向量 + Reranker 精排）',
    badge: 'Hybrid RAG',
    icon: FiDatabase,
  },
  {
    command: '/wiki',
    aliases: [],
    label: 'LLM Wiki 图谱',
    description: '强制查 Wiki 双链概念页与 1-Hop 关联图谱',
    badge: 'Wiki Graph',
    icon: FiGitBranch,
  },
  {
    command: '/search',
    aliases: ['/exact'],
    label: '精确词项检索',
    description: '强制精确检索框架知识链接、报错码与 API 符号',
    badge: 'Exact',
    icon: FiSearch,
  },
  {
    command: '/demo',
    aliases: ['/code'],
    label: '代码示例与工具模式',
    description: '进入代码生成与 ReAct Agent 工具钻取模式',
    badge: 'Agent',
    icon: FiCode,
  },
  {
    command: '/direct',
    aliases: ['/chat'],
    label: '大模型直答',
    description: '跳过全部检索与工具，直接回答通用问题省 Token',
    badge: 'Direct',
    icon: FiCpu,
  },
]

/**
 * 匹配以 `/` 开头且尚未敲入空格的命令前缀；返回 null 表示当前不处于 Slash 命令输入态。
 */
export function matchSlashCommands(inputValue: string): SlashCommandOption[] | null {
  const leadingTrimmed = inputValue.trimStart()
  if (!leadingTrimmed.startsWith('/')) {
    return null
  }
  // 一旦输入空格进入正文，立即收起菜单
  if (/\s/.test(leadingTrimmed)) {
    return null
  }
  const keyword = leadingTrimmed.toLowerCase()
  if (keyword === '/') {
    return SLASH_COMMANDS
  }
  const matched = SLASH_COMMANDS.filter(
    (item) =>
      item.command.startsWith(keyword) ||
      item.aliases.some((alias) => alias.startsWith(keyword))
  )
  return matched.length > 0 ? matched : null
}

export interface SlashCommandMenuProps {
  items: SlashCommandOption[]
  activeIndex: number
  onSelect: (command: SlashCommandOption) => void
  onHoverIndex: (index: number) => void
  placement?: 'top' | 'bottom'
}

/**
 * 轻量 Slash 命令自动补全浮层（适配全站暖纸/深炭双主题，支持键盘 ↑/↓/Tab/Enter/Esc 与鼠标点击）
 */
export function SlashCommandMenu({
  items,
  activeIndex,
  onSelect,
  onHoverIndex,
  placement = 'top',
}: SlashCommandMenuProps) {
  const listRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    const activeEl = listRef.current?.querySelector<HTMLElement>('[data-active="true"]')
    if (typeof activeEl?.scrollIntoView === 'function') {
      activeEl.scrollIntoView({ block: 'nearest' })
    }
  }, [activeIndex])

  if (items.length === 0) return null

  const positionClass =
    placement === 'top' ? 'bottom-full mb-2 left-0 right-0' : 'top-full mt-1.5 left-0 right-0'

  return (
    <div
      role="listbox"
      aria-label="Slash 路由命令提示"
      className={`absolute ${positionClass} z-30 rounded-xl border border-[var(--border-default)] bg-[var(--surface-card)] shadow-[var(--shadow-popover)] overflow-hidden animate-editorial-in`}
    >
      <div className="flex items-center justify-between px-3 py-1.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)] text-[11px] text-[var(--text-muted)]">
        <span className="font-medium text-[var(--text-secondary)]">
          L0 确定性路由命令（&lt; 1ms 直达）
        </span>
        <span className="hidden sm:inline font-mono text-[10.5px]">
          ↑↓ 选择 · Tab / Enter 补全 · Esc 关闭
        </span>
      </div>

      <div ref={listRef} className="max-h-[320px] overflow-y-auto py-1">
        {items.map((item, idx) => {
          const Icon = item.icon
          const isActive = idx === activeIndex
          return (
            <button
              key={item.command}
              type="button"
              role="option"
              aria-selected={isActive}
              data-active={isActive ? 'true' : 'false'}
              onMouseEnter={() => onHoverIndex(idx)}
              onMouseDown={(e) => {
                // 阻止 textarea 失焦闪烁，直接完成补全
                e.preventDefault()
                onSelect(item)
              }}
              className={`w-full flex items-center justify-between gap-3 px-3 py-2 text-left transition-colors cursor-pointer ${
                isActive
                  ? 'bg-[var(--accent-primary-soft)] text-[var(--text-primary)]'
                  : 'text-[var(--text-secondary)] hover:bg-[var(--surface-subtle)]'
              }`}
            >
              <div className="flex items-start gap-2.5 min-w-0">
                <span
                  className={`w-7 h-7 rounded-lg border inline-flex items-center justify-center shrink-0 mt-0.5 ${
                    isActive
                      ? 'bg-[var(--surface-card)] border-[var(--accent-primary-border)] text-[var(--accent-primary)]'
                      : 'bg-[var(--surface-elevated)] border-[var(--border-subtle)] text-[var(--text-muted)]'
                  }`}
                >
                  <Icon className="w-3.5 h-3.5" />
                </span>
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="font-mono text-[12.5px] font-semibold text-[var(--text-primary)]">
                      {item.command}
                    </span>
                    {item.aliases.length > 0 && (
                      <span className="font-mono text-[10.5px] text-[var(--text-muted)]">
                        ({item.aliases.join(' / ')})
                      </span>
                    )}
                    <span className="text-xs font-medium text-[var(--text-primary)]">
                      {item.label}
                    </span>
                  </div>
                  <p className="text-[11.5px] text-[var(--text-muted)] truncate mt-0.5">
                    {item.description}
                  </p>
                </div>
              </div>

              <span className="hidden sm:inline-flex px-2 py-0.5 rounded-full text-[10.5px] font-mono bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--text-muted)] shrink-0">
                {item.badge}
              </span>
            </button>
          )
        })}
      </div>
    </div>
  )
}
