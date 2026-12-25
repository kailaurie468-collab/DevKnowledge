import { Component, type ErrorInfo, type ReactNode } from 'react'
import { FiAlertTriangle, FiBookOpen, FiRefreshCw } from 'react-icons/fi'
import { Button } from '@/components/ui'

interface WikiGraphErrorBoundaryProps {
  children: ReactNode
  onBackToContent?: () => void
}

interface WikiGraphErrorBoundaryState {
  hasError: boolean
  errorMessage: string
}

/**
 * 独立的 WebGL / 3D 图谱错误边界：
 * 当浏览器禁用 WebGL、显卡上下文丢失或 Three.js 渲染异常时优雅降级，防止整页白屏。
 */
export class WikiGraphErrorBoundary extends Component<
  WikiGraphErrorBoundaryProps,
  WikiGraphErrorBoundaryState
> {
  constructor(props: WikiGraphErrorBoundaryProps) {
    super(props)
    this.state = { hasError: false, errorMessage: '' }
  }

  static getDerivedStateFromError(error: Error): WikiGraphErrorBoundaryState {
    return {
      hasError: true,
      errorMessage: error?.message || 'WebGL 上下文不可用或初始化失败',
    }
  }

  componentDidCatch(error: Error, errorInfo: ErrorInfo) {
    console.error('[WikiGraphErrorBoundary] 3D 图谱渲染失败:', error, errorInfo)
  }

  handleRetry = () => {
    this.setState({ hasError: false, errorMessage: '' })
  }

  render() {
    if (!this.state.hasError) {
      return this.props.children
    }

    return (
      <div className="flex-1 h-full flex items-center justify-center p-6 bg-[var(--surface-canvas)]">
        <div className="max-w-md w-full rounded-2xl bg-[var(--surface-card)] border border-[var(--border-default)] shadow-[var(--shadow-card)] p-6 text-center space-y-4">
          <div className="w-11 h-11 rounded-xl bg-[var(--accent-amber-soft)] border border-[var(--accent-amber-border)] text-[var(--accent-amber)] inline-flex items-center justify-center mx-auto">
            <FiAlertTriangle className="w-5 h-5" />
          </div>

          <div className="space-y-1.5">
            <h3 className="text-base font-semibold text-[var(--text-primary)]">
              3D 知识图谱暂不可用
            </h3>
            <p className="text-sm text-[var(--text-secondary)] leading-relaxed">
              当前浏览器未开启硬件加速或 WebGL 渲染受限，已自动降级以保护页面稳定。你仍可在「文档」视图正常浏览全部页面与双链。
            </p>
            {this.state.errorMessage && (
              <p className="text-xs font-mono text-[var(--text-muted)] bg-[var(--surface-subtle)] rounded-lg px-3 py-1.5 break-words">
                {this.state.errorMessage}
              </p>
            )}
          </div>

          <div className="flex items-center justify-center gap-2.5 pt-1">
            {this.props.onBackToContent && (
              <Button
                variant="primary"
                size="sm"
                onClick={this.props.onBackToContent}
                icon={<FiBookOpen className="w-3.5 h-3.5" />}
              >
                返回文档视图
              </Button>
            )}
            <Button
              variant="secondary"
              size="sm"
              onClick={this.handleRetry}
              icon={<FiRefreshCw className="w-3.5 h-3.5" />}
            >
              重新尝试
            </Button>
          </div>
        </div>
      </div>
    )
  }
}
