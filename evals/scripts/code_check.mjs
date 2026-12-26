#!/usr/bin/env node
/**
 * DevKnowledge 确定性代码校验器（零 LLM 成本）
 *
 * 支持三种调用方式：
 * 1. Promptfoo 自定义断言（default export）：在 promptfooconfig / tests YAML 中通过 file://../scripts/code_check.mjs 引用
 * 2. ESM 模块导入：import { checkCodeOutput } from './code_check.mjs'
 * 3. CLI / 自测模式：
 *    - node evals/scripts/code_check.mjs （或 --self-test）运行内置完整确定性自测套件
 *    - node evals/scripts/code_check.mjs --input <file|-> --lang <java|ts|tsx|js> [--require a,b] [--forbid c,d]
 *
 * 核心检查能力：
 * - 提取 LLM 输出中的 Markdown 围栏代码块并严格检查围栏成对闭合（拦截流式截断半成品）
 * - 必含符号（required_symbols）与禁用符号（forbidden_symbols，剥离注释后检查防误伤解释性注释）
 * - TS / TSX / JS 真实 AST 语法解析校验（优先复用 frontend/node_modules/typescript 编译器，带纯 JS 词法兜底）
 * - Java 词法感知大括号/圆括号/方括号平衡校验 + package/import 语句校验 + class/interface/enum/record 顶层结构校验
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..', '..');

let cachedTs = undefined;

/**
 * 动态加载仓库 frontend/node_modules 中的 TypeScript 编译器（若不存在则优雅降级到词法括号/JSX平衡器）
 */
async function loadTypeScriptCompiler() {
  if (cachedTs !== undefined) return cachedTs;
  const candidatePaths = [
    path.join(REPO_ROOT, 'frontend', 'node_modules', 'typescript', 'lib', 'typescript.js'),
    path.join(process.cwd(), 'node_modules', 'typescript', 'lib', 'typescript.js'),
  ];
  for (const candidate of candidatePaths) {
    if (fs.existsSync(candidate)) {
      const mod = await import(pathToFileURL(candidate).href);
      cachedTs = mod.default || mod;
      return cachedTs;
    }
  }
  try {
    const mod = await import('typescript');
    cachedTs = mod.default || mod;
  } catch {
    cachedTs = null;
  }
  return cachedTs;
}

/**
 * 从 Markdown 文本中提取全部围栏代码块，并检测是否存在未闭合围栏
 */
export function extractMarkdownCodeBlocks(markdownText) {
  const text = String(markdownText ?? '').replace(/\r\n/g, '\n');
  const lines = text.split('\n');
  const blocks = [];

  let inFence = false;
  let fenceMarker = '';
  let fenceLang = '';
  let fenceStartLine = 0;
  let buffer = [];

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const trimmed = line.trim();

    if (!inFence) {
      const openMatch = trimmed.match(/^(`{3,}|~{3,})([^\s`~]*).*$/);
      if (openMatch) {
        inFence = true;
        fenceMarker = openMatch[1];
        fenceLang = (openMatch[2] || '').trim().toLowerCase();
        fenceStartLine = i + 1;
        buffer = [];
      }
    } else {
      const closeChar = fenceMarker[0];
      const closeRegex = new RegExp(`^\\${closeChar}{${fenceMarker.length},}\\s*$`);
      if (closeRegex.test(trimmed)) {
        blocks.push({
          language: fenceLang,
          code: buffer.join('\n'),
          startLine: fenceStartLine,
          endLine: i + 1,
        });
        inFence = false;
        fenceMarker = '';
        fenceLang = '';
        buffer = [];
      } else {
        buffer.push(line);
      }
    }
  }

  return {
    fencesClosed: !inFence,
    unclosedFenceStartLine: inFence ? fenceStartLine : null,
    blocks,
  };
}

/**
 * 剥离 C/Java/JS/TS 风格注释（保留字符串字面量），避免注释中的“禁止使用 AsyncTask”误触发 forbidden_symbols
 */
export function stripCodeComments(code) {
  let out = '';
  let i = 0;
  const len = code.length;
  let state = 'NORMAL'; // NORMAL | SINGLE_QUOTE | DOUBLE_QUOTE | TEMPLATE | LINE_COMMENT | BLOCK_COMMENT

  while (i < len) {
    const ch = code[i];
    const next = i + 1 < len ? code[i + 1] : '';

    if (state === 'NORMAL') {
      if (ch === '/' && next === '/') {
        state = 'LINE_COMMENT';
        i += 2;
        continue;
      }
      if (ch === '/' && next === '*') {
        state = 'BLOCK_COMMENT';
        i += 2;
        continue;
      }
      if (ch === "'") {
        state = 'SINGLE_QUOTE';
        out += ch;
      } else if (ch === '"') {
        state = 'DOUBLE_QUOTE';
        out += ch;
      } else if (ch === '`') {
        state = 'TEMPLATE';
        out += ch;
      } else {
        out += ch;
      }
      i += 1;
    } else if (state === 'LINE_COMMENT') {
      if (ch === '\n') {
        out += '\n';
        state = 'NORMAL';
      }
      i += 1;
    } else if (state === 'BLOCK_COMMENT') {
      if (ch === '*' && next === '/') {
        state = 'NORMAL';
        i += 2;
      } else {
        if (ch === '\n') out += '\n';
        i += 1;
      }
    } else if (state === 'SINGLE_QUOTE') {
      out += ch;
      if (ch === '\\' && i + 1 < len) {
        out += code[i + 1];
        i += 2;
        continue;
      }
      if (ch === "'") state = 'NORMAL';
      i += 1;
    } else if (state === 'DOUBLE_QUOTE') {
      out += ch;
      if (ch === '\\' && i + 1 < len) {
        out += code[i + 1];
        i += 2;
        continue;
      }
      if (ch === '"') state = 'NORMAL';
      i += 1;
    } else if (state === 'TEMPLATE') {
      out += ch;
      if (ch === '\\' && i + 1 < len) {
        out += code[i + 1];
        i += 2;
        continue;
      }
      if (ch === '`') state = 'NORMAL';
      i += 1;
    }
  }
  return out;
}

/**
 * 词法感知括号/字符串/注释闭合扫描（Java 与无 TS 编译器兜底共用）
 */
export function checkLexicalDelimiters(code) {
  const errors = [];
  const stack = [];
  const pairs = { '{': '}', '(': ')', '[': ']' };
  const closers = new Set(['}', ')', ']']);

  let state = 'NORMAL';
  let line = 1;
  let stateStartLine = 1;

  for (let i = 0; i < code.length; i++) {
    const ch = code[i];
    const next = i + 1 < code.length ? code[i + 1] : '';

    if (ch === '\n') {
      line += 1;
      if (state === 'LINE_COMMENT') {
        state = 'NORMAL';
      } else if (state === 'SINGLE_QUOTE' || state === 'DOUBLE_QUOTE') {
        errors.push(`第 ${stateStartLine} 行存在未闭合的字符串或字符字面量`);
        state = 'NORMAL';
      }
      continue;
    }

    if (state === 'LINE_COMMENT') continue;
    if (state === 'BLOCK_COMMENT') {
      if (ch === '*' && next === '/') {
        state = 'NORMAL';
        i += 1;
      }
      continue;
    }
    if (state === 'SINGLE_QUOTE') {
      if (ch === '\\') {
        i += 1;
      } else if (ch === "'") {
        state = 'NORMAL';
      }
      continue;
    }
    if (state === 'DOUBLE_QUOTE') {
      if (ch === '\\') {
        i += 1;
      } else if (ch === '"') {
        state = 'NORMAL';
      }
      continue;
    }
    if (state === 'TEMPLATE') {
      if (ch === '\\') {
        i += 1;
      } else if (ch === '`') {
        state = 'NORMAL';
      }
      continue;
    }

    // NORMAL 状态
    if (ch === '/' && next === '/') {
      state = 'LINE_COMMENT';
      i += 1;
      continue;
    }
    if (ch === '/' && next === '*') {
      state = 'BLOCK_COMMENT';
      stateStartLine = line;
      i += 1;
      continue;
    }
    if (ch === "'") {
      state = 'SINGLE_QUOTE';
      stateStartLine = line;
      continue;
    }
    if (ch === '"') {
      state = 'DOUBLE_QUOTE';
      stateStartLine = line;
      continue;
    }
    if (ch === '`') {
      state = 'TEMPLATE';
      stateStartLine = line;
      continue;
    }

    if (pairs[ch]) {
      stack.push({ open: ch, expectedClose: pairs[ch], line });
    } else if (closers.has(ch)) {
      const top = stack.pop();
      if (!top) {
        errors.push(`第 ${line} 行出现多余的闭合符号 "${ch}"`);
      } else if (top.expectedClose !== ch) {
        errors.push(`第 ${line} 行闭合符号 "${ch}" 与第 ${top.line} 行的 "${top.open}" 不匹配（期望 "${top.expectedClose}"）`);
      }
    }
  }

  if (state === 'BLOCK_COMMENT') {
    errors.push(`第 ${stateStartLine} 行开启的块注释 /* 未闭合`);
  } else if (state === 'SINGLE_QUOTE' || state === 'DOUBLE_QUOTE' || state === 'TEMPLATE') {
    errors.push(`第 ${stateStartLine} 行开启的字符串字面量未闭合`);
  }

  while (stack.length > 0) {
    const unclosed = stack.pop();
    errors.push(`第 ${unclosed.line} 行开启的 "${unclosed.open}" 未闭合（缺少 "${unclosed.expectedClose}"）`);
  }

  return errors;
}

/**
 * 对 TS / TSX / JS 代码块执行语法解析校验
 */
export async function validateTsOrJsSyntax(code, lang = 'tsx') {
  const ts = await loadTypeScriptCompiler();
  const normalizedLang = (lang || 'tsx').toLowerCase();
  const isJsxLike = normalizedLang === 'tsx' || normalizedLang === 'jsx' || normalizedLang === 'js' || normalizedLang === 'javascript';

  if (!ts) {
    const lexErrors = checkLexicalDelimiters(code);
    return {
      parser: 'lexical-fallback',
      valid: lexErrors.length === 0,
      errors: lexErrors,
    };
  }

  const fileName = isJsxLike ? 'eval_snippet.tsx' : 'eval_snippet.ts';
  const result = ts.transpileModule(code, {
    fileName,
    reportDiagnostics: true,
    compilerOptions: {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.ESNext,
      jsx: isJsxLike ? ts.JsxEmit.ReactJSX : ts.JsxEmit.None,
    },
  });

  const diagnostics = (result.diagnostics || []).filter(
    (d) => d.category === ts.DiagnosticCategory.Error
  );

  const errors = diagnostics.map((diag) => {
    const message = ts.flattenDiagnosticMessageText(diag.messageText, ' ');
    if (diag.file && typeof diag.start === 'number') {
      const pos = diag.file.getLineAndCharacterOfPosition(diag.start);
      return `Line ${pos.line + 1}:${pos.character + 1} - TS${diag.code}: ${message}`;
    }
    return `TS${diag.code}: ${message}`;
  });

  return {
    parser: `typescript-${ts.version}`,
    valid: errors.length === 0,
    errors,
  };
}

/**
 * 对 Java 代码块执行确定性结构校验（括号平衡、package/import 语法、顶层 class/interface/enum/record 声明）
 */
export function validateJavaStructure(code) {
  const errors = checkLexicalDelimiters(code);
  const stripped = stripCodeComments(code);
  const lines = stripped.split('\n');

  for (let i = 0; i < lines.length; i++) {
    const trimmed = lines[i].trim();
    if (!trimmed) continue;

    if (trimmed.startsWith('package ')) {
      if (!/^package\s+[a-zA-Z_][\w.]*\s*;$/.test(trimmed)) {
        errors.push(`第 ${i + 1} 行 Java package 声明语法错误: "${trimmed}"`);
      }
    } else if (trimmed.startsWith('import ')) {
      if (!/^import\s+(static\s+)?[a-zA-Z_][\w.*]*\s*;$/.test(trimmed)) {
        errors.push(`第 ${i + 1} 行 Java import 声明语法错误: "${trimmed}"`);
      }
    }
  }

  const typeDeclRegex = /\b(class|interface|enum|record)\s+([A-Za-z_][A-Za-z0-9_]*)\b/;
  if (!typeDeclRegex.test(stripped)) {
    errors.push('Java 代码缺少有效的 class / interface / enum / record 类型声明');
  }

  if (!stripped.includes('{') || !stripped.includes('}')) {
    errors.push('Java 代码缺少类型或方法体大括号 { ... }');
  }

  return {
    parser: 'java-structural-validator',
    valid: errors.length === 0,
    errors,
  };
}

function matchesTargetLanguage(blockLang, expectedLang) {
  if (!expectedLang || expectedLang === 'none') return true;
  const b = (blockLang || '').toLowerCase();
  const e = expectedLang.toLowerCase();
  if (!b) return true; // 允许无语言标签的围栏块参与兜底检查
  if (e === 'java') return b === 'java';
  if (e === 'tsx') return ['tsx', 'typescript', 'ts', 'jsx', 'javascript', 'js'].includes(b);
  if (e === 'typescript' || e === 'ts') return ['ts', 'typescript', 'tsx', 'js', 'javascript'].includes(b);
  if (e === 'javascript' || e === 'js') return ['js', 'javascript', 'jsx', 'ts', 'tsx'].includes(b);
  return b === e;
}

/**
 * 综合确定性代码评估入口
 *
 * @param {string} llmOutput 模型完整 Markdown 回答
 * @param {object} expectations { language, must_compile_or_parse, required_symbols, forbidden_symbols }
 */
export async function checkCodeOutput(llmOutput, expectations = {}) {
  const {
    language = 'tsx',
    must_compile_or_parse = true,
    required_symbols = [],
    forbidden_symbols = [],
  } = expectations;

  const reasons = [];
  const extraction = extractMarkdownCodeBlocks(llmOutput);

  if (!extraction.fencesClosed) {
    reasons.push(`Markdown 代码块围栏未闭合（起始于第 ${extraction.unclosedFenceStartLine} 行，疑似输出截断）`);
  }

  if (language !== 'none' && extraction.blocks.length === 0) {
    reasons.push('未从模型输出中提取到任何 Markdown 围栏代码块');
  }

  const candidateBlocks = extraction.blocks.filter((b) => matchesTargetLanguage(b.language, language));
  const targetBlocks = candidateBlocks.length > 0 ? candidateBlocks : extraction.blocks;
  const combinedCode = targetBlocks.map((b) => b.code).join('\n\n');
  const combinedStrippedCode = stripCodeComments(combinedCode);

  const missingRequiredSymbols = [];
  for (const sym of required_symbols) {
    if (!combinedCode.includes(sym)) {
      missingRequiredSymbols.push(sym);
    }
  }
  if (missingRequiredSymbols.length > 0) {
    reasons.push(`缺少必含代码符号: ${missingRequiredSymbols.join(', ')}`);
  }

  const hitForbiddenSymbols = [];
  for (const sym of forbidden_symbols) {
    if (combinedStrippedCode.includes(sym)) {
      hitForbiddenSymbols.push(sym);
    }
  }
  if (hitForbiddenSymbols.length > 0) {
    reasons.push(`命中禁用代码符号/反模式: ${hitForbiddenSymbols.join(', ')}`);
  }

  const blockSyntaxResults = [];
  if (must_compile_or_parse && language !== 'none' && targetBlocks.length > 0) {
    const normLang = language.toLowerCase();
    for (let idx = 0; idx < targetBlocks.length; idx++) {
      const blk = targetBlocks[idx];
      let syntaxRes;
      if (normLang === 'java') {
        syntaxRes = validateJavaStructure(blk.code);
      } else if (['ts', 'typescript', 'tsx', 'js', 'javascript', 'jsx'].includes(normLang)) {
        syntaxRes = await validateTsOrJsSyntax(blk.code, blk.language || normLang);
      } else {
        const lexErrs = checkLexicalDelimiters(blk.code);
        syntaxRes = { parser: 'generic-lexical', valid: lexErrs.length === 0, errors: lexErrs };
      }
      blockSyntaxResults.push({
        blockIndex: idx,
        language: blk.language || normLang,
        ...syntaxRes,
      });
      if (!syntaxRes.valid) {
        reasons.push(
          `代码块 #${idx + 1} (${blk.language || normLang}) 语法/结构校验失败: ${syntaxRes.errors.join(' | ')}`
        );
      }
    }
  }

  const pass = reasons.length === 0;
  return {
    pass,
    score: pass ? 1.0 : 0.0,
    reason: pass
      ? `代码校验通过（共 ${targetBlocks.length} 个 ${language} 代码块，围栏闭合、符号合规、语法解析无误）`
      : reasons.join('；'),
    details: {
      fencesClosed: extraction.fencesClosed,
      extractedBlockCount: extraction.blocks.length,
      evaluatedBlockCount: targetBlocks.length,
      missingRequiredSymbols,
      hitForbiddenSymbols,
      blockSyntaxResults,
    },
  };
}

/**
 * Promptfoo 自定义断言默认导出
 */
export default async function promptfooCodeAssertion(output, context) {
  const vars = context?.vars || {};
  const expectations = vars.code_expectations || {
    language: vars.language || 'tsx',
    must_compile_or_parse: true,
    required_symbols: Array.isArray(vars.required_symbols) ? vars.required_symbols : [],
    forbidden_symbols: Array.isArray(vars.forbidden_symbols) ? vars.forbidden_symbols : [],
  };
  return checkCodeOutput(output, expectations);
}

/**
 * 内置自测套件（验证所有正例与反例拦截分支）
 */
async function runSelfTests() {
  const cases = [
    {
      name: '1. 合法 TSX React Navigation + Zustand 代码块通过语法与必含符号校验',
      expectPass: true,
      output: [
        '下面是按知识库规范实现的 TSX 示例：',
        '```tsx',
        "import { create } from 'zustand'",
        "import { NavigationContainer } from '@react-navigation/native'",
        "import { createNativeStackNavigator } from '@react-navigation/native-stack'",
        '',
        'type RootStackParamList = { Home: undefined; Profile: { userId: string } }',
        'const Stack = createNativeStackNavigator<RootStackParamList>()',
        'export const useTodoStore = create<{ todos: string[]; addTodo: (t: string) => void }>((set) => ({',
        '  todos: [],',
        '  addTodo: (t) => set((s) => ({ todos: [...s.todos, t] })),',
        '}))',
        'export function AppNavigator() {',
        '  return <NavigationContainer><Stack.Navigator initialRouteName="Home" /></NavigationContainer>',
        '}',
        '```',
      ].join('\n'),
      expectations: {
        language: 'tsx',
        must_compile_or_parse: true,
        required_symbols: ['RootStackParamList', 'createNativeStackNavigator', 'create'],
        forbidden_symbols: ['AsyncStorage'],
      },
    },
    {
      name: '2. 合法 Java ViewModel 代码（注释中提及禁用词 AsyncTask 不误报）',
      expectPass: true,
      output: [
        '```java',
        'package com.example.viewmodel;',
        'import java.util.concurrent.ExecutorService;',
        'import java.util.concurrent.Executors;',
        '// 注意：不要使用已废弃的 AsyncTask',
        'public class DashboardViewModel extends ViewModel {',
        '    private final ExecutorService executor = Executors.newFixedThreadPool(2);',
        '    @Override',
        '    protected void onCleared() {',
        '        super.onCleared();',
        '        executor.shutdown();',
        '    }',
        '}',
        '```',
      ].join('\n'),
      expectations: {
        language: 'java',
        must_compile_or_parse: true,
        required_symbols: ['ExecutorService', 'onCleared', 'shutdown'],
        forbidden_symbols: ['AsyncTask'],
      },
    },
    {
      name: '3. 拦截未闭合 Markdown 代码围栏（流式截断检测）',
      expectPass: false,
      output: '```java\npublic class BrokenViewModel extends ViewModel {\n    private int x = 1;',
      expectations: { language: 'java', must_compile_or_parse: true },
    },
    {
      name: '4. 拦截 TSX 语法错误（JSX 标签未闭合 / 箭头函数残缺）',
      expectPass: false,
      output: '```tsx\nexport function Broken() {\n  return <View><Text>Hello</View>\n}\n```',
      expectations: { language: 'tsx', must_compile_or_parse: true },
    },
    {
      name: '5. 拦截 Java 大括号失衡与禁用符号 AsyncTask 真实调用',
      expectPass: false,
      output: [
        '```java',
        'public class BadViewModel extends AsyncTask<Void, Void, Void> {',
        '    public void test() {',
        '        if (true) {',
        '    }',
        '```',
      ].join('\n'),
      expectations: {
        language: 'java',
        must_compile_or_parse: true,
        forbidden_symbols: ['AsyncTask'],
      },
    },
    {
      name: '6. 拦截缺少必含符号（如 SingleLiveEvent 漏写 AtomicBoolean）',
      expectPass: false,
      output: '```java\npublic class SingleLiveEvent<T> extends MutableLiveData<T> {}\n```',
      expectations: {
        language: 'java',
        must_compile_or_parse: true,
        required_symbols: ['SingleLiveEvent', 'AtomicBoolean', 'compareAndSet'],
      },
    },
  ];

  console.log('=== DevKnowledge code_check.mjs 确定性代码校验器自测 ===');
  let failed = 0;
  for (const tc of cases) {
    const res = await checkCodeOutput(tc.output, tc.expectations);
    const matched = res.pass === tc.expectPass;
    if (matched) {
      console.log(`  [PASS] ${tc.name} -> ${res.reason}`);
    } else {
      failed += 1;
      console.error(`  [FAIL] ${tc.name} 期望 pass=${tc.expectPass}，实际 pass=${res.pass} (${res.reason})`);
    }
  }

  if (failed > 0) {
    console.error(`[FAIL] 自测失败 ${failed}/${cases.length} 项`);
    process.exit(1);
  }
  console.log(`[PASS] 全部 ${cases.length}/${cases.length} 项确定性代码校验自测通过！`);
}

async function runCli() {
  const args = process.argv.slice(2);
  if (args.length === 0 || args.includes('--self-test')) {
    await runSelfTests();
    return;
  }

  const getArg = (flag, fallback = '') => {
    const idx = args.indexOf(flag);
    return idx >= 0 && args[idx + 1] ? args[idx + 1] : fallback;
  };

  const inputFlag = getArg('--input', '-');
  const lang = getArg('--lang', 'tsx');
  const reqSyms = getArg('--require', '')
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  const forbidSyms = getArg('--forbid', '')
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);

  const content =
    inputFlag === '-' ? fs.readFileSync(0, 'utf8') : fs.readFileSync(path.resolve(process.cwd(), inputFlag), 'utf8');

  const res = await checkCodeOutput(content, {
    language: lang,
    must_compile_or_parse: true,
    required_symbols: reqSyms,
    forbidden_symbols: forbidSyms,
  });

  console.log(JSON.stringify(res, null, 2));
  if (!res.pass) {
    process.exit(1);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  runCli();
}
