import {
  isValidElement,
  useMemo,
  useState,
  type ComponentPropsWithoutRef,
  type ReactNode,
} from 'react'
import ReactMarkdown, { type Components, type ExtraProps } from 'react-markdown'
import remarkGfm from 'remark-gfm'
import rehypeSanitize, { defaultSchema, type Options as SanitizeSchema } from 'rehype-sanitize'
import { FiAlignLeft, FiCheck, FiChevronDown, FiChevronUp, FiCopy } from 'react-icons/fi'
import { tokenizeCodeLines, type CodeTokenType } from './codeHighlight'

const CODE_COLLAPSE_THRESHOLD_LINES = 24

const TOKEN_CLASS_MAP: Record<CodeTokenType, string> = {
  plain: '',
  comment: 'text-[var(--code-tok-comment)] italic',
  string: 'text-[var(--code-tok-string)]',
  keyword: 'text-[var(--code-tok-keyword)] font-medium',
  type: 'text-[var(--code-tok-type)]',
  number: 'text-[var(--code-tok-number)]',
  function: 'text-[var(--code-tok-function)]',
  annotation: 'text-[var(--code-tok-annotation)]',
  property: 'text-[var(--code-tok-property)]',
}

const WIKILINK_PREFIX = '#wikilink:'
const ALLOWED_PROTOCOLS = new Set(['http:', 'https:', 'mailto:'])

/**
 * 严格的 rehype-sanitize 白名单 Schema（根治 P0-12 XSS）：
 * - 链接 href 仅放行 http / https / mailto（与站内锚点）
 * - 媒体 src / cite / longDesc 仅放行 http / https
 * - 拦截 javascript: / data: / vbscript: / irc: / xmpp: 等伪协议与未授权标签
 */
export const MARKDOWN_SANITIZE_SCHEMA: SanitizeSchema = {
  ...defaultSchema,
  protocols: {
    ...defaultSchema.protocols,
    href: ['http', 'https', 'mailto'],
    src: ['http', 'https'],
    cite: ['http', 'https'],
    longDesc: ['http', 'https'],
  },
}

/**
 * 二次纵深 URL 协议清洗函数（配合 react-markdown urlTransform 使用）
 */
export function safeMarkdownUrlTransform(url: string): string {
  // 剔除 ASCII 控制字符（防止 java\tscript: / \njavascript: 绕过）
  // eslint-disable-next-line no-control-regex
  const cleaned = url.replace(/[\u0000-\u001F\u007F]+/g, '').trim()
  if (!cleaned) return ''

  // 允许页内锚点与内部双链占位
  if (cleaned.startsWith('#')) {
    return cleaned
  }

  // 拒绝协议相对 URL 与反斜杠混淆
  if (cleaned.startsWith('//') || cleaned.startsWith('\\')) {
    return ''
  }

  // 校验冒号协议头（位于 /, ?, # 之前的冒号视为协议）
  const colonIdx = cleaned.indexOf(':')
  const delimiterCandidates = [cleaned.indexOf('/'), cleaned.indexOf('?'), cleaned.indexOf('#')].filter(
    (idx) => idx !== -1
  )
  const firstDelimiter = delimiterCandidates.length > 0 ? Math.min(...delimiterCandidates) : Infinity

  if (colonIdx !== -1 && colonIdx < firstDelimiter) {
    const protocol = cleaned.slice(0, colonIdx + 1).toLowerCase()
    return ALLOWED_PROTOCOLS.has(protocol) ? cleaned : ''
  }

  // 允许单斜杠站内相对路径
  if (cleaned.startsWith('/')) {
    return cleaned
  }

  return ''
}

/**
 * 解析并剥离文档顶部的 YAML frontmatter（--- ... ---）
 */
export function parseFrontmatter(raw: string): {
  metadata: Record<string, string | string[]>
  body: string
} {
  const match = raw.match(/^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/)
  if (!match) {
    return { metadata: {}, body: raw }
  }

  const metadata: Record<string, string | string[]> = {}
  const lines = match[1].split(/\r?\n/)
  let currentArrayKey: string | null = null

  for (const line of lines) {
    const trimmed = line.trim()
    if (!trimmed || trimmed.startsWith('#')) continue

    if (currentArrayKey && trimmed.startsWith('- ')) {
      const item = trimmed.slice(2).trim().replace(/^['"]|['"]$/g, '')
      const existing = metadata[currentArrayKey]
      if (Array.isArray(existing)) {
        existing.push(item)
      }
      continue
    }

    const kvMatch = line.match(/^([A-Za-z0-9_-]+)\s*:\s*(.*)$/)
    if (!kvMatch) {
      currentArrayKey = null
      continue
    }

    const key = kvMatch[1]
    const rawValue = kvMatch[2].trim()

    if (!rawValue) {
      metadata[key] = []
      currentArrayKey = key
      continue
    }

    currentArrayKey = null
    if (rawValue.startsWith('[') && rawValue.endsWith(']')) {
      metadata[key] = rawValue
        .slice(1, -1)
        .split(',')
        .map((s) => s.trim().replace(/^['"]|['"]$/g, ''))
        .filter(Boolean)
    } else {
      metadata[key] = rawValue.replace(/^['"]|['"]$/g, '')
    }
  }

  return {
    metadata,
    body: raw.slice(match[0].length),
  }
}

/**
 * 仅在代码块与行内代码之外，将 [[目标]] / [[目标|展示文本]] 转为受控内部锚点链接
 */
export function preprocessWikiLinks(markdown: string): string {
  // 按围栏代码块（``` 或 ~~~）切分，避免误改代码内的双中括号
  const fenceSegments = markdown.split(/(^|\n)(```[\s\S]*?```|~~~[\s\S]*?~~~)/g)

  return fenceSegments
    .map((segment, index) => {
      // split 捕获组布局：0=正文, 1=换行前缀, 2=代码块, 3=正文, ...
      if (index % 3 === 2) return segment

      // 在普通文本段内再跳过行内反引号代码
      const inlineSegments = segment.split(/(`+[^`]*?`+)/g)
      return inlineSegments
        .map((part, inlineIdx) => {
          if (inlineIdx % 2 === 1) return part
          return part.replace(/\[\[([^[\]\r\n|]+)(?:\|([^[\]\r\n]+))?\]\]/g, (_full, rawTarget: string, rawLabel?: string) => {
            const target = rawTarget.trim()
            if (!target) return _full
            const label = (rawLabel ?? rawTarget).trim() || target
            const escapedLabel = label.replace(/([[\]\\])/g, '\\$1')
            return `[${escapedLabel}](${WIKILINK_PREFIX}${encodeURIComponent(target)})`
          })
        })
        .join('')
    })
    .join('')
}

function safeDecodeURIComponent(value: string): string {
  try {
    return decodeURIComponent(value)
  } catch {
    return value
  }
}

function extractNodeText(node: ReactNode): string {
  if (typeof node === 'string' || typeof node === 'number') {
    return String(node)
  }
  if (Array.isArray(node)) {
    return node.map(extractNodeText).join('')
  }
  if (isValidElement<{ children?: ReactNode }>(node)) {
    return extractNodeText(node.props.children)
  }
  return ''
}

function CodeBlock({ language, code }: { language: string; code: string }) {
  const [copied, setCopied] = useState(false)
  const [wrapLines, setWrapLines] = useState(false)
  const [expanded, setExpanded] = useState(false)

  const tokenizedLines = useMemo(() => tokenizeCodeLines(code, language), [code, language])
  const lineCount = tokenizedLines.length
  const isLongCode = lineCount > CODE_COLLAPSE_THRESHOLD_LINES

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(code)
      setCopied(true)
      window.setTimeout(() => setCopied(false), 1600)
    } catch {
      // 忽略无剪贴板权限时的错误
    }
  }

  return (
    <div className="my-4 rounded-xl overflow-hidden border border-[var(--border-default)] bg-[var(--surface-code)] shadow-[var(--shadow-card)]">
      {/* 顶栏：语言标签 + 行数 + 换行/展开/复制控制 */}
      <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2 border-b border-[var(--border-subtle)] bg-[var(--surface-subtle)]/80">
        <div className="flex items-center gap-2 min-w-0">
          <span className="text-[11px] font-mono font-semibold uppercase tracking-wider text-[var(--text-secondary)]">
            {language || 'text'}
          </span>
          <span className="text-[11px] font-mono tabular-nums text-[var(--text-muted)]">
            {lineCount} 行
          </span>
        </div>

        <div className="flex items-center gap-1">
          <button
            type="button"
            onClick={() => setWrapLines((prev) => !prev)}
            title={wrapLines ? '关闭自动换行' : '开启自动换行'}
            className={`inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-xs transition-colors duration-150 cursor-pointer ${
              wrapLines
                ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] font-medium'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-active)]'
            }`}
          >
            <FiAlignLeft className="w-3.5 h-3.5" />
            <span>{wrapLines ? '已换行' : '换行'}</span>
          </button>

          {isLongCode && (
            <button
              type="button"
              onClick={() => setExpanded((prev) => !prev)}
              className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-active)] transition-colors duration-150 cursor-pointer"
            >
              {expanded ? (
                <>
                  <FiChevronUp className="w-3.5 h-3.5" />
                  <span>收起</span>
                </>
              ) : (
                <>
                  <FiChevronDown className="w-3.5 h-3.5" />
                  <span>展开全部</span>
                </>
              )}
            </button>
          )}

          <button
            type="button"
            onClick={handleCopy}
            className="inline-flex items-center gap-1.5 px-2 py-0.5 rounded-md text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-active)] transition-colors duration-150 cursor-pointer"
          >
            {copied ? (
              <>
                <FiCheck className="w-3.5 h-3.5 text-[var(--accent-sage)]" />
                <span className="text-[var(--accent-sage)]">已复制</span>
              </>
            ) : (
              <>
                <FiCopy className="w-3.5 h-3.5" />
                <span>复制</span>
              </>
            )}
          </button>
        </div>
      </div>

      {/* 代码正文：行号（不可选中防污染复制）+ 词法高亮；超长默认限高且框内可独立滚动 */}
      <div className="relative">
        <div
          className={`overflow-x-auto ${
            isLongCode && !expanded ? 'max-h-[420px] overflow-y-auto' : ''
          }`}
        >
          <pre
            className={`m-0 py-3.5 px-0 text-[13px] leading-[1.65] font-mono text-[var(--text-primary)] ${
              wrapLines ? 'whitespace-pre-wrap break-words' : 'whitespace-pre'
            }`}
          >
            <code className={wrapLines ? 'block w-full' : 'block w-max min-w-full'}>
              {tokenizedLines.map((tokens, lineIdx) => (
                <div
                  key={lineIdx}
                  className="flex hover:bg-[var(--surface-subtle)]/45 transition-colors duration-100"
                >
                  <span
                    aria-hidden="true"
                    className="select-none shrink-0 w-11 pr-3 pl-2 text-right text-[11.5px] tabular-nums text-[var(--text-muted)]/65 border-r border-[var(--border-subtle)]/70"
                  >
                    {lineIdx + 1}
                  </span>
                  <span className={`pl-3.5 pr-4 flex-1 ${wrapLines ? 'min-w-0 break-words' : ''}`}>
                    {tokens.length > 0
                      ? tokens.map((tok, tokIdx) =>
                          tok.type === 'plain' ? (
                            <span key={tokIdx}>{tok.value}</span>
                          ) : (
                            <span key={tokIdx} className={TOKEN_CLASS_MAP[tok.type]}>
                              {tok.value}
                            </span>
                          )
                        )
                      : '\u00A0'}
                  </span>
                </div>
              ))}
            </code>
          </pre>
        </div>

        {/* 长代码块底部快捷展开/收起条，明确提示总行数避免误以为被截断 */}
        {isLongCode && (
          <div className="border-t border-[var(--border-subtle)] bg-[var(--surface-subtle)]/55 px-3.5 py-1.5 flex items-center justify-between gap-2 text-[11.5px] text-[var(--text-muted)]">
            <span>
              {expanded
                ? `已完整展开全部 ${lineCount} 行代码`
                : `长代码块（共 ${lineCount} 行），可在框内滚动查看或一键展开`}
            </span>
            <button
              type="button"
              onClick={() => setExpanded((prev) => !prev)}
              className="inline-flex items-center gap-1 font-medium text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] transition-colors cursor-pointer shrink-0"
            >
              {expanded ? (
                <>
                  <span>收起代码块</span>
                  <FiChevronUp className="w-3.5 h-3.5" />
                </>
              ) : (
                <>
                  <span>展开全部 {lineCount} 行</span>
                  <FiChevronDown className="w-3.5 h-3.5" />
                </>
              )}
            </button>
          </div>
        )}
      </div>
    </div>
  )
}

export interface MarkdownViewProps {
  content: string
  className?: string
  /** 点击 [[页面名]] 双链时的回调；提供该回调时自动启用双链解析 */
  onWikiLinkClick?: (target: string) => void
  /** 可选：判断双链目标是否已存在，未命中时以虚线弱化展示 */
  resolveWikiLink?: (target: string) => boolean
  /** 可选：是否自动剥离顶部 YAML frontmatter（默认 false） */
  stripFrontmatter?: boolean
}

const REMARK_PLUGINS: ComponentPropsWithoutRef<typeof ReactMarkdown>['remarkPlugins'] = [remarkGfm]
const REHYPE_PLUGINS: ComponentPropsWithoutRef<typeof ReactMarkdown>['rehypePlugins'] = [
  [rehypeSanitize, MARKDOWN_SANITIZE_SCHEMA],
]

/**
 * 安全 Markdown 阅读渲染原语（react-markdown + remark-gfm + rehype-sanitize）
 */
export function MarkdownView({
  content,
  className = '',
  onWikiLinkClick,
  resolveWikiLink,
  stripFrontmatter = false,
}: MarkdownViewProps) {
  const preparedContent = useMemo(() => {
    const raw = stripFrontmatter ? parseFrontmatter(content).body : content
    return onWikiLinkClick ? preprocessWikiLinks(raw) : raw
  }, [content, onWikiLinkClick, stripFrontmatter])

  const components = useMemo<Components>(
    () => ({
      a({ href, children, node: _node, ...props }: ComponentPropsWithoutRef<'a'> & ExtraProps) {
        void _node
        if (!href) {
          return <span className="text-[var(--text-muted)]">{children}</span>
        }

        // [[页面名]] 双链内链
        if (href.startsWith(WIKILINK_PREFIX) && onWikiLinkClick) {
          const target = safeDecodeURIComponent(href.slice(WIKILINK_PREFIX.length))
          const exists = resolveWikiLink ? resolveWikiLink(target) : true
          return (
            <a
              href={href}
              onClick={(e) => {
                e.preventDefault()
                onWikiLinkClick(target)
              }}
              title={exists ? `前往页面：${target}` : `未找到页面：${target}`}
              className={
                exists
                  ? 'text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] font-medium underline decoration-[var(--accent-primary-border)] hover:decoration-[var(--accent-primary)] underline-offset-[3px] transition-colors duration-150 cursor-pointer'
                  : 'text-[var(--text-muted)] hover:text-[var(--text-secondary)] underline decoration-dashed decoration-[var(--border-strong)] underline-offset-[3px] transition-colors duration-150 cursor-pointer'
              }
            >
              {children}
            </a>
          )
        }

        const isExternal = /^https?:\/\//i.test(href)
        return (
          <a
            {...props}
            href={href}
            target={isExternal ? '_blank' : undefined}
            rel={isExternal ? 'noopener noreferrer' : undefined}
            className="text-[var(--accent-primary)] hover:text-[var(--accent-primary-hover)] underline decoration-[var(--accent-primary-border)] hover:decoration-[var(--accent-primary)] underline-offset-[3px] transition-colors duration-150"
          >
            {children}
          </a>
        )
      },

      pre({ children }) {
        const child = Array.isArray(children) ? children[0] : children
        if (isValidElement<{ className?: string; children?: ReactNode }>(child)) {
          const langMatch = /language-([\w+#.-]+)/.exec(child.props.className || '')
          const language = langMatch ? langMatch[1] : ''
          const rawCode = extractNodeText(child.props.children).replace(/\n$/, '')
          return <CodeBlock language={language} code={rawCode} />
        }
        return <CodeBlock language="" code={extractNodeText(children).replace(/\n$/, '')} />
      },

      code({
        className: codeClassName,
        children,
        node: _node,
        ...props
      }: ComponentPropsWithoutRef<'code'> & ExtraProps) {
        void _node
        return (
          <code
            {...props}
            className={[
              'px-1.5 py-0.5 rounded-[5px] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-[var(--accent-primary)] text-[0.86em] font-mono',
              codeClassName || '',
            ]
              .filter(Boolean)
              .join(' ')}
          >
            {children}
          </code>
        )
      },

      table({ children, node: _node, ...props }: ComponentPropsWithoutRef<'table'> & ExtraProps) {
        void _node
        return (
          <div className="my-4 overflow-x-auto rounded-xl border border-[var(--border-default)]">
            <table {...props} className="w-full border-collapse text-sm text-left">
              {children}
            </table>
          </div>
        )
      },

      thead({ children, node: _node, ...props }: ComponentPropsWithoutRef<'thead'> & ExtraProps) {
        void _node
        return (
          <thead
            {...props}
            className="bg-[var(--surface-subtle)] text-[var(--text-secondary)] text-xs font-medium"
          >
            {children}
          </thead>
        )
      },

      th({ children, node: _node, ...props }: ComponentPropsWithoutRef<'th'> & ExtraProps) {
        void _node
        return (
          <th
            {...props}
            className="px-3.5 py-2.5 border-b border-[var(--border-default)] font-medium whitespace-nowrap"
          >
            {children}
          </th>
        )
      },

      td({ children, node: _node, ...props }: ComponentPropsWithoutRef<'td'> & ExtraProps) {
        void _node
        return (
          <td
            {...props}
            className="px-3.5 py-2.5 border-b border-[var(--border-subtle)] text-[var(--text-primary)] align-top"
          >
            {children}
          </td>
        )
      },

      tr({ children, node: _node, ...props }: ComponentPropsWithoutRef<'tr'> & ExtraProps) {
        void _node
        return (
          <tr {...props} className="last:[&>td]:border-b-0 hover:bg-[var(--surface-elevated)]/70">
            {children}
          </tr>
        )
      },
    }),
    [onWikiLinkClick, resolveWikiLink]
  )

  return (
    <div className={`prose-editorial ${className}`.trim()}>
      <ReactMarkdown
        remarkPlugins={REMARK_PLUGINS}
        rehypePlugins={REHYPE_PLUGINS}
        urlTransform={safeMarkdownUrlTransform}
        components={components}
      >
        {preparedContent}
      </ReactMarkdown>
    </div>
  )
}
