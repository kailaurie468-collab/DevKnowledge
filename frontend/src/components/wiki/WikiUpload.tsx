import { useState, useRef, type DragEvent } from 'react'
import {
  FiAlertCircle,
  FiCheckCircle,
  FiFileText,
  FiFolder,
  FiUploadCloud,
} from 'react-icons/fi'
import { wikiApi } from '@/api/wiki'
import { Button, Card } from '@/components/ui'
import type { WikiUploadResponse } from '@/types/wiki'

export interface WikiUploadProps {
  onUploadSuccess: (result: WikiUploadResponse) => void
}

const ACCEPTED_EXTENSIONS = ['.md', '.txt', '.pdf', '.docx']

export function WikiUpload({ onUploadSuccess }: WikiUploadProps) {
  const [uploading, setUploading] = useState(false)
  const [dragActive, setDragActive] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [successMsg, setSuccessMsg] = useState<string | null>(null)

  const fileInputRef = useRef<HTMLInputElement>(null)
  const vaultInputRef = useRef<HTMLInputElement>(null)

  const processSingleFile = async (file: File) => {
    setUploading(true)
    setError(null)
    setSuccessMsg(null)

    try {
      const result = await wikiApi.uploadDocument(file)
      // 后端对摄取失败也返回 200 + status=error，必须显式提示，避免静默吞错
      if (result.status === 'error') {
        setError(result.message || '文档处理失败')
      } else {
        setSuccessMsg(`「${result.filename || file.name}」已提交并纳入 Wiki 索引`)
        onUploadSuccess(result)
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : '上传失败')
    } finally {
      setUploading(false)
      if (fileInputRef.current) fileInputRef.current.value = ''
    }
  }

  // 单文件选择
  const handleFileSelect = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (!file) return
    await processSingleFile(file)
  }

  // 拖拽上传单文件
  const handleDragOver = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    if (!uploading) setDragActive(true)
  }

  const handleDragLeave = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    setDragActive(false)
  }

  const handleDrop = async (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    setDragActive(false)
    if (uploading) return
    const file = e.dataTransfer.files?.[0]
    if (!file) return
    await processSingleFile(file)
  }

  // Obsidian Vault 目录上传
  const handleVaultSelect = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(e.target.files || [])
    if (files.length === 0) return

    setUploading(true)
    setError(null)
    setSuccessMsg(null)

    try {
      const mdFiles = files.filter((f) => f.name.toLowerCase().endsWith('.md'))
      if (mdFiles.length === 0) {
        setError('所选目录中未找到 .md Markdown 文件')
        return
      }
      const results = await wikiApi.uploadVault(mdFiles)
      const failed = results.filter((r) => r.status === 'error')
      const succeeded = results.filter((r) => r.status !== 'error')

      if (failed.length > 0) {
        setError(`${failed.length} 个文件处理失败：${failed[0].message || '未知错误'}`)
      }
      if (succeeded.length > 0) {
        setSuccessMsg(`成功导入 ${succeeded.length} 篇 Markdown 笔记`)
        succeeded.forEach((r) => onUploadSuccess(r))
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : '目录上传失败')
    } finally {
      setUploading(false)
      if (vaultInputRef.current) vaultInputRef.current.value = ''
    }
  }

  const directoryAttrs = { webkitdirectory: '' } as Record<string, string>

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        {/* 单文档上传（支持拖拽） */}
        <Card padding="md" className="flex flex-col justify-between gap-4">
          <div
            onDragOver={handleDragOver}
            onDragLeave={handleDragLeave}
            onDrop={handleDrop}
            className={`rounded-xl border border-dashed p-5 text-center transition-colors duration-150 ${
              dragActive
                ? 'border-[var(--accent-primary)] bg-[var(--accent-primary-soft)]/50'
                : 'border-[var(--border-strong)] bg-[var(--surface-elevated)]'
            }`}
          >
            <div className="w-10 h-10 rounded-xl bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[var(--accent-primary)] inline-flex items-center justify-center mx-auto mb-3">
              <FiUploadCloud className="w-5 h-5" />
            </div>
            <h3 className="text-sm font-semibold text-[var(--text-primary)]">
              上传单篇技术文档
            </h3>
            <p className="mt-1 text-xs text-[var(--text-secondary)] leading-relaxed">
              拖拽文件至此处或点击选择，自动抽取实体、概念并建立双向链接。
            </p>
            <p className="mt-2 text-[11px] font-mono text-[var(--text-muted)]">
              支持 {ACCEPTED_EXTENSIONS.join(' / ')}
            </p>
          </div>

          <input
            ref={fileInputRef}
            type="file"
            className="hidden"
            onChange={handleFileSelect}
            accept={ACCEPTED_EXTENSIONS.join(',')}
            disabled={uploading}
          />

          <Button
            variant="primary"
            size="md"
            fullWidth
            loading={uploading}
            icon={<FiFileText className="w-4 h-4" />}
            onClick={() => fileInputRef.current?.click()}
          >
            {uploading ? '正在摄取与解析…' : '选择文档上传'}
          </Button>
        </Card>

        {/* Obsidian Vault 目录导入 */}
        <Card padding="md" className="flex flex-col justify-between gap-4">
          <div className="rounded-xl border border-dashed border-[var(--border-strong)] bg-[var(--surface-elevated)] p-5 text-center">
            <div className="w-10 h-10 rounded-xl bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[var(--accent-slate)] inline-flex items-center justify-center mx-auto mb-3">
              <FiFolder className="w-5 h-5" />
            </div>
            <h3 className="text-sm font-semibold text-[var(--text-primary)]">
              批量导入 Obsidian Vault
            </h3>
            <p className="mt-1 text-xs text-[var(--text-secondary)] leading-relaxed">
              选择本地笔记目录，自动扫描其中的 Markdown 文件并批量构建知识图谱。
            </p>
            <p className="mt-2 text-[11px] font-mono text-[var(--text-muted)]">
              自动过滤仅导入 .md 笔记文件
            </p>
          </div>

          <input
            ref={vaultInputRef}
            type="file"
            className="hidden"
            onChange={handleVaultSelect}
            multiple
            disabled={uploading}
            {...directoryAttrs}
          />

          <Button
            variant="secondary"
            size="md"
            fullWidth
            disabled={uploading}
            icon={<FiFolder className="w-4 h-4" />}
            onClick={() => vaultInputRef.current?.click()}
          >
            选择目录导入
          </Button>
        </Card>
      </div>

      {/* 状态反馈条 */}
      {successMsg && (
        <div className="flex items-start gap-2.5 px-4 py-3 rounded-xl bg-[var(--accent-sage-soft)] border border-[var(--accent-sage-border)] text-sm text-[var(--accent-sage)]">
          <FiCheckCircle className="w-4 h-4 shrink-0 mt-0.5" />
          <span>{successMsg}</span>
        </div>
      )}

      {error && (
        <div className="flex items-start gap-2.5 px-4 py-3 rounded-xl bg-[var(--accent-danger-soft)] border border-[var(--accent-danger-border)] text-sm text-[var(--accent-danger)]">
          <FiAlertCircle className="w-4 h-4 shrink-0 mt-0.5" />
          <span className="break-words">{error}</span>
        </div>
      )}
    </div>
  )
}
