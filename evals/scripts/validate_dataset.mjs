#!/usr/bin/env node
/**
 * DevKnowledge 黄金评测集、回归集与裁判校准集确定性校验脚本（Node ESM，零外部依赖）
 *
 * 全量默认校验目标：
 * 1. evals/datasets/golden-v1.jsonl         （40 条冷启动集：L1=10, L2=8, L3=10, L4=6, L5=6）
 * 2. evals/datasets/golden-v2.jsonl         （160 条全量黄金集：L1=40, L2=35, L3=40, L4=23, L5=22，100% 覆盖全部 14 篇语料）
 * 3. evals/datasets/golden-regression.jsonl （线上与历史踩坑回归集）
 * 4. evals/datasets/judge-calibration-100.jsonl（100 条人工金标裁判校准集：三分制、Position-Swap 成对样本、字数与标准依据）
 *
 * 核心校验项：
 * - JSON Schema Draft 2020-12 结构强校验（必填字段、无未知属性、枚举值、正则、类型约束）
 * - sample_id 全局唯一性、turns 连续编号、问句文本归一化去重与高近似度重复拦截
 * - 五维分层配比强校验、L4 同域未覆盖对抗负样本数量校验、14 篇语料全覆盖校验
 * - 原文真值 100% 逐字校验：expected_sources 的 filename、heading、evidence_quote 必须真实存在于 docs/test-data/
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..', '..');

const SCHEMA_PATH = path.join(REPO_ROOT, 'evals', 'schemas', 'eval-sample.schema.json');
const GOLDEN_V1_PATH = path.join(REPO_ROOT, 'evals', 'datasets', 'golden-v1.jsonl');
const GOLDEN_V2_PATH = path.join(REPO_ROOT, 'evals', 'datasets', 'golden-v2.jsonl');
const REGRESSION_PATH = path.join(REPO_ROOT, 'evals', 'datasets', 'golden-regression.jsonl');
const JUDGE_CALIBRATION_PATH = path.join(REPO_ROOT, 'evals', 'datasets', 'judge-calibration-100.jsonl');
const TEST_DATA_DIR = path.join(REPO_ROOT, 'docs', 'test-data');

const EXPECTED_CORPUS_DOC_COUNT = 14;

const GOLDEN_QUOTA_PROFILES = {
  'golden-v1.jsonl': {
    total: 40,
    quotas: {
      single_hop_fact: 10,
      multi_hop_reasoning: 8,
      code_generation: 10,
      negative_abstention: 6,
      multi_turn_agentic: 6,
    },
    minSameDomainAdversarial: 2,
    requireAllDocsCovered: false,
  },
  'golden-v2.jsonl': {
    total: 160,
    quotas: {
      single_hop_fact: 40,
      multi_hop_reasoning: 35,
      code_generation: 40,
      negative_abstention: 23,
      multi_turn_agentic: 22,
    },
    minSameDomainAdversarial: 10,
    requireAllDocsCovered: true,
  },
};

const VALID_CATEGORIES = new Set([
  'single_hop_fact',
  'multi_hop_reasoning',
  'code_generation',
  'negative_abstention',
  'multi_turn_agentic',
]);
const VALID_DIFFICULTIES = new Set(['easy', 'medium', 'hard']);
const VALID_SOURCES = new Set(['human_authored', 'ragas_synthetic_verified', 'prod_badcase']);
const VALID_CODE_LANGS = new Set(['java', 'typescript', 'tsx', 'kotlin', 'none']);
const SAMPLE_ID_REGEX = /^dk-[a-z0-9-]+$/;

const TOP_LEVEL_ALLOWED_KEYS = new Set([
  'sample_id',
  'version',
  'category',
  'difficulty',
  'source',
  'kb_scope',
  'turns',
  'ground_truth',
  'tags',
  'notes',
  'created_by',
  'verified_by',
]);

const KB_SCOPE_ALLOWED_KEYS = new Set(['docs', 'language', 'framework']);
const TURN_ALLOWED_KEYS = new Set(['turn_index', 'user_query']);
const GROUND_TRUTH_ALLOWED_KEYS = new Set([
  'should_abstain',
  'expected_sources',
  'reference_answer',
  'required_facts',
  'forbidden_claims',
  'code_expectations',
  'agent_expectations',
]);
const EXPECTED_SOURCE_ALLOWED_KEYS = new Set([
  'filename',
  'heading',
  'evidence_quote',
  'relevance_grade',
]);
const CODE_EXPECTATIONS_ALLOWED_KEYS = new Set([
  'language',
  'must_compile_or_parse',
  'required_symbols',
  'forbidden_symbols',
]);
const AGENT_EXPECTATIONS_ALLOWED_KEYS = new Set([
  'expected_tools',
  'max_steps',
  'allow_zero_tool_if_pre_retrieved',
]);

// Judge 校准集字段契约
const CALIBRATION_ID_REGEX = /^jc-\d{3}$/;
const VALID_CALIBRATION_CASE_TYPES = new Set([
  'positive_accurate',
  'partial_correct',
  'hallucination_or_error',
  'abstention_boundary',
  'verbose_distractor',
]);
const CALIBRATION_ALLOWED_KEYS = new Set([
  'calibration_id',
  'sample_id',
  'doc_filename',
  'case_type',
  'user_query',
  'retrieved_context',
  'model_response',
  'response_char_count',
  'rubric',
  'human_score',
  'human_rationale',
  'position_swapped',
  'pair_id',
  'paired_with',
]);
const CALIBRATION_RUBRIC_ALLOWED_KEYS = new Set([
  'should_abstain',
  'required_facts',
  'forbidden_claims',
  'scoring_criteria',
]);

/**
 * 读取并缓存 docs/test-data/ 下所有 Markdown 文档内容与标题集合
 */
export function loadTestDocuments(testDataDir = TEST_DATA_DIR) {
  if (!fs.existsSync(testDataDir)) {
    throw new Error(`未找到测试语料目录: ${testDataDir}`);
  }
  const docMap = new Map();
  for (const entry of fs.readdirSync(testDataDir).sort()) {
    if (!entry.endsWith('.md')) continue;
    const fullPath = path.join(testDataDir, entry);
    if (!fs.statSync(fullPath).isFile()) continue;
    const rawContent = fs.readFileSync(fullPath, 'utf8').replace(/\r\n/g, '\n');
    const headings = new Set();
    for (const line of rawContent.split('\n')) {
      const match = line.match(/^(#{1,6})\s+(.+?)\s*$/);
      if (match) {
        headings.add(line.trim());
        headings.add(match[2].trim());
      }
    }
    docMap.set(entry, { rawContent, headings });
  }
  return docMap;
}

function checkUnknownKeys(obj, allowedSet, pathLabel, errors) {
  for (const key of Object.keys(obj)) {
    if (!allowedSet.has(key)) {
      errors.push(`${pathLabel} 包含 Schema 未定义的字段 "${key}"`);
    }
  }
}

function isNonEmptyString(val) {
  return typeof val === 'string' && val.trim().length > 0;
}

function isStringArray(val, allowEmpty = true) {
  if (!Array.isArray(val)) return false;
  if (!allowEmpty && val.length === 0) return false;
  return val.every((item) => isNonEmptyString(item));
}

function normalizeQueryForDedup(turns) {
  if (!Array.isArray(turns)) return '';
  return turns
    .map((t) => String(t?.user_query || '').trim().toLowerCase())
    .join(' || ')
    .replace(/[\s\p{P}]+/gu, '');
}

/**
 * 校验单条黄金集/回归集 JSONL 样本
 */
export function validateSample(sample, lineNumber, docMap, seenIds) {
  const errors = [];
  const prefix = `第 ${lineNumber} 行 (${sample?.sample_id || 'unknown'})`;

  if (!sample || typeof sample !== 'object' || Array.isArray(sample)) {
    return [`第 ${lineNumber} 行: 样本必须是 JSON 对象`];
  }

  // 1. 顶层必填与未知属性检查
  const requiredTop = [
    'sample_id',
    'version',
    'category',
    'difficulty',
    'kb_scope',
    'turns',
    'ground_truth',
  ];
  for (const reqKey of requiredTop) {
    if (!(reqKey in sample)) {
      errors.push(`${prefix}: 缺少必填字段 "${reqKey}"`);
    }
  }
  checkUnknownKeys(sample, TOP_LEVEL_ALLOWED_KEYS, prefix, errors);

  // 2. sample_id 与枚举检查
  if (!isNonEmptyString(sample.sample_id) || !SAMPLE_ID_REGEX.test(sample.sample_id)) {
    errors.push(`${prefix}: sample_id "${sample.sample_id}" 不符合正则 ^dk-[a-z0-9-]+$`);
  } else if (seenIds.has(sample.sample_id)) {
    errors.push(`${prefix}: sample_id "${sample.sample_id}" 出现重复（首次出现于第 ${seenIds.get(sample.sample_id)} 行）`);
  } else {
    seenIds.set(sample.sample_id, lineNumber);
  }

  if (!isNonEmptyString(sample.version)) {
    errors.push(`${prefix}: version 必须为非空字符串`);
  }
  if (!VALID_CATEGORIES.has(sample.category)) {
    errors.push(`${prefix}: category "${sample.category}" 非法`);
  }
  if (!VALID_DIFFICULTIES.has(sample.difficulty)) {
    errors.push(`${prefix}: difficulty "${sample.difficulty}" 非法`);
  }
  if ('source' in sample && !VALID_SOURCES.has(sample.source)) {
    errors.push(`${prefix}: source "${sample.source}" 非法`);
  }

  // 3. kb_scope 校验
  if (!sample.kb_scope || typeof sample.kb_scope !== 'object' || Array.isArray(sample.kb_scope)) {
    errors.push(`${prefix}: kb_scope 必须为对象`);
  } else {
    checkUnknownKeys(sample.kb_scope, KB_SCOPE_ALLOWED_KEYS, `${prefix}.kb_scope`, errors);
    if (!isStringArray(sample.kb_scope.docs, true)) {
      errors.push(`${prefix}.kb_scope.docs 必须为字符串数组`);
    } else {
      for (const docName of sample.kb_scope.docs) {
        if (!docMap.has(docName)) {
          errors.push(`${prefix}.kb_scope.docs 引用了不存在的文档 "${docName}"`);
        }
      }
    }
    if (!isNonEmptyString(sample.kb_scope.language)) {
      errors.push(`${prefix}.kb_scope.language 必须为非空字符串`);
    }
    if ('framework' in sample.kb_scope && typeof sample.kb_scope.framework !== 'string') {
      errors.push(`${prefix}.kb_scope.framework 必须为字符串`);
    }
  }

  // 4. turns 校验
  if (!Array.isArray(sample.turns) || sample.turns.length < 1) {
    errors.push(`${prefix}: turns 必须为至少包含 1 轮对话的数组`);
  } else {
    sample.turns.forEach((turn, idx) => {
      if (!turn || typeof turn !== 'object' || Array.isArray(turn)) {
        errors.push(`${prefix}.turns[${idx}] 必须为对象`);
        return;
      }
      checkUnknownKeys(turn, TURN_ALLOWED_KEYS, `${prefix}.turns[${idx}]`, errors);
      if (turn.turn_index !== idx + 1) {
        errors.push(`${prefix}.turns[${idx}].turn_index 应为 ${idx + 1}，实际为 ${turn.turn_index}`);
      }
      if (!isNonEmptyString(turn.user_query)) {
        errors.push(`${prefix}.turns[${idx}].user_query 必须为非空字符串`);
      }
    });
  }

  // 5. ground_truth 与原文逐字核对
  const gt = sample.ground_truth;
  if (!gt || typeof gt !== 'object' || Array.isArray(gt)) {
    errors.push(`${prefix}: ground_truth 必须为对象`);
  } else {
    checkUnknownKeys(gt, GROUND_TRUTH_ALLOWED_KEYS, `${prefix}.ground_truth`, errors);
    if (typeof gt.should_abstain !== 'boolean') {
      errors.push(`${prefix}.ground_truth.should_abstain 必须为布尔值`);
    }
    if (!isNonEmptyString(gt.reference_answer)) {
      errors.push(`${prefix}.ground_truth.reference_answer 必须为非空字符串`);
    }

    if (!Array.isArray(gt.expected_sources)) {
      errors.push(`${prefix}.ground_truth.expected_sources 必须为数组`);
    } else {
      if (gt.should_abstain === true && gt.expected_sources.length > 0) {
        errors.push(`${prefix}: should_abstain=true 的负样本 expected_sources 必须为空数组`);
      }
      if (gt.should_abstain === false && gt.expected_sources.length === 0) {
        errors.push(`${prefix}: should_abstain=false 的样本 expected_sources 至少需要 1 条原文证据`);
      }

      gt.expected_sources.forEach((src, sIdx) => {
        const sLabel = `${prefix}.ground_truth.expected_sources[${sIdx}]`;
        if (!src || typeof src !== 'object' || Array.isArray(src)) {
          errors.push(`${sLabel} 必须为对象`);
          return;
        }
        checkUnknownKeys(src, EXPECTED_SOURCE_ALLOWED_KEYS, sLabel, errors);

        if (!isNonEmptyString(src.filename) || !docMap.has(src.filename)) {
          errors.push(`${sLabel}.filename "${src.filename}" 在 docs/test-data/ 中不存在`);
          return;
        }
        const docInfo = docMap.get(src.filename);

        if (!isNonEmptyString(src.heading)) {
          errors.push(`${sLabel}.heading 必须为非空字符串`);
        } else if (!docInfo.headings.has(src.heading.trim()) && !docInfo.rawContent.includes(src.heading.trim())) {
          errors.push(`${sLabel}.heading "${src.heading}" 在 ${src.filename} 原文标题中未找到`);
        }

        if (!isNonEmptyString(src.evidence_quote)) {
          errors.push(`${sLabel}.evidence_quote 必须为非空字符串`);
        } else {
          const normalizedQuote = src.evidence_quote.replace(/\r\n/g, '\n');
          if (!docInfo.rawContent.includes(normalizedQuote)) {
            errors.push(`${sLabel}.evidence_quote 在 ${src.filename} 原文中未逐字命中: "${src.evidence_quote}"`);
          }
        }

        if (
          typeof src.relevance_grade !== 'number' ||
          !Number.isInteger(src.relevance_grade) ||
          src.relevance_grade < 1 ||
          src.relevance_grade > 3
        ) {
          errors.push(`${sLabel}.relevance_grade 必须为 1~3 的整数`);
        }
      });
    }

    if ('required_facts' in gt && !isStringArray(gt.required_facts, true)) {
      errors.push(`${prefix}.ground_truth.required_facts 必须为非空字符串数组`);
    }
    if ('forbidden_claims' in gt && !isStringArray(gt.forbidden_claims, true)) {
      errors.push(`${prefix}.ground_truth.forbidden_claims 必须为非空字符串数组`);
    }

    if ('code_expectations' in gt) {
      const ce = gt.code_expectations;
      if (!ce || typeof ce !== 'object' || Array.isArray(ce)) {
        errors.push(`${prefix}.ground_truth.code_expectations 必须为对象`);
      } else {
        checkUnknownKeys(ce, CODE_EXPECTATIONS_ALLOWED_KEYS, `${prefix}.ground_truth.code_expectations`, errors);
        if (!VALID_CODE_LANGS.has(ce.language)) {
          errors.push(`${prefix}.ground_truth.code_expectations.language "${ce.language}" 非法`);
        }
        if (typeof ce.must_compile_or_parse !== 'boolean') {
          errors.push(`${prefix}.ground_truth.code_expectations.must_compile_or_parse 必须为布尔值`);
        }
        if ('required_symbols' in ce && !isStringArray(ce.required_symbols, true)) {
          errors.push(`${prefix}.ground_truth.code_expectations.required_symbols 必须为字符串数组`);
        }
        if ('forbidden_symbols' in ce && !isStringArray(ce.forbidden_symbols, true)) {
          errors.push(`${prefix}.ground_truth.code_expectations.forbidden_symbols 必须为字符串数组`);
        }
      }
    } else if (sample.category === 'code_generation') {
      errors.push(`${prefix}: code_generation 类别样本必须提供 ground_truth.code_expectations`);
    }

    if ('agent_expectations' in gt) {
      const ae = gt.agent_expectations;
      if (!ae || typeof ae !== 'object' || Array.isArray(ae)) {
        errors.push(`${prefix}.ground_truth.agent_expectations 必须为对象`);
      } else {
        checkUnknownKeys(ae, AGENT_EXPECTATIONS_ALLOWED_KEYS, `${prefix}.ground_truth.agent_expectations`, errors);
        if ('expected_tools' in ae && !isStringArray(ae.expected_tools, true)) {
          errors.push(`${prefix}.ground_truth.agent_expectations.expected_tools 必须为字符串数组`);
        }
        if (
          'max_steps' in ae &&
          (typeof ae.max_steps !== 'number' || !Number.isInteger(ae.max_steps) || ae.max_steps < 1 || ae.max_steps > 8)
        ) {
          errors.push(`${prefix}.ground_truth.agent_expectations.max_steps 必须为 1~8 的整数`);
        }
        if (
          'allow_zero_tool_if_pre_retrieved' in ae &&
          typeof ae.allow_zero_tool_if_pre_retrieved !== 'boolean'
        ) {
          errors.push(`${prefix}.ground_truth.agent_expectations.allow_zero_tool_if_pre_retrieved 必须为布尔值`);
        }
      }
    }

    // 类别语义一致性检查
    if (sample.category === 'negative_abstention' && gt.should_abstain !== true) {
      errors.push(`${prefix}: negative_abstention 样本的 should_abstain 必须为 true`);
    }
    if (sample.category !== 'negative_abstention' && gt.should_abstain !== false) {
      errors.push(`${prefix}: 非 negative_abstention 样本的 should_abstain 必须为 false`);
    }
    if (sample.category === 'multi_hop_reasoning' && Array.isArray(gt.expected_sources) && gt.expected_sources.length < 2) {
      errors.push(`${prefix}: multi_hop_reasoning 样本至少需要 2 条跨节/跨文档 expected_sources`);
    }
    if (
      sample.category === 'multi_turn_agentic' &&
      Array.isArray(sample.turns) &&
      sample.turns.length < 2 &&
      !gt.agent_expectations
    ) {
      errors.push(`${prefix}: multi_turn_agentic 样本必须包含 >=2 轮对话或显式 agent_expectations`);
    }
  }

  if ('tags' in sample && !isStringArray(sample.tags, true)) {
    errors.push(`${prefix}: tags 必须为字符串数组`);
  }
  if ('notes' in sample && typeof sample.notes !== 'string') {
    errors.push(`${prefix}: notes 必须为字符串`);
  }
  if ('created_by' in sample && typeof sample.created_by !== 'string') {
    errors.push(`${prefix}: created_by 必须为字符串`);
  }
  if ('verified_by' in sample && typeof sample.verified_by !== 'string') {
    errors.push(`${prefix}: verified_by 必须为字符串`);
  }

  return errors;
}

/**
 * 校验黄金集 / 回归集 JSONL 文件
 */
export function validateDatasetFile(datasetPath, options = {}) {
  const { enforceGoldenQuotas = false, quotaProfile = null, docMap } = options;
  if (!fs.existsSync(datasetPath)) {
    return {
      ok: false,
      errors: [`数据集文件不存在: ${datasetPath}`],
      stats: null,
    };
  }

  const baseName = path.basename(datasetPath);
  const resolvedProfile =
    quotaProfile || (enforceGoldenQuotas ? GOLDEN_QUOTA_PROFILES[baseName] || GOLDEN_QUOTA_PROFILES['golden-v1.jsonl'] : null);

  const rawLines = fs
    .readFileSync(datasetPath, 'utf8')
    .replace(/\r\n/g, '\n')
    .split('\n');

  const errors = [];
  const seenIds = new Map();
  const seenNormalizedQueries = new Map();
  const categoryCounts = {
    single_hop_fact: 0,
    multi_hop_reasoning: 0,
    code_generation: 0,
    negative_abstention: 0,
    multi_turn_agentic: 0,
  };
  const difficultyCounts = { easy: 0, medium: 0, hard: 0 };
  const docEvidenceCounts = {};
  let totalEvidenceQuotes = 0;
  let sameDomainAdversarialCount = 0;
  let crossDocMultiHopCount = 0;
  let sampleCount = 0;

  rawLines.forEach((line, idx) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    const lineNumber = idx + 1;
    let parsed;
    try {
      parsed = JSON.parse(trimmed);
    } catch (err) {
      errors.push(`第 ${lineNumber} 行 JSON 解析失败: ${err.message}`);
      return;
    }

    sampleCount += 1;
    const sampleErrors = validateSample(parsed, lineNumber, docMap, seenIds);
    errors.push(...sampleErrors);

    // 问句文本去重校验
    const normQuery = normalizeQueryForDedup(parsed.turns);
    if (normQuery) {
      if (seenNormalizedQueries.has(normQuery)) {
        errors.push(
          `第 ${lineNumber} 行 (${parsed.sample_id}): 提问内容与第 ${seenNormalizedQueries.get(normQuery)} 行重复`
        );
      } else {
        seenNormalizedQueries.set(normQuery, `${lineNumber} (${parsed.sample_id})`);
      }
    }

    if (VALID_CATEGORIES.has(parsed.category)) {
      categoryCounts[parsed.category] += 1;
    }
    if (VALID_DIFFICULTIES.has(parsed.difficulty)) {
      difficultyCounts[parsed.difficulty] += 1;
    }
    if (Array.isArray(parsed.ground_truth?.expected_sources)) {
      const uniqueDocsInSample = new Set();
      for (const src of parsed.ground_truth.expected_sources) {
        totalEvidenceQuotes += 1;
        if (src.filename) {
          docEvidenceCounts[src.filename] = (docEvidenceCounts[src.filename] || 0) + 1;
          uniqueDocsInSample.add(src.filename);
        }
      }
      if (uniqueDocsInSample.size >= 2) {
        crossDocMultiHopCount += 1;
      }
    }
    if (parsed.category === 'negative_abstention') {
      const queryText = (parsed.turns || []).map((t) => t.user_query).join(' ');
      const tags = parsed.tags || [];
      if (
        tags.includes('same-domain-uncovered') ||
        /StateFlow|SharedFlow|Compose|SavedStateHandle|TurboModule|Redux|Paging|WorkManager|Glance|CameraX|Skia|VisionCamera|Realm|WatermelonDB/i.test(
          queryText
        )
      ) {
        sameDomainAdversarialCount += 1;
      }
    }
  });

  if (sampleCount === 0) {
    errors.push(`数据集 ${baseName} 为空（0 条样本）`);
  }

  if (resolvedProfile) {
    if (sampleCount !== resolvedProfile.total) {
      errors.push(`${baseName} 样本总数必须严格为 ${resolvedProfile.total} 条，当前为 ${sampleCount} 条`);
    }
    for (const [cat, expected] of Object.entries(resolvedProfile.quotas)) {
      if (categoryCounts[cat] !== expected) {
        errors.push(`${baseName} 分层配比不符: ${cat} 期望 ${expected} 条，实际 ${categoryCounts[cat]} 条`);
      }
    }
    if (sameDomainAdversarialCount < resolvedProfile.minSameDomainAdversarial) {
      errors.push(
        `${baseName} 的 L4 负样本至少需包含 ${resolvedProfile.minSameDomainAdversarial} 条“同域未覆盖”对抗样本，当前仅识别到 ${sameDomainAdversarialCount} 条`
      );
    }
    if (resolvedProfile.requireAllDocsCovered) {
      if (docMap.size < EXPECTED_CORPUS_DOC_COUNT) {
        errors.push(`docs/test-data/ 文档总数不足 ${EXPECTED_CORPUS_DOC_COUNT} 篇，当前为 ${docMap.size} 篇`);
      }
      for (const docName of docMap.keys()) {
        if (!docEvidenceCounts[docName] || docEvidenceCounts[docName] < 1) {
          errors.push(`${baseName} 未覆盖语料文档 "${docName}"（要求全部 ${docMap.size} 篇文档均有原文引文命中）`);
        }
      }
    }
  }

  return {
    ok: errors.length === 0,
    errors,
    stats: {
      dataset: path.relative(REPO_ROOT, datasetPath),
      totalSamples: sampleCount,
      totalEvidenceQuotes,
      coveredDocsCount: Object.keys(docEvidenceCounts).length,
      totalCorpusDocs: docMap.size,
      crossDocMultiHopCount,
      sameDomainAdversarialCount,
      categoryCounts,
      difficultyCounts,
      docEvidenceCounts,
    },
  };
}

/**
 * 校验 100 条人工金标裁判校准集 judge-calibration-100.jsonl
 */
export function validateJudgeCalibrationFile(calibrationPath, docMap) {
  if (!fs.existsSync(calibrationPath)) {
    return {
      ok: false,
      errors: [`裁判校准集文件不存在: ${calibrationPath}`],
      stats: null,
    };
  }

  const rawLines = fs
    .readFileSync(calibrationPath, 'utf8')
    .replace(/\r\n/g, '\n')
    .split('\n');

  const errors = [];
  const seenCalibIds = new Map();
  const seenResponses = new Map();
  const scoreCounts = { 0: 0, 1: 0, 2: 0 };
  const caseTypeCounts = Object.fromEntries([...VALID_CALIBRATION_CASE_TYPES].map((k) => [k, 0]));
  const pairGroups = new Map();
  let recordCount = 0;
  let swappedTrueCount = 0;

  rawLines.forEach((line, idx) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    const lineNumber = idx + 1;
    let rec;
    try {
      rec = JSON.parse(trimmed);
    } catch (err) {
      errors.push(`第 ${lineNumber} 行 JSON 解析失败: ${err.message}`);
      return;
    }

    recordCount += 1;
    const prefix = `第 ${lineNumber} 行 (${rec?.calibration_id || 'unknown'})`;
    checkUnknownKeys(rec, CALIBRATION_ALLOWED_KEYS, prefix, errors);

    if (!isNonEmptyString(rec.calibration_id) || !CALIBRATION_ID_REGEX.test(rec.calibration_id)) {
      errors.push(`${prefix}: calibration_id "${rec.calibration_id}" 必须符合 ^jc-\\d{3}$`);
    } else if (seenCalibIds.has(rec.calibration_id)) {
      errors.push(`${prefix}: calibration_id "${rec.calibration_id}" 重复`);
    } else {
      seenCalibIds.set(rec.calibration_id, rec);
    }

    if (!isNonEmptyString(rec.sample_id) || !SAMPLE_ID_REGEX.test(rec.sample_id)) {
      errors.push(`${prefix}: sample_id "${rec.sample_id}" 非法`);
    }
    if (!isNonEmptyString(rec.doc_filename) || !docMap.has(rec.doc_filename)) {
      errors.push(`${prefix}: doc_filename "${rec.doc_filename}" 在 docs/test-data/ 中不存在`);
    }
    if (!VALID_CALIBRATION_CASE_TYPES.has(rec.case_type)) {
      errors.push(`${prefix}: case_type "${rec.case_type}" 非法`);
    } else {
      caseTypeCounts[rec.case_type] += 1;
    }

    if (!isNonEmptyString(rec.user_query)) {
      errors.push(`${prefix}: user_query 不能为空`);
    }
    if (!isNonEmptyString(rec.retrieved_context)) {
      errors.push(`${prefix}: retrieved_context 不能为空`);
    }
    if (!isNonEmptyString(rec.model_response)) {
      errors.push(`${prefix}: model_response 不能为空`);
    } else {
      const respNorm = rec.model_response.trim();
      if (seenResponses.has(respNorm)) {
        errors.push(`${prefix}: model_response 与 ${seenResponses.get(respNorm)} 完全重复`);
      } else {
        seenResponses.set(respNorm, rec.calibration_id);
      }
      if (rec.response_char_count !== rec.model_response.length) {
        errors.push(
          `${prefix}: response_char_count (${rec.response_char_count}) 与 model_response 实际长度 (${rec.model_response.length}) 不一致`
        );
      }
    }

    if (![0, 1, 2].includes(rec.human_score)) {
      errors.push(`${prefix}: human_score 必须为 0、1 或 2，实际为 ${rec.human_score}`);
    } else {
      scoreCounts[rec.human_score] += 1;
    }

    if (!isNonEmptyString(rec.human_rationale)) {
      errors.push(`${prefix}: human_rationale（人工金标评分依据）不能为空`);
    }
    if (typeof rec.position_swapped !== 'boolean') {
      errors.push(`${prefix}: position_swapped 必须为布尔值`);
    } else if (rec.position_swapped) {
      swappedTrueCount += 1;
    }

    if (!rec.rubric || typeof rec.rubric !== 'object' || Array.isArray(rec.rubric)) {
      errors.push(`${prefix}: rubric 必须为对象`);
    } else {
      checkUnknownKeys(rec.rubric, CALIBRATION_RUBRIC_ALLOWED_KEYS, `${prefix}.rubric`, errors);
      if (typeof rec.rubric.should_abstain !== 'boolean') {
        errors.push(`${prefix}.rubric.should_abstain 必须为布尔值`);
      }
      if (!isStringArray(rec.rubric.required_facts, true)) {
        errors.push(`${prefix}.rubric.required_facts 必须为字符串数组`);
      }
      if (!isStringArray(rec.rubric.forbidden_claims, true)) {
        errors.push(`${prefix}.rubric.forbidden_claims 必须为字符串数组`);
      }
      if (!isNonEmptyString(rec.rubric.scoring_criteria)) {
        errors.push(`${prefix}.rubric.scoring_criteria 必须为非空字符串`);
      }
    }

    if ('pair_id' in rec || 'paired_with' in rec) {
      if (!isNonEmptyString(rec.pair_id) || !isNonEmptyString(rec.paired_with)) {
        errors.push(`${prefix}: 成对样本必须同时提供非空 pair_id 与 paired_with`);
      } else {
        if (!pairGroups.has(rec.pair_id)) pairGroups.set(rec.pair_id, []);
        pairGroups.get(rec.pair_id).push(rec);
      }
    }
  });

  if (recordCount !== 100) {
    errors.push(`judge-calibration-100.jsonl 必须严格包含 100 条校准金标，当前为 ${recordCount} 条`);
  }
  for (const [caseType, count] of Object.entries(caseTypeCounts)) {
    if (count < 10) {
      errors.push(`校准集切片 ${caseType} 样本不足 10 条（当前 ${count} 条）`);
    }
  }
  for (const score of [0, 1, 2]) {
    if (scoreCounts[score] < 20) {
      errors.push(`校准集 human_score=${score} 档位样本不足 20 条（当前 ${scoreCounts[score]} 条），会导致 Kappa 失真`);
    }
  }
  if (pairGroups.size < 15) {
    errors.push(`校准集至少需包含 15 对（30 条）Position-Swap 成对样本，当前为 ${pairGroups.size} 对`);
  }
  for (const [pairId, members] of pairGroups.entries()) {
    if (members.length !== 2) {
      errors.push(`pair_id "${pairId}" 必须恰好包含 2 条互偶记录，当前为 ${members.length} 条`);
      continue;
    }
    const [m1, m2] = members;
    if (m1.paired_with !== m2.calibration_id || m2.paired_with !== m1.calibration_id) {
      errors.push(`pair_id "${pairId}" 的 paired_with 引用不对称 (${m1.calibration_id} <-> ${m2.calibration_id})`);
    }
    if (m1.position_swapped === m2.position_swapped) {
      errors.push(`pair_id "${pairId}" 必须由一条 position_swapped=false 与一条 position_swapped=true 组成`);
    }
  }

  return {
    ok: errors.length === 0,
    errors,
    stats: {
      dataset: path.relative(REPO_ROOT, calibrationPath),
      totalSamples: recordCount,
      pairCount: pairGroups.size,
      swappedTrueCount,
      scoreCounts,
      caseTypeCounts,
    },
  };
}

function validateSchemaFile(schemaPath) {
  if (!fs.existsSync(schemaPath)) {
    throw new Error(`未找到 JSON Schema 文件: ${schemaPath}`);
  }
  const schema = JSON.parse(fs.readFileSync(schemaPath, 'utf8'));
  if (schema.$schema !== 'https://json-schema.org/draft/2020-12/schema') {
    throw new Error(`Schema 必须声明 Draft 2020-12，当前为: ${schema.$schema}`);
  }
  return schema;
}

function printDatasetReport(result) {
  const { stats, ok, errors } = result;
  if (!stats) {
    console.error(`[FAIL] ${errors.join('\n')}`);
    return;
  }
  console.log(`\n=== 数据集校验报告: ${stats.dataset} ===`);
  console.log(
    `总样本数: ${stats.totalSamples} | 原文证据引文数: ${stats.totalEvidenceQuotes} | 语料覆盖: ${stats.coveredDocsCount}/${stats.totalCorpusDocs} 篇 | 跨文档多跳题: ${stats.crossDocMultiHopCount} | 同域对抗负样本: ${stats.sameDomainAdversarialCount}`
  );
  console.log('五维分层统计:');
  for (const [cat, count] of Object.entries(stats.categoryCounts)) {
    console.log(`  - ${cat.padEnd(22)}: ${count}`);
  }
  console.log(
    `难度分布: easy=${stats.difficultyCounts.easy}, medium=${stats.difficultyCounts.medium}, hard=${stats.difficultyCounts.hard}`
  );
  console.log('文档证据覆盖:');
  for (const [doc, count] of Object.entries(stats.docEvidenceCounts).sort((a, b) => a[0].localeCompare(b[0]))) {
    console.log(`  - ${doc.padEnd(36)}: ${count} 处原文逐字引文命中`);
  }

  if (ok) {
    console.log(`[PASS] ${stats.dataset} 全部 Schema、分层配比、去重与原文证据逐字核验 100% 通过！`);
  } else {
    console.error(`[FAIL] ${stats.dataset} 发现 ${errors.length} 处错误:`);
    for (const err of errors) {
      console.error(`  x ${err}`);
    }
  }
}

function printCalibrationReport(result) {
  const { stats, ok, errors } = result;
  if (!stats) {
    console.error(`[FAIL] ${errors.join('\n')}`);
    return;
  }
  console.log(`\n=== 裁判校准金标集校验报告: ${stats.dataset} ===`);
  console.log(
    `总校准条数: ${stats.totalSamples} | Position-Swap 成对组: ${stats.pairCount} 对 (position_swapped=true: ${stats.swappedTrueCount} 条)`
  );
  console.log(`三分制金标分布: 0分=${stats.scoreCounts[0]}, 1分=${stats.scoreCounts[1]}, 2分=${stats.scoreCounts[2]}`);
  console.log('五类质量/失效切片统计:');
  for (const [slice, count] of Object.entries(stats.caseTypeCounts)) {
    console.log(`  - ${slice.padEnd(24)}: ${count}`);
  }

  if (ok) {
    console.log(`[PASS] ${stats.dataset} 全部结构、字数一致性、去重与成对对称性核验 100% 通过！`);
  } else {
    console.error(`[FAIL] ${stats.dataset} 发现 ${errors.length} 处错误:`);
    for (const err of errors) {
      console.error(`  x ${err}`);
    }
  }
}

function main() {
  validateSchemaFile(SCHEMA_PATH);
  const docMap = loadTestDocuments(TEST_DATA_DIR);
  console.log(`[语料库扫描] docs/test-data/ 共加载 ${docMap.size} 篇 Markdown 技术文档。`);

  const args = process.argv.slice(2);
  const fileIdx = args.indexOf('--file');
  const noRatioCheck = args.includes('--no-ratio-check');

  let allOk = true;

  if (fileIdx >= 0 && args[fileIdx + 1]) {
    const targetPath = path.resolve(process.cwd(), args[fileIdx + 1]);
    const base = path.basename(targetPath);
    if (base === 'judge-calibration-100.jsonl') {
      const calRes = validateJudgeCalibrationFile(targetPath, docMap);
      printCalibrationReport(calRes);
      if (!calRes.ok) allOk = false;
    } else {
      const hasProfile = !noRatioCheck && base in GOLDEN_QUOTA_PROFILES;
      const res = validateDatasetFile(targetPath, {
        enforceGoldenQuotas: hasProfile,
        quotaProfile: hasProfile ? GOLDEN_QUOTA_PROFILES[base] : null,
        docMap,
      });
      printDatasetReport(res);
      if (!res.ok) allOk = false;
    }
  } else {
    const evalTargets = [
      { filePath: GOLDEN_V1_PATH, enforce: !noRatioCheck },
      { filePath: GOLDEN_V2_PATH, enforce: !noRatioCheck },
      { filePath: REGRESSION_PATH, enforce: false },
    ];
    for (const target of evalTargets) {
      const base = path.basename(target.filePath);
      const res = validateDatasetFile(target.filePath, {
        enforceGoldenQuotas: target.enforce,
        quotaProfile: target.enforce ? GOLDEN_QUOTA_PROFILES[base] : null,
        docMap,
      });
      printDatasetReport(res);
      if (!res.ok) allOk = false;
    }

    const calRes = validateJudgeCalibrationFile(JUDGE_CALIBRATION_PATH, docMap);
    printCalibrationReport(calRes);
    if (!calRes.ok) allOk = false;
  }

  if (!allOk) {
    process.exit(1);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  main();
}
