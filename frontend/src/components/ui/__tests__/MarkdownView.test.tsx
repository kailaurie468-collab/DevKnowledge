import { describe, it, expect, vi } from 'vitest'
import { render, fireEvent, screen, waitFor } from '@testing-library/react'
import {
  copyTextWithFallback,
  MarkdownView,
  preprocessLatexDelimiters,
  preprocessWikiLinks,
  safeMarkdownUrlTransform,
} from '@/components/ui/MarkdownView'

describe('MarkdownView XSS 防护与 [[wikilinks]] 渲染', () => {
  it('safeMarkdownUrlTransform 仅放行安全协议，拦截伪协议与控制字符绕过', () => {
    expect(safeMarkdownUrlTransform('https://example.com/docs')).toBe('https://example.com/docs')
    expect(safeMarkdownUrlTransform('http://localhost:8080/a')).toBe('http://localhost:8080/a')
    expect(safeMarkdownUrlTransform('mailto:test@example.com')).toBe('mailto:test@example.com')
    expect(safeMarkdownUrlTransform('#wikilink:React')).toBe('#wikilink:React')
    expect(safeMarkdownUrlTransform('/wiki?path=a.md')).toBe('/wiki?path=a.md')

    expect(safeMarkdownUrlTransform('javascript:alert(1)')).toBe('')
    expect(safeMarkdownUrlTransform('java\tscript:alert(1)')).toBe('')
    expect(safeMarkdownUrlTransform('data:text/html,<script>alert(1)</script>')).toBe('')
    expect(safeMarkdownUrlTransform('vbscript:msgbox(1)')).toBe('')
    expect(safeMarkdownUrlTransform('//evil.example.com/x')).toBe('')
  })

  it('渲染阶段彻底剥离 <script> 标签、危险 href 与内联事件', () => {
    const malicious = [
      '<script>alert("xss")</script>',
      '[危险链接](javascript:alert(1))',
      '[数据链接](data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==)',
      '[安全链接](https://devknowledge.local/guide)',
      '<img src="x" onerror="alert(1)" alt="broken" />',
    ].join('\n\n')

    const { container } = render(<MarkdownView content={malicious} />)

    expect(container.querySelector('script')).toBeNull()
    const links = Array.from(container.querySelectorAll('a'))
    for (const a of links) {
      const href = a.getAttribute('href') || ''
      expect(href.toLowerCase()).not.toMatch(/^(javascript|data|vbscript):/)
    }

    const safeLink = screen.getByRole('link', { name: '安全链接' })
    expect(safeLink).toHaveAttribute('href', 'https://devknowledge.local/guide')
    expect(safeLink).toHaveAttribute('rel', 'noopener noreferrer')

    const img = container.querySelector('img')
    if (img) {
      expect(img.getAttribute('onerror')).toBeNull()
    }
  })

  it('[[wikilinks]] 在正文中转为可点击链接，在代码块与行内代码中保持原样', () => {
    const md = [
      '请参考 [[React Hooks]] 与 [[架构设计|系统总览]]，以及缺失页面 [[不存在的页面]]。',
      '行内代码 `[[NotALink]]` 不应被替换。',
      '```ts\nconst arr = [[1, 2]]\n```',
    ].join('\n\n')

    const transformed = preprocessWikiLinks(md)
    expect(transformed).toContain('`[[NotALink]]`')
    expect(transformed).toContain('const arr = [[1, 2]]')

    const onWikiLinkClick = vi.fn()
    const resolveWikiLink = (target: string) => target !== '不存在的页面'

    render(
      <MarkdownView
        content={md}
        onWikiLinkClick={onWikiLinkClick}
        resolveWikiLink={resolveWikiLink}
      />
    )

    const hooksLink = screen.getByRole('link', { name: 'React Hooks' })
    fireEvent.click(hooksLink)
    expect(onWikiLinkClick).toHaveBeenCalledWith('React Hooks')

    const aliasLink = screen.getByRole('link', { name: '系统总览' })
    fireEvent.click(aliasLink)
    expect(onWikiLinkClick).toHaveBeenCalledWith('架构设计')

    const missingLink = screen.getByRole('link', { name: '不存在的页面' })
    expect(missingLink.className).toContain('decoration-dashed')

    expect(screen.queryByRole('link', { name: 'NotALink' })).toBeNull()
  })

  it('长代码块展示语法高亮、总行数、换行开关，并支持一键展开与收起', () => {
    const lines = Array.from(
      { length: 30 },
      (_, idx) => `const value${idx + 1}: number = ${idx + 1} // 注释 ${idx + 1}`
    )
    const md = `\`\`\`typescript\n${lines.join('\n')}\n\`\`\``

    const { container } = render(<MarkdownView content={md} />)

    expect(screen.getByText('30 行')).toBeInTheDocument()
    expect(screen.getByText('展开全部 30 行')).toBeInTheDocument()

    // 验证语法高亮着色与换行按钮交互
    const pre = container.querySelector('pre')
    expect(pre?.className).toContain('whitespace-pre')
    const wrapBtn = screen.getByRole('button', { name: '换行' })
    fireEvent.click(wrapBtn)
    expect(screen.getByRole('button', { name: '已换行' })).toBeInTheDocument()
    expect(pre?.className).toContain('whitespace-pre-wrap')

    // 点击展开与收起
    fireEvent.click(screen.getByText('展开全部 30 行'))
    expect(screen.getByText('已完整展开全部 30 行代码')).toBeInTheDocument()
    fireEvent.click(screen.getByText('收起代码块'))
    expect(screen.getByText('展开全部 30 行')).toBeInTheDocument()
  })

  it('CodeBlock 复制在非 HTTPS 剪贴板不可用时走 textarea execCommand 兜底，全部失败时给出提示', async () => {
    const originalClipboard = navigator.clipboard
    const originalExecCommand = document.execCommand

    try {
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        value: {
          writeText: vi.fn().mockRejectedValue(new Error('Insecure context')),
        },
      })
      document.execCommand = vi.fn().mockReturnValue(true)

      const ok = await copyTextWithFallback('const x = 1')
      expect(ok).toBe(true)
      expect(document.execCommand).toHaveBeenCalledWith('copy')

      // 当 execCommand 也返回 false 时，CodeBlock 按钮显式提示「复制失败」
      document.execCommand = vi.fn().mockReturnValue(false)
      render(<MarkdownView content={'```ts\nconst fail = true\n```'} />)

      fireEvent.click(screen.getByRole('button', { name: '复制' }))
      await waitFor(() => {
        expect(screen.getByText('复制失败')).toBeInTheDocument()
      })
    } finally {
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        value: originalClipboard,
      })
      document.execCommand = originalExecCommand
    }
  })

  it('正确渲染行内/块级 LaTeX 数学公式（$、$$、\\(...\\)、\\[...\\]），不误伤代码块且阻断公式注入', () => {
    const content = [
      '之所以必须做**“前缀”匹配**，是因为大模型采用因果注意力机制（Causal Attention）：第 $N$ 个 token 的 K/V 值依赖于前面第 $1 \\sim N-1$ 个 token。',
      '也可写作行内 \\(O(n \\log n)\\) 与块级：',
      '\\[\\text{HitRate} = \\frac{C_{\\text{cached}}}{C_{\\text{prompt}}}\\]',
      '代码块中的 `\\(raw\\)` 与普通文本价格 \\$100 保持原样：',
      '```bash\necho "\\(keep\\)"\n```',
      '恶意公式尝试：$\\href{javascript:alert(1)}{evil}$',
    ].join('\n\n')

    expect(preprocessLatexDelimiters('`\\(raw\\)` 与 \\(x+1\\)')).toBe('`\\(raw\\)` 与 $x+1$')

    const { container } = render(<MarkdownView content={content} />)

    // 行内与块级公式均被 KaTeX 渲染为 .katex 节点，视觉内容（排除 MathML annotation）不再裸露 $N$ 或 \sim
    const katexNodes = container.querySelectorAll('.katex')
    expect(katexNodes.length).toBeGreaterThanOrEqual(4)
    expect(container.querySelector('.katex-display')).not.toBeNull()

    const visibleClone = container.cloneNode(true) as HTMLElement
    visibleClone.querySelectorAll('.katex-mathml').forEach((el) => el.remove())
    const visibleText = visibleClone.textContent || ''
    expect(visibleText).not.toContain('$N$')
    expect(visibleText).not.toContain('\\sim')
    expect(visibleText).toContain('1∼N−1')

    // 代码块内的 \(keep\) 与行内代码 \(raw\) 保持原样不被转换成公式
    expect(visibleText).toContain('\\(raw\\)')
    expect(visibleText).toContain('echo "\\(keep\\)"')

    // KaTeX trust:false 严格阻断 \href{javascript:...} 生成可点击链接
    const anchors = Array.from(container.querySelectorAll('a'))
    for (const a of anchors) {
      expect((a.getAttribute('href') || '').toLowerCase()).not.toContain('javascript:')
    }
  })

  it('修复中文引号紧贴加粗（**“...”**）与标题 # 漏空格（###标题），且不误伤代码块内的 # 与 **', () => {
    const md = [
      '###1. 核心设计原则',
      '##\u3000全角空格标题',
      '之所以必须做**“前缀”匹配**，核心在于遵循、**“静态在前，动态在后”**原则。',
      '行内代码 `###不该变标题` 与 `**“原样保留”**` 保持不变。',
      '```python\n###注释不该加空格\nx = 2**3\n```',
    ].join('\n\n')

    const { container } = render(<MarkdownView content={md} />)

    // 标题渲染为 h3 / h2 且不裸露 ###
    const h3 = container.querySelector('h3')
    const h2 = container.querySelector('h2')
    expect(h3?.textContent).toBe('1. 核心设计原则')
    expect(h2?.textContent).toBe('全角空格标题')

    // 中文标点紧贴的加粗渲染为 <strong> 且正文不裸露 **
    const strongTexts = Array.from(container.querySelectorAll('strong')).map((el) => el.textContent)
    expect(strongTexts).toContain('“前缀”匹配')
    expect(strongTexts).toContain('“静态在前，动态在后”')

    // 代码块和行内代码原样保留
    expect(container.textContent).toContain('###不该变标题')
    expect(container.textContent).toContain('**“原样保留”**')
    expect(container.textContent).toContain('###注释不该加空格')
  })
})
