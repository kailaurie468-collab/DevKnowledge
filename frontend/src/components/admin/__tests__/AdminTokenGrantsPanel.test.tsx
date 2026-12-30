import { useState } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { adminApi, type AdminPageResponse, type AdminUser } from '@/api/admin'
import { api } from '@/api/client'
import {
  tokenGrantsApi,
  type AdminTokenGrant,
  type PlatformAiChannel,
} from '@/api/tokenGrants'
import { NotifyProvider } from '@/stores/notify'
import { AdminTokenGrantsPanel } from '../AdminTokenGrantsPanel'

const SAMPLE_CHANNEL: PlatformAiChannel = {
  id: 'ch-1',
  name: 'DeepSeek 官方赞助池',
  provider: 'deepseek',
  baseUrl: 'https://api.deepseek.com/v1',
  apiKeyMasked: 'sk-****1234',
  defaultModel: 'deepseek-chat',
  models: ['deepseek-chat', 'deepseek-reasoner'],
  maxTokens: 8192,
  enabled: true,
  isDefault: true,
  activeGrantCount: 1,
  createdAt: '2026-12-29T08:00:00Z',
  updatedAt: '2026-12-29T08:00:00Z',
}

const SAMPLE_GRANT: AdminTokenGrant = {
  id: 'grant-1',
  userId: 'user-1',
  userEmail: 'alice@example.com',
  userDisplayName: 'Alice',
  channelId: 'ch-1',
  channelName: 'DeepSeek 官方赞助池',
  channelProvider: 'deepseek',
  channelDefaultModel: 'deepseek-chat',
  name: '管理员赠送 · 1M',
  totalTokens: 1_000_000,
  usedTokens: 200_000,
  remainingTokens: 800_000,
  status: 'ACTIVE',
  source: 'ADMIN_MANUAL',
  expiresAt: null,
  note: null,
  createdAt: '2026-12-29T08:00:00Z',
  updatedAt: '2026-12-29T08:00:00Z',
}

const SAMPLE_USERS: AdminUser[] = [
  {
    id: 'user-1',
    email: 'alice@example.com',
    displayName: 'Alice',
    createdAt: '2026-12-01T00:00:00Z',
    totalTokens: 12000,
    demoCount: 2,
    feedbackCount: 0,
  },
  {
    id: 'user-2',
    email: 'bob@example.com',
    displayName: 'Bob',
    createdAt: '2026-12-02T00:00:00Z',
    totalTokens: 0,
    demoCount: 0,
    feedbackCount: 0,
  },
]

describe('AdminTokenGrantsPanel 弹窗 Portal、用户搜索与 P0 回归防护', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    document.body.style.overflow = ''
    vi.spyOn(tokenGrantsApi.admin, 'listChannels').mockResolvedValue([SAMPLE_CHANNEL])
    vi.spyOn(tokenGrantsApi.admin, 'listGrants').mockResolvedValue({
      items: [SAMPLE_GRANT],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
  })

  it('F3 回归：即使父组件传入内联 onChannelsChanged 并在回调中触发重渲染，也不会循环请求 listChannels', async () => {
    const listChannelsSpy = vi
      .spyOn(tokenGrantsApi.admin, 'listChannels')
      .mockImplementation(async () => [{ ...SAMPLE_CHANNEL }])

    function Host() {
      const [channels, setChannels] = useState<PlatformAiChannel[]>([])
      return (
        <div>
          <span data-testid="channel-count">{channels.length}</span>
          <AdminTokenGrantsPanel onChannelsChanged={(list) => setChannels(list)} />
        </div>
      )
    }

    render(
      <NotifyProvider>
        <Host />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByTestId('channel-count')).toHaveTextContent('1')
    })
    await new Promise((resolve) => setTimeout(resolve, 60))
    expect(listChannelsSpy).toHaveBeenCalledTimes(1)
  })

  it('F1 回归：tokenGrantsApi.admin.updateGrantStatus 必须调用 PATCH 而非 PUT', async () => {
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(SAMPLE_GRANT)
    const putSpy = vi.spyOn(api, 'put').mockResolvedValue(SAMPLE_GRANT)

    await tokenGrantsApi.admin.updateGrantStatus('grant-1', 'REVOKED')

    expect(patchSpy).toHaveBeenCalledWith('/admin/grants/grant-1/status', { status: 'REVOKED' })
    expect(putSpy).not.toHaveBeenCalled()
  })

  it('手动赠送弹窗通过 Portal 挂载到 document.body，锁滚动且支持 ESC 关闭；支持后端搜索用户、快捷额度高亮与 expiresInDays 强校验', async () => {
    const usersSpy = vi.spyOn(adminApi, 'users').mockImplementation(async (_page, _size, keyword) => {
      const filtered = keyword
        ? SAMPLE_USERS.filter(
            (u) =>
              u.email.toLowerCase().includes(keyword.toLowerCase()) ||
              (u.displayName || '').toLowerCase().includes(keyword.toLowerCase())
          )
        : SAMPLE_USERS
      return {
        items: filtered,
        page: 1,
        size: 50,
        total: filtered.length,
        totalPages: 1,
        hasNext: false,
        hasPrevious: false,
      }
    })
    const createGrantSpy = vi
      .spyOn(tokenGrantsApi.admin, 'createGrant')
      .mockResolvedValue(SAMPLE_GRANT)

    const { container } = render(
      <NotifyProvider>
        <div data-testid="transformed-shell" className="animate-editorial-in">
          <AdminTokenGrantsPanel />
        </div>
      </NotifyProvider>
    )

    // 等待通道加载完成，启用「手动赠送额度」按钮
    const openBtn = await waitFor(() => {
      const btn = screen.getByRole('button', { name: '手动赠送额度' })
      expect(btn).not.toBeDisabled()
      return btn
    })

    fireEvent.click(openBtn)

    // 1. 弹窗经 createPortal 挂载到 document.body（不在 transformed-shell 内），且锁定 body 滚动
    const dialog = await screen.findByRole('dialog', { name: '手动赠送平台托管额度' })
    expect(container.contains(dialog)).toBe(false)
    expect(document.body.contains(dialog)).toBe(true)
    expect(document.body.style.overflow).toBe('hidden')

    // 2. 初始拉取 adminApi.users(1, 50, undefined)，输入关键词触发后端搜索
    await waitFor(() => {
      expect(usersSpy).toHaveBeenCalledWith(1, 50, undefined)
    })
    const searchInput = within(dialog).getByLabelText('搜索目标用户')
    fireEvent.change(searchInput, { target: { value: 'bob' } })

    await waitFor(() => {
      expect(usersSpy).toHaveBeenCalledWith(1, 50, 'bob')
    })

    // 选定 Bob -> 展示已选用户卡片 -> 支持一键重选
    const bobOption = await within(dialog).findByRole('option', { name: /bob@example\.com/i })
    fireEvent.click(bobOption)
    expect(within(dialog).getByText('已选定')).toBeInTheDocument()
    expect(within(dialog).getByText('bob@example.com')).toBeInTheDocument()

    fireEvent.click(within(dialog).getByRole('button', { name: '清除已选用户' }))
    const aliceOption = await within(dialog).findByRole('option', { name: /alice@example\.com/i })
    fireEvent.click(aliceOption)

    // 3. 快捷额度 chip 高亮态与实时换算预览
    const chip5M = within(dialog).getByRole('button', { name: '5M' })
    fireEvent.click(chip5M)
    expect(chip5M).toHaveAttribute('aria-pressed', 'true')
    expect(within(dialog).getByText('= 5M Tokens')).toBeInTheDocument()

    // 4. expiresInDays 为 0 或负数报错拦截，绝不静默提交
    const expiresInput = within(dialog).getByLabelText('有效天数（留空长期有效）')
    fireEvent.change(expiresInput, { target: { value: '0' } })
    fireEvent.click(within(dialog).getByRole('button', { name: '确认签发额度' }))
    expect(within(dialog).getByRole('alert')).toHaveTextContent('有效天数必须大于 0')
    expect(createGrantSpy).not.toHaveBeenCalled()

    fireEvent.change(expiresInput, { target: { value: '-7' } })
    fireEvent.click(within(dialog).getByRole('button', { name: '确认签发额度' }))
    expect(within(dialog).getByRole('alert')).toHaveTextContent('有效天数必须大于 0')
    expect(createGrantSpy).not.toHaveBeenCalled()

    // 5. ESC 关闭并恢复 body.style.overflow
    fireEvent.keyDown(window, { key: 'Escape' })
    await waitFor(() => {
      expect(screen.queryByRole('dialog', { name: '手动赠送平台托管额度' })).not.toBeInTheDocument()
    })
    expect(document.body.style.overflow).toBe('')

    // 6. 重开后填写有效天数 30 并正常签发
    fireEvent.click(openBtn)
    const dialog2 = await screen.findByRole('dialog', { name: '手动赠送平台托管额度' })
    const aliceOption2 = await within(dialog2).findByRole('option', { name: /alice@example\.com/i })
    fireEvent.click(aliceOption2)
    fireEvent.click(within(dialog2).getByRole('button', { name: '5M' }))
    fireEvent.change(within(dialog2).getByLabelText('有效天数（留空长期有效）'), {
      target: { value: '30' },
    })
    fireEvent.click(within(dialog2).getByRole('button', { name: '确认签发额度' }))

    await waitFor(() => {
      expect(createGrantSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          userId: 'user-1',
          channelId: 'ch-1',
          totalTokens: 5_000_000,
          expiresInDays: 30,
          sendEnvelope: true,
        })
      )
    })
  })

  it('F10: 首次加载表格显示「加载中…」占位，且慢响应不会覆盖新筛选结果', async () => {
    type GrantPageRes = AdminPageResponse<AdminTokenGrant>
    const resolvers: {
      initial?: (val: GrantPageRes) => void
      exhausted?: (val: GrantPageRes) => void
      revoked?: (val: GrantPageRes) => void
    } = {}

    vi.spyOn(tokenGrantsApi.admin, 'listGrants').mockImplementation((params) => {
      if (params?.status === 'ALL') {
        return new Promise<GrantPageRes>((resolve) => {
          resolvers.initial = resolve
        })
      }
      if (params?.status === 'EXHAUSTED') {
        return new Promise<GrantPageRes>((resolve) => {
          resolvers.exhausted = resolve
        })
      }
      return new Promise<GrantPageRes>((resolve) => {
        resolvers.revoked = resolve
      })
    })

    render(
      <NotifyProvider>
        <AdminTokenGrantsPanel />
      </NotifyProvider>
    )

    // 首次加载未完成时表格展示「加载中…」占位行
    expect(within(screen.getByRole('table')).getByText('加载中…')).toBeInTheDocument()

    // 解决首次加载
    resolvers.initial?.({
      items: [SAMPLE_GRANT],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    await screen.findByText('管理员赠送 · 1M')

    // 连续切换「已用尽」（慢响应）->「已停用」（快响应）
    fireEvent.click(screen.getByRole('button', { name: '已用尽' }))
    fireEvent.click(screen.getByRole('button', { name: '已停用' }))

    // 快响应先返回
    resolvers.revoked?.({
      items: [{ ...SAMPLE_GRANT, id: 'grant-revoked', name: '停用账本-最新', status: 'REVOKED' }],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    expect(await screen.findByText('停用账本-最新')).toBeInTheDocument()

    // 迟到的「已用尽」慢响应随后返回，必须被 seqRef 丢弃而不能覆盖「停用账本-最新」
    resolvers.exhausted?.({
      items: [{ ...SAMPLE_GRANT, id: 'grant-stale', name: '过时慢响应账本', status: 'EXHAUSTED' }],
      page: 1,
      size: 20,
      total: 1,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    })
    await new Promise((r) => setTimeout(r, 30))
    expect(screen.getByText('停用账本-最新')).toBeInTheDocument()
    expect(screen.queryByText('过时慢响应账本')).not.toBeInTheDocument()
  })
})
