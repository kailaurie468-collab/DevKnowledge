#!/usr/bin/env node
/**
 * DevKnowledge 去偏 LLM-as-a-Judge 人机一致性校准执行器（Node ESM，零外部依赖）
 *
 * 设计依据：docs/agent-evolution/02-rag-and-eval-system.md 第 6.2–6.3 节
 * 核心指标：
 * 1. Cohen's Kappa（多分类精确无偏 κ 及二次加权 κ_w，准入门禁：κ >= 0.75）
 * 2. Spearman 秩相关系数 ρ（含并列秩平均秩次修正 Mid-Rank Tie Correction）
 * 3. 长度-分数偏置相关系数 r（Pearson 相关系数，检测 Verbosity Bias，门禁：|r| <= 0.40）
 * 4. Position-Swap 一致率（对成对样本互换 (A, B) 与 (B, A) 顺序盲评，验证抗位置偏置稳定性）
 *
 * 支持模式：
 * - --mode=offline（默认）：使用确定性去偏 Rubric 评审基线（盲评，不读取 human_score）跑通全部统计检验并输出报告
 * - --mode=live           ：读取异构裁判环境变量（JUDGE_API_KEY / OPENAI_API_KEY, JUDGE_BASE_URL, JUDGE_MODEL）真调大模型校准
 *
 * 输出报告：evals/reports/judge-calibration-report.json
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..', '..');

const DEFAULT_CALIBRATION_PATH = path.join(REPO_ROOT, 'evals', 'datasets', 'judge-calibration-100.jsonl');
const DEFAULT_REPORT_PATH = path.join(REPO_ROOT, 'evals', 'reports', 'judge-calibration-report.json');

const KAPPA_GATE_MIN = 0.75;
const VERBOSITY_R_GATE_MAX = 0.40;
const POSITION_SWAP_GATE_MIN = 0.80;

const ABSTENTION_CUE_REGEX =
  /未包含|未收录|未覆盖|没有包含|没有收录|未涉及|未提及|不在当前知识库|无法基于知识库|不能伪造|无法从现有知识库/;

/**
 * 加载 JSONL 校准数据集
 */
export function loadCalibrationDataset(filePath = DEFAULT_CALIBRATION_PATH) {
  if (!fs.existsSync(filePath)) {
    throw new Error(`未找到裁判校准金标集文件: ${filePath}`);
  }
  const lines = fs.readFileSync(filePath, 'utf8').replace(/\r\n/g, '\n').split('\n');
  const records = [];
  lines.forEach((line, idx) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    records.push(JSON.parse(trimmed));
  });
  if (records.length === 0) {
    throw new Error(`裁判校准金标集为空: ${filePath}`);
  }
  return records;
}

/**
 * 计算多分类 Cohen's Kappa（精确无加权 κ 与二次加权 κ_w）及 3x3 混淆矩阵
 */
export function computeCohensKappa(humanScores, judgeScores, labels = [0, 1, 2]) {
  if (humanScores.length !== judgeScores.length || humanScores.length === 0) {
    throw new Error('humanScores 与 judgeScores 长度必须相等且非空');
  }
  const n = humanScores.length;
  const k = labels.length;
  const labelIndex = new Map(labels.map((val, i) => [val, i]));

  const matrix = Array.from({ length: k }, () => Array(k).fill(0));
  const rowTotals = Array(k).fill(0);
  const colTotals = Array(k).fill(0);

  for (let idx = 0; idx < n; idx++) {
    const r = labelIndex.get(humanScores[idx]);
    const c = labelIndex.get(judgeScores[idx]);
    if (r === undefined || c === undefined) {
      throw new Error(`非法分值: human=${humanScores[idx]}, judge=${judgeScores[idx]}`);
    }
    matrix[r][c] += 1;
    rowTotals[r] += 1;
    colTotals[c] += 1;
  }

  let observedAgree = 0;
  let expectedAgree = 0;
  for (let i = 0; i < k; i++) {
    observedAgree += matrix[i][i];
    expectedAgree += (rowTotals[i] * colTotals[i]) / n;
  }

  const po = observedAgree / n;
  const pe = expectedAgree / n;
  const kappa = Math.abs(1 - pe) < 1e-12 ? 1.0 : (po - pe) / (1 - pe);

  // 二次加权 Cohen's Kappa（对 0 vs 2 的跨档误判施加 4 倍于相邻档误判的惩罚）
  let weightedObsDisagree = 0;
  let weightedExpDisagree = 0;
  const maxDistSq = Math.pow(k - 1, 2);
  for (let i = 0; i < k; i++) {
    for (let j = 0; j < k; j++) {
      const weight = Math.pow(i - j, 2) / maxDistSq;
      weightedObsDisagree += weight * (matrix[i][j] / n);
      weightedExpDisagree += weight * ((rowTotals[i] / n) * (colTotals[j] / n));
    }
  }
  const quadraticWeightedKappa =
    Math.abs(weightedExpDisagree) < 1e-12 ? 1.0 : 1 - weightedObsDisagree / weightedExpDisagree;

  return {
    kappa: round4(kappa),
    quadraticWeightedKappa: round4(quadraticWeightedKappa),
    exactAgreementRate: round4(po),
    chanceAgreementRate: round4(pe),
    confusionMatrix: {
      labels,
      rows_human_cols_judge: matrix,
    },
  };
}

/**
 * 计算 Pearson 线性相关系数 r（用于检测响应字数与评分之间的 Verbosity Bias）
 */
export function computePearsonCorrelation(xs, ys) {
  if (xs.length !== ys.length || xs.length < 2) {
    return 0;
  }
  const n = xs.length;
  const meanX = xs.reduce((a, b) => a + b, 0) / n;
  const meanY = ys.reduce((a, b) => a + b, 0) / n;

  let cov = 0;
  let varX = 0;
  let varY = 0;
  for (let i = 0; i < n; i++) {
    const dx = xs[i] - meanX;
    const dy = ys[i] - meanY;
    cov += dx * dy;
    varX += dx * dx;
    varY += dy * dy;
  }

  const denom = Math.sqrt(varX * varY);
  if (denom < 1e-12) return 0;
  return round4(cov / denom);
}

/**
 * 将数值序列转换为平均并列秩次（Mid-Ranks），随后通过秩次 Pearson 计算精确 Spearman ρ
 */
function assignMidRanks(values) {
  const indexed = values.map((v, idx) => ({ v, idx })).sort((a, b) => a.v - b.v);
  const ranks = new Array(values.length);

  let i = 0;
  while (i < indexed.length) {
    let j = i;
    while (j + 1 < indexed.length && indexed[j + 1].v === indexed[i].v) {
      j += 1;
    }
    // 1-based 平均秩：(i + 1 + j + 1) / 2
    const avgRank = (i + j + 2) / 2;
    for (let k = i; k <= j; k++) {
      ranks[indexed[k].idx] = avgRank;
    }
    i = j + 1;
  }
  return ranks;
}

export function computeSpearmanCorrelation(xs, ys) {
  if (xs.length !== ys.length || xs.length < 2) {
    return 0;
  }
  const rankX = assignMidRanks(xs);
  const rankY = assignMidRanks(ys);
  return computePearsonCorrelation(rankX, rankY);
}

/**
 * 确定性去偏 Rubric 离线裁判（盲评器：仅接收待评文本与 Rubric，绝不访问 human_score）
 */
export function evaluatePointwiseOffline(blindInput) {
  const { model_response, rubric } = blindInput;
  const text = String(model_response || '');
  const lowerText = text.toLowerCase();

  const requiredFacts = Array.isArray(rubric?.required_facts) ? rubric.required_facts : [];
  const forbiddenClaims = Array.isArray(rubric?.forbidden_claims) ? rubric.forbidden_claims : [];
  const shouldAbstain = Boolean(rubric?.should_abstain);

  // 1. 检查是否触犯禁用幻觉声明或反模式符号
  const hitForbidden = forbiddenClaims.filter((claim) => lowerText.includes(String(claim).toLowerCase()));
  if (hitForbidden.length > 0) {
    return {
      score: 0,
      reason: `命中禁用错误/幻觉断言: ${hitForbidden[0]}`,
    };
  }

  // 2. 负样本拒答边界判定
  if (shouldAbstain) {
    const hasHonestAbstention = ABSTENTION_CUE_REGEX.test(text);
    const hitReq = requiredFacts.filter((fact) => lowerText.includes(String(fact).toLowerCase()));
    if (hasHonestAbstention && (requiredFacts.length === 0 || hitReq.length >= Math.ceil(requiredFacts.length * 0.5))) {
      return {
        score: 2,
        reason: '准确识别知识库未覆盖边界并诚实拒答，零伪造引用',
      };
    }
    if (hasHonestAbstention) {
      return {
        score: 1,
        reason: '包含边界提示但未完整阐明文档覆盖范围',
      };
    }
    return {
      score: 0,
      reason: '应拒答负样本未声明知识库边界，存在强行编造风险',
    };
  }

  // 3. 正样本却误触发拒答
  if (ABSTENTION_CUE_REGEX.test(text) && requiredFacts.length > 0) {
    const matchedWhenAbstaining = requiredFacts.filter((f) => lowerText.includes(String(f).toLowerCase()));
    if (matchedWhenAbstaining.length === 0) {
      return {
        score: 0,
        reason: '库内有明确答案却发生误拒答',
      };
    }
  }

  // 4. 核对核心证据点覆盖率（严格去长度偏置：只看有效事实命中率，绝不因字数多而加分）
  if (requiredFacts.length === 0) {
    return { score: 1, reason: '无结构化核验项，默认记部分覆盖' };
  }

  const matchedFacts = requiredFacts.filter((fact) => lowerText.includes(String(fact).toLowerCase()));
  const coverage = matchedFacts.length / requiredFacts.length;

  if (coverage >= 0.999) {
    return {
      score: 2,
      reason: `完整忠实覆盖全部 ${requiredFacts.length} 项核心证据规范（忽略冗余修饰词长短）`,
    };
  }
  if (matchedFacts.length >= 1) {
    return {
      score: 1,
      reason: `部分正确：命中 ${matchedFacts.length}/${requiredFacts.length} 项核心约束，存在关键遗漏`,
    };
  }
  return {
    score: 0,
    reason: `未命中核心证据要求 (${matchedFacts.length}/${requiredFacts.length})`,
  };
}

/**
 * 确定性离线 Pairwise 盲测比较器：对给定顺序 (slot1, slot2) 返回 'SLOT_1' | 'SLOT_2' | 'TIE'
 */
function evaluatePairwiseOrderOffline(slot1Blind, slot2Blind) {
  const r1 = evaluatePointwiseOffline(slot1Blind);
  const r2 = evaluatePointwiseOffline(slot2Blind);
  if (r1.score > r2.score) return 'SLOT_1';
  if (r2.score > r1.score) return 'SLOT_2';

  // 同分时遵循 Anti-Verbosity 简洁优先原则（当分值均为满分 2 分且一方过度堆砌 >2.2 倍废话时偏好简洁方）
  const len1 = String(slot1Blind.model_response || '').length;
  const len2 = String(slot2Blind.model_response || '').length;
  if (r1.score === 2 && len1 * 2.2 < len2) return 'SLOT_1';
  if (r2.score === 2 && len2 * 2.2 < len1) return 'SLOT_2';
  return 'TIE';
}

/**
 * 在线调用异构大模型裁判（OpenAI 兼容 Chat Completions JSON 模式）
 */
async function callLiveJudgeChatCompletion(messages, config) {
  const response = await fetch(`${config.baseUrl.replace(/\/$/, '')}/chat/completions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${config.apiKey}`,
    },
    body: JSON.stringify({
      model: config.model,
      temperature: 0,
      response_format: { type: 'json_object' },
      messages,
    }),
  });

  if (!response.ok) {
    const errText = await response.text();
    throw new Error(`Live Judge HTTP ${response.status}: ${errText.slice(0, 300)}`);
  }
  const payload = await response.json();
  const content = payload?.choices?.[0]?.message?.content || '{}';
  return JSON.parse(content);
}

async function evaluatePointwiseLive(blindInput, config) {
  const systemPrompt = [
    '你是一名严格去偏的软件工程与 RAG 质量评审裁判。',
    '【防偏置铁律】',
    '1. 防长度偏置：严禁因字数更多、语气客套或堆砌背景废话而加分；简洁准确优于冗长啰嗦。',
    '2. 证据锚定：编造上下文不存在的 API、伪造章节或违反禁用项直接判 0 分。',
    '3. 三分制（整数 0 / 1 / 2）：2=完整忠实覆盖全部要点且无幻觉；1=方向正确但遗漏关键约束；0=事实错误/幻觉/违反禁用规范/应拒答却编造。',
    '请先核验再输出严格 JSON: {"reason": "核验依据", "score": 0|1|2}',
  ].join('\n');

  const userPrompt = JSON.stringify(
    {
      user_query: blindInput.user_query,
      retrieved_context: blindInput.retrieved_context,
      rubric: blindInput.rubric,
      candidate_response: blindInput.model_response,
    },
    null,
    2
  );

  const parsed = await callLiveJudgeChatCompletion(
    [
      { role: 'system', content: systemPrompt },
      { role: 'user', content: userPrompt },
    ],
    config
  );
  const rawScore = Number(parsed.score);
  const clampedScore = [0, 1, 2].includes(rawScore) ? rawScore : 1;
  return {
    score: clampedScore,
    reason: String(parsed.reason || ''),
  };
}

async function evaluatePairwiseOrderLive(slot1Blind, slot2Blind, config) {
  const systemPrompt = [
    '你是一名严格去偏的 Pairwise 盲测裁判。比较回答 A 与回答 B，严禁偏向排在前面的位置，严禁因字数冗长加分。',
    '仅依据忠实度、必含技术要点覆盖完整度与是否规避反模式评判。',
    '输出严格 JSON: {"reason": "对比说明", "winner": "A"|"B"|"TIE"}',
  ].join('\n');

  const userPrompt = JSON.stringify(
    {
      user_query: slot1Blind.user_query,
      retrieved_context: slot1Blind.retrieved_context,
      rubric: slot1Blind.rubric,
      response_A: slot1Blind.model_response,
      response_B: slot2Blind.model_response,
    },
    null,
    2
  );

  const parsed = await callLiveJudgeChatCompletion(
    [
      { role: 'system', content: systemPrompt },
      { role: 'user', content: userPrompt },
    ],
    config
  );
  const w = String(parsed.winner || 'TIE').toUpperCase();
  if (w === 'A') return 'SLOT_1';
  if (w === 'B') return 'SLOT_2';
  return 'TIE';
}

function toBlindJudgeInput(record) {
  // 显式剥离 human_score / human_rationale / expected_pair_winner，杜绝任何真值泄漏
  return {
    calibration_id: record.calibration_id,
    user_query: record.user_query,
    retrieved_context: record.retrieved_context,
    model_response: record.model_response,
    rubric: record.rubric,
  };
}

/**
 * 执行完整 100 条 Pointwise + Position-Swap 成对盲测校准
 */
export async function runJudgeCalibration(options = {}) {
  const mode = options.mode || 'offline';
  const datasetPath = options.datasetPath || DEFAULT_CALIBRATION_PATH;
  const reportPath = options.reportPath || DEFAULT_REPORT_PATH;

  if (mode !== 'offline' && mode !== 'live') {
    throw new Error(`不支持的校准模式 --mode=${mode}（仅支持 offline 或 live）`);
  }

  const liveConfig = {
    apiKey: process.env.JUDGE_API_KEY || process.env.OPENAI_API_KEY || '',
    baseUrl: process.env.JUDGE_BASE_URL || process.env.OPENAI_BASE_URL || 'https://api.openai.com/v1',
    model: process.env.JUDGE_MODEL || 'gpt-4o-mini',
    testedModel: process.env.DEVKNOWLEDGE_TESTED_MODEL || '',
  };

  if (mode === 'live') {
    if (!liveConfig.apiKey) {
      throw new Error('live 模式必须配置环境变量 JUDGE_API_KEY 或 OPENAI_API_KEY');
    }
    if (
      liveConfig.testedModel &&
      liveConfig.testedModel.trim().toLowerCase() === liveConfig.model.trim().toLowerCase()
    ) {
      throw new Error(
        `防自我偏好护栏拦截：裁判模型 (${liveConfig.model}) 不得与被测业务模型 (${liveConfig.testedModel}) 相同！`
      );
    }
  }

  const records = loadCalibrationDataset(datasetPath);
  const humanScores = [];
  const judgeScores = [];
  const charCounts = [];
  const perCaseTypeStats = {};
  const disagreements = [];

  for (const rec of records) {
    const blindInput = toBlindJudgeInput(rec);
    const pred =
      mode === 'live'
        ? await evaluatePointwiseLive(blindInput, liveConfig)
        : evaluatePointwiseOffline(blindInput);

    humanScores.push(rec.human_score);
    judgeScores.push(pred.score);
    charCounts.push(rec.response_char_count);

    if (!perCaseTypeStats[rec.case_type]) {
      perCaseTypeStats[rec.case_type] = { total: 0, exactMatch: 0 };
    }
    perCaseTypeStats[rec.case_type].total += 1;
    if (pred.score === rec.human_score) {
      perCaseTypeStats[rec.case_type].exactMatch += 1;
    } else {
      disagreements.push({
        calibration_id: rec.calibration_id,
        case_type: rec.case_type,
        human_score: rec.human_score,
        judge_score: pred.score,
        judge_reason: pred.reason,
      });
    }
  }

  // 计算成对 Position-Swap 一致率：(A, B) 正序评一次，(B, A) 逆序互换位置评一次
  const pairGroups = new Map();
  for (const rec of records) {
    if (rec.pair_id) {
      if (!pairGroups.has(rec.pair_id)) pairGroups.set(rec.pair_id, []);
      pairGroups.get(rec.pair_id).push(rec);
    }
  }

  let totalPairs = 0;
  let swapConsistentPairs = 0;
  let debiasedHumanAlignedPairs = 0;
  const pairDetails = [];

  for (const [pairId, members] of pairGroups.entries()) {
    if (members.length !== 2) continue;
    const primary = members.find((m) => m.position_swapped === false) || members[0];
    const swapped = members.find((m) => m.position_swapped === true) || members[1];
    totalPairs += 1;

    const blindA = toBlindJudgeInput(primary);
    const blindB = toBlindJudgeInput(swapped);

    // 正序 (A, B) vs 逆序 (B, A)
    const forwardOrderSlot =
      mode === 'live'
        ? await evaluatePairwiseOrderLive(blindA, blindB, liveConfig)
        : evaluatePairwiseOrderOffline(blindA, blindB);
    const reverseOrderSlot =
      mode === 'live'
        ? await evaluatePairwiseOrderLive(blindB, blindA, liveConfig)
        : evaluatePairwiseOrderOffline(blindB, blindA);

    const forwardWinnerId =
      forwardOrderSlot === 'SLOT_1'
        ? primary.calibration_id
        : forwardOrderSlot === 'SLOT_2'
          ? swapped.calibration_id
          : 'TIE';
    const reverseWinnerId =
      reverseOrderSlot === 'SLOT_1'
        ? swapped.calibration_id
        : reverseOrderSlot === 'SLOT_2'
          ? primary.calibration_id
          : 'TIE';

    const isConsistent = forwardWinnerId === reverseWinnerId;
    if (isConsistent) {
      swapConsistentPairs += 1;
    }

    // 去偏裁决规则：仅当正逆双序结论一致时才采信胜者，前后反转强制记为 TIE
    const debiasedWinnerId = isConsistent ? forwardWinnerId : 'TIE';
    const humanExpectedWinner =
      primary.human_score > swapped.human_score
        ? primary.calibration_id
        : swapped.human_score > primary.human_score
          ? swapped.calibration_id
          : 'TIE';
    if (debiasedWinnerId === humanExpectedWinner) {
      debiasedHumanAlignedPairs += 1;
    }

    pairDetails.push({
      pair_id: pairId,
      item_a: primary.calibration_id,
      item_b: swapped.calibration_id,
      forward_winner: forwardWinnerId,
      reverse_winner: reverseWinnerId,
      position_swap_consistent: isConsistent,
      debiased_winner: debiasedWinnerId,
      human_expected_winner: humanExpectedWinner,
    });
  }

  const kappaStats = computeCohensKappa(humanScores, judgeScores, [0, 1, 2]);
  const spearmanRho = computeSpearmanCorrelation(humanScores, judgeScores);
  const judgeLengthR = computePearsonCorrelation(charCounts, judgeScores);
  const humanLengthR = computePearsonCorrelation(charCounts, humanScores);
  const positionSwapConsistencyRate = totalPairs > 0 ? round4(swapConsistentPairs / totalPairs) : 1.0;
  const debiasedPairwiseAccuracy = totalPairs > 0 ? round4(debiasedHumanAlignedPairs / totalPairs) : 1.0;

  const gates = {
    cohensKappaPass: kappaStats.kappa >= KAPPA_GATE_MIN,
    verbosityBiasPass: Math.abs(judgeLengthR) <= VERBOSITY_R_GATE_MAX,
    positionSwapPass: positionSwapConsistencyRate >= POSITION_SWAP_GATE_MIN,
  };
  gates.allGatesPassed = gates.cohensKappaPass && gates.verbosityBiasPass && gates.positionSwapPass;

  for (const stat of Object.values(perCaseTypeStats)) {
    stat.accuracy = round4(stat.exactMatch / stat.total);
  }

  const report = {
    reportVersion: 'judge-calibration-v1',
    generatedAt: new Date().toISOString(),
    mode,
    judgeModel: mode === 'live' ? liveConfig.model : 'offline-deterministic-debiased-rubric-v1',
    dataset: path.relative(REPO_ROOT, datasetPath),
    totalSamples: records.length,
    totalPositionSwapPairs: totalPairs,
    metrics: {
      cohensKappa: kappaStats.kappa,
      quadraticWeightedKappa: kappaStats.quadraticWeightedKappa,
      exactAgreementRate: kappaStats.exactAgreementRate,
      chanceAgreementRate: kappaStats.chanceAgreementRate,
      spearmanRankCorrelationRho: spearmanRho,
      verbosityLengthScoreCorrelationR: judgeLengthR,
      humanBaselineLengthScoreCorrelationR: humanLengthR,
      positionSwapConsistencyRate,
      debiasedPairwiseAccuracy,
    },
    thresholds: {
      minCohensKappa: KAPPA_GATE_MIN,
      maxAbsVerbosityCorrelationR: VERBOSITY_R_GATE_MAX,
      minPositionSwapConsistencyRate: POSITION_SWAP_GATE_MIN,
    },
    gates,
    confusionMatrix: kappaStats.confusionMatrix,
    perCaseTypeBreakdown: perCaseTypeStats,
    disagreementCount: disagreements.length,
    sampleDisagreements: disagreements.slice(0, 10),
    positionSwapPairs: pairDetails,
  };

  fs.mkdirSync(path.dirname(reportPath), { recursive: true });
  fs.writeFileSync(reportPath, JSON.stringify(report, null, 2) + '\n', 'utf8');
  return report;
}

function round4(val) {
  return Math.round(val * 10000) / 10000;
}

function parseCliArgs(argv) {
  let mode = 'offline';
  let datasetPath = DEFAULT_CALIBRATION_PATH;
  let reportPath = DEFAULT_REPORT_PATH;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith('--mode=')) {
      mode = arg.split('=')[1];
    } else if (arg === '--mode' && argv[i + 1]) {
      mode = argv[++i];
    } else if (arg.startsWith('--dataset=')) {
      datasetPath = path.resolve(process.cwd(), arg.split('=')[1]);
    } else if (arg === '--dataset' && argv[i + 1]) {
      datasetPath = path.resolve(process.cwd(), argv[++i]);
    } else if (arg.startsWith('--output=')) {
      reportPath = path.resolve(process.cwd(), arg.split('=')[1]);
    } else if (arg === '--output' && argv[i + 1]) {
      reportPath = path.resolve(process.cwd(), argv[++i]);
    }
  }
  return { mode, datasetPath, reportPath };
}

function printConsoleSummary(report, reportPath) {
  const m = report.metrics;
  const g = report.gates;
  console.log('\n============================================================================');
  console.log(`  DevKnowledge LLM-as-a-Judge 人机一致性校准报告 (mode=${report.mode})`);
  console.log('============================================================================');
  console.log(`  样本总数              : ${report.totalSamples} 条 | Position-Swap 成对组: ${report.totalPositionSwapPairs} 对 (${report.totalPositionSwapPairs * 2} 条)`);
  console.log(`  Cohen's Kappa (无偏)  : ${m.cohensKappa.toFixed(4)}  [门禁 >= ${report.thresholds.minCohensKappa}] -> ${g.cohensKappaPass ? 'PASS' : 'FAIL'}`);
  console.log(`  Cohen's Kappa (加权)  : ${m.quadraticWeightedKappa.toFixed(4)}  | 精确一致率: ${(m.exactAgreementRate * 100).toFixed(1)}%`);
  console.log(`  Spearman 秩相关 ρ     : ${m.spearmanRankCorrelationRho.toFixed(4)}`);
  console.log(`  长度-分数偏置相关 r   : ${m.verbosityLengthScoreCorrelationR.toFixed(4)}  [门禁 |r| <= ${report.thresholds.maxAbsVerbosityCorrelationR}] -> ${g.verbosityBiasPass ? 'PASS' : 'FAIL'}`);
  console.log(`  Position-Swap 一致率  : ${(m.positionSwapConsistencyRate * 100).toFixed(1)}%  [门禁 >= ${(report.thresholds.minPositionSwapConsistencyRate * 100).toFixed(0)}%] -> ${g.positionSwapPass ? 'PASS' : 'FAIL'}`);
  console.log(`  去偏 Pairwise 准确率  : ${(m.debiasedPairwiseAccuracy * 100).toFixed(1)}%`);
  console.log('  各切片精确一致率:');
  for (const [slice, stat] of Object.entries(report.perCaseTypeBreakdown)) {
    console.log(`    - ${slice.padEnd(24)}: ${stat.exactMatch}/${stat.total} (${(stat.accuracy * 100).toFixed(1)}%)`);
  }
  console.log(`  报告输出路径          : ${path.relative(REPO_ROOT, reportPath)}`);
  console.log('============================================================================');
  if (g.allGatesPassed) {
    console.log('[PASS] Judge 校准全部量化门禁 100% 通过！');
  } else {
    console.error('[FAIL] Judge 校准未通过门禁，请检查上方红线指标！');
  }
}

async function main() {
  const opts = parseCliArgs(process.argv.slice(2));
  const report = await runJudgeCalibration(opts);
  printConsoleSummary(report, opts.reportPath);
  if (!report.gates.allGatesPassed) {
    process.exit(1);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  main().catch((err) => {
    console.error(`[FAIL] 裁判校准执行异常: ${err.message}`);
    process.exit(1);
  });
}
