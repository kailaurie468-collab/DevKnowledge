import { describe, it, expect, vi } from 'vitest'
import { render, fireEvent, screen } from '@testing-library/react'
import {
  MarkdownView,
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
})
