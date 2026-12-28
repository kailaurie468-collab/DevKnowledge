import { Link } from 'react-router-dom'
import { FiArrowRight, FiBookOpen, FiDatabase, FiGitBranch } from 'react-icons/fi'
import { Badge, Button, Card } from '@/components/ui'
import type { WikiUploadResponse } from '@/types/wiki'

export interface WikiUploadProps {
  /** 兼容既有调用签名（Wiki 收编为 KB 派生视图后不再直接上传二进制文件） */
  onUploadSuccess?: (result: WikiUploadResponse) => void
}

const WORKFLOW_STEPS = [
  {
    index: '01',
    title: '在知识库上传文档',
    detail: '支持 MD / TXT / PDF / DOCX，自动执行 AST 章节切分与 Token 体量统计。',
  },
  {
    index: '02',
    title: '显式触发编译入 Wiki',
    detail: '在就绪文档行点击「编译入 Wiki」，确认预估 Token 消耗后由 PG 单主合并实体与关系。',
  },
  {
    index: '03',
    title: '回到 Wiki 浏览派生视图',
    detail: '查看概念详情、版本与冲突状态徽标、3D 知识图谱，并随时导出标准 Markdown。',
  },
]

/**
 * Wiki 收编为知识库派生视图后的统一引导卡片（替代原独立上传与 Vault 直传入口）
 */
export function WikiUpload(_props: WikiUploadProps) {
  return (
    <div className="space-y-4">
      <Card padding="lg" className="space-y-5">
        <div className="flex flex-col sm:flex-row sm:items-start gap-4">
          <div className="w-11 h-11 rounded-xl bg-[var(--accent-primary-soft)] border border-[var(--accent-primary-border)] text-[var(--accent-primary)] flex items-center justify-center shrink-0">
            <FiDatabase className="w-5 h-5" />
          </div>
          <div className="space-y-2 min-w-0 flex-1">
            <div className="flex flex-wrap items-center gap-2">
              <h3 className="font-editorial text-lg font-semibold text-[var(--text-primary)]">
                Wiki 已升级为知识库派生视图
              </h3>
              <Badge variant="slate" pill>
                PG 单主视图
              </Badge>
            </div>
            <p className="text-sm text-[var(--text-secondary)] leading-relaxed">
              Wiki 已升级为知识库派生视图，请先在知识库上传文档后显式触发编译。原有概念页浏览、全文筛选、3D 知识图谱与导出 Markdown 能力均已完整保留。
            </p>
          </div>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
          {WORKFLOW_STEPS.map((step) => (
            <div
              key={step.index}
              className="rounded-xl bg-[var(--surface-elevated)] border border-[var(--border-subtle)] p-3.5 space-y-1.5"
            >
              <span className="text-[11px] font-mono tabular-nums text-[var(--accent-primary)] font-medium">
                {step.index}
              </span>
              <h4 className="text-sm font-medium text-[var(--text-primary)]">{step.title}</h4>
              <p className="text-xs text-[var(--text-secondary)] leading-relaxed">
                {step.detail}
              </p>
            </div>
          ))}
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3 pt-1 border-t border-[var(--border-subtle)]">
          <div className="flex flex-wrap items-center gap-3 text-xs text-[var(--text-muted)]">
            <span className="inline-flex items-center gap-1.5">
              <FiBookOpen className="w-3.5 h-3.5" />
              <span>概念页查阅与导出 Markdown</span>
            </span>
            <span className="inline-flex items-center gap-1.5">
              <FiGitBranch className="w-3.5 h-3.5" />
              <span>3D 图谱与健康检查</span>
            </span>
          </div>
          <Link to="/kb">
            <Button variant="primary" size="md" icon={<FiArrowRight className="w-4 h-4" />}>
              前往知识库
            </Button>
          </Link>
        </div>
      </Card>
    </div>
  )
}
