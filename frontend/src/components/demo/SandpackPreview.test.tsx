import { describe, expect, it, vi, beforeEach } from 'vitest'
import { fireEvent, render, screen } from '@testing-library/react'
import type { ReactNode } from 'react'
import type { SandpackConfig } from '@/utils/codeExtract'

const mockState = {
  sandpackError: null as {
    message: string
    line?: number
    column?: number
    path?: string
    title?: string
  } | null,
  consoleLogs: [] as Array<{ method: string; data: unknown[] }>,
  lastTheme: '' as string,
  throwInFrame: false,
}

vi.mock('@codesandbox/sandpack-react', () => ({
  SandpackProvider: ({
    children,
    theme,
  }: {
    children: ReactNode
    theme?: string
  }) => {
    mockState.lastTheme = String(theme || '')
    return <div data-testid="mock-sandpack-provider" data-theme={mockState.lastTheme}>{children}</div>
  },
  SandpackLayout: ({ children }: { children: ReactNode }) => (
    <div data-testid="mock-sandpack-layout">{children}</div>
  ),
  SandpackCodeEditor: () => <div data-testid="mock-sandpack-editor" />,
  SandpackPreview: () => {
    if (mockState.throwInFrame) {
      throw new Error('Simulated preview crash')
    }
    return <div data-testid="mock-sandpack-frame" />
  },
  useSandpack: () => ({
    sandpack: {
      error: mockState.sandpackError,
      activeFile: '/App.tsx',
      files: {
        '/App.tsx': { code: 'export default function App() { return <div>Broken</div> }' },
      },
    },
  }),
  useSandpackConsole: () => ({
    logs: mockState.consoleLogs,
  }),
}))

import { SandpackPreview } from '@/components/demo/SandpackPreview'

const sampleConfig: SandpackConfig = {
  template: 'react-ts',
  activeFile: '/App.tsx',
  entryLanguage: 'tsx',
  sourceBlockIndices: [0],
  files: {
    '/App.tsx': 'export default function App() { return <div>Broken</div> }',
  },
}

describe('SandpackPreview 报错捕获、主题适配与 2 轮自动修复上限', () => {
  beforeEach(() => {
    mockState.sandpackError = null
    mockState.consoleLogs = []
    mockState.lastTheme = ''
    mockState.throwInFrame = false
    document.documentElement.classList.remove('dark')
  })

  it('无报错时不渲染诊断条，并跟随全局 dark class 切换主题', () => {
    document.documentElement.classList.add('dark')
    render(<SandpackPreview config={sampleConfig} repairRound={0} />)
    expect(screen.getByTestId('mock-sandpack-provider')).toHaveAttribute('data-theme', 'dark')
    expect(screen.queryByTestId('sandpack-diagnostic-bar')).not.toBeInTheDocument()
  })

  it('捕获编译报错与控制台运行报错，并在第 1/2 轮点击后回传诊断信息', () => {
    mockState.sandpackError = {
      message: 'SyntaxError: Unexpected token',
      line: 12,
      column: 5,
      path: '/App.tsx',
      title: 'CompileError',
    }
    mockState.consoleLogs = [
      { method: 'log', data: ['normal log'] },
      { method: 'error', data: ['TypeError: cannot read x at /App.tsx:18:3'] },
    ]
    const onRepair = vi.fn()

    render(
      <SandpackPreview
        config={sampleConfig}
        repairRound={0}
        onRequestRepair={onRepair}
      />
    )

    expect(screen.getByTestId('sandpack-diagnostic-bar')).toBeInTheDocument()
    expect(screen.getByText(/检测到 2 条预览报错/)).toBeInTheDocument()
    expect(screen.getByText(/L12/)).toBeInTheDocument()

    const repairBtn = screen.getByRole('button', { name: /回传 Agent 自动修复（第 1\/2 轮）/ })
    fireEvent.click(repairBtn)

    expect(onRepair).toHaveBeenCalledTimes(1)
    expect(onRepair).toHaveBeenCalledWith(
      expect.objectContaining({
        nextRound: 1,
        language: 'tsx',
        diagnostics: expect.arrayContaining([
          expect.objectContaining({ line: 12, message: 'SyntaxError: Unexpected token' }),
          expect.objectContaining({ line: 18, message: 'TypeError: cannot read x at /App.tsx:18:3' }),
        ]),
      })
    )
  })

  it('repairRound === 1 时展示第 2/2 轮按钮，repairRound >= 2 时禁用并锁死提示上限', () => {
    mockState.sandpackError = {
      message: 'ReferenceError: foo is not defined',
      line: 4,
    }
    const onRepair = vi.fn()

    const { rerender } = render(
      <SandpackPreview
        config={sampleConfig}
        repairRound={1}
        onRequestRepair={onRepair}
      />
    )
    expect(
      screen.getByRole('button', { name: /回传 Agent 自动修复（第 2\/2 轮）/ })
    ).toBeEnabled()

    rerender(
      <SandpackPreview
        config={sampleConfig}
        repairRound={2}
        onRequestRepair={onRepair}
      />
    )
    const lockedBtn = screen.getByRole('button', {
      name: /已达自动修复 2 轮上限，请手动微调代码/,
    })
    expect(lockedBtn).toBeDisabled()
    fireEvent.click(lockedBtn)
    expect(onRepair).not.toHaveBeenCalled()
  })

  it('内嵌 ErrorBoundary 隔离异常渲染，不拖垮宿主页面', () => {
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const errSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    mockState.throwInFrame = true

    render(<SandpackPreview config={sampleConfig} repairRound={0} />)
    expect(screen.getByText(/实时预览渲染异常（已安全隔离）/)).toBeInTheDocument()
    expect(screen.getByText(/Simulated preview crash/)).toBeInTheDocument()

    warnSpy.mockRestore()
    errSpy.mockRestore()
  })
})
