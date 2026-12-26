#!/usr/bin/env python3
"""
DevKnowledge 离线 Ragas TestsetGenerator 合成评测集生成与防偏置转换脚本

设计依据：docs/agent-evolution/02-rag-and-eval-system.md 第 4.4 节「防偏置四步构建流程」
核心能力：
1. 知识图谱 + Evol-Instruct 多维演化：基于 docs/test-data/ 14 篇 Android & React Native 技术文档，
   按配比组合 SingleHopSpecific / MultiHopSpecific / MultiHopAbstract 三类合成器。
2. 自定义真实开发者 Persona：注入 Android 架构师、Jetpack Compose 工程师、React Native 跨端开发者、
   移动端性能与测试排障工程师四类口语化与场景化提问视角，缓解词面过拟合偏置。
3. 异构模型防自评护栏 + 相似度去重（阈值默认 0.85）：支持 Embedding 余弦相似度与字符 N-Gram Jaccard
   双轨去重，自动与存量 golden-v1.jsonl / golden-v2.jsonl 比对剔除重复题与空泛不可回答题。
4. Schema 转换与原文引文锚定：自动匹配 docs/test-data/ 真实章节标题（heading）与逐字证据行（evidence_quote），
   输出严格符合 evals/schemas/eval-sample.schema.json 的待双盲复核草稿（synthetic_draft.jsonl）。

用法示例：
  # 1) 真调异构强模型离线合成 60 条草稿（需配置 OPENAI_API_KEY，可选 OPENAI_BASE_URL）
  python3 evals/python/generate_synthetic_testset.py --size 60 --model gpt-4o

  # 2) 本地离线干跑自检（零 API 调用，验证 14 篇语料扫描、相似度去重器与 Schema 转换管道）
  python3 evals/python/generate_synthetic_testset.py --dry-run
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DOCS_DIR = REPO_ROOT / "docs" / "test-data"
DEFAULT_OUTPUT_PATH = REPO_ROOT / "evals" / "datasets" / "synthetic_draft.jsonl"
DEFAULT_EXISTING_DATASETS = (
    REPO_ROOT / "evals" / "datasets" / "golden-v1.jsonl",
    REPO_ROOT / "evals" / "datasets" / "golden-v2.jsonl",
)
HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)\s*$")
CODE_FENCE_RE = re.compile(r"^(`{3,}|~{3,})")


@dataclass(frozen=True)
class SectionSlice:
    """单篇 Markdown 文档切出的章节快照，用于合成后精确回填 heading 与逐字 evidence_quote。"""

    filename: str
    heading: str
    lines: tuple[str, ...]
    raw_text: str


@dataclass(frozen=True)
class DeveloperPersonaSpec:
    """自定义开发者画像定义（同时兼容 Ragas Persona 对象构造与本地 Dry-Run 校验）。"""

    name: str
    role_description: str


DEVELOPER_PERSONAS: tuple[DeveloperPersonaSpec, ...] = (
    DeveloperPersonaSpec(
        name="Android 架构与稳定性工程师",
        role_description=(
            "熟悉 Java 17 与 Kotlin 协程，重点关注 ViewModel 生命周期安全、Room 离线优先单一数据源（SSOT）、"
            "Retrofit/OkHttp 连接池与拦截器脱敏，提问常带具体线上 ANR、内存泄漏或并发竞态排障场景。"
        ),
    ),
    DeveloperPersonaSpec(
        name="Jetpack Compose 与现代导航开发者",
        role_description=(
            "正在将传统 XML/Fragment 迁移到 Compose Material 3 与 Navigation 2.8 类型安全路由，"
            "常追问重组优化（derivedStateOf、稳定 key）、副作用选型及协程虚拟时钟单元测试写法。"
        ),
    ),
    DeveloperPersonaSpec(
        name="React Native 跨端全栈工程师",
        role_description=(
            "从 Web React 转向 React Native 0.76 新架构，常口语化对比 Web DOM/CSS 与 RN 原生组件，"
            "关注 React Navigation 7 认证流、Zustand 5 + MMKV 同步持久化与 TanStack Query v5 乐观更新。"
        ),
    ),
    DeveloperPersonaSpec(
        name="移动端高帧率动画与原生桥接专家",
        role_description=(
            "专注 60/120fps 列表与手势体验，常询问 FlashList 单元格复用串状态问题、"
            "Reanimated 3 UI Worklet 跨线程 runOnJS 崩溃排障以及 TurboModules Codegen 强类型契约。"
        ),
    ),
)


def parse_markdown_sections(docs_dir: Path) -> dict[str, list[SectionSlice]]:
    """扫描 docs/test-data/ 下所有 Markdown 文档并按 H2/H3 标题提取原文行，供逐字证据锚定。"""
    if not docs_dir.is_dir():
        raise FileNotFoundError(f"未找到测试语料目录: {docs_dir}")

    corpus: dict[str, list[SectionSlice]] = {}
    for md_path in sorted(docs_dir.glob("*.md")):
        content = md_path.read_text(encoding="utf-8").replace("\r\n", "\n")
        current_heading = md_path.stem
        buffer: list[str] = []
        sections: list[SectionSlice] = []
        in_fence = False

        for raw_line in content.split("\n"):
            stripped = raw_line.strip()
            if CODE_FENCE_RE.match(stripped):
                in_fence = not in_fence

            heading_match = None if in_fence else HEADING_RE.match(raw_line)
            if heading_match:
                if buffer:
                    sections.append(
                        SectionSlice(
                            filename=md_path.name,
                            heading=current_heading,
                            lines=tuple(buffer),
                            raw_text="\n".join(buffer),
                        )
                    )
                    buffer = []
                current_heading = heading_match.group(2).strip()
            else:
                if stripped:
                    buffer.append(raw_line)

        if buffer:
            sections.append(
                SectionSlice(
                    filename=md_path.name,
                    heading=current_heading,
                    lines=tuple(buffer),
                    raw_text="\n".join(buffer),
                )
            )
        corpus[md_path.name] = sections

    if not corpus:
        raise ValueError(f"测试语料目录为空: {docs_dir}")
    return corpus


def load_existing_queries(dataset_paths: Iterable[Path]) -> list[str]:
    """加载已入库黄金集的全部历史提问，避免合成草稿与存量金标撞题。"""
    queries: list[str] = []
    for path in dataset_paths:
        if not path.is_file():
            continue
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line:
                continue
            record = json.loads(line)
            turns = record.get("turns") or []
            merged = " ".join(t.get("user_query", "").strip() for t in turns if t.get("user_query"))
            if merged:
                queries.append(merged)
    return queries


def char_ngrams(text: str, n: int = 3) -> set[str]:
    """提取归一化中英文字符 N-Gram 集合（同时提取英文技术标识符词元），用于快速近似度过滤。"""
    normalized = re.sub(r"\s+", "", text.lower())
    if not normalized:
        return set()
    if len(normalized) <= n:
        return {normalized}
    grams = {normalized[i : i + n] for i in range(len(normalized) - n + 1)}
    for ident in re.findall(r"[a-z][a-z0-9_.-]{2,}", text.lower()):
        grams.add(f"id:{ident}")
    return grams


def jaccard_similarity(a: set[str], b: set[str]) -> float:
    if not a or not b:
        return 0.0
    union_size = len(a | b)
    return len(a & b) / union_size if union_size else 0.0


def cosine_similarity(vec_a: Sequence[float], vec_b: Sequence[float]) -> float:
    if len(vec_a) != len(vec_b) or not vec_a:
        return 0.0
    dot = sum(x * y for x, y in zip(vec_a, vec_b))
    norm_a = math.sqrt(sum(x * x for x in vec_a))
    norm_b = math.sqrt(sum(y * y for y in vec_b))
    if norm_a == 0.0 or norm_b == 0.0:
        return 0.0
    return dot / (norm_a * norm_b)


def deduplicate_candidates(
    candidates: Sequence[dict[str, Any]],
    existing_queries: Sequence[str],
    similarity_threshold: float = 0.85,
    embedding_fn: Any | None = None,
) -> tuple[list[dict[str, Any]], int]:
    """
    双层相似度去重过滤器：
    1) 剔除空问题、空答案或长度过短（< 10 字符）的低质噪声；
    2) 计算字符 3-Gram + 技术标识符 Jaccard 相似度；若提供 embedding_fn 则叠加向量余弦相似度；
    3) 任一相似度 > similarity_threshold（默认 0.85）即判定为重复题予以剔除。
    """
    accepted: list[dict[str, Any]] = []
    dropped = 0

    accepted_grams: list[set[str]] = [char_ngrams(q) for q in existing_queries]
    accepted_vecs: list[list[float]] = []
    if embedding_fn is not None and existing_queries:
        accepted_vecs.extend(embedding_fn(list(existing_queries)))

    candidate_queries = [str(item.get("user_input", "")).strip() for item in candidates]
    candidate_vecs: list[list[float]] = []
    if embedding_fn is not None and candidate_queries:
        candidate_vecs = embedding_fn(candidate_queries)

    for idx, item in enumerate(candidates):
        query = candidate_queries[idx]
        reference = str(item.get("reference", "")).strip()
        if len(query) < 10 or len(reference) < 12:
            dropped += 1
            continue

        q_grams = char_ngrams(query)
        max_lex_sim = max((jaccard_similarity(q_grams, prev) for prev in accepted_grams), default=0.0)
        max_vec_sim = 0.0
        if candidate_vecs and accepted_vecs:
            max_vec_sim = max(
                (cosine_similarity(candidate_vecs[idx], prev_vec) for prev_vec in accepted_vecs),
                default=0.0,
            )

        if max(max_lex_sim, max_vec_sim) > similarity_threshold:
            dropped += 1
            continue

        accepted.append(item)
        accepted_grams.append(q_grams)
        if candidate_vecs:
            accepted_vecs.append(candidate_vecs[idx])

    return accepted, dropped


def infer_doc_scope_meta(filenames: Sequence[str]) -> tuple[str, str]:
    """根据命中的语料文件名推断 kb_scope.language 与 kb_scope.framework。"""
    has_android = any(name.startswith("android-") for name in filenames)
    has_rn = any(name.startswith("rn-") or name.startswith("react-native-") for name in filenames)
    if has_android and has_rn:
        return "typescript", "cross-stack"
    if has_rn:
        return "tsx", "react-native"
    java_docs = {"android-jetpack-viewmodel.md", "android-room-database.md", "android-retrofit-networking.md"}
    if all(name in java_docs for name in filenames):
        return "java", "android-jetpack"
    return "kotlin", "android-jetpack"


def anchor_verbatim_sources(
    reference_contexts: Sequence[str],
    query: str,
    corpus: dict[str, list[SectionSlice]],
    need_multi_hop: bool,
) -> list[dict[str, Any]]:
    """
    将 Ragas 产出的 reference_contexts 映射回 docs/test-data/ 中 100% 逐字存在的
    (filename, heading, evidence_quote, relevance_grade) 四元组。
    """
    query_grams = char_ngrams(query)
    context_joined = "\n".join(reference_contexts)
    context_grams = char_ngrams(context_joined) if context_joined else query_grams

    scored_sections: list[tuple[float, SectionSlice]] = []
    for sections in corpus.values():
        for sec in sections:
            sec_grams = char_ngrams(f"{sec.heading} {sec.raw_text}")
            score = 0.65 * jaccard_similarity(context_grams, sec_grams) + 0.35 * jaccard_similarity(
                query_grams, sec_grams
            )
            # 若 Ragas 上下文直接包含该节的某行原文，赋予精确锚定加分
            if context_joined and any(len(line.strip()) >= 16 and line.strip() in context_joined for line in sec.lines):
                score += 0.50
            if score > 0.02:
                scored_sections.append((score, sec))

    scored_sections.sort(key=lambda pair: pair[0], reverse=True)
    target_count = 2 if need_multi_hop else 1
    chosen: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str]] = set()

    for rank_idx, (_, sec) in enumerate(scored_sections):
        key = (sec.filename, sec.heading)
        if key in seen_keys:
            continue
        # 挑选该章节中最具信息量且非纯围栏符号的一行真实原文作为逐字 evidence_quote
        best_line = ""
        best_line_score = -1.0
        for raw_line in sec.lines:
            candidate_line = raw_line.strip()
            if len(candidate_line) < 10 or CODE_FENCE_RE.match(candidate_line):
                continue
            if candidate_line.startswith("|") and "---" in candidate_line:
                continue
            line_score = jaccard_similarity(query_grams | context_grams, char_ngrams(candidate_line))
            if context_joined and candidate_line in context_joined:
                line_score += 1.0
            if line_score > best_line_score:
                best_line_score = line_score
                best_line = candidate_line

        if not best_line and sec.lines:
            best_line = sec.lines[0].strip()
        if not best_line:
            continue

        seen_keys.add(key)
        chosen.append(
            {
                "filename": sec.filename,
                "heading": sec.heading,
                "evidence_quote": best_line,
                "relevance_grade": 3 if rank_idx == 0 else 2,
            }
        )
        if len(chosen) >= max(target_count, min(3, len(reference_contexts))):
            break

    return chosen


def convert_ragas_row_to_eval_sample(
    row: dict[str, Any],
    seq_num: int,
    corpus: dict[str, list[SectionSlice]],
) -> dict[str, Any] | None:
    """将 Ragas Testset 单行记录转换为符合 eval-sample.schema.json (Draft 2020-12) 的评测样本草稿。"""
    query = str(row.get("user_input", "")).strip()
    reference_answer = str(row.get("reference", "")).strip()
    synthesizer_name = str(row.get("synthesizer_name", "single_hop")).lower()
    raw_contexts = row.get("reference_contexts") or []
    if isinstance(raw_contexts, str):
        raw_contexts = [raw_contexts]

    is_multi_hop = "multi_hop" in synthesizer_name or len(raw_contexts) >= 2
    category = "multi_hop_reasoning" if is_multi_hop else "single_hop_fact"
    difficulty = "hard" if "abstract" in synthesizer_name else ("medium" if is_multi_hop else "easy")

    expected_sources = anchor_verbatim_sources(raw_contexts, query, corpus, need_multi_hop=is_multi_hop)
    if not expected_sources:
        return None
    if category == "multi_hop_reasoning" and len(expected_sources) < 2:
        category = "single_hop_fact"

    involved_docs = list(dict.fromkeys(src["filename"] for src in expected_sources))
    language, framework = infer_doc_scope_meta(involved_docs)

    return {
        "sample_id": f"dk-syn-draft-{seq_num:03d}",
        "version": "2.0-draft",
        "category": category,
        "difficulty": difficulty,
        "source": "ragas_synthetic_verified",
        "kb_scope": {
            "docs": involved_docs,
            "language": language,
            "framework": framework,
        },
        "turns": [
            {
                "turn_index": 1,
                "user_query": query,
            }
        ],
        "ground_truth": {
            "should_abstain": False,
            "expected_sources": expected_sources,
            "reference_answer": reference_answer,
            "required_facts": [src["evidence_quote"] for src in expected_sources[:2]],
        },
        "tags": [
            framework,
            "ragas-evol-instruct",
            "pending-double-blind-review",
        ],
        "notes": (
            f"synthesizer={synthesizer_name}; 离线合成草稿，合入 golden-v2.jsonl 前须完成双盲人工校准 "
            "(检查是否遗漏同义答案章节并手工补充 L3 编译断言与 L4 同域未覆盖对抗样本)。"
        ),
        "created_by": "ragas-testset-generator",
        "verified_by": "PENDING_HUMAN_REVIEW",
    }


def guard_heterogeneous_generator_model(generator_model: str) -> None:
    """防自评偏置护栏：禁止使用与被测线上业务小模型完全同源的模型自己给自己出题。"""
    tested_model = os.environ.get("DEVKNOWLEDGE_TESTED_MODEL", "").strip().lower()
    if tested_model and tested_model == generator_model.strip().lower():
        raise RuntimeError(
            f"检测到合成器模型 ({generator_model}) 与被测业务模型 ({tested_model}) 相同！"
            "请切换异构强模型（如 gpt-4o / claude-3-5-sonnet）出题以消除自我偏好偏置。"
        )


def run_ragas_generation(
    docs_dir: Path,
    testset_size: int,
    llm_model: str,
    embedding_model: str,
) -> tuple[list[dict[str, Any]], Any]:
    """调用 Ragas TestsetGenerator（知识图谱 + Evol-Instruct + 自定义 Persona）生成原始合成集。"""
    guard_heterogeneous_generator_model(llm_model)

    if not os.environ.get("OPENAI_API_KEY"):
        raise EnvironmentError(
            "未检测到环境变量 OPENAI_API_KEY。真调 Ragas 合成需配置异构强模型密钥，或使用 --dry-run 验证离线转换链路。"
        )

    from langchain_community.document_loaders import DirectoryLoader, TextLoader
    from langchain_openai import ChatOpenAI, OpenAIEmbeddings
    from ragas.testset import TestsetGenerator
    from ragas.testset.persona import Persona
    from ragas.testset.synthesizers import (
        MultiHopAbstractQuerySynthesizer,
        MultiHopSpecificQuerySynthesizer,
        SingleHopSpecificQuerySynthesizer,
    )

    loader = DirectoryLoader(
        str(docs_dir),
        glob="**/*.md",
        loader_cls=TextLoader,
        loader_kwargs={"encoding": "utf-8"},
    )
    langchain_docs = loader.load()

    generator_llm = ChatOpenAI(model=llm_model, temperature=0.3)
    generator_embeddings = OpenAIEmbeddings(model=embedding_model)

    ragas_personas = [
        Persona(name=spec.name, role_description=spec.role_description)
        for spec in DEVELOPER_PERSONAS
    ]

    generator = TestsetGenerator.from_langchain(
        llm=generator_llm,
        embedding_model=generator_embeddings,
        persona_list=ragas_personas,
    )

    # Evol-Instruct 演化分布：35% 单跳具体场景 + 35% 多跳跨块具体关联 + 30% 多跳抽象架构对比
    query_distribution = [
        (SingleHopSpecificQuerySynthesizer(llm=generator_llm), 0.35),
        (MultiHopSpecificQuerySynthesizer(llm=generator_llm), 0.35),
        (MultiHopAbstractQuerySynthesizer(llm=generator_llm), 0.30),
    ]

    testset = generator.generate_with_langchain_docs(
        documents=langchain_docs,
        testset_size=testset_size,
        query_distribution=query_distribution,
    )
    df = testset.to_pandas()
    records = df.to_dict(orient="records")
    return records, generator_embeddings.embed_documents


def build_dry_run_mock_rows() -> list[dict[str, Any]]:
    """构造离线干跑自检样本（含 1 条故意重复的近似问句以验证 > 0.85 去重拦截器）。"""
    return [
        {
            "user_input": "在 Jetpack Compose 列表页中为什么推荐用 collectAsStateWithLifecycle 配合 derivedStateOf 控制回到顶部按钮？",
            "reference": (
                "collectAsStateWithLifecycle 能在宿主退至后台低于 STARTED 时自动暂停 StateFlow 收集省电；"
                "derivedStateOf 则仅在 firstVisibleItemIndex 跨越阈值的布尔结果翻转时才触发重组，避免每帧滚动重绘。"
            ),
            "reference_contexts": [
                "val uiState by uiStateFlow.collectAsStateWithLifecycle()",
                "derivedStateOf { listState.firstVisibleItemIndex > 3 }",
            ],
            "synthesizer_name": "multi_hop_specific_query_synthesizer",
        },
        {
            # 故意构造与上一条高度重合的近似重复问句，验证去重过滤器生效
            "user_input": "在 Jetpack Compose 列表页里为什么推荐用 collectAsStateWithLifecycle 配合 derivedStateOf 控制回到顶部按钮呢？",
            "reference": "避免滚动期间每帧重复重组并在后台暂停流收集。",
            "reference_contexts": ["derivedStateOf { listState.firstVisibleItemIndex > 3 }"],
            "synthesizer_name": "single_hop_specific_query_synthesizer",
        },
        {
            "user_input": "TanStack Query v5 在 React Native 中做点赞或收藏乐观更新时，onMutate 和 onError 各需要执行哪些关键步骤？",
            "reference": (
                "onMutate 需先调用 queryClient.cancelQueries 取消在途请求，再用 getQueryData 保存旧快照并通过 setQueryData 乐观写入；"
                "onError 读取快照精确回滚，最后在 onSettled 中调用 invalidateQueries 与服务端对账。"
            ),
            "reference_contexts": [
                "await queryClient.cancelQueries({ queryKey: detailKey })",
                "queryClient.invalidateQueries({ queryKey: detailKey })",
            ],
            "synthesizer_name": "single_hop_specific_query_synthesizer",
        },
    ]


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="DevKnowledge 离线 Ragas 合成评测集生成器")
    parser.add_argument("--docs-dir", type=Path, default=DEFAULT_DOCS_DIR, help="Markdown 测试语料目录")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT_PATH, help="输出草稿 JSONL 路径")
    parser.add_argument("--size", type=int, default=60, help="目标合成样本条数（默认 60）")
    parser.add_argument("--model", type=str, default="gpt-4o", help="异构强生成模型名称")
    parser.add_argument(
        "--embedding-model",
        type=str,
        default="text-embedding-3-small",
        help="知识图谱聚类与语义去重 Embedding 模型",
    )
    parser.add_argument(
        "--similarity-threshold",
        type=float,
        default=0.85,
        help="去重相似度上限阈值（默认 0.85）",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="零外部 API 干跑模式：扫描全部语料并自测去重器与 Schema 转换管道（不落盘污染正式数据集）",
    )
    args = parser.parse_args(argv)

    corpus = parse_markdown_sections(args.docs_dir)
    existing_queries = load_existing_queries(DEFAULT_EXISTING_DATASETS)
    total_sections = sum(len(v) for v in corpus.values())
    print(
        f"[1/4] 已加载语料目录 {args.docs_dir}: 共 {len(corpus)} 篇 Markdown 文档, "
        f"{total_sections} 个章节切片; 存量去重基线题库 {len(existing_queries)} 条。"
    )

    if args.dry_run:
        raw_rows = build_dry_run_mock_rows()
        embed_fn = None
        print(f"[2/4] Dry-Run 模式已启用：加载 {len(raw_rows)} 条内置演化测试样本（含近似重复题探测）。")
    else:
        print(
            f"[2/4] 启动 Ragas TestsetGenerator (model={args.model}, size={args.size}, "
            f"personas={len(DEVELOPER_PERSONAS)})..."
        )
        raw_rows, embed_fn = run_ragas_generation(
            docs_dir=args.docs_dir,
            testset_size=args.size,
            llm_model=args.model,
            embedding_model=args.embedding_model,
        )

    deduped_rows, dropped_count = deduplicate_candidates(
        candidates=raw_rows,
        existing_queries=existing_queries,
        similarity_threshold=args.similarity_threshold,
        embedding_fn=embed_fn,
    )
    print(
        f"[3/4] 相似度去重完成 (threshold={args.similarity_threshold}): "
        f"原始 {len(raw_rows)} 条 -> 保留 {len(deduped_rows)} 条 (剔除重复/低质 {dropped_count} 条)。"
    )

    converted_samples: list[dict[str, Any]] = []
    for idx, row in enumerate(deduped_rows, start=1):
        sample = convert_ragas_row_to_eval_sample(row, seq_num=idx, corpus=corpus)
        if sample is not None:
            converted_samples.append(sample)

    if args.dry_run:
        if len(converted_samples) != 2 or dropped_count < 1:
            print("[FAIL] Dry-Run 自检异常：去重器或原文证据锚定未达预期！", file=sys.stderr)
            return 1
        print(
            f"[4/4] [PASS] Dry-Run 转换自检通过：成功锚定 {len(converted_samples)} 条符合 "
            "eval-sample.schema.json 的样本（全部 expected_sources 逐字命中 docs/test-data/）。"
        )
        return 0

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w", encoding="utf-8") as fp:
        for sample in converted_samples:
            fp.write(json.dumps(sample, ensure_ascii=False) + "\n")

    print(
        f"[4/4] 已输出 {len(converted_samples)} 条待人工双盲复核草稿至: {args.output}\n"
        "      下一步可运行: node evals/scripts/validate_dataset.mjs --file "
        f"{args.output} --no-ratio-check"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
