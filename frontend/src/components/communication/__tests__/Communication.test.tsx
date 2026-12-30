import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NotifyProvider } from '@/stores/notify'
import { useAuthStore } from '@/stores/authStore'
import { useCommunicationStore } from '@/stores/communicationStore'
import { AI_CONFIGS_CHANGED_EVENT } from '@/utils/aiConfigEvents'
import { RealtimeWsClient, wsClient } from '@/utils/wsClient'
import { SupportChatWidget } from '@/components/communication/SupportChatWidget'
import { InboxDrawer } from '@/components/communication/InboxDrawer'
import { AdminChatInboxSection } from '@/components/admin/AdminChatInboxSection'

const mocks = vi.hoisted(() => ({
  issueWsTicket: vi.fn(),
  getMyThread: vi.fn(),
  listMyMessages: vi.fn(),
  sendMyMessage: vi.fn(),
  markMyThreadRead: vi.fn(),
  adminListThreads: vi.fn(),
  adminListMessages: vi.fn(),
  adminReply: vi.fn(),
  adminMarkRead: vi.fn(),
  adminGetUnreadCount: vi.fn(),
  inboxList: vi.fn(),
  inboxGetUnreadCount: vi.fn(),
  inboxMarkRead: vi.fn(),
  inboxMarkAllRead: vi.fn(),
  inboxReveal: vi.fn(),
  inboxImportAiConfig: vi.fn(),
  inboxDelete: vi.fn(),
  inboxDeleteAllRead: vi.fn(),
  adminInboxSend: vi.fn(),
  adminInboxListSent: vi.fn(),
  adminInboxDeleteSent: vi.fn(),
  adminInboxDeleteAllReadSent: vi.fn(),
  adminUsers: vi.fn(),
  listChannels: vi.fn(),
}))

vi.mock('@/api/communication', () => ({
  communicationApi: {
    issueWsTicket: (...args: unknown[]) => mocks.issueWsTicket(...args),
    chat: {
      getMyThread: (...args: unknown[]) => mocks.getMyThread(...args),
      listMyMessages: (...args: unknown[]) => mocks.listMyMessages(...args),
      sendMyMessage: (...args: unknown[]) => mocks.sendMyMessage(...args),
      markMyThreadRead: (...args: unknown[]) => mocks.markMyThreadRead(...args),
    },
    adminChat: {
      listThreads: (...args: unknown[]) => mocks.adminListThreads(...args),
      listMessages: (...args: unknown[]) => mocks.adminListMessages(...args),
      reply: (...args: unknown[]) => mocks.adminReply(...args),
      markRead: (...args: unknown[]) => mocks.adminMarkRead(...args),
      getUnreadCount: (...args: unknown[]) => mocks.adminGetUnreadCount(...args),
    },
    inbox: {
      list: (...args: unknown[]) => mocks.inboxList(...args),
      getUnreadCount: (...args: unknown[]) => mocks.inboxGetUnreadCount(...args),
      markRead: (...args: unknown[]) => mocks.inboxMarkRead(...args),
      markAllRead: (...args: unknown[]) => mocks.inboxMarkAllRead(...args),
      reveal: (...args: unknown[]) => mocks.inboxReveal(...args),
      importAiConfig: (...args: unknown[]) => mocks.inboxImportAiConfig(...args),
      delete: (...args: unknown[]) => mocks.inboxDelete(...args),
      deleteAllRead: (...args: unknown[]) => mocks.inboxDeleteAllRead(...args),
    },
    adminInbox: {
      send: (...args: unknown[]) => mocks.adminInboxSend(...args),
      listSent: (...args: unknown[]) => mocks.adminInboxListSent(...args),
      deleteSent: (...args: unknown[]) => mocks.adminInboxDeleteSent(...args),
      deleteAllReadSent: (...args: unknown[]) => mocks.adminInboxDeleteAllReadSent(...args),
    },
  },
}))

vi.mock('@/api/admin', () => ({
  adminApi: {
    users: (...args: unknown[]) => mocks.adminUsers(...args),
  },
}))

vi.mock('@/api/tokenGrants', async () => {
  const actual = await vi.importActual<typeof import('@/api/tokenGrants')>('@/api/tokenGrants')
  return {
    ...actual,
    tokenGrantsApi: {
      ...actual.tokenGrantsApi,
      admin: {
        ...actual.tokenGrantsApi.admin,
        listChannels: (...args: unknown[]) => mocks.listChannels(...args),
      },
    },
  }
})

/** 轻量级确定性 MockWebSocket，用于测试心跳、事件派发与指数退避重连 */
class FakeWebSocket {
  static readonly CONNECTING = 0
  static readonly OPEN = 1
  static readonly CLOSING = 2
  static readonly CLOSED = 3

  readonly url: string
  readyState = FakeWebSocket.CONNECTING
  sentFrames: string[] = []
  onopen: ((ev: Event) => void) | null = null
  onmessage: ((ev: MessageEvent) => void) | null = null
  onerror: ((ev: Event) => void) | null = null
  onclose: ((ev: CloseEvent) => void) | null = null

  constructor(url: string) {
    this.url = url
  }

  send(data: string) {
    this.sentFrames.push(data)
  }

  close(code = 1000, reason = '') {
    this.readyState = FakeWebSocket.CLOSED
    this.onclose?.({ code, reason } as CloseEvent)
  }

  triggerOpen() {
    this.readyState = FakeWebSocket.OPEN
    this.onopen?.(new Event('open'))
  }

  triggerMessage(obj: unknown) {
    this.onmessage?.({ data: JSON.stringify(obj) } as MessageEvent)
  }

  triggerDrop(code = 1006) {
    this.readyState = FakeWebSocket.CLOSED
    this.onclose?.({ code, reason: 'dropped' } as CloseEvent)
  }
}

describe('Real-Time Communication & Developer Envelope', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    useAuthStore.setState({
      user: { id: 'u-1', email: 'alice@example.com', displayName: 'Alice', isAdmin: false },
      isAuthenticated: true,
      isLoading: false,
    })
    useCommunicationStore.setState({
      chatUnreadCount: 0,
      inboxUnreadCount: 0,
      adminChatUnreadCount: 0,
      chatOpen: false,
      inboxOpen: false,
      wsConnected: true,
      latestEnvelope: null,
    })
    // jsdom 缺少 scrollIntoView，补充空实现
    Element.prototype.scrollIntoView = vi.fn()
    mocks.listChannels.mockResolvedValue([])
  })

  afterEach(() => {
    useCommunicationStore.getState().disconnectRealtime()
    vi.useRealTimers()
  })

  it('RealtimeWsClient exchanges ticket, sends 25s ping heartbeat, dispatches events, and reconnects with backoff', async () => {
    vi.useFakeTimers()
    const sockets: FakeWebSocket[] = []
    const ticketFetcher = vi
      .fn()
      .mockResolvedValueOnce({ ticket: 'ticket-one', expiresInSeconds: 30 })
      .mockResolvedValueOnce({ ticket: 'ticket-two', expiresInSeconds: 30 })

    const client = new RealtimeWsClient({
      ticketFetcher,
      wsFactory: (url) => {
        const ws = new FakeWebSocket(url)
        sockets.push(ws)
        return ws as unknown as WebSocket
      },
      heartbeatIntervalMs: 25_000,
      backoffDelaysMs: [1_000, 2_000],
      hasAuthToken: () => true,
    })

    const receivedInbox: unknown[] = []
    const reconnectSpy = vi.fn()
    const statusChanges: boolean[] = []
    client.on('inbox.new', (p) => receivedInbox.push(p))
    client.onReconnect(reconnectSpy)
    client.onStatusChange((c) => statusChanges.push(c))

    client.connect()
    await vi.waitFor(() => expect(sockets.length).toBe(1))
    expect(sockets[0].url).toContain('/api/ws/connect?ticket=ticket-one')

    sockets[0].triggerOpen()
    expect(client.isConnected()).toBe(true)
    expect(statusChanges).toEqual([true])
    expect(reconnectSpy).not.toHaveBeenCalled()

    // 25s 后应发送应用层 ping 帧
    await vi.advanceTimersByTimeAsync(25_000)
    expect(sockets[0].sentFrames).toContain(JSON.stringify({ type: 'ping' }))

    // 收到服务端推送事件
    sockets[0].triggerMessage({
      type: 'inbox.new',
      payload: { envelope: { id: 'env-1', title: '新奖品' } },
    })
    expect(receivedInbox).toHaveLength(1)

    // 模拟异常断连，1s 退避后重连并触发 reconnect sync
    sockets[0].triggerDrop(1006)
    expect(client.isConnected()).toBe(false)
    await vi.advanceTimersByTimeAsync(1_000)
    await vi.waitFor(() => expect(sockets.length).toBe(2))
    expect(sockets[1].url).toContain('ticket=ticket-two')

    sockets[1].triggerOpen()
    expect(reconnectSpy).toHaveBeenCalledTimes(1)

    client.disconnect()
    expect(client.isConnected()).toBe(false)
  })

  it('RealtimeWsClient enforces exponential backoff and skips false reconnect sync after server 4001 close until connected ack arrives', async () => {
    vi.useFakeTimers()
    const sockets: FakeWebSocket[] = []
    const ticketFetcher = vi.fn().mockResolvedValue({ ticket: 't-seq', expiresInSeconds: 30 })

    const client = new RealtimeWsClient({
      ticketFetcher,
      wsFactory: (url) => {
        const ws = new FakeWebSocket(url)
        sockets.push(ws)
        return ws as unknown as WebSocket
      },
      backoffDelaysMs: [1_000, 2_000, 5_000],
      hasAuthToken: () => true,
    })

    const reconnectSpy = vi.fn()
    client.onReconnect(reconnectSpy)

    client.connect()
    await vi.waitFor(() => expect(sockets.length).toBe(1))
    sockets[0].triggerOpen()
    // 服务端立即以 4001 关闭（如握手拒绝）
    sockets[0].triggerDrop(4001)
    expect(client.isConnected()).toBe(false)

    // 第 1 次退避 1s 重连：open 时不提前置在线、不误触发 onReconnect，若再遭 4001 退避应递增到 2s
    await vi.advanceTimersByTimeAsync(1_000)
    await vi.waitFor(() => expect(sockets.length).toBe(2))
    sockets[1].triggerOpen()
    expect(client.isConnected()).toBe(false)
    expect(reconnectSpy).not.toHaveBeenCalled()
    sockets[1].triggerDrop(4001)

    // 1s 时不应过早重连（退避已递增为 2s）
    await vi.advanceTimersByTimeAsync(1_000)
    expect(sockets.length).toBe(2)

    await vi.advanceTimersByTimeAsync(1_000)
    await vi.waitFor(() => expect(sockets.length).toBe(3))
    sockets[2].triggerOpen()
    // 真正收到服务端 connected 确认帧后才恢复在线并触发一次补拉
    sockets[2].triggerMessage({ type: 'connected', payload: { userId: 'u-1', admin: false } })
    expect(client.isConnected()).toBe(true)
    expect(reconnectSpy).toHaveBeenCalledTimes(1)

    client.disconnect()
  })

  it('communicationStore updates counts and keeps chat/inbox drawers mutually exclusive', async () => {
    mocks.getMyThread.mockResolvedValue({
      id: 't-1',
      userId: 'u-1',
      status: 'OPEN',
      userUnreadCount: 2,
      adminUnreadCount: 0,
      userOnline: true,
      createdAt: '2026-12-29T00:00:00Z',
      updatedAt: '2026-12-29T00:00:00Z',
    })
    mocks.inboxGetUnreadCount.mockResolvedValue({ unreadCount: 3 })

    await useCommunicationStore.getState().refreshCounts(false)
    expect(useCommunicationStore.getState().chatUnreadCount).toBe(2)
    expect(useCommunicationStore.getState().inboxUnreadCount).toBe(3)

    useCommunicationStore.getState().openChat()
    expect(useCommunicationStore.getState().chatOpen).toBe(true)
    expect(useCommunicationStore.getState().inboxOpen).toBe(false)

    useCommunicationStore.getState().openInbox()
    expect(useCommunicationStore.getState().inboxOpen).toBe(true)
    expect(useCommunicationStore.getState().chatOpen).toBe(false)
  })

  it('SupportChatWidget loads messages, auto-marks read, and sends message via Enter', async () => {
    mocks.getMyThread.mockResolvedValue({
      id: 'thread-1',
      userId: 'u-1',
      status: 'OPEN',
      userUnreadCount: 1,
      adminUnreadCount: 0,
      userOnline: true,
      createdAt: '2026-12-29T01:00:00Z',
      updatedAt: '2026-12-29T01:00:00Z',
    })
    mocks.listMyMessages.mockResolvedValue([
      {
        id: 'm-1',
        threadId: 'thread-1',
        senderRole: 'ADMIN',
        senderName: '开发者',
        content: '你好，有什么可以帮到你？',
        createdAt: '2026-12-29T01:00:00Z',
      },
    ])
    mocks.markMyThreadRead.mockResolvedValue(undefined)
    mocks.sendMyMessage.mockResolvedValue({
      id: 'm-2',
      threadId: 'thread-1',
      senderRole: 'USER',
      senderName: 'Alice',
      content: '测试实时消息发送',
      createdAt: '2026-12-29T01:01:00Z',
    })

    render(
      <NotifyProvider>
        <SupportChatWidget open={true} onClose={vi.fn()} />
      </NotifyProvider>
    )

    expect(await screen.findByText('你好，有什么可以帮到你？')).toBeInTheDocument()
    expect(mocks.markMyThreadRead).toHaveBeenCalledTimes(1)

    const textarea = screen.getByLabelText('对话消息输入框')
    fireEvent.change(textarea, { target: { value: '测试实时消息发送' } })
    fireEvent.keyDown(textarea, { key: 'Enter', shiftKey: false })

    await waitFor(() => expect(mocks.sendMyMessage).toHaveBeenCalledWith('测试实时消息发送'))
    expect(await screen.findByText('测试实时消息发送')).toBeInTheDocument()
  })

  it('InboxDrawer expands envelope, reveals encrypted API key on demand, and imports to AI config', async () => {
    mocks.inboxList.mockResolvedValue({
      items: [
        {
          id: 'env-prize-1',
          recipientUserId: 'u-1',
          senderName: '开发者',
          category: 'PRIZE',
          title: '恭喜抽中 100K 体验额度',
          body: '请点击下方按钮查看或一键导入 AI 配置。',
          hasPayload: true,
          payloadPreview: '100K Token · deepseek · sk-****1234',
          isRead: false,
          createdAt: '2026-12-29T02:00:00Z',
        },
      ],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.inboxGetUnreadCount.mockResolvedValue({ unreadCount: 1 })
    mocks.inboxMarkRead.mockResolvedValue({ id: 'env-prize-1', isRead: true })
    mocks.inboxReveal.mockResolvedValue({
      envelopeId: 'env-prize-1',
      apiKey: 'sk-deepseek-plain-key-1234',
      provider: 'deepseek',
      baseUrl: 'https://api.deepseek.com/v1',
      modelName: 'deepseek-chat',
      tokenAmount: 100_000,
    })
    mocks.inboxImportAiConfig.mockResolvedValue({
      envelopeId: 'env-prize-1',
      aiConfig: { id: 'cfg-1', provider: 'deepseek', model: 'deepseek-chat', isActive: false },
      claimedAt: '2026-12-29T02:05:00Z',
    })
    mocks.inboxMarkAllRead.mockResolvedValue({ updatedCount: 1 })

    useCommunicationStore.setState({ inboxUnreadCount: 1 })

    render(
      <NotifyProvider>
        <InboxDrawer open={true} onClose={vi.fn()} />
      </NotifyProvider>
    )

    // 列表加载阶段绝不调用 reveal
    const titleEl = await screen.findByText('恭喜抽中 100K 体验额度')
    expect(titleEl).toBeInTheDocument()
    expect(screen.getByText('100K Token · deepseek · sk-****1234')).toBeInTheDocument()
    expect(mocks.inboxReveal).not.toHaveBeenCalled()

    // 展开信封自动标已读
    fireEvent.click(titleEl)
    await waitFor(() => expect(mocks.inboxMarkRead).toHaveBeenCalledWith('env-prize-1'))

    // 点击查看完整 API Key
    fireEvent.click(screen.getByRole('button', { name: /查看完整 API Key/ }))
    expect(await screen.findByText('sk-deepseek-plain-key-1234')).toBeInTheDocument()
    expect(mocks.inboxReveal).toHaveBeenCalledWith('env-prize-1')

    // 点击一键导入 AI 配置（默认 activate=false）
    fireEvent.click(screen.getByRole('button', { name: /一键导入 AI 配置/ }))
    await waitFor(() =>
      expect(mocks.inboxImportAiConfig).toHaveBeenCalledWith('env-prize-1', { activate: false })
    )
    expect(await screen.findByText('已导入 AI 配置')).toBeInTheDocument()
  })

  it('InboxDrawer renders managed token grant envelope without key reveal and activates on claim by default', async () => {
    mocks.inboxList.mockResolvedValue({
      items: [
        {
          id: 'env-grant-1',
          recipientUserId: 'u-1',
          senderName: '开发者',
          category: 'PRIZE',
          title: '恭喜抽中 1M 进阶额度',
          body: '官方托管体验额度已送达，点击下方按钮一键领取即可使用。',
          hasPayload: false,
          hasGrant: true,
          grantId: 'grant-1',
          grantTotalTokens: 1_000_000,
          grantUsedTokens: 120_000,
          grantRemainingTokens: 880_000,
          grantStatus: 'ACTIVE',
          payloadPreview: '官方托管额度 · 1M Token · deepseek-chat',
          isRead: false,
          createdAt: '2026-12-29T02:00:00Z',
        },
      ],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.inboxGetUnreadCount.mockResolvedValue({ unreadCount: 1 })
    mocks.inboxMarkRead.mockResolvedValue({ id: 'env-grant-1', isRead: true })
    mocks.inboxImportAiConfig.mockResolvedValue({
      envelopeId: 'env-grant-1',
      aiConfig: {
        id: 'cfg-grant-1',
        provider: 'deepseek',
        model: 'deepseek-chat',
        isActive: true,
        sourceType: 'MANAGED_GRANT',
        grantId: 'grant-1',
      },
      claimedAt: '2026-12-29T02:05:00Z',
    })

    render(
      <NotifyProvider>
        <InboxDrawer open={true} onClose={vi.fn()} />
      </NotifyProvider>
    )

    const titleEl = await screen.findByText('恭喜抽中 1M 进阶额度')
    fireEvent.click(titleEl)

    const grantCard = await screen.findByTestId('envelope-managed-grant-card')
    expect(grantCard).toHaveTextContent('剩余 880K Tokens')
    expect(screen.queryByRole('button', { name: /查看完整 API Key/ })).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: /一键领取并启用/ }))
    await waitFor(() =>
      expect(mocks.inboxImportAiConfig).toHaveBeenCalledWith('env-grant-1', { activate: true })
    )
    expect(mocks.inboxReveal).not.toHaveBeenCalled()
  })

  it('AdminChatInboxSection handles bidirectional chat reply and sending encrypted envelope', async () => {
    mocks.adminListThreads.mockResolvedValue({
      items: [
        {
          id: 't-admin-1',
          userId: 'u-2',
          userEmail: 'bob@example.com',
          userDisplayName: 'Bob',
          status: 'OPEN',
          lastMessagePreview: '你好开发者',
          lastMessageAt: '2026-12-29T03:00:00Z',
          userUnreadCount: 0,
          adminUnreadCount: 1,
          userOnline: true,
          createdAt: '2026-12-29T03:00:00Z',
          updatedAt: '2026-12-29T03:00:00Z',
        },
      ],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminGetUnreadCount.mockResolvedValue({ unreadCount: 1 })
    mocks.adminListMessages.mockResolvedValue([
      {
        id: 'am-1',
        threadId: 't-admin-1',
        senderRole: 'USER',
        senderName: 'Bob',
        content: '你好开发者',
        createdAt: '2026-12-29T03:00:00Z',
      },
    ])
    mocks.adminMarkRead.mockResolvedValue(undefined)
    mocks.adminReply.mockResolvedValue({
      id: 'am-2',
      threadId: 't-admin-1',
      senderRole: 'ADMIN',
      senderName: '开发者',
      content: '收到，已为你处理',
      createdAt: '2026-12-29T03:01:00Z',
    })
    mocks.adminInboxListSent.mockResolvedValue({
      items: [],
      page: 1,
      size: 15,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminUsers.mockResolvedValue({
      items: [
        {
          id: 'u-2',
          email: 'bob@example.com',
          displayName: 'Bob',
          createdAt: '2026-12-29T00:00:00Z',
          totalTokens: 0,
          demoCount: 0,
          feedbackCount: 0,
        },
      ],
      page: 1,
      size: 100,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminInboxSend.mockResolvedValue({
      sentCount: 1,
      broadcast: false,
      envelopeId: 'env-new-1',
    })

    // 防止测试环境残留全局 wsClient 监听器干扰
    act(() => {
      wsClient.disconnect()
    })

    render(
      <NotifyProvider>
        <AdminChatInboxSection />
      </NotifyProvider>
    )

    expect(await screen.findByRole('heading', { name: 'Bob' })).toBeInTheDocument()
    const replyInput = await screen.findByLabelText('开发者回复输入框')
    fireEvent.change(replyInput, { target: { value: '收到，已为你处理' } })
    fireEvent.click(screen.getByRole('button', { name: /回复/ }))

    await waitFor(() =>
      expect(mocks.adminReply).toHaveBeenCalledWith('t-admin-1', '收到，已为你处理')
    )
    expect((await screen.findAllByText('收到，已为你处理')).length).toBeGreaterThanOrEqual(2)

    // 切换到「发送信封通知」子页签
    fireEvent.click(screen.getByRole('button', { name: /发送信封通知/ }))
    const userSelect = await screen.findByLabelText('收件用户')
    await waitFor(() => expect(screen.getByText('Bob (bob@example.com)')).toBeInTheDocument())

    fireEvent.change(userSelect, { target: { value: 'u-2' } })
    fireEvent.change(screen.getByPlaceholderText(/欢迎体验 DevKnowledge/), {
      target: { value: '专属体验 Key 发放' },
    })
    fireEvent.change(screen.getByPlaceholderText(/输入要传达给用户的详细内容/), {
      target: { value: '感谢反馈，送上 DeepSeek 体验 Key！' },
    })
    fireEvent.click(screen.getByRole('checkbox'))
    fireEvent.change(screen.getByPlaceholderText('sk-...'), {
      target: { value: 'sk-secret-admin-sent-9999' },
    })
    fireEvent.click(screen.getByRole('button', { name: '发送信封' }))

    await waitFor(() =>
      expect(mocks.adminInboxSend).toHaveBeenCalledWith(
        expect.objectContaining({
          recipientUserId: 'u-2',
          broadcastAll: false,
          title: '专属体验 Key 发放',
          apiKey: 'sk-secret-admin-sent-9999',
        })
      )
    )
  })

  it('F4+F12+S15: InboxDrawer 领取托管额度广播 ai-configs-changed、展示含年份有效期、防连点锁并在关闭时清空明文缓存', async () => {
    let resolveImport: ((val: unknown) => void) | null = null
    mocks.inboxList.mockResolvedValue({
      items: [
        {
          id: 'env-grant-2',
          recipientUserId: 'u-1',
          senderName: '开发者',
          category: 'PRIZE',
          title: '年度赞助 2M 额度',
          body: '请点击领取。',
          hasPayload: false,
          hasGrant: true,
          grantId: 'grant-2',
          grantTotalTokens: 2_000_000,
          grantUsedTokens: 0,
          grantRemainingTokens: 2_000_000,
          grantStatus: 'ACTIVE',
          grantExpiresAt: '2027-06-15T12:30:00Z',
          isRead: false,
          createdAt: '2026-12-29T02:00:00Z',
        },
        {
          id: 'env-key-2',
          recipientUserId: 'u-1',
          senderName: '开发者',
          category: 'PRIZE',
          title: '外部体验 Key',
          body: '可按需查看明文。',
          hasPayload: true,
          payloadPreview: 'deepseek · sk-****5678',
          isRead: true,
          createdAt: '2026-12-29T02:01:00Z',
        },
      ],
      page: 1,
      size: 20,
      total: 2,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.inboxGetUnreadCount.mockResolvedValue({ unreadCount: 1 })
    mocks.inboxMarkRead.mockResolvedValue({ id: 'env-grant-2', isRead: true })
    mocks.inboxReveal.mockResolvedValue({
      envelopeId: 'env-key-2',
      apiKey: 'sk-ephemeral-secret-5678',
      provider: 'deepseek',
      modelName: 'deepseek-chat',
    })
    mocks.inboxImportAiConfig.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveImport = resolve
        })
    )

    const onChanged = vi.fn()
    window.addEventListener(AI_CONFIGS_CHANGED_EVENT, onChanged)

    try {
      const { rerender } = render(
        <NotifyProvider>
          <InboxDrawer open={true} onClose={vi.fn()} />
        </NotifyProvider>
      )

      const grantTitle = await screen.findByText('年度赞助 2M 额度')
      fireEvent.click(grantTitle)
      // grantExpiresAt 必须包含年份 2027
      expect(await screen.findByText(/有效期至：.*2027/)).toBeInTheDocument()

      // 快速双击「一键领取并启用」，同步 ref 锁确保仅发出 1 次请求
      const claimBtn = screen.getByRole('button', { name: /一键领取并启用/ })
      fireEvent.click(claimBtn)
      fireEvent.click(claimBtn)
      expect(mocks.inboxImportAiConfig).toHaveBeenCalledTimes(1)

      await act(async () => {
        resolveImport?.({
          envelopeId: 'env-grant-2',
          aiConfig: { id: 'cfg-2', provider: 'deepseek', model: 'deepseek-chat', isActive: true },
          claimedAt: '2026-12-29T02:10:00Z',
        })
      })
      await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))

      // 揭示外部 Key 后关闭抽屉再重开 -> 明文缓存应已清空，需重新点击查看
      fireEvent.click(screen.getByText('外部体验 Key'))
      fireEvent.click(screen.getByRole('button', { name: /查看完整 API Key/ }))
      expect(await screen.findByText('sk-ephemeral-secret-5678')).toBeInTheDocument()

      rerender(
        <NotifyProvider>
          <InboxDrawer open={false} onClose={vi.fn()} />
        </NotifyProvider>
      )
      await act(async () => {
        await Promise.resolve()
      })
      rerender(
        <NotifyProvider>
          <InboxDrawer open={true} onClose={vi.fn()} />
        </NotifyProvider>
      )
      const keyTitleReopen = await screen.findByText('外部体验 Key')
      fireEvent.click(keyTitleReopen)
      expect(screen.queryByText('sk-ephemeral-secret-5678')).not.toBeInTheDocument()
      expect(screen.getByRole('button', { name: /查看完整 API Key/ })).toBeInTheDocument()
    } finally {
      window.removeEventListener(AI_CONFIGS_CHANGED_EVENT, onChanged)
    }
  })

  it('F7+F9+F12: AdminChatInboxSection 全员广播托管赠送弹二次确认、切回普通信封清空 tokenAmount、未填外部 Key 拦截且发件记录显示中文分类', async () => {
    mocks.adminListThreads.mockResolvedValue({
      items: [],
      page: 1,
      size: 20,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminGetUnreadCount.mockResolvedValue({ unreadCount: 0 })
    mocks.adminInboxListSent.mockResolvedValue({
      items: [
        {
          id: 'sent-1',
          recipientUserId: 'u-2',
          recipientEmail: 'bob@example.com',
          senderName: '开发者',
          category: 'BROADCAST',
          title: '全站版本更新公告',
          body: '内容',
          hasPayload: false,
          isRead: false,
          createdAt: '2026-12-29T03:00:00Z',
        },
      ],
      page: 1,
      size: 15,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminUsers.mockResolvedValue({
      items: [
        {
          id: 'u-2',
          email: 'bob@example.com',
          displayName: 'Bob',
          createdAt: '2026-12-29T00:00:00Z',
          totalTokens: 0,
          demoCount: 0,
          feedbackCount: 0,
        },
      ],
      page: 1,
      size: 50,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.listChannels.mockResolvedValue([
      {
        id: 'ch-1',
        name: 'DeepSeek 赞助池',
        provider: 'deepseek',
        baseUrl: 'https://api.deepseek.com/v1',
        apiKeyMasked: 'sk-****1111',
        defaultModel: 'deepseek-chat',
        models: ['deepseek-chat'],
        maxTokens: 8192,
        enabled: true,
        isDefault: true,
        activeGrantCount: 0,
        createdAt: '2026-12-29T00:00:00Z',
        updatedAt: '2026-12-29T00:00:00Z',
      },
    ])
    mocks.adminInboxSend.mockResolvedValue({
      sentCount: 42,
      broadcast: true,
      envelopeId: 'env-bc-1',
    })

    act(() => {
      wsClient.disconnect()
    })

    render(
      <NotifyProvider>
        <AdminChatInboxSection />
      </NotifyProvider>
    )

    fireEvent.click(screen.getByRole('button', { name: /发送信封通知/ }))
    await waitFor(() => expect(screen.getByText('全站版本更新公告')).toBeInTheDocument())
    // 发件记录 category=BROADCAST 映射为中文「全站公告」（避免直接展示英文 BROADCAST）
    expect(screen.queryByText('BROADCAST')).not.toBeInTheDocument()

    // 1. 启用托管赠送自动填 1000000，再关闭回到普通信封 -> 必须清空 tokenAmount 避免普通信封误带额度
    fireEvent.click(screen.getByRole('button', { name: '启用托管赠送' }))
    expect(screen.getByDisplayValue('1000000')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: '已启用托管赠送' }))

    const userSelect = screen.getByLabelText('收件用户')
    fireEvent.change(userSelect, { target: { value: 'u-2' } })
    fireEvent.change(screen.getByPlaceholderText(/欢迎体验 DevKnowledge/), {
      target: { value: '普通问候信封' },
    })
    fireEvent.change(screen.getByPlaceholderText(/输入要传达给用户的详细内容/), {
      target: { value: '不含任何额度' },
    })
    fireEvent.click(screen.getByRole('button', { name: '发送信封' }))
    await waitFor(() => expect(mocks.adminInboxSend).toHaveBeenCalledTimes(1))
    expect(mocks.adminInboxSend.mock.calls[0][0]).not.toHaveProperty('tokenAmount')

    // 2. 勾选外部 API Key 但不填 Key -> 显式校验报错不静默发送
    fireEvent.change(screen.getByPlaceholderText(/欢迎体验 DevKnowledge/), {
      target: { value: '缺失 Key 测试' },
    })
    fireEvent.change(screen.getByPlaceholderText(/输入要传达给用户的详细内容/), {
      target: { value: '正文' },
    })
    fireEvent.click(screen.getByRole('checkbox'))
    fireEvent.click(screen.getByRole('button', { name: '发送信封' }))
    expect(await screen.findByText(/请填写完整的 API Key/)).toBeInTheDocument()
    expect(mocks.adminInboxSend).toHaveBeenCalledTimes(1)

    // 3. 切到全员广播 + 启用托管赠送 -> 弹出二次确认弹窗展示单人额度，取消不发、确认后才发
    fireEvent.click(screen.getByRole('button', { name: /全员广播/ }))
    fireEvent.click(screen.getByRole('button', { name: '启用托管赠送' }))
    fireEvent.click(screen.getByRole('button', { name: '发送全员广播信封' }))

    const dialog = await screen.findByRole('dialog', { name: '确认向全员广播托管额度？' })
    expect(within(dialog).getByText(/1M Tokens \/ 人/)).toBeInTheDocument()
    expect(mocks.adminInboxSend).toHaveBeenCalledTimes(1)

    // 点击取消关闭弹窗，仍不发送
    fireEvent.click(within(dialog).getByRole('button', { name: '取消' }))
    await waitFor(() =>
      expect(screen.queryByRole('dialog', { name: '确认向全员广播托管额度？' })).not.toBeInTheDocument()
    )
    expect(mocks.adminInboxSend).toHaveBeenCalledTimes(1)

    // 再次提交并点击确认 -> 真正发送全员广播托管额度
    fireEvent.click(screen.getByRole('button', { name: '发送全员广播信封' }))
    const dialog2 = await screen.findByRole('dialog', { name: '确认向全员广播托管额度？' })
    fireEvent.click(within(dialog2).getByRole('button', { name: '确认全员发送' }))
    await waitFor(() => expect(mocks.adminInboxSend).toHaveBeenCalledTimes(2))
    expect(mocks.adminInboxSend.mock.calls[1][0]).toMatchObject({
      broadcastAll: true,
      grantManagedTokens: true,
      tokenAmount: 1_000_000,
    })

    // 4. 切回指定用户模式，搜索框 250ms 防抖触发远程 adminApi.users(1, 50, keyword)
    fireEvent.click(screen.getByRole('button', { name: /指定用户/ }))
    const searchInput = screen.getByPlaceholderText(/按邮箱或昵称搜索用户/)
    fireEvent.change(searchInput, { target: { value: 'alice' } })
    await waitFor(
      () => expect(mocks.adminUsers).toHaveBeenCalledWith(1, 50, 'alice'),
      { timeout: 1500 }
    )
  })

  it('F14: RealtimeWsClient 连续 2 个心跳周期未收到 pong 自动断连重连，且 ticketFetcher 超时不死锁', async () => {
    vi.useFakeTimers()
    const sockets: FakeWebSocket[] = []
    const ticketFetcher = vi
      .fn()
      // 第一次正常建连
      .mockResolvedValueOnce({ ticket: 't-1', expiresInSeconds: 30 })
      // 第二次挂死永不 resolve，验证 15s 超时防 connecting 死锁
      .mockImplementationOnce(() => new Promise(() => {}))
      // 第三次恢复正常
      .mockResolvedValueOnce({ ticket: 't-3', expiresInSeconds: 30 })

    const client = new RealtimeWsClient({
      ticketFetcher,
      wsFactory: (url) => {
        const ws = new FakeWebSocket(url)
        sockets.push(ws)
        return ws as unknown as WebSocket
      },
      heartbeatIntervalMs: 10_000,
      ticketTimeoutMs: 15_000,
      backoffDelaysMs: [1_000, 1_000],
      hasAuthToken: () => true,
    })

    client.connect()
    await vi.waitFor(() => expect(sockets.length).toBe(1))
    sockets[0].triggerOpen()
    expect(client.isConnected()).toBe(true)

    // 第 1 个周期：发送 ping 且收到 pong -> 保持在线
    await vi.advanceTimersByTimeAsync(10_000)
    expect(sockets[0].sentFrames).toHaveLength(1)
    sockets[0].triggerMessage({ type: 'pong', payload: {} })
    expect(client.isConnected()).toBe(true)

    // 接下来连续 2 个周期不回 pong -> 主动断开僵尸连接并计划重连
    await vi.advanceTimersByTimeAsync(10_000)
    expect(sockets[0].sentFrames).toHaveLength(2)
    expect(client.isConnected()).toBe(true)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(client.isConnected()).toBe(false)
    expect(sockets[0].readyState).toBe(FakeWebSocket.CLOSED)

    // 1s 后尝试重连（第 2 次 ticketFetcher 挂死），15s 超时后应解除 connecting 并于 1s 后发起第 3 次建连
    await vi.advanceTimersByTimeAsync(1_000)
    expect(ticketFetcher).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(15_000)
    await vi.advanceTimersByTimeAsync(1_000)
    await vi.waitFor(() => expect(sockets.length).toBe(2))
    expect(sockets[1].url).toContain('ticket=t-3')

    client.disconnect()
  })

  it('F15: SupportChatWidget 静默重连补拉使用 mergeMessages 保留并发到达的新消息不被覆盖', async () => {
    mocks.getMyThread.mockResolvedValue({
      id: 'thread-merge-1',
      userId: 'u-1',
      status: 'OPEN',
      userUnreadCount: 0,
      adminUnreadCount: 0,
      userOnline: true,
      createdAt: '2026-12-29T01:00:00Z',
      updatedAt: '2026-12-29T01:00:00Z',
    })
    mocks.listMyMessages
      .mockResolvedValueOnce([
        {
          id: 'm-1',
          threadId: 'thread-merge-1',
          senderRole: 'ADMIN',
          senderName: '开发者',
          content: '初始历史消息',
          createdAt: '2026-12-29T01:00:00Z',
        },
      ])
      .mockResolvedValueOnce([
        {
          id: 'm-1',
          threadId: 'thread-merge-1',
          senderRole: 'ADMIN',
          senderName: '开发者',
          content: '初始历史消息',
          createdAt: '2026-12-29T01:00:00Z',
        },
        {
          id: 'm-2',
          threadId: 'thread-merge-1',
          senderRole: 'ADMIN',
          senderName: '开发者',
          content: '断连期间漏掉的补拉消息',
          createdAt: '2026-12-29T01:01:00Z',
        },
      ])
    mocks.sendMyMessage.mockResolvedValue({
      id: 'm-3',
      threadId: 'thread-merge-1',
      senderRole: 'USER',
      senderName: 'Alice',
      content: '并发刚发出的最新消息',
      createdAt: '2026-12-29T01:02:00Z',
    })

    render(
      <NotifyProvider>
        <SupportChatWidget open={true} onClose={vi.fn()} />
      </NotifyProvider>
    )

    expect(await screen.findByText('初始历史消息')).toBeInTheDocument()

    // 发送一条新消息 m-3，随后点击手动/静默刷新（后端 REST 仅返回 m-1 与 m-2）
    const textarea = screen.getByLabelText('对话消息输入框')
    fireEvent.change(textarea, { target: { value: '并发刚发出的最新消息' } })
    fireEvent.keyDown(textarea, { key: 'Enter', shiftKey: false })
    expect(await screen.findByText('并发刚发出的最新消息')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: '刷新消息' }))
    expect(await screen.findByText('断连期间漏掉的补拉消息')).toBeInTheDocument()
    // 并发最新消息 m-3 必须被 mergeMessages 保留而非覆盖丢失
    expect(screen.getByText('并发刚发出的最新消息')).toBeInTheDocument()
  })

  it('实时已读回执：仅在自己发出的消息角落展示「未读/已读」，收到 WS chat.read 后用户端与后台端均实时变「已读」', async () => {
    const readHandlers: Array<(payload: {
      threadId: string
      userId: string
      readBy: string
      readAt?: string
    }) => void> = []
    const onSpy = vi.spyOn(wsClient, 'on').mockImplementation(((type: string, listener: unknown) => {
      if (type === 'chat.read') {
        readHandlers.push(listener as (payload: {
          threadId: string
          userId: string
          readBy: string
          readAt?: string
        }) => void)
      }
      return () => {}
    }) as typeof wsClient.on)

    try {
      // 1. 用户侧 SupportChatWidget
      mocks.getMyThread.mockResolvedValue({
        id: 'thread-rcpt-1',
        userId: 'u-1',
        status: 'OPEN',
        userUnreadCount: 0,
        adminUnreadCount: 1,
        userOnline: true,
        createdAt: '2026-12-29T01:00:00Z',
        updatedAt: '2026-12-29T01:00:00Z',
      })
      mocks.listMyMessages.mockResolvedValue([
        {
          id: 'msg-admin-1',
          threadId: 'thread-rcpt-1',
          senderRole: 'ADMIN',
          senderName: '开发者',
          content: '请问遇到什么问题？',
          createdAt: '2026-12-29T01:00:00Z',
        },
        {
          id: 'msg-user-1',
          threadId: 'thread-rcpt-1',
          senderRole: 'USER',
          senderName: 'Alice',
          content: '我刚发了一条待查看消息',
          createdAt: '2026-12-29T01:01:00Z',
        },
      ])

      const { unmount } = render(
        <NotifyProvider>
          <SupportChatWidget open={true} onClose={vi.fn()} />
        </NotifyProvider>
      )

      const userReadBadge = await screen.findByTestId('chat-read-status-msg-user-1')
      expect(userReadBadge).toHaveTextContent('未读')
      expect(userReadBadge).toHaveAttribute('title', '对方尚未查看')
      // 对方（ADMIN）发来的消息不渲染已读/未读标记
      expect(screen.queryByTestId('chat-read-status-msg-admin-1')).not.toBeInTheDocument()

      act(() => {
        readHandlers.forEach((fn) =>
          fn({
            threadId: 'thread-rcpt-1',
            userId: 'u-1',
            readBy: 'ADMIN',
            readAt: '2026-12-29T09:45:00Z',
          })
        )
      })

      await waitFor(() => {
        expect(screen.getByTestId('chat-read-status-msg-user-1')).toHaveTextContent('已读')
      })
      expect(screen.getByTestId('chat-read-status-msg-user-1').getAttribute('title')).toContain(
        '已读于'
      )

      unmount()
      readHandlers.length = 0

      // 2. 开发者后台侧 AdminChatInboxSection
      mocks.adminListThreads.mockResolvedValue({
        items: [
          {
            id: 'thread-rcpt-1',
            userId: 'u-1',
            userEmail: 'alice@example.com',
            userDisplayName: 'Alice',
            status: 'OPEN',
            lastMessagePreview: '已处理完毕',
            lastMessageAt: '2026-12-29T09:46:00Z',
            userUnreadCount: 1,
            adminUnreadCount: 0,
            userOnline: true,
            createdAt: '2026-12-29T01:00:00Z',
            updatedAt: '2026-12-29T09:46:00Z',
          },
        ],
        page: 1,
        size: 20,
        total: 1,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      })
      mocks.adminGetUnreadCount.mockResolvedValue({ unreadCount: 0 })
      mocks.adminListMessages.mockResolvedValue([
        {
          id: 'msg-user-1',
          threadId: 'thread-rcpt-1',
          senderRole: 'USER',
          senderName: 'Alice',
          content: '我刚发了一条待查看消息',
          createdAt: '2026-12-29T01:01:00Z',
        },
        {
          id: 'msg-admin-2',
          threadId: 'thread-rcpt-1',
          senderRole: 'ADMIN',
          senderName: '开发者',
          content: '已处理完毕',
          createdAt: '2026-12-29T09:46:00Z',
        },
      ])

      render(
        <NotifyProvider>
          <AdminChatInboxSection />
        </NotifyProvider>
      )

      const adminReadBadge = await screen.findByTestId('admin-chat-read-status-msg-admin-2')
      expect(adminReadBadge).toHaveTextContent('未读')
      expect(adminReadBadge).toHaveAttribute('title', '对方尚未查看')
      // 对方（USER）发来的消息不渲染已读/未读标记
      expect(screen.queryByTestId('admin-chat-read-status-msg-user-1')).not.toBeInTheDocument()

      act(() => {
        readHandlers.forEach((fn) =>
          fn({
            threadId: 'thread-rcpt-1',
            userId: 'u-1',
            readBy: 'USER',
            readAt: '2026-12-29T09:47:00Z',
          })
        )
      })

      await waitFor(() => {
        expect(screen.getByTestId('admin-chat-read-status-msg-admin-2')).toHaveTextContent('已读')
      })
      expect(
        screen.getByTestId('admin-chat-read-status-msg-admin-2').getAttribute('title')
      ).toContain('已读于')
    } finally {
      onSpy.mockRestore()
    }
  })

  it('S7: 全员广播携带 idempotencyKey，失败重试复用同 key，修改内容或发送成功后重新生成新 key', async () => {
    mocks.adminListThreads.mockResolvedValue({
      items: [],
      page: 1,
      size: 20,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminGetUnreadCount.mockResolvedValue({ unreadCount: 0 })
    mocks.adminInboxListSent.mockResolvedValue({
      items: [],
      page: 1,
      size: 15,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminUsers.mockResolvedValue({
      items: [],
      page: 1,
      size: 50,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.listChannels.mockResolvedValue([
      {
        id: 'ch-1',
        name: 'DeepSeek 赞助池',
        provider: 'deepseek',
        baseUrl: 'https://api.deepseek.com/v1',
        apiKeyMasked: 'sk-****1111',
        defaultModel: 'deepseek-chat',
        models: ['deepseek-chat'],
        maxTokens: 8192,
        enabled: true,
        isDefault: true,
        activeGrantCount: 0,
        createdAt: '2026-12-29T00:00:00Z',
        updatedAt: '2026-12-29T00:00:00Z',
      },
    ])
    mocks.adminInboxSend
      .mockRejectedValueOnce(new Error('网络波动超时'))
      .mockResolvedValueOnce({ sentCount: 20, broadcast: true, envelopeId: 'env-bc-ok-1' })
      .mockResolvedValueOnce({ sentCount: 20, broadcast: true, envelopeId: 'env-bc-ok-2' })

    act(() => {
      wsClient.disconnect()
    })

    render(
      <NotifyProvider>
        <AdminChatInboxSection />
      </NotifyProvider>
    )

    fireEvent.click(screen.getByRole('button', { name: /发送信封通知/ }))
    fireEvent.click(screen.getByRole('button', { name: /全员广播/ }))
    fireEvent.change(screen.getByPlaceholderText(/欢迎体验 DevKnowledge/), {
      target: { value: '全员节日福利' },
    })
    fireEvent.change(screen.getByPlaceholderText(/输入要传达给用户的详细内容/), {
      target: { value: '每人赠送体验额度！' },
    })
    fireEvent.click(screen.getByRole('button', { name: '启用托管赠送' }))
    // 等待平台赞助通道异步加载完成，确保提交按钮解除禁用
    await screen.findByText(/DeepSeek 赞助池/)

    // 第 1 次点击发送 -> 弹出二次确认 -> 确认后模拟网络失败
    fireEvent.click(screen.getByRole('button', { name: '发送全员广播信封' }))
    const dialog1 = await screen.findByRole('dialog', { name: '确认向全员广播托管额度？' })
    fireEvent.click(within(dialog1).getByRole('button', { name: '确认全员发送' }))

    await waitFor(() => expect(mocks.adminInboxSend).toHaveBeenCalledTimes(1))
    const firstKey = mocks.adminInboxSend.mock.calls[0][0]?.idempotencyKey as string
    expect(typeof firstKey).toBe('string')
    expect(firstKey.length).toBeGreaterThanOrEqual(8)

    // 第 2 次在同一确认会话内重试 -> 必须复用完全相同的 idempotencyKey 并成功
    fireEvent.click(within(dialog1).getByRole('button', { name: '确认全员发送' }))
    await waitFor(() => expect(mocks.adminInboxSend).toHaveBeenCalledTimes(2))
    const retryKey = mocks.adminInboxSend.mock.calls[1][0]?.idempotencyKey as string
    expect(retryKey).toBe(firstKey)

    // 确认弹窗在成功后关闭
    await waitFor(() =>
      expect(screen.queryByRole('dialog', { name: '确认向全员广播托管额度？' })).not.toBeInTheDocument()
    )

    // 第 3 次撰写全新广播并确认发送 -> 必须生成新的 idempotencyKey
    fireEvent.change(screen.getByPlaceholderText(/欢迎体验 DevKnowledge/), {
      target: { value: '第二轮福利广播' },
    })
    fireEvent.change(screen.getByPlaceholderText(/输入要传达给用户的详细内容/), {
      target: { value: '全新活动通知' },
    })
    fireEvent.change(screen.getByPlaceholderText(/如 1000000/), {
      target: { value: '500000' },
    })
    fireEvent.click(screen.getByRole('button', { name: '发送全员广播信封' }))
    const dialog2 = await screen.findByRole('dialog', { name: '确认向全员广播托管额度？' })
    fireEvent.click(within(dialog2).getByRole('button', { name: '确认全员发送' }))

    await waitFor(() => expect(mocks.adminInboxSend).toHaveBeenCalledTimes(3))
    const nextKey = mocks.adminInboxSend.mock.calls[2][0]?.idempotencyKey as string
    expect(typeof nextKey).toBe('string')
    expect(nextKey.length).toBeGreaterThanOrEqual(8)
    expect(nextKey).not.toBe(firstKey)
  })

  it('InboxDrawer 已读信封删除与一键清理：未读隐藏删除按钮、普通/已领取直删、未领取托管额度弹确认、清理已读走二次确认', async () => {
    const unreadEnv = {
      id: 'env-unread-1',
      recipientUserId: 'u-1',
      senderName: '开发者',
      category: 'DEVELOPER',
      title: '未读系统通知',
      body: '未读正文内容',
      hasPayload: false,
      isRead: false,
      createdAt: '2026-12-29T04:00:00Z',
    }
    const readNormalEnv = {
      id: 'env-read-normal-1',
      recipientUserId: 'u-1',
      senderName: '开发者',
      category: 'SYSTEM',
      title: '已读普通通知',
      body: '普通通知正文，不应因点击删除而展开',
      hasPayload: false,
      isRead: true,
      readAt: '2026-12-29T04:05:00Z',
      createdAt: '2026-12-29T04:01:00Z',
    }
    const readClaimedEnv = {
      id: 'env-read-claimed-1',
      recipientUserId: 'u-1',
      senderName: '开发者',
      category: 'PRIZE',
      title: '已领取加密 Key',
      body: '已导入过配置的凭据',
      hasPayload: true,
      payloadPreview: 'deepseek · sk-****1111',
      isRead: true,
      readAt: '2026-12-29T04:06:00Z',
      claimedAt: '2026-12-29T04:07:00Z',
      createdAt: '2026-12-29T04:02:00Z',
    }
    const readUnclaimedGrantEnv = {
      id: 'env-read-unclaimed-grant-1',
      recipientUserId: 'u-1',
      senderName: '开发者',
      category: 'PRIZE',
      title: '已读未领取托管额度',
      body: '还有 1M 额度等你领取',
      hasPayload: false,
      hasGrant: true,
      grantId: 'grant-unclaimed-1',
      grantTotalTokens: 1_000_000,
      grantRemainingTokens: 1_000_000,
      grantStatus: 'ACTIVE',
      isRead: true,
      readAt: '2026-12-29T04:08:00Z',
      createdAt: '2026-12-29T04:03:00Z',
    }
    const readUnclaimedKeyEnv = {
      id: 'env-read-unclaimed-key-1',
      recipientUserId: 'u-1',
      senderName: '开发者',
      category: 'PRIZE',
      title: '已读未导入 API Key',
      body: '待导入外部密钥',
      hasPayload: true,
      payloadPreview: 'openai · sk-****9999',
      isRead: true,
      readAt: '2026-12-29T04:09:00Z',
      createdAt: '2026-12-29T04:04:00Z',
    }

    mocks.inboxList
      .mockResolvedValueOnce({
        items: [
          unreadEnv,
          readNormalEnv,
          readClaimedEnv,
          readUnclaimedGrantEnv,
          readUnclaimedKeyEnv,
        ],
        page: 1,
        size: 20,
        total: 5,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      })
      .mockResolvedValueOnce({
        items: [unreadEnv],
        page: 1,
        size: 20,
        total: 1,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      })
    mocks.inboxGetUnreadCount.mockResolvedValue({ unreadCount: 1 })
    mocks.inboxDelete.mockResolvedValue({ deleted: true })
    mocks.inboxDeleteAllRead.mockResolvedValue({ deletedCount: 1 })

    render(
      <NotifyProvider>
        <InboxDrawer open={true} onClose={vi.fn()} />
      </NotifyProvider>
    )

    expect(await screen.findByText('未读系统通知')).toBeInTheDocument()

    // 仅 4 封已读信封显示删除按钮，未读信封绝不渲染删除按钮
    const unreadCard = screen.getByText('未读系统通知').closest('article')!
    expect(within(unreadCard).queryByRole('button', { name: '删除已读信封' })).not.toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: '删除已读信封' })).toHaveLength(4)

    // 1. 已读普通通知：点击删除直接调用 inbox.delete 并移除，不触发展开
    const normalCard = screen.getByText('已读普通通知').closest('article')!
    fireEvent.click(within(normalCard).getByRole('button', { name: '删除已读信封' }))
    await waitFor(() => expect(mocks.inboxDelete).toHaveBeenCalledWith('env-read-normal-1'))
    await waitFor(() => expect(screen.queryByText('已读普通通知')).not.toBeInTheDocument())
    expect(screen.queryByText('普通通知正文，不应因点击删除而展开')).not.toBeInTheDocument()

    // 2. 已读且已领取/导入的信封：点击删除直接调用 inbox.delete 并移除
    const claimedCard = screen.getByText('已领取加密 Key').closest('article')!
    fireEvent.click(within(claimedCard).getByRole('button', { name: '删除已读信封' }))
    await waitFor(() => expect(mocks.inboxDelete).toHaveBeenCalledWith('env-read-claimed-1'))
    await waitFor(() => expect(screen.queryByText('已领取加密 Key')).not.toBeInTheDocument())

    // 3. 已读未领取托管额度信封：点击删除弹出风险确认弹窗，取消不删，再次点击确认后调用 inbox.delete 移除
    const grantCard = screen.getByText('已读未领取托管额度').closest('article')!
    fireEvent.click(within(grantCard).getByRole('button', { name: '删除已读信封' }))
    const warnDialog = await screen.findByRole('dialog', { name: '确认删除未领取的信封？' })
    expect(warnDialog).toHaveTextContent('官方赠送额度')
    expect(mocks.inboxDelete).toHaveBeenCalledTimes(2)
    fireEvent.click(within(warnDialog).getByRole('button', { name: '取消' }))
    await waitFor(() =>
      expect(screen.queryByRole('dialog', { name: '确认删除未领取的信封？' })).not.toBeInTheDocument()
    )

    fireEvent.click(within(grantCard).getByRole('button', { name: '删除已读信封' }))
    const warnDialogConfirm = await screen.findByRole('dialog', { name: '确认删除未领取的信封？' })
    fireEvent.click(within(warnDialogConfirm).getByRole('button', { name: '仍然删除' }))
    await waitFor(() =>
      expect(mocks.inboxDelete).toHaveBeenCalledWith('env-read-unclaimed-grant-1')
    )
    await waitFor(() => expect(screen.queryByText('已读未领取托管额度')).not.toBeInTheDocument())

    // 4. 点击顶栏「清理已读」：仍含未导入 API Key 时展示重点风险提示，确认后调用 inbox.deleteAllRead 并刷新
    const clearBtn = screen.getByRole('button', { name: /清理已读/ })
    expect(clearBtn).not.toBeDisabled()
    fireEvent.click(clearBtn)
    const clearDialog = await screen.findByRole('dialog', { name: '确认清理全部已读信封？' })
    expect(clearDialog).toHaveTextContent(
      '其中包含尚未领取的额度或密钥，清理后将无法从收件箱查看或领取；已领取的额度不受影响'
    )
    fireEvent.click(within(clearDialog).getByRole('button', { name: '确认清理' }))

    await waitFor(() => expect(mocks.inboxDeleteAllRead).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(screen.queryByText('已读未导入 API Key')).not.toBeInTheDocument())
    // 仅剩 1 封未读信封，此时「清理已读」按钮自动禁用
    expect(screen.getByText('未读系统通知')).toBeInTheDocument()
    await waitFor(() => expect(screen.getByRole('button', { name: /清理已读/ })).toBeDisabled())
  })

  it('AdminChatInboxSection 发件记录已读单删与一键清理：未读无删除按钮、已读单删调用 deleteSent 并刷新、清理已读经确认调用 deleteAllReadSent', async () => {
    const sentUnread = {
      id: 'sent-unread-1',
      recipientUserId: 'u-2',
      recipientEmail: 'bob@example.com',
      senderName: '开发者',
      category: 'DEVELOPER',
      title: '后台未读发件记录',
      body: '内容',
      hasPayload: false,
      isRead: false,
      createdAt: '2026-12-29T05:00:00Z',
    }
    const sentRead1 = {
      id: 'sent-read-1',
      recipientUserId: 'u-2',
      recipientEmail: 'bob@example.com',
      senderName: '开发者',
      category: 'SYSTEM',
      title: '后台已读发件记录一',
      body: '内容',
      hasPayload: false,
      isRead: true,
      readAt: '2026-12-29T05:10:00Z',
      createdAt: '2026-12-29T05:01:00Z',
    }
    const sentRead2 = {
      id: 'sent-read-2',
      recipientUserId: 'u-3',
      recipientEmail: 'carol@example.com',
      senderName: '开发者',
      category: 'PRIZE',
      title: '后台已读发件记录二',
      body: '内容',
      hasPayload: false,
      hasGrant: true,
      isRead: true,
      readAt: '2026-12-29T05:12:00Z',
      createdAt: '2026-12-29T05:02:00Z',
    }

    mocks.adminListThreads.mockResolvedValue({
      items: [],
      page: 1,
      size: 20,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminGetUnreadCount.mockResolvedValue({ unreadCount: 0 })
    mocks.adminUsers.mockResolvedValue({
      items: [],
      page: 1,
      size: 50,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })
    mocks.adminInboxListSent
      .mockResolvedValueOnce({
        items: [sentUnread, sentRead1, sentRead2],
        page: 1,
        size: 15,
        total: 3,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      })
      .mockResolvedValueOnce({
        items: [sentUnread, sentRead2],
        page: 1,
        size: 15,
        total: 2,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      })
      .mockResolvedValueOnce({
        items: [sentUnread],
        page: 1,
        size: 15,
        total: 1,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      })
    mocks.adminInboxDeleteSent.mockResolvedValue({ deleted: true })
    mocks.adminInboxDeleteAllReadSent
      .mockResolvedValueOnce({ deletedCount: 1 })
      .mockResolvedValueOnce({ deletedCount: 0 })

    act(() => {
      wsClient.disconnect()
    })

    render(
      <NotifyProvider>
        <AdminChatInboxSection />
      </NotifyProvider>
    )

    fireEvent.click(screen.getByRole('button', { name: /发送信封通知/ }))
    expect(await screen.findByText('后台未读发件记录')).toBeInTheDocument()

    // 未读发件记录不显示删除按钮；仅两条已读记录渲染删除按钮
    const unreadRow = screen.getByText('后台未读发件记录').parentElement!
    expect(
      within(unreadRow).queryByRole('button', { name: '删除已读发件记录' })
    ).not.toBeInTheDocument()
    const deleteButtons = screen.getAllByRole('button', { name: '删除已读发件记录' })
    expect(deleteButtons).toHaveLength(2)

    // 单条删除已读记录：直接调用 deleteSent 并刷新列表
    fireEvent.click(deleteButtons[0])
    await waitFor(() => expect(mocks.adminInboxDeleteSent).toHaveBeenCalledWith('sent-read-1'))
    await waitFor(() => expect(screen.queryByText('后台已读发件记录一')).not.toBeInTheDocument())
    expect(mocks.adminInboxListSent).toHaveBeenCalledTimes(2)

    // 点击「清理已读」：弹出确认弹窗说明不影响用户收件箱与额度，确认后调用 deleteAllReadSent 并刷新
    fireEvent.click(screen.getByRole('button', { name: /清理已读/ }))
    const clearDialog = await screen.findByRole('dialog', { name: '确认清理全部已读发件记录？' })
    expect(clearDialog).toHaveTextContent('仅清理后台已读发件记录，不影响用户收件箱与已发放额度')
    fireEvent.click(within(clearDialog).getByRole('button', { name: '确认清理' }))

    await waitFor(() => expect(mocks.adminInboxDeleteAllReadSent).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(screen.queryByText('后台已读发件记录二')).not.toBeInTheDocument())
    expect(mocks.adminInboxListSent).toHaveBeenCalledTimes(3)

    // 再次点击「清理已读」且后端返回 deletedCount=0 -> 提示暂无可清理的已读发件记录
    fireEvent.click(screen.getByRole('button', { name: /清理已读/ }))
    const clearDialog2 = await screen.findByRole('dialog', { name: '确认清理全部已读发件记录？' })
    fireEvent.click(within(clearDialog2).getByRole('button', { name: '确认清理' }))
    await waitFor(() => expect(mocks.adminInboxDeleteAllReadSent).toHaveBeenCalledTimes(2))
    expect(await screen.findByText('暂无可清理的已读发件记录')).toBeInTheDocument()
  })
})
