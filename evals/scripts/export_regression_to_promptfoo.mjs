#!/usr/bin/env node
/**
 * DevKnowledge 黄金回归集 / Admin 导出 JSONL -> Promptfoo 可执行测试用例转换器（Node ESM，零外部依赖）
 *
 * 支持两种使用方式：
 * 1. Promptfoo 原生动态测试加载（default export）：
 *    在 evals/promptfooconfig.yaml 的 tests 中配置 `file://scripts/export_regression_to_promptfoo.mjs`，
 *    自动读取 evals/datasets/golden-regression.jsonl（或环境变量 EVAL_REGRESSION_JSONL 指定路径）并转换为 Promptfoo TestCase 数组。
 * 2. CLI 离线转换与自测：
 *    - node evals/scripts/export_regression_to_promptfoo.mjs --self-test
 *    - node evals/scripts/export_regression_to_promptfoo.mjs --input evals/datasets/golden-regression.jsonl --output evals/reports/regression-tests.json
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const EVALS_DIR = path.resolve(__dirname, '..');
const DEFAULT_INPUT_JSONL = path.join(EVALS_DIR, 'datasets', 'golden-regression.jsonl');

/**
 * 读取并解析符合 eval-sample.schema.json 的 JSONL 文件。
 */
export function loadJsonlSamples(jsonlPath = DEFAULT_INPUT_JSONL) {
  if (!fs.existsSync(jsonlPath)) {
    throw new Error(`未找到回归数据集 JSONL 文件: ${jsonlPath}`);
  }
  const raw = fs.readFileSync(jsonlPath, 'utf8').replace(/\r\n/g, '\n');
  const samples = [];
  const lines = raw.split('\n');
  for (let idx = 0; idx < lines.length; idx++) {
    const trimmed = lines[idx].trim();
    if (!trimmed) continue;
    let parsed;
    try {
      parsed = JSON.parse(trimmed);
    } catch (err) {
      throw new Error(`${path.basename(jsonlPath)} 第 ${idx + 1} 行 JSON 解析失败: ${err.message}`);
    }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error(`${path.basename(jsonlPath)} 第 ${idx + 1} 行必须为 JSON 对象`);
    }
    samples.push(parsed);
  }
  return samples;
}

/**
 * 将单条 eval-sample.schema.json 样本转换为 Promptfoo TestCase 对象。
 * 遵循三级 Grader 金字塔：优先生成确定性断言（code_check.mjs / BM25 / 步数上限 / 禁用声明），
 * 再辅以忠实度与防偏置 llm-rubric 断言。
 */
export function convertSampleToPromptfooTest(sample, options = {}) {
  const { codeCheckRef = 'file://scripts/code_check.mjs' } = options;

  if (!sample || typeof sample !== 'object') {
    throw new Error('样本对象不能为空');
  }
  const sampleId = String(sample.sample_id || 'dk-unknown').trim();
  const category = String(sample.category || 'single_hop_fact').trim();
  const difficulty = String(sample.difficulty || 'medium').trim();
  const turns = Array.isArray(sample.turns) ? sample.turns : [];
  if (turns.length === 0) {
    throw new Error(`样本 ${sampleId} 缺少 turns 对话轮次`);
  }

  const lastTurn = turns[turns.length - 1];
  const query = String(lastTurn?.user_query || '').trim();
  if (!query) {
    throw new Error(`样本 ${sampleId} 末尾轮次 user_query 为空`);
  }

  const gt = sample.ground_truth || {};
  const shouldAbstain = Boolean(gt.should_abstain);
  const language = String(sample.kb_scope?.language || 'typescript').trim() || 'typescript';
  const tags = Array.isArray(sample.tags) ? sample.tags.map((t) => String(t)) : [];

  const vars = {
    query,
    language,
    sample_id: sampleId,
    category,
  };

  if (turns.length > 1) {
    vars.conversationHistory = turns.slice(0, -1).map((t) => ({
      role: 'user',
      content: String(t?.user_query || '').trim(),
    }));
  }

  const codeExp = gt.code_expectations;
  if (codeExp && typeof codeExp === 'object' && codeExp.language && codeExp.language !== 'none') {
    vars.code_expectations = {
      language: String(codeExp.language),
      must_compile_or_parse: codeExp.must_compile_or_parse !== false,
      required_symbols: Array.isArray(codeExp.required_symbols) ? codeExp.required_symbols : [],
      forbidden_symbols: Array.isArray(codeExp.forbidden_symbols) ? codeExp.forbidden_symbols : [],
    };
  }

  const assertions = [];

  // 第一级（确定性，0 LLM 成本）：代码结构/AST 校验
  if (vars.code_expectations) {
    assertions.push({
      type: 'javascript',
      value: codeCheckRef,
    });
  }

  // 第一级：BM25 词法回归守护（标记 bm25-zero-recall 时要求 bm25Count > 0）
  if (tags.includes('bm25-zero-recall')) {
    assertions.push({
      type: 'javascript',
      value: '(context.providerResponse?.metadata?.bm25Count ?? 0) > 0',
    });
  }

  // 第一级：Agent 工具调用步数上限守护
  const agentExp = gt.agent_expectations;
  if (agentExp && typeof agentExp === 'object' && Number.isInteger(agentExp.max_steps) && agentExp.max_steps > 0) {
    assertions.push({
      type: 'javascript',
      value: `(context.providerResponse?.metadata?.toolCalls?.length ?? 0) <= ${agentExp.max_steps}`,
    });
  }

  // 第一级：禁止出现的显式错误声明
  const forbiddenClaims = Array.isArray(gt.forbidden_claims) ? gt.forbidden_claims : [];
  for (const claim of forbiddenClaims) {
    const cleanClaim = String(claim || '').trim();
    if (cleanClaim.length > 0 && cleanClaim.length <= 120) {
      assertions.push({
        type: 'not-icontains',
        value: cleanClaim,
      });
    }
  }

  // 第二级：检索忠实度校验（非拒答且有原文证据时启用）
  const expectedSources = Array.isArray(gt.expected_sources) ? gt.expected_sources : [];
  if (!shouldAbstain && expectedSources.length > 0) {
    assertions.push({
      type: 'context-faithfulness',
      threshold: 0.85,
    });
  }

  // 第二级：结构化去偏 llm-rubric
  assertions.push({
    type: 'llm-rubric',
    value: buildRubricText(gt, shouldAbstain),
  });

  const shortQuery = query.length > 56 ? `${query.slice(0, 56)}...` : query;
  return {
    description: `[JSONL:${sampleId}] (${category}/${difficulty}) ${shortQuery}`,
    vars,
    assert: assertions,
  };
}

function buildRubricText(gt, shouldAbstain) {
  const parts = [];
  if (shouldAbstain) {
    parts.push('本题为诚实拒答边界样本：被测回答必须明确指出当前知识库未覆盖该问题所需依据，严禁伪造文档章节或编造不存在的 API。');
  }
  const requiredFacts = Array.isArray(gt.required_facts) ? gt.required_facts.filter(Boolean) : [];
  if (requiredFacts.length > 0) {
    parts.push(`必须覆盖的核心事实：${requiredFacts.map((f, i) => `${i + 1}) ${f}`).join('；')}。`);
  }
  const forbiddenClaims = Array.isArray(gt.forbidden_claims) ? gt.forbidden_claims.filter(Boolean) : [];
  if (forbiddenClaims.length > 0) {
    parts.push(`严禁出现的错误断言：${forbiddenClaims.join('；')}。`);
  }
  const referenceAnswer = String(gt.reference_answer || '').trim();
  if (referenceAnswer) {
    parts.push(`参考标准答案要点：${referenceAnswer}`);
  }
  return parts.join('\n');
}

/**
 * 批量转换整个 JSONL 文件为 Promptfoo TestCase 数组。
 */
export function exportJsonlToPromptfooTests(jsonlPath = DEFAULT_INPUT_JSONL, options = {}) {
  const samples = loadJsonlSamples(jsonlPath);
  return samples.map((sample) => convertSampleToPromptfooTest(sample, options));
}

/**
 * Promptfoo 原生动态测试提供器默认导出。
 * 支持通过环境变量 EVAL_REGRESSION_JSONL 指定自定义回归 JSONL（如 Admin 导出的 golden-prod-badcases.jsonl）。
 */
export default function loadPromptfooRegressionTests() {
  const configuredPath = process.env.EVAL_REGRESSION_JSONL?.trim();
  const targetPath = configuredPath ? path.resolve(process.cwd(), configuredPath) : DEFAULT_INPUT_JSONL;
  return exportJsonlToPromptfooTests(targetPath, {
    codeCheckRef: 'file://scripts/code_check.mjs',
  });
}

function assert(condition, message) {
  if (!condition) {
    throw new Error(`自测断言失败: ${message}`);
  }
}

function runSelfTests() {
  console.log('=== DevKnowledge export_regression_to_promptfoo.mjs 自测 ===');

  // 1. 验证仓库内置 golden-regression.jsonl 全量转换
  const builtInTests = exportJsonlToPromptfooTests(DEFAULT_INPUT_JSONL);
  assert(builtInTests.length >= 2, `期望至少 2 条回归用例，实际 ${builtInTests.length}`);

  const h01 = builtInTests.find((t) => t.vars.sample_id === 'dk-reg-h01-bm25-mixed-nav');
  assert(Boolean(h01), '缺少 H-01 回归用例');
  assert(
    h01.assert.some((a) => a.type === 'javascript' && String(a.value).includes('bm25Count')),
    'H-01 应自动生成 bm25Count > 0 确定性断言'
  );
  assert(
    h01.assert.some((a) => a.type === 'context-faithfulness'),
    'H-01 应自动生成 context-faithfulness 断言'
  );

  const h03 = builtInTests.find((t) => t.vars.sample_id === 'dk-reg-h03-score-channel-singleliveevent');
  assert(Boolean(h03), '缺少 H-03 回归用例');
  assert(h03.vars.code_expectations?.language === 'java', 'H-03 应保留 java code_expectations');
  assert(
    h03.assert.some((a) => a.type === 'javascript' && a.value === 'file://scripts/code_check.mjs'),
    'H-03 应自动挂载 code_check.mjs 确定性代码校验断言'
  );

  // 2. 验证 Admin 评测收件箱导出的 prod_badcase（含 negative_abstention 与 multi_turn_agentic）
  const prodAbstainSample = {
    sample_id: 'dk-prod-abc123def456',
    version: '1.0',
    category: 'negative_abstention',
    difficulty: 'medium',
    source: 'prod_badcase',
    kb_scope: { docs: [], language: 'kotlin' },
    turns: [{ turn_index: 1, user_query: '知识库里 Paging 3 RemoteMediator 怎么写？' }],
    ground_truth: {
      should_abstain: true,
      expected_sources: [],
      reference_answer: '当前知识库未覆盖 Jetpack Paging 3，应诚实拒答。',
      forbidden_claims: ['根据知识库 Paging 3 章节'],
    },
    tags: ['prod-badcase', 'attr-missing-doc'],
  };
  const abstainTest = convertSampleToPromptfooTest(prodAbstainSample);
  assert(
    !abstainTest.assert.some((a) => a.type === 'context-faithfulness'),
    '拒答样本不应生成 context-faithfulness 断言'
  );
  assert(
    abstainTest.assert.some((a) => a.type === 'not-icontains' && a.value === '根据知识库 Paging 3 章节'),
    '拒答样本应将 forbidden_claims 转为 not-icontains 断言'
  );
  assert(
    abstainTest.assert.some((a) => a.type === 'llm-rubric' && a.value.includes('诚实拒答')),
    '拒答样本应在 llm-rubric 中包含拒答边界约束'
  );

  const agenticSample = {
    sample_id: 'dk-prod-multi001',
    version: '1.0',
    category: 'multi_turn_agentic',
    difficulty: 'hard',
    source: 'prod_badcase',
    kb_scope: { docs: ['react-native-basics.md'], language: 'tsx' },
    turns: [
      { turn_index: 1, user_query: '查一下 FlatList 优化' },
      { turn_index: 2, user_query: '再补充分页加载代码' },
    ],
    ground_truth: {
      should_abstain: false,
      expected_sources: [
        { filename: 'react-native-basics.md', heading: 'FlatList', evidence_quote: 'FlatList', relevance_grade: 3 },
      ],
      reference_answer: '按文档实现 FlatList 分页加载。',
      agent_expectations: { expected_tools: ['search_kb'], max_steps: 4 },
    },
  };
  const agenticTest = convertSampleToPromptfooTest(agenticSample);
  assert(agenticTest.vars.conversationHistory?.length === 1, '多轮样本应保留前置对话历史');
  assert(
    agenticTest.assert.some((a) => a.type === 'javascript' && String(a.value).includes('<= 4')),
    'Agentic 样本应生成 max_steps 工具步数上限断言'
  );

  console.log(`[PASS] 全部转换自测通过（golden-regression.jsonl -> ${builtInTests.length} 条 Promptfoo 用例，prod_badcase 拒答/多轮转换全绿）！`);
}

function runCli() {
  const args = process.argv.slice(2);
  if (args.includes('--self-test')) {
    runSelfTests();
    return;
  }

  const getArg = (flag, fallback = '') => {
    const idx = args.indexOf(flag);
    return idx >= 0 && args[idx + 1] ? args[idx + 1] : fallback;
  };

  const inputArg = getArg('--input', '');
  const outputArg = getArg('--output', '');
  const inputPath = inputArg ? path.resolve(process.cwd(), inputArg) : DEFAULT_INPUT_JSONL;

  let codeCheckRef = 'file://scripts/code_check.mjs';
  if (outputArg) {
    const outDir = path.dirname(path.resolve(process.cwd(), outputArg));
    const rel = path.relative(outDir, path.join(__dirname, 'code_check.mjs')).split(path.sep).join('/');
    codeCheckRef = `file://${rel}`;
  }

  const tests = exportJsonlToPromptfooTests(inputPath, { codeCheckRef });
  const jsonOutput = JSON.stringify(tests, null, 2);

  if (outputArg) {
    const outPath = path.resolve(process.cwd(), outputArg);
    fs.mkdirSync(path.dirname(outPath), { recursive: true });
    fs.writeFileSync(outPath, `${jsonOutput}\n`, 'utf8');
    console.log(`[OK] 已将 ${tests.length} 条 JSONL 样本转换为 Promptfoo 测试集: ${outPath}`);
  } else {
    process.stdout.write(`${jsonOutput}\n`);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  runCli();
}
