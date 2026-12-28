import {
  Component,
  useEffect,
  useMemo,
  useState,
  type ErrorInfo,
  type ReactNode,
} from 'react'
import {
  SandpackCodeEditor,
  SandpackLayout,
  SandpackPreview as SandpackFrame,
  SandpackProvider,
  useSandpack,
  useSandpackConsole,
} from '@codesandbox/sandpack-react'
import { FiAlertCircle, FiRefreshCw, FiTool } from 'react-icons/fi'
import {
  MAX_AUTO_REPAIR_ROUNDS,
  type RepairDiagnosticItem,
  type SandpackConfig,
} from '@/utils/codeExtract'

export interface SandpackRepairPayload {
  diagnostics: RepairDiagnosticItem[]
  code: string
  language: string
  nextRound: number
}

export interface SandpackPreviewProps {
  config: SandpackConfig
  /** 当前已执行的自动修复轮次（硬限 0..2） */
  repairRound?: number
  /** 宿主是否正在流式修复中 */
  isRepairing?: boolean
  /** 预览区高度（像素） */
  height?: number
  /** 是否展示内嵌代码编辑器 */
  showEditor?: boolean
  /** 回传 Agent 自动修复回调 */
  onRequestRepair?: (payload: SandpackRepairPayload) => void
}

/** 订阅全局 html.dark class，确保明暗主题即时切换 */
function useGlobalDarkMode(): boolean {
  const [isDark, setIsDark] = useState<boolean>(() =>
    typeof document !== 'undefined' && document.documentElement.classList.contains('dark')
  )

  useEffect(() => {
    if (typeof document === 'undefined') return
    const root = document.documentElement
    const sync = () => setIsDark(root.classList.contains('dark'))
    sync()

    if (typeof MutationObserver === 'undefined') return
    const observer = new MutationObserver(sync)
    observer.observe(root, { attributes: true, attributeFilter: ['class'] })
    return () => observer.disconnect()
  }, [])

  return isDark
}

interface ErrorBoundaryProps {
  resetKey: string
  children: ReactNode
}

interface ErrorBoundaryState {
  hasError: boolean
  errorMessage: string
}

/** 隔离 Sandpack 与预览代码异常，防止拖垮宿主工作台页面 */
class SandpackErrorBoundary extends Component<ErrorBoundaryProps, ErrorBoundaryState> {
  state: ErrorBoundaryState = { hasError: false, errorMessage: '' }

  static getDerivedStateFromError(error: Error): ErrorBoundaryState {
    return {
      hasError: true,
      errorMessage: error?.message || '预览组件发生未预期异常',
    }
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    // 仅在开发/控制台记录，不影响宿主渲染
    console.warn('[SandpackErrorBoundary]', error, info.componentStack)
  }

  componentDidUpdate(prevProps: ErrorBoundaryProps) {
    if (prevProps.resetKey !== this.props.resetKey && this.state.hasError) {
      this.setState({ hasError: false, errorMessage: '' })
    }
  }

  render() {
    if (!this.state.hasError) return this.props.children
    return (
      <div
        role="alert"
        className="rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] p-5 text-xs text-[var(--accent-danger)] space-y-2.5"
      >
        <div className="flex items-center gap-2 font-semibold">
          <FiAlertCircle className="w-4 h-4 shrink-0" />
          <span>实时预览渲染异常（已安全隔离）</span>
        </div>
        <p className="font-mono break-all opacity-90">{this.state.errorMessage}</p>
        <button
          type="button"
          onClick={() => this.setState({ hasError: false, errorMessage: '' })}
          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-[var(--accent-danger-border)] bg-[var(--surface-card)] text-[var(--text-primary)] hover:bg-[var(--surface-subtle)] transition-colors cursor-pointer"
        >
          <FiRefreshCw className="w-3.5 h-3.5" />
          <span>重试加载预览</span>
        </button>
      </div>
    )
  }
}

function stringifyConsoleArg(item: unknown): string {
  if (typeof item === 'string') return item
  if (item === null || item === undefined) return String(item)
  if (typeof item === 'object') {
    const obj = item as { message?: unknown; name?: unknown; stack?: unknown }
    if (typeof obj.message === 'string') {
      const prefix = typeof obj.name === 'string' && obj.name ? `${obj.name}: ` : ''
      return `${prefix}${obj.message}`
    }
    try {
      return JSON.stringify(item)
    } catch {
      return String(item)
    }
  }
  return String(item)
}

function parseLineAndCol(text: string): { line?: number; column?: number } {
  const fullMatch = text.match(/:(\d+):(\d+)\b/)
  if (fullMatch) {
    return { line: Number(fullMatch[1]), column: Number(fullMatch[2]) }
  }
  const lineMatch = text.match(/\bline\s+(\d+)\b/i)
  if (lineMatch) {
    return { line: Number(lineMatch[1]) }
  }
  return {}
}

interface SandpackDiagnosticBarProps {
  activeFile: string
  entryLanguage: string
  repairRound: number
  isRepairing: boolean
  onRequestRepair?: (payload: SandpackRepairPayload) => void
}

/**
 * 必须挂载在 SandpackProvider 内部：
 * 结合 useSandpack().sandpack.error 与 useSandpackConsole 实时捕获编译/打包/运行时报错。
 */
function SandpackDiagnosticBar({
  activeFile,
  entryLanguage,
  repairRound,
  isRepairing,
  onRequestRepair,
}: SandpackDiagnosticBarProps) {
  const { sandpack } = useSandpack()
  const { logs } = useSandpackConsole({ resetOnPreviewRestart: true })

  const diagnostics = useMemo<RepairDiagnosticItem[]>(() => {
    const items: RepairDiagnosticItem[] = []
    const seen = new Set<string>()

    const pushUnique = (item: RepairDiagnosticItem) => {
      const msg = item.message.trim()
      if (!msg) return
      const key = `${item.file || ''}:${item.line ?? ''}:${msg}`
      if (seen.has(key)) return
      seen.add(key)
      items.push({ ...item, message: msg })
    }

    const bundlerErr = sandpack?.error
    if (bundlerErr && typeof bundlerErr.message === 'string' && bundlerErr.message.trim()) {
      const errObj = bundlerErr as {
        message: string
        line?: number
        column?: number
        path?: string
        title?: string
      }
      const parsedPos = parseLineAndCol(errObj.message)
      pushUnique({
        source: 'sandpack',
        message: errObj.message,
        file: errObj.path || activeFile,
        line: typeof errObj.line === 'number' ? errObj.line : parsedPos.line,
        column: typeof errObj.column === 'number' ? errObj.column : parsedPos.column,
        code: errObj.title,
        severity: 'error',
      })
    }

    if (Array.isArray(logs)) {
      for (const entry of logs) {
        if (!entry || entry.method !== 'error') continue
        const parts = Array.isArray(entry.data)
          ? entry.data.map(stringifyConsoleArg).filter(Boolean)
          : []
        const message = parts.join(' ').trim()
        if (!message) continue
        const pos = parseLineAndCol(message)
        pushUnique({
          source: 'sandpack',
          message,
          file: activeFile,
          line: pos.line,
          column: pos.column,
          severity: 'error',
        })
      }
    }

    return items
  }, [activeFile, logs, sandpack?.error])

  if (diagnostics.length === 0) return null

  const normalizedRound = Math.max(0, Math.floor(repairRound))
  const reachedLimit = normalizedRound >= MAX_AUTO_REPAIR_ROUNDS
  const nextRound = Math.min(MAX_AUTO_REPAIR_ROUNDS, normalizedRound + 1)
  const latestCode =
    sandpack?.files?.[activeFile]?.code ??
    sandpack?.files?.[sandpack.activeFile]?.code ??
    ''

  return (
    <div
      role="alert"
      data-testid="sandpack-diagnostic-bar"
      className="rounded-xl border border-[var(--accent-danger-border)] bg-[var(--accent-danger-soft)] p-3.5 space-y-2.5 text-xs"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-1.5 font-semibold text-[var(--accent-danger)]">
          <FiAlertCircle className="w-3.5 h-3.5 shrink-0" />
          <span>检测到 {diagnostics.length} 条预览报错</span>
        </div>

        <div className="flex items-center gap-2 flex-wrap">
          {reachedLimit ? (
            <button
              type="button"
              disabled
              className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-lg border border-[var(--border-default)] bg-[var(--surface-card)] text-[var(--text-muted)] text-xs font-medium opacity-75 cursor-not-allowed"
            >
              <FiTool className="w-3.5 h-3.5" />
              <span>已达自动修复 2 轮上限，请手动微调代码</span>
            </button>
          ) : (
            <button
              type="button"
              disabled={isRepairing || !onRequestRepair}
              onClick={() =>
                onRequestRepair?.({
                  diagnostics,
                  code: latestCode,
                  language: entryLanguage,
                  nextRound,
                })
              }
              className="inline-flex items-center gap-1.5 px-3 py-1 rounded-lg bg-[var(--accent-danger)] text-white text-xs font-medium hover:opacity-90 disabled:opacity-50 disabled:cursor-not-allowed transition-opacity cursor-pointer"
            >
              <FiTool className="w-3.5 h-3.5" />
              <span>
                {isRepairing
                  ? `自动修复中（第 ${nextRound}/${MAX_AUTO_REPAIR_ROUNDS} 轮）…`
                  : `回传 Agent 自动修复（第 ${nextRound}/${MAX_AUTO_REPAIR_ROUNDS} 轮）`}
              </span>
            </button>
          )}
        </div>
      </div>

      <ul className="space-y-1 max-h-36 overflow-y-auto pr-1">
        {diagnostics.slice(0, 6).map((item, idx) => (
          <li
            key={`${item.file || ''}-${item.line ?? 0}-${idx}`}
            className="font-mono text-[11.5px] leading-relaxed text-[var(--text-primary)] bg-[var(--surface-card)]/85 border border-[var(--accent-danger-border)]/60 rounded-lg px-2.5 py-1.5 break-words"
          >
            {(item.file || item.line !== undefined) && (
              <span className="text-[var(--accent-danger)] font-semibold mr-1.5">
                {[
                  item.file,
                  item.line !== undefined ? `L${item.line}` : '',
                  item.column !== undefined ? `:${item.column}` : '',
                ]
                  .filter(Boolean)
                  .join(' ')}
              </span>
            )}
            <span>{item.message}</span>
          </li>
        ))}
      </ul>
    </div>
  )
}

export function SandpackPreview({
  config,
  repairRound = 0,
  isRepairing = false,
  height = 440,
  showEditor = true,
  onRequestRepair,
}: SandpackPreviewProps) {
  const isDark = useGlobalDarkMode()

  // 用文件内容签名作为隔离边界 resetKey 与 Provider key，确保代码更新后重新干净挂载
  const configKey = useMemo(
    () =>
      `${config.template}:${config.activeFile}:${Object.entries(config.files)
        .map(([k, v]) => `${k}(${v.length})`)
        .join('|')}`,
    [config.activeFile, config.files, config.template]
  )

  return (
    <div className="space-y-3" data-testid="sandpack-preview-container">
      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--text-muted)]">
        <span className="inline-flex items-center gap-1.5 font-mono">
          <span className="px-2 py-0.5 rounded-md bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--text-secondary)]">
            {config.template}
          </span>
          <span>{config.activeFile}</span>
        </span>
        <span>
          沙箱隔离运行 · 主题：{isDark ? '深色' : '浅色'}
        </span>
      </div>

      <SandpackErrorBoundary resetKey={configKey}>
        <SandpackProvider
          key={configKey}
          template={config.template}
          theme={isDark ? 'dark' : 'light'}
          files={config.files}
          options={{
            activeFile: config.activeFile,
            autorun: true,
            recompileMode: 'delayed',
            recompileDelay: 400,
          }}
        >
          <SandpackDiagnosticBar
            activeFile={config.activeFile}
            entryLanguage={config.entryLanguage}
            repairRound={repairRound}
            isRepairing={isRepairing}
            onRequestRepair={onRequestRepair}
          />

          <div className="rounded-xl overflow-hidden border border-[var(--border-default)] shadow-[var(--shadow-card)]">
            <SandpackLayout>
              {showEditor && (
                <SandpackCodeEditor
                  showLineNumbers
                  showInlineErrors
                  wrapContent
                  style={{ height }}
                />
              )}
              <SandpackFrame
                showOpenInCodeSandbox={false}
                showRefreshButton
                style={{ height }}
              />
            </SandpackLayout>
          </div>
        </SandpackProvider>
      </SandpackErrorBoundary>
    </div>
  )
}

export default SandpackPreview
