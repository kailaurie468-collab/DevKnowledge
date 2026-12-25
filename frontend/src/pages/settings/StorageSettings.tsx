import { useState, useEffect } from 'react'
import { FiFolder, FiTrash2 } from 'react-icons/fi'
import { initStorage, checkPermission, cleanupActivities } from '@/storage/LocalActivityStorage'
import { useNotify } from '@/stores/notify'
import { CustomSelect } from '@/components/effects/CustomSelect'
import { Badge, Button, Card, ConfirmDialog } from '@/components/ui'

const KEEP_OPTIONS = [
  { value: '7', label: '保留 7 天' },
  { value: '14', label: '保留 14 天' },
  { value: '30', label: '保留 30 天' },
  { value: '90', label: '保留 90 天' },
]

export function StorageSettings() {
  const { notify } = useNotify()
  const [storageMode, setStorageMode] = useState<'local' | 'cloud'>('local')
  const [keepDays, setKeepDays] = useState(30)
  const [dirPermission, setDirPermission] = useState<'unknown' | 'granted' | 'denied'>('unknown')
  const [showCleanupConfirm, setShowCleanupConfirm] = useState(false)
  const [cleaning, setCleaning] = useState(false)

  useEffect(() => {
    checkPermission()
      .then(ok => setDirPermission(ok ? 'granted' : 'denied'))
      .catch(() => setDirPermission('denied'))
  }, [])

  const handleSelectDir = async () => {
    const ok = await initStorage()
    setDirPermission(ok ? 'granted' : 'denied')
    notify(ok ? '已授权本地存储目录' : '未完成目录授权', ok ? 'success' : 'warning')
  }

  const handleCleanup = async () => {
    setCleaning(true)
    try {
      await cleanupActivities(keepDays)
      setShowCleanupConfirm(false)
      notify(`已清理超过 ${keepDays} 天的本地记录`, 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '清理失败', 'error')
    } finally {
      setCleaning(false)
    }
  }

  return (
    <div className="max-w-[680px]">
      <Card padding="lg" className="space-y-6">
        <div>
          <h2 className="text-base font-semibold text-[var(--text-primary)]">数据存储</h2>
          <p className="mt-1 text-sm text-[var(--text-secondary)]">
            行为数据仅保存关键词摘要，不保存你的代码与文档原始内容。
          </p>
        </div>

        <div className="space-y-2.5">
          <p className="text-xs font-medium text-[var(--text-secondary)]">存储位置</p>
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <label
              className={[
                'flex items-start gap-3 p-3.5 rounded-xl border transition-colors duration-150 cursor-pointer',
                storageMode === 'local'
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/50'
                  : 'border-[var(--border-default)] bg-[var(--surface-card)] hover:border-[var(--border-strong)]',
              ].join(' ')}
            >
              <input
                type="radio"
                name="storageMode"
                value="local"
                checked={storageMode === 'local'}
                onChange={() => setStorageMode('local')}
                className="mt-0.5 accent-[var(--accent-primary)]"
              />
              <div>
                <div className="flex items-center gap-1.5">
                  <span className="text-sm font-medium text-[var(--text-primary)]">本地存储</span>
                  <Badge variant="sage" size="sm" pill>
                    推荐
                  </Badge>
                </div>
                <p className="text-xs text-[var(--text-secondary)] mt-1 leading-relaxed">
                  保存在本地目录，不上传服务器
                </p>
              </div>
            </label>

            <label
              className={[
                'flex items-start gap-3 p-3.5 rounded-xl border transition-colors duration-150 cursor-pointer',
                storageMode === 'cloud'
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/50'
                  : 'border-[var(--border-default)] bg-[var(--surface-card)] hover:border-[var(--border-strong)]',
              ].join(' ')}
            >
              <input
                type="radio"
                name="storageMode"
                value="cloud"
                checked={storageMode === 'cloud'}
                onChange={() => setStorageMode('cloud')}
                className="mt-0.5 accent-[var(--accent-primary)]"
              />
              <div>
                <span className="text-sm font-medium text-[var(--text-primary)]">云端同步</span>
                <p className="text-xs text-[var(--text-secondary)] mt-1 leading-relaxed">
                  同步至服务器，支持多设备访问
                </p>
              </div>
            </label>
          </div>
        </div>

        {storageMode === 'local' && (
          <div className="pl-4 border-l-2 border-[var(--accent-primary-border)] space-y-2.5">
            <p className="text-xs font-medium text-[var(--text-secondary)]">本地目录授权</p>
            <div className="flex flex-wrap items-center gap-3">
              <Button
                variant="secondary"
                size="sm"
                icon={<FiFolder className="w-4 h-4" />}
                onClick={handleSelectDir}
              >
                选择目录
              </Button>
              {dirPermission === 'granted' ? (
                <Badge variant="sage" size="sm" dot pill>
                  已授权
                </Badge>
              ) : dirPermission === 'denied' ? (
                <Badge variant="amber" size="sm" dot pill>
                  未授权
                </Badge>
              ) : (
                <Badge variant="neutral" size="sm" pill>
                  未选择
                </Badge>
              )}
            </div>
            <p className="text-xs text-[var(--text-muted)]">
              仅支持 Chrome / Edge 等支持 File System Access API 的浏览器
            </p>
          </div>
        )}

        <div className="pt-2 border-t border-[var(--border-subtle)] flex flex-wrap items-end justify-between gap-4">
          <div className="w-44">
            <label className="block text-xs font-medium text-[var(--text-secondary)] mb-1.5">
              自动清理周期
            </label>
            <CustomSelect
              value={String(keepDays)}
              onChange={v => setKeepDays(Number(v))}
              options={KEEP_OPTIONS}
            />
          </div>

          {storageMode === 'local' && (
            <Button
              variant="secondary"
              size="md"
              icon={<FiTrash2 className="w-4 h-4" />}
              onClick={() => setShowCleanupConfirm(true)}
            >
              立即清理过期数据
            </Button>
          )}
        </div>
      </Card>

      <ConfirmDialog
        open={showCleanupConfirm}
        title="确认清理过期记录"
        description={
          <>
            将删除本地授权目录中超过{' '}
            <span className="font-medium text-[var(--text-primary)] tabular-nums">
              {keepDays} 天
            </span>{' '}
            的行为摘要文件（.jsonl），此操作不可恢复。
          </>
        }
        confirmText="确认清理"
        variant="danger"
        loading={cleaning}
        onConfirm={handleCleanup}
        onCancel={() => setShowCleanupConfirm(false)}
      />
    </div>
  )
}
