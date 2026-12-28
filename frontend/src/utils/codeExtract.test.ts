import { describe, expect, it } from 'vitest'
import {
  MAX_AUTO_REPAIR_ROUNDS,
  buildAutoRepairPrompt,
  buildSandpackConfig,
  buildSandpackFromMarkdown,
  detectVerifyLanguage,
  ensureReactEntry,
  extractCodeBlocks,
  pickPrimaryVerifiableBlock,
} from '@/utils/codeExtract'

describe('codeExtract 代码提取、模板映射与验证语言识别', () => {
  it('提取多种围栏代码块并正确映射 react-ts / vanilla-ts / static / java / android / react-native', () => {
    const md = [
      '先看一个 React 组件：',
      '```tsx App.tsx',
      'export function Counter() {',
      '  return <button>Click</button>',
      '}',
      '```',
      '',
      '再看样式：',
      '```css',
      '.btn { color: red; }',
      '```',
      '',
      '以及后端 Java 服务：',
      '```java DemoController.java',
      'public class DemoController {',
      '  public String ping() { return "pong"; }',
      '}',
      '```',
    ].join('\n')

    const blocks = extractCodeBlocks(md)
    expect(blocks).toHaveLength(3)
    expect(blocks[0]).toMatchObject({
      language: 'tsx',
      filename: 'App.tsx',
      closed: true,
      verifyLanguage: 'tsx',
      sandpackCandidate: true,
    })
    expect(blocks[1]).toMatchObject({
      language: 'css',
      sandpackCandidate: true,
    })
    expect(blocks[2]).toMatchObject({
      language: 'java',
      filename: 'DemoController.java',
      verifyLanguage: 'java',
      sandpackCandidate: false,
    })

    const sandpack = buildSandpackConfig(blocks)
    expect(sandpack).not.toBeNull()
    expect(sandpack?.template).toBe('react-ts')
    expect(sandpack?.activeFile).toBe('/App.tsx')
    expect(sandpack?.files['/App.tsx']).toContain('export default Counter')
    expect(sandpack?.files['/App.tsx']).toContain("import './styles.css'")
    expect(sandpack?.files['/styles.css']).toContain('.btn { color: red; }')
  })

  it('对未带 export default 的 React 代码安全包装，已有 export default 时原样保留', () => {
    const withDefault = 'export default function Demo() {\n  return <div>ok</div>\n}'
    expect(ensureReactEntry(withDefault)).toBe(`${withDefault}\n`)

    const hookOnly = 'export function useFlag() { return true }'
    const wrappedHook = ensureReactEntry(hookOnly)
    expect(wrappedHook).toContain('export function useFlag()')
    expect(wrappedHook).toContain('export default function App()')

    const bareJsx = '<section><h1>Hi</h1></section>'
    expect(ensureReactEntry(bareJsx)).toContain('export default function App()')
  })

  it('正确识别 vanilla-ts 与 static 模板，以及 android / react-native 校验语言', () => {
    const tsMd = ['```ts', 'const msg: string = "hello"', 'console.log(msg)', '```'].join('\n')
    const tsConfig = buildSandpackFromMarkdown(tsMd)
    expect(tsConfig?.template).toBe('vanilla-ts')
    expect(tsConfig?.activeFile).toBe('/index.ts')

    const htmlMd = [
      '```html',
      '<div class="card">Hello</div>',
      '```',
      '```css',
      '.card { padding: 12px; }',
      '```',
    ].join('\n')
    const staticConfig = buildSandpackFromMarkdown(htmlMd)
    expect(staticConfig?.template).toBe('static')
    expect(staticConfig?.files['/index.html']).toContain('styles.css')
    expect(staticConfig?.files['/styles.css']).toContain('.card')

    expect(
      detectVerifyLanguage('java', 'import androidx.lifecycle.ViewModel;\npublic class Vm extends ViewModel {}')
    ).toBe('android')
    expect(
      detectVerifyLanguage('tsx', "import { View, Text } from 'react-native'\nexport default () => <View><Text>Hi</Text></View>")
    ).toBe('react-native')

    // React Native 代码块不应误入浏览器 Sandpack DOM 预览，但可交由后端校验
    const rnBlocks = extractCodeBlocks(
      "```tsx\nimport { View } from 'react-native'\nexport default function Screen() { return <View /> }\n```"
    )
    expect(rnBlocks[0].sandpackCandidate).toBe(false)
    expect(rnBlocks[0].verifyLanguage).toBe('react-native')
    expect(pickPrimaryVerifiableBlock(rnBlocks)?.verifyLanguage).toBe('react-native')
  })

  it('纯 Java 回答不触发 Sandpack，但支持提取主校验块与生成修复提示词', () => {
    const javaMd = '```java\npublic class A { public int f() { return "oops"; } }\n```'
    const blocks = extractCodeBlocks(javaMd)
    expect(buildSandpackConfig(blocks)).toBeNull()
    expect(pickPrimaryVerifiableBlock(blocks)?.verifyLanguage).toBe('java')

    const prompt = buildAutoRepairPrompt({
      language: 'java',
      code: blocks[0].code,
      nextRound: 1,
      originalPrompt: '写一个返回整数的方法',
      diagnostics: [
        {
          source: 'verify',
          file: 'A.java',
          line: 1,
          column: 41,
          code: 'incompatible types',
          message: 'String cannot be converted to int',
        },
      ],
    })
    expect(prompt).toContain(`第 1/${MAX_AUTO_REPAIR_ROUNDS} 轮`)
    expect(prompt).toContain('第 1 行')
    expect(prompt).toContain('String cannot be converted to int')
    expect(prompt).toContain('写一个返回整数的方法')
  })

  it('兼容波浪线围栏、CRLF 与未闭合代码块', () => {
    const md = '~~~js\r\nconsole.log(1)\r\n~~~\r\n\r\n```ts\r\nconst x: number = 2'
    const blocks = extractCodeBlocks(md)
    expect(blocks).toHaveLength(2)
    expect(blocks[0]).toMatchObject({ language: 'javascript', closed: true })
    expect(blocks[1]).toMatchObject({ language: 'typescript', closed: false })
  })
})
