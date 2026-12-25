# 知识库全范式演进、向量数据库选型与中文代码分词根治指南

> 系列文档导航：[总览与导航](README.md) ｜ [01 前沿 Agent 与 Harness 手册](01-frontier-agent-and-harness.md) ｜ [02 RAG 进阶与评估体系指南](02-rag-and-eval-system.md) ｜ [03 现状架构与代码审计](03-codebase-audit-and-architecture-review.md) ｜ [04 技术栈扩充与演进路线图](04-tech-stack-and-roadmap.md) ｜ **05 知识库全范式与向量检索选型（本文）** ｜ [06 术语大白话词典](06-glossary-plain-chinese.md) ｜ [07 场景难点与解决实践录](07-problem-solving-casebook.md)

> 本文为三模型深度调研与交叉评审（Gemini Neon XHigh × Gemini Carbon High × Gemini Helium XHigh）的最终融合定案，全部结论均以 DevKnowledge 真实后端源码（Spring Boot 3.3.0 WebFlux + Java 17 + MyBatis Plus 3.5.7 + PostgreSQL 16.15 / pgvector 0.8.6 + Flyway V22）、React 19.1 前端及 2025-2026 最新生态与开源协议核验为事实锚点，与系列其余 5 篇文档保持 100% 架构口径一致。

## 目录

- [导言：跳出“RAG vs Wiki”与“换向量库”的双重定势](#导言跳出rag-vs-wiki与换向量库的双重定势)
- [1. RAG vs LLM Wiki（Karpathy 范式）深度对比](#1-rag-vs-llm-wikikarpathy-范式深度对比)
- [2. 除 RAG 与 Wiki 之外的 7 大前沿知识库范式全景](#2-除-rag-与-wiki-之外的-7-大前沿知识库范式全景)
- [3. PostgreSQL vs 专业向量数据库与中文/代码分词根治方案](#3-postgresql-vs-专业向量数据库与中文代码分词根治方案)
- [4. 三模型交叉评审实录与 6 大争议终局定案](#4-三模型交叉评审实录与-6-大争议终局定案)
- [5. 面向 DevKnowledge 的融合知识架构与三阶段落地蓝图](#5-面向-devknowledge-的融合知识架构与三阶段落地蓝图)
- [6. 权威参考与 GitHub 开源项目索引](#6-权威参考与-github-开源项目索引)

---

## 导言：跳出“RAG vs Wiki”与“换向量库”的双重定势

2025 至 2026 年，AI 知识库工程面临两个最常见的决策迷思：一是陷入“做 RAG 还是改做 Karpathy LLM Wiki”的二选一；二是一遇到中文技术搜索不准，便本能归咎于 PostgreSQL / pgvector 性能不够，急着引入 Qdrant、Milvus 或 Elasticsearch。

针对 DevKnowledge（定位：开发者技术文档管理、跨框架知识问答、可运行代码示例与 ReAct Demo 生成），经三模型联合对仓库源码、本地 PostgreSQL 16.15 + pgvector 0.8.6 环境及最新行业生态做只读深核后，形成三条核心定论：

1. **RAG 与 LLM Wiki 不是替代关系，而是“不可变原始证据层 + 写时编译派生语义层”的上下协同**：传统扁平分块 RAG 确实在长文档结构推理与多跳综合上乏力，但 Wiki 存在反向删文难、二次转译代码失真与磁盘双写撕裂等软肋；真正适合 DevKnowledge 的是以 PostgreSQL 为唯一真相源，融合 Parent-Child 拆表（kb_sections + kb_chunks）、免费 Flexmark AST 目录树（AST-PageIndex）、确定性门控下的有界 Agentic 钻取与派生式 Wiki 视图。
2. **百万级切片以内绝对无需换出 PostgreSQL 向量底座**：pgvector 0.8+ 的 Iterative Index Scans 已彻底治愈多租户过滤召回塌陷，halfvec 可令向量内存减半；用户体感“检索不准”的真正病灶在**中文与代码混排的词法通道**（全站三套割裂搜索、english 触发器裸奔、十年停更分词词库、单字技术词误杀、代码驼峰零拆分、入库与查询解析器不对称及 ts_rank_cd 缺失全局 IDF），而非向量引擎本身。
3. **先修地基再谈前沿范式**：仓库当前仍潜伏 application.yml 自动清库炸弹（clean-on-validation-error=true）、DemoToolProvider 在 Netty 线程调用 block() 崩溃、ReActAgent 伪造纯文本工具协议、缺少 stream_options.include_usage 真实 cached_tokens 采集等底座硬伤。任何多范式扩展都必须严格排在 Phase 0 拆弹与基线评测之后，按硬性指标阈值渐进演进。

---

## 1. RAG vs LLM Wiki（Karpathy 范式）深度对比

2026 年 4 月，Andrej Karpathy 在 GitHub Gist 发布的 LLM Wiki 理念文档将知识库问题重新定义为一个编译原理问题：**传统 RAG 是“读时检索、临时拼接（Retrieve-at-Read）”，而 LLM Wiki 是“写时编译、持续复利（Compile-at-Write）”**。

### 1.1 本质范式分野：Retrieve-at-Read vs Compile-at-Write

- **传统 RAG（Retrieve-at-Read / 解释执行模式）**：文档入库时只做机械切块与向量化，不建立文档间逻辑关联。每次提问时系统从碎片中按相似度临时捞出 Top-K 段落，让推理 LLM 在单次回答中现读、现拼、现综合。知识库不会随使用变聪明，100 次同类跨文档综合提问就重复支付 100 次现场拼接推理成本。
- **LLM Wiki（Compile-at-Write / 预编译模式）**：将原始文档视为不可变源代码（raw/），将 LLM 视为编译器，将互链的结构化 Markdown 概念页与实体页视为编译产物（wiki/），并由规约文件约束编译规则。围绕三层资产执行三大操作：
  1. **Ingest（写时摄取编译）**：新增源文档时由 LLM 深度通读，提炼核心概念、增量更新多张关联实体页与对比综述页、补全双向链接、标记版本冲突并追加变更日志。
  2. **Query（读时按图索骥）**：提问时优先导航已高度提炼、去重、跨文档交叉印证的编译页面，高价值问答结论还可反向沉淀为新页面。
  3. **Lint（周期性熵减巡检）**：定期审计知识网络，修补断链、合并重复别名实体、清理孤儿页并暴露新旧文档矛盾。

### 1.2 12 维度量化与定性全景对照表

| 对比维度 | 传统混合 RAG（BM25 + Dense Vector + Rerank） | LLM Wiki（Karpathy Compile-at-Write 范式） | 工程本质与架构洞察 |
| :--- | :--- | :--- | :--- |
| 1. 计算发生时机与机制 | 读时重、写时轻；入库切块与 Embedding，查询召回、融合、精排、现拼 | 写时重、读时轻；入库由 LLM 通读全文、实体归一化、跨页增量重写与建链 | 算力前置转移：写时多花 10x–50x 成本，换取读时更低推理负担与复利沉淀 |
| 2. 入库成本（Token 与时间） | 极低；仅消耗 Embedding API（约 0.02–0.13 美元/百万 Token），百篇文档秒至分钟级 | 高；每篇需通读原文并读取改写 5–15 张关联页，单篇耗 5K–50K LLM Token，耗时数十秒至数分钟 | 入库成本比纯向量 RAG 高 1–2 个数量级，BYOK 模式下严禁后台静默批量触发 |
| 3. 查询延迟与单次成本 | 检索 50–300ms（含 Rerank），注入 2K–8K Token 上下文，单次成本低且高度可预测 | 命中编译综述页可比多轮 RAG 省 30%–60% Token；若靠 Agent 翻找多层目录则 TTFT 升至 3–10s | 简单精确查证 RAG 更快更省；复杂跨文档综述 Wiki 避免多轮检索更划算 |
| 4. 知识新鲜度与删改更新 | 极高；增删改单篇文档严格隔离在对应切片内，事务级彻底清除 | 偏低；新增容易但删除或修改一篇旧源文档极难做干净的反向撤回（Un-compile） | 必须维护多对多原文血缘表，删文时标记波及实体为 stale 待重编 |
| 5. 多跳跨文档综合推理 | 弱；单跳 Top-K 难以凑齐 A→B→C 隐式桥接片段，需叠加多轮 Agentic 或图谱 | 极强；跨文档对比、因果链与避坑清单已在写时预计算固化到概念页中 | 面对跨 5 篇文档总结架构选型与反模式问题，Wiki 具备降维优势 |
| 6. 幻觉率与精确溯源引用 | 溯源极精确（直达原文 doc_id + section + 原句），但粗切分易导致断章取义 | 存在二次转译失真（Lossy Compilation）风险：写时摘要若遗漏边界条件或参数默认值，读时会输出自信的细节错误 | 严禁丢弃原文，必须强制 Wiki 页面保留回指原始章节的 provenance 锚点 |
| 7. 容量扩展上限 | 极高；单机 PG + pgvector 稳扛百万至千万级 chunk，分布式库可达十亿级 | 纯目录导航在 10 万–40 万词（约数十至数百篇文档）内体验最佳，超千篇后目录膨胀且跨页维护非线性恶化 | 规模扩大后 Wiki 自身也必须接入 PG 混合检索索引，无法仅靠全目录扫描 |
| 8. 维护熵增与数据腐化 | 低；源文档即单一真相源，不存在派生产物语义漂移 | 高；多次迭代易产生别名分裂（react-native vs rn）、孤儿页、循环重写导致的代际信息衰减（Telephone Game） | 缺乏唯一约束、增量合并锁与定期 Lint 时，50–100 次摄取后质量会明显劣化 |
| 9. 代码与表格高保真度 | 中至高（配合 AST 保护切分 + Parent-Child 可达 99%+ 一字不差代码保留） | 差；LLM 编译综述页时极易改写、省略或脑补 import、泛型签名、版本号与表格列 | DevKnowledge 生成可运行 Demo 时，绝不能让 Wiki 摘要替代原始代码块 |
| 10. 冷启动与并发工程复杂度 | 管道链条较长（解析 + 分词 + 向量 + RRF + 精排），但确定性强、易单测 | 个人本地文件夹原型极简；做成多用户 Web 系统后的事务并发锁、增量合并冲突与回滚复杂度反而更高 | 个人 Obsidian 本地体验不能直接平移为多用户 Web SaaS 的低复杂度 |
| 11. 多租户权限隔离（RBAC） | 原生友好；每个切片带 user_id / kb_id / acl 标签，检索阶段精确行级过滤 | 极难；一张综合概念页可能混合了不同权限源文档的结论，难以对混合段落做行级裁剪 | 适合个人或同权限团队空间；跨部门细粒度 ACL 场景存在越权泄露隐患 |
| 12. 最适合的业务场景 | 海量异构文档、高频增删改、逐字精确引用、API 与代码查证、严格权限隔离 | 个人/小组第二大脑、架构决策记录（ADR）、跨框架方法论沉淀、中小规模高密度研究库 | 两者分别服务于“精确证据层”与“宏观认知层”两种不同信息密度需求 |

### 1.3 LLM Wiki 的四大隐蔽工程软肋（结合 DevKnowledge 现状警示）

在社区热捧 LLM Wiki 的同时，面向生产级多用户平台必须直视其 4 个最隐蔽的架构暗礁：

1. **反向删文难（Un-compile 灾难）**：一篇废弃文档的观点在写时已被熔炼进 10 张实体页与综述页；当用户删除该文档时，若缺少多对多血缘关联表（如 wiki_entity_sources），错误结论将永久残留污染后续问答。
2. **二次转译失真与代际衰减**：每经过一次 LLM 重写合并，代码里的精确注解、边界参数与异常条件就面临一次被概括或篡改的风险。当前仓库 WikiIngestService.java 不仅将原文截断至 5000 字符、直接覆写同名实体文件，还在第 272 行将 wiki_documents.content 置为 null，彻底断送了回溯原文的可能。
3. **多租户 RBAC 难以细粒度裁切**：跨文档编译本质上执行了信息融合，只要参与编译的源文档权限等级不一致，产物页就无法安全实施行级权限过滤，因此 Wiki 必须严格绑定在单一权限域（同一 user_id 与同一知识库空间）内。
4. **本地磁盘双写撕裂与 BYOK 偷跑账单风险**：当前 WikiIngestService 同时写 PostgreSQL 表与本地 wiki_vault/entities/*.md 文件，两者之间无 ACID 事务和行锁；一旦上线并发异步增量合并或后台 Lint，必然发生丢更新（Lost Update）与库盘撕裂。同时在多用户 BYOK 模式下，若未经用户确认就在后台静默调用用户 API Key 执行高耗能全库编译或夜间巡检，极易制造失控账单。

### 1.4 互补定位：不可变原始证据层 + 写时编译派生语义层

DevKnowledge 不应在 RAG 与 Wiki 间二选一，而应将当前彼此割裂的两套平行功能重构为**共享同一源文档血缘的上下两层**：

- **底层（KB 混合检索层 = 不可变真相源）**：统一承接文档解析、原文留存、AST 章节结构（kb_sections）与纯净子块检索（kb_chunks），一字不差地守住代码、API 参数、报错堆栈与增删改强一致底线。
- **上层（Wiki 语义层 = KB 的显式触发异步派生视图）**：关闭脱离 KB 的独立文档上传死胡同，从指定 KB 异步编译概念页、对比页与实体关系，编译正文直接落入 PostgreSQL 主存储（本地 wiki_vault 降级为可重生成的只读导出镜像），查询宏观主题时由 Wiki 给出全局骨架，再顺着 section_id 血缘锚点秒级下钻底层原始完整代码。

---

## 2. 除 RAG 与 Wiki 之外的 7 大前沿知识库范式全景

2025 至 2026 年，围绕打破扁平向量切片局限，学术界与开源社区演化出 7 条极具代表性的前沿知识库范式。以下逐一拆解其机理、代表项目、量化权衡与对 DevKnowledge 的适用边界。

### 2.1 范式 A：树状/层次目录推理检索（PageIndex / RAPTOR / 免费 AST-PageIndex）

人类查阅 500 页技术手册不会把书撕碎比对相似度，而是先看目录（TOC），根据问题推理出目标章节并翻页精读，遇到交叉引用再顺藤摸瓜。

- **VectifyAI/PageIndex（无向量、推理驱动目录树）**：仓库 https://github.com/VectifyAI/PageIndex （配套 pageindex-benchmarks 与 pageindex-mcp）。入库时抛弃 Embedding 与固定切分，构建嵌套 JSON 目录树（含 title、node_id、页码/位置范围与节点摘要）；查询时让推理 LLM 自顶向下执行目录树搜索（Tree Search），精准提取完整章节。在复杂 SEC 财报问答 FinanceBench 上，基于 PageIndex 的 Mafin 2.5 取得 98.7% 准确率，大幅领先扁平向量 RAG。优势是零硬切分破坏、白盒可审计推理路径；局限是**每次查询需多轮 LLM 推理导致延迟飙升至 2–8 秒且 Token 成本高 1–2 个数量级**，跨数千篇文档时目录树无法装入单窗口（必须外挂粗排先定候选文档），且强依赖清晰文档层次。
- **RAPTOR（递归抽象聚类摘要树，arXiv:2401.18059）**：仓库 https://github.com/parthsarthi03/raptor 。从底层叶子块出发，通过向量嵌入 + 高斯混合模型（GMM）软聚类 + LLM 摘要自底向上递归建树，查询常用 Collapsed Tree 拉平全层级检索。与 PageIndex 的核心分野在于：**RAPTOR 入库极贵（递归聚类摘要耗巨量 Token、增量更新难）而查询便宜，适合无结构大批量散文归纳；PageIndex 入库较轻而查询偏贵，适合强结构化长手册**。
- **DevKnowledge 免费 AST-PageIndex 改造思路（三模型核心共识）**：DevKnowledge 80% 以上技术文档为 Markdown（或经 Docling 转 Markdown），现有 MarkdownChunker.java 已集成 flexmark-java！只需在一次 AST 遍历中免费产出轻量目录树骨架存入 kb_documents.toc_tree（JSONB），完全跳过 PageIndex 原版昂贵的 LLM 建树开销。更关键的是，经三模型交叉评审排除了在 JSONB 中存 char_offset 去切片大文本的坑（规避 Java UTF-16、PostgreSQL UTF-8 字符下标与 CRLF/LF 偏移错位以及 TOAST 解压放大），改为 **toc_tree 节点直接绑定独立的 kb_sections 物理表（唯一索引 (doc_id, node_id)）**，既充当 AST-PageIndex 的 O(1) 章节读取目标，又兼任 Parent-Child 的唯一父块载体！

### 2.2 范式 B：Agentic Search 与文件工具探索（ripgrep / glob / AST / 渐进披露）

以 Anthropic Claude Code、OpenCode 为代表的编码 Agent 证明了“代码库场景并不必然需要向量数据库”：通过目录探路（glob/tree）→ 精确符号定位（ripgrep 正则）→ 按行号分段精读完整函数与依赖（渐进式披露 Progressive Disclosure）的闭环工具探索，直接消除静态向量索引滞后与代码切片断裂问题。

- **为何在代码与技术规范场景极强**：类名、注解、报错码、配置键与版本号对语义向量极不敏感，字面精确搜索是毫秒级精准制导；且零索引维护与实时生效，避免残缺片段诱发昂贵返工。
- **三大清晰失效边界**：
  1. **中文语义与同义词鸿沟**：用户口语问“安卓横竖屏切换数据丢失怎么办”，而原文写“Configuration Change 期间通过 ViewModelStore 保持状态”，纯字面 grep 会空手而归；
  2. **非纯文本与大规模文档噪声**：扫描件/复杂二进制文档无法直接 grep，数千篇文档全盘匹配噪声极大；
  3. **在线 Web 问答 TTFT 惩罚**：每多一轮工具探索增加 1–4 秒大模型往返，面对终端用户期望 1.5 秒内首字输出的在线问答，5–8 轮自由探索会造成严重体验倒退与成本不可控。
- **对 DevKnowledge 的落位**：Web 在线对话不走纯 Agentic 自由探索，而是采用“后端单跳预检索打底 + 低置信度门控下有界 1–2 轮 read_kb_section 精读”；同时把完整的渐进披露工具集通过 MCP Server 暴露给 Cursor / Claude Code 等 IDE 侧 Agent。

### 2.3 范式 C：图谱增强知识库（6 大前沿框架横评）

为攻克传统 RAG 在全局宏观总结、多跳隐式关联与时间演化上的短板，2025–2026 年图谱知识库分化出 6 条代表路线：

| 项目与仓库 | 核心机构 / 论文 | 索引与存储机理 | 检索推理机理 | 建索引成本 | 典型查询 Token 成本 | 增量更新 | 适用边界与对 DevKnowledge 启示 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| Microsoft GraphRAG（microsoft/graphrag） | Microsoft Research | 实体/关系抽取 + Leiden 层次社区聚类 + LLM 预生成各级社区报告 | Global Search（跨社区 Map-Reduce）+ Local Search | 极高（约 12x 基础抽取开销） | 极高（Global Search 可达约 331K Token/次） | 差（新增常需重算社区聚类） | 仅适静态超大规模宏观综述；过重且昂贵，绝不照搬 |
| HKUDS/LightRAG（HKUDS/LightRAG） | 港大数据科学实验室（arXiv:2410.05779） | 抽取实体与关系键值对并双写图与向量，取消重型社区报告 | 双层检索（Low-level 精确实体 + High-level 宏观主题） | 中偏高 | 中（轻量局部低，重度 Hybrid/Global 可达数万 Token） | 强（增量追加节点边） | 最易落地的轻量图谱范式；借鉴其“实体+主题双层检索与增量合并” |
| HippoRAG 2（OSU-NLP-Group/HippoRAG） | 俄亥俄州立大学（arXiv:2502.14802） | 仿海马体索引：OpenIE 知识三元组与原文段落节点共建联合图 | 向量定位种子后，用 Personalized PageRank（PPR）单步图传播算多跳段落权重 | 中偏低（约 MS GraphRAG 一半） | 极低（约 1,020 Token/次，比 Global 省 300x+） | 较强 | 学术性价比标杆；DevKnowledge 近期百级粗粒度节点先用 1-hop SQL，达千级实体再按阈值评估 PPR |
| Zep Graphiti（getzep/graphiti） | Zep（arXiv:2501.13956） | 面向实时流的 Episode 摄取 + 双时间轴（valid_at/invalid_at + created_at/expired_at） | 混合图检索 + 时间点状态快照，冲突边自动失效 | 中 | 低至中 | 极强（秒级流式增量与冲突标记） | 动态演化记忆标杆；静态技术文档缺精确时间戳，降维借鉴为显式 version_tag + deprecated/conflicting 标记 |
| OpenSPG/KAG（OpenSPG/KAG） | 蚂蚁集团 / OpenSPG | 领域 Schema 与语义本体强约束建模 | 逻辑形式引导推理（编译为符号化逻辑规划交替检索计算） | 高（重 Schema 维护） | 中 | 中 | 适合金融、政务、法务等严苛强逻辑垂直域，不适合通用开发者文档平台 |
| Cognee（topoteretes/cognee） | Cognee 社区 | 模块化 ECL 流水线（Extract → Cognify → Load 写入图/向量/关系）+ 异步 Memify | 自适应图遍历 + 向量 + 关系过滤 | 中 | 低至中 | 强 | Python 多源异构 Agent 记忆底座；Java + PG 单栈仅借鉴其异步巩固理念 |

### 2.4 范式 D：长上下文与上下文缓存（CAG 定量真相与 BYOK 陷阱）

由台湾中央研究院等机构提出的 **CAG（Cache-Augmented Generation，arXiv:2412.15605，仓库 https://github.com/hhhuang/CAG ）** 主张：当目标知识库可装入上下文窗口时，跳过切片与检索，直接将固定前缀预加载进 LLM 并利用 KV Cache 复用，理论上实现零检索错误。

#### 2025–2026 主流云厂商 Prompt Caching / Context Caching 机制对照

| 厂商 / 平台 | 缓存触发方式 | 缓存读取折扣 | 缓存写入溢价 / 租金 | 缓存有效期（TTL） | 最低缓存门槛 | 工程风险点 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| Anthropic（Claude 系列） | 显式声明 cache_control 断点 | 省 90%（0.1x 读价） | **5 分钟 TTL 写溢价 1.25x；1 小时 TTL 写溢价 2.0x** | 5 分钟或 1 小时（命中续期） | 1,024–4,096 Tokens | 写溢价极敏感：未命中复用反而比不缓存贵 25%–100% |
| OpenAI（GPT 系列） | 自动前缀匹配 | 省 50%–90% | 常规代际免写费；部分新一代高档位约 1.25x 写溢价 | 自动动态滑窗（数分钟至约 30 分钟） | 1,024–2,048 Tokens | 头部任意 1 字节变化即全前缀失效 |
| Google Gemini | 隐式自动 + 显式 Context Caching | 省 75%–90% | 隐式免写费；显式按小时收 Token 存储租金 | 显式可自定义数小时至 24h+ | 隐式宽松；显式通常数万 Token 起 | 低频访问显式缓存易出现存储租金高于读折扣的倒挂 |
| DeepSeek | 全自动前缀缓存 | 约省 90%（约 0.1x 读价） | 无显著写溢价与存储租金 | 自动动态滑窗 | 极低（64 Tokens 起） | 官方直连友好，但需确认聚合中转商是否透传缓存计费与亲和路由 |

#### 修正后的真实盈亏平衡定量分析（三模型评审核心纠偏）

设基础输入价为 P，缓存读价为 0.1P，单跳 Hybrid RAG 固定注入 6K Tokens（成本 6,000P），2 轮 Agentic RAG 合计消耗 15K Tokens（成本 15,000P）。在单个缓存周期内连续发起 Q 次查询、知识库前缀规模为 N Tokens 时，CAG 单次均摊成本为 (write_mult + 0.1 × (Q - 1)) / Q × N × P。修正此前按 1 小时周期误代 1.25x 写溢价的偏差后，真实数学拐点如下：

| 知识库规模 N | 计费模型（TTL 与真实写溢价） | 稳态读底噪（Q → ∞） | 打平 6K 单跳 RAG 所需查询次数 Q | 打平 15K 多轮 RAG 所需查询次数 Q | 真实开发者使用场景判据 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 32K Tokens | Anthropic 5 分钟（1.25x 写） | 3.2K | Q >= 14 次 / 5 分钟 | Q >= 4 次 / 5 分钟 | 仅在密集调试冲刺时划算 |
| 32K Tokens | Anthropic 1 小时（2.0x 写） | 3.2K | Q >= 22 次 / 小时 | Q >= 6 次 / 小时 | 须官方直连且高频复用 |
| 64K Tokens | Anthropic 1 小时（2.0x 写） | 6.4K | **永不打平**（6.4K > 6K） | Q >= 15 次 / 小时 | 个人低频查问（1–5 次/h）严重亏钱 |
| 100K Tokens | Anthropic 5 分钟（1.25x 写） | 10.0K | **永不打平**（10K > 6K） | Q >= 23 次 / 5 分钟 | 需每 13 秒问一次，脱离真实工作节奏 |
| 100K Tokens | Anthropic 1 小时（2.0x 写） | 10.0K | **永不打平**（10K > 6K） | Q >= 38 次 / 小时 | 需每 1.5 分钟问一次且零改动，极端苛刻 |
| 64K Tokens | 零写溢价（如 DeepSeek 1.0x） | 6.4K | **永不打平**（6.4K > 6K） | Q >= 7 次 / 滑窗 | 唯有官方直连高频追问才相对多轮 RAG 占优 |

#### 工程落地 CAG 的 4 大隐蔽陷阱（为何在 DevKnowledge 中绝不可设为默认自动路由）

1. **BYOK 聚合中转站“零缓存盲飞”**：国内大量 BYOK 用户使用 OneAPI / NewAPI 等多号池轮询中转网关，相邻两次请求落在不同上游 Key 上，**KV Cache 命中率恒为 0%**！加之当前 OpenAiCompatibleAdapter.java 既不支持 cache_control 断点也未传 stream_options.include_usage 采集 cached_tokens，自动直塞 80K–100K Tokens 会直接制造 13x–20x 的账单炸弹。
2. **开发者查询节奏卡在 TTL 死亡谷**：写代码时往往问完一个 Demo 去调试 15 分钟再问下一句，恰好次次跨过 5–10 分钟热缓存窗口，触发昂贵冷写与 3–6 秒高 TTFT。
3. **前缀污染与 PostgreSQL 无序堆扫描陷阱**：现有 DemoService.java 将动态编程语言和框架拼在 System Prompt 顶部，切换选项即令后方 100K 缓存瞬间作废；此外若拼接整库文本的 SQL 漏写确定性 ORDER BY id ASC，PostgreSQL MVCC 在文档发生 UPDATE 后可能改变物理扫描行序，引发全库前缀哈希雪崩失效；每次请求还需承担 PostgreSQL TOAST 大文本解压与公网几百 KB 上行传输延迟。
4. **长上下文注意力退化（Context Rot）**：把同库内不同版本、不同模块的高密度代码一锅端塞进 80K 上下文，反而容易诱发生成 Demo 时的跨框架串台与旧 API 混用。

### 2.5 范式 E：多模态视觉直检（ColPali / ColQwen2.5 / VisRAG 与无 GPU 替代方案）

针对架构图、时序图、跨页复杂表格与扫描件 PDF，传统纯文本解析（PDFBox / 普通 OCR）会丢失大量视觉结构信息：

- **ColPali / ColQwen2.5（illuin-tech/colpali，arXiv:2407.01449）**：直接将每页 PDF/PPT 渲染为高分辨率图像，经 PaliGemma 或 Qwen2.5-VL-3B 编码为每页约 768–1,030 个 128 维图像 Patch 多向量集合，检索时执行 ColBERT 式 **MaxSim 延迟交互**，实现词元到图表局部区域的像素级对齐。
- **OpenBMB/VisRAG（arXiv:2410.10594）**：端到端视觉检索加视觉语言生成，在图文混排文档上比传统文本管道提升 20%–40%。
- **无 GPU 单机为何严禁硬上**：每页近千个多向量带来惊人存储膨胀（百万页 16-bit 原始向量超 260GB，即便做 Patch Merging 与二值量化仍需 Qdrant/Milvus 原生 Multi-Vector MAX_SIM 引擎与本地 GPU 推理节点），pgvector 原生并不擅长高维多向量 MaxSim，且 BYOK 云端 OpenAI /embeddings 接口无多向量视觉编码能力。
- **DevKnowledge 务实替代方案**：中期对复杂图文 PDF 外挂可选无状态 **IBM Docling（MIT，CPU 可运行）** 容器转为结构化 Markdown 表格与章节，同时抽取图片调用用户已配 VLM 生成包含组件名、流向与关键 OCR 文字的结构化语义图说并挂接原图 URI——性价比高出一个数量级且零 GPU 门槛。

### 2.6 范式 F：结构化记忆与知识沉淀（Mem0 / Letta / qmd / SKILL.md）

当知识库需要长期沉淀用户技术栈偏好、历史排障教训与可复用 SOP 时，演化为 Agent 分层记忆体系（详见 [01 前沿 Agent 与 Harness 手册](01-frontier-agent-and-harness.md) 第四章 CoALA 模型）：

- **mem0ai/mem0**：外置应用记忆控制面，对话后异步抽取原子事实，比对既有记忆执行 ADD / UPDATE / DELETE / NOOP 原子去重更新，避免偏好冲突堆叠。
- **letta-ai/letta（原 MemGPT）与 Sleep-Time Compute（arXiv:2504.13171）**：虚拟内存分层管理（Core / Recall / Archival Memory），并提出利用空闲后台周期执行异步反刍、知识巩固与记忆重写，降低在线推理负担。**DevKnowledge 关键约束**：借鉴其异步解耦思想，但在 BYOK 模式下必须遵守“禁止后台静默消耗用户大额生成式 Token”铁律，所有重型 Wiki 编译与 Lint 巩固均需用户显式触发或开启明确预算开关。
- **tobi/qmd（https://github.com/tobi/qmd ）**：Shopify CEO 打造的本地优先 Markdown 检索 CLI（BM25 + 本地向量 + HyDE + RRF + Reranker）并原生内置 MCP Server 直供 Coding Agent，印证了“精简 Markdown 知识库 + 混合精排 + MCP 输出到 IDE”是开发者场景的黄金组合。
- **Procedural Memory（SKILL.md 过程蒸馏）**：将高频成功 Demo 与排查路径沉淀为三级渐进披露的 SKILL.md，与 DevKnowledge 既有 Skills 模块无缝合龙。

### 2.7 范式 G：参数化记忆与微调（为何不适合作为动态知识库）

参数化记忆将知识压缩进模型权重或离线状态表示，包括继续预训练（CPT）、LoRA 微调、零空间约束知识编辑（ROME / MEMIT / AlphaEdit）、Meta 稀疏键值记忆层（Memory Layers at Scale，arXiv:2412.09764）以及 Stanford Cartridges（arXiv:2506.06266，通过离线自学习将长语料蒸馏为便携式压缩 KV Cache，显存降约 38x、吞吐升 25x+）。

尽管学术前沿进展迅速，工业界铁律依然稳固：**凡是动态演进、需要准确引用与权限隔离的外部知识库，绝不能用微调或权重编辑替代非参数检索**，核心原因有五：
1. **零可审计与无法溯源**：知识弥散在高维参数中，出错无法定位是哪篇源文档造成，也无法给出章节引用；
2. **时效滞后与灾难性遗忘**：SDK 与框架频繁发版，反复重训成本高昂且伴随旧能力退化；
3. **多跳推理传播失效**：单点编辑某条事实后，模型在隐式多跳衍生问题中仍高频回退到预训练旧联想；
4. **权重内知识冲突**：新注入事实与底模旧先验打架，诱发隐蔽混合幻觉；
5. **与多用户 BYOK 彻底不兼容**：无法对云端黑盒闭源 API 执行权重微调或 Cartridge 挂载。

微调的唯一合理边界仅在于固化高频不变的领域表达风格、私有 DSL 语法与工具输出格式，所有具体 API 与业务事实必须留在外部非参数底座。

### 2.8 11 个 GitHub 标杆开源知识库项目横向参考与最值得借鉴的 5 项设计

| 开源项目与仓库 | 核心定位与技术栈 | 核心架构亮点 | 局限或避坑提醒 | 对 DevKnowledge 借鉴价值 |
| :--- | :--- | :--- | :--- | :--- |
| infiniflow/ragflow | 企业级深度文档理解 RAG（Python + Infinity/ES + DeepDoc） | DeepDoc 视觉版面解析 + 场景化切分模板 + 原文高亮可视化溯源 | 依赖栈重、部署内存开销高 | 极高：按文档形态路由切分与点击引用回跳原文高亮 |
| langgenius/dify | LLM 应用与工作流编排（Python + 多向量库适配） | Parent-Child 父子分段 + 端口适配器分层 + 引擎硬编码步数/时长护栏 | 偏通用编排，开发者代码语义深度不足 | 极高：Parent-Child 直接根治长代码块腰斩问题 |
| labring/FastGPT | 知识库问答与工作流（TS/Next.js + PG/Milvus） | Auto-QA 自动问答对索引（对齐用户问法分布）+ 插件体系 | QA 改写易扭曲纯代码细节，须保留原块并存 | 中高：排错与 FAQ 类文档可作为可选增强通道 |
| Mintplex-Labs/anything-llm | 本地优先隐私知识库（Node + React + LanceDB/PGVector） | 极简单体部署 + Workspace 隔离 + 零代码切换 BYOK 模型 | 复杂多跳与图谱深度较基础 | 高：借鉴极简 BYOK 体验与按库绑定独立检索参数 |
| onyx-dot-app/onyx | 企业连接器知识搜索（Python + Vespa/PG） | Chunk Expansion（命中块相邻上下块动态扩窗）+ 源系统 ACL 同步 | 多容器组件偏重 | 高：在 PG SQL 中按 chunk_index ± 1 零成本即可实现扩窗 |
| Cinnamon/kotaemon | 可验证引用驱动 RAG（Python + Gradio） | 严苛可验证引用编号 + 侧栏原文预览高亮 + ReAct/ReWOO | UI 偏演示，高并发多租户工程弱 | 极高：DemoPage 亟需右侧抽屉点选角标核对原文代码块 |
| MODSetter/SurfSense | 开源离线 NotebookLM（Python + PG/pgvector + Neo4j + Docling） | 本地接入 IBM Docling 解析复杂文档 + 多源连接器同步 | 双库运维 PG + Neo4j 对单机过重 | 高：采用可选无状态 Docling 容器，但坚决不加 Neo4j |
| khoj-ai/khoj | 私有 AI 第二大脑（Python + PG/pgvector） | 同源 PG + pgvector 单底座 + 并行调研 + 原生 MCP 支持 | 代码编译验证与工程化沉淀偏弱 | 极高：验证 PG + pgvector + MCP 足以支撑开发者助手 |
| VectifyAI/PageIndex | 无向量推理目录树框架（Python + JSON Tree + MCP） | 自然层次目录树 + LLM 白盒推理钻取，零硬切分破坏 | 纯靠 LLM 走树慢且贵，大库需外挂粗排 | 极高：用现有 Flexmark AST 零 LLM 成本实现免费 AST-PageIndex |
| HKUDS/LightRAG | 轻量增量双层图谱 RAG（Python） | 实体+主题双层检索与增量合并，去掉重型社区报告 | 重度 Hybrid 易引发 Token 膨胀 | 高：为重构 WikiEntity / WikiRelation 检索提供蓝图 |
| getzep/graphiti | 实时双时间轴动态知识图谱（Python + 图库） | 双时间轴治理事实演化与版本冲突 | 强依赖独立图数据库 | 中高：将理念降维简化为 PG 表显式 version_tag + status 标记 |

此外，三模型交叉评审额外补齐了两项关键行业标杆视角：**Anthropic Contextual Retrieval**（Contextual Embeddings + Contextual BM25 叠加 Reranker 可降低 67% 检索失败率，DevKnowledge 可零 LLM 成本先用文档名 + H1>H2>H3 面包屑吃掉 80% 红利）与 **Tree-sitter**（未来接入真实源码仓库导入时用于按函数/类 AST 边界切分与符号提取）。

**最值得 DevKnowledge 直接落地的 5 项高性价比设计（零重型中间件）**：
1. **免费 AST-PageIndex 目录树 + 物理拆表（kb_sections）**：借 Flexmark AST 零成本产出 kb_documents.toc_tree 并绑定 kb_sections 主键/唯一键，既可按节精读完整代码又零偏移错位。
2. **Parent-Child 物理分表 + Onyx 相邻块扩窗**：kb_chunks 纯净子块（256–384t）索引召回，命中后直接 JOIN kb_sections 回填完整章节（1024–1536t），必要时按 section_order / chunk_index ± 1 扩窗。
3. **Kotaemon / RAGFlow 式可验证引用高亮闭环**：为证据块赋予稳定锚点（如 doc_id + node_id），前端点击行内引用角标在侧边抽屉秒级核对原文完整代码。
4. **tobi/qmd 与 khoj 式原生 MCP Server 对外供弹**：将混合检索、目录树钻取与 Wiki 图谱通过 Streamable HTTP /mcp 暴露给 Cursor / Claude Code / Antigravity，直接进入开发者 IDE 主战场。
5. **PG 单底座整合 LightRAG 1-hop 关系 + 显式版本状态标记**：坚决不加 Neo4j，在 PostgreSQL 内以 wiki_entities + wiki_entity_sources 血缘表 + version_tag / status（active / deprecated / conflicting）+ 混合检索 + 1-hop SQL 完成高可靠关联。

### 2.9 多维范式选型决策矩阵

#### 矩阵一：按知识库规模选型

| 知识库总规模 | 典型场景 | 首选默认主范式 | 可选辅佐增强范式 | 明确反模式 |
| :--- | :--- | :--- | :--- | :--- |
| 微型库（< 40K–48K Tokens，约 1–20 篇） | 单个框架手册、专题调研、项目 ADR | Parent-Child 混合检索（低成本稳定默认） | 显式手动开启的全库精读 CAG（官方直连高频追问）+ 免费 AST 目录树 | 上分布式向量库、重型 GraphRAG 或微调 |
| 小型库（48K–300K Tokens，约 20–100 篇） | DevKnowledge 主力单领域技术栈库 | Parent-Child 混合检索 + 低分门控有界 AST 钻取 | 显式触发的增量 Wiki 语义层（实体/对比页 + 版本状态） | 自动默认全量直塞 CAG（64K+ 永不打平单跳 RAG 且易触发 BYOK 账单暴雷） |
| 中型库（300K–10M Tokens，约 100–3,000 篇） | 团队技术文档库、多框架规范中台 | Parent-Child 混合检索（容器化真 BM25 + pgvector halfvec + Rerank） | 粗排定文档 + AST-PageIndex 节内精读 + Wiki 1-hop（超阈值再评 PPR） | 纯 CAG 硬塞，或无索引纯 Agentic grep 盲扫 |
| 大型/企业库（10M+ Tokens，数千至百万篇） | 跨部门企业知识中台、海量法规工单 | 专业分布式混合检索（独立 Qdrant / Milvus 2.6+ / PG DiskANN） | 领域 Schema 图谱（KAG）+ 分库分区 + 严格 RBAC 过滤 | 纯 Markdown Wiki（熵增失控且无行级 RBAC） |

#### 矩阵二：按文档形态选型

| 文档形态 | 核心痛点 | 最佳解析与索引范式 | 关键工程避坑 |
| :--- | :--- | :--- | :--- |
| Markdown 技术文档（含长代码、表格） | 代码块腰斩、标题层级丢失、中英代码混排 | Flexmark AST（启 TablesExtension）+ kb_sections/kb_chunks 拆表 + 免费 toc_tree + 代码双轨分词 | 禁止按纯字符数硬切；必须保留多级标题面包屑与闭合代码围栏 |
| 复杂 PDF（多栏、表格、架构图） | PDFBox/普通 OCR 表格错位、架构图信息丢失 | 无 GPU：可选 IBM Docling 转 Markdown + VLM 结构化图说；有 GPU 大规模图表：ColQwen2.5 + Qdrant | 停止入库后立刻硬删原始 PDF，改为配额受控保留 |
| 真实源码仓库（Git Repo） | 强依赖精确符号与调用链、高频变动 | IDE 侧 Agentic Search（ripgrep/glob/LSP）+ 离线导入用 Tree-sitter AST 函数级切分 | 避免将源码按固定字符数切碎塞进通用文本 Embedding |
| API 演进日志与多版本手册 | 新旧版本写法冲突、旧 API 误推荐 | 元数据 version 过滤 + Wiki 显式 version_tag 与 deprecated/conflicting 并列警示 | 严禁让 LLM 瞎猜时间戳静默隐藏旧文档，严禁微调写死 |
| 多轮交互与实战排障经验 | 经验随会话流失、重复踩坑 | CoALA 分层记忆（Mem0 式去重）+ 过程性 SKILL.md 蒸馏 | 严禁把原始聊天流水不经提炼直接灌入 RAG 知识库 |

#### 矩阵三：按查询类型路由

| 查询类型 | 典型 DevKnowledge 提问 | 最佳执行路由 | 核心成功判据 |
| :--- | :--- | :--- | :--- |
| 精确查 API / 参数 / 报错码 | InstantTaskExecutorRule 作用？ / AsanInitInternal 崩溃排查？ | 词法锚定通道优先 + setweight 符号提权 + 混合精排 | 精确符号 100% 进 Top-3，原样输出参数与版本 |
| 跨文档宏观总结与对比 | 对比库内 Redux、Zustand 和 Context API 适用边界 | Wiki 派生概念/对比页 + 关联 kb_sections 原文锚点 | 覆盖全部相关文档维度，结论均可回溯原文 |
| 多跳因果与组合依赖 | 结合 ViewModel、Hilt 和 SingleLiveEvent 避免内存泄漏与重复弹窗 | Wiki 混合检索定位种子实体 + 1-hop SQL 关联扩展 + 回查父章节 | 桥接节点完整，无跨文档漏召 |
| 生成可运行完整代码 Demo | 按规范写带 TS 约束的 RN 栈导航 + Zustand 待办完整示例 | kb_sections 完整父章节召回 + 低分门控 read_kb_section + 编译/Sandpack 校验 | 代码零截断、遵循禁用清单、高可编译率 |
| 版本演进与迁移对照 | 从废弃的 AsyncTask 迁移到推荐异步方案有哪些改动？ | 带 version_tag 与 deprecated 标记的 Wiki 检索 + 元数据过滤 | 明确标注废弃警告并并列展示新旧原文依据 |

---

## 3. PostgreSQL vs 专业向量数据库与中文/代码分词根治方案

### 3.1 源码级诊断：为什么 DevKnowledge 中的中文分词不好用？

只读审计仓库全部检索代码与 Flyway 迁移历史（V3、V10、V12、V18、V19、V22）可以还原完整真相：项目内并存着**三套彼此割裂的文本检索实现**，且当前看似修复的 RAG 词法链路（历史上经历 V12 引入 Java Jieba → V18 切 zhparser 因代码符号洪泛与新机缺扩展踩雷 → V19 紧急回退 simple 但直接 SQL 回填未分词原文导致长期 0 召回）至今仍深陷 **6 大结构性短板**：

1. **全站三套搜索严重割裂，两处几乎对中文失效**：
   - 全局知识链接模块（V3__create_frameworks_and_links.sql 第 34–48 行触发器函数与触发器，以及 KnowledgeLinkMapper.java 第 24–60 行）至今硬编码使用 english 配置，连续无空格中文整段被当成单个词项，搜子词返回 0 条；且该 BEFORE INSERT OR UPDATE 触发器若不显式移除，会在数据库层静默覆写 Java 写入的预分词结果。
   - Wiki 检索模块（WikiRetrievalService.java 第 41–85 行）不仅全仓零引用，而且把 wiki_index 全表拉入 JVM 内存后仅按空白与标点正则切词，连续中文提问几乎零命中，只能高频退化为返回最近更新的 3 篇文档。
2. **入库过 PG 解析器 vs 查询单引号绕过解析器的二次错位（隐蔽 Bug）**：
   - 入库侧 KbChunkMapper.java（第 66 行与第 86–95 行）将 Java 预分词拼出的空格串交给 to_tsvector('simple', tsv)，触发 PostgreSQL 默认文本解析器二次扫描——该解析器不认加号、井号与点号为词字符，直接将 C++、C# 剥离成单字母 c，把 spring-boot 拆散。
   - 查询侧 JiebaSegmenter.java（第 98–100 行，由第 87–92 行 buildOrTsQuery 调用）的 quoteLexeme 给每个词加上单引号传给 to_tsquery('simple', tsQuery)，单引号字面量跳过解析器直接进入 simple 词典，查询词项保持为精确的 c++ 与 c#。结果**入库存 c、查询找 c++**，涉及 C++、C#、.NET、注解与带符号技术词静默 0 命中！
3. **十年停更的 jieba-analysis 1.0.2 词库老化 + 单字误杀 + 代码标识符零拆分**：
   - pom.xml 依赖的 jieba-analysis 1.0.2 发布于 2015 年且未加载自定义技术词典，面对“向量化、重排序、智能体、多模态、响应式、鸿蒙、协程、幂等性”高频切碎；同时 DemoService.java 第 361 行每次保存 Demo 都在重复 new JiebaSegmenter 实例而非复用 Spring 单例。
   - JiebaSegmenter.java 第 25 行定义、第 122 行执行的 SINGLE_CHAR_CJK 正则一刀切删除全部单字汉字，误杀**树（B树、红黑树）、锁（死锁、乐观锁）、库（向量库、分库）、表（哈希表、路由表）、栈、堆、流、图、类、包、端、池、帧**等核心计算机单字概念。
   - 对 camelCase / PascalCase / snake_case 代码标识符（如 ViewModelProvider、searchKbVectorWithStats、user_embedding_configs）完全不拆分，入库仅剩全小写整串，开发者搜“ViewModel 生命周期”或“embedding config 表”时词法通道完全失明。
4. **假 BM25——ts_rank_cd 缺失全局 IDF 与词频饱和，导致高频水文挤出罕见核心词**：
   - KbChunkMapper.java 的 searchByBm25 底层是 PostgreSQL 原生 ts_rank_cd(..., 33)。PostgreSQL GIN 索引不存全局文档频率（DF）与全表平均块长（avgdl），因此 **ts_rank_cd 在数学上根本不是 BM25**，所有查询词天然权重相等。
   - 当提问包含“Spring Boot WebFlux 如何排查 RequestSpanMapper 阻塞调用”且全词 OR 拼接时，反复出现高频词 spring / boot / 调用 的综述水文极易占满 LIMIT 20（甚至 LIMIT 50）全部席位，把唯一包含罕见类名 RequestSpanMapper 的正确代码切片直接挤出候选池，导致下游 Reranker 巧妇难为无米之炊！
5. **丧失英文词形归一化与拼写容错**：切到 simple 配置后连 Snowball 英文词干提取（configuring ↔ configure、retries ↔ retry）一并丢失，且对 1 编辑距离拼写手误及中英同义词（PG ↔ PostgreSQL、协程 ↔ Coroutine）零容错。
6. **应用层分词与数据库解耦的数据漂移债务**：任何绕过 Java 分词管道的 SQL 迁移或手工写入都会在同一张表制造新旧分词混杂脏索引，每次改词典必须全站触发 reindex。

### 3.2 PostgreSQL 内部 5 条进阶路线深度横评

不离开 PostgreSQL 单底座的前提下，2025–2026 年生态共有 5 条演进路线（核验最新 2026 版本、PG 版本兼容性与开源协议边界）：

| 评估维度 | 路线 1：Timescale pg_textsearch（PostgreSQL License，2026 新星） | 路线 2：VectorChord-BM25 + pg_tokenizer.rs | 路线 3：ParadeDB pg_search（降级对照） | 路线 4：应用层现代预处理 + PG setweight / 锚定 SQL + 内置 pg_trgm（或 pg_bigm） | 路线 5：BGE-M3 / DashScope 稀疏向量 + pgvector 0.8 sparsevec |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **最新版本与 PG 兼容（实核）** | 2026 年 4 月 v1.0.0 GA，已迭代至 v1.6+；**官方明确要求 PostgreSQL 17 / 18 / 19（不支持 PG 16）** | VectorChord v1.1.x + vchord_bm25 1.0+ + pg_tokenizer.rs；**完整支持 PG 16 / 17+** | pg_search v0.28.x（Rust Tantivy 内核）；支持 PG 16/17 | PG 16 原生全内置（tsvector + pg_trgm）；pg_bigm v1.2+ 支持 PG 16/17 | 本机已装 pgvector 0.8.6 原生支持 sparsevec + HNSW |
| **开源协议与商用合规** | **PostgreSQL License（100% 宽松无传染，商用零顾虑）** | 分级双协议：**pg_tokenizer.rs 为 Apache-2.0；vchord_bm25 为 AGPL-3.0 OR ELv2**（非 DBaaS 闭源商用选 ELv2 无源码传染） | **单一 AGPL-3.0**（对外商业 SaaS 或私有化打包交付镜像易触碰法务红线） | PostgreSQL License / BSD / Apache-2.0（100% 宽松） | pgvector PostgreSQL License；BGE-M3 MIT（100% 宽松） |
| **真 BM25 与排序机制** | 原生真 BM25（k1/b 可配、Block-Max WAND、并行建索引、过滤下推）；操作符 <@> 返回负分须 ASC 排序 | 原生页级真 BM25（支持标准 WAL 流复制、Block-WeakAnd，1.0+ 支持原生 tsvector 或 bm25vector）；<&> 返回负分须 ASC 排序，需留意 bm25_limit 默认 100 在过滤时的召回影响 | 原生真 BM25（Tantivy 内核 + Block-Max WAND + @@@ / pdb.score） | 原生 ts_rank_cd 无全局 IDF；通过 **setweight 字段提权 + 双通道锚定 UNION + 可选 kb_term_df 表** 在 LIMIT 前补齐召回与无 Reranker 排序 | 神经上下文稀疏词权（通常优于纯统计 IDF） |
| **中文与代码混排体验** | 直接复用 PG text_config（如 text_config = 'simple'），**无缝承接 Java UnifiedTextPreprocessor 预分词**，零额外分词扩展摩擦 | 内置 jieba / lindera / HuggingFace 词表与自定义词典，代码驼峰仍建议在应用层双轨展开 | 极强（内置 pdb.jieba + ngram / regex 多分词器组合） | **极强可控**：Java 侧完全掌控技术词典、代码双轨拆分、符号转写与单字白名单；pg_trgm 兼顾子串与轻拼写容错（注意 pg_trgm 凑不够 3-gram 不适合双字中文，双字需 pg_bigm 或预分词） | 子词粒度跨中英免词典，但对超长随机类名与精确版本号硬匹配弱于真倒排 |
| **本地 macOS 与云 RDS 摩擦** | 需容器化且升级至 PG 17+，托管云 RDS 普遍不支持自装 | 强烈依赖 Docker tensorchord/vchord-suite 统一镜像，macOS Homebrew 易随升级断 ABI，云 RDS 受限 | 同左，macOS pgrx 编译维护门槛高且受限于云 RDS | **零摩擦！** 零新扩展编译，100% 兼容 macOS Homebrew PG 16 与任意公有云托管 RDS | 数据库端零摩擦；**瓶颈全在推理端与 API 协议** |
| **外部硬件 / API 壁垒** | 无 | 无 | 无 | 无 | **致命壁垒**：标准 OpenAI /v1/embeddings（含硅基流动调 BGE-M3）不吐 sparse；强上须绑死阿里云百炼专有协议，或自备 GPU/扛 1.8–2.5GB 内存 CPU ONNX 批量入库卡顿，且受限于 pgvector sparsevec HNSW 每行 1,000 非零维上限 |
| **综合定位与选型顺位** | **阶段二容器化并升至 PG 17+ 时的第一首选** | **阶段二留在 PG 16 或需 RaBitQ 一体化压缩时的并列首选** | **明确降级/否决**（同为容器扩展，AGPL-3.0 相比前两者已无净优势） | **阶段一立即执行默认主线（零中间件性价比之王）** | **坚决移出默认主干**，仅作私有化 GPU / 百炼专有环境可选插件 |

### 3.3 PostgreSQL 向量生态 vs 专业向量库与专用搜索引擎

评估“是否换出 PostgreSQL”，必须抛弃 pgvector 0.4/0.5 时期的旧印象，基于 2025–2026 真实技术底座做横向对标：

- **PostgreSQL 向量生态三剑客**：
  1. **pgvector 0.8.6（本机已就绪，PostgreSQL License）**：0.8.0+ 新增 **Iterative Index Scans**（SET LOCAL hnsw.iterative_scan = 'relaxed_order' + max_scan_tuples），彻底终结带 WHERE kb_id = ? 多租户过滤时的 HNSW 过度过滤 0 召回问题；原生支持 **halfvec**（FP16 内存直降 50%）、**bit** 二值量化（内存降 32x）与 **sparsevec**。
  2. **pgvectorscale（Timescale，PostgreSQL License）**：基于 StreamingDiskANN + 统计二值量化（SBQ），将向量主体驻留廉价 NVMe SSD；5000 万高维向量 99% 召回率下达 471 QPS，吞吐与性价比媲美甚至超越同预算独立向量库。
  3. **VectorChord v1.1+（AGPL-3.0 / ELv2）**：采用 IVF + RaBitQ 随机比特量化，100 万高维向量建索引不到 2 分钟（比 HNSW 快约 20 倍），低内存单机可扛数千万向量。

#### 九大引擎核心能力总对标表

| 引擎 / 方案 | 开源协议 | 新增内存底噪 | 原生真 BM25（含全局 IDF） | 中文 + 代码分词体验 | 过滤向量检索 | 与 PG 业务表事务一致 | Java WebFlux 集成度 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **PG 16 + pgvector 0.8（阶段一增强）** | PostgreSQL | **0 新增** | 否（以 setweight + 锚定 SQL + 可选 kb_term_df 补位） | 强（UnifiedTextPreprocessor 精确可控） | 强（Iterative HNSW） | **强 ACID 单库一致** | **极高（现有 MyBatis）** |
| **PG 17+ + pg_textsearch + pgvector** | PostgreSQL | 极低（PG 进程内） | **是（原生 <@> + Block-Max WAND）** | 强（复用 simple 接预分词） | 强（Iterative HNSW） | **强 ACID 单库一致** | 高（纯 SQL，需容器升 PG 17+） |
| **PG 16/17 + VectorChord Suite** | Apache-2.0 + AGPLv3/ELv2 | 极低（RaBitQ 低内存） | **是（vchord_bm25 Block-WeakAnd）** | 强（pg_tokenizer jieba + 预展开） | 强（RaBitQ / Iterative） | **强 ACID + WAL** | 高（纯 SQL，需 Docker） |
| **PG 16 + ParadeDB pg_search** | AGPL-3.0 | 低（Tantivy mmap） | **是（Tantivy 真 BM25）** | 极强（pdb.jieba + regex/ngram） | 强 | **强 ACID 单库一致** | 高（AGPL 法务顾虑降级） |
| **Qdrant（v1.20+，Rust）** | Apache-2.0 | 约 200–500MB | 是（全文 BM25 / Sparse） | 代码强（Code Tokenizer），中文仍需外部预分词 | **极强（Filterable HNSW + Multi-Vector）** | 弱（双库异步同步） | 高（官方 Java gRPC） |
| **Milvus（v2.5/2.6+，Go/C++/Rust）** | Apache-2.0 | **重（2–4GB+ 多组件）** | **是（内置 Sparse-BM25）** | **强（2.5+ 内置 Jieba，2.6 支持自定义词典）** | 强（标量分区位图） | 弱（双库异步同步） | 高（官方 Java SDK v2） |
| **Weaviate（Go）** | BSD-3-Clause | 中高（800MB–2GB+） | **是（内置 BM25F）** | **强（内置 gse_ch 中文分词）** | 强（位图预过滤） | 弱（双库异步同步） | 高（官方 Java Client） |
| **LanceDB（Rust 列式）** | Apache-2.0 | 极低（嵌入式文件） | 是（Native FTS） | 弱（缺成熟中文词典，需预分词） | 中强 | 弱（独立存储） | **偏弱（Java 生态滞后）** |
| **Elasticsearch / OpenSearch** | SSPL/ELv2 或 Apache-2.0 | **极重（JVM 2–4GB+ 起）** | **是（Lucene BM25 标杆）** | **天花板级（IK / HanLP / 代码过滤器）** | 强（Lucene kNN） | 弱（需双写/CDC） | 高（官方 Java Client） |
| **PG + Meilisearch（轻副驾）** | MIT | 低（150–400MB） | **否（顺序分桶排序，非统计全局 IDF）** | 强（Charabia 开箱中文 + 顶级拼写容错） | 强（Facet + Hybrid） | 弱（需异步补偿对账） | 高（REST JSON 极简） |

#### 分规模硬核决策阈值表（以 1024 维向量计）

| 数据规模（Chunks） | 原始 FP32 / halfvec 体积 | 多租户过滤与检索诉求 | 团队与硬件约束 | 明确推荐架构 | 是否需要换出 PostgreSQL？ |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **< 10 万**（约 1,000–3,000 篇文档，DevKnowledge 当前及近期主力区间） | ~400MB / ~200MB | 按 user_id / kb_id / metadata 过滤，强需 API/代码/中英精准命中 | 1–3 人全栈，单机 4–16GB RAM | **标准 PG 16 + pgvector 0.8 + UnifiedTextPreprocessor + setweight + 双通道锚定 SQL + RRF + Qwen3-Reranker** | **绝对不需要！换出 PG 是纯负收益** |
| **10 万 – 100 万**（中型知识平台 / 数万篇文档） | ~4GB / ~2GB | 组合过滤 + 无 Reranker 降级态下仍需高准度真 BM25 | 小团队，Docker 单机 8–32GB RAM | **主线**：Docker PG 单库闭环（PG 17+ 首选 **pg_textsearch**，PG 16 首选 **VectorChord-BM25**）+ pgvector halfvec；**云 RDS 受限分支**：PG + Meilisearch 副驾 | **不需要换专业向量库**（单库升级扩展或按需挂轻量文本副驾） |
| **100 万 – 1,000 万**（大型研发组织全量代码+文档库） | ~40GB / ~20GB（HNSW 内存 30–60GB） | 高并发 QPS > 200–300 + 复杂多维 ACL 动态组合过滤 | 专职后端/Infra，NVMe SSD 或独立节点 | **单库极限线**：PG + **pgvectorscale（DiskANN + SBQ）** 或 **VectorChord（RaBitQ）**；**拆库线**：PG 元数据 + 独立 **Qdrant** 集群 | **分水岭区间**：重事务轻运维留 PG DiskANN/RaBitQ；强需 ColQwen2.5 多向量或高 QPS 复杂动态过滤拆出 Qdrant |
| **> 1,000 万 – 十亿级**（超大规模多租户 SaaS / 全网索引） | > 400GB（单机内存与 PG VACUUM 触顶） | 物理/逻辑分片隔离、冷热分层、流式高吞吐写入 | 专职 SRE / 搜索基础设施团队 | PG（核心交易）+ **Milvus 2.6+ 分布式集群**（原生 Jieba Sparse-BM25 + Tiered Storage）或 Qdrant/ES 分布式集群 | **必须拆出专业分布式向量库！**（单机 PG 表膨胀与 VACUUM IO 抖动将危及主业务） |

**架构师红绿灯速判**：只要切片总量 < 500 万、强依赖文档删除即刻彻底清除切片的 ACID 一致性且无专职搜索运维，坚决留在 PostgreSQL；仅当突破 500 万–1,000 万且 VACUUM 挤占 OLTP、或正式立项 GPU 支撑的 ColQwen2.5 多向量视觉直检、或持续 QPS > 300–500 叠加十余个动态 ACL 过滤时，才触发拆库。

### 3.4 中文 + 技术代码混合检索跨引擎通用最佳实践

无论底层使用原生 PostgreSQL、pg_textsearch、VectorChord 还是 Qdrant，决定中文开发者知识库上限的核心是以下 5 项跨引擎通用的文本工程招数：

1. **代码标识符多粒度双轨展开 + 高危符号安全转写**：
   - 先于标点清洗完成高危编程语言专有名词转写：C++ → cpp、C# → csharp、.NET → dotnet，彻底根治 PG 默认解析器剥离符号造成的入库/查询静默失配。
   - 对所有英文/数字/符号代码串执行“完整归一化原词（分隔符统一为下划线防止被 PG 二次打断）+ 驼峰/帕斯卡/蛇形/连字符/字母数字边界拆分出的所有长度 >= 2 小写子词”双轨输出。例如 ViewModelProvider 产出 viewmodelprovider, view, model, provider, viewmodel；HTTPStatus404 产出 httpstatus404, http, status, 404。
2. **单例 Jieba + 项目级技术词典 + 单字技术词白名单**：
   - 暂不盲目替换为进入收尾维护期且令 JAR 体积膨胀的 HanLP 1.x Portable（1.8.6），先以最小改造成本复用 Spring 单例 jieba-analysis（同步清理 DemoService 第 361 行重复实例化）并外挂自定义技术词典 dev-tech-dict.txt（收录向量库、重排序、切分器、多模态、智能体、提示词、背压、幂等性、乐观锁、红黑树、跳表、鸿蒙、响应式流等现代技术词）。
   - 用计算机核心单字白名单（**树、锁、库、表、列、行、栈、堆、流、图、类、包、端、池、帧、核、页、键、值、块、桶、簇、源、槽**）替代粗暴的 SINGLE_CHAR_CJK 全杀，同时对 tsquery 词项执行去重。
3. **PostgreSQL 原生 setweight 多级结构提权（零额外开销，直连 AST 元数据）**：
   - 摒弃把切片当纯平文本建 tsvector 的粗放做法，利用入库解析出的标题路径与代码符号执行三层赋权：
     - **Weight A（1.0）**：heading_path（文档名 + H1 > H2 > H3 面包屑）+ 切片内提取的精确代码符号/类名/报错码（code_symbols）
     - **Weight B（0.5）**：自定义技术词典命中的核心专业术语
     - **Weight C（0.2）**：正文其余中英文普通文本
   - 查询时使用 ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', ...), 33)，让命中标题与代码符号的切片天然获得普通正文 5 倍排序压制。
4. **双通道核心词布尔锚定（Anchor-First UNION）+ 可选轻量 kb_term_df 表**：
   - Java 查询构造器自动识别高区分度锚定词（驼峰/蛇形代码标识符、报错码、版本号、技术词典专词、或通过 < 1ms 主键点查 kb_term_df 找出的当前库最罕见 1–2 个词）。
   - SQL 在 **LIMIT 之前**用两条 GIN 索引子查询 UNION ALL 拼合（锚定通道 LIMIT 25 + 全词 OR 泛召回通道去重 LIMIT 25 = 宽候选池 Top-50），100% 防止高频泛词把罕见 API 切片挤出候选池，同时救活无 Reranker 降级场景！
5. **跨语言桥接与 Dense + BM25 + Reranker 分工定律**：
   - 维护高频中英技术静态同义词桥接（如 PG ↔ postgresql、协程 ↔ coroutine、响应式 ↔ reactive/flux/mono、OOM ↔ 内存溢出），并在 Agent 工具描述中引导 LLM 构造中英双语检索词。
   - **边际收益定律**：Qwen3-Reranker-0.6B（C-MTEB-R 71.31、MTEB-Code 73.42；4B/8B 代码检索达 81.20+）通过全注意力跨编码原生看懂中英语义与精确代码匹配。只要宽召回池（Top-40~50）配合双轨拆分与锚定 SQL 把目标切片稳定送进精排池，即可吃掉端到端 80% 以上准确率红利；同时必须将 Reranker 原始 relevance_score 独立落盘并施加最低分拒答门控（如 rerankScore < 0.15 拦截），绝不再用向量余弦覆写精排分。

---

## 4. 三模型交叉评审实录与 6 大争议终局定案

为杜绝单一视角盲区，本次决策采用了严格的“双轨独立深研 → 互相犀利质询（Neon 评 Carbon × Carbon 评 Neon）→ 独立主评审官魔鬼代言人复核与源码验证（Helium XHigh）→ 外部版本协议二次实证”四步流程。

### 4.1 交叉评审前置发现：仓库独立代码核验与事实纠偏清单

在正式裁决 6 大争议前，三模型联合源码审计挖出了 7 项直接左右架构走向的真实地基事实（必须纳入前置拆弹与设计约束）：

1. **AI 协议层与缓存观测盲区**：backend/service/ai/ 下仅有 OpenAiCompatibleAdapter.java 单一适配器；全仓无任何 cache_control 或 cached_tokens 解析，未传 stream_options.include_usage，DemoService.java 第 333 行（调用第 489–492 行 estimateTokens）Token 消耗靠字符数乘 1.5 硬猜。
2. **高危响应式线程炸弹与非标协议**：DemoToolProvider.java 第 166 行在 Netty IO 线程回调链内直接调用 kbService.searchKbVector(...).block()（违反 WebFlux 非阻塞铁律）；ReActAgent.java 第 252–254 行及第 277–280 行未采用原生 tool_calls / role=tool 协议而是伪造纯文本消息，且畸形 fnName 直接抛 IllegalStateException 中止流。
3. **提示词自相矛盾与重复实例化**：DemoService.java 第 473 行硬编码“不要调用任何工具”与第 131–132 行注册注入 search_kb 工具及第 497 行（494–507 行）buildRagContext 提示可调用 search_kb 冲突；第 361 行每次保存 Demo 重复 new JiebaSegmenter 实例。
4. **整库静默清空高危地雷**：application.yml 第 23–24 行开启 flyway.clean-on-validation-error=true 且 clean-disabled=false，动任何 Schema 或扩展前必须先行拆除。
5. **隐藏触发器与无约束旧表**：V3__create_frameworks_and_links.sql 的 BEFORE INSERT OR UPDATE 触发器会强行用 english 覆写 search_vector；V10 四张 Wiki 表全无外键与唯一约束；WikiIngestService.java 第 272 行置空 content 断掉原文回溯。
6. **两项报告内部公式与自相矛盾纠偏**：修正了 Neon 报告中对 Anthropic 1 小时 TTL（2.0x 写溢价）误代入 1.25x 的盈亏平衡测算；否决了 Carbon 报告中“拉取 PG ts_rank_cd LIMIT 100 后在 Java 内存重算 Okapi BM25”的方案（无法救回被高频词挤到第 101 名开外的罕见 API 切片）。
7. **生态漏网补齐与版本实证**：补入两份初稿均遗漏的 **Timescale pg_textsearch（PostgreSQL License，2026 年 4 月 GA）**，并通过官方文档二次核实其支持 **PostgreSQL 17/18/19（不支持 PG 16）**，从而精准界定了 pg_textsearch（容器升 PG 17+ 首选）与 VectorChord-BM25（PG 16 兼容首选）的适用边界。

---

### 4.2 争议 A1：小库（< 64K–100K Tokens）CAG 全量直塞优先级

- **初始分歧**：Neon 探讨将 < 64K–100K Tokens 的小型框架知识库默认自动路由至 CAG（全量前缀 + Prompt Caching）以实现零检索漏召；Carbon 与 Helium 强烈预警 BYOK 中转站零缓存命中账单暴雷、TTL 死亡谷与上下文腐化风险。
- **三模型交叉质询**：
  - Carbon 实查 OpenAiCompatibleAdapter.java 证实系统无 cached_tokens 采集能力，且国内多号池中转网关跨 Key 命中率为 0%；同时指出 DemoService 动态拼接顺序与 PG 无 ORDER BY 扫描会引发 100% Cache Busting 与每次 TOAST 大文本 IO 开销。
  - Helium 修正 Anthropic 1 小时 TTL 2.0x 写溢价公式，数学证明 N >= 64K Tokens 时哪怕无限次热命中，其稳态读底噪（6.4K）也永远高于 6K 单跳 RAG，100K 库需每小时问 38 次且零改动才能打平多轮 RAG。
- **明确否决项与原因**：**坚决否决将 CAG 设为小库默认自动路由**；推迟多云厂商私有缓存状态机管理（如 Gemini 显式缓存资源生命周期）。
- **最终采用方案**：全量知识库默认主路径一律走高保真 **Parent-Child 混合检索**；CAG 降格为前端**默认关闭的显式手动开关（全库精读模式，硬上限 <= 40K–48K Tokens，按 JTokkit 精确计算）**。开启时弹窗展示最坏未命中单次成本预估由用户确认，SQL 强制 ORDER BY id ASC 并内存缓存拼接前缀，请求体严格将静态知识库前置，且同步补齐 stream_options.include_usage 采集真实 cached_tokens（发现缓存命中为 0 时前端即时预警）。
- **未来触发重审的硬性指标阈值**（四条须同时满足，方升级为“温和 UI 切换建议弹窗”，仍非静默自动切换）：
  1. 适配器完整解析并落库真实 prompt_tokens 与 cached_tokens；
  2. 同一用户渠道连续 >= 30 次调用实证缓存命中率 >= 80%；
  3. 目标库 status=ready 文档经 JTokkit 实测总 Token <= 48K；
  4. 用户 10 分钟内在同一未变动知识库连续提问 >= 3 次。

### 4.3 争议 A2：AST-PageIndex + Agentic 多轮工具 vs 后端单跳预检索

- **初始分歧**：Neon 提议利用免费 Flexmark AST 目录树，向 ReAct Agent 开放 4 个渐进披露工具原语（list_kb_toc / search_kb_chunks / read_kb_section / query_wiki_graph）；Carbon 与 Helium 质疑多轮串行往返会摧毁在线 Web TTFT，并指出当前 ReActAgent 协议与线程地雷及同表混存父子块隐患。
- **三模型交叉质询**：
  - Carbon 挖出 DemoToolProvider.block() 在 Netty 线程崩溃与 ReActAgent 伪造纯文本工具协议两大高危缺陷，并从 PostgreSQL 内核指出“Parent 与 Child 同塞 kb_chunks 表会导致 300% 文本冗余、污染 BM25 avgdl 与增加 HNSW 过滤开销”，提出物理拆表（kb_sections + 纯净 kb_chunks）。
  - Helium 补充指出 toc_tree 存 char_offset 截取大文本存在 UTF-16/UTF-8 编码偏移错位炸弹，应以章节表 ID 直接锚定；同时提出不依赖弱模型自我反省的**确定性低置信度门控**。
- **明确否决项与原因**：**坚决否决将纯 Agentic 多轮探索设为 Web 在线默认链路**（3 轮串行往返致 TTFT 恶化至 6–15 秒且 BYOK 弱模型畸形调用率高）；**否决父子块同表混存与 char_offset 偏移截取**；推迟在在线快问首轮暴露 query_wiki_graph 等过多工具分散弱模型注意力。
- **最终采用方案**：
  1. **前置修基座**：清除 DemoToolProvider.block() 改为响应式 Mono，ReActAgent 升级标准 OpenAI tool_calls / role=tool 协议，删除 DemoService 禁止调工具的矛盾指令，畸形调用降级直答不中断流。
  2. **物理拆表与零偏移锚定**：新增 kb_sections 表统一承载 AST 章节与 Parent 完整代码块，kb_chunks 仅存纯净 Child 子块并外键关联 section_id，kb_documents.toc_tree 仅存轻骨架与 node_id 映射。
  3. **Web 在线有界混合态**：100% 请求先由后端单跳预检索打底（注入 Top-3~4 完整父章节 <= 6K Tokens + 命中文档缩略目录树 <= 500 Tokens），常规高置信提问直接 0 轮工具流式输出（TTFT 锁死在 1.5s 内）；仅当满足**确定性低置信度门控**（Reranker Top-1 < 0.45、或 Top-1 与 Top-3 差 < 0.08 且含对比意图、或命中代码块未闭合/被截断、或引用“见下一节/详见附录”未在上下文内）时，开放最多 **2 轮**有界钻取（仅限 search_kb_chunks 与 read_kb_section，单次返回硬截断 2,000–2,500 Tokens，累计上限 6,000 Tokens）。
  4. **MCP 全量释放**：完整的 4 原语渐进披露工具箱作为主力对外暴露给 **MCP Server**，服务对多轮延迟容忍度高且模型强悍的 Cursor / Claude Code 等 IDE 侧 Agent。
- **未来触发重审的硬性指标阈值**：仅当用户在前端显式勾选“深度调研/复杂架构 Demo 模式”且当前 BYOK 模型通过内置 10 题工具调用冒烟自检（格式合规率 >= 95%）时，才放宽单次会话上限至 max_tool_rounds = 4；标准快问模式默认值不变。

### 4.4 争议 A3：Wiki 派生视图定位与图谱演进边界

- **初始分歧**：Neon 提议将 Wiki 与 KB 建立血缘并引入 Graphiti 双时间轴（valid_from/valid_until）与单用户千级节点 Java 内存 PPR 多跳传播；Carbon 与 Helium 主张严守极简克制边界，废除磁盘双写并否决现阶段 PPR 与自动时间戳失效。
- **三模型交叉质询**：
  - Carbon 指出本地 wiki_vault 磁盘文件与 PG 双写无事务行锁，异步增量合并必发写覆盖，且百级粗粒度技术实体图上跑内存 PPR 易坍缩到 Spring/React 等超级枢纽节点并造成并发全表拉取内存浪费；同时警告静态技术文档 90% 缺日期，让 LLM 瞎猜时间戳自动失效极易误杀仍有效的备选 API，并强调 BYOK 下绝不允许后台静默跑 Sleep-Time 扣费任务。
  - Helium 核实 V10 四张 Wiki 表全无外键与唯一约束、删文必留孤儿节点，支持“只显不藏”的版本警示设计，同时给出精确的 PPR 启用量化门槛。
- **明确否决项与原因**：**坚决否决现阶段手搓 Java 内存 PPR 多跳**；**否决 LLM 自动推断 valid_until 静默过滤旧关系**；**否决保留本地 wiki_vault 作为主存储的库盘双写模式**；**否决 BYOK 后台静默自动消费用户 Token 编译/巡检**；坚决不引入 Neo4j 等独立图数据库。
- **最终采用方案**：
  1. **入口与主存储双收口**：关闭/隐藏脱离 KB 的独立 Wiki 二进制文件上传，统一走 KB 解析与入库链路；Wiki 重构为 KB 的**显式触发异步派生编译视图**（触发前估算并提示 Token 消耗）；编译后 Markdown 正文直接写入 PostgreSQL wiki_entities.compiled_content（以行锁或乐观锁保护并发增量合并），本地 wiki_vault 严格降级为可一键重生成的只读导出镜像。
  2. **血缘与唯一约束补齐**：新增多对多血缘表 wiki_entity_sources(entity_id, kb_doc_id, section_id) 与 (user_id, normalized_name) 唯一索引；KB 删除源文档时一条 SQL 即可将波及实体标记 stale = true 提示按需重编，彻底堵住删文脏摘要漏洞。
  3. **克制图检索与“只显不藏”版本标记**：彻底废弃内存空格扫描，给 wiki_entities / wiki_index 补齐统一分词 tsvector 与可选 vector(1024)，查询走 **PG 混合检索定位 Top-3 种子实体 + 单条 SQL 1-hop 关系扩展 + 回查 kb_sections 原文**；仅增加轻量显式 version_tag 与 status（active / deprecated / conflicting），遇到版本废弃或新旧冲突时并列呈现并高亮警示，绝不静默隐藏。
- **未来触发重审的硬性指标阈值**（三条满足后方立项内存 PPR 或自动双时间过滤）：
  1. 单用户知识库 > 300 篇文档，或 Wiki 归一化实体 > 1,000 个且关系边 > 3,000 条；
  2. 在 >= 100 条 Golden Dataset 的 >= 20 条多跳/版本替代专项题上，实证“统一混合检索 + 1-hop SQL”的 Recall@5 < 65% 且离线原型证实 PPR 净提升 >= 10 个百分点；
  3. 任何时间失效边均强制绑定 evidence_section_id 原文证据且经人工或二次校验后，才允许开启自动过滤。

### 4.5 争议 B1：中期真 BM25 与检索存储落点

- **初始分歧**：旧版文档主推 ParadeDB pg_search；Carbon 调研后纠偏协议风险，主张容器化用 VectorChord-BM25 或 PG + Meilisearch 副驾二选一；Neon 反对用 Meilisearch 接管 kb_chunks（指其并非真统计 IDF 引擎且破坏关系型 JOIN 与一致性）并提出双 Profile SPI；Helium 补入 2026 年 4 月 GA 的 Timescale pg_textsearch（PostgreSQL License）重构候选顺位。
- **三模型交叉质询与外部核实**：
  - Neon 犀利指出 Meilisearch 采用顺序分桶排序（words → typo → proximity → exactness）而非全局语料 IDF Okapi BM25，引入跨库双写还会撕裂 kb_sections/kb_chunks 事务级联与重试一致性；同时提醒 VectorChord-BM25 多租户共享表需注意全局 IDF 偏斜。
  - Helium 指出 DevKnowledge 尚无基础 Docker 化运维与双写对账体系，坚持 PostgreSQL 单库闭环为主线，并引入 100% 宽松 PostgreSQL License 的 Timescale pg_textsearch；经官方文档二次核实，pg_textsearch 明确要求 PostgreSQL 17/18/19（不支持 PG 16），而 VectorChord-BM25（ELv2/AGPLv3 双协议 + Apache-2.0 分词器）原生支持 PG 16/17+，两者在 Docker 阶段形成清晰互补。
- **明确否决项与原因**：**明确将 ParadeDB pg_search 降级/移出推荐主线**（单一 AGPL-3.0 协议在商业 SaaS 与私有化打包存在合规红线，且 macOS 原生编译摩擦高）；**否决 Meilisearch 接管核心 RAG 切片表 kb_chunks**；**否决在 < 100 万–500 万规模引入 Qdrant / Milvus / Elasticsearch / LanceDB**。
- **最终采用方案**：确立 **PostgreSQL 单库闭环 + 双 Profile LexicalSearchRepository SPI** 架构：
  - **默认 Profile（阶段一，100% 兼容 macOS Homebrew PG 16 与任意公有云托管 RDS）**：纯标准 PG 16 原生能力（UnifiedTextPreprocessor + setweight 多级权重 + 双通道布尔锚定 SQL + 可选 kb_term_df + 内置 pg_trgm 兼顾框搜子串与轻容错）。
  - **容器化真 BM25 Profile（阶段二，统一 docker-compose 交付后按需切换）**：
    - **第一顺位（容器同步升级至 PG 17+ 时）**：**Timescale pg_textsearch**（PostgreSQL License，零法务负担，原生 Block-Max WAND + <@> 负分 ASC，直接配置 text_config = 'simple' 承接 Java 预分词）。
    - **并列顺位（坚守 PG 16 或需要 RaBitQ 向量压缩一体镜像时）**：**VectorChord-BM25 + pg_tokenizer.rs**（非 DBaaS 闭源商用适用 ELv2 + Apache-2.0，上线须验证 <&> 负分 ASC、bm25_limit 默认 100 过滤召回与多租户 IDF 行为）。
  - **特定约束备选线**：仅当生产强制锁定不支持自装扩展的公有云托管 RDS 且产品将毫秒级拼写容错框搜定为核心卖点时，才外挂 MIT 协议的 **Meilisearch** 副驾并配套异步补偿与每日对账。
- **未来触发重审的硬性指标阈值**：
  - 触发阶段一 → 阶段二真 BM25 Profile（满足任一）：① 总切片 >= 10 万；② 词法通道 P95 > 150ms；③ 无 Reranker 降级态在 Golden Dataset 上较真 BM25 对照实验 NDCG@5 落后 >= 5 个百分点。
  - 触发阶段二 → 阶段三拆库或 DiskANN（满足任一）：① 向量总量 > 500 万且 VACUUM/内存挤占主库 OLTP；② 正式立项 GPU 支撑的 ColQwen2.5 多向量视觉直检；③ 持续 QPS > 300–500 且伴随十余个动态 ACL 过滤。

### 4.6 争议 B2：BGE-M3 / Learned Sparse + pgvector sparsevec 路线现实性

- **初始分歧**：探讨是否直接用 BGE-M3 稀疏向量写入本机已就绪的 pgvector 0.8.6 sparsevec 列以彻底告别中文分词。
- **三模型交叉质询**：三模型达成 **100% 高度一致否决**！Carbon 实证标准 OpenAI /v1/embeddings 协议（含硅基流动调 BGE-M3）只返回稠密向量不吐 sparse 权重，CPU ONNX 568M 模型批量入库长文档会造成数十秒至分钟级卡顿与 1.8–2.5GB 内存常驻，且 pgvector sparsevec HNSW 硬限制每行 <= 1,000 非零维；Neon 补充指出轻量级替代模型（SPLADE v3 / MiniCOIL）在中文技术语料存在明显语言短板，且子词权重无法替代精确代码字面匹配；Helium 进一步确认浏览器端量化运行亦不可行。
- **明确否决项与原因**：**坚决否决将 BGE-M3 / sparsevec 纳入默认主干**；不在默认表结构提前增加 sparse_embedding 空列，避免 1,000 非零维截断逻辑污染主代码。
- **最终采用方案**：保持 EmbeddingService 抽象边界干净，将 Learned Sparse 严格降级为**私有化可选高级插件**，现阶段零投入。
- **未来触发重审的硬性指标阈值**（三条须同时满足）：
  1. 具备独立 GPU 推理节点，或私有化部署书面锁定阿里云百炼 DashScope 专有协议（output_type=dense&sparse）；
  2. Golden Dataset 实证“代码双轨拆分 + 锚定/真 BM25 + Qwen3-Reranker”仍存在明显跨语言召回天花板；
  3. 离线 A/B 实证引入 BGE-M3 Sparse 能令 Recall@20 净提升 >= 8 个百分点且文档批量入库吞吐满足 SLA。

### 4.7 争议 B3：阶段一应用层 IDF 与布尔锚定方案

- **初始分歧**：Carbon 提议阶段一引入 HanLP Portable 并在 PG 拉取 LIMIT 100 候选后于 Java 内存重算精确 Okapi BM25；Neon 与 Helium 一致否决 Java 内存对 Top-100 重算，主张将拦截前置到 PostgreSQL SQL 层并简化分词器改造。
- **三模型交叉质询**：
  - Neon 与 Helium 独立指出了 Carbon 方案的同一致命漏洞：当高频废词把唯一命中罕见类名 RequestSpanMapper 的切片挤出 ts_rank_cd 的前 100 名时，拉 Top-100 到 Java 内存重算永远无法把它救回来，且维护 JVM 内每库 DF 缓存破坏 WebFlux 无状态扩展。
  - Neon 提出结合上层 AST 结构落地 PostgreSQL 原生 **setweight 三级赋权**（A=heading_path+code_symbols，B=技术词，C=正文），零额外往返即可给标题与代码符号 5 倍基础加权；Helium 进一步核查 Maven 仓库发现 HanLP Java 1.x Portable（1.8.6，2024 年 12 月）已处维护收尾期且 JAR 体积膨胀，主张最小外科手术复用现有 Jieba 单例 + 自定义词典，并用 **双通道锚定 UNION SQL（LIMIT 之前拦截）+ 可选轻量 kb_term_df 表** 同时兜底 Recall 与无 Reranker 排序。
- **明确否决项与原因**：**否决裸跑放大至 Top-50 的无锚定 ts_rank_cd**；**否决 LIMIT 100 + Java 内存重算 Okapi BM25**；**暂缓直接替换 HanLP 1.x Portable**。
- **最终采用方案**：
  1. **UnifiedTextPreprocessor**：单例 Jieba + 项目自定义词典 dev-tech-dict.txt + 代码标识符双轨展开 + cpp/csharp/dotnet 符号转写 + 计算机单字白名单 + 去重，同时统一收口 kb_chunks、knowledge_links（摘除 V3 english 触发器）与 wiki_index 全站三处搜索。
  2. **PG 原生 setweight + 双通道锚定 UNION SQL**：写入时用 setweight 区分标题/代码符号（A）、技术词（B）与正文（C）；查询时在 LIMIT 前分设锚定通道（Top-25）与泛召回通道（去重补足至 Top-50），确保罕见 API 100% 穿透水文封锁进入 RRF 与 Reranker 精排池。
  3. **可选轻量 kb_term_df(kb_id, term, df) 表**：文档入库/删文事务同步维护，查询时 < 1ms 主键 IN 点查动态识别当前库最罕见词充当锚定词，并在无 Reranker 降级时大幅提升 Top-5 排序精准度。
- **未来触发重审的硬性指标阈值**：
  - 分词器升级阈值：Golden Dataset 实证 Jieba + dev-tech-dict.txt 仍在中文复合长句上高频切错并导致 Recall@20 受损 >= 3pp 时，再专项评测新一代轻量中文分词库。
  - 切换阶段二真 BM25 扩展阈值：kb_term_df 更新引发明显锁等待或写入延迟 P95 > 500ms，或单库切片 >= 10 万致双通道 GIN 延迟 P95 > 150ms，或无 Reranker 态 NDCG@5 较真 BM25 扩展落后 >= 5pp。

### 4.8 六大争议终局裁决一页速查表

| 争议编号 | 核心议题 | 否决 / 降级项 | 最终采用定案 | 未来升级 / 重审硬阈值 |
| :--- | :--- | :--- | :--- | :--- |
| **A1** | 小库 CAG 全量直塞 | 否决自动默认路由与隐式缓存状态机 | 降级为默认关闭的显式手动开关（<= 40K–48K Tokens，JTokkit 计量 + 静态前缀 + 冷启动成本弹窗） | usage/cached_tokens 上线 + 渠道连续 30 次命中率 >= 80% + 库 <= 48K + 10 分钟内连续问 >= 3 次，才出轻量建议提示 |
| **A2** | AST-PageIndex + Agentic vs 预检索 | 否决 Web 默认纯多轮 Agentic、否决父子同表与 char_offset 截取 | kb_sections + 纯净 kb_chunks 拆表；Web 默认单跳预检索打底 + 确定性低置信门控最多 2 轮钻取；4 原语全量输出给 MCP | 显式勾选深度调研模式 + 模型通过内置 10 题工具调用冒烟（格式合规 >= 95%），才放宽至 4 轮 |
| **A3** | Wiki 派生视图与图谱边界 | 否决内存 PPR、自动 valid_until 失效、磁盘主存储双写与静默后台扣费 | Wiki 收编为 KB 显式触发派生视图（PG 单主存储 + wiki_entity_sources 血缘表 + 显式 version_tag/status 只显不藏 + 混合检索与 1-hop SQL） | 单库 > 300 篇或实体 > 1,000 / 边 > 3,000 + 多跳集 1-hop Recall@5 < 65% 且离线 PPR 净升 >= 10pp |
| **B1** | 中期真 BM25 与存储落点 | 降级 ParadeDB（AGPL-3.0）；否决 Meilisearch 管 kb_chunks；否决 < 5M 上 Qdrant/Milvus/ES | PG 单库闭环 + 双 Profile SPI：默认纯 PG 16；容器化升 PG 17+ 首选 Timescale pg_textsearch（PG License），留 PG 16 首选 VectorChord-BM25（ELv2/Apache-2.0）；云 RDS 受限分支再评 Meilisearch | 切片 >= 10 万、词法 P95 > 150ms 或无 Reranker NDCG@5 差 >= 5pp 切阶段二；> 500 万向量、ColQwen2.5 或 QPS > 300–500 再评 DiskANN/Qdrant |
| **B2** | BGE-M3 + pgvector sparsevec | 坚决移出默认主干，不提前加空列 | 降级为私有化可选插件（现阶段零投入，保持 EmbeddingService 边界清晰） | 具独立 GPU 或书面锁阿里云百炼专有协议 + 实证有跨语言瓶颈 + Recall@20 净升 >= 8pp |
| **B3** | 阶段一 IDF 与锚定方案 | 否决 LIMIT 100 Java 内存重算 BM25；暂缓替换收尾中的 HanLP 1.x | 单例 Jieba + dev-tech-dict.txt + 代码双轨拆分 + 符号转写 + 单字白名单 + PG setweight + 双通道锚定 UNION SQL + 可选 kb_term_df | 锁等待/写入 P95 > 500ms、双通道 P95 > 150ms 或无 Reranker NDCG@5 落后 >= 5pp 时切阶段二扩展 |

---

## 5. 面向 DevKnowledge 的融合知识架构与三阶段落地蓝图

### 5.1 统一融合架构图（PostgreSQL 单底座全站收口）

```text
====================================================================================
             DevKnowledge 融合知识库与混合检索架构（PostgreSQL 单底座）
====================================================================================
       [ Web 问答 / Demo 生成 ]        [ 全站导航框搜 ]        [ Cursor / Claude Code ]
                  │                           │                          │
                  ▼                           │                          ▼
┌─────────────────────────────────────────┐   │   ┌────────────────────────────────┐
│ L3 运行时控制面（多级路由 + 确定性门控）  │   │   │  MCP Server (Streamable HTTP)  │
│ • 默认单跳预检索打底(Top-4 父节+缩略TOC) │   │   │  全量 4 原语渐进披露工具箱：    │
│ • 确定性低置信门控 -> 最多 2 轮有界钻取   │   │   │  list_kb_toc / search_kb_chunks│
│ • 可选显式手动开关：全库精读 CAG (<=48K) │   │   │  read_kb_section / query_wiki  │
│ • 标准 OpenAI tool_calls + 非阻塞 Mono  │   │   └───────────────┬────────────────┘
└────────────────────┬────────────────────┘   │                   │
                     └──────────────┬─────────┴───────────────────┘
                                    ▼
┌──────────────────────────────────────────────────────────────────────────────────┐
│                 统一检索与文本预处理服务层（Spring Boot WebFlux）                  │
│ ┌──────────────────────────────────────┐ ┌─────────────────────────────────────┐ │
│ │ UnifiedTextPreprocessor（全站唯一）   │ │ 双 Profile 检索 SPI（可平滑切换）    │ │
│ │ • 单例 Jieba + dev-tech-dict.txt     │ │ • Profile A [默认 PG 16 / 云 RDS]： │ │
│ │ • 代码 camelCase/snake_case 双轨展开 │ │   setweight + 双通道锚定 UNION +    │ │
│ │ • C++/C#/.NET -> cpp/csharp/dotnet   │ │   可选 kb_term_df + pg_trgm         │ │
│ │ • 单字技术白名单 + 查询词去重         │ │ • Profile B [Docker 真 BM25]：      │ │
│ └──────────────────────────────────────┘ │   PG 17+ pg_textsearch (PG License) │ │
│ • RRF 加权融合 -> Qwen3-Reranker 独立分  │ │   或 PG 16 VectorChord-BM25 (ELv2)  │ │
│ • 最低相关性门控(rerank < 0.15 截断)     │ └─────────────────────────────────────┘ │
└───────────┬─────────────────────────────┬────────────────────────────┬───────────┘
            ▼                             ▼                            ▼
┌───────────────────────────┐ ┌───────────────────────────┐ ┌──────────────────────┐
│ L0/L1 原始证据与物理拆表   │ │ L2 Wiki 派生语义视图      │ │ 全站统一导航检索     │
│ • kb_documents:           │ │ • wiki_entities(PG主存储) │ │ • knowledge_links:   │
│   toc_tree(免费AST骨架)   │ │   compiled_content TEXT   │ │   摘除 V3 english    │
│   total_tokens(JTokkit)   │ │   (user_id,norm_name)唯一 │ │   改走 Unified 预分词│
│ • kb_sections(父章节表):  │ │   version_tag + status    │ │   + 内置 pg_trgm     │
│   唯一(doc_id,node_id)    │ │   tsv GIN + vector HNSW   │ │   毫秒级框搜与容错   │
│   存完整代码块与表格      │ │ • wiki_entity_sources:    │ │                      │
│ • kb_chunks(纯净子块表):  │ │   (entity_id,kb_doc_id,   │ │ • wiki_vault 磁盘:   │
│   256-384t, 外键section_id│ │    section_id) 血缘关联   │ │   降级为只读导出镜像 │
│   仅此处建 HNSW + GIN!    │ │   删文秒标 stale = true   │ │                      │
│   iterative_scan + halfvec│ │ • wiki_relations: 1-hop   │ │                      │
└───────────────────────────┘ └───────────────────────────┘ └──────────────────────┘
```

### 5.2 关键表结构与 SQL 落地参考（严格对齐全系列 V23–V27 迁移序列）

遵循仓库硬性约束（已提交的 V1–V22 严禁修改），与 [02 RAG 进阶与评估体系指南](02-rag-and-eval-system.md) 及 [04 技术栈扩充与演进路线图](04-tech-stack-and-roadmap.md) 保持完全统一的迁移号规划：

#### 1. V23 迁移核心片段（摘除 V3 english 触发器并统一 knowledge_links 词法通道）

```sql
-- V23__fix_indexes_and_fk_constraints.sql（检索收口关键片段）
-- 1) 必须摘除 V3 强制按 english 覆写 search_vector 的触发器，改由 Java UnifiedTextPreprocessor 写入 simple 预分词
DROP TRIGGER IF EXISTS trg_knowledge_links_search_vector ON knowledge_links;
DROP FUNCTION IF EXISTS knowledge_links_search_vector_trigger();

-- 2) 启用 PG 官方内置 pg_trgm（PostgreSQL License，零额外安装），支撑框架/链接标题子串与轻拼写容错框搜
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX IF NOT EXISTS idx_knowledge_links_title_trgm
    ON knowledge_links USING gin (lower(title) gin_trgm_ops);
```

#### 2. V26 迁移核心片段（kb_sections 与纯净 kb_chunks 拆表 + 免费 AST 目录树 + Wiki PG 单主存储与血缘表）

```sql
-- V26__upgrade_chunks_hierarchy_and_wiki_vectors.sql（物理拆表与 Wiki 血缘升级片段）
-- 1) 源文档表增加免费 Flexmark AST 目录树骨架与 JTokkit 精确 Token 计数
ALTER TABLE kb_documents
    ADD COLUMN IF NOT EXISTS toc_tree JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS total_tokens INT;

-- 2) 新增物理父章节表 kb_sections：同时充当 AST-PageIndex 节点与 Parent-Child 父块唯一载体（零偏移错位、零 3 倍文本冗余）
CREATE TABLE kb_sections (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    doc_id UUID NOT NULL REFERENCES kb_documents(id) ON DELETE CASCADE,
    node_id VARCHAR(64) NOT NULL,
    parent_node_id VARCHAR(64),
    heading_level SMALLINT NOT NULL DEFAULT 1,
    title TEXT NOT NULL,
    heading_path TEXT NOT NULL,
    section_order INT NOT NULL DEFAULT 0,
    token_count INT NOT NULL DEFAULT 0,
    has_code BOOLEAN NOT NULL DEFAULT FALSE,
    content TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (doc_id, node_id)
);
CREATE INDEX idx_kb_sections_kb_doc ON kb_sections(kb_id, doc_id, section_order);

-- 3) kb_chunks 保持 100% 纯净扁平子块表（仅存 256-384t 子块，HNSW 与 GIN/BM25 索引零层级污染）
ALTER TABLE kb_chunks
    ADD COLUMN IF NOT EXISTS section_id UUID REFERENCES kb_sections(id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS heading_path TEXT,
    ADD COLUMN IF NOT EXISTS token_count INT,
    ADD COLUMN IF NOT EXISTS metadata JSONB NOT NULL DEFAULT '{}'::jsonb;

CREATE INDEX IF NOT EXISTS idx_kb_chunks_section_id ON kb_chunks(section_id);
CREATE INDEX IF NOT EXISTS idx_kb_chunks_metadata_gin ON kb_chunks USING gin (metadata jsonb_path_ops);

-- 4) 可选轻量级库内词项 DF 统计表（<1ms 主键点查，辅助动态选取最罕见锚定词与无 Reranker 排序）
CREATE TABLE kb_term_df (
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    term TEXT NOT NULL,
    df INT NOT NULL DEFAULT 0,
    PRIMARY KEY (kb_id, term)
);

-- 5) Wiki 彻底收归 PG 单主存储、补齐唯一约束、版本警示字段与多对多原文血缘表
ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS normalized_name VARCHAR(255),
    ADD COLUMN IF NOT EXISTS compiled_content TEXT,
    ADD COLUMN IF NOT EXISTS version_tag VARCHAR(64),
    ADD COLUMN IF NOT EXISTS status VARCHAR(32) NOT NULL DEFAULT 'active', -- active / deprecated / conflicting
    ADD COLUMN IF NOT EXISTS stale BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS tsv tsvector,
    ADD COLUMN IF NOT EXISTS embedding vector(1024);

CREATE UNIQUE INDEX IF NOT EXISTS uk_wiki_entities_user_norm
    ON wiki_entities(user_id, normalized_name) WHERE normalized_name IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_wiki_entities_tsv ON wiki_entities USING gin(tsv);

CREATE TABLE wiki_entity_sources (
    entity_id UUID NOT NULL REFERENCES wiki_entities(id) ON DELETE CASCADE,
    kb_doc_id UUID NOT NULL REFERENCES kb_documents(id) ON DELETE CASCADE,
    section_id UUID REFERENCES kb_sections(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (entity_id, kb_doc_id)
);
CREATE INDEX idx_wiki_entity_sources_doc ON wiki_entity_sources(kb_doc_id);
```

#### 3. 阶段一默认 Profile SQL：setweight 写入 + 双通道核心词布尔锚定（LIMIT 前拦截）+ 关联回查完整父章节

```sql
-- 1) 入库时由 UnifiedTextPreprocessor 产出三段清洗词串，利用 PG 原生 setweight 赋权写入 kb_chunks.tsv：
--    A(1.0) = 标题面包屑 + 精确代码符号/类名/报错码；B(0.5) = 领域技术词典词；C(0.2) = 正文其余词
UPDATE kb_chunks
SET tsv = setweight(to_tsvector('simple', #{headingAndSymbolTokens}), 'A')
       || setweight(to_tsvector('simple', #{techDictTokens}), 'B')
       || setweight(to_tsvector('simple', #{bodyTokens}), 'C')
WHERE id = #{chunkId};

-- 2) 查询时在 LIMIT 前分通道拦截高区分度锚定词（保障罕见 API 绝不被高频综述水文挤出 Top-50），并一次 JOIN 回填完整父章节
WITH anchor_hits AS (
    SELECT c.id, c.section_id, c.doc_id, d.filename, c.chunk_index,
           COALESCE(s.content, c.content) AS full_content,
           COALESCE(s.heading_path, c.heading_path) AS heading_path,
           s.node_id,
           ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{anchorTsQuery}), 33) AS score,
           1 AS lane
    FROM kb_chunks c
    JOIN kb_documents d ON c.doc_id = d.id
    LEFT JOIN kb_sections s ON c.section_id = s.id
    WHERE c.kb_id = #{kbId}
      AND d.status = 'ready'
      AND c.tsv @@ to_tsquery('simple', #{anchorTsQuery})
    ORDER BY score DESC
    LIMIT 25
),
general_hits AS (
    SELECT c.id, c.section_id, c.doc_id, d.filename, c.chunk_index,
           COALESCE(s.content, c.content) AS full_content,
           COALESCE(s.heading_path, c.heading_path) AS heading_path,
           s.node_id,
           ts_rank_cd('{0.1, 0.2, 0.5, 1.0}', c.tsv, to_tsquery('simple', #{orTsQuery}), 33) AS score,
           2 AS lane
    FROM kb_chunks c
    JOIN kb_documents d ON c.doc_id = d.id
    LEFT JOIN kb_sections s ON c.section_id = s.id
    WHERE c.kb_id = #{kbId}
      AND d.status = 'ready'
      AND c.tsv @@ to_tsquery('simple', #{orTsQuery})
      AND c.id NOT IN (SELECT id FROM anchor_hits)
    ORDER BY score DESC
    LIMIT 25
)
SELECT id, section_id AS sectionId, doc_id AS docId, filename, node_id AS nodeId,
       heading_path AS headingPath, chunk_index AS chunkIndex, full_content AS content, score
FROM (SELECT * FROM anchor_hits UNION ALL SELECT * FROM general_hits) t
ORDER BY lane ASC, score DESC;
```

#### 4. 阶段二容器化真 BM25 Profile 参考 SQL（按 PG 版本二选一，均由 LexicalSearchRepository SPI 无缝切换）

```sql
-- 方案 2A（推荐首选，Docker 容器同步升至 PostgreSQL 17+）：Timescale pg_textsearch（PostgreSQL License）
-- 依赖：shared_preload_libraries = 'pg_textsearch'
CREATE EXTENSION IF NOT EXISTS pg_textsearch;
-- tokenized_text 存 UnifiedTextPreprocessor 产出的空格分隔标准化词串（含代码双轨拆分与 cpp/csharp 转写）
ALTER TABLE kb_chunks ADD COLUMN IF NOT EXISTS tokenized_text TEXT;
CREATE INDEX idx_kb_chunks_pg_textsearch_bm25
    ON kb_chunks USING bm25 (tokenized_text) WITH (text_config = 'simple');
-- 注意：<@> 返回负分，分值越小相关性越高，须按 ASC 排序
SELECT c.id, c.section_id, -(c.tokenized_text <@> #{tokenizedQuery}) AS bm25_score
FROM kb_chunks c
JOIN kb_documents d ON d.id = c.doc_id
WHERE c.kb_id = #{kbId} AND d.status = 'ready'
ORDER BY c.tokenized_text <@> #{tokenizedQuery} ASC
LIMIT 40;

-- 方案 2B（留在 PostgreSQL 16 或使用 tensorchord/vchord-suite 镜像）：VectorChord-BM25（ELv2 / AGPL-3.0）
-- 依赖：shared_preload_libraries = 'vchord, vchord_bm25, pg_tokenizer'
CREATE EXTENSION IF NOT EXISTS vchord_bm25 CASCADE;
-- 1.0+ 支持直接对标准 tsvector 建原生 BM25 页索引；<&> 返回负分须 ASC 排序，高过滤比场景需按压测调优 bm25_limit
CREATE INDEX idx_kb_chunks_vchord_bm25 ON kb_chunks USING bm25 (tsv bm25_ops);
```

### 5.3 前置拆弹清单与三阶段可执行落地蓝图

以下蓝图与 [04 技术栈扩充与演进路线图](04-tech-stack-and-roadmap.md) 的 Phase 0–Phase 3 节点完全对齐，严守先拆弹、后评测、再演进的纪律：

#### 前置阶段（Phase 0：安全、协议与 Docker 拆弹清单）

1. **数据库与配置拆弹**：立即关闭 application.yml 的 flyway.clean-on-validation-error=true（改 clean-disabled=true），抽离硬编码数据库密码/密钥、解耦 JWT Secret 与 AES 主密钥，并建立标准 docker-compose.yml 解决 V18 非标 zhparser 新环境冷启动阻断。
2. **响应式与工具协议拆弹**：清除 DemoToolProvider.java 第 166 行的 block()（ToolHandler 全面改为 Mono 返回），将 ReActAgent.java 升级为标准 OpenAI tool_calls / role=tool 协议并传播 SSE 取消，移除 DemoService.java 第 473 行禁止调工具的矛盾指令及第 361 行重复实例化分词器问题。
3. **观测与评测基线拆弹**：补齐 OpenAiCompatibleAdapter.java 的 stream_options.include_usage 真实 prompt/completion/cached_tokens 解析（弃用字符乘 1.5 估算）；基于 docs/test-data/ 现有文档构建 40 条冷启动 Golden Dataset（含中文、代码符号、报错码与同域负样本），锁定优化前基线分。

#### 阶段一（对接总路线图 Phase 1 与 Phase 2 前半：零中间件检索根治与双层底座）

1. **全站统一词法管道**：上线 UnifiedTextPreprocessor 单一组件（单例 Jieba + dev-tech-dict.txt + 代码双轨拆分 + cpp/csharp/dotnet 转写 + 单字白名单 + 去重）；通过 V23 摘除 knowledge_links 的 V3 english 触发器并启用内置 pg_trgm；彻底替换 WikiRetrievalService 内存空格扫描。
2. **物理拆表与免费 AST-PageIndex**：改造 MarkdownChunker（开启 Flexmark TablesExtension、代码块与表格原子保护、JTokkit Token 计数、零 LLM 成本输出 toc_tree）；按 V26 落地 kb_sections 父章节表 + 纯净 kb_chunks 子块检索表 + kb_documents.toc_tree/total_tokens + 可选 kb_term_df 表。
3. **PG 原生混合检索深化**：落地 setweight 多级权重写入 + 双通道核心词布尔锚定 UNION SQL（Top-50 宽召回）+ pgvector 0.8.6 SET LOCAL hnsw.iterative_scan = 'relaxed_order'；解耦 vectorScore / bm25Score / rrfScore / rerankScore 四个独立分值，上线 rerankScore < 0.15 最低相关性截断门控。
4. **Wiki 派生视图收口与显式 CAG 开关**：关闭独立 Wiki 二进制上传入口，改为 KB 显式触发异步编译；落地 PG 单主存储（wiki_entities.compiled_content）+ wiki_entity_sources 血缘表 + 显式 version_tag / status（只显不藏）+ 1-hop 关联检索；前端提供默认关闭的“全库精读 CAG 开关（<= 48K Tokens，附未命中成本弹窗）”。

#### 阶段二（对接总路线图 Phase 2 后半与 Phase 3 前半：有界混合 Agentic、MCP 与容器化真 BM25）

1. **有界混合 Agentic 与引用高亮闭环**：上线“单跳预检索打底 + 确定性低置信门控下最多 2 轮 read_kb_section / search_kb_chunks 钻取”，前端落地 Kotaemon / RAGFlow 式行内引用角标与侧栏原文定位高亮抽屉。
2. **MCP Server 对外供弹**：通过 Spring AI 1.1.x WebFlux MCP Starter 在 /mcp（Streamable HTTP + PAT）暴露完整 4 原语渐进披露工具箱，直接赋能 Cursor / Claude Code / Antigravity。
3. **触发阈值切换真 BM25 Profile**：在统一 docker-compose 交付成熟且触发 B1 硬阈值（切片 >= 10 万、词法 P95 > 150ms 或无 Reranker NDCG@5 差 >= 5pp）时，通过 LexicalSearchRepository SPI 无缝切换至 **Timescale pg_textsearch**（容器升 PG 17+ 首选）或 **VectorChord-BM25**（留 PG 16 首选），十万级以上同步启用 pgvector halfvec(1024) 索引减半内存；云托管 RDS 受限场景按需启用 PG + Meilisearch 备选线。

#### 阶段三（条件触发型远期演进：绝不提前过度建设）

1. **超 500 万–1,000 万向量扩容**：单库极限扩容采用 **pgvectorscale（StreamingDiskANN + SBQ）** 或 **VectorChord（RaBitQ）**；若同时叠加高 QPS 复杂动态 ACL 或多向量视觉直检则独立拆出 **Qdrant**（十亿级云原生拆出 **Milvus 2.6+**）。
2. **超 300 篇文档/库多跳瓶颈突破**：仅当 Golden Dataset 多跳专项实证 1-hop Recall@5 < 65% 且离线原型净提升 >= 10pp 时，再评估引入带度惩罚校准的轻量 PPR 图传播与证据链审核版双时间过滤。
3. **私有化 GPU / 专有云插件**：具备独立 GPU 推理节点或锁定阿里云百炼专有协议的私有化部署，按插件按需启用 **BGE-M3 + pgvector sparsevec** 与 **ColQwen2.5 / Docling + VLM** 多模态视觉直检。

---

## 6. 权威参考与 GitHub 开源项目索引

### 6.1 核心论文与范式原著

1. Andrej Karpathy — LLM Wiki Idea File（2026）：https://gist.github.com/karpathy/442a6bf555914893e9891c11519de94f
2. Anthropic — Contextual Retrieval（Contextual Embeddings + Contextual BM25）：https://www.anthropic.com/news/contextual-retrieval
3. RAPTOR: Recursive Abstractive Processing for Tree-Organized Retrieval（arXiv:2401.18059）：https://arxiv.org/abs/2401.18059
4. ColPali: Efficient Document Retrieval with Vision Language Models（arXiv:2407.01449）：https://arxiv.org/abs/2407.01449
5. LightRAG: Simple and Fast Retrieval-Augmented Generation（arXiv:2410.05779）：https://arxiv.org/abs/2410.05779
6. VisRAG: Vision-based Retrieval-augmented Generation on Multi-modality Documents（arXiv:2410.10594）：https://arxiv.org/abs/2410.10594
7. Meta — Memory Layers at Scale（arXiv:2412.09764）：https://arxiv.org/abs/2412.09764
8. Don't Do RAG: When Cache-Augmented Generation is All You Need for Knowledge Tasks（arXiv:2412.15605）：https://arxiv.org/abs/2412.15605
9. Zep: A Temporal Knowledge Graph Architecture for Agent Memory（arXiv:2501.13956）：https://arxiv.org/abs/2501.13956
10. HippoRAG 2: From RAG to Memory — Non-Parametric Continual Learning for Large Language Models（arXiv:2502.14802）：https://arxiv.org/abs/2502.14802
11. Sleep-time Compute: Beyond Inference Scaling at Test-time（arXiv:2504.13171）：https://arxiv.org/abs/2504.13171
12. Qwen3 Embedding & Reranker Technical Report（arXiv:2506.05176）：https://arxiv.org/abs/2506.05176
13. Stanford Hazy Research — Cartridges: Lightweight and General-Purpose Long Context Representations via Self-Study（arXiv:2506.06266）：https://arxiv.org/abs/2506.06266

### 6.2 GitHub 知识库范式与开源平台项目索引

- 树状目录推理检索：https://github.com/VectifyAI/PageIndex 、https://github.com/VectifyAI/pageindex-benchmarks 、https://github.com/VectifyAI/pageindex-mcp 、https://github.com/parthsarthi03/raptor
- 图谱知识库与时序记忆：https://github.com/microsoft/graphrag 、https://github.com/HKUDS/LightRAG 、https://github.com/OSU-NLP-Group/HippoRAG 、https://github.com/getzep/graphiti 、https://github.com/OpenSPG/KAG 、https://github.com/topoteretes/cognee
- CAG 与多模态视觉直检：https://github.com/hhhuang/CAG 、https://github.com/illuin-tech/colpali 、https://github.com/OpenBMB/VisRAG
- 结构化记忆与本地开发者检索：https://github.com/mem0ai/mem0 、https://github.com/letta-ai/letta 、https://github.com/tobi/qmd
- 综合开源知识库与 RAG 平台：https://github.com/infiniflow/ragflow 、https://github.com/langgenius/dify 、https://github.com/labring/FastGPT 、https://github.com/Mintplex-Labs/anything-llm 、https://github.com/onyx-dot-app/onyx 、https://github.com/Cinnamon/kotaemon 、https://github.com/MODSetter/SurfSense 、https://github.com/khoj-ai/khoj
- 文档与源码 AST 解析：https://github.com/docling-project/docling 、https://github.com/tree-sitter/tree-sitter

### 6.3 向量数据库、中文分词与 PostgreSQL 扩展参考

- pgvector（0.8+ Iterative Index Scans / halfvec / sparsevec，PostgreSQL License）：https://github.com/pgvector/pgvector
- Timescale pg_textsearch（原生 BM25 扩展，PostgreSQL License，支持 PG 17/18/19）：https://github.com/timescale/pg_textsearch
- Timescale pgvectorscale（StreamingDiskANN + SBQ，PostgreSQL License）：https://github.com/timescale/pgvectorscale
- VectorChord 与 VectorChord-BM25（AGPL-3.0 / ELv2 双协议，支持 PG 16/17+）：https://github.com/tensorchord/VectorChord 、https://github.com/tensorchord/VectorChord-bm25
- pg_tokenizer.rs（Apache-2.0 协议）：https://github.com/tensorchord/pg_tokenizer.rs
- ParadeDB pg_search（AGPL-3.0 协议，降级参考）：https://github.com/paradedb/paradedb
- pg_bigm（BSD 协议 2-gram 索引）：https://github.com/pgbigm/pg_bigm
- BAAI FlagEmbedding（BGE-M3）：https://github.com/FlagOpen/FlagEmbedding
- 阿里云百炼文本向量同步接口规范（dense&sparse）：https://help.aliyun.com/zh/model-studio/developer-reference/text-embedding-synchronous-api
- Qdrant（Apache-2.0）：https://github.com/qdrant/qdrant
- Milvus Full-Text Search（Sparse-BM25 & Jieba，Apache-2.0）：https://milvus.io/docs/full-text-search.md
- Weaviate（BSD-3-Clause，gse_ch & BM25F）：https://docs.weaviate.io/weaviate/config-refs/schema
- LanceDB（Apache-2.0）：https://docs.lancedb.com/
- Meilisearch（MIT，Charabia & Hybrid Search）：https://www.meilisearch.com/docs/learn/ai_powered_search/getting_started_with_ai_search
