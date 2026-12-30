import { useEffect, useState, useCallback } from 'react'
import { adminApi, type AdminPageResponse, type AdminUser } from '@/api/admin'
import { Badge, Card } from '@/components/ui'
import { useNotify } from '@/stores/notify'
import { Pager, formatDate, notifyAdminError } from './shared'

/** 后台-用户：列表 + 活跃/用量聚合 */
export function AdminUsersSection() {
  const { notify } = useNotify()
  const [users, setUsers] = useState<AdminPageResponse<AdminUser> | null>(null)
  const [loading, setLoading] = useState(true)

  const loadPage = useCallback(
    (page: number) => {
      setLoading(true)
      adminApi
        .users(page, 20)
        .then(setUsers)
        .catch(error => notifyAdminError(error, '用户列表加载失败', notify))
        .finally(() => setLoading(false))
    },
    [notify]
  )

  useEffect(() => {
    loadPage(1)
  }, [loadPage])

  const items = users?.items ?? []

  return (
    <Card padding="none" className="overflow-hidden">
      <div className="flex items-center justify-between px-5 py-3.5 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]">
        <h2 className="text-sm font-semibold text-[var(--text-primary)]">注册用户</h2>
        {users && (
          <Badge variant="neutral" size="sm">
            共 {users.total} 位
          </Badge>
        )}
      </div>

      {items.length === 0 && !loading ? (
        <p className="py-10 text-center text-sm text-[var(--text-muted)]">暂无用户数据</p>
      ) : (
        <div className="overflow-x-auto">
          <table className="w-full text-left text-sm">
            <thead className="bg-[var(--surface-subtle)]/70 text-xs text-[var(--text-secondary)]">
              <tr>
                <th className="py-2.5 pl-5 pr-4 font-medium">邮箱</th>
                <th className="py-2.5 pr-4 font-medium">昵称</th>
                <th className="py-2.5 pr-4 font-medium">注册时间</th>
                <th className="py-2.5 pr-4 font-medium">最近活跃</th>
                <th className="py-2.5 pr-4 font-medium">注册 IP</th>
                <th className="py-2.5 pr-4 font-medium">最近登录 IP</th>
                <th className="py-2.5 pr-4 font-medium">累计 Token</th>
                <th className="py-2.5 pr-4 font-medium">Demo</th>
                <th className="py-2.5 pr-5 font-medium">反馈</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[var(--border-subtle)] tabular-nums">
              {items.map(u => (
                <tr
                  key={u.id}
                  className="hover:bg-[var(--surface-subtle)]/40 transition-colors duration-100"
                >
                  <td className="py-2.5 pl-5 pr-4 font-medium text-[var(--text-primary)]">
                    {u.email}
                  </td>
                  <td className="py-2.5 pr-4 text-[var(--text-secondary)]">
                    {u.displayName || '—'}
                  </td>
                  <td className="whitespace-nowrap py-2.5 pr-4 text-xs text-[var(--text-secondary)]">
                    {formatDate(u.createdAt)}
                  </td>
                  <td className="whitespace-nowrap py-2.5 pr-4 text-xs text-[var(--text-secondary)]">
                    {u.lastActiveAt ? formatDate(u.lastActiveAt) : '从未'}
                  </td>
                  <td className="whitespace-nowrap py-2.5 pr-4 font-mono text-xs text-[var(--text-secondary)]">
                    {u.registerIp || '—'}
                  </td>
                  <td
                    className="whitespace-nowrap py-2.5 pr-4 font-mono text-xs text-[var(--text-secondary)]"
                    title={u.lastLoginAt ? `最近登录时间：${formatDate(u.lastLoginAt)}` : undefined}
                  >
                    {u.lastLoginIp || '—'}
                  </td>
                  <td className="py-2.5 pr-4 font-mono text-[var(--text-primary)]">
                    {u.totalTokens.toLocaleString()}
                  </td>
                  <td className="py-2.5 pr-4 text-[var(--text-secondary)]">{u.demoCount}</td>
                  <td className="py-2.5 pr-5 text-[var(--text-secondary)]">{u.feedbackCount}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {users && users.totalPages > 0 && (
        <Pager pageInfo={users} loading={loading} onPage={loadPage} />
      )}
    </Card>
  )
}
