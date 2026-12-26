/**
 * 轻量零依赖多语言代码词法高亮器（纯 Token 输出，严禁拼接 HTML，天然免疫 XSS）。
 * 单次线性扫描 O(n)，无复杂回溯正则，支持跨行块注释与模板字符串。
 */

export type CodeTokenType =
  | 'plain'
  | 'comment'
  | 'string'
  | 'keyword'
  | 'type'
  | 'number'
  | 'function'
  | 'annotation'
  | 'property'

export interface CodeToken {
  type: CodeTokenType
  value: string
}

const COMMON_KEYWORDS = new Set([
  'as',
  'async',
  'await',
  'break',
  'case',
  'catch',
  'class',
  'const',
  'continue',
  'debugger',
  'default',
  'delete',
  'do',
  'else',
  'enum',
  'export',
  'extends',
  'false',
  'finally',
  'for',
  'from',
  'function',
  'if',
  'implements',
  'import',
  'in',
  'instanceof',
  'interface',
  'let',
  'new',
  'null',
  'of',
  'package',
  'private',
  'protected',
  'public',
  'readonly',
  'return',
  'static',
  'super',
  'switch',
  'this',
  'throw',
  'true',
  'try',
  'type',
  'typeof',
  'undefined',
  'var',
  'void',
  'while',
  'yield',
  // Java / Kotlin / Go / Rust 常见关键字
  'abstract',
  'boolean',
  'byte',
  'char',
  'double',
  'final',
  'float',
  'fun',
  'func',
  'go',
  'int',
  'long',
  'match',
  'mut',
  'native',
  'object',
  'override',
  'pub',
  'record',
  'sealed',
  'short',
  'struct',
  'synchronized',
  'throws',
  'trait',
  'val',
  'when',
  // Python 关键字
  'and',
  'assert',
  'def',
  'elif',
  'except',
  'global',
  'is',
  'lambda',
  'None',
  'nonlocal',
  'not',
  'or',
  'pass',
  'raise',
  'True',
  'False',
  'with',
])

const SQL_KEYWORDS = new Set([
  'select',
  'from',
  'where',
  'insert',
  'into',
  'values',
  'update',
  'set',
  'delete',
  'create',
  'alter',
  'drop',
  'table',
  'index',
  'view',
  'join',
  'left',
  'right',
  'inner',
  'outer',
  'on',
  'group',
  'by',
  'order',
  'having',
  'limit',
  'offset',
  'as',
  'and',
  'or',
  'not',
  'null',
  'is',
  'in',
  'exists',
  'between',
  'like',
  'ilike',
  'distinct',
  'union',
  'all',
  'case',
  'when',
  'then',
  'else',
  'end',
  'primary',
  'key',
  'foreign',
  'references',
  'default',
  'constraint',
  'using',
  'with',
  'returning',
  'conflict',
  'do',
  'nothing',
])

const SHELL_KEYWORDS = new Set([
  'if',
  'then',
  'else',
  'elif',
  'fi',
  'for',
  'in',
  'do',
  'done',
  'while',
  'case',
  'esac',
  'function',
  'export',
  'local',
  'return',
  'exit',
  'echo',
  'cd',
  'npm',
  'mvn',
  'git',
  'docker',
  'curl',
  'psql',
  'node',
  'python',
  'python3',
])

const BUILTIN_TYPES = new Set([
  'string',
  'number',
  'boolean',
  'any',
  'unknown',
  'never',
  'bigint',
  'symbol',
  'Promise',
  'Record',
  'Array',
  'Map',
  'Set',
  'Partial',
  'Required',
  'Readonly',
  'Omit',
  'Pick',
  'String',
  'Integer',
  'Long',
  'Double',
  'Boolean',
  'List',
  'UUID',
  'Mono',
  'Flux',
  'Optional',
  'ResponseEntity',
])

type LangFamily = 'cstyle' | 'python' | 'sql' | 'json' | 'yaml' | 'shell' | 'markup' | 'plain'

function detectLangFamily(rawLang: string): LangFamily {
  const lang = rawLang.trim().toLowerCase()
  if (!lang || lang === 'text' || lang === 'txt' || lang === 'plain') return 'plain'
  if (
    [
      'ts',
      'tsx',
      'typescript',
      'js',
      'jsx',
      'javascript',
      'ets',
      'arkts',
      'java',
      'kt',
      'kotlin',
      'go',
      'golang',
      'rs',
      'rust',
      'c',
      'cpp',
      'c++',
      'cs',
      'csharp',
      'swift',
      'css',
      'scss',
      'less',
    ].includes(lang)
  ) {
    return 'cstyle'
  }
  if (['py', 'python'].includes(lang)) return 'python'
  if (['sql', 'pgsql', 'postgres', 'postgresql', 'mysql'].includes(lang)) return 'sql'
  if (['json', 'jsonc'].includes(lang)) return 'json'
  if (['yaml', 'yml', 'toml', 'properties', 'env'].includes(lang)) return 'yaml'
  if (['sh', 'bash', 'zsh', 'shell', 'console', 'terminal'].includes(lang)) return 'shell'
  if (['html', 'xml', 'svg', 'vue'].includes(lang)) return 'markup'
  return 'cstyle'
}

function isIdentStart(ch: string): boolean {
  const c = ch.charCodeAt(0)
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c === 36
}

function isIdentPart(ch: string): boolean {
  const c = ch.charCodeAt(0)
  return isIdentStart(ch) || (c >= 48 && c <= 57)
}

function isDigit(ch: string): boolean {
  const c = ch.charCodeAt(0)
  return c >= 48 && c <= 57
}

function pushToken(target: CodeToken[], type: CodeTokenType, value: string): void {
  if (!value) return
  const prev = target[target.length - 1]
  if (prev && prev.type === type) {
    prev.value += value
  } else {
    target.push({ type, value })
  }
}

/**
 * 将代码文本按行切分为带词法类型的 Token 列表，用于安全渲染行号与语法着色。
 */
export function tokenizeCodeLines(code: string, language: string): CodeToken[][] {
  const rawLines = code.split('\n')
  const family = detectLangFamily(language)

  if (family === 'plain') {
    return rawLines.map((line) => (line ? [{ type: 'plain', value: line }] : []))
  }

  let inBlockComment = false
  let inTemplateString = false
  const result: CodeToken[][] = []

  for (const line of rawLines) {
    const tokens: CodeToken[] = []
    const len = line.length
    let i = 0

    // YAML / Properties 简单键名高亮
    if (family === 'yaml') {
      const trimmedStart = line.search(/\S/)
      if (trimmedStart !== -1 && line[trimmedStart] === '#') {
        pushToken(tokens, 'comment', line)
        result.push(tokens)
        continue
      }
      const kvMatch = line.match(/^(\s*-?\s*)([A-Za-z0-9_.-]+)(\s*[:=])(.*)$/)
      if (kvMatch) {
        if (kvMatch[1]) pushToken(tokens, 'plain', kvMatch[1])
        pushToken(tokens, 'property', kvMatch[2])
        pushToken(tokens, 'plain', kvMatch[3])
        const rest = kvMatch[4]
        if (rest) {
          const hashIdx = rest.indexOf(' #')
          const valuePart = hashIdx !== -1 ? rest.slice(0, hashIdx) : rest
          const commentPart = hashIdx !== -1 ? rest.slice(hashIdx) : ''
          const trimmedVal = valuePart.trim()
          if (/^(true|false|null|~)$/i.test(trimmedVal)) {
            pushToken(tokens, 'keyword', valuePart)
          } else if (/^-?\d+(\.\d+)?$/.test(trimmedVal)) {
            pushToken(tokens, 'number', valuePart)
          } else if (/^['"].*['"]$/.test(trimmedVal)) {
            pushToken(tokens, 'string', valuePart)
          } else {
            pushToken(tokens, 'string', valuePart)
          }
          if (commentPart) pushToken(tokens, 'comment', commentPart)
        }
        result.push(tokens)
        continue
      }
    }

    while (i < len) {
      // 跨行块注释继续
      if (inBlockComment) {
        const endIdx = line.indexOf('*/', i)
        if (endIdx === -1) {
          pushToken(tokens, 'comment', line.slice(i))
          i = len
        } else {
          pushToken(tokens, 'comment', line.slice(i, endIdx + 2))
          i = endIdx + 2
          inBlockComment = false
        }
        continue
      }

      // 跨行反引号模板字符串继续
      if (inTemplateString) {
        let j = i
        while (j < len) {
          if (line[j] === '\\' && j + 1 < len) {
            j += 2
            continue
          }
          if (line[j] === '`') {
            j++
            inTemplateString = false
            break
          }
          j++
        }
        pushToken(tokens, 'string', line.slice(i, j))
        i = j
        continue
      }

      const ch = line[i]
      const next = i + 1 < len ? line[i + 1] : ''

      // 单行注释
      if (
        (family === 'cstyle' && ch === '/' && next === '/') ||
        (family === 'sql' && ch === '-' && next === '-') ||
        ((family === 'python' || family === 'shell') && ch === '#')
      ) {
        pushToken(tokens, 'comment', line.slice(i))
        break
      }

      // 块注释开始
      if ((family === 'cstyle' || family === 'sql') && ch === '/' && next === '*') {
        const endIdx = line.indexOf('*/', i + 2)
        if (endIdx === -1) {
          pushToken(tokens, 'comment', line.slice(i))
          inBlockComment = true
          break
        } else {
          pushToken(tokens, 'comment', line.slice(i, endIdx + 2))
          i = endIdx + 2
          continue
        }
      }

      // HTML/XML 注释与标签
      if (family === 'markup' && ch === '<') {
        if (line.startsWith('<!--', i)) {
          const endIdx = line.indexOf('-->', i + 4)
          if (endIdx === -1) {
            pushToken(tokens, 'comment', line.slice(i))
            break
          }
          pushToken(tokens, 'comment', line.slice(i, endIdx + 3))
          i = endIdx + 3
          continue
        }
        const tagMatch = line.slice(i).match(/^<\/?[A-Za-z][A-Za-z0-9:_-]*/)
        if (tagMatch) {
          pushToken(tokens, 'keyword', tagMatch[0])
          i += tagMatch[0].length
          continue
        }
      }

      // 字符串（双引号 / 单引号 / 模板反引号）
      if (ch === '"' || ch === "'" || (family === 'cstyle' && ch === '`')) {
        const quote = ch
        let j = i + 1
        let closed = false
        while (j < len) {
          if (line[j] === '\\' && j + 1 < len) {
            j += 2
            continue
          }
          if (line[j] === quote) {
            j++
            closed = true
            break
          }
          j++
        }
        if (quote === '`' && !closed) {
          inTemplateString = true
        }
        // JSON 键名区分着色
        if (family === 'json' && quote === '"' && closed) {
          let look = j
          while (look < len && (line[look] === ' ' || line[look] === '\t')) look++
          if (line[look] === ':') {
            pushToken(tokens, 'property', line.slice(i, j))
            i = j
            continue
          }
        }
        pushToken(tokens, 'string', line.slice(i, j))
        i = j
        continue
      }

      // 装饰器 / 注解（@Override / @RestController / @dataclass）
      if ((family === 'cstyle' || family === 'python') && ch === '@' && next && isIdentStart(next)) {
        let j = i + 1
        while (j < len && (isIdentPart(line[j]) || line[j] === '.')) j++
        pushToken(tokens, 'annotation', line.slice(i, j))
        i = j
        continue
      }

      // 数字字面量（含小数、十六进制、下划线分隔）
      if (isDigit(ch)) {
        let j = i + 1
        while (
          j < len &&
          (isDigit(line[j]) ||
            line[j] === '.' ||
            line[j] === '_' ||
            line[j] === 'x' ||
            line[j] === 'X' ||
            (line[j] >= 'a' && line[j] <= 'f') ||
            (line[j] >= 'A' && line[j] <= 'F') ||
            line[j] === 'L' ||
            line[j] === 'n')
        ) {
          j++
        }
        pushToken(tokens, 'number', line.slice(i, j))
        i = j
        continue
      }

      // 标识符（关键字 / 类型 / 函数调用 / 普通词）
      if (isIdentStart(ch)) {
        let j = i + 1
        while (j < len && isIdentPart(line[j])) j++
        const word = line.slice(i, j)

        if (family === 'sql') {
          if (SQL_KEYWORDS.has(word.toLowerCase())) {
            pushToken(tokens, 'keyword', word)
          } else {
            pushToken(tokens, 'plain', word)
          }
        } else if (family === 'json') {
          if (word === 'true' || word === 'false' || word === 'null') {
            pushToken(tokens, 'keyword', word)
          } else {
            pushToken(tokens, 'plain', word)
          }
        } else if (family === 'shell') {
          if (SHELL_KEYWORDS.has(word)) {
            pushToken(tokens, 'keyword', word)
          } else {
            pushToken(tokens, 'plain', word)
          }
        } else {
          // 查看后方是否紧跟 '(' 判定函数调用/定义
          let look = j
          while (look < len && line[look] === ' ') look++
          const followedByParen = look < len && line[look] === '('

          if (COMMON_KEYWORDS.has(word)) {
            pushToken(tokens, 'keyword', word)
          } else if (
            BUILTIN_TYPES.has(word) ||
            (/^[A-Z][A-Za-z0-9_]*$/.test(word) && !followedByParen && word.length > 1)
          ) {
            pushToken(tokens, 'type', word)
          } else if (followedByParen) {
            pushToken(tokens, 'function', word)
          } else {
            pushToken(tokens, 'plain', word)
          }
        }
        i = j
        continue
      }

      // 其他符号与空白
      pushToken(tokens, 'plain', ch)
      i++
    }

    result.push(tokens)
  }

  return result
}
