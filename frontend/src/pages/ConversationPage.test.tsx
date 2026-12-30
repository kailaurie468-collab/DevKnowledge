import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { ConversationPage } from './ConversationPage'
import { ApiError } from '@/api/client'
import { conversationsApi } from '@/api/conversations'
import { evalFeedbackApi } from '@/api/evalFeedback'
import { kbApi } from '@/api/kb'
import { settingsApi } from '@/api/settings'
import { NotifyProvider } from '@/stores/notify'
import { useAuthStore } from '@/stores/authStore'
import { useConversationStore } from '@/stores/conversationStore'
import { emitAiConfigsChanged } from '@/utils/aiConfigEvents'
import { abortAllSessionStreams } from '@/utils/conversationStreamManager'
import type { DemoMessage, DemoSession } from '@/types/conversation'
import type { SSEChunk } from '@/hooks/useSSE'

const SESSION_1: DemoSession = {
  id: 'sess-1',
  title: 'React Hook 调试',
  language: 'typescript',
  retrievalSource: 'auto',
  kbId: 'kb-1',
  topK: 5,
  messageCount: 2,
  createdAt: '2026-12-26T10:00:00Z',
  updatedAt: '2026-12-26T10:10:00Z',
}

const SESSION_2: DemoSession = {
  id: 'sess-2',
  title: 'WebFlux 背压排查',
  language: 'java',
  retrievalSource: 'rag',
  kbId: 'kb-1',
  topK: 4,
  messageCount: 2,
  createdAt: '2026-12-26T09:00:00Z',
  updatedAt: '2026-12-26T09:30:00Z',
}

const SESSION_1_MESSAGES: DemoMessage[] = [
  {
    id: 'msg-u1',
    sessionId: 'sess-1',
    role: 'user',
    content: '帮我写一个防抖 Hook',
    createdAt: '2026-12-26T10:00:00Z',
  },
  {
    id: 'msg-a1',
    sessionId: 'sess-1',
    role: 'assistant',
    content: '这里是初始的 useDebounce 实现。',
    metadata: { demoId: 'demo-101', model: 'gpt-4o-mini', tokensUsed: 120 },
    createdAt: '2026-12-26T10:00:05Z',
  },
]

const SESSION_2_MESSAGES: DemoMessage[] = [
  {
    id: 'msg-u2',
    sessionId: 'sess-2',
    role: 'user',
    content: '把它改成带限流的版本',
    rewrittenQuery: '将 WebFlux SSE 推送端点改成带背压限流的版本',
    createdAt: '2026-12-26T09:05:00Z',
  },
  {
    id: 'msg-a2',
    sessionId: 'sess-2',
    role: 'assistant',
    content: '可以使用 onBackpressureBuffer 控制背压。',
    createdAt: '2026-12-26T09:05:06Z',
  },
]

function makeControlledStream() {
  const queue: SSEChunk[] = []
  let resolver: (() => void) | null = null
  let closed = false
  let aborted = false

  const push = (chunk: SSEChunk) => {
    queue.push(chunk)
    resolver?.()
    resolver = null
  }

  const end = () => {
    closed = true
    resolver?.()
    resolver = null
  }

  const generatorFn = (signal: AbortSignal) => {
    signal.addEventListener('abort', () => {
      aborted = true
      closed = true
      resolver?.()
      resolver = null
    })

    async function* iter(): AsyncGenerator<SSEChunk> {
      while (true) {
        while (queue.length > 0) {
          yield queue.shift()!
        }
        if (closed || signal.aborted) return
        await new Promise<void>((resolve) => {
          resolver = resolve
        })
      }
    }

    return iter()
  }

  return { generatorFn, push, end, isAborted: () => aborted }
}

function renderPage(initialEntry = '/conversations') {
  return render(
    <NotifyProvider>
      <MemoryRouter initialEntries={[initialEntry]}>
        <ConversationPage />
      </MemoryRouter>
    </NotifyProvider>
  )
}

describe('ConversationPage 多轮对话双栏界面', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    abortAllSessionStreams()
    localStorage.removeItem('devknowledge.conversations.sessionListCollapsed')
    useConversationStore.getState().reset()
    useAuthStore.setState({ user: null, isAuthenticated: false, isLoading: false })
    vi.spyOn(settingsApi, 'getAllConfigs').mockResolvedValue([])
  })

  it('未登录访问时展示温和登录引导卡且不裸发 401 会话请求', () => {
    const listSpy = vi.spyOn(conversationsApi, 'listSessions')
    const kbSpy = vi.spyOn(kbApi, 'getKbs')
    const aiConfigSpy = vi.spyOn(settingsApi, 'getAllConfigs')

    renderPage()

    expect(screen.getByText('前往登录')).toBeInTheDocument()
    expect(screen.getByText(/请先登录后开启多轮上下文对话/)).toBeInTheDocument()
    expect(listSpy).not.toHaveBeenCalled()
    expect(kbSpy).not.toHaveBeenCalled()
    expect(aiConfigSpy).not.toHaveBeenCalled()
  })

  it('支持会话切换、展示已消解追问徽章、配置 PATCH 与点赞反馈', async () => {
    useAuthStore.setState({
      user: { id: 'u-1', email: 'dev@example.com' },
      isAuthenticated: true,
      isLoading: false,
    })

    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([
      {
        id: 'kb-1',
        name: '前端知识库',
        documentCount: 12,
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
    ])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    const getSessionSpy = vi.spyOn(conversationsApi, 'getSession').mockImplementation(async (id) => {
      if (id === 'sess-2') return { session: SESSION_2, messages: SESSION_2_MESSAGES }
      return { session: SESSION_1, messages: SESSION_1_MESSAGES }
    })
    const updateSpy = vi
      .spyOn(conversationsApi, 'updateSession')
      .mockResolvedValue({ ...SESSION_1, retrievalSource: 'wiki' })
    const feedbackSpy = vi.spyOn(evalFeedbackApi, 'submitFeedback').mockResolvedValue({
      id: 'fb-1',
      demoId: 'demo-101',
      sourceType: 'demo',
      status: 'pending',
      consentForEval: false,
      createdAt: '2026-12-26T10:15:00Z',
    })

    renderPage()

    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })
    expect(getSessionSpy).toHaveBeenCalledWith('sess-1')

    // 点赞触发 /api/eval-feedback
    fireEvent.click(screen.getByRole('button', { name: '点赞这条回答' }))
    await waitFor(() => {
      expect(feedbackSpy).toHaveBeenCalledWith(
        expect.objectContaining({ demoId: 'demo-101', rating: 'thumbs_up' })
      )
    })

    // 切换检索源触发 PATCH
    fireEvent.click(screen.getByRole('button', { name: 'Wiki' }))
    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith('sess-1', { retrievalSource: 'wiki' })
    })

    // 切换至会话 2，展示「已消解追问」徽章
    fireEvent.click(screen.getByText('WebFlux 背压排查'))
    await waitFor(() => {
      expect(screen.getByText('可以使用 onBackpressureBuffer 控制背压。')).toBeInTheDocument()
    })
    expect(
      screen.getByText('已消解追问：将 WebFlux SSE 推送端点改成带背压限流的版本')
    ).toBeInTheDocument()
  })

  it('发送追问流式接收 metadata/tool/text 并支持停止生成', async () => {
    useAuthStore.setState({
      user: { id: 'u-1', email: 'dev@example.com' },
      isAuthenticated: true,
      isLoading: false,
    })

    const sendStream = makeControlledStream()
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
    })
    const sendSpy = vi
      .spyOn(conversationsApi, 'sendMessage')
      .mockReturnValue(sendStream.generatorFn)

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    const input = screen.getByRole('textbox', { name: '多轮对话输入框' })
    fireEvent.change(input, { target: { value: '加上取消功能' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })

    await waitFor(() => {
      expect(sendSpy).toHaveBeenCalledTimes(1)
    })

    sendStream.push({
      event: 'metadata',
      data: JSON.stringify({
        userMessageId: 'msg-u-new',
        messageId: 'msg-a-new',
        rewrittenQuery: '给 useDebounce Hook 加上 AbortController 取消功能',
      }),
    })
    sendStream.push({ event: 'text', data: '已为你补充 cancel 方法' })

    await waitFor(() => {
      expect(
        screen.getByText('已消解追问：给 useDebounce Hook 加上 AbortController 取消功能')
      ).toBeInTheDocument()
      expect(screen.getByText('已为你补充 cancel 方法')).toBeInTheDocument()
    })

    // 点击底部停止生成按钮中止流，并保留部分文本标注「已停止（未落库）」
    const stopButtons = screen.getAllByRole('button', { name: '停止生成' })
    fireEvent.click(stopButtons[stopButtons.length - 1])

    await waitFor(() => {
      expect(sendStream.isAborted()).toBe(true)
      expect(screen.getByText('已停止（未落库）')).toBeInTheDocument()
    })
  })

  it('重新生成中止时保留原回答，正常完成时原子替换旧消息', async () => {
    useAuthStore.setState({
      user: { id: 'u-1', email: 'dev@example.com' },
      isAuthenticated: true,
      isLoading: false,
    })

    const abortableRegen = makeControlledStream()
    const completeRegen = makeControlledStream()
    let callCount = 0

    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
    })
    const regenSpy = vi.spyOn(conversationsApi, 'regenerateMessage').mockImplementation(() => {
      callCount += 1
      return callCount === 1 ? abortableRegen.generatorFn : completeRegen.generatorFn
    })

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    // 第 1 次重新生成：流到一半点击停止 -> 原回答必须无损恢复
    fireEvent.click(screen.getByRole('button', { name: '重新生成' }))
    await waitFor(() => expect(regenSpy).toHaveBeenCalledTimes(1))
    abortableRegen.push({ event: 'text', data: '临时未完成内容' })
    await waitFor(() => expect(screen.getByText('临时未完成内容')).toBeInTheDocument())

    const stopButtons = screen.getAllByRole('button', { name: '停止生成' })
    fireEvent.click(stopButtons[stopButtons.length - 1])

    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })
    expect(screen.queryByText('临时未完成内容')).toBeNull()

    // 第 2 次重新生成：正常完成 -> 原子替换原消息
    fireEvent.click(screen.getByRole('button', { name: '重新生成' }))
    await waitFor(() => expect(regenSpy).toHaveBeenCalledTimes(2))
    completeRegen.push({
      event: 'metadata',
      data: JSON.stringify({ messageId: 'msg-a1-v2', demoId: 'demo-102' }),
    })
    completeRegen.push({ event: 'text', data: '这是全新生成的第二版防抖 Hook 实现。' })
    completeRegen.end()

    await waitFor(() => {
      expect(screen.getByText('这是全新生成的第二版防抖 Hook 实现。')).toBeInTheDocument()
    })
    expect(screen.queryByText('这里是初始的 useDebounce 实现。')).toBeNull()
  })

  it('全库精读 CAG：<=48K 可手动开启并展示成本预警且透传 cagMode，>48K 与 0 tokens 禁用', async () => {
    useAuthStore.setState({
      user: { id: 'u-1', email: 'dev@example.com' },
      isAuthenticated: true,
      isLoading: false,
    })

    const sendStream = makeControlledStream()
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([
      {
        id: 'kb-1',
        name: '小型知识库',
        documentCount: 4,
        totalTokens: 12400,
        versionHash: 'ab12cd34ef56',
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
      {
        id: 'kb-big',
        name: '超限知识库',
        documentCount: 80,
        totalTokens: 52000,
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
      {
        id: 'kb-empty',
        name: '空知识库',
        documentCount: 0,
        totalTokens: 0,
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
    ])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockImplementation(async (id) => {
      if (id === 'sess-2') {
        return { session: { ...SESSION_2, kbId: 'kb-big', cagMode: false }, messages: SESSION_2_MESSAGES }
      }
      return { session: SESSION_1, messages: SESSION_1_MESSAGES }
    })
    const updateSpy = vi
      .spyOn(conversationsApi, 'updateSession')
      .mockResolvedValue({ ...SESSION_1, cagMode: true })
    const sendSpy = vi
      .spyOn(conversationsApi, 'sendMessage')
      .mockReturnValue(sendStream.generatorFn)

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    const cagSwitch = screen.getByRole('switch', { name: '全库精读 CAG' })
    expect(cagSwitch).not.toBeDisabled()
    expect(cagSwitch).toHaveAttribute('aria-checked', 'false')
    expect(screen.getByText('12.4K tokens')).toBeInTheDocument()

    // 手动开启 CAG -> 预警条出现 + PATCH cagMode: true
    fireEvent.click(cagSwitch)
    await waitFor(() => {
      expect(cagSwitch).toHaveAttribute('aria-checked', 'true')
      expect(updateSpy).toHaveBeenCalledWith('sess-1', { cagMode: true })
    })
    expect(
      screen.getByText(/全库精读将把整库全文注入前缀，首次冷写消耗较多 Input Tokens/)
    ).toBeInTheDocument()

    // 发送消息 -> 请求体携带 cagMode: true
    const input = screen.getByRole('textbox', { name: '多轮对话输入框' })
    fireEvent.change(input, { target: { value: '总结全库规范' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })
    await waitFor(() => {
      expect(sendSpy).toHaveBeenCalledWith(
        'sess-1',
        expect.objectContaining({ cagMode: true, kbId: 'kb-1' })
      )
    })

    // 中止当前流后切换到绑定 >48K 知识库的会话 -> 开关禁用并提示原因
    const stopButtons = screen.getAllByRole('button', { name: '停止生成' })
    fireEvent.click(stopButtons[stopButtons.length - 1])
    fireEvent.click(screen.getByText('WebFlux 背压排查'))
    await waitFor(() => {
      expect(screen.getByText('可以使用 onBackpressureBuffer 控制背压。')).toBeInTheDocument()
    })
    const bigCagSwitch = screen.getByRole('switch', { name: '全库精读 CAG' })
    expect(bigCagSwitch).toBeDisabled()
    expect(bigCagSwitch).toHaveAttribute(
      'title',
      '当前知识库体量超过 48K Tokens 上限，请使用混合检索'
    )
  })

  it('不再渲染语言下拉选择器，并准确展示上下文占用水位与自动压缩标签', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
      contextUsage: {
        usedTokens: 86400,
        inputBudget: 120000,
        contextWindow: 128000,
        usageRatio: 0.72,
        warningThreshold: 0.7,
        modelName: 'gpt-4o-mini',
        folded: true,
        foldedToolCount: 2,
        compacted: true,
        compactedGroupCount: 3,
      },
    })

    renderPage()
    await waitFor(() => {
      expect(screen.getByTestId('context-usage-meter')).toBeInTheDocument()
    })

    expect(screen.queryByText('选择语言')).not.toBeInTheDocument()
    // 迷你环形指示器平时仅展示简洁百分比，点击后向上弹出完整明细与自动压缩提示
    expect(screen.getByTestId('context-usage-meter')).toHaveTextContent('72%')
    fireEvent.click(screen.getByTestId('context-usage-meter'))
    const popover = screen.getByTestId('session-telemetry-popover')
    expect(popover).toHaveTextContent('86.4K / 120K')
    expect(popover).toHaveTextContent('已自动压缩')
  })

  it('流式输出中途收到 error 事件后立即退出生成中、保留已输出半成品内容并支持一键重试', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
    })

    const firstStream = makeControlledStream()
    const retryStream = makeControlledStream()
    const sendSpy = vi
      .spyOn(conversationsApi, 'sendMessage')
      .mockReturnValueOnce(firstStream.generatorFn)
      .mockReturnValueOnce(retryStream.generatorFn)

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    const input = screen.getByRole('textbox', { name: '多轮对话输入框' })
    fireEvent.change(input, { target: { value: '什么是flux' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })

    await waitFor(() => {
      expect(sendSpy).toHaveBeenCalledTimes(1)
    })

    // 模拟已输出部分正文后，后端推送流式超时 error 并关闭流
    firstStream.push({ event: 'text', data: 'Flux 是单向数据流架构模式，告诉我具体' })
    firstStream.push({ event: 'error', data: 'AI 上游流式响应空闲超时（45秒内未收到新数据）' })
    firstStream.end()

    await waitFor(() => {
      expect(screen.queryByRole('button', { name: '停止生成' })).not.toBeInTheDocument()
      expect(screen.getByText(/Flux 是单向数据流架构模式，告诉我具体/)).toBeInTheDocument()
      expect(
        screen.getByText(/生成中断（未落库）：AI 上游流式响应空闲超时（45秒内未收到新数据）/)
      ).toBeInTheDocument()
    })

    // 点击重试按钮 -> 清理未落库半成品并重新发送原提问
    const retryBtn = screen.getByRole('button', { name: '重试' })
    fireEvent.click(retryBtn)

    await waitFor(() => {
      expect(sendSpy).toHaveBeenCalledTimes(2)
      expect(sendSpy).toHaveBeenLastCalledWith(
        'sess-1',
        expect.objectContaining({ prompt: '什么是flux' })
      )
    })

    retryStream.push({ event: 'text', data: 'Flux 是 Meta 提出的前端单向数据流架构。' })
    retryStream.push({
      event: 'metadata',
      data: JSON.stringify({
        userMessageId: 'msg-u-flux-ok',
        assistantMessageId: 'msg-a-flux-ok',
        demoId: 'demo-flux-ok',
      }),
    })
    retryStream.end()

    await waitFor(() => {
      expect(screen.getByText('Flux 是 Meta 提出的前端单向数据流架构。')).toBeInTheDocument()
      expect(screen.queryByText(/生成中断（未落库）/)).not.toBeInTheDocument()
    })
  })

  it('切换到消息条数相同的另一会话时，仍会滚到最新对话而非停在第一条消息', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockImplementation(async (id) => ({
      session: id === 'sess-2' ? SESSION_2 : SESSION_1,
      messages: id === 'sess-2' ? SESSION_2_MESSAGES : SESSION_1_MESSAGES,
    }))

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    const container = screen.getByTestId('conversation-scroll-container')
    Object.defineProperty(container, 'scrollHeight', { value: 2400, configurable: true })
    Object.defineProperty(container, 'clientHeight', { value: 600, configurable: true })
    vi.spyOn(container, 'getBoundingClientRect').mockReturnValue({
      top: 100,
      bottom: 700,
      left: 0,
      right: 800,
      width: 800,
      height: 600,
      x: 0,
      y: 100,
      toJSON: () => {},
    })
    const origGetRect = HTMLElement.prototype.getBoundingClientRect
    const rectSpy = vi
      .spyOn(HTMLElement.prototype, 'getBoundingClientRect')
      .mockImplementation(function (this: HTMLElement) {
        if (this.getAttribute('data-latest-user-message') === 'true') {
          // 最新 query 在容器内 y=2050，距底部 350px <= 600px（一屏内可完整展示最新一轮）
          const top = 100 + 2050 - container.scrollTop
          return {
            top,
            bottom: top + 60,
            left: 0,
            right: 760,
            width: 760,
            height: 60,
            x: 0,
            y: top,
            toJSON: () => {},
          }
        }
        return origGetRect.call(this)
      })
    // 模拟用户在旧会话中手动向上回看到顶部（第一条消息）
    container.scrollTop = 0
    fireEvent.scroll(container)

    try {
      // 切换到同样只有 2 条消息的 SESSION_2（此前 messages.length 不变会导致滚动不触发）
      fireEvent.click(screen.getByText('WebFlux 背压排查'))

      await waitFor(() => {
        expect(screen.getByText('可以使用 onBackpressureBuffer 控制背压。')).toBeInTheDocument()
      })

      await waitFor(() => {
        expect(container.scrollTop).toBe(2400)
      })
    } finally {
      rectSpy.mockRestore()
    }
  })

  it('进入长回复会话且最新一轮超过一屏时，自动定位到最新一条 user query 顶部', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])

    const multiTurnMessages: DemoMessage[] = [
      {
        id: 'm-u1',
        sessionId: 'sess-1',
        role: 'user',
        content: '第一轮历史提问',
        createdAt: '2026-12-26T10:00:00Z',
      },
      {
        id: 'm-a1',
        sessionId: 'sess-1',
        role: 'assistant',
        content: '第一轮历史回答',
        createdAt: '2026-12-26T10:00:05Z',
      },
      {
        id: 'm-u2',
        sessionId: 'sess-1',
        role: 'user',
        content: '最新一轮深度提问',
        createdAt: '2026-12-26T10:05:00Z',
      },
      {
        id: 'm-a2',
        sessionId: 'sess-1',
        role: 'assistant',
        content: '这是一段超过一屏高度的超长回答内容。',
        createdAt: '2026-12-26T10:05:10Z',
      },
    ]

    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockImplementation(async (id) => ({
      session: id === 'sess-2' ? SESSION_2 : SESSION_1,
      messages: id === 'sess-2' ? multiTurnMessages : SESSION_1_MESSAGES,
    }))

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    const container = screen.getByTestId('conversation-scroll-container')
    Object.defineProperty(container, 'scrollHeight', { value: 3200, configurable: true })
    Object.defineProperty(container, 'clientHeight', { value: 600, configurable: true })
    vi.spyOn(container, 'getBoundingClientRect').mockReturnValue({
      top: 100,
      bottom: 700,
      left: 0,
      right: 800,
      width: 800,
      height: 600,
      x: 0,
      y: 100,
      toJSON: () => {},
    })

    // 拦截最新用户消息气泡的几何位置：其在滚动容器内绝对偏移为 1500px，下方剩余 1700px > 600px（超过一屏）
    const origGetRect = HTMLElement.prototype.getBoundingClientRect
    const rectSpy = vi
      .spyOn(HTMLElement.prototype, 'getBoundingClientRect')
      .mockImplementation(function (this: HTMLElement) {
        if (this.getAttribute('data-latest-user-message') === 'true') {
          const top = 100 + 1500 - container.scrollTop
          return {
            top,
            bottom: top + 60,
            left: 0,
            right: 760,
            width: 760,
            height: 60,
            x: 0,
            y: top,
            toJSON: () => {},
          }
        }
        return origGetRect.call(this)
      })

    try {
      fireEvent.click(screen.getByText('WebFlux 背压排查'))

      await waitFor(() => {
        expect(screen.getByText('最新一轮深度提问')).toBeInTheDocument()
      })

      await waitFor(() => {
        // 1500 - 16 = 1484：对齐最新 query 顶部并留 16px 上边距
        expect(container.scrollTop).toBe(1484)
      })
    } finally {
      rectSpy.mockRestore()
    }
  })

  it('从知识库切回智能分流时自动清空默认知识库与 CAG，切换到 Wiki 时展示图谱提示与 TopK 并透传 topK', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([
      {
        id: 'kb-1',
        name: '小型知识库',
        documentCount: 4,
        totalTokens: 12400,
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
    ])
    const ragSession: DemoSession = {
      ...SESSION_1,
      retrievalSource: 'rag',
      kbId: 'kb-1',
      cagMode: true,
      topK: 5,
    }
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [ragSession],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: ragSession,
      messages: SESSION_1_MESSAGES,
    })
    const updateSpy = vi
      .spyOn(conversationsApi, 'updateSession')
      .mockImplementation(async (_id, patch) => ({
        ...ragSession,
        ...(patch.retrievalSource ? { retrievalSource: patch.retrievalSource } : {}),
        ...(patch.kbId !== undefined ? { kbId: patch.kbId } : {}),
        ...(patch.cagMode !== undefined ? { cagMode: patch.cagMode } : {}),
        ...(patch.topK !== undefined ? { topK: patch.topK } : {}),
      }))
    const wikiStream = makeControlledStream()
    const sendSpy = vi
      .spyOn(conversationsApi, 'sendMessage')
      .mockReturnValue(wikiStream.generatorFn)

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })
    expect(screen.getByRole('switch', { name: '全库精读 CAG' })).toHaveAttribute(
      'aria-checked',
      'true'
    )

    // 1. 从「知识库」切回「智能分流」-> 清空 kbId、关闭 CAG，显示可选标签并隐藏 TopK/CAG
    fireEvent.click(screen.getByRole('button', { name: '智能分流' }))
    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith('sess-1', {
        retrievalSource: 'auto',
        kbId: null,
        cagMode: false,
      })
    })
    expect(screen.getByText('默认知识库（可选）')).toBeInTheDocument()
    expect(screen.getByText('不指定默认知识库')).toBeInTheDocument()
    expect(screen.queryByRole('switch', { name: '全库精读 CAG' })).not.toBeInTheDocument()
    expect(screen.queryByRole('slider', { name: 'TopK 召回数量' })).not.toBeInTheDocument()

    // 2. 切换到「Wiki」-> 展示全局 Wiki 图谱状态提示、查看链接与 TopK 滑块
    fireEvent.click(screen.getByRole('button', { name: 'Wiki' }))
    await waitFor(() => {
      expect(screen.getByText('自动检索全局 Wiki 知识图谱')).toBeInTheDocument()
    })
    expect(screen.getByRole('link', { name: '查看 Wiki' })).toHaveAttribute('href', '/wiki')
    const topKSlider = screen.getByRole('slider', { name: 'TopK 召回数量' })
    expect(topKSlider).toBeInTheDocument()

    fireEvent.change(topKSlider, { target: { value: '8' } })
    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith('sess-1', { topK: 8 })
    })

    // 发送消息 -> 透传 retrievalSource: 'wiki' 与最新 topK: 8
    const input = screen.getByRole('textbox', { name: '多轮对话输入框' })
    fireEvent.change(input, { target: { value: '梳理架构演进脉络' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })

    await waitFor(() => {
      expect(sendSpy).toHaveBeenCalledWith(
        'sess-1',
        expect.objectContaining({
          retrievalSource: 'wiki',
          topK: 8,
          kbId: undefined,
        })
      )
    })
    wikiStream.end()
  })

  it('在会话中可独立切换已配置的 AI 模型（不改设置页全局默认），不同会话保持各自模型并刷新上下文窗口', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(settingsApi, 'getAllConfigs').mockResolvedValue([
      {
        id: 'cfg-deepseek',
        name: 'DeepSeek 主力',
        provider: 'deepseek',
        apiKeyMasked: 'sk-***111',
        baseUrl: 'https://api.deepseek.com/v1',
        model: 'deepseek-chat',
        maxTokens: 8192,
        isActive: true,
      },
      {
        id: 'cfg-claude',
        name: 'Claude 深度',
        provider: 'anthropic',
        apiKeyMasked: 'sk-***222',
        baseUrl: 'http://127.0.0.1:8083/v1',
        model: 'claude-sonnet-4-5',
        maxTokens: 10000,
        isActive: false,
      },
    ])
    const switchGlobalSpy = vi.spyOn(settingsApi, 'switchConfig').mockResolvedValue(undefined)
    const updateSessionSpy = vi
      .spyOn(conversationsApi, 'updateSession')
      .mockResolvedValue({
        ...SESSION_1,
        aiConfigId: 'cfg-claude',
        aiModel: 'claude-sonnet-4-5',
      })
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockImplementation(async (id) => {
      if (id === 'sess-2') {
        return {
          session: SESSION_2,
          messages: SESSION_2_MESSAGES,
          contextUsage: {
            usedTokens: 1200,
            inputBudget: 55808,
            contextWindow: 64000,
            usageRatio: 0.0215,
            warningThreshold: 0.7,
            modelName: 'deepseek-chat',
          },
        }
      }
      const isSwitched = updateSessionSpy.mock.calls.length > 0
      return {
        session: isSwitched
          ? { ...SESSION_1, aiConfigId: 'cfg-claude', aiModel: 'claude-sonnet-4-5' }
          : SESSION_1,
        messages: SESSION_1_MESSAGES,
        contextUsage: isSwitched
          ? {
              usedTokens: 1200,
              inputBudget: 190000,
              contextWindow: 200000,
              usageRatio: 0.0063,
              warningThreshold: 0.7,
              modelName: 'claude-sonnet-4-5',
            }
          : {
              usedTokens: 1200,
              inputBudget: 55808,
              contextWindow: 64000,
              usageRatio: 0.0215,
              warningThreshold: 0.7,
              modelName: 'deepseek-chat',
            },
      }
    })

    renderPage()

    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('deepseek-chat')
    })
    expect(screen.getByTestId('context-usage-meter')).toHaveTextContent('2.2%')

    // 展开模型下拉框（顶部标注「仅当前会话」）并切换到 Claude 深度
    const selectContainer = screen.getByTestId('session-ai-config-select')
    fireEvent.click(selectContainer.querySelector('button')!)
    expect(screen.getByText('仅当前会话')).toBeInTheDocument()
    fireEvent.click(screen.getByText('Claude 深度 · claude-sonnet-4-5'))

    await waitFor(() => {
      expect(updateSessionSpy).toHaveBeenCalledWith('sess-1', {
        aiConfigId: 'cfg-claude',
        aiModel: 'claude-sonnet-4-5',
      })
    })
    // 绝不修改全局设置默认配置（确保 Demo 生成继续沿用设置页默认模型）
    expect(switchGlobalSpy).not.toHaveBeenCalled()

    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('claude-sonnet-4-5')
      expect(screen.getByTestId('context-usage-meter')).toHaveTextContent('0.6%')
    })

    // 点击迷你环展开浮层校验新模型输入预算已静默更新为 190K
    fireEvent.click(screen.getByTestId('context-usage-meter'))
    expect(screen.getByTestId('session-telemetry-popover')).toHaveTextContent('1.2K / 190K')

    // 切换到未单独绑定模型的会话 2 -> 自动展示全局默认 deepseek-chat，互不干扰
    fireEvent.click(screen.getByText('WebFlux 背压排查'))
    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('deepseek-chat')
    })

    // 校验模型选择器和上下文水位均内嵌在输入框底部工具栏内
    const toolbar = screen.getByTestId('chat-input-toolbar')
    expect(toolbar).toContainElement(screen.getByTestId('session-ai-config-select'))
    expect(toolbar).toContainElement(screen.getByTestId('context-usage-meter'))
  })

  it('展示会话总 KV 缓存命中率、浮层明细（含热轮次与检索层缓存）及逐轮消息缓存微标', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    const cachedMessages: DemoMessage[] = [
      SESSION_1_MESSAGES[0],
      {
        ...SESSION_1_MESSAGES[1],
        metadata: {
          demoId: 'demo-101',
          model: 'deepseek-chat',
          tokensUsed: 2300,
          promptTokens: 2000,
          completionTokens: 300,
          cachedTokens: 1560,
          usageEstimated: false,
          kvCacheHitRate: 0.78,
          embeddingCacheHit: true,
          semanticCacheHit: true,
        },
      },
    ]
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: cachedMessages,
      contextUsage: {
        usedTokens: 4800,
        inputBudget: 55808,
        contextWindow: 64000,
        usageRatio: 0.086,
        warningThreshold: 0.7,
        modelName: 'deepseek-chat',
      },
      cacheEfficiency: {
        totalPromptTokens: 4000,
        totalCachedTokens: 2920,
        kvCacheHitRate: 0.73,
        warmPromptTokens: 3000,
        warmCachedTokens: 2460,
        warmKvCacheHitRate: 0.82,
        measuredTurns: 3,
        warmTurns: 2,
        embeddingCalls: 3,
        embeddingCacheHits: 2,
        embeddingCacheHitRate: 0.6667,
        semanticRetrievalCalls: 3,
        semanticCacheHits: 1,
        semanticCacheHitRate: 0.3333,
      },
    })

    renderPage()

    await waitFor(() => {
      expect(screen.getByTestId('session-kv-cache-rate')).toHaveTextContent('KV 73%')
    })

    // 每条助手消息底部轻添逐轮 KV 缓存与语义缓存微标
    expect(screen.getByTestId('message-kv-cache-rate')).toHaveTextContent('KV缓存 78%')
    expect(screen.getByTestId('message-retrieval-cache-tag')).toHaveTextContent('语义缓存')

    // 点击迷你指示器弹出完整会话缓存效率浮层
    fireEvent.click(screen.getByTestId('context-usage-meter'))
    const popover = screen.getByTestId('session-telemetry-popover')
    expect(popover).toHaveTextContent('会话 KV 缓存效率')
    expect(popover).toHaveTextContent('73%')
    expect(popover).toHaveTextContent('热轮次（第 2+ 轮）')
    expect(popover).toHaveTextContent('82%')
    expect(popover).toHaveTextContent('向量缓存 (Embedding)')
    expect(popover).toHaveTextContent('2/3 (67%)')
    expect(popover).toHaveTextContent('语义缓存 (PG)')
    expect(popover).toHaveTextContent('1/3 (33%)')
  })

  it('桌面端会话列表支持左右折叠展开并持久化折叠状态', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
    })

    renderPage()
    await waitFor(() => {
      expect(screen.getByText('WebFlux 背压排查')).toBeInTheDocument()
    })

    const aside = screen.getByTestId('session-list-desktop')
    expect(aside).toHaveAttribute('data-collapsed', 'false')

    // 点击收起 -> 折叠为窄轨并写入 localStorage
    fireEvent.click(screen.getByRole('button', { name: '收起会话列表' }))
    expect(aside).toHaveAttribute('data-collapsed', 'true')
    expect(localStorage.getItem('devknowledge.conversations.sessionListCollapsed')).toBe('true')
    expect(screen.queryByPlaceholderText('搜索会话标题…')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '新建对话' })).toBeInTheDocument()

    // 点击展开 -> 恢复完整会话列表
    fireEvent.click(screen.getByRole('button', { name: '展开会话列表' }))
    expect(aside).toHaveAttribute('data-collapsed', 'false')
    expect(localStorage.getItem('devknowledge.conversations.sessionListCollapsed')).toBe('false')
    expect(screen.getByPlaceholderText('搜索会话标题…')).toBeInTheDocument()
  })

  it('单个 AI 配置绑定多个模型 ID 时，输入框下拉框按配置分组展示并仅针对当前会话切换到指定模型', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(settingsApi, 'getAllConfigs').mockResolvedValue([
      {
        id: 'cfg-gateway',
        name: '本地聚合网关',
        provider: 'openai',
        apiKeyMasked: 'sk-***888',
        baseUrl: 'http://127.0.0.1:8083/v1',
        model: 'gemini-4-neon-thinking',
        models: ['gemini-4-neon-thinking', 'deepseek-v4-flash'],
        maxTokens: 10000,
        isActive: true,
      },
    ])
    const switchGlobalSpy = vi.spyOn(settingsApi, 'switchConfig').mockResolvedValue(undefined)
    const updateSessionSpy = vi
      .spyOn(conversationsApi, 'updateSession')
      .mockResolvedValue({
        ...SESSION_1,
        aiConfigId: 'cfg-gateway',
        aiModel: 'deepseek-v4-flash',
      })
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
    })

    renderPage()

    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('gemini-4-neon-thinking')
    })

    const selectContainer = screen.getByTestId('session-ai-config-select')
    fireEvent.click(selectContainer.querySelector('button')!)
    expect(screen.getByText('本地聚合网关')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('option', { name: 'deepseek-v4-flash' }))

    await waitFor(() => {
      expect(updateSessionSpy).toHaveBeenCalledWith('sess-1', {
        aiConfigId: 'cfg-gateway',
        aiModel: 'deepseek-v4-flash',
      })
    })
    expect(switchGlobalSpy).not.toHaveBeenCalled()
    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('deepseek-v4-flash')
    })
  })

  it('会话 A 流式生成期间在会话列表展示生成中标识，切至会话 B 不会打断生成，且切回可无缝续看至落库', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1, SESSION_2],
      total: 2,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockImplementation(async (id) => {
      if (id === 'sess-2') {
        return { session: SESSION_2, messages: SESSION_2_MESSAGES }
      }
      return { session: SESSION_1, messages: SESSION_1_MESSAGES }
    })

    const streamA = makeControlledStream()
    const streamB = makeControlledStream()
    vi.spyOn(conversationsApi, 'sendMessage').mockImplementation((sessionId) => {
      if (sessionId === 'sess-1') return streamA.generatorFn
      return streamB.generatorFn
    })

    renderPage()

    await waitFor(() => {
      expect(screen.getByText('这里是初始的 useDebounce 实现。')).toBeInTheDocument()
    })

    // 1. 在会话 A 发起提问并先吐出一半内容
    const input = screen.getByRole('textbox', { name: '多轮对话输入框' })
    fireEvent.change(input, { target: { value: '请给会话 A 写一段长回复' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })

    await waitFor(() => {
      expect(screen.getByTestId('session-streaming-sess-1')).toHaveTextContent('生成中')
    })
    streamA.push({ event: 'text', data: '会话A第一段输出...' })
    await waitFor(() => {
      expect(screen.getByText(/会话A第一段输出/)).toBeInTheDocument()
    })

    // 2. 切换到会话 B -> 会话 A 绝不能被 abort，列表仍保留会话 A 的「生成中」状态
    fireEvent.click(screen.getByText('WebFlux 背压排查'))
    await waitFor(() => {
      expect(screen.getByText('可以使用 onBackpressureBuffer 控制背压。')).toBeInTheDocument()
    })
    expect(streamA.isAborted()).toBe(false)
    expect(screen.getByTestId('session-streaming-sess-1')).toHaveTextContent('生成中')

    // 3. 在会话 A 后台持续吐字的同时，会话 B 可以独立并发发送新消息
    streamA.push({ event: 'text', data: '后台继续输出第二段。' })
    fireEvent.change(screen.getByRole('textbox', { name: '多轮对话输入框' }), {
      target: { value: '会话 B 同时发起提问' },
    })
    fireEvent.keyDown(screen.getByRole('textbox', { name: '多轮对话输入框' }), {
      key: 'Enter',
      shiftKey: false,
    })

    await waitFor(() => {
      expect(screen.getByTestId('session-streaming-sess-1')).toHaveTextContent('生成中')
      expect(screen.getByTestId('session-streaming-sess-2')).toHaveTextContent('生成中')
    })

    // 4. 切回会话 A -> 无缝看到后台累积的全部实时内容，且结束流后顺利落库清除生成态
    fireEvent.click(screen.getByText('React Hook 调试'))
    await waitFor(() => {
      expect(screen.getByText(/会话A第一段输出\.\.\.后台继续输出第二段。/)).toBeInTheDocument()
    })

    streamA.push({
      event: 'metadata',
      data: JSON.stringify({
        sessionId: 'sess-1',
        messageId: 'msg-a-new',
        userMessageId: 'msg-u-new',
        model: 'deepseek-chat',
        tokensUsed: 320,
      }),
    })
    streamA.end()

    await waitFor(() => {
      expect(screen.queryByTestId('session-streaming-sess-1')).not.toBeInTheDocument()
      expect(screen.getByTestId('session-streaming-sess-2')).toHaveTextContent('生成中')
    })
    expect(screen.getByText(/会话A第一段输出\.\.\.后台继续输出第二段。/)).toBeInTheDocument()

    // 收尾关闭会话 B 的测试流
    streamB.end()
    await waitFor(() => {
      expect(screen.queryByTestId('session-streaming-sess-2')).not.toBeInTheDocument()
    })
  })

  it('会话列表按用户发起的提问轮次展示（而非用户+助手消息总数）', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(settingsApi, 'getAllConfigs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [
        { ...SESSION_1, id: 'sess-zero', title: '空会话', messageCount: 0 },
        { ...SESSION_1, id: 'sess-one', title: '一轮会话', messageCount: 2 },
        { ...SESSION_1, id: 'sess-three', title: '三轮会话', messageCount: 6 },
      ],
      total: 3,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: { ...SESSION_1, id: 'sess-zero', title: '空会话', messageCount: 0 },
      messages: [],
    })

    renderPage()

    await waitFor(() => {
      expect(screen.getByText('0 轮')).toBeInTheDocument()
      expect(screen.getByText('1 轮')).toBeInTheDocument()
      expect(screen.getByText('3 轮')).toBeInTheDocument()
    })
    expect(screen.queryByText('2 条')).not.toBeInTheDocument()
    expect(screen.queryByText('6 条')).not.toBeInTheDocument()
  })

  it('F4+F5: 监听 ai-configs-changed 实时更新托管状态徽章（ACTIVE/EXHAUSTED/EXPIRED/REVOKED），流结束刷新余额并在 402 时展示前往 /settings/ai 引导条', async () => {
    useAuthStore.setState({ isAuthenticated: true })
    vi.spyOn(kbApi, 'getKbs').mockResolvedValue([])
    vi.spyOn(conversationsApi, 'listSessions').mockResolvedValue({
      records: [SESSION_1],
      total: 1,
      pages: 1,
      size: 20,
      current: 1,
    })
    vi.spyOn(conversationsApi, 'getSession').mockResolvedValue({
      session: SESSION_1,
      messages: SESSION_1_MESSAGES,
    })

    const getAllConfigsSpy = vi
      .spyOn(settingsApi, 'getAllConfigs')
      .mockResolvedValueOnce([
        {
          id: 'cfg-active',
          name: '官方赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管',
          baseUrl: '平台托管',
          model: 'deepseek-chat',
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantRemainingTokens: 500_000,
          grantTotalTokens: 1_000_000,
          grantStatus: 'ACTIVE',
        },
        {
          id: 'cfg-expired',
          name: '过期赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管',
          baseUrl: '平台托管',
          model: 'deepseek-r1',
          maxTokens: 8192,
          isActive: false,
          sourceType: 'MANAGED_GRANT',
          grantRemainingTokens: 200_000,
          grantTotalTokens: 200_000,
          grantStatus: 'EXPIRED',
        },
        {
          id: 'cfg-revoked',
          name: '停用赠额',
          provider: 'openai',
          apiKeyMasked: '平台托管',
          baseUrl: '平台托管',
          model: 'gpt-4o-mini',
          maxTokens: 8192,
          isActive: false,
          sourceType: 'MANAGED_GRANT',
          grantRemainingTokens: 100_000,
          grantTotalTokens: 100_000,
          grantStatus: 'REVOKED',
        },
      ])
      // 每轮流结束后静默刷新 -> 余额扣减为 450K
      .mockResolvedValueOnce([
        {
          id: 'cfg-active',
          name: '官方赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管',
          baseUrl: '平台托管',
          model: 'deepseek-chat',
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantRemainingTokens: 450_000,
          grantTotalTokens: 1_000_000,
          grantStatus: 'ACTIVE',
        },
      ])
      // 收到 402 错误后静默刷新 -> 变为 EXHAUSTED
      .mockResolvedValueOnce([
        {
          id: 'cfg-active',
          name: '官方赠额',
          provider: 'deepseek',
          apiKeyMasked: '平台托管',
          baseUrl: '平台托管',
          model: 'deepseek-chat',
          maxTokens: 8192,
          isActive: true,
          sourceType: 'MANAGED_GRANT',
          grantRemainingTokens: 0,
          grantTotalTokens: 1_000_000,
          grantStatus: 'EXHAUSTED',
        },
      ])

    const okStream = makeControlledStream()
    vi.spyOn(conversationsApi, 'sendMessage')
      .mockReturnValueOnce(okStream.generatorFn)
      .mockImplementationOnce(() => async function* failingStream(): AsyncGenerator<SSEChunk> {
        const err = new ApiError('官方托管赠送额度已用尽', 402, {
          method: 'POST',
          path: '/api/demo-sessions/sess-1/messages',
        })
        if (err) throw err
        yield { event: 'done', data: '' }
      })

    renderPage()

    // 1. 触发器展示「余500K」，下拉列表准确区分 EXPIRED（已过期）和 REVOKED（已停用）
    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('余500K')
    })
    fireEvent.click(screen.getByTestId('session-ai-config-select').querySelector('button')!)
    expect(screen.getByText('已过期')).toBeInTheDocument()
    expect(screen.getByText('已停用')).toBeInTheDocument()
    fireEvent.keyDown(document, { key: 'Escape' })

    // 2. 发一轮消息流结束后，自动静默刷新 aiConfigs 将余额更新为「余450K」
    const input = screen.getByRole('textbox', { name: '多轮对话输入框' })
    fireEvent.change(input, { target: { value: '第一轮扣费测试' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })
    okStream.push({ event: 'text', data: '回答完成' })
    okStream.end()

    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('余450K')
    })
    expect(getAllConfigsSpy).toHaveBeenCalledTimes(2)

    // 3. 下一轮触发 402 额度用尽 -> 刷新显示「已用尽」并展示带 /settings/ai 链接的引导横幅
    fireEvent.change(input, { target: { value: '触发 402 额度耗尽' } })
    fireEvent.keyDown(input, { key: 'Enter', shiftKey: false })

    const guide = await screen.findByTestId('quota-exhausted-guide')
    expect(guide).toHaveTextContent('官方托管赠送额度已用尽')
    expect(screen.getByRole('link', { name: /前往 AI 设置切换配置/ })).toHaveAttribute(
      'href',
      '/settings/ai'
    )
    await waitFor(() => {
      expect(screen.getByTestId('session-ai-config-select')).toHaveTextContent('已用尽')
    })

    // 4. 手动广播事件也会静默重拉
    emitAiConfigsChanged()
    await waitFor(() => expect(getAllConfigsSpy).toHaveBeenCalledTimes(4))
  })
})
