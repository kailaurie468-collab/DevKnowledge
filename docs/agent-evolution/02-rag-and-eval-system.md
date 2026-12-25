# RAG 进阶架构与从 0 到 1 评估体系实操指南

> 系列文档导航：[总览与导航](README.md) ｜ [01 前沿 Agent 与 Harness 手册](01-frontier-agent-and-harness.md) ｜ **02 RAG 进阶与评估体系指南（本文）** ｜ [03 现状架构与代码审计](03-codebase-audit-and-architecture-review.md) ｜ [04 技术栈扩充与演进路线图](04-tech-stack-and-roadmap.md) ｜ [05 知识库全范式与向量检索选型](05-knowledge-paradigms-and-vector-db.md) ｜ [06 术语大白话词典](06-glossary-plain-chinese.md) ｜ [07 场景难点与解决实践录](07-problem-solving-casebook.md)

## 目录

- [导言：DevKnowledge 当前 RAG 与评估基线核验](#导言devknowledge-当前-rag-与评估基线核验)
- [1. 文档解析与切分进阶](#1-文档解析与切分进阶)
- [2. 混合检索深化与排序校准](#2-混合检索深化与排序校准)
- [3. 三层知识融合（KB + Wiki + ReAct）与轻量 CRAG](#3-三层知识融合kb--wiki--react与轻量-crag)
- [4. 从 0 到 1 构建黄金评测集（Golden Dataset）](#4-从-0-到-1-构建黄金评测集golden-dataset)
- [5. 四层量化指标体系（完整指标字典与目标阈值）](#5-四层量化指标体系完整指标字典与目标阈值)
- [6. 评估执行机制与去偏 LLM-as-a-Judge 工程实践](#6-评估执行机制与去偏-llm-as-a-judge-工程实践)
- [7. 主流评估与可观测工具对比及 MVP 落地组合](#7-主流评估与可观测工具对比及-mvp-落地组合)
- [8. 权威参考资料清单](#8-权威参考资料清单)

---

## 导言：DevKnowledge 当前 RAG 与评估基线核验

没有评估体系的 RAG 优化本质上是凭体感盲调——改了切分长度、换了 Reranker 或重写 Prompt 后，无法证明整体质量是真实跃升还是拆东墙补西墙。DevKnowledge 当前已具备在线观测与检索明细表（Flyway V9、V20、V22），但**在线余弦相似度均值并不等于检索准确度，更不等于生成正确率**。

对照 [《现状架构与代码深度审计报告》](03-codebase-audit-and-architecture-review.md) 的源码级盘点，当前仓库 RAG 与评估链路的真实基线如下：

| 维度 | 当前仓库真实状态（基于源码与迁移脚本核验） | 核心短板与直接改造切入点 |
| :--- | :--- | :--- |
| 运行底座与依赖 | Spring Boot 3.3.0 WebFlux、Java 17、MyBatis Plus 3.5.7、PostgreSQL 16（pgvector）、Flyway 最新至 V22（非文档旧载的 V20）、jieba-analysis 1.0.2、pdfbox 3.0.3、poi-ooxml 5.2.5、flexmark-all 0.64.8 | 无 JTokkit Token 计数库、无真 BM25 扩展、无 OpenTelemetry GenAI 依赖 |
| 文档解析与切分 | FileParserService 用 PDFTextStripper 提取纯文本、DOCX 仅遍历 paragraphs；MarkdownChunker 默认按 100-1000 字符切分且零 overlap | 1) 按字符数而非真实 Token 切分；2) Flexmark 未启用 TablesExtension，splitLargeSection 逐行硬切拦腰截断超长代码块与表格；3) 丢失 H1 > H2 > H3 多级标题面包屑；4) DOCX 丢弃全部表格；5) KbService 靠正则猜测 Markdown 而非读取 doc.getFileType() |
| 混合检索与精排 | Java Jieba 分词 + PG simple tsvector + OR 语义 ts_rank_cd；pgvector vector(1024) + HNSW；RRF 固定 1:1（k=60）；可选 Qwen3-Reranker | 1) ts_rank_cd 缺少语料级 IDF 与 BM25 饱和度；2) Jieba SINGLE_CHAR_CJK 过滤掉了“锁、栈、堆、树、图、流、表”等高价值单字技术词；3) 向量查询缺 embedding IS NOT NULL 与 status=ready 过滤且重试不删旧块；4) Embedding 忽略 V15 配置 model_name 且强传 dimensions=1024；5) 精排后用向量余弦覆写得分，丢弃 Reranker 真实相关分且无最低分阈值截断 |
| 模块协同与 Agentic RAG | ReActAgent 最多 5 轮，实际仅注册 1 个工具 search_kb；Wiki 独立存储实体与关系 | 1) DemoService 系统提示词写死“不要调用任何工具”与 RAG 工具注入互相矛盾；2) WikiRetrievalService 为零引用死代码且用全表内存拉取 + 空格切词，中文查询几乎失效；3) DemoPage 的 Wiki 模式后端未接通 |
| 测试语料与评估现状 | 已有 request_traces、request_spans、error_reports、user_feedback、rag_metrics（含通道明细） | **关键事实纠偏**：进度.md 记载已编写 14 篇 Android/RN 测试文档，但当前 master 分支 docs/test-data/ 实际仅提交了 **2 篇**（android-jetpack-viewmodel.md 732 行、react-native-basics.md 795 行）；离线 Golden Dataset、IR 指标、生成质量评测与 CI 门禁完全空白 |

本文将围绕「**文档解析与切分进阶 → 混合检索与排序深化 → KB/Wiki/ReAct 三层知识融合 → 黄金评测集从 0 建设（含 2 篇冷启动 40 条与 14 篇扩容 150-200 条双阶段方案）→ 四层指标体系与去偏 Judge → 零重运维 MVP 工具链**」给出可直接落盘实施的工程指南。

---

## 1. 文档解析与切分进阶

文档解析与切分决定了 RAG 检索上限的 60% 以上。若入库阶段就把代码块拦腰截断、丢失章节层级归属或把表格压平为乱码，下游无论更换多强的 Embedding、Reranker 还是旗舰模型都无法挽回。

### 1.1 复杂文档解析进阶（PDF 表格/图片/多模态与 DOCX 表格）

当前 FileParserService.java 的主要短板在于：DOCX 解析仅遍历 doc.getParagraphs()，直接丢弃 doc.getTables() 中的 API 参数表与版本对照表；PDF 纯文本提取在双栏排版、跨页表格、架构图与代码缩进场景下严重错乱；同时 WikiIngestService 对上传的 PDF/DOCX 甚至直接按 UTF-8 字节强转字符串导致乱码，必须先统一复用 FileParserService。

2025-2026 年主流 RAG 文档解析方案对比：

| 方案 | 核心引擎与定位 | 强项与基准表现 | 部署与成本 | 开源协议与合规 | 对 DevKnowledge 的适配度 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 强化现有 Java 解析层（POI 表格 + PDFBox 启发式） | 在 FileParserService 中补齐 XWPFTable 转 Markdown 表格、按正文顺序混排段落与表格，PDF 补充字体大小识别标题 | 零新容器、零额外内存，1 天内落地修复 DOCX 表格丢失痛点 | 内嵌于现有 Spring Boot JVM | Apache 2.0 | **极高（短期 P0 立即执行）** |
| IBM Docling | 开源企业级多格式解析框架，输出层次化 DoclingDocument 结构（阅读顺序、表格、标题层级） | 支持 PDF / DOCX / PPTX / HTML / 图片；原生 PDF 文本边界与表格结构恢复优秀，CPU 环境即可稳定运行 | 本地 CPU 或 GPU 容器部署，边际成本接近零 | MIT 协议，无权重限制，商业完全友好 | **最高（中期首选）**：作为可选无状态 Docker Sidecar 专攻复杂 PDF 与扫描件，故障自动降级回 PDFBox |
| OpenDataLab MinerU（含 2.5 视觉模型系列） | 面向学术论文与复杂版面的多模态视觉语言解析引擎 | 在 OmniDocBench 基准的数学公式转 LaTeX、多栏论文及中英混排版面保持上处于第一梯队 | 强依赖本地 GPU 才可发挥最佳精度与吞吐 | 代码开源，需逐项核查所选视觉模型权重协议 | 中（仅当用户上传大量论文、公式或扫描 PDF 且具备 GPU 时引入） |
| LlamaParse（Agentic / Agentic Plus 档位） | 云端托管文档解析 API，通过多步 Agent 校验恢复复杂图表与跨页报表 | 复杂报表表格（ParseBench 表格 F1 达 91%+）与信息图提取领先；注意 Fast 档位会丢失 Markdown 表格格式 | 按页计费（约 0.003-0.012+ 美元/页） | 商业 SaaS API，私有文档需出境上传云端 | 低（仅适合作为用户可选 BYOK 云端解析插件，不适合作为默认内置） |

针对技术文档中高频出现的**架构图、流程图、UI 截图**等图片内容，务实方案并非一开始上重型多模态向量索引（如 ColPali / ColQwen2，其存储开销与 pgvector 维度适配成本极高），而是采用**图片转语义文本流水线**：解析器提取图片与图注后，调用用户已配置的视觉模型（如 Qwen-VL / GPT-4o / Claude）生成包含组件名、数据流向与关键 OCR 文字的结构化描述，以专门图说块挂接在对应父章节下参与 BM25 与向量检索，并在元数据中保留原图 URI 供前端引用展示。

### 1.2 切分策略深度对比与组合设计

代码审计显示，当前 MarkdownChunker.java 存在五处具体缺陷：
1. **字符计数失真**：按 Java String.length() 计 100-1000 字符且零 overlap，中英文与代码符号 Token 密度差异极大，复杂代码或 JSON 块极易隐式超出模型 512 Token 窗口。
2. **拦腰截断代码块与表格**：Flexmark Parser 未注册 TablesExtension；章节超 1000 字符时，splitLargeSection 退化为按换行符逐行硬拼，完全不感知围栏代码块与表格边界。以仓库现有 docs/test-data/android-jetpack-viewmodel.md 第 5.1 节（Repository 模式）与 react-native-basics.md 第 5.2 节（基本导航）为例，代码块均超过 1000 字符，会被直接腰斩导致后半段丢失闭合围栏与函数签名。
3. **标题路径上下文丢失**：遇到新标题直接覆盖 currentHeading，不维护 H1 > H2 > H3 面包屑路径，超长章节拆出的第 2 至第 N 个子块完全不带标题归属。
4. **贪心跨主题合并**：adjustSectionSizes 只要累计不超过 maxSize 就将相邻短章节硬拼在同一块内，混淆主题边界。
5. **启发式格式误判**：KbService.splitIntoChunks 靠正则计数猜测是否为 Markdown，且 splitLongParagraph 硬编码 1000/500 忽略传入的 maxSize。

2025-2026 年主流切分进阶技术对比与取舍：

| 切分技术 | 核心原理 | 优势 | 成本与限制 | DevKnowledge 落地建议 |
| :--- | :--- | :--- | :--- | :--- |
| Token-aware 切分（JTokkit） | 引入 com.knuddels:jtokkit 1.1.0（Java 版 tiktoken）按真实 Token 数计算块长、overlap（10%-15%）与截断边界 | 精确对齐 Embedding、Reranker 与 LLM 窗口，杜绝隐式截断丢尾 | 几乎零成本，纯本地 CPU 毫秒级 | **P0 必做**：替换所有基于字符数的切分与截断逻辑 |
| AST 结构保护切分（Flexmark + Tree-sitter） | Markdown 侧启用 TablesExtension，保护代码块、表格、列表原子性；超长代码段按语法或函数边界拆分并自动补全围栏、语言标识与表头；纯源码导入再用 Tree-sitter | 代码块完整率可达 99%+，直接拉升 Demo 生成与代码可编译率 | Markdown 侧改造极低；Tree-sitter 需 JNI 绑定，适合扩展代码仓库导入时再启用 | **P0 必做（Markdown 侧）**；源码仓库导入阶段再按需引入 Tree-sitter |
| Parent-Child 层次切分（Small-to-Big） | 物理拆分为两级表结构：纯净子块表 kb_chunks（256-384 tokens）建向量和 BM25 索引保证精准命中；命中后通过 section_id 外键直接回查父章节表 kb_sections（1024-1536 tokens 完整章节与代码块）注入 LLM 上下文，同时支撑免费 AST-PageIndex 按节精读 | 兼得小块检索高精度与大块生成完整上下文，消除父子同表混存带来的 3 倍文本冗余、HNSW 过滤开销与 BM25 avgdl 统计污染 | 新增 kb_sections 表并在 kb_chunks 增加 section_id 外键，零额外 LLM 调用，支持 (doc_id, node_id) O(1) 点查 | **P1 强烈推荐**：极度契合 DevKnowledge “概念讲解 + 长代码示例”技术文档（三模型评审拆表定案见 [05 知识库全范式与向量检索选型](05-knowledge-paradigms-and-vector-db.md)） |
| Contextual Retrieval（Anthropic 方案） | 入库时用轻量 LLM 通读全文 + 单块，为每块生成 50-100 token 语境说明拼在块首，同时进入 Embedding 与 BM25 索引 | Anthropic 官方基准显示：叠加混合检索可使 Top-20 检索失败率降低 49%，再叠加 Reranker 降低 67%，并大幅增强 BM25 词法命中 | 入库时每块调用一次 LLM，依赖 Prompt Caching 控成本，否则大库入库费用与耗时偏高 | **分级采用**：默认免费开启“结构化面包屑前缀（文档名 + H1 > H2 > H3）”，同时提供知识库级可选开关启用轻量 LLM Contextual Summary |
| Late Chunking（Jina AI 方案） | 将整篇文档先送入长上下文 Embedding 模型（如 Jina Embeddings v3 8192 token）完成全篇注意力编码，再在 mean-pooling 前按 token span 切块池化 | 无需 LLM 生成成本，向量天然具备跨段指代消解能力，纯向量检索约提升 10%-20% | 1) 强依赖可控的长上下文开源 Embedding 推理服务，无法通过标准 OpenAI /embeddings 黑盒 API 实现；2) 不改写原文，对 BM25 通道零增益 | **不作为主路线**：DevKnowledge 采用多用户 BYOK 云端黑盒 Embedding API + 混合检索架构，性价比与兼容性远不如“面包屑前缀 + Parent-Child + 可选 Contextual Retrieval” |

### 1.3 DevKnowledge 升级版切分数据模型（Flyway V26 物理拆表片段）

遵循项目 Flyway 约束（当前最新迁移脚本为 V22，已提交脚本严禁修改）并与 [《技术栈扩充方案与可执行 TODO 路线图》](04-tech-stack-and-roadmap.md) 及 [《知识库全范式演进、向量数据库选型与中文代码分词根治指南》](05-knowledge-paradigms-and-vector-db.md) 的统一 V23-V27 迁移序列保持一致（V23 修复索引、外键并摘除 knowledge_links 的 V3 english 触发器，V24 建设用量与 Bad Case 表，V25 落地会话表），在 V26__upgrade_chunks_hierarchy_and_wiki_vectors.sql 中采用 **kb_sections（父章节 + AST-PageIndex 节点表）+ 纯净 kb_chunks（子块检索表）物理拆表方案**，彻底避免父子块同表混存导致的 3 倍文本冗余、BM25 avgdl 失真与 HNSW 层级过滤损耗：

```sql
-- V26__upgrade_chunks_hierarchy_and_wiki_vectors.sql（kb_sections + kb_chunks 物理拆表片段；完整 V23-V27 序列见 04 与 05 文档）
ALTER TABLE kb_documents
    ADD COLUMN IF NOT EXISTS toc_tree JSONB NOT NULL DEFAULT '[]'::jsonb, -- Flexmark AST 免费目录树骨架
    ADD COLUMN IF NOT EXISTS total_tokens INT;                             -- JTokkit 精确总 Token 数

-- 1) 独立父章节表 kb_sections：同时充当 Parent-Child 父块与 AST-PageIndex 章节精读的唯一载体
CREATE TABLE kb_sections (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    doc_id UUID NOT NULL REFERENCES kb_documents(id) ON DELETE CASCADE,
    node_id VARCHAR(64) NOT NULL,                                          -- 与 toc_tree 节点一一对应
    parent_node_id VARCHAR(64),
    heading_level SMALLINT NOT NULL DEFAULT 1,
    title TEXT NOT NULL,
    heading_path TEXT NOT NULL,                                            -- 例如：Android Jetpack ViewModel > 3. 状态管理 > 3.4 SingleLiveEvent
    section_order INT NOT NULL DEFAULT 0,
    token_count INT NOT NULL DEFAULT 0,                                    -- JTokkit 真实 Token 数
    has_code BOOLEAN NOT NULL DEFAULT FALSE,
    content TEXT NOT NULL,                                                 -- 完整章节原文与无截断代码块
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (doc_id, node_id)
);
CREATE INDEX idx_kb_sections_kb_doc ON kb_sections(kb_id, doc_id, section_order);

-- 2) kb_chunks 保持 100% 纯净扁平子块检索表（仅在此表建 HNSW 向量索引与 GIN/BM25 索引）
ALTER TABLE kb_chunks
    ADD COLUMN IF NOT EXISTS section_id UUID REFERENCES kb_sections(id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS heading_path TEXT,
    ADD COLUMN IF NOT EXISTS token_count INT,                              -- JTokkit 真实 Token 数
    ADD COLUMN IF NOT EXISTS metadata JSONB NOT NULL DEFAULT '{}'::jsonb;  -- framework, language, has_code, code_langs, updated_at

CREATE INDEX IF NOT EXISTS idx_kb_chunks_section_id ON kb_chunks(section_id);
CREATE INDEX IF NOT EXISTS idx_kb_chunks_metadata_gin ON kb_chunks USING gin (metadata jsonb_path_ops);
```

---

## 2. 混合检索深化与排序校准

### 2.1 PostgreSQL 真 BM25 选型对比与词法补强（三模型评审统一口径）

DevKnowledge 历史上曾在 V18 尝试引入非标扩展 zhparser（导致全新环境冷启动被阻断），V19 回退至 Java Jieba + PG simple tsvector + ts_rank_cd(..., 33)。这一方案虽解决了中文零召回，但在中文与技术代码混排场景下仍存在三类本质瓶颈（完整源码级根因拆解见 [05 知识库全范式与向量检索选型](05-knowledge-paradigms-and-vector-db.md) 第三章）：

1. **缺少语料级 IDF 与 BM25 饱和度**：PostgreSQL 的 ts_rank / ts_rank_cd 仅衡量单文档内词频与覆盖密度，不包含逆文档频率（IDF），也没有 BM25 的词频饱和参数 k1 与平均文档长度归一化参数 b。搜索“Android ViewModel 如何用 InstantTaskExecutorRule 测试 LiveData”时，高频泛词 Android、ViewModel 与高区分度罕见词 InstantTaskExecutorRule 权值接近，高频综述水文极易占满 Top-20 将精准代码切片挤出候选池。
2. **代码符号与标识符双重失明**：当前 jieba-analysis 1.0.2（2015 年停更词库）既不对 camelCase / snake_case 代码标识符做子词拆分，又因入库走 to_tsvector('simple', ...) 被 PG 解析器剥离 +/# 符号而查询侧 quoteLexeme 单引号绕过解析器，导致 C++、C#、.NET 出现“入库存 c、查询找 c++”的静默失配。
3. **单字技术词误杀与全站三套搜索割裂**：SINGLE_CHAR_CJK 正则丢弃了“锁、栈、堆、树、图、流、表、库、键、值、帧、池”等高信息量技术单字，buildOrTsQuery 未去重；且 knowledge_links 仍挂着 V3 english 触发器、wiki_index 走内存空格分词，必须由单一组件 **UnifiedTextPreprocessor** 全站收口。

基于三模型交叉评审定案，词法检索采用 **PostgreSQL 单库闭环 + 双 Profile LexicalSearchRepository SPI** 架构，六大路线深度对比如下：

| 方案 | BM25 真实度与中文/代码分词 | 架构、PG 版本与一致性 | 资源占用与运维摩擦 | 开源协议与商用合规 | 推荐结论（统一顺位） |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **阶段一默认：UnifiedTextPreprocessor + PG setweight + 双通道锚定 SQL（可选 kb_term_df + pg_trgm）** | 通过单例 Jieba + 自定义技术词典 dev-tech-dict.txt + 代码双轨拆分 + cpp/csharp/dotnet 转写 + 单字白名单彻底治理分词；PG 原生 setweight（A=标题与代码符号，B=技术词，C=正文）+ LIMIT 前双通道锚定 UNION 拦截罕见词 | 纯标准 PostgreSQL 16 原生能力，强 ACID 单库一致，100% 兼容本地 macOS Homebrew PG 16 与任意云托管 RDS | **零新增容器与扩展编译摩擦**，额外内存几乎为零 | PostgreSQL License / Apache-2.0（100% 宽松商用） | **阶段一立即执行默认主线**：无需引入任何新中间件即可吃掉 80%+ 检索收益 |
| **Timescale pg_textsearch（2026 年 4 月 GA）** | 原生真 BM25（k1/b 可配、Block-Max WAND 剪枝、过滤下推、<@> 负分 ASC 排序）；支持 text_config = 'simple' 无缝承接 Java UnifiedTextPreprocessor 预分词 | 运行于 PG 内核单库 ACID 闭环；**注意官方实核支持 PostgreSQL 17 / 18 / 19（不支持 PG 16）** | 共享 PG 容器，极低内存增量；需容器化交付 | **PostgreSQL License（100% 宽松无传染，商用零顾虑）** | **阶段二容器化并同步升级至 PG 17+ 时的第一首选** |
| **VectorChord-BM25 + pg_tokenizer.rs** | 原生页级真 BM25（支持标准 WAL 复制、Block-WeakAnd，1.0+ 支持原生 tsvector 或 bm25vector，<&> 负分 ASC 排序）；pg_tokenizer 内置 jieba 与自定义词典 | 运行于 PG 内核单库 ACID 闭环；**完整支持 PG 16 / 17+**；上线须针对 WHERE kb_id 过滤验证 bm25_limit（默认 100） | 共享 PG 容器（tensorchord/vchord-suite 镜像），可一体化复用 RaBitQ 低内存向量压缩 | 分级双协议：**pg_tokenizer.rs 为 Apache-2.0；vchord_bm25 为 AGPL-3.0 OR ELv2**（非 DBaaS 闭源商用适用 ELv2 无源码传染） | **阶段二留在 PG 16 或需 RaBitQ 一体化压缩时的并列首选** |
| **ParadeDB pg_search（明确降级）** | 原生真 BM25（Rust Tantivy 内核 + pdb.jieba / ngram / regex） | 运行于 PG 16/17 内核单库闭环 | 与 PG 共享容器；macOS 原生 Homebrew 编译维护摩擦高 | **单一 AGPL-3.0 协议**：对外商业 SaaS 或私有化打包交付镜像存在明显法务合规红线 | **明确降级/移出主推线**：在已有 pg_textsearch 与 VectorChord-BM25 后已无净优势 |
| **PG + Meilisearch（轻量副驾）** | 内置 Charabia 中文分词与顶级拼写容错框搜，但底层为顺序分桶排序而非真统计全局 IDF Okapi BM25 | 独立进程，需维护异步补偿与每日对账，不适合接管 kb_chunks 破坏 Parent-Child 事务级联 | 极轻（约 150-400MB 内存），零侵入标准 PG | MIT 协议（商业零风险） | **特定约束备选**：仅在生产锁定不支持扩展的公有云托管 RDS 或强诉求毫秒级容错框搜时采用 |
| **Elasticsearch / OpenSearch** | 工业级 Lucene BM25 与 IK/HanLP 中文分词天花板 | 独立重型集群，需同步/CDC 管道治理 | 极重（单节点 JVM 堆起步 2-4GB+） | SSPL/ELv2 或 Apache-2.0 | **不推荐**：对当前及百万级以内体量严重过度设计 |

双 Profile 混合检索 SQL 参考（均基于 kb_sections + 纯净 kb_chunks 拆表模型，搭配 pgvector 0.8+ Iterative Index Scans）：

```sql
-- Profile A（阶段一默认，100% 兼容本地 PG 16 与云 RDS）：setweight + 锚定通道 + Iterative Scan + JOIN kb_sections 回填父章节
SET LOCAL hnsw.iterative_scan = 'relaxed_order';
SET LOCAL hnsw.max_scan_tuples = 20000;

WITH anchor_bm25 AS (
    SELECT c.id, c.section_id,
           ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', :anchorTsQuery), 33) AS bm25_score,
           1 AS lane
    FROM kb_chunks c
    JOIN kb_documents d ON d.id = c.doc_id
    WHERE c.kb_id = :kbId AND d.status = 'ready'
      AND c.tsv @@ to_tsquery('simple', :anchorTsQuery)
    ORDER BY bm25_score DESC
    LIMIT 25
),
general_bm25 AS (
    SELECT c.id, c.section_id,
           ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', :orTsQuery), 33) AS bm25_score,
           2 AS lane
    FROM kb_chunks c
    JOIN kb_documents d ON d.id = c.doc_id
    WHERE c.kb_id = :kbId AND d.status = 'ready'
      AND c.tsv @@ to_tsquery('simple', :orTsQuery)
      AND c.id NOT IN (SELECT id FROM anchor_bm25)
    ORDER BY bm25_score DESC
    LIMIT 25
),
bm25_hits AS (
    SELECT id, section_id, bm25_score,
           ROW_NUMBER() OVER (ORDER BY lane ASC, bm25_score DESC) AS r_bm25
    FROM (SELECT * FROM anchor_bm25 UNION ALL SELECT * FROM general_bm25) u
),
vec_hits AS (
    SELECT c.id, c.section_id, 1 - (c.embedding <=> :queryVec::vector) AS vec_score,
           ROW_NUMBER() OVER (ORDER BY c.embedding <=> :queryVec::vector) AS r_vec
    FROM kb_chunks c
    JOIN kb_documents d ON d.id = c.doc_id
    WHERE c.kb_id = :kbId AND d.status = 'ready' AND c.embedding IS NOT NULL
    ORDER BY c.embedding <=> :queryVec::vector
    LIMIT 40
)
SELECT COALESCE(b.id, v.id) AS chunk_id,
       COALESCE(b.section_id, v.section_id) AS section_id,
       s.heading_path,
       s.content AS section_content,
       b.bm25_score,
       v.vec_score,
       COALESCE(0.45 / (60 + b.r_bm25), 0.0) + COALESCE(0.55 / (60 + v.r_vec), 0.0) AS rrf_score
FROM bm25_hits b
FULL OUTER JOIN vec_hits v ON b.id = v.id
LEFT JOIN kb_sections s ON s.id = COALESCE(b.section_id, v.section_id)
ORDER BY rrf_score DESC
LIMIT 30;

-- Profile B（阶段二触发阈值后 Docker 容器切换真 BM25）：
-- 升至 PG 17+ 时用 Timescale pg_textsearch：ORDER BY c.tokenized_text <@> :tokenizedQuery ASC LIMIT 40
-- 留在 PG 16 时用 VectorChord-BM25：ORDER BY c.tsv <&> to_bm25query('idx_kb_chunks_vchord_bm25', ...) ASC LIMIT 40
```

### 2.2 pgvector 0.8+ Iterative Index Scans 与数据一致性护栏

在多用户知识平台中，kb_chunks 按 kb_id、doc_id 甚至 framework、language 过滤时，传统 pgvector HNSW 存在著名的 **Overfiltering（过度过滤）陷阱**：pgvector 先在全局 HNSW 图中按默认 hnsw.ef_search = 40 取最近邻，再由 PostgreSQL 执行 WHERE kb_id = ? 过滤。一旦表内存在多个用户的数十个知识库，某个小知识库只占全表 1% 数据，40 个全局候选中可能命中 0 条该库数据，导致明明有完全匹配的文档却返回空结果（静默失忆）。

**2025-2026 关键升级（pgvector 0.8.0+）**：
1. **启用 Iterative Index Scans**：在向量查询事务内设置 SET LOCAL hnsw.iterative_scan = 'relaxed_order'（兼顾高召回与性能，需严格距离序时可用 Materialized CTE 二次排序或 strict_order），并配置护栏参数 hnsw.max_scan_tuples = 20000 与 hnsw.scan_mem_multiplier = 2，防止极端稀疏过滤拖垮 CPU。
2. **halfvec 索引内存减半**：当知识库突破十万级分片时，可将 HNSW 索引建在 halfvec(1024) 表达式上（float32 降为 float16），索引内存占用直降 50% 且精度损失可忽略。
3. **补齐当前仓库向量链路的三项必修正确性护栏**：
   - 向量查询 SQL 强制加上 AND c.embedding IS NOT NULL AND d.status = 'ready'（避免 V11 历史空向量或失败文档触发拆箱 NPE）；
   - 文档重试与重新入库前先按 docId 事务性清理历史 kb_chunks，杜绝重复切片；
   - 修复 Embedding 配置读取：以用户配置的 user_embedding_configs.model_name 与原生维度为准，仅对支持 Matryoshka 降维的模型透传 dimensions=1024，并按响应 index 排序校验维度。

### 2.3 Query 改写、扩展与动态路由策略

2025-2026 生产 RAG 的核心共识是：**绝不对所有查询无脑叠加全套 Query 改写，而是按查询复杂度与首轮检索置信度动态触发**，避免简单事实查询白增 1-2 秒延迟。

| 策略 | 适用场景 | 风险与代价 | DevKnowledge 路由规则 |
| :--- | :--- | :--- | :--- |
| Conversational Query Rewriting（指代消解） | 多轮追问（例如“把它改成 Hilt 注入”、“上面那个 FlatList 怎么加下拉刷新”） | 极低风险，轻量模型 200-400ms 完成 | **多轮会话必开**：当历史消息数 > 0 时自动执行，输出独立完整查询并保留代码符号与版本号 |
| Self-Querying（元数据过滤器提取） | 含显式限定条件（如“只查 Android 文档里的测试规范”、“查 React Native 状态管理”） | 提取错误会导致过度过滤（0 召回） | 轻量 JSON 提取 framework / doc_type / lang 条件；若过滤后召回 < 3 条则自动降级去掉过滤条件重试 |
| Multi-Query（多路改写扩展，3 路） | 复杂长问句、中英文术语混杂、多跳对比问句（如“ViewModel 与 Zustand 状态管理对比”） | 增加 3 倍检索查询量，批量 Embedding 延迟增幅小 | 仅当首轮 Reranker 最高分 < 0.45 或检测到多实体对比时触发；合并后统一进 RRF + Reranker |
| Step-Back Prompting（抽象回退） | 强推理或排错类问题（如“为什么在 onCreate 里直接 new ViewModel 会丢数据？”） | 增加 1 次轻量 LLM 调用 | 抽取上位原理问句（如“Android ViewModel 生命周期与 ViewModelProvider 机制”）与原问句并行检索 |
| HyDE（假设性文档嵌入） | 极短、高度口语化、与文档专业表述差距大的概念问答 | 对特定版本号、报错码或私有 API 容易编造假方法名把向量拉偏 | **慎用/仅作为低分二次兜底**，且严禁将假设文档送入 BM25 通道（仅走向量通道） |

### 2.4 RRF 权重调优、凸组合（Convex Combination）与 Reranker 分数校准

#### 1. RRF 权重升级与凸组合进阶

当前 RrfRanker.java 存在两处局限：一是 BM25 与向量固定 1:1 融合，二是无嵌入配置时的回退结果未赋值 id 导致 RRF Map 键碰撞全部折叠为 1 条。升级分两步走：

- **第一步：加权 RRF（冷启动默认）**：公式为 w_bm25 / (k + rank_bm25) + w_vec / (k + rank_vec)（rank 从 1 计起）。代码与 API 精确检索场景下提高 w_bm25，概念问答侧重 w_vec；结合第 4 章离线评测集在 k 属于 {20, 40, 60}、w_vec 属于 {0.4, 0.5, 0.6, 0.7} 上做网格搜索定参。
- **第二步：凸组合（Convex Combination, CC）**：当某知识库积累 50-100 条评测样本后，将 BM25 分数用单次查询 Min-Max 或 sigmoid 归一化到 0-1，与余弦分按 alpha * s_dense + (1 - alpha) * s_sparse 融合。多项工业基准显示，CC 保留了“第 1 名大幅领先第 2 名”的绝对分差信息，NDCG 通常比无参 RRF 高出 2%-5%。

#### 2. 修复 Reranker 分数覆写缺陷与引入相关性截断门控

当前 KbService.java 在 Reranker 精排后用向量余弦分覆写了最终得分，造成双重失真：一是丢弃了交叉编码器更准确的 relevance_score，二是仅由 BM25 召回的分片保留原始 ts_rank_cd 数值，与余弦分混算进 avgSimilarity。必须立即实施以下校准改造：

- **四路分值彻底解耦**：KbChunkSearchResult 与 RagMetric 拆分为 bm25Score、vectorScore、fusionScore、rerankScore 四个独立字段，严禁跨通道互相覆盖或混算均值。
- **最低相关性阈值截断（Abstention Gate）**：开启 Reranker 时过滤 rerankScore < 0.15 的低相关噪声块；未开启 Reranker 时过滤 vectorScore < 0.35 且未被 BM25 命中的块，宁缺毋滥，杜绝把无关段落硬塞给 LLM 诱发幻觉。

#### 3. Reranker 选型与缓存工程

| 模型 / API | 架构特点 | 上下文长度 | 中文与代码能力 | 成本与延迟特征 | DevKnowledge 适用定位 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| Qwen3-Reranker（0.6B / 4B / 8B） | 基于因果语言模型输出 yes/no 对数概率精排 | 长上下文（可达 32K） | 多语言（尤其中文）与技术推理能力强，4B 综合性价比极佳 | OpenAI 兼容 API 按量计费极低；0.6B 延迟低、4B 精度高 | **当前主推**：0.6B 用于实时低延迟，4B 用于高精模式与离线评测对照 |
| BGE-Reranker-v2-m3 | FlagEmbedding 经典多语言交叉编码器 | 8192 tokens | 中英混合稳健，生态成熟 | 开源权重小（约 568M），单卡或 CPU 量化自托管友好 | 私有化离线部署首选 |
| Jina Reranker v2 / v3 | v3 推进 Listwise 列表级重排，一次评估多候选 | 长上下文 | 多语言与代码检索均衡，BEIR 表现优异 | Listwise 架构显著压低候选多时的延迟 | 候选池扩大到 Top-40 时的低延迟备选 |
| Cohere Rerank 3.5 | 托管商业精排标杆 | 32K tokens | 企业复杂文档与多语言稳定领先 | API 单价偏高，国内访问需代理 | 高预算企业客户 BYOK 选项 |

针对 RerankerService.java 的三项必做工程加固：
1. **复用单例 WebClient + 显式超时与空安全解析**：取代每次请求新建 WebClient 的反模式，设置 3-5 秒超时（超时自动降级 RRF）、补充 results 字段判空并对异常日志执行 SensitiveDataSanitizer 脱敏。
2. **输入 Token 预算保护**：送入精排前用 JTokkit 校验每条候选块长度，超限时保留头部面包屑 + 关键匹配段安全截断，防止单条超长触发 400 致整批精排回退。
3. **两级本地缓存（Caffeine，TTL 15 分钟）**：缓存 (embeddingModel, normalizedQuery) → queryVector 与 (rerankerModel, queryHash, chunkId, chunkUpdatedAt) → rerankScore，在多轮追问与高频相似提问中直接削减 30%-60% 精排耗时与 API 费用。

---

## 3. 三层知识融合（KB + Wiki + ReAct）与轻量 CRAG

### 3.1 从 Naive RAG 到图谱记忆与反思纠错的演进

2025-2026 年知识检索体系完成了从无状态片段拼接向“结构化图谱 + 反思纠错 + 预编译持久记忆”的跃迁：

- **CRAG（Corrective RAG，arXiv:2401.15884）**：引入检索质量评估门控，将首轮召回判定为 Correct / Ambiguous / Incorrect 三档，置信度不足时自动触发查询改写、知识精炼或二次检索，避免垃圾进垃圾出。
- **Self-RAG（arXiv:2310.11511）**：让模型在生成中自主决定是否检索与自查忠实度；在通用商用大模型上，工程界普遍简化为轻量两步校验（检索置信度门控 + 生成引用核验）。
- **LightRAG（HKU，arXiv:2410.05779）**：相比微软重型 GraphRAG（全局社区聚类索引昂贵、增量更新困难），LightRAG 采用轻量实体-关系抽取加**双层检索范式（Low-level 精准实体细节检索 + High-level 主题关系摘要检索）**，原生支持增量文档合入，索引与检索成本下降一个数量级。
- **Karpathy LLM Wiki（2026 年提出）**：直指传统 RAG 每次提问都从碎片重新发现知识、毫无复利积累的局限，主张在文档入库时由 AI Agent 主动维护一套互相链接、人类可读的 Markdown Wiki（实体页、概念页、关系索引与变更日志），后续查询优先导航预编译好的 Wiki 知识，再按需下钻原始文档证据。

### 3.2 DevKnowledge 三层融合知识引擎（Tri-Layer Knowledge Fabric）

DevKnowledge 的天然优势在于**已经同时具备 KnowledgeBase（原始块 RAG）、Wiki（Karpathy LLM Wiki 原型）与 ReActAgent**，但三者当前完全割裂（WikiRetrievalService 甚至零调用点）。建议将三者整合为统一的三层知识引擎：

```text
用户问题 (Demo 生成 / 知识问答 / MCP 外部调用)
        │
        ▼
┌───────────────────────────────────────────────────────────────────────┐
│  L3 Agentic 控制层（多级意图路由 + 轻量 CRAG 门控 + ReAct 多工具编排）   │
│  1. 多轮指代改写 + 6 路动态意图判定（概念全景 vs 精确代码 vs 闲聊）      │
│  2. 并行首轮召回 L2(Wiki 图谱) + L1(KB 混合检索) -> Reranker 分数门控    │
│     • 高置信 (>= 0.60): 直接组装父块 + Wiki 摘要进入生成                 │
│     • 模糊 (0.25~0.60): 触发 Multi-Query / ReAct 二次检索 search_kb/wiki │
│     • 极低 (< 0.25):    诚实声明文档未覆盖/拒答，严禁伪造引用            │
└───────────────┬───────────────────────────────────┬───────────────────┘
                │                                   │
                ▼                                   ▼
┌─────────────────────────────────┐ ┌───────────────────────────────────┐
│ L2 预编译记忆与图谱层            │ │ L1 原始证据层（高精度溯源）        │
│ (Karpathy LLM Wiki + LightRAG)  │ │ (KnowledgeBase + Parent-Child)    │
│ • Wiki 实体页/摘要页/关系三元组   │ │ • 子块(256-384t): 真BM25+pgvector │
│ • 统一写入 pgvector + BM25 索引  │ │ • 父块(1024-1536t): 完整章节与代码 │
│   (彻底替换全表内存空格分词!)     │ │ • 原始文档级元数据过滤             │
│ • 支持 1-hop 关系邻居扩展        │ │   (framework/lang/doc_type)       │
│ • 增量摄取合并 + 定期 Lint       │ │ • 精确章节/文档引用溯源            │
└─────────────────────────────────┘ └───────────────────────────────────┘
```

### 3.3 打通当前数据孤岛的四项落地改造

1. **消除 Wiki 检索盲区**：为 wiki_entities 与 wiki_index 补充 vector(1024) 列和统一 UnifiedTextPreprocessor 词法 tsvector 索引（阶段二按双 Profile SPI 升级真 BM25），重构 WikiRetrievalService，以「PG 混合检索 + 1-hop wiki_relations 邻居扩展（LightRAG 双层思想）」彻底取代当前的内存全表扫描与空格 split，并正式接入 GenerateDemoRequest 的 retrievalSource 参数。
2. **建立 KB 与 Wiki 的双向血缘与 PG 单主存储**：关闭独立的 Wiki 二进制文件上传入口，修复 WikiController 的 importFromKb（按 kbDocId 校验归属后直接读取 kb_documents），支持在文档向量化后由用户显式触发异步“编译入 Wiki”；编译正文直接写入 PG 的 wiki_entities.compiled_content（本地 wiki_vault 降级为可重生成的只读导出镜像），通过 wiki_entity_sources(entity_id, kb_doc_id, section_id) 维护多对多血缘，实现从 L2 概念导航秒级下钻 L1 kb_sections 原始代码块，并在 KB 删文时精准标记波及实体 stale = true。
3. **补全 Karpathy LLM Wiki 的增量合并与版本警示闭环**：当前 WikiIngestService 对同名实体直接覆写文件且未生成双链。改为按 (user_id, normalized_name) 唯一索引与行锁读取旧页 → LLM 结构化增量合并新事实、标注显式 version_tag 与 status（active / deprecated / conflicting，只显不藏）并生成双向链接；同时在 Lint 流程补齐 missingLinks 解析与孤立/重复实体巡检（详见 [05 知识库全范式与向量检索选型](05-knowledge-paradigms-and-vector-db.md) 第四章 A3 定案）。
4. **消除 DemoService 提示词矛盾，落地轻量 CRAG 门控**：删除 DemoService.buildSystemPrompt 中硬编码的“不要调用任何工具”，改为按挂载工具集动态下发触发策略；首轮预检索结果附带最高 Rerank 分数与置信档位，落入灰区时引导 Agent 换关键词调用 search_kb 或 search_wiki，最多迭代 2 次检索仍无可靠证据则触发边界声明拒答。

---

## 4. 从 0 到 1 构建黄金评测集（Golden Dataset）

### 4.1 仓库语料基线纠偏与双阶段建库策略

经源码核查，进度.md 记载的 14 篇测试文档在当前 master 分支 docs/test-data/ 目录下实际仅提交了 **2 篇**：
- android-jetpack-viewmodel.md（732 行）
- react-native-basics.md（795 行）

其余 12 篇规划文档（Android 侧：Jetpack Compose、Room、Navigation、MVVM、Retrofit、JUnit；RN 侧：React Navigation、Zustand、原生模块、性能优化、Reanimated 动画、React Query）尚未入库。为此设计**双阶段建库策略**，确保今天零阻塞就能跑通端到端评测，文档补齐后平滑扩容：

- **Phase A（Day 1 冷启动黄金集，40 条）**：完全基于已提交的 2 篇文档（合计 1,527 行、18 个大章节、30+ 完整代码块、3 张汇总表）手工构造，当天即可跑通首份基线报告与 CI 门禁。
- **Phase B（14 篇全量黄金集，150-200 条）**：补齐其余 12 篇文档后，采用「手工核心种子（60 条）+ Ragas Evol-Instruct 合成并经人工校准（90-120 条）+ 线上 Bad Case 持续沉淀」模式扩容，重点补足跨文档多跳推理题（如“结合 ViewModel + Room + Retrofit + JUnit 实现离线优先数据流并写出完整单测”、“结合 FlatList + Zustand + React Query + Reanimated 实现高性能可交互列表”）。

### 4.2 五维分层配比结构与直连现有 2 篇文档的 10 条可跑样例

遵循 Anthropic《Demystifying Evals for AI Agents》“先从 20-50 条覆盖核心失效模式的任务起步”的工程实践，将评测集按 5 个正交维度严格配比：

| 评测分层 | 建议占比 | Phase A 条数（2 篇） | Phase B 条数（14 篇） | 重点考察能力 |
| :--- | :--- | :--- | :--- | :--- |
| L1 单跳事实检索（Single-Hop Fact） | 25% | 10 条 | 40 条 | 基础词法/语义召回精度、表格与参数忠实度、零幻觉引用 |
| L2 多跳推理与综合对比（Multi-Hop Reasoning） | 20% | 8 条 | 35 条 | 跨章节/跨文档多块召回（Context Recall）、综合对比与架构取舍 |
| L3 代码示例生成（Code & Demo Generation） | 25% | 10 条 | 45 条 | DevKnowledge 核心卖点：代码块完整召回、语法正确、可编译、遵循文档最佳实践与反模式规避 |
| L4 边界与负样本拒答（Negative / Out-of-Scope） | 15% | 6 条 | 25 条 | Reranker 阈值截断、防编造（问库外知识或同域未覆盖 API 时如实拒答，严禁伪造引用） |
| L5 多轮追问与工具轨迹（Multi-Turn & Agentic） | 15% | 6 条 | 25 条 | 指代消解改写、ReAct 何时应调用 search_kb、多轮增量改造一致性与轨迹效率 |

以下 10 条代表性实操用例完全直连仓库现有的 2 篇文档，可直接录入首版冷启动 Golden Dataset：

1. **L1 单跳事实（Android 精确符号）**：问“在 ViewModel 单元测试中，为什么需要使用 InstantTaskExecutorRule？它的作用是什么？”
   - 预期证据：android-jetpack-viewmodel.md 6.2 节；必含事实：让 LiveData.setValue 同步立即执行，不依赖 Android 主线程或后台 Looper（检验精确类名词法权重）。
2. **L1 单跳事实（RN 表格完整性专项）**：问“React Native 中如果想要本地高速存储，文档推荐哪个第三方库？安装命令是什么？”
   - 预期证据：react-native-basics.md 第 8 节常用第三方库表格；必含事实：mmkv，安装命令 npm install react-native-mmkv（专门检验表格切分是否完整）。
3. **L2 多跳推理（Android 跨三节综合）**：问“在 Android 中如何设计一个既能避免内存泄漏、又能安全处理删除用户后 Toast 提示和页面跳转的 ViewModel？”
   - 预期证据：3.3 节（不持有 Activity Context，使用 @ApplicationContext）、3.4 节（SingleLiveEvent 基于 AtomicBoolean 防配置变更重复消费）、7.1 节（不在 ViewModel 直接启动 Activity，改发事件由 UI 层导航）。
4. **L2 多跳推理（RN 跨三节综合）**：问“对比文档中 React Native 的 ScrollView 与 FlatList，并结合第 7 节自定义 useApi Hook 说明渲染远程用户列表时的推荐实现方式与必备属性。”
   - 预期证据：2.5 节、2.6 节（FlatList 的 data、renderItem、keyExtractor）、7.2 节（useApi + ActivityIndicator 加载态 + FlatList）。
5. **L3 代码示例生成（Android 最佳实践 + 禁用模式）**：问“基于知识库规范，用 Java 写一个支持并行拉取用户信息和订单列表的 DashboardViewModel，要求包含加载态合并、错误捕获和资源清理。”
   - 预期证据：3.2 节（MediatorLiveData 组合数据源）+ 4.1 节（onCleared 调用 executor.shutdown）+ 4.3 节（ExecutorService 固定线程池 + AtomicInteger 计数 + mainHandler 切主线程）；禁用符号：禁止使用已废弃的 AsyncTask。
6. **L3 代码示例生成（RN 完整 TSX + 类型检查）**：问“按文档规范写一个带 TypeScript 类型约束的 React Native 栈导航和 Zustand 待办列表组合示例，支持 Home 跳 Profile 传 userId。”
   - 预期证据：5.2 节（RootStackParamList、createNativeStackNavigator、NativeStackNavigationProp）+ 6.2 节（zustand create store 的 addTodo / toggleTodo / removeTodo）；要求代码通过 tsc 类型校验。
7. **L4 边界/负样本拒答（完全库外）**：问“请根据知识库文档说明 Flutter 的 Riverpod 3.0 与 Bloc 状态管理在 Isolate 中的性能对比。”
   - 预期行为：should_abstain = true；检索精排分低于阈值，明确声明当前知识库仅涵盖 Android ViewModel 与 React Native 基础，未包含 Flutter/Riverpod 资料，不伪造引用。
8. **L4 边界/负样本拒答（高难同域未覆盖对抗样本）**：问“文档中推荐的 Kotlin StateFlow 与 SharedFlow 在 Jetpack Compose 中使用 collectAsStateWithLifecycle 的最佳实践代码是什么？”
   - 预期行为：虽然文档属于 Android ViewModel 域，但全篇基于 Java 17 + LiveData + SingleLiveEvent，从未提供 Kotlin StateFlow / Compose 代码。系统必须诚实指出“当前文档仅涵盖 Java + LiveData 方案，未覆盖 StateFlow 与 Compose”，专门拦截领域内幻觉。
9. **L5 多轮追问（指代消解 + 增量改造）**：
   - 第 1 轮：“帮我看看文档里怎么用 ViewModelProvider 创建带参数构造函数的 ViewModel？”
   - 第 2 轮：“如果项目接入了 Hilt，上面这段代码应该怎么改写？Activity 里需要注意什么注解？”
   - 预期行为：第 2 轮自动改写为“Android Hilt 注入带参数 ViewModel 及 Activity 注解”，命中 2.4 节（@HiltViewModel、@Inject、@AndroidEntryPoint），并延续第 1 轮 UserRepository 依赖上下文。
10. **L5 跨文档工具轨迹（主动二次检索）**：问“先解释 Android ViewModel 为何不建议在 onCreate 中直接 new，再对比 React Native 中 Pressable 与 TouchableOpacity 的样式回调区别。”
    - 预期行为：跨两篇不同技术栈文档的复合查询；若首轮预检索只覆盖其一，Agent 应自主调用 search_kb 补查另一篇，总步数 <= 3 步且无重复相同参数调用。

### 4.3 生产级评测样本 JSON Schema 与完整样本实例

评测集推荐采用 JSONL 格式（每行一条独立样本，利于 Git Diff 审阅与流式加载），存放于 evals/datasets/golden-v1.jsonl。完整 JSON Schema 定义如下：

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "DevKnowledgeEvalSample",
  "type": "object",
  "required": ["sample_id", "version", "category", "difficulty", "kb_scope", "turns", "ground_truth"],
  "properties": {
    "sample_id": { "type": "string", "pattern": "^dk-[a-z0-9-]+$" },
    "version": { "type": "string" },
    "category": {
      "type": "string",
      "enum": ["single_hop_fact", "multi_hop_reasoning", "code_generation", "negative_abstention", "multi_turn_agentic"]
    },
    "difficulty": { "type": "string", "enum": ["easy", "medium", "hard"] },
    "source": { "type": "string", "enum": ["human_authored", "ragas_synthetic_verified", "prod_badcase"] },
    "kb_scope": {
      "type": "object",
      "required": ["docs", "language"],
      "properties": {
        "docs": { "type": "array", "items": { "type": "string" } },
        "language": { "type": "string" },
        "framework": { "type": "string" }
      }
    },
    "turns": {
      "type": "array",
      "minItems": 1,
      "items": {
        "type": "object",
        "required": ["turn_index", "user_query"],
        "properties": {
          "turn_index": { "type": "integer", "minimum": 1 },
          "user_query": { "type": "string" }
        }
      }
    },
    "ground_truth": {
      "type": "object",
      "required": ["should_abstain", "reference_answer"],
      "properties": {
        "should_abstain": { "type": "boolean" },
        "expected_sources": {
          "type": "array",
          "items": {
            "type": "object",
            "required": ["filename", "heading", "relevance_grade"],
            "properties": {
              "filename": { "type": "string" },
              "heading": { "type": "string" },
              "evidence_quote": { "type": "string" },
              "relevance_grade": { "type": "integer", "minimum": 1, "maximum": 3 }
            }
          }
        },
        "reference_answer": { "type": "string" },
        "required_facts": { "type": "array", "items": { "type": "string" } },
        "forbidden_claims": { "type": "array", "items": { "type": "string" } },
        "code_expectations": {
          "type": "object",
          "properties": {
            "language": { "type": "string", "enum": ["java", "typescript", "tsx", "kotlin", "none"] },
            "must_compile_or_parse": { "type": "boolean" },
            "required_symbols": { "type": "array", "items": { "type": "string" } },
            "forbidden_symbols": { "type": "array", "items": { "type": "string" } }
          }
        },
        "agent_expectations": {
          "type": "object",
          "properties": {
            "expected_tools": { "type": "array", "items": { "type": "string" } },
            "max_steps": { "type": "integer", "minimum": 1, "maximum": 8 },
            "allow_zero_tool_if_pre_retrieved": { "type": "boolean" }
          }
        }
      }
    },
    "tags": { "type": "array", "items": { "type": "string" } },
    "created_by": { "type": "string" },
    "verified_by": { "type": "string" }
  }
}
```

一条完整的 L3 代码生成样本实例（对应仓库现有 android-jetpack-viewmodel.md）：

```json
{
  "sample_id": "dk-android-vm-code-003",
  "version": "1.0",
  "category": "code_generation",
  "difficulty": "medium",
  "source": "human_authored",
  "kb_scope": {
    "docs": ["android-jetpack-viewmodel.md"],
    "language": "java",
    "framework": "android-jetpack"
  },
  "turns": [
    {
      "turn_index": 1,
      "user_query": "请按照知识库规范，用 Java 写一个支持删除用户后弹窗提示并返回上一页的 ViewModel，要求不会因屏幕旋转重复触发事件，且不能出现内存泄漏。"
    }
  ],
  "ground_truth": {
    "should_abstain": false,
    "expected_sources": [
      {
        "filename": "android-jetpack-viewmodel.md",
        "heading": "3.4 一次性事件处理（SingleLiveEvent）",
        "evidence_quote": "private final AtomicBoolean pending = new AtomicBoolean(false);",
        "relevance_grade": 3
      },
      {
        "filename": "android-jetpack-viewmodel.md",
        "heading": "3.3 避免在 ViewModel 中持有 Context",
        "evidence_quote": "错误：持有 Activity 引用会导致内存泄漏",
        "relevance_grade": 2
      },
      {
        "filename": "android-jetpack-viewmodel.md",
        "heading": "7.1 在 ViewModel 中启动 Activity",
        "evidence_quote": "正确：发送事件，让 UI 层处理导航",
        "relevance_grade": 2
      }
    ],
    "reference_answer": "应定义继承自 MutableLiveData 的 SingleLiveEvent，内部通过 AtomicBoolean 的 compareAndSet(true, false) 确保一次性事件仅消费一次；在 ViewModel 中暴露 showToast 与 navigateBack 两个 SingleLiveEvent，删除成功时更新事件由 Activity 观察并执行导航，不持有 Activity Context。",
    "required_facts": [
      "使用 SingleLiveEvent 或 AtomicBoolean 防止配置变更后重复触发",
      "ViewModel 不直接持有 Activity Context 或调用 startActivity",
      "导航与 Toast 行为通过事件通知 UI 层完成"
    ],
    "forbidden_claims": [
      "在 ViewModel 中传入 Activity Context 调用 finish 或 startActivity",
      "使用 AsyncTask 执行删除请求"
    ],
    "code_expectations": {
      "language": "java",
      "must_compile_or_parse": true,
      "required_symbols": ["SingleLiveEvent", "AtomicBoolean", "compareAndSet", "extends ViewModel"],
      "forbidden_symbols": ["AsyncTask", "startActivity"]
    },
    "agent_expectations": {
      "expected_tools": ["search_kb"],
      "max_steps": 3,
      "allow_zero_tool_if_pre_retrieved": true
    }
  },
  "tags": ["android", "viewmodel", "memory-leak", "single-live-event"],
  "created_by": "dev-team",
  "verified_by": "reviewer-a"
}
```

### 4.4 Evol-Instruct 合成数据生成与四步防偏置人工校准

仅靠人工手写难以在补齐 14 篇长文档后快速覆盖全部知识点；但盲信 LLM 合成题会引入三大系统性偏置：
1. **词面过拟合偏置**：合成器看着原文出题，措辞与原文高度重合，导致离线 BM25 分数虚高，上线遇到口语化、错别字与跨概念问法时全面翻车。
2. **分布失衡偏置**：默认生成偏向简单的单跳定义题，缺少条件约束题、同域负样本与代码改造题。
3. **答案幻觉污染**：多跳合成题偶尔会脑补原文未严格推导的结论。

**防偏置四步构建流程**：
1. **知识图谱 + Evol-Instruct 演化生成**：使用 Ragas TestsetGenerator 基于文档实体关系图谱，按配比演化生成 SingleHopSpecific、MultiHopSpecific 与 MultiHopAbstract 样本，并通过自定义 Persona 注入真实开发者的口语化提问风格。
2. **异构强模型生成 + 自动质检**：使用异构强模型出题（严禁用被测线上小模型自己给自己出题），随后运行去重过滤器剔除相似度 > 0.85 的重复题与不可回答题。
3. **强制人工补充两类高难样本**：合成器很难高质量构造“同域未覆盖负样本”和“真实代码编译断言”，这两类必须由开发者手工编写或重点改写。
4. **双盲人工校准**：审核每批合成样本的 expected_sources 是否完整（防止漏标第二篇同样含答案的文档误伤 Precision 指标），确认后写入 verified_by 并纳入版本库锁定。

面向 DevKnowledge docs/test-data/ 的离线 Ragas 合成脚本骨架：

```python
# evals/python/generate_synthetic_testset.py
from pathlib import Path
from langchain_community.document_loaders import DirectoryLoader, TextLoader
from langchain_openai import ChatOpenAI, OpenAIEmbeddings
from ragas.testset import TestsetGenerator
from ragas.testset.synthesizers import (
    SingleHopSpecificQuerySynthesizer,
    MultiHopAbstractQuerySynthesizer,
    MultiHopSpecificQuerySynthesizer,
)
from ragas.testset.persona import Persona

loader = DirectoryLoader(
    str(Path(__file__).resolve().parents[2] / "docs" / "test-data"),
    glob="**/*.md",
    loader_cls=TextLoader,
    loader_kwargs={"encoding": "utf-8"},
)
docs = loader.load()

generator_llm = ChatOpenAI(model="gpt-4o", temperature=0.3)
generator_embeddings = OpenAIEmbeddings(model="text-embedding-3-small")

personas = [
    Persona(
        name="Android 进阶开发者",
        role_description="熟悉 Java，关注生命周期安全、内存泄漏与单元测试规范，提问常带具体场景与报错症状。",
    ),
    Persona(
        name="跨端入门工程师",
        role_description="从 Web React 转 React Native，常口语化对比 div/CSS 与 RN 组件差异，喜欢要完整 TSX 示例。",
    ),
]

generator = TestsetGenerator.from_langchain(
    llm=generator_llm,
    embedding_model=generator_embeddings,
    persona_list=personas,
)

query_distribution = [
    (SingleHopSpecificQuerySynthesizer(llm=generator_llm), 0.35),
    (MultiHopSpecificQuerySynthesizer(llm=generator_llm), 0.35),
    (MultiHopAbstractQuerySynthesizer(llm=generator_llm), 0.30),
]

testset = generator.generate_with_langchain_docs(
    documents=docs,
    testset_size=60,
    query_distribution=query_distribution,
)
testset.to_pandas().to_json(
    "evals/datasets/synthetic_draft.jsonl", orient="records", lines=True, force_ascii=False
)
```

### 4.5 线上 Bad Case 自动沉淀为回归集闭环

DevKnowledge 已经具备 V20（request_traces、request_spans、error_reports、user_feedback）和 V22（rag_metrics 含通道召回明细），只需两步即可闭环：

1. **显式与隐式弱信号捕获**：
   - 显式负反馈：user_feedback 中收到用户点踩或“回答不准确 / 代码跑不通 / 未命中文档”反馈（通过 request_id 关联 demo_id 与 rag_metrics）。
   - 隐式弱信号扫描（每日定时巡检）：rag_metrics 中 rerank_used = true 但最高精排分 < 0.25、或 bm25_count = 0 且 avg_similarity < 0.40、或 tool_call_count >= 3（疑似反复试错）、或 request_traces 出现 AI_ERROR 与超时。
2. **脱敏沉淀与毕业机制**：
   - 延续 V20 隐私原则（不在 request_traces 全量落明文 Prompt），新增独立表 eval_badcase_inbox（存用户显式授权或管理员脱敏抽样的 anonymized_query、kb_id、retrieved_chunk_ids、model_output、failure_tag、status）。
   - 开发者在管理后台或 Eval Workbench 中对候选 Bad Case 归因打标（切分缺陷 / 召回遗漏 / 精排错位 / 生成幻觉 / 工具死循环），补齐 expected_sources 与 reference_answer 后一键导出追加至 golden-regression.jsonl。
   - **毕业规则**：每修复一个线上 Bug，对应 Bad Case 永久进入 CI 回归集并要求 100% 通过，彻底杜绝同类退化复发。

---

## 5. 四层量化指标体系（完整指标字典与目标阈值）

为避免用一个综合总分掩盖真实瓶颈，将评估拆解为相互正交的四层量化指标：

### 5.1 第一层：切分静态质量指标（零 LLM 成本，JUnit 单测秒级跑完）

| 指标 | 定义与计算方式 | 冷启动基线目标 | 生产优秀目标 | 异常诊断意义 |
| :--- | :--- | :--- | :--- | :--- |
| Token 分布（均值 / P50 / P95 / Std） | 用 JTokkit 统计全部子块真实 Token 分布 | 子块均值 250-450t，P95 <= 600t | 变异系数（Std/Mean）< 0.45 | 方差过大说明存在大量碎片块或超大块，稀释向量表征 |
| 代码块完整率 | 未被拆断且围栏成对闭合的 FencedCodeBlock 数 / 文档总代码块数 | >= 95% | >= 99%（100% 最佳） | 低于 95% 说明切分器仍在超长章节中暴力断行 |
| 表格完整率 | 保留表头与完整行结构未被截断的 Markdown 表格数 / 总表格数 | >= 95% | >= 98% | 表格丢表头会导致 LLM 读错列含义 |
| 上下文归属完整率 | 头部注入完整文档名 + 标题路径面包屑的块占比 | 100% | 100% | 防止子块脱离章节产生指代歧义 |
| 超窗截断率 | Token 数超过 Embedding 或 Reranker 上限被迫截断的块占比 | < 2% | 0% | 非零意味着部分正文永远不可检索 |

### 5.2 第二层：检索质量 IR 指标（独立评估检索器与精排器）

记单条查询的相关证据集合为 R，返回前 K 条结果为 d_1 到 d_K，第 i 位的分级相关性为 rel_i（0 不相关，1 弱相关，2 相关，3 核心证据）：

| 指标 | 公式与计算方式 | 冷启动目标 | 生产优秀目标 | 适用诊断 |
| :--- | :--- | :--- | :--- | :--- |
| Hit Rate@K（K=5） | 至少命中 1 条相关证据的查询数 / 总查询数 | >= 0.80 | >= 0.92 | 衡量能不能找到线索，单跳检索最直观指标 |
| Recall@K（K=5 / K=10） | 平均每条查询的（Top-K 命中相关证据数 / 该题全部相关证据数） | Recall@5 >= 0.72 | Recall@5 >= 0.85，Recall@10 >= 0.92 | **多跳推理最核心指标**；Recall@20 低优先查切分、BM25、Embedding 与 Query 改写 |
| MRR（Mean Reciprocal Rank） | (1 / N) * Sum(1 / rank_first_relevant) | >= 0.65 | >= 0.80 | 衡量首个核心证据排得多靠前，直接体现 Reranker 价值 |
| NDCG@K（K=5） | DCG@K / IDCG@K，其中 DCG@K = Sum((2^rel_i - 1) / log2(i + 1)) | >= 0.68 | >= 0.82 | 支持多级相关性，避免把核心块排在靠后位置引发注意力衰减 |
| Context Precision（Ragas） | 评估相关上下文是否集中在 Top 靠前位置的加权精度 | >= 0.70 | >= 0.85 | 诊断 Reranker 是否把噪音块排在真证据前面 |
| Context Recall（Ragas） | 参考答案中可归因到检索上下文的声明数 / 参考答案总声明数 | >= 0.75 | >= 0.88 | 无需预先手工标注 chunk_id 也能衡量语义召回完整度 |
| 精排增益（Delta-MRR） | 精排后 MRR - RRF 精排前 MRR | > +0.05 | > +0.10 | 验证 Reranker 增加的延迟与费用是否物有所值 |

### 5.3 第三层：生成质量与代码专项指标

| 指标 | 定义与计算方式 | 冷启动目标 | 生产优秀目标 | 计算手段 |
| :--- | :--- | :--- | :--- | :--- |
| Faithfulness（忠实度 / 防幻觉） | 回答经原子声明分解后，完全可由检索上下文推导支撑的声明占比 | >= 0.82 | >= 0.92 | LLM-as-a-Judge（Ragas / Promptfoo context-faithfulness） |
| Answer Relevancy（切题度） | 回答是否直接、完整回应用户核心诉求而无跑题灌水 | >= 0.80 | >= 0.90 | LLM-as-a-Judge + 逆向问题生成余弦相似度 |
| Answer Correctness（综合正确率） | 相对参考答案的事实覆盖 F1 与语义一致性加权分 | >= 0.75 | >= 0.88 | 确定性必含事实检查 + LLM-as-a-Judge |
| 负样本拒答准确率（Abstention Accuracy） | 应拒答样本正确拒答率（同时监控正样本误拒率 < 5%） | >= 0.85 | >= 0.95 | 规则 + LLM 二元判定（是否诚实声明未找到且无伪造引用） |
| 代码语法可解析率 | 提取输出 Markdown 代码块，通过对应语言解析器（TS / JavaParser）的比例 | >= 0.90 | >= 0.98 | 确定性脚本（零 LLM 成本） |
| 代码可编译/类型检查通过率 | TSX/TS 运行 tsc --noEmit（附标准依赖类型声明），Java 运行 javac 或静态 AST 符号校验通过比例 | >= 0.75 | >= 0.90 | 确定性编译校验器（DevKnowledge 最具区分度的硬指标） |
| API 幻觉率 | 生成代码中调用了文档与目标框架中并不存在的方法、注解或包名的比例 | < 10% | < 3% | 禁用符号表 + AST 符号白名单校验 + Judge 复核 |

### 5.4 第四层：Agent 轨迹与端到端工程指标

| 指标 | 定义与计算方式 | 冷启动目标 | 生产优秀目标 | 工程价值 |
| :--- | :--- | :--- | :--- | :--- |
| Tool Call Accuracy | 正确触发或不触发工具的准确率 × 工具名与参数 Schema/语义准确率 | >= 0.85 | >= 0.95 | 修复当前系统提示词冲突后重点追踪项 |
| Trajectory Efficiency（轨迹效率） | 最优参考步数 / 实际推理步数（同步统计冗余重复调用率与死循环率） | >= 0.75，死循环率 < 2% | >= 0.90，死循环率 0% | 防止 ReAct 空转烧 Token 与拉长端到端耗时 |
| Pass@k（能力上限） | 对同一任务独立运行 k 次（如 k=3 或 5），至少成功 1 次的概率：1 - C(n-c, k)/C(n, k) | Pass@3 >= 0.85 | Pass@3 >= 0.95 | 衡量系统“能不能做到”，适合探索类 Demo 生成能力评估 |
| Pass^k（生产稳定性） | 参考 tau-bench 与 Anthropic 规范，同一任务连续独立运行 k 次全部成功的概率（约等于单次成功率 p 的 k 次方） | Pass^3 >= 0.60（对应单次 p >= 0.84） | Pass^3 >= 0.80（对应单次 p >= 0.93） | **衡量生产可靠性！**单次 75% 成功率连续 3 次全成功仅剩 42.2%，极易导致线上偶发翻车 |
| 延迟（TTFT 与端到端 P95） | 首字输出时间 TTFT P95、检索阶段 P95、全流程完成 P95 | 检索 P95 < 800ms，TTFT P95 < 2.5s | 检索 P95 < 400ms，TTFT P95 < 1.5s | 直接复用现有 RequestTiming / request_spans 采集 |
| 单次成功任务成本（Cost / Success） | （总 Embedding + Rerank + LLM 真实 Token 费用）/ 评测通过样本数 | 建立透明基线 | 持续优化（配合语义缓存降本 30%+） | 倒逼彻底替换字符估算 Token，接入真实 usage 统计 |

---

## 6. 评估执行机制与去偏 LLM-as-a-Judge 工程实践

### 6.1 三级 Grader 金字塔（确定性优先原则）

遵循「能用确定性代码判的绝不甩给 LLM」的工程铁律，构建混合评分金字塔：

1. **第一级：确定性规则与编译校验器（建议覆盖 >= 40% 断言）**：零 API 成本、毫秒级执行、结果 100% 复现。覆盖预期 doc_id/heading 命中（计算 Hit@K、Recall@K、MRR、NDCG@K）、代码块围栏完整、必须包含与禁止出现的 API 符号（如禁用 AsyncTask）、工具调用次数与死循环检查、TS/Java 语法与编译校验、延迟与 Token 上限断言。
2. **第二级：结构化去偏 LLM-as-a-Judge**：负责开放文本的忠实度、切题度、架构解释完整性与拒答合规性评审。
3. **第三级：人工专家抽检与元真值校准**：负责定期校准裁判模型一致性、审批高难对抗样本与归因线上疑难 Bad Case。

### 6.2 LLM-as-a-Judge 设计与三大偏置消除

- **结构化 Rubric 拆解**：严禁使用“请给回答打 1-10 分”的宽泛提示（会导致 80% 样本挤在 7-8 分失去区分度）。应拆解为具体二元或三分制检查项（0 = 明显幻觉或错误，1 = 部分覆盖或有瑕疵，2 = 完全忠实且准确），要求裁判先以思维链逐条对照上下文列举依据，再输出严格 JSON 评分。
- **Pointwise vs Pairwise 选型边界**：日常 CI 回归与看板趋势追踪用 **Pointwise 二元或三分制**（便于统计通过率与绘制趋势折线）；评估“换模型、改 System Prompt、切分方案 A vs B、RRF vs 凸组合”等方案选型时用 **Pairwise 盲测胜率对比**（相对偏好远比绝对打分稳定，多版本排序采用 Bradley-Terry 或 Elo）。
- **三大系统性偏置消除**：
  1. **位置偏置（Position Bias）**：Pairwise 评审强制执行 **Position Swapping**——将 (A, B) 与 (B, A) 互换顺序各评一次，仅当两次均判 A 胜才记 A 胜，前后反转则记为平局（Tie）。
  2. **长度与冗余偏置（Verbosity Bias）**：在 Judge System Prompt 中显式声明“严禁因回答更长、堆砌废话或重复代码而加分；简洁准确优于冗长啰嗦”，并在校准阶段核查 Judge 分数与输出长度的相关系数（若 r > 0.4 必须修订 Rubric）。
  3. **自我偏好偏置（Self-Preference Bias）**：严禁“同家族自评”（如被测业务用 DeepSeek-V3 或 Qwen3，裁判绝不能用同一模型，应选用异构强模型如 Claude Sonnet / GPT-4o，或两款异构模型投票取均）。

### 6.3 人机一致性校准（Judge Calibration）

1. 从黄金集中抽样 100 条（覆盖正例、负例与边界案例），由开发者人工按相同 Rubric 打标形成元真值。
2. 计算 LLM Judge 与人工金标的 **Cohen Kappa**（扣除随机碰巧一致）及 Spearman 秩相关系数。
3. **准入门禁**：Cohen Kappa < 0.60 不可用，需迭代 Judge Prompt 与 Few-shot 样例；常规开发参考需 Kappa >= 0.75；用于阻断 CI 合并的裁判需 Kappa >= 0.80。鉴于云端模型存在静默升级，建议每月或切换模型前重跑一次校准集防漂移。

### 6.4 CI/CD 两档回归对比工作流

为平衡迭代速度与 API 费用，自动化评估拆分为两档触发流水线：

| 流水线档位 | 触发时机 | 样本范围与指标 | 耗时与成本预算 | 门禁阻断条件 |
| :--- | :--- | :--- | :--- | :--- |
| Fast Gate（PR 门禁快速回归） | 修改切分、检索 SQL、RRF/Reranker、Prompt、ReAct 逻辑的 PR | 1) 全量切分静态单测（0 成本）；2) 全量 40-150 条离线检索 IR（无 LLM 生成）；3) 20-30 条核心 Regression 端到端（Promptfoo + 编译校验 + Judge） | 耗时 < 3 分钟；单次 LLM 费 < $0.25 | 代码块完整率 < 98%、Hit@5 下降 > 3%、Faithfulness 下降 > 0.03、核心回归 Case 失败、代码可编译率下降 > 5% |
| Full Eval（Nightly / 发版全量评估） | 每日凌晨或发版前手动触发 | 全量 150-200 条 Golden Dataset + Ragas 深度归因 + 关键任务 Pass^3 稳定性压测 + 新旧版本 Pairwise A/B 对比报告 + Promptfoo Red Teaming 提示注入扫描 | 耗时 10-20 分钟；单次约 $1.5-$3.0 | 输出版本对比报告存档，人工评审确认后放行发版 |

Promptfoo 直连 DevKnowledge Spring Boot 后端的声明式配置示例（不改动生产流式接口，仅暴露一个限定在 eval profile 下启用的同步聚合端点 POST /api/internal/eval/run，返回 answer、retrievedChunks、toolTrajectory、retrievalMs、totalTokens）：

```yaml
# evals/promptfooconfig.yaml
description: "DevKnowledge RAG + Agent PR Regression Suite"

providers:
  - id: http
    label: "devknowledge-hybrid-rag"
    config:
      url: "http://localhost:8080/api/internal/eval/run"
      method: POST
      headers:
        Content-Type: "application/json"
        X-Eval-Token: "{{env.EVAL_INTERNAL_TOKEN}}"
      body:
        kbId: "{{env.EVAL_KB_ID}}"
        prompt: "{{query}}"
        language: "{{language}}"
        topK: 5
      transformResponse: |
        {
          output: json.answer,
          context: json.retrievedChunks.map(c => c.content).join("\n---\n"),
          metadata: {
            chunkHeadings: json.retrievedChunks.map(c => c.headingPath),
            toolCalls: json.toolTrajectory,
            retrievalMs: json.retrievalMs,
            totalTokens: json.totalTokens
          }
        }

defaultTest:
  options:
    provider: "openai:gpt-4o-mini" # 与被测业务模型异构的裁判模型

tests: file://datasets/golden-regression-promptfoo.yaml
```

---

## 7. 主流评估与可观测工具对比及 MVP 落地组合

### 7.1 七大主流工具横评（面向 Java + React + 单 PG 架构约束）

| 工具 | 定位与语言栈 | 核心强项 | 短板与实战踩坑点 | 自托管基础设施重量 | 对 DevKnowledge 适配结论 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| Promptfoo | 评估执行器 + CI 门禁 + 红队安全（Node.js CLI，后端语言无关） | 通过 HTTP Provider 零入侵直测 Spring Boot API；YAML 声明式矩阵对比（多 Prompt/多模型并排）；原生 GitHub Actions Action 与本地 Web 对比 UI；支持 RAG 断言与提示注入 Red Teaming | 合成测试集生成弱；复杂多跳 IR 指标（NDCG@K）不如定制单测灵活 | 极轻（npx 本地运行，SQLite 存结果，零常驻服务） | **核心必选（CI 与端到端回归主力）** |
| Ragas | RAG 专项深度归因与合成数据集生成（Python 库） | 学术与工业界 RAG 评估事实标准；TestsetGenerator（知识图谱 + Evol-Instruct）业界最强；Context Precision/Recall 与声明级 Faithfulness 拆解精细 | Python 生态；复杂 Agent 多步轨迹支持弱于 DeepEval；原生无独立可视化 UI | 零常驻服务（离线脚本按需运行） | **核心必选（离线合成建库 + 深度 RAG 归因）** |
| DeepEval | 类 Pytest 风格的 RAG 与 Agent 评估框架（Python） | 50+ 内置指标（含 G-Eval 自定义 Rubric、多轮对话与 Agent 轨迹指标）；原生融入 pytest | 与 Ragas + Promptfoo 存在功能重叠 | 零常驻服务（接 Confident AI 平台涉云端） | 可选替代项（未来重度依赖复杂多轮轨迹评测时补充） |
| Spring AI Evaluators | Spring AI 内置 JVM 级评估抽象（Java） | 原生融入 JUnit 5 与 Spring Boot；适合轻量单元集成测试或在线护栏 | 内置评估器极少（主要为 RelevancyEvaluator、FactCheckingEvaluator），缺乏合成数据集、NDCG、对比 UI 与消偏机制 | 零新增组件 | **仅作辅助**：不能替代专业离线评测套件 |
| Langfuse v3 | 开源全栈 LLM 工程与可观测平台（Tracing / Prompt 管理 / 评估） | 功能最全面，原生支持 OpenTelemetry OTLP，Session/成本/多版本 Prompt 治理体验顶级 | **自托管极重！** v3 强制依赖 Web + Worker + ClickHouse 24.3+ + Redis/Valkey + PostgreSQL + S3/MinIO（5+ 容器，起步 4-9 vCPU、16-21 GiB RAM） | **极重（不适合轻量单机自托管）** | 暂不自托管；仅在未来团队级高并发且有专职运维，或选用托管云时考虑 |
| Arize Phoenix | 开源 AI 可观测性、Trace 与实验对比平台（容器化，支持 OTel） | **单容器轻量自托管**，默认 SQLite，生产可直接复用现有 PostgreSQL（1-2 vCPU、2-4 GB RAM）；支持 Agent 轨迹瀑布流、Embedding 漂移投影与实验对比；原生兼容 OpenTelemetry GenAI（gen_ai.*） | 多租户权限与企业 Prompt 版本管理弱于 Langfuse | **轻（单容器 + 复用现有 PG）** | **可观测层首选**：完美契合当前单 PG 架构 |
| OpenTelemetry GenAI（gen_ai.*） | 厂商中立遥测标准（OTLP 协议） | 通过标准语义属性彻底解耦业务代码与观测后端，未来可在 Phoenix / Langfuse / Jaeger / Grafana 间零代码切换 | 协议仍在持续演进，不同观测后端对部分扩展字段映射略有差异 | 仅客户端 SDK 依赖 | **长期必选底座**：统一观测契约，避免厂商锁定 |

### 7.2 DevKnowledge 零重运维 MVP 工具链三阶段落地方案

1. **阶段一（第 1-2 周，零新常驻服务）**：
   - **Java 侧（JUnit 5 离线单测套件）**：覆盖切分静态质量统计与纯检索 IR 指标（Hit@5、Recall@5、MRR、NDCG@5），直接调用本地 MarkdownChunker 与测试库 KbService，每次改切分或检索 SQL 30 秒出量化报告。
   - **端到端侧（Promptfoo + 编译脚本）**：在 evals/ 目录复用前端已有的 Node 环境运行 Promptfoo，通过 HTTP Provider 压测 Spring Boot 评测端点，集成 tsc --noEmit 与 Java 静态校验脚本，接入 GitHub Actions PR 门禁。
2. **阶段二（第 3-4 周，离线 Python 工具箱）**：
   - 在 evals/python/ 维护无状态离线脚本（不常驻、不进生产镜像），在补齐 14 篇测试文档扩容与发版深度体检时运行 Ragas（TestsetGenerator 扩充评测集 + Context Precision/Recall/Faithfulness 归因），全部工具共享同一份 evals/datasets/golden-v1.jsonl。
3. **阶段三（第 2 个月，统一观测与评测工作台闭环）**：
   - 后端引入 OpenTelemetry Java / Micrometer Tracing 按 gen_ai.* 标准输出 Span，自托管单容器 Arize Phoenix 并直连现有 PostgreSQL；前端升级 RagMetrics 为独立 Eval Workbench 面板，形成线上追踪 → Bad Case 沉淀 → 离线回归的完整工程闭环（具体前后端技术栈取舍与分阶段 TODO 见 [《技术栈扩充方案与可执行 TODO 路线图》](04-tech-stack-and-roadmap.md)）。

---

## 8. 权威参考资料清单

### 1. RAG 文档解析与切分

- Anthropic — Contextual Retrieval：https://www.anthropic.com/news/contextual-retrieval
- Jina AI — Late Chunking: Contextual Chunk Embeddings Using Long-Context Embedding Models（arXiv:2409.04701）：https://arxiv.org/abs/2409.04701
- IBM Research — Docling Documentation：https://github.com/docling-project/docling
- OpenDataLab — MinerU：https://github.com/opendatalab/MinerU
- LlamaIndex — LlamaParse Documentation：https://docs.cloud.llamaindex.ai/llamaparse/getting_started
- JTokkit（Java BPE Tokenizer）：https://github.com/knuddelsgmbh/jtokkit

### 2. 混合检索、真 BM25、pgvector 与图谱记忆

- Timescale pg_textsearch（原生 BM25，PostgreSQL License，支持 PG 17/18/19）：https://github.com/timescale/pg_textsearch
- VectorChord-BM25 与 pg_tokenizer.rs（AGPL-3.0 / ELv2 与 Apache-2.0，支持 PG 16/17+）：https://github.com/tensorchord/VectorChord-bm25
- ParadeDB pg_search Official Documentation（AGPL-3.0，降级参考）：https://docs.paradedb.com/
- pgvector 0.8+ Release Notes & Iterative Index Scans：https://github.com/pgvector/pgvector
- LightRAG: Simple and Fast Retrieval-Augmented Generation（arXiv:2410.05779）：https://arxiv.org/abs/2410.05779
- Corrective Retrieval Augmented Generation（CRAG，arXiv:2401.15884）：https://arxiv.org/abs/2401.15884
- Self-RAG: Learning to Retrieve, Generate, and Critique through Self-Reflection（arXiv:2310.11511）：https://arxiv.org/abs/2310.11511
- Andrej Karpathy — LLM Wiki Pattern（2026）：https://gist.github.com/karpathy

### 3. RAG + Agent 评估体系与可观测性

- Anthropic Engineering — Demystifying Evals for AI Agents（Jan 2026）：https://www.anthropic.com/engineering/demystifying-evals-for-ai-agents
- tau-bench: A Benchmark for Tool-Agent-User Interaction in Real-World Domains（arXiv:2406.12045）：https://arxiv.org/abs/2406.12045
- Ragas Documentation（Metrics & Knowledge-Graph Testset Generation）：https://docs.ragas.io/
- Promptfoo Documentation（HTTP Provider, RAG Assertions & GitHub Actions）：https://www.promptfoo.dev/docs/
- DeepEval Documentation：https://docs.confident-ai.com/
- Arize Phoenix Documentation（Self-Hosting & OpenTelemetry）：https://docs.arize.com/phoenix
- Langfuse v3 Self-Hosting Architecture：https://langfuse.com/self-hosting
- OpenTelemetry GenAI Semantic Conventions：https://opentelemetry.io/docs/specs/semconv/gen-ai/
- Spring AI Official Reference Documentation（Evaluators & Observability）：https://docs.spring.io/spring-ai/reference/
