export type SandpackTemplate = 'react-ts' | 'vanilla-ts' | 'static'

export type VerifyLanguage =
  | 'java'
  | 'android'
  | 'typescript'
  | 'tsx'
  | 'javascript'
  | 'react-native'

export interface ExtractedCodeBlock {
  index: number
  /** 归一化后的小写语言标识（如 tsx、typescript、java、html、css） */
  language: string
  /** 原始 fence info 字符串（排除语言名后的附加属性，如 App.tsx） */
  meta: string
  /** 推断出的文件名（如有） */
  filename?: string
  /** 代码正文（不含围栏行） */
  code: string
  /** 围栏是否正常闭合 */
  closed: boolean
  /** 若可由后端 /api/demos/verify 校验，则为规范语言名 */
  verifyLanguage?: VerifyLanguage
  /** 是否属于前端 Sandpack 可运行代码块（react-ts / vanilla-ts / static） */
  sandpackCandidate: boolean
}

export interface SandpackConfig {
  template: SandpackTemplate
  files: Record<string, string>
  activeFile: string
  entryLanguage: string
  /** 参与本次预览的代码块索引集合 */
  sourceBlockIndices: number[]
}

export interface RepairDiagnosticItem {
  source: 'sandpack' | 'verify'
  message: string
  file?: string
  line?: number
  column?: number
  code?: string
  severity?: string
}

export const MAX_AUTO_REPAIR_ROUNDS = 2

const LANG_ALIAS_MAP: Record<string, string> = {
  ts: 'typescript',
  typescript: 'typescript',
  mts: 'typescript',
  cts: 'typescript',
  tsx: 'tsx',
  'typescript-react': 'tsx',
  js: 'javascript',
  javascript: 'javascript',
  mjs: 'javascript',
  cjs: 'javascript',
  jsx: 'jsx',
  'javascript-react': 'jsx',
  html: 'html',
  htm: 'html',
  css: 'css',
  java: 'java',
  android: 'android',
  'react-native': 'react-native',
  reactnative: 'react-native',
  rn: 'react-native',
}

const FILENAME_EXT_PATTERN = /^[A-Za-z0-9_./-]+\.(tsx|ts|jsx|js|mjs|css|html|htm|java|kt|xml)$/i

/** 规范化代码块语言标签 */
export function normalizeCodeLanguage(raw: string): string {
  const cleaned = raw.trim().toLowerCase()
  if (!cleaned) return ''
  return LANG_ALIAS_MAP[cleaned] || cleaned
}

function isReactNativeCode(lang: string, code: string): boolean {
  if (lang === 'react-native') return true
  return /from\s+['"]react-native['"]|require\(\s*['"]react-native['"]\s*\)/.test(code)
}

function isAndroidJavaCode(lang: string, code: string): boolean {
  if (lang === 'android') return true
  if (lang !== 'java') return false
  return /\bimport\s+(?:android|androidx)\./.test(code)
}

function hasReactSyntax(code: string): boolean {
  if (/from\s+['"]react['"]|from\s+['"]react-dom(?:\/client)?['"]|require\(\s*['"]react['"]\s*\)/.test(code)) {
    return true
  }
  if (/\bReact\.(?:FC|FunctionComponent|Component|createElement|useState|useEffect|useMemo|useCallback|useRef)\b/.test(code)) {
    return true
  }
  // 匹配常见的 JSX 返回或标签语法（避免误判 TS 泛型 <T>）
  return /return\s*\(\s*<[A-Za-z]|return\s+<[A-Za-z]|<\/[A-Za-z][A-Za-z0-9.]*>|\bclassName\s*=/.test(code)
}

function inferFilenameFromMeta(meta: string, code: string): string | undefined {
  if (meta) {
    const attrMatch = meta.match(/(?:filename|file|title)\s*=\s*["']?([^"'\s]+)["']?/i)
    if (attrMatch && FILENAME_EXT_PATTERN.test(attrMatch[1])) {
      return attrMatch[1].replace(/^\/+/, '')
    }
    const token = meta.split(/\s+/)[0]?.replace(/^["'`]|["'`]$/g, '')
    if (token && FILENAME_EXT_PATTERN.test(token)) {
      return token.replace(/^\/+/, '')
    }
  }
  // 兼容首行注释标注文件路径（如 // App.tsx 或 /* styles.css */）
  const firstLine = code.split(/\r?\n/, 1)[0]?.trim() || ''
  const commentMatch = firstLine.match(
    /^(?:\/\/|\/\*|<!--)\s*([A-Za-z0-9_./-]+\.(?:tsx|ts|jsx|js|css|html|htm|java))\s*(?:\*\/|-->)?$/i
  )
  if (commentMatch) {
    return commentMatch[1].replace(/^\/+/, '')
  }
  return undefined
}

/** 识别可供后端 /api/demos/verify 静态校验的规范语言 */
export function detectVerifyLanguage(language: string, code: string): VerifyLanguage | undefined {
  const norm = normalizeCodeLanguage(language)
  if (!code.trim()) return undefined

  if (norm === 'android' || isAndroidJavaCode(norm, code)) {
    return 'android'
  }
  if (norm === 'java') {
    return 'java'
  }
  if (norm === 'react-native' || (['tsx', 'jsx', 'typescript', 'javascript'].includes(norm) && isReactNativeCode(norm, code))) {
    return 'react-native'
  }
  if (norm === 'tsx' || norm === 'jsx') {
    return 'tsx'
  }
  if (norm === 'typescript') {
    return hasReactSyntax(code) ? 'tsx' : 'typescript'
  }
  if (norm === 'javascript') {
    return hasReactSyntax(code) ? 'tsx' : 'javascript'
  }
  return undefined
}

function isSandpackCandidate(language: string, code: string): boolean {
  const norm = normalizeCodeLanguage(language)
  if (!code.trim()) return false
  if (isReactNativeCode(norm, code)) return false
  return ['tsx', 'jsx', 'typescript', 'javascript', 'html', 'css'].includes(norm)
}

/**
 * 从 Markdown 文本中稳健提取全部围栏代码块（支持反引号与波浪线、可变围栏长度、CRLF/LF）。
 */
export function extractCodeBlocks(markdown: string): ExtractedCodeBlock[] {
  if (!markdown) return []
  const lines = markdown.split(/\r?\n/)
  const blocks: ExtractedCodeBlock[] = []

  let inFence = false
  let fenceChar = ''
  let fenceLen = 0
  let rawLang = ''
  let meta = ''
  let buffer: string[] = []

  const flush = (closed: boolean) => {
    const code = buffer.join('\n').replace(/\n+$/, '')
    const language = normalizeCodeLanguage(rawLang)
    const verifyLanguage = detectVerifyLanguage(language, code)
    const filename = inferFilenameFromMeta(meta, code)
    if (code.trim()) {
      blocks.push({
        index: blocks.length,
        language,
        meta,
        ...(filename ? { filename } : {}),
        code,
        closed,
        ...(verifyLanguage ? { verifyLanguage } : {}),
        sandpackCandidate: isSandpackCandidate(language, code),
      })
    }
    inFence = false
    fenceChar = ''
    fenceLen = 0
    rawLang = ''
    meta = ''
    buffer = []
  }

  for (const line of lines) {
    if (!inFence) {
      const openMatch = line.match(/^\s*(`{3,}|~{3,})\s*([^\s`~]*)(.*)$/)
      if (openMatch) {
        inFence = true
        fenceChar = openMatch[1][0]
        fenceLen = openMatch[1].length
        rawLang = openMatch[2] || ''
        meta = (openMatch[3] || '').trim()
        buffer = []
      }
    } else {
      const closeRegex = new RegExp(`^\\s*${fenceChar}{${fenceLen},}\\s*$`)
      if (closeRegex.test(line)) {
        flush(true)
      } else {
        buffer.push(line)
      }
    }
  }

  if (inFence) {
    flush(false)
  }

  return blocks
}

function hasDefaultExport(code: string): boolean {
  return /\bexport\s+default\b/.test(code)
}

function findPrimaryComponentName(code: string): string | null {
  // 优先匹配已导出的大写组件名
  const exportedFn = code.match(/\bexport\s+(?:async\s+)?function\s+([A-Z][A-Za-z0-9_]*)\b/)
  if (exportedFn) return exportedFn[1]
  const exportedConst = code.match(/\bexport\s+const\s+([A-Z][A-Za-z0-9_]*)\s*(?::[^=]+)?=/)
  if (exportedConst) return exportedConst[1]
  const exportedClass = code.match(/\bexport\s+class\s+([A-Z][A-Za-z0-9_]*)\b/)
  if (exportedClass) return exportedClass[1]

  // 退而匹配模块顶层未导出的大写组件函数/常量/类
  const topFn = code.match(/^(?:async\s+)?function\s+([A-Z][A-Za-z0-9_]*)\b/m)
  if (topFn) return topFn[1]
  const topConst = code.match(/^const\s+([A-Z][A-Za-z0-9_]*)\s*(?::[^=]+)?=\s*(?:\([^)]*\)|[A-Za-z_]\w*)\s*(?::[^=]+)?=>/m)
  if (topConst) return topConst[1]
  const topClass = code.match(/^class\s+([A-Z][A-Za-z0-9_]*)\s+extends\s+/m)
  if (topClass) return topClass[1]

  return null
}

/**
 * 为未带 export default 的 React 代码块补全最小可运行入口壳文件，
 * 有 export default 时原样保留以保证诊断行号 1:1 对应。
 */
export function ensureReactEntry(code: string): string {
  const trimmed = code.trim()
  if (!trimmed) {
    return `export default function App() {\n  return <div style={{ padding: 16 }}>暂无可预览代码</div>\n}\n`
  }
  if (hasDefaultExport(trimmed)) {
    return `${trimmed}\n`
  }

  const componentName = findPrimaryComponentName(trimmed)
  if (componentName) {
    return `${trimmed}\n\nexport default ${componentName}\n`
  }

  // 纯 JSX 片段直接包裹为 App 组件
  if (/^<[A-Za-z]/.test(trimmed)) {
    return `export default function App() {\n  return (\n${trimmed}\n  )\n}\n`
  }

  // 纯 Hook / 工具函数：保留原实现并附加安全预览壳，避免入口报错
  const escapedSnippet = trimmed
    .replace(/\\/g, '\\\\')
    .replace(/`/g, '\\`')
    .replace(/\$\{/g, '\\${')
  return `${trimmed}\n\nexport default function App() {\n  return (\n    <div style={{ padding: 20, fontFamily: 'system-ui, sans-serif', lineHeight: 1.6 }}>\n      <h3 style={{ margin: '0 0 8px' }}>已加载代码模块</h3>\n      <p style={{ margin: '0 0 12px', color: '#666', fontSize: 13 }}>\n        当前代码未导出默认 React 组件，可在编辑器中新增 export default function App() 进行交互预览。\n      </p>\n      <pre style={{ background: '#f5f5f4', padding: 12, borderRadius: 8, overflow: 'auto', fontSize: 12 }}>{\`${escapedSnippet}\`}</pre>\n    </div>\n  )\n}\n`
}

function buildStaticHtml(htmlCode: string | null, hasStylesCss: boolean): string {
  if (!htmlCode) {
    return `<!doctype html>
<html lang="zh-CN">
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
    <title>静态样式预览</title>
    ${hasStylesCss ? '<link rel="stylesheet" href="./styles.css" />' : ''}
  </head>
  <body>
    <main class="preview-shell">
      <h1>样式预览画布</h1>
      <p>已加载 CSS 样式表，可在左侧编辑器中调整 HTML 结构或样式变量。</p>
      <button type="button">示例按钮</button>
    </main>
  </body>
</html>
`
  }

  const trimmed = htmlCode.trim()
  const hasDocType = /<!doctype\s+html/i.test(trimmed) || /<html[\s>]/i.test(trimmed)
  if (!hasDocType) {
    return `<!doctype html>
<html lang="zh-CN">
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
    <title>实时预览</title>
    ${hasStylesCss ? '<link rel="stylesheet" href="./styles.css" />' : ''}
  </head>
  <body>
${trimmed}
  </body>
</html>
`
  }

  if (hasStylesCss && !/href=["'](?:\.\/|\/)?styles\.css["']/i.test(trimmed)) {
    if (/<\/head>/i.test(trimmed)) {
      return trimmed.replace(/<\/head>/i, '  <link rel="stylesheet" href="./styles.css" />\n</head>')
    }
    return `<link rel="stylesheet" href="./styles.css" />\n${trimmed}`
  }

  return trimmed
}

function normalizePath(filename: string): string {
  const cleaned = filename.replace(/^\.?\//, '').trim()
  return `/${cleaned}`
}

/**
 * 将提取出的代码块自动映射为 Sandpack 预览配置（react-ts / vanilla-ts / static）。
 * 若不存在前端可运行代码块则返回 null。
 */
export function buildSandpackConfig(blocks: ExtractedCodeBlock[]): SandpackConfig | null {
  const candidates = blocks.filter((b) => b.sandpackCandidate)
  if (candidates.length === 0) return null

  const cssBlocks = candidates.filter((b) => b.language === 'css')
  const htmlBlocks = candidates.filter((b) => b.language === 'html')
  const reactBlocks = candidates.filter(
    (b) => b.language === 'tsx' || b.language === 'jsx' || ((b.language === 'typescript' || b.language === 'javascript') && hasReactSyntax(b.code))
  )
  const scriptBlocks = candidates.filter(
    (b) => (b.language === 'typescript' || b.language === 'javascript') && !reactBlocks.includes(b)
  )

  const combinedCss = cssBlocks.map((b) => b.code.trim()).filter(Boolean).join('\n\n')
  const sourceBlockIndices: number[] = []

  // 1. 优先识别 react-ts 模板
  if (reactBlocks.length > 0) {
    // 优先选带 export default 或含组件定义的代码块作为入口
    const sortedReact = [...reactBlocks].sort((a, b) => {
      const aDefault = hasDefaultExport(a.code) ? 2 : findPrimaryComponentName(a.code) ? 1 : 0
      const bDefault = hasDefaultExport(b.code) ? 2 : findPrimaryComponentName(b.code) ? 1 : 0
      if (aDefault !== bDefault) return bDefault - aDefault
      return b.code.length - a.code.length
    })
    const entryBlock = sortedReact[0]
    const files: Record<string, string> = {}

    let entryCode = ensureReactEntry(entryBlock.code)
    if (combinedCss && !/['"]\.\/styles\.css['"]/.test(entryCode)) {
      entryCode = `import './styles.css'\n${entryCode}`
    }
    files['/App.tsx'] = entryCode
    sourceBlockIndices.push(entryBlock.index)

    // 挂载带显式文件名的辅助模块与 CSS
    for (const block of reactBlocks) {
      if (block.index === entryBlock.index) continue
      if (block.filename && !/\/?App\.tsx$/i.test(block.filename)) {
        files[normalizePath(block.filename)] = `${block.code.trim()}\n`
        sourceBlockIndices.push(block.index)
      }
    }
    for (const block of scriptBlocks) {
      if (block.filename) {
        files[normalizePath(block.filename)] = `${block.code.trim()}\n`
        sourceBlockIndices.push(block.index)
      }
    }
    if (combinedCss) {
      files['/styles.css'] = `${combinedCss}\n`
      cssBlocks.forEach((b) => sourceBlockIndices.push(b.index))
    }

    return {
      template: 'react-ts',
      files,
      activeFile: '/App.tsx',
      entryLanguage: entryBlock.language,
      sourceBlockIndices,
    }
  }

  // 2. 存在 HTML 或纯 CSS 时使用 static 模板
  if (htmlBlocks.length > 0 || (cssBlocks.length > 0 && scriptBlocks.length === 0)) {
    const htmlBlock = htmlBlocks[0] || null
    const files: Record<string, string> = {
      '/index.html': buildStaticHtml(htmlBlock?.code || null, Boolean(combinedCss)),
    }
    if (htmlBlock) sourceBlockIndices.push(htmlBlock.index)
    if (combinedCss) {
      files['/styles.css'] = `${combinedCss}\n`
      cssBlocks.forEach((b) => sourceBlockIndices.push(b.index))
    }
    return {
      template: 'static',
      files,
      activeFile: htmlBlock ? '/index.html' : '/styles.css',
      entryLanguage: htmlBlock ? 'html' : 'css',
      sourceBlockIndices,
    }
  }

  // 3. 其余 TS / JS 使用 vanilla-ts 模板
  if (scriptBlocks.length > 0) {
    const primary = [...scriptBlocks].sort((a, b) => b.code.length - a.code.length)[0]
    let entryCode = `${primary.code.trim()}\n`
    if (combinedCss && !/['"]\.\/styles\.css['"]/.test(entryCode)) {
      entryCode = `import './styles.css'\n${entryCode}`
    }
    const files: Record<string, string> = {
      '/index.ts': entryCode,
    }
    sourceBlockIndices.push(primary.index)

    for (const block of scriptBlocks) {
      if (block.index === primary.index) continue
      if (block.filename && !/\/?index\.(?:ts|js)$/i.test(block.filename)) {
        files[normalizePath(block.filename)] = `${block.code.trim()}\n`
        sourceBlockIndices.push(block.index)
      }
    }
    if (combinedCss) {
      files['/styles.css'] = `${combinedCss}\n`
      cssBlocks.forEach((b) => sourceBlockIndices.push(b.index))
    }

    return {
      template: 'vanilla-ts',
      files,
      activeFile: '/index.ts',
      entryLanguage: primary.language,
      sourceBlockIndices,
    }
  }

  return null
}

/** 快捷方法：直接从 Markdown 构建 Sandpack 配置 */
export function buildSandpackFromMarkdown(markdown: string): SandpackConfig | null {
  return buildSandpackConfig(extractCodeBlocks(markdown))
}

/** 获取全部支持后端 /api/demos/verify 校验的代码块 */
export function getVerifiableBlocks(blocks: ExtractedCodeBlock[]): ExtractedCodeBlock[] {
  return blocks.filter((b) => Boolean(b.verifyLanguage))
}

/** 挑选首选待校验代码块（优先闭合代码块且体量最完整者） */
export function pickPrimaryVerifiableBlock(
  blocks: ExtractedCodeBlock[]
): ExtractedCodeBlock | null {
  const verifiable = getVerifiableBlocks(blocks)
  if (verifiable.length === 0) return null
  return [...verifiable].sort((a, b) => {
    if (a.closed !== b.closed) return a.closed ? -1 : 1
    return b.code.length - a.code.length
  })[0]
}

/**
 * 格式化自动修复诊断提示词（携报错来源、行号与当前代码片段，供 Agent 在 repairRound <= 2 内定点修复）
 */
export function buildAutoRepairPrompt(options: {
  language: string
  diagnostics: RepairDiagnosticItem[]
  code: string
  nextRound: number
  originalPrompt?: string
}): string {
  const { language, diagnostics, code, nextRound, originalPrompt } = options
  const diagLines = diagnostics
    .slice(0, 12)
    .map((d, idx) => {
      const loc = [
        d.file || '',
        d.line !== undefined ? `第 ${d.line} 行` : '',
        d.column !== undefined ? `第 ${d.column} 列` : '',
        d.code ? `[${d.code}]` : '',
      ]
        .filter(Boolean)
        .join(' ')
      const sourceLabel = d.source === 'sandpack' ? 'Sandpack 预览报错' : '编译校验报错'
      return `${idx + 1}. (${sourceLabel}${loc ? ` · ${loc}` : ''}) ${d.message}`
    })
    .join('\n')

  const fenceLang = language || 'text'
  const truncatedCode = code.length > 12000 ? `${code.slice(0, 12000)}\n// ...（已截断过长尾段）` : code

  return [
    `请根据以下报错诊断修复上一版代码（自动修复第 ${nextRound}/${MAX_AUTO_REPAIR_ROUNDS} 轮）。`,
    originalPrompt?.trim() ? `原始需求：${originalPrompt.trim()}` : '',
    '',
    '报错诊断：',
    diagLines || '未提供详细报错行，请检查语法与类型兼容性。',
    '',
    '当前待修复代码：',
    `\`\`\`${fenceLang}`,
    truncatedCode.trim(),
    '```',
    '',
    '请仅修复上述报错并输出完整可运行的修复后代码块（保持原有功能与说明简洁）。',
  ]
    .filter((line, idx, arr) => !(line === '' && arr[idx - 1] === ''))
    .join('\n')
}
