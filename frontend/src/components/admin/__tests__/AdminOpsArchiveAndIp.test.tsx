import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { adminApi, type AdminError, type AdminPageResponse, type AdminUser } from '@/api/admin'
import { NotifyProvider } from '@/stores/notify'
import { AdminTracesSection } from '../AdminTracesSection'
import { ErrorDetailDrawer } from '../ErrorDetailDrawer'
import { AdminUsersSection } from '../AdminUsersSection'

function makeError(overrides: Partial<AdminError> = {}): AdminError {
  return {
    id: '11111111-1111-1111-1111-111111111111',
    requestId: 'req-001',
    source: 'BACKEND',
    stage: 'http',
    errorType: 'NullPointerException',
    errorSummary: '查询配置时发生空指针异常',
    method: 'GET',
    path: '/api/demo',
    environment: 'prod',
    createdAt: '2026-12-28T08:00:00Z',
    archived: false,
    ...overrides,
  }
}

describe('Admin Operations: 最近错误归档筛选 + 抽屉处置 + 用户客户端 IP 展示', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('AdminTracesSection 支持状态/来源/关键词筛选、勾选批量归档、7 天前一键归档与分页', async () => {
    vi.spyOn(adminApi, 'traces').mockResolvedValue({
      items: [],
      page: 1,
      size: 20,
      total: 0,
      totalPages: 0,
      hasNext: false,
      hasPrevious: false,
    })

    const err1 = makeError({
      id: '11111111-1111-1111-1111-111111111111',
      source: 'BACKEND',
      errorSummary: '数据库连接超时',
      archived: false,
    })
    const err2 = makeError({
      id: '22222222-2222-2222-2222-222222222222',
      source: 'FRONTEND',
      errorType: 'TypeError',
      errorSummary: 'Cannot read properties of undefined',
      archived: false,
    })
    const archivedErr = makeError({
      id: '33333333-3333-3333-3333-333333333333',
      source: 'BACKEND',
      errorSummary: '历史已修复错误',
      archived: true,
      archivedAt: '2026-12-28T10:00:00Z',
      archiveNote: '已在 v1.2 修复',
    })

    const errorsPageSpy = vi.spyOn(adminApi, 'errorsPage').mockImplementation(async params => {
      if (params?.archived === 'archived') {
        return {
          items: [archivedErr],
          page: params.page ?? 1,
          size: 20,
          total: 1,
          totalPages: 1,
          hasNext: false,
          hasPrevious: false,
        } satisfies AdminPageResponse<AdminError>
      }
      if (params?.page === 2) {
        return {
          items: [err2],
          page: 2,
          size: 20,
          total: 25,
          totalPages: 2,
          hasNext: false,
          hasPrevious: true,
        }
      }
      return {
        items: [err1, err2],
        page: 1,
        size: 20,
        total: 25,
        totalPages: 2,
        hasNext: true,
        hasPrevious: false,
      }
    })

    const archiveSingleSpy = vi
      .spyOn(adminApi, 'archiveError')
      .mockResolvedValue({ ...err1, archived: true })
    const batchArchiveSpy = vi
      .spyOn(adminApi, 'batchArchiveErrors')
      .mockResolvedValue({ archivedCount: 2 })

    render(
      <NotifyProvider>
        <AdminTracesSection />
      </NotifyProvider>
    )

    // 1. 默认加载待处理（active）错误
    await waitFor(() => {
      expect(screen.getByText('数据库连接超时')).toBeInTheDocument()
      expect(screen.getByText('Cannot read properties of undefined')).toBeInTheDocument()
    })
    expect(errorsPageSpy).toHaveBeenCalledWith(
      expect.objectContaining({ archived: 'active', page: 1, size: 20 })
    )

    // 2. 勾选一条错误并点击「归档选中」
    fireEvent.click(screen.getByLabelText('选择错误 数据库连接超时'))
    fireEvent.click(screen.getByRole('button', { name: /归档选中 \(1\)/ }))
    await waitFor(() => {
      expect(batchArchiveSpy).toHaveBeenCalledWith({
        ids: ['11111111-1111-1111-1111-111111111111'],
      })
    })

    // 3. 点击行内「归档」按钮（不触发抽屉打开）
    const firstCard = screen.getByText('数据库连接超时').closest('article')!
    fireEvent.click(within(firstCard).getByRole('button', { name: '归档' }))
    await waitFor(() => {
      expect(archiveSingleSpy).toHaveBeenCalledWith('11111111-1111-1111-1111-111111111111', true)
    })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()

    // 4. 点击「一键归档 7 天前」传入 ISO before 时间点
    fireEvent.click(screen.getByRole('button', { name: /一键归档 7 天前/ }))
    await waitFor(() => {
      expect(batchArchiveSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          before: expect.stringMatching(/^\d{4}-\d{2}-\d{2}T/),
          note: '一键归档 7 天前错误',
        })
      )
    })

    // 5. 来源筛选 FRONTEND 与关键词搜索
    const sourceGroup = screen.getByRole('group', { name: '错误来源筛选' })
    fireEvent.click(within(sourceGroup).getByRole('button', { name: 'FRONTEND' }))
    await waitFor(() => {
      expect(errorsPageSpy).toHaveBeenCalledWith(
        expect.objectContaining({ archived: 'active', source: 'FRONTEND', page: 1 })
      )
    })

    const searchInput = screen.getByLabelText('搜索错误记录')
    fireEvent.change(searchInput, { target: { value: 'TypeError' } })
    fireEvent.click(screen.getByRole('button', { name: '搜索' }))
    await waitFor(() => {
      expect(errorsPageSpy).toHaveBeenCalledWith(
        expect.objectContaining({ keyword: 'TypeError', source: 'FRONTEND' })
      )
    })

    // 6. 分页下一页
    fireEvent.click(screen.getByRole('button', { name: '下一页' }))
    await waitFor(() => {
      expect(errorsPageSpy).toHaveBeenCalledWith(expect.objectContaining({ page: 2 }))
    })

    // 7. 切换到「已归档」Tab，展示已归档徽标、备注和恢复按钮
    const statusGroup = screen.getByRole('group', { name: '错误状态筛选' })
    fireEvent.click(within(statusGroup).getByRole('button', { name: '已归档' }))
    await waitFor(() => {
      expect(screen.getByText('历史已修复错误')).toBeInTheDocument()
      expect(screen.getByText('归档备注：已在 v1.2 修复')).toBeInTheDocument()
    })
    const archivedCard = screen.getByText('历史已修复错误').closest('article')!
    expect(within(archivedCard).getByText('已归档')).toBeInTheDocument()
    expect(within(archivedCard).getByRole('button', { name: '恢复' })).toBeInTheDocument()
  })

  it('ErrorDetailDrawer 支持填写备注归档并展示归档元信息，随后可一键恢复', async () => {
    const baseError = makeError({
      errorDetail: 'java.lang.NullPointerException\n\tat Demo.run(Demo.java:10)',
    })
    vi.spyOn(adminApi, 'errorDetail').mockResolvedValue(baseError)
    vi.spyOn(adminApi, 'traceDetail').mockResolvedValue({ trace: null, spans: [] })

    const archiveSpy = vi
      .spyOn(adminApi, 'archiveError')
      .mockResolvedValueOnce({
        ...baseError,
        archived: true,
        archivedAt: '2026-12-28T11:30:00Z',
        archiveNote: '已通过补丁修复',
      })
      .mockResolvedValueOnce({
        ...baseError,
        archived: false,
        archivedAt: undefined,
        archiveNote: undefined,
      })

    const onUpdated = vi.fn()

    render(
      <NotifyProvider>
        <ErrorDetailDrawer error={baseError} onClose={vi.fn()} onUpdated={onUpdated} />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByText('待处理')).toBeInTheDocument()
    })

    // 填写备注并归档
    fireEvent.change(screen.getByLabelText('归档备注'), {
      target: { value: '已通过补丁修复' },
    })
    fireEvent.click(screen.getByRole('button', { name: /归档此错误/ }))

    await waitFor(() => {
      expect(archiveSpy).toHaveBeenCalledWith(baseError.id, true, '已通过补丁修复')
      expect(screen.getByText('已归档')).toBeInTheDocument()
      expect(screen.getByText('归档备注：已通过补丁修复')).toBeInTheDocument()
    })
    expect(onUpdated).toHaveBeenCalledWith(expect.objectContaining({ archived: true }))

    // 恢复为待处理
    fireEvent.click(screen.getByRole('button', { name: /恢复为待处理/ }))
    await waitFor(() => {
      expect(archiveSpy).toHaveBeenCalledWith(baseError.id, false, undefined)
      expect(screen.getByText('待处理')).toBeInTheDocument()
    })
    expect(onUpdated).toHaveBeenCalledWith(expect.objectContaining({ archived: false }))
  })

  it('AdminUsersSection 展示注册 IP 与最近登录 IP（含空值 — 兜底与 lastLoginAt tooltip）', async () => {
    const usersPage: AdminPageResponse<AdminUser> = {
      items: [
        {
          id: 'u-1',
          email: 'alice@example.com',
          displayName: 'Alice',
          createdAt: '2026-12-20T08:00:00Z',
          lastActiveAt: '2026-12-28T09:00:00Z',
          totalTokens: 12345,
          demoCount: 4,
          feedbackCount: 1,
          registerIp: '203.0.113.10',
          lastLoginIp: '198.51.100.25',
          lastLoginAt: '2026-12-28T08:30:00Z',
        },
        {
          id: 'u-2',
          email: 'legacy@example.com',
          createdAt: '2026-12-01T08:00:00Z',
          totalTokens: 0,
          demoCount: 0,
          feedbackCount: 0,
        },
      ],
      page: 1,
      size: 20,
      total: 2,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    }
    vi.spyOn(adminApi, 'users').mockResolvedValue(usersPage)

    render(
      <NotifyProvider>
        <AdminUsersSection />
      </NotifyProvider>
    )

    await waitFor(() => {
      expect(screen.getByText('alice@example.com')).toBeInTheDocument()
    })

    expect(screen.getByText('注册 IP')).toBeInTheDocument()
    expect(screen.getByText('最近登录 IP')).toBeInTheDocument()

    const regIpCell = screen.getByText('203.0.113.10')
    expect(regIpCell).toHaveClass('font-mono')

    const loginIpCell = screen.getByText('198.51.100.25')
    expect(loginIpCell).toHaveClass('font-mono')
    expect(loginIpCell.getAttribute('title')).toMatch(/^最近登录时间：/)

    // 存量无 IP 用户降级显示 —
    const legacyRow = screen.getByText('legacy@example.com').closest('tr')!
    const dashes = within(legacyRow).getAllByText('—')
    // 昵称、注册 IP、最近登录 IP 共 3 处 —
    expect(dashes.length).toBeGreaterThanOrEqual(3)
  })
})
