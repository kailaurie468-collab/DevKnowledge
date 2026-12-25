# DevKnowledge 场景问题、技术难点与解决实践录

> 系列文档导航：[总览与导航](README.md) ｜ [01 前沿 Agent 与 Harness 手册](01-frontier-agent-and-harness.md) ｜ [02 RAG 进阶与评估体系指南](02-rag-and-eval-system.md) ｜ [03 现状架构与代码审计](03-codebase-audit-and-architecture-review.md) ｜ [04 技术栈扩充与演进路线图](04-tech-stack-and-roadmap.md) ｜ [05 知识库全范式与向量检索选型](05-knowledge-paradigms-and-vector-db.md) ｜ [06 术语大白话词典](06-glossary-plain-chinese.md) ｜ **07 场景难点与解决实践录（本文）**

---

## 使用说明

本实践录是 DevKnowledge 演进体系的**实战案例资产库与阶段复盘总账**，用于系统记录本项目「已完成的历史踩坑复盘」与「后续四阶段待攻克的场景难点 TODO 复盘坑位」。与前 6 篇偏重前沿理论、代码审计和路线规划的文档不同，本文只记录**真场景、真根因、真权衡、真验证与真遗留**，服务于三类高频用途：

1. **个人工程知识沉淀**：把每次排障、重构与性能调优背后的推理链和否决项留档，避免半年后重踩同类坑或忘记当年为什么这样设计。
2. **阶段交付技术复盘**：与 [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 第五章分阶段验收总门槛强绑定，每完成一个 Phase 必须将对应待攻克案例卡补全为标准七段式复盘并勾选状态。
3. **技术分享与项目面试素材**：每篇案例均按「场景背景 → 现象复现 → 排查路径 → 方案权衡 → 难点攻克 → 量化验证 → 方法论」的深度结构组织，可直接作为架构复盘讲稿或深度技术追问的证据底座。

> 事实基线声明：本文第二章全部 5 个历史案例均逐一核对仓库 进度.md 与当前真实源码及 Flyway 迁移脚本（最新 V22），严禁事后美化或编造指标；凡在 [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md) 与 [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) 中核实出的遗留边界或文档参数偏差，均在各案例「遗留边界与待续修项」中如实标注并关联后续 TODO 编号。文中不出现任何真实 API Key、JWT Secret、数据库密码等敏感明文。

---

## 目录

- [第一章：标准案例复盘模板](#第一章标准案例复盘模板)
  - [1.1 可直接复制的七段式标准复盘骨架](#11-可直接复制的七段式标准复盘骨架)
  - [1.2 填表自检准则](#12-填表自检准则)
- [第二章：已沉淀的历史实战案例库](#第二章已沉淀的历史实战案例库)
  - [案例 H-01：混合检索中 BM25 通道恒为零召回的深层排查与修复](#案例-h-01混合检索中-bm25-通道恒为零召回的深层排查与修复)
  - [案例 H-02：Embedding 批量向量化 HTTP 200 OK 却报响应异常的排查与限流治理](#案例-h-02embedding-批量向量化-http-200-ok-却报响应异常的排查与限流治理)
  - [案例 H-03：RAG 平均相似度仅 1.6% 的指标假象定位与四通道观测细化](#案例-h-03rag-平均相似度仅-16-的指标假象定位与四通道观测细化)
  - [案例 H-04：WebFlux 流式生成卡顿、SSE 取消泄漏与流式工具调用参数分片丢失治理](#案例-h-04webflux-流式生成卡顿sse-取消泄漏与流式工具调用参数分片丢失治理)
  - [案例 H-05：大文档内存溢出防护、Markdown AST 切分演进与失败文档可重试机制](#案例-h-05大文档内存溢出防护markdown-ast-切分演进与失败文档可重试机制)
- [第三章：后续演进场景难点与复盘 TODO 总账](#第三章后续演进场景难点与复盘-todo-总账)
  - [3.1 总账进度速览](#31-总账进度速览)
  - [3.2 Phase 0 立即止血阶段（3 项）](#32-phase-0-立即止血阶段3-项)
  - [3.3 Phase 1 评测基线与意图路由阶段（3 项）](#33-phase-1-评测基线与意图路由阶段3-项)
  - [3.4 Phase 2 Harness 核心与检索升级阶段（5 项）](#34-phase-2-harness-核心与检索升级阶段5-项)
  - [3.5 Phase 3 生态开放与记忆飞轮阶段（3 项）](#35-phase-3-生态开放与记忆飞轮阶段3-项)
- [第四章：持续沉淀与复盘验收纪律](#第四章持续沉淀与复盘验收纪律)
  - [4.1 与 04 路线图绑定的四条硬性写作纪律](#41-与-04-路线图绑定的四条硬性写作纪律)
  - [4.2 单案例入库标准闭环流程](#42-单案例入库标准闭环流程)

---

## 第一章：标准案例复盘模板

后续每完成一个第三章的待攻克场景难点，或在线上/开发中遇到新的高价值故障与架构权衡，均直接复制下方七段式模板展开成文。模板刻意把「排查弯路」「被否决的方案」与「遗留边界」列为必填项，确保复盘经得起追问，而不是流水账式的变更日志。

### 1.1 可直接复制的七段式标准复盘骨架

```text
### 案例 [编号]：[一句话概括核心场景问题与最终解决动作]

- 关联信息：对应路线图 [P?-T??] ｜ 关联审计 [P?-??] ｜ 涉及模块 [后端/前端/数据库] ｜ 完成日期 [YYYY-MM-DD] ｜ 状态 [已沉淀]

#### 1. 场景背景
- 业务目标与触发背景：在什么业务迭代或用户操作链路下暴露该需求/难题？
- 当时系统基线与约束：技术栈版本、并发/内存/多用户 BYOK/数据库不可变迁移等硬约束。

#### 2. 问题现象与复现
- 可观测现象：页面表现、错误日志摘要、异常指标值或性能退化现象。
- 最小复现路径：给出确定性的输入样本、配置条件与操作步骤（确保他人可复现）。
- 影响范围：波及哪些业务链路、数据表或用户群体？

#### 3. 根因排查路径
- 排查假设与验证步骤：按时间线记录从表象向底层逐层收缩范围的证据链。
- 曾走过的弯路或误判：如实记录哪些初步猜想被证伪、为何会被误导。
- 最终坐实的源码级根因：精确到文件路径、类/方法名、SQL 语句或协议字段的本质原因。

#### 4. 候选方案对比与架构权衡
| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A | ... | ... | ... | 否决：... |
| 方案 B | ... | ... | ... | 否决：... |
| 方案 C | ... | ... | ... | 采用：... |

#### 5. 最终实现与关键难点攻克
- 改动落点清单：列出核心修改的 Java 类、前端组件、SQL 迁移文件与配置键。
- 关键实现细节：重点写清边界条件处理、并发/非阻塞安全、兼容降级与幂等保障。

#### 6. 量化验证结果与遗留边界
| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 核心效果/正确性指标 | ... | ... | 单测 / 离线评测 / 真实库端到端 |
| 耗时 / 内存 / 成本指标 | ... | ... | RequestTiming / 监控面板 / 压测 |
| 自动化回归与构建 | ... | ... | mvn test / npm run build / CI 门禁 |

- 遗留边界与待续修项：如实记录当前方案未覆盖的极端边界、技术债或计划在下一阶段继续演进的关联 TODO。

#### 7. 可迁移方法论与避坑清单
- 原则一：[从本次个案提炼出的通用工程原则]
- 原则二：[架构或排障层面的防复发护栏]
- 避坑清单：[下次做类似改造前必须提前核对的 2-3 条检查项]
```

### 1.2 填表自检准则

提交案例复盘前，作者必须逐条核对以下 6 项自检标准：

| 自检项 | 合格标准 | 常见反模式（直接打回） |
|---|---|---|
| 事实与源码一致 | 所有类名、方法名、配置参数、SQL 与迁移号均与当前仓库代码逐字核对 | 凭记忆写参数值，导致文档声称值与代码常量不一致 |
| 基线与结果量化 | 至少包含 1 组改造前基线数据与改造后实测对比，并写明采集手段 | 只写“性能大幅提升”“召回明显变好”等纯主观形容词 |
| 权衡与否决留档 | 至少对比 2 个候选方案，明确写出被否决方案的致命短板或适用边界 | 只展示最终方案，不交代为什么不选更常见或更重的替代品 |
| 遗留边界诚实披露 | 客观写出当前解法的局限、未闭环的边缘场景及后续衔接 TODO 编号 | 假装问题 100% 完美终结，掩盖已知边界坑 |
| 脱敏与安全合规 | 严禁出现真实 API Key、JWT 密钥、数据库密码、真实用户隐私或内网敏感地址 | 直接粘贴未经脱敏的 curl 命令、响应头或应用配置片段 |
| 文档纯文本规范 | 非代码块区域零反引号、零 HTML code 标签、代码块严格成对闭合、链接零断链 | 在正文、列表或表格单元格中夹杂行内反引号 |

---

## 第二章：已沉淀的历史实战案例库

本章收录 DevKnowledge 从 0 到 L2.5 原型演进过程中已真实排查并修复的 **5 个经典工程难点**。每个案例严格还原当时的问题上下文、走过的弯路、最终修复动作，并对照 [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md) 与 [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) 的源码审计结果，诚实标注遗留边界与后续闭环路线。

---

### 案例 H-01：混合检索中 BM25 通道恒为零召回的深层排查与修复

- 关联信息：阶段 Phase 3c 混合检索演进 ｜ 涉及模块 后端检索与 PostgreSQL 全文索引 ｜ 状态 已修复（含遗留深化项 → P0-T03 / P1-T05 / P2-T04）

#### 1. 场景背景
DevKnowledge 在 Phase 3c 为知识库引入三阶段混合检索链路：BM25 关键词通道（top-20）与 Embedding 向量通道（top-20）双路召回，经 RRF（k=60）融合后再交由 Qwen3-Reranker 精排。词法检索依托 PostgreSQL 16 原生 tsvector + GIN 索引（V12 建列），期间经历了 Java Jieba 预分词（V12）→ 尝试 PostgreSQL 中文扩展 zhparser（V18）→ 因代码符号污染回退 simple（V19）的曲折演进。

#### 2. 问题现象与复现
- 现象：在混合检索中，向量通道稳定召回 top-20 切片，但 BM25 通道日志与检索结果恒为 0 条，混合检索实质退化为纯向量单通道。
- 复现路径：向知识库入库包含中文与英文技术术语的文档（例如 React Navigation 导航库使用指南），发起中文或中英混合提问，调用 KbService.searchKbVectorWithStats 或 GET /api/kb/{id}/search/bm25，观察日志显示 BM25 召回 0 条。
- 影响范围：依赖精确关键字、框架名、报错码召回的技术问答失去词法护航，RRF 融合退化。

#### 3. 根因排查路径
该故障的排查过程极具警示价值——团队曾两次基于错误直觉做过无效修复，最终逐层比对入库 SQL 与查询 SQL 才挖出**三重 Bug 叠加**的本质原因：

1. **第一轮弯路（AND 语义 + 误判 zhparser）**：V12 初版使用 JiebaSegmenter.buildTsQuery()，将查询词项以 &（AND）连接，4 个词缺一即 0 命中。V18 尝试切到 PostgreSQL zhparser 中文扩展，结果发现技术文档中大量代码标点被 zhparser 切出噪声 token，导致 tsv 膨胀与干扰，不得不在 V19 回退至 simple 配置。
2. **第二轮误判（误信 websearch_to_tsquery 为 OR 且误以为两侧已统一）**：回退 simple 后曾将查询改为 websearch_to_tsquery('simple', query)，误以为该函数自动使用 OR 连接并声称入库与查询全部交给 PostgreSQL 完成。核查官方文档与真实代码后两项假设全部证伪：
   - PostgreSQL 的 websearch_to_tsquery 对未加引号的多词默认使用 &（AND）连接，只有用户显式写出关键词 or 才是 |（OR）。
   - 入库侧 KbService.chunkAndEmbed 实际仍调用 jiebaSegmenter.segment() 预分词后再经 to_tsvector('simple', ...) 写入（产生独立词项如 导航、库），而查询侧把原始中文句直接交给 PG simple 解析器——simple 配置根本不切分中文，整串连续汉字被当作单个 lexeme（如 导航库），永远无法与 tsv 内的分词结果匹配。
3. **第三重隐蔽根因（V19 存量两套 tokenization 混存）**：核查 V19__bm25_switch_to_jieba_simple.sql 发现，该迁移脚本执行了 UPDATE kb_chunks SET tsv = to_tsvector('simple', content) 直接用未分词原始正文回填存量切片；而 V19 之后新入库的文档走 Java Jieba 预分词。同一张 kb_chunks 表里并存两套完全不兼容的词项体系。

#### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：继续调优 zhparser 扩展 | 定制 zhparser 标点忽略与自定义词典 | 数据库层原生切分中文 | 技术代码标点仍易误切；非标准 C 扩展需手工编译，直接阻断标准 PG 16 容器冷启动（后在审计 P0-10 坐实） | 否决：维护与部署摩擦远大于收益 |
| 方案 B：立即拆分引入 Elasticsearch / Weaviate | 将全文检索外迁至专业搜索引擎 | 原生真 BM25 与成熟中文插件 | 百万切片内引入 2–4GB 内存底噪、跨库双写一致性与删文同步负担 | 否决：与单机轻量定位违背 |
| 方案 C：Java Jieba 统一管道 + OR tsquery + 存量重建 | 入库与查询强制共享 cleanTokens 管道，OR 召回配合长度归一，补重建接口洗清 V19 存量 | 零新中间件、强保证入库/查询词项一致、精准召回交给下游 Reranker 兜底 | ts_rank_cd 仍缺全局 IDF，需后续阶段按阈值再演进 | 采用：当时止血最快且可验证闭环 |

#### 5. 最终实现与关键难点攻克
- **收口公共清洗管道（JiebaSegmenter.java）**：将分词预处理抽离为单一私有方法 cleanTokens()，按 6 步过滤（Jieba SEARCH 模式切分 → stripPunctuation 去首尾标点保留 + # _ → HAS_CONTENT 正则剔除纯符号 → SINGLE_CHAR_CJK 过滤单字中文 → 中英文 STOP_WORDS 停用词过滤 → 限制 50 字符防乱码）。新增 buildOrTsQuery()，与入库 segment() 共用 cleanTokens() 并以 | 拼接。
- **防运算符注入转义（JiebaSegmenter.quoteLexeme）**：将每个词项用单引号包裹并转义内部反斜杠与单引号，避免技术查询中常见的 & | ! ( ) : * 被 to_tsquery 误解析为语法运算符而抛出 SQL 语法错。
- **长度归一化打分（KbChunkMapper.java:47-57）**：searchByBm25 切换为 to_tsquery('simple', #{tsQuery})，使用 ts_rank_cd(c.tsv, ..., 33)。归一化掩码 33 等价于 1 | 32：1 代表按文档长度对数归一化（抵消长 chunk 天然高频偏置），32 将得分映射到 0–1 区间。
- **低内存存量重建（KbService.reindexBm25 + KbChunkMapper.updateTsvById）**：新增管理端点 POST /api/kb/{id}/reindex-bm25；查询存量切片时刻意通过 LambdaQueryWrapper.select(KbChunk::getId, KbChunk::getContent) 仅拉取 id 与正文，规避把大量 1024 维向量字段一并读入 JVM 堆内存，再用 Jieba 逐条重写 tsv。

#### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 中文混合检索 BM25 召回数 | 恒为 0 条 | 稳定恢复双通道并行召回 | 混合检索日志与 V22 面板 bm25_count 实测 |
| 入库与查询词项一致性 | 两侧分裂（Jieba 词项 vs 原文整串） | 100% 共享 cleanTokens 管道 | JiebaSegmenterTest.OrTsQueryTests.indexAndQueryTokensMatch 单测断言 |
| 自动化回归测试 | 无 OR tsquery 覆盖 | 新增 4 组 OrTsQueryTests，全类 20+ 单测通过 | backend/src/test/java/com/devknowledge/service/JiebaSegmenterTest.java |

- **遗留边界与待续修项（审计与三模型评审核实）**：
  1. **单字技术词误杀与代码标识符失明**：SINGLE_CHAR_CJK 把“树、锁、库、表、栈、堆、流、图”等核心计算机单字一刀切删除；camelCase / snake_case 代码标识符未做双轨拆分；且入库走 to_tsvector('simple', ...) 会被 PG 解析器剥离 C++/C# 符号，而查询侧 quoteLexeme 单引号字面量绕过解析器保留原样，造成二次错位（见审计 P1-07 与 05 文档第 3.1 节）→ 已排入 **Phase 1 P1-T05（UnifiedTextPreprocessor 根治）**。
  2. **无全局 IDF 权重**：ts_rank_cd 仍非真 BM25，高频综述水文可能把罕见类名挤出 LIMIT 20 候选池 → 已排入 **Phase 2 P2-T04（setweight + 双通道锚定 SQL + 双 Profile 真 BM25 SPI）**。
  3. **V18 遗留部署阻断**：已提交的 V18__optimize_bm25_tsvector.sql 仍含 CREATE EXTENSION zhparser，阻断全新标准 PG 16 环境冷启动（审计 P0-10）→ 已排入 **Phase 0 P0-T03**。

#### 7. 可迁移方法论与避坑清单
- **入库与查询词法管道同源铁律**：凡是采用应用层预分词接入数据库全文索引的架构，入库与查询必须调用同一套预处理函数，并写死“入库分词结果集 == 查询词项集”的单元测试不变量。
- **切忌凭函数名猜数据库语义**：websearch_to_tsquery 听起来像搜索引擎宽容匹配，实则默认为严格 AND；动关键检索 SQL 前必须用 EXPLAIN 与 SELECT to_tsvector / websearch_to_tsquery 实测输出词项。
- **存量数据回填禁止绕过应用层预处理**：若索引依赖 Java 侧自定义分词，严禁直接写一条纯 SQL UPDATE 用原文回填旧数据，否则同一张表立刻分裂为两套互斥索引。

---

### 案例 H-02：Embedding 批量向量化 HTTP 200 OK 却报响应异常的排查与限流治理

- 关联信息：阶段 Phase 3b–3c Embedding 稳定化 ｜ 涉及模块 后端 EmbeddingService / KbService ｜ 状态 已修复（含文档偏差核实与遗留深化项 → P1-T08 / P2-T04）

#### 1. 场景背景
在 Phase 3b 落地文档切分与批量向量化后，系统通过 Spring WebFlux 的 WebClient 调用用户配置的 OpenAI 兼容 /v1/embeddings 端点，将文档切片批量转为 1024 维 float 向量并存入 pgvector。

#### 2. 问题现象与复现
- 现象：配置页单条测试文本（"test"）连通性 100% 正常，但上传中等长度或长 Markdown 技术文档进入异步向量化后，日志出现极其反直觉的报错——上游 API 明确返回了 HTTP 200 OK，服务端却抛出 WebClientResponseException 响应读取失败，导致文档状态转为 error；批量上传多文档时还会伴随偶发 429 限流或单次超 8191 token 报错。
- 复现路径：上传一篇切分出 15–20 个 chunk 的技术文档，按原始 batchSize=20 一次性发往 /v1/embeddings（1024 维），在未调大 WebClient 默认缓冲区的情况下稳定复现 200 OK 异常。
- 影响范围：几乎所有超过十余个切片的真实技术文档无法完成入库向量化。

#### 3. 根因排查路径
1. **排除认证与上游服务端故障**：HTTP 状态码为 200 OK 且单条短文本正常，说明 API Key、Base URL 与网络连通均无问题，故障必然发生在响应体接收或解码阶段。
2. **测算响应体载荷大小定位 256KB 暗礁**：每条 1024 维高精度浮点数向量在 JSON 数组中平均占 15KB–25KB；当单批发送 15–20 条切片时，返回的 JSON 响应体轻松膨胀至 300KB–500KB 以上。Spring WebFlux WebClient 内置编解码器的默认 maxInMemorySize 仅为 **256KB（262,144 字节）**，响应头 200 OK 到达后在聚合 DataBuffer 时即触发缓冲溢出异常。
3. **顺藤摸瓜挖出三项伴生隐患**：
   - 单批 20 个 chunk（每个最高约 1000 字符）总 Token 数在中文密集场景下容易撞上 OpenAI 类模型单次请求的 8191 token 上限；
   - 循环连续打批次无任何间隔，易触发中转商或官方的短时并发 RPM 限流（HTTP 429）；
   - testConnection() 曾硬编码测试模型名，导致用户配置第三方 Embedding 模型时连通性测试失真。

#### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：改为逐条单发 Embedding | 每次请求只传 1 个 chunk，响应体仅 ~20KB | 完全避开 256KB 缓冲限制 | 100 块文档需 100 次 HTTP 往返，耗时长 5–10 倍且极易触发 RPM 429 | 否决：吞吐过差且加重限流 |
| 方案 B：把 WebClient 缓冲直接拉满至 32MB+ | 一劳永逸放大内存上限 | 无需改批次逻辑 | 仍解决不了单批超 8191 token 上限，且多文档并发解析时可能放大堆内存峰值 | 否决：治标不治本 |
| 方案 C：适度扩容缓冲 + 降批至 5 + 批间节流 + 文本截断 + 动态模型测试 | ExchangeStrategies 扩容缓冲，batch 从 20 降至 5，批间加 200ms 延迟，单文本截断并传动态模型名 | 兼顾吞吐、内存安全、token 上限与限流友好 | 固定 200ms 延迟对极大文档略增总入库耗时，但不阻塞用户主请求线程 | 采用：成本最低且根治多重瓶颈 |

#### 5. 最终实现与关键难点攻克
- **WebClient 缓冲区扩容（EmbeddingService.java:41-43）**：通过 ExchangeStrategies 调高 defaultCodecs().maxInMemorySize。需要**如实勘误**的是：进度.md 记录为扩容至 4MB，而本次源码只读审计核实 EmbeddingService.java:42 实际代码为 **2MB（2 * 1024 * 1024）**。按 batch=5、每条 1024 维约 20KB 测算，单次响应约 100KB–150KB，2MB 已具备 10 倍以上安全余量，且已将该文档漂移记录在审计 P2-07 中待统一口径。
- **批次缩容与节流（KbService.java:362-385）**：将分批大小由 20 下调至 partition(chunks, 5)，将单批输入稳定控制在 8191 token 红线之内；每批向量化并落库后执行 200ms 批间间隔平滑流量；同步将全局向量维度通过 V11 迁移统一为 VECTOR_DIMENSION = 1024。
- **超长文本防御与连通性改进（EmbeddingService.java:24、53-55、121-141、159-167）**：对单条超长切片执行前置截断（MAX_CHARS_PER_TEXT = 16000）；编写 extractApiError() 解析 OpenAI 嵌套 error.message 与简单 error 字段；testConnection() 改为接收前端实际配置的 modelName。

#### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 批量向量化 200 OK 溢出率 | 15+ chunk 文档稳定失败 | 0 次缓冲溢出 | 真实文档批量上传与入库状态核验 |
| 单批载荷峰值（估算） | 20×1024 维（~400KB+，击穿 256KB） | 5×1024 维（~100KB，远低于 2MB 上限） | EmbeddingService.java:42 与 KbService.java:362 源码核实 |
| 单元测试覆盖 | 无专项测试 | EmbeddingServiceTest 9 个用例通过 | backend/src/test/java/com/devknowledge/service/EmbeddingServiceTest.java |

- **遗留边界与待续修项（审计 P1-06、P2-07 核实）**：
  1. **死代码与错误降级**：EmbeddingService.java:121-141 的 extractApiError() 未在 catch (WebClientResponseException) 分支中被调用，错误提示仍退化为泛化状态码，待在 **Phase 2 P2-T04** 正式接线。
  2. **V15 模型名未生效与强传 dimensions=1024**：KbService.java:338/557 仍读 kb.getEmbeddingModel() 而忽略 V15 迁移至 user_embedding_configs 的 model_name，且硬传 dimensions=1024 导致 BGE-M3 等非 Matryoshka 模型报错；同时未按响应 item.get("index") 排序、未校验返回维数、缺少超时与指数退避重试，MAX_CHARS_PER_TEXT=16000 对中文偏大 → 已全量排入 **Phase 2 P2-T04**，文档 4MB/2MB 口径偏差排入 **Phase 1 P1-T08**。

#### 7. 可迁移方法论与避坑清单
- **WebFlux 调用向量/大模型接口必显式配 maxInMemorySize**：Spring WebClient 默认 256KB 极易被高维浮点向量数组或长 JSON 响应静默击穿，且报错表现为极具迷惑性的“HTTP 200 OK 异常”。
- **批量调外部 AI API 必须同时算清三笔账**：单批响应字节数（防本地缓冲溢出）、单批总 Token 数（防上游窗口 400）、单位时间 RPM/TPM（防 429）。
- **改动常量后必须同步自查文档与死代码**：编写完辅助方法（如 extractApiError）必须配一条单测覆盖其调用链，防止重构时脱钩变成零调用死代码。

---

### 案例 H-03：RAG 平均相似度仅 1.6% 的指标假象定位与四通道观测细化

- 关联信息：阶段 Phase 3c / V22 观测升级 ｜ 涉及模块 后端 KbService / RagMetric / 前端 RagMetrics ｜ 状态 已修复（含精排分覆写与折线图遗留 → P1-T07 / P2-T04）

#### 1. 场景背景
项目在 V9 建立了 rag_metrics 表并在设置页提供 RAG 检索指标看板，展示平均相似度、检索耗时、RAG 使用率、7 天趋势图及最近 20 条明细。接入 BM25 + 向量 + RRF 融合排序后，监控面板上的核心质量指标突然出现断崖式下跌。

#### 2. 问题现象与复现
- 现象：设置页“平均相似度”长期停留在 **1.6% 左右**，仿佛检索完全未命中；但人工抽查检索返回的 chunk 内容与生成的 Demo 代码质量却明显命中了知识库相关段落。此外，旧版详情表只展示总命中数，无法分辨 BM25、向量、融合、精排四个环节各自发生了什么；更早一版还出现过历史记录 RAG 篇数显示 0、详情页 Demo 标题显示“未知”的关联缺失 Bug。
- 复现路径：开启混合检索生成若干次 Demo 后打开 设置 → RAG 检索指标，观察旧口径下 avgSimilarity 稳定落在 0.015–0.017 区间（渲染为 1.5%–1.7%）。
- 影响范围：研发无法通过看板判断混合检索真实健康度，极易被虚假低分误导去盲调切分或更换 Embedding 模型。

#### 3. 根因排查路径
1. **核对源码级真实根因（RrfRanker.java:29-68 与 KbService.java:576-577）**：深入核查 RrfRanker.merge(List<T> list1, List<T> list2, ...) 源码发现，该方法是**纯泛型方法**，内部 rrfScores（公式 1.0 / (k + rank)，其中 rank 从 0 起算、首名为 1/60 ≈ 1.67%）仅存于局部 Map 用于排序，**从未改写过 KbChunkSearchResult.score**。真正导致 ~1.6% 极低分的源码根因在于：KbService.java:576-577 调用 rrfRanker.merge(bm25Results, vectorResults, 60, ...) 时将 bm25Results 作为第一参数 list1 传入，RrfRanker.java:51、59 的 idToItem.putIfAbsent(id, item) 令所有被 BM25 命中的切片（包括双通道共现切片）保留了 bm25Results 实例——其 score 字段承载的是 PostgreSQL ts_rank_cd(..., 33) 覆盖密度分，在短词查询下典型值恰好落在 **0.01–0.03（即 1%–3%）**量级，前端乘 100 渲染后直接呈现为 ~1.6% 的“极低相似度”。
2. **如实勘误历史文档归因偏差**：由于 ts_rank_cd(..., 33) 的 1%–3% 低分与 RRF 单路首名 1/60 ≈ 1.67% 在数值上高度撞车，当年 进度.md、V22__rag_metrics_channels.sql 注释及 RagMetrics.tsx 前端提示语误判为“直接把 RRF 排名分存成了相似度”。尽管口头归因存在偏差，但“把非余弦量纲的低分直接写入 avg_similarity 制造假象”的结论本身成立，因此 V22 最终落地在 KbService.java:624-643 通过 vectorScoreById 将结果分数统一覆写回向量余弦分，确实消除了 ~1.6% 假象。
3. **同步查清关联展示异常**：早前保存 RagMetric 时在 Demo 落库前尚未拿到 demoId，导致外键关联缺失、历史详情显示“未知”且列表 RAG 篇数归零。

#### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：给低量纲融合/词法分数乘固定系数放大到 0–1 | 如 score × 30 强行拉伸展示 | 改动仅 1 行，无需动表 | 放大后的数字既不是余弦相似度也不是概率，纯属掩耳盗铃 | 否决：破坏指标真实物理含义 |
| 方案 B：原地 UPDATE 清洗旧 rag_metrics 数据 | 清空或估算回填历史记录 | 趋势图看似连续 | 历史原始向量分已丢失，篡改历史观测记录违背审计原则 | 否决：不可伪造历史指标 |
| 方案 C：V22 新增四通道明细列 + 切换余弦口径 + 前端新旧口径隔离 | V22 补齐 bm25_count / vector_count / merged_count / rerank_used；写入真实向量余弦均值；前端凭 vectorCount 是否非空隔离统计与趋势图 | 语义透明、可观测四通道漏斗、不污染历史数据 | 需接受过渡期新旧记录并存，表格需加星号注释说明 | 采用：指标可信且排查维度大幅增强 |

#### 5. 最终实现与关键难点攻克
- **数据库与实体扩展（V22__rag_metrics_channels.sql + RagMetric.java）**：新增 bm25_count、vector_count、merged_count、rerank_used 四列，用 vector_count IS NOT NULL 天然作为新旧口径的分水岭。
- **检索服务封装通道统计（KbService.java:524-649）**：新增 searchKbVectorWithStats() 返回 HybridSearchOutcome（包含最终结果与四通道计数及 rerankUsed 标志）；在融合前保留向量通道余弦相似度均值，并于 KbService.java:624-643 用 vectorScoreById 将命中结果的 score 替换回向量余弦分；同时在 DemoService 改为预生成 demoId 传参关联 RagMetric，彻底修复历史记录关联“未知”问题。
- **前端观测看板升级（RagMetrics.tsx）**：概览卡由 3 张增至 6 张（新增 BM25 平均召回 / 向量平均召回 / 融合后平均结果）；详情表补齐 BM25 / 向量 / 最终 / 精排四列；概览平均相似度与 7 天趋势图仅汇总 vectorCount != null 的新口径记录，旧记录在表格中标注星号与口径说明。

#### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 看板平均相似度口径 | RrfRanker putIfAbsent 保留 BM25 ts_rank_cd 覆盖密度分（典型 1%–3%，历史文档误记为 RRF 分 ~1.6%） | 向量通道真实余弦相似度（典型 60%–85%） | V22 迁移后 RagMetrics.tsx 与 RrfRanker.java:29-68 源码核实 |
| 检索链路可观测粒度 | 仅总命中数与总耗时 | 拆分 BM25 / 向量 / 融合 / 精排四通道明细 | V22__rag_metrics_channels.sql 与 RagMetrics.tsx |
| Demo 与 RAG 指标关联 | 部分历史记录显示“未知”与 0 篇 | 预生成 demoId 精确关联 | DemoService 落库核验 |

- **遗留边界与待续修项（审计 P1-04、P1-13、P2-01 与 02 文档核实）**：
  1. **Reranker 精排分被覆写与跨通道混算**：KbService.java:624-643 在 Reranker 精排后仅复用顺序，却用 vectorScoreById 覆写了结果分数，把交叉编码器昂贵算出的 relevance_score 直接丢弃；而仅由 BM25 命中、不在 vectorResults 内的切片仍残留 ts_rank_cd 分值（如 0.08），与向量余弦分混在一起求均值写入 avg_similarity（审计 P1-04 → **Phase 2 P2-T04** 拆分为 vectorScore / bm25Score / rrfScore / rerankScore 四个独立字段并加最低相关性门控）。
  2. **SVG 折线图语法 Bug**：RagMetrics.tsx:114-125 将 polyline 的 points 拼成带百分号的 0%,100% 语法，被浏览器丢弃导致折线不可见只剩圆点（审计 P2-01 → **Phase 1 P1-T07** 改为 viewBox 数值坐标）。
  3. **N+1 查询隐患**：DemoService.getRagMetrics 在循环内逐条查 demoMapper.selectById（审计 P1-13 → **Phase 1 P1-T07** 改批量查询）。
  4. **在线分数不等于真实质量**：向量余弦均值无法替代离线真值评测，需在 **Phase 1 P1-T02/T03/T04** 建立 Golden Dataset 与 Hit@5 / Recall@5 / MRR / Faithfulness 离线门禁。

#### 7. 可迁移方法论与避坑清单
- **绝对不要把无量纲排序分与语义相关度混存同一字段**：RRF 分数、BM25 得分、余弦相似度、Cross-Encoder 精排分属于四种不同数学分布，必须分列存储、分别监控。
- **监控指标改口径时必须留好“版本切分锚点”**：通过新增可空字段（如 vector_count）或 schema_version 显式隔离新旧数据，绝不把两套量纲混画在同一条趋势线上。
- **多通道架构必须自带通道漏斗计数**：缺少 bm25_count / vector_count 明细时，任一通道静默 0 召回（如 H-01）都会被另一通道掩盖很久才被察觉。

---

### 案例 H-04：WebFlux 流式生成卡顿、SSE 取消泄漏与流式工具调用参数分片丢失治理

- 关联信息：阶段 Phase 2 / 2.7 / 2.8 流式引擎治理 ｜ 涉及模块 后端 ReActAgent / OpenAiCompatibleAdapter / 前端 client.ts / useSSE.ts ｜ 状态 阶段性已修复（含取消传播与非阻塞工具遗留 → P0-T06 / P1-T07 / P2-T01）

#### 1. 场景背景
Demo 生成模块采用 Spring Boot WebFlux 响应式后端对接 OpenAI 兼容流式接口（DeepSeek / 小米 / 自定义），配合前端自定义 SSE Hook 实现 ReAct 思考、工具调用与代码打字机实时渲染。迭代初期先后暴露出流式卡顿、前端取消无效、SSE 解析脆弱及工具调用参数截断等一系列全链路流式顽疾。

#### 2. 问题现象与复现
- 现象一（后端阻塞）：初版 ReActAgent 在 WebFlux 管道中调用 blockLast() 等待整轮流完成，直接阻塞 Netty 事件循环线程，引发卡顿或非法阻塞异常。
- 现象二（前端解析与取消失灵）：手写字符串按行拆分 SSE 在跨网络分片时偶发截断；useSSE.cancel() 未将 AbortSignal 传给 fetch，无法中断底层流；reset() 与 setIsStreaming(true) 调用顺序颠倒导致开始流式瞬间按钮未禁用且闪现“已完成”。
- 现象三（工具参数分片丢失与模型差异）：模型流式返回 tool_calls 时，function.name 与 arguments 被拆散在十几个增量 SSE delta 分片中，按单块读取导致 JSON 参数残缺；部分国产兼容模型省略 tool_calls 的 index 字段导致索引空指针；reasoning_content 一度混入正文输出区。

#### 3. 根因排查路径
1. **线程模型根因**：Spring WebFlux 依托少量 Reactor Netty NIO 线程驱动海量并发，任何在回调中调用 blockLast() / block() 的行为都会锁死事件循环。
2. **OpenAI 流式工具协议特性**：流式响应中文本 content 适合逐字即时透传，但 tool_calls 的 arguments 是一个被切碎的 JSON 字符串（如分片 1 为 {"qu，分片 2 为 ery":"，分片 3 为 viewmodel"}），只有等待整轮流收到 [DONE] 后按 index 拼接完整，才能安全反序列化并执行工具；而部分兼容服务商在单工具场景不返回 index 字段，必须兜底默认 0。
3. **前端流式传输根因**：浏览器 fetch 若不绑定 AbortController.signal，前端仅改本地 state 无法发出 TCP 中断；手写 SSE 解析难以覆盖标准 EventSource 的多行 data、空行分帧与 UTF-8 跨块解码边界。

#### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：放弃流式改为普通 HTTP 同步返回 | 后端拼完多轮 ReAct 一次性返回 JSON | 逻辑最简、零流式解析复杂度 | 复杂 Demo 生成需 15–40 秒，用户长时间白屏等待且无法看到推理过程 | 否决：严重牺牲核心体验 |
| 方案 B：前端继续修补手写 SSE 拆行正则 | 累加 buffer 手工切分双换行 | 零新依赖 | 无法系统处理 UTF-8 跨块截断、事件名与重试字段，脆弱易复发 | 否决：重复造脆弱轮子 |
| 方案 C：后端流式增量累积 + 前端标准管道与 AbortController | 后端文本即时发射、tool_calls 按 index 累积至流尾统一触发；前端采用 TextDecoderStream + EventSourceParserStream + AbortSignal | 首字延迟低、工具参数完整、协议解析标准化 | 需严守响应式取消传播链，不能留下半截响应式改造 | 采用（并记录剩余取消链路债在 Phase 0 彻底闭环） |

#### 5. 最终实现与关键难点攻克
- **后端流式分片累积与模型兼容（OpenAiCompatibleAdapter.java:144-233）**：使用 ConcurrentHashMap 维护本轮 reasoning StringBuilder 与 LinkedHashMap<Integer, String[]> toolAcc。在 concatMap 中，文本 content 立即发射 AiChunk.text 保证打字机体感；reasoning_content 与 tool_calls 先行累积，遇到无 index 字段的兼容模型默认按 index=0 归槽拼接 name 与 arguments；最后用 concatWith(Flux.defer(...)) 在上游流发出 onComplete 后统一汇总发射完整工具调用，并跳过将 reasoning_content 误拼入正文。
- **后端 ReAct 循环初版响应式化（ReActAgent.java）**：移除 blockLast()，改为 Sinks.Many + subscribe() 递归轮次驱动，加入动态 maxIterations（1–8，默认 5）、同工具同参数死循环检测与连续 2 轮全失败硬停止。
- **前端标准 SSE 管道与信号透传（client.ts:163-179、useSSE.ts）**：引入 eventsource-parser 3.0，以 response.body.pipeThrough(new TextDecoderStream()).pipeThrough(new EventSourceParserStream()) 替换手写拆行；useSSE 创建 AbortController 并将 signal 透传至 fetch，捕获 AbortError 静默退出；修正先 reset() 再 setIsStreaming(true) 的状态机顺序。

#### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 流式工具参数完整率 | 分片截断、无 index 模型报错 | 按 index 完整拼接 arguments，兼容缺失 index 模型 | OpenAiCompatibleAdapter.java:166-233 多服务商实测 |
| 前端 SSE 分帧稳定性 | 跨块手工切分偶发错乱 | 标准 TextDecoderStream + EventSourceParserStream 管道 | client.ts:163-179 实测 |
| 流式启动状态机 | 按钮未禁用且瞬显“已完成” | 先 reset 再置 streaming=true，状态准确 | useSSE.ts:33-34 手工回归 |

- **遗留边界与待续修项（审计 P0-03、P0-08、P0-14、P1-01、P1-12、P2-02 核实，必须在 Phase 0–2 彻底闭环）**：
  1. **上游取消链路断裂与半成品入库（P0-08）**：ReActAgent 丢弃了 adapter.streamWithTools(...).subscribe() 返回的 Disposable，客户端断开 SSE 时仅取消了下游 sink.asFlux()，上游 WebClient LLM 与后续轮次仍在后台空转烧钱；且 DemoService.doOnCancel 在取消线程同步写库保存了残缺半成品 → 排入 **Phase 0 P0-T06** 重构为可传播 cancel 的 Flux.create / Flux.expand 并删除 doOnCancel 保存。
  2. **Netty 线程隐藏 block() 与畸形调用挂起（P0-03、P0-14）**：ReActAgent 在 Netty 线程的 doOnComplete 中直接同步调用 DemoToolProvider.buildSearchKbHandler 里的 Mono.block() 必抛非阻塞线程异常；畸形空 fnName 在 doOnComplete 抛异常会跳过 sink.tryEmitComplete() 致前端 SSE 永久挂起 → 排入 **Phase 0 P0-T06** 升级 ToolHandler 为响应式 Mono 并捕获全异常终结流。
  3. **前端取消入口与跨页污染（P1-12、P2-02、P2-07）**：DemoPage.tsx 未解构 cancel() 导致用户界面仍缺“停止生成”按钮；useSSE.ts 实际遗漏了 unmount useEffect 清理且 DemoPage 与 SkillsPage 共享同一全局 demoStore 造成跨页内容串台 → 排入 **Phase 1 P1-T07**。
  4. **非标工具消息协议（P1-01）**：尚未解析 tool_call_id 与构造标准 role=tool 消息，且空 tools 数组仍会发送给上游 → 排入 **Phase 2 P2-T01**。

#### 7. 可迁移方法论与避坑清单
- **响应式改造切忌“假异步”——丢弃 Disposable 等于丢掉背压与取消**：在 Reactor 中任何手写 Sinks.Many 配裸 subscribe() 都是高危信号，一旦忘记把 downstream onCancel 绑定到 upstream Disposable，就会引发隐蔽的后台资源泄漏与付费 Token 空转。
- **流式聚合协议要“文本直通、结构缓冲”**：内容分片追求首字延迟立刻下发，工具调用与 usage 统计则必须按索引在流尾收口。
- **前后端取消必须端到端压测验证**：不要只测前端 UI 停转，必须抓包或看后端日志确认 Abort 后 500ms 内上游 HTTP 连接真实关闭。

---

### 案例 H-05：大文档内存溢出防护、Markdown AST 切分演进与失败文档可重试机制

- 关联信息：阶段 Phase 3c 文档解析优化 ｜ 涉及模块 后端 FileParserService / MarkdownChunker / RawFileStorageService / KbService ｜ 状态 已修复（含超长代码块截断与路径穿越遗留 → P0-T08 / P0-T12 / P2-T03）

#### 1. 场景背景
随着用户向知识库批量上传真实技术手册、框架指南与多格式文档（md / txt / pdf / docx），早期“全量字符串直读 + 自定义状态机切分 + 失败即丢弃原始字节”的简易管道在稳定性、切分质量与容错体验上同时触顶。

#### 2. 问题现象与复现
- 现象一（切分错乱）：自定义状态机无法分辨 Markdown 围栏代码块里的井号注释（如 Shell / Python 代码中的 # 注释）与真实标题，经常在代码块内部误判新章节导致示例代码被切碎，且丢失语言标识。
- 现象二（大文件堆内存压力）：上传超过 1MB 的大文本或长文档时，缺乏分块读取缓冲与流式扩展入口，堆内存瞬时峰值高。
- 现象三（失败无法重试）：异步解析或外部 Embedding API 因网络抖动/限流失败后，文档标记为 error，但原始上传文件已随 HTTP 请求释放，用户被迫删掉重传。

#### 3. 根因排查路径
1. **文本切分根因**：Markdown 含嵌套围栏、缩进代码、列表与标题，本质不是正则或简单逐行状态机能稳定解析的语法，必须交给标准 AST 解析器识别节点类型。
2. **不可重试根因**：文档摄取链跨越 HTTP 上传、异步文本解析、批量远程 Embedding 三段，属于典型多阶段易失败流程；缺少“原始输入持久化落地”，后段失败就丧失幂等重跑前提。

#### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：继续给手写状态机打补丁 | 增加是否在代码块内的布尔标志与更多正则 | 零新依赖 | 难以穷举缩进代码块、四反引号嵌套、Setext 标题等边缘语法 | 否决：长期陷入补丁泥潭 |
| 方案 B：原始文件以 BYTEA 存入 PostgreSQL | 直接放进 kb_documents 表 | 单库管理方便 | 大文件撑爆主库表空间、TOAST 与 WAL 备份体积 | 否决：污染核心关系库 I/O |
| 方案 C：flexmark-java AST + 1MB 阈值 64KB 缓冲读 + 磁盘 raw_files 暂存重试 | AST 精确识别标题与代码块；>=1MB 走 BufferedReader(64KB)；原始文件落盘 raw_files/{kbId}/{docId}/ 并在成功后自动清理 | 语法解析准确、不膨主库、失败可一键重试且成功后零磁盘常驻 | 磁盘路径必须严防路径穿越，删库须级联清理 | 采用：结构清晰且兼顾存储成本 |

#### 5. 最终实现与关键难点攻克
- **大文件解析分级（FileParserService.java:21-102）**：定义 LARGE_FILE_THRESHOLD = 1MB；< 1MB 文本直接 UTF-8 解码，>= 1MB 切换 BufferedReader(reader, 65536) 按 64KB 字符缓冲分块读取，并预留 parseFromStream 支撑流式上传。
- **AST 结构化切分（MarkdownChunker.java）**：引入 flexmark-all 0.64.8，解析文档为 AST 后遍历顶层节点（Heading / FencedCodeBlock / IndentedCodeBlock / ThematicBreak），精确区分标题与代码块并原样保留围栏与语言标识，彻底杜绝将代码注释井号误切为标题；再按默认 min=100、max=1000 字符合并过短段落、拆分过长段落。
- **原始文件持久化与重试闭环（RawFileStorageService.java + KbService.retryDocument）**：上传阶段将原始文件落盘至 raw_files/{kbId}/{docId}/{filename}；解析或向量化异常时保留原始文件与 errorMessage；暴露 POST /api/kb/documents/{docId}/retry 供前端触发重跑；重试成功转为 ready 后自动调用 delete() 清理该文档原始目录及空父目录。

#### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 代码注释井号误切标题 | 频繁误切并破坏代码围栏 | AST 节点级隔离，常规代码块完整保留 | MarkdownChunkerTest 回归用例验证 |
| 失败文档恢复路径 | 只能删除后手工重新上传 | 支持一键 POST /retry 从磁盘重跑，成功后自动删盘 | RawFileStorageServiceTest 与端到端重试验证 |
| 大文件解析缓冲 | 仅直接单次构造 | >= 1MB 自动切换 64KB 缓冲分块读取 | FileParserServiceTest 覆盖大小文件分支 |

- **遗留边界与待续修项（审计 P0-07、P0-13、P1-05、P1-08 核实）**：
  1. **路径穿越高危漏洞（P0-07）**：RawFileStorageService.store/read 直接用客户端 FilePart.filename() 拼接 dir.resolve(filename)，缺少路径分隔符剥离与 normalize().startsWith(baseDir) 校验 → 排入 **Phase 0 P0-T08** 优先封堵。
  2. **重试重复切片与删库漏删磁盘（P0-13、P1-08）**：retryDocument 重跑前未先按 docId 删除此前部分落库的旧 kb_chunks，导致分批中途失败后重试产生重复切片；deleteKb 漏删 raw_files/{kbId} 目录造成磁盘残留 → 排入 **Phase 0 P0-T12**。
  3. **超长代码块腰斩与 DOCX 丢表格（P1-05）**：MarkdownChunker 未注册 Flexmark TablesExtension，且 splitLargeSection 对超 1000 字符的章节仍按换行符硬切，会拦腰斩断超长代码块与表格并丢失 H1 > H2 > H3 面包屑；KbService 靠正则盲猜 Markdown 而非读取 doc.getFileType()；FileParserService.parseDocx 仅读 paragraphs 丢弃全部 XWPFTable；且 KbController 仍先把上传流全量读成 byte[] 再调 parseTextStreaming（尚未端到端真流式）→ 排入 **Phase 2 P2-T03**（升级 AST 原子保护 + kb_sections/kb_chunks 物理拆表 + JTokkit 按 Token 切分 + DOCX 表格转 Markdown）。

#### 7. 可迁移方法论与避坑清单
- **凡有正式文法的文档格式，优先上成熟 AST 解析器**：不要用正则去和 Markdown / HTML / 代码语法对抗，初期看似省了一个依赖，后期维护边界 Bug 的成本远高于引入成熟库。
- **多阶段异步摄取管道必须具备“幂等重试前提”**：重试不仅要保住原始输入，更必须在重跑前清理前一次半成品写入（先删旧 chunks 或用事务包裹），否则“重试”本身就会制造脏数据。
- **只要接客户端文件名写磁盘，第一天就要加路径规范化断言**：任何基于用户上传 filename 构造的 Path 都必须剥离目录段并校验规范化后的父目录前缀。

---

## 第三章：后续演进场景难点与复盘 TODO 总账

本章将 [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 的四阶段实施蓝图与 [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) 的三模型定案，凝练为 **14 个高价值核心场景难点待攻克案例卡片**。

> 使用规范：每攻克并验收一个案例后，须将对应复选框由未勾选状态改为已勾选状态、状态由 [待开工] 改为 [已沉淀]，并在第二章末尾（或原地展开）按第一章七段式标准模板填入真实排查过程、权衡表与实测数据。

### 3.1 总账进度速览

| 所属阶段 | 案例编号范围 | 计划攻克数 | 已沉淀数 | 当前状态 | 关联路线图总门槛 |
|---|---|---|---|---|---|
| 历史实战沉淀（已完成） | H-01 至 H-05 | 5 项 | 5 项 | 已沉淀（含遗留续修追踪） | 第二章历史实战库 |
| Phase 0：立即止血 | P0-C01 至 P0-C03 | 3 项 | 3 项 | 已沉淀（2026-12-25） | [04 路线图 Phase 0](04-tech-stack-and-roadmap.md#phase-0立即止血安全加固--数据修复--主链路-bug-清零) |
| Phase 1：评测基线与意图路由 | P1-C01 至 P1-C03 | 3 项 | 0 项 | 待开工 | [04 路线图 Phase 1](04-tech-stack-and-roadmap.md#phase-1评估体系冷启动--真实-token-统计--意图路由与模块打通) |
| Phase 2：Harness 核心与检索升级 | P2-C01 至 P2-C05 | 5 项 | 0 项 | 待开工 | [04 路线图 Phase 2](04-tech-stack-and-roadmap.md#phase-2harness-engineering-升级--多轮对话融合--检索深化--验证沙箱) |
| Phase 3：生态开放与记忆飞轮 | P3-C01 至 P3-C03 | 3 项 | 0 项 | 待开工 | [04 路线图 Phase 3](04-tech-stack-and-roadmap.md#phase-3前沿扩展双向-mcpcheckpoint--hitl四层记忆与-skills-闭环otelphoenix-可观测与回归飞轮) |
| 后续演进合计 | P0-C01 至 P3-C03 | 14 项 | 3 项 | 3 / 14 | 全阶段强绑定验收 |

---

### 3.2 Phase 0 立即止血阶段（3 项）

- [x] **案例 P0-C01：WebFlux 响应式 Agent 取消传播、非阻塞工具链与 Wiki/Skills 主链路复活**
  - **对应路线图 TODO 编号**：P0-T04、P0-T05、P0-T06（关联审计 P0-01、P0-02、P0-03、P0-08、P0-14，并顺手打通 Wiki/Skills 最小闭环）
  - **当前状态**：[已完成]（2026-12-25 验收通过，后端 mvn test 275 用例 0 失败 0 错误 1 预期跳过）

#### 案例 P0-C01：WebFlux 响应式 Agent 取消传播、非阻塞工具链与 Wiki/Skills 主链路复活

- 关联信息：对应路线图 P0-T04、P0-T05、P0-T06 ｜ 关联审计 P0-01、P0-02、P0-03、P0-08、P0-14 ｜ 涉及模块 后端 AI 适配层 / ReActAgent / Demo / Wiki / Skills ｜ 完成日期 2026-12-25 ｜ 状态 已完成

##### 1. 场景背景
- 业务目标与触发背景：Phase 0 止血阶段需要一次性修复 AI 生成与知识流转主链路的三大阻断故障，同时在最小改动约束下复活此前彼此割裂的 Wiki 检索导入与 Skills 创建/提取/挂载闭环。
- 当时系统基线与约束：Spring Boot 3.3.0 WebFlux + Reactor Netty + MyBatis Plus 阻塞 ORM + 多用户动态 BYOK；严禁在 Netty IO 线程阻塞调用数据库或远程 HTTP，严禁改动 V1–V22 历史 Flyway 脚本。

##### 2. 问题现象与复现
- 可观测现象：Wiki LLM 摄取/深度分析/Lint 100% 失败（streamCompletion 不再流式输出文本）；Skill 提取 100% 返回 401 且存在落库前先发 done 的时序竞态；ReActAgent 触发 search_kb 时在 Netty 线程调用 block() 抛异常；客户端断开 SSE 后上游 LLM 连接持续空转且 DemoService.doOnCancel 保存半成品至 demos 表；畸形 tool_call 导致前端 SSE 永久挂起。
- 最小复现路径：调用 Wiki LLM 分析触发 streamCompletion；携带已保存的有效 AI 配置调用 /api/skills/extract；在 WebFlux 线程下触发 Demo 生成调用 search_kb 或中断 SSE 连接；注入缺失 function.name 或损坏 JSON 的 tool_call。
- 影响范围：Demo 生成、Wiki 摄取与分析、Skills 提取与步骤展示全部核心 AI 链路。

##### 3. 根因排查路径
1. 逐文件排查主链路：OpenAiCompatibleAdapter.streamCompletion 被改坏不再发射 delta.content，且 AiConfigService.testConfig 丢失 30s 超时并对无 usage 返回的兼容端点存在隐患。
2. 配置解密与时序排查：SkillExtractionService 直接使用未解密的数据库 apiKey，导致上游恒返回 401；SkillController.extract 在 parseAndSave 落库完成前就发出 done；SkillStepService.replaceSteps 对 null 列表直接操作引发 NPE。
3. 响应式取消链排查：ReActAgent 采用 Sinks.Many 配裸 subscribe() 并丢弃 Disposable，客户端 cancel 只关闭下游 sink 而无法销毁上游 WebClient 连接；DemoToolProvider.buildSearchKbHandler 仍调用 block()；DemoController 前置配置检查未延迟为响应式 Mono.defer。
4. 联调与独立编译踩坑（闭环修复）：
   - WikiIngestService.java:210 初次使用 Mono.fromRunnable(...) 导致泛型推断与返回类型 Mono<Void> 冲突编译失败，改为显式类型参数 Mono.<Void>fromRunnable(...) 修复。
   - DemoAndWikiSkillLoopTest.java:284 使用 Mockito BaseMapper.insert(any()) 触发重载歧义编译报错，改为显式类型 any(RagMetric.class) 修复。
   - WikiLlmService.repairJson 曾把 URL 中的双斜杠误判为行内注释截断，且 lintWiki 漏填 missingLinks；SkillSuggestionService 此前仅按 pending 去重导致已采纳/忽略模板反复生成。

##### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：继续修补 Sinks.Many + 手工保存 Disposable | 在原有 Sinks 架构上维护 AtomicReference<Disposable> 并加取消标志位 | 改动表面行号少 | 多轮递归、在途工具执行与异常终止状态极易竞态漏释放，代码脆弱 | 否决：仍保留反模式，难以根治取消泄漏 |
| 方案 B：引入 Spring AI ChatClient 或 LangChain4j 整体重写 | 弃用自研适配层全面迁移第三方框架 | 社区封装齐全 | Boot 3.3.0 不兼容 Spring AI 2.0，且破坏现有多用户动态 BYOK 与 SSE 契约，超出 Phase 0 止血边界 | 否决：迁移代价过高且违背最小改动原则 |
| 方案 C：纯 Reactor Flux 链 + 响应式 ToolHandler + 统一解密入口 | 重构 ReActAgent 为 Flux.defer/concatMap/concatWith，ToolHandler 改 Mono，AiConfigService 统一 getActiveDecryptedConfig | 取消信号原生逐级上浮、Netty 零阻塞、保留全部既有公开签名与最小闭环兼容性 | 需补齐畸形参数拦截与 AST 签名防死循环单测 | 采用：结构干净、与 WebFlux 原生契合且零新依赖 |

##### 5. 最终实现与关键难点攻克
- AI 适配与响应式 ReAct（AiChunkType.java、AiChunk.java、ToolHandler.java、DemoToolProvider.java、OpenAiCompatibleAdapter.java、ReActAgent.java）：
  - AiChunkType 新增 SOURCES，AiChunk 补充 thought/toolResult/sources 工厂方法。
  - ToolHandler 升级为 Mono<String> execute(String argumentsJson)，DemoToolProvider 彻底消除 .block() 并做非有限分值保护。
  - OpenAiCompatibleAdapter 恢复 streamCompletion 发射 delta.content，tools 为空时不发空数组防 400，保留畸形空 function.name 槽位交下游拦截。
  - ReActAgent 重构为纯 Reactor Flux.defer/concatMap/concatWith 链，下游 cancel 实时销毁上游 HTTP 连接与在途工具 Mono；捕获缺失/非法/未注册 function name 及损坏 JSON 参数，显式发 ERROR + DONE 终结流；使用全会话 Jackson AST 规范化签名拦截连续及 A->B->A 交替死循环；合并单轮消息消除连续 assistant 冲突。
- 统一解密、时序与主链路复活（AiConfigService.java、WikiLlmService.java、WikiRetrievalService.java、DemoService.java、SkillExtractionService.java、SkillService.java、SkillStepService.java、SkillSuggestionService.java、GenerateDemoRequest.java、CreateSkillRequest.java、DemoController.java、SkillController.java、SettingsController.java）：
  - AiConfigService 新增 getActiveDecryptedConfig(UUID userId) 在 boundedElastic 查库并返回已解密副本；testConfig 恢复 30s 超时且兼容无 usage 返回端点。
  - SkillController.extract 以 concatMap 等待 boundedElastic 落库后严格按 text -> saved -> done 顺序推送，新增 POST /api/skills（201）手工创建；SkillStepService.replaceSteps/insertSteps 对 null 判空并新增 getStepsMapBySkillIds；SkillService 新增 createManualSkill 与 getOwnedSkillForPrompt，getUserSkills 批量填充 steps；SkillSuggestionService 对 pending/accepted/dismissed 全状态同名去重。
  - DemoController.generate 前置配置检查改为 Mono.defer；DemoService 移除 doOnCancel 半成品落库，DONE 时切 boundedElastic 持久化 Demo 与 RagMetric，复用注入的 JiebaSegmenter 并消除 getRagMetrics N+1；接入 retrievalSource（none/rag/wiki）与 skillId，推送 sources 事件且 Wiki 模式不污染 rag_metrics；WikiRetrievalService 接入 Jieba 中文分词并修复空标题误命中（无命中不塞无关回退页）；WikiLlmService 修复 repairJson 行内双斜杠误截断 URL 与 lintWiki 漏填 missingLinks。
  - 独立编译修复：WikiIngestService.java:210 改为 Mono.<Void>fromRunnable；DemoAndWikiSkillLoopTest.java:284 改为 any(RagMetric.class)。

##### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| 后端全量编译与单测 | 主链路多处断裂、无取消与闭环回归套 | 155 主源码 + 30 测试编译 0 错；275 用例 / 0 失败 / 0 错误 / 1 预期跳过（5.929s） | cd backend && mvn test（独立 QA 实测） |
| Netty 非阻塞红线 | DemoToolProvider 含阻塞 .block() | Netty 非阻塞线程 .block() = 0；newFixedThreadPool = 0 | 全仓静态红线扫描与 ReActAgentTest |
| 核心流式与闭环专项回归 | 无覆盖 | ReActAgentTest、OpenAiCompatibleAdapterTest、SkillExtractionServiceDecryptionTest、DemoAndWikiSkillLoopTest 全绿 | Maven Surefire 测试报告 |
| Skill 落库时序与空步骤 | 提取 100% 401、done 先于落库、null 抛 NPE | strict text -> saved -> done 顺序，null 安全判空 | SkillController + SkillExtractionServiceDecryptionTest |

- 遗留边界与待续修项：
  1. 本轮以 Reactor 单测验证下游 cancel 信号传播，尚未在真实外网慢上游压测采集“中止 SSE 到上游 TCP 关闭”的毫秒级延迟分布（目标 <= 500ms 留待联调环境复测）。
  2. OpenAI 标准 tool_call_id + role=tool 消息构造、单轮多工具并发、JTokkit 上下文水位治理与 StructuredOutputHelper 仍排在 Phase 2 P2-T01。
  3. ActivityService 行为埋点去重、LLM 驱动推荐与 SKILL.md 三级渐进披露仍排在 Phase 3 P3-T05。

##### 7. 可迁移方法论与避坑清单
- 原则一：WebFlux 响应式流严禁“Sinks.Many + 丢弃 Disposable”，应优先用纯 Reactor 操作符链保证 cancel 与背压自然传播，并配套下游取消断言单测。
- 原则二：BYOK 多租户系统必须收口统一的“查库 + 解密 + 返回不可变/独立副本”入口，杜绝业务模块各写一套查库逻辑漏解密。
- 避坑清单：① Java 调用 Mono.fromRunnable 与返回值泛型冲突时显式写 Mono.<Void>fromRunnable；② Mockito 匹配 MyBatis Plus 重载方法时必须传具体类 any(Entity.class)；③ SSE 流必须在 DB 落库事务完成后再 emit done 事件，防止前端刷新竞态读空。

- [x] **案例 P0-C02：多租户 BYOK 知识平台纵深安全加固与 Claude/Notion 温暖纸感 UI 重构**
  - **对应路线图 TODO 编号**：P0-T01、P0-T02、P0-T07、P0-T08、P0-T09、P0-T10（关联审计 P0-04、P0-05、P0-06、P0-07、P0-11、P0-12、P2-04、P2-05，含全站温暖纸感 UI 重构与 3D 图谱懒加载）
  - **当前状态**：[已完成]（2026-12-25 验收通过，后端 73 条新增安全单测 + 前端 16 项 XSS 断言与 2.57s 生产构建全绿）

#### 案例 P0-C02：多租户 BYOK 知识平台纵深安全加固与 Claude/Notion 温暖纸感 UI 重构

- 关联信息：对应路线图 P0-T01、P0-T02、P0-T07、P0-T08、P0-T09、P0-T10 ｜ 关联审计 P0-04、P0-05、P0-06、P0-07、P0-11、P0-12、P2-04、P2-05 ｜ 涉及模块 后端安全配置/鉴权/存储/检索 + 前端设计体系与全站页面 ｜ 完成日期 2026-12-25 ｜ 状态 已完成

##### 1. 场景背景
- 业务目标与触发背景：在清零 P0 配置与安全高危漏洞的同时，同步根治 DemoPage 手写正则渲染 Markdown 导致的 XSS 风险，并将全站从零散特效堆叠风重构为高呼吸感的 Claude / Notion 温暖克制阅读风，顺手解决 WikiPage 静态引入 Three.js 导致主包臃肿（931.48 kB）与暗亮双主题配色隐身问题。
- 当时系统基线与约束：JWT 与业务 API Key 加密此前共用 jwt.secret；存量用户已加密 API Key 需支持平滑过渡；前端 React 19 + Vite 6.3 + Tailwind v4，需保留既有 data-tour 锚点与全部接口契约。

##### 2. 问题现象与复现
- 可观测现象：application.yml 存在 clean-on-validation-error 自动清库风险、明文默认凭据与 StdOutImpl 全量 SQL 日志；JwtAuthenticationFilter 因标注 @Component 且显式注册导致每请求执行两次，且未区分 access/refresh token；知识库 11 个按 kbId 访问入口缺乏归属权校验存在横向越权（IDOR）；RawFileStorageService 与 WikiIngestService 存在路径穿越风险；AI/Embedding/Reranker 自定义 baseUrl 缺乏出站 SSRF 防护；DemoPage 手写 formatInline 允许 javascript: 伪协议链接 XSS；WikiPage 白底白线且主包达 931.48 kB；RagMetrics 折线图因百分比坐标不可见；前端残留 16 个无用特效文件与 ogl/gsap/@gsap/react 死依赖。
- 影响范围：覆盖全站租户数据隔离、凭据安全、公网防滥用及前端全部业务页面体验。

##### 3. 根因排查路径
1. 安全配置与凭据链排查：核查 application.yml 发现自动清库、servlet 无效段、logic-delete-field 残留与 StdOutImpl；排查所有调用 AesUtil 的 6 个 Service 确认均误绑 jwt.secret。
2. 跨组件安全联调揪出两个关键隐患：
   - 独立安全扫描发现 EmbeddingRequestTest.java:24 存在硬编码疑似真实 API Key 明文（绝不回显至文档或公告板），已立即清除改为读取环境变量 EMBEDDING_TEST_API_KEY 并配 JUnit 5 Assumptions.assumeTrue(...) 条件跳过。
   - 联调排查 DemoService 调用 kbService.searchKbVectorWithStats 时指出风险：若 .onErrorResume 吞掉 AccessDeniedException，跨用户越权请求将被静默降级为无 RAG 生成而非返回 403，已在 DemoService 中显式放行 AccessDeniedException 与 ResponseStatusException。
3. 前端渲染与包体积排查：MarkdownView 替代手写正则时须同时兼顾 XSS 协议白名单、外链安全属性及 Wiki 双链（不破坏行内代码与围栏代码块）；WikiGraph3D 在 WikiPage 内静态导入直接将 Three.js 打入页面 chunk；Stage B QA 复核（#76/#77）还揪出 GuidedTour 语义色未迁完、WikiPage 移动端遮罩缺暗色及 DemoPage 停止生成后多余 450ms fetchDemos 延时刷新三处收尾项。

##### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：直接更换 AES 主密钥不留回退 | 废弃旧 jwt.secret 加密逻辑，强制全量使用新 AES_MASTER_KEY | 代码极简 | 存量库中所有用户已加密 API Key 立即解密失败，迫使全员重填 | 否决：破坏存量 BYOK 数据平滑升级 |
| 方案 B：用正则黑名单过滤 javascript: 协议 | 在原 formatInline 中增加字符串 replace | 零新增前端依赖 | 极易被大小写混合、制表符、HTML 实体与 data/vbscript 伪协议绕过 | 否决：黑名单防御注定漏网 |
| 方案 C：EncryptionService + legacyKey 回退 + MarkdownView 标准白名单 + 全站去特效懒加载 | 独立主密钥优先、失败回退 legacyKey；前端上 react-markdown + rehype-sanitize 协议白名单；清理死特效并按路由与 3D 懒加载 | 兼顾安全纵深、存量平滑兼容、16 项 XSS 全拦截与首屏瘦身 | 需同步升级 6 个 Service、11 个 KB 入口与 28 个前端页面/组件 | 采用：彻底止血且一举还清前端技术债 |

##### 5. 最终实现与关键难点攻克
- 后端纵深安全加固：
  - 配置与加密（application.yml、.env.example、EncryptionService.java、Ai/Embedding/RerankerConfigService、DemoService、KbService、WikiLlmService）：关闭 clean-on-validation-error（设 clean-disabled: true），删除失效段与 StdOutImpl，凭据与管理员邮箱全环境变量化；EncryptionService 优先 masterKey 解密，失败且配置 legacyKey 时自动回退（AesUtil 保留未删，jwt.secret 仅存 JwtTokenProvider）；EmbeddingConfigService/RerankerConfigService 4 处普通 RuntimeException 升级为 IllegalArgumentException（映射 400）。
  - 认证、限流与脱敏（JwtTokenProvider.java、JwtAuthenticationFilter.java、AdminAccessService.java、SecurityConfig.java、AuthService.java、CorsConfig.java、GlobalExceptionHandler.java、IpRateLimiter.java）：JWT 区分 access/refresh；Filter 去 @Component 由 SecurityConfig 单次 addFilterAt 注册；AdminAccessService 补 isAccessToken 校验；AuthService.refresh 仅放行 refresh token；全部 Controller 统一从 ReactiveSecurityContextHolder 取 userId（缺认证 401）；Telemetry（30/min）、Feedback（10/min）、Knowledge（15/60/120 per min）接入 IpRateLimiter（429）；GlobalExceptionHandler 精准映射 400/401/403/404/429/500 且空 message 防 NPE 并脱敏；CorsConfig 读 app.cors.allowed-origins。
  - IDOR、SSRF、路径穿越与注入边界：KbService.requireKbOwnership 覆盖 11 个跨用户入口，DemoService 显式放行 AccessDeniedException/ResponseStatusException 返回 403；OutboundUrlValidator 阻断非 http(s) 与 169.254/100.64/10/172.16/192.168/127/0/::1/fc00/fe80 网段（支持 app.security.outbound-allowed-hosts 白名单）接入 AI/Embedding/Reranker；RawFileStorageService 与 WikiIngestService 强化路径清洗/越界校验并补 deleteKbDirectory；DemoService 将检索结果包裹在 reference_data 边界标签并显式声明不可信参考数据。
- 前端 Claude/Notion 温暖纸感重构（Stage A + B-1 + B-2）：
  - 依赖与设计底座：新增 react-markdown（10.1.0）、rehype-sanitize（6.0.0）、remark-gfm（4.0.1），卸载零引用死依赖 ogl、gsap、@gsap/react 并删除 16 个旧特效文件（Antigravity、ShapeBlur、CircularGallery、FloatingLines、DotGrid、SplitText、GradientText、CardNav、LiquidGlass、particleContext、HomePage.css 等）；index.css 建立亮色石纸 #faf9f5 / 燕麦侧栏 #f3f1ea / 炭黑 #1f1e1b / 赤陶 #c06040 与暗色 #1a1917 / #22201d / #ece9e1 / #d97a5a 语义变量体系。
  - 6 个 UI 原语（Button、Badge、Card、ConfirmDialog、MarkdownView、CollapsibleStep）：MarkdownView 配置 MARKDOWN_SANITIZE_SCHEMA.protocols.href 严格白名单（http/https/mailto），外链自动补 rel="noopener noreferrer"，支持双链渲染与剥离 react-markdown 的 node 对象防 DOM 泄漏；全仓清除原生 confirm/alert/prompt 与 dangerouslySetInnerHTML。
  - 核心工作台与全站页面：App.tsx 全路由 React.lazy 懒加载；DemoPage（41%/59% 双栏 + CollapsibleStep + 停止生成按钮 + 挂载 Skill 与 RAG/Wiki 检索源切换 + 引用溯源）；WikiPage（YAML 属性条 + MarkdownView 双链跳转 + WikiGraph3D 纯 React.lazy 懒加载 + WikiGraphErrorBoundary + 亮色石纸底暖炭赤陶边线/暗色深炭底暖金边线双主题修复）；SkillsPage（接入 SkillCard/SkillEditor + useLocalSSE 隔离 demoStore + 在 Demo 中使用跳转）；KbPage（拖拽排序 + ready 文档一键导入 Wiki）；RagMetrics（SVG viewBox="0 0 600 200" 折线修复）；AiSettings（分离浏览选中与设为默认 + provider 下拉）；KnowledgePage 与 AdminPage 全面适配温暖纸感与亮暗双主题；完成 GuidedTour/WikiPage 暗色遮罩与移除 DemoPage 450ms 延时刷新收尾。

##### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| Wave 1 新增安全回归单测 | 无独立安全单测套 | 73 条用例全通过（Encryption 13 / OutboundUrl 19 / Traversal 17 / Jwt 11 / Exception 5 / RateLimiter 8） | cd backend && mvn test |
| 跨用户 IDOR 与凭据红线 | 11 个 KB 入口无验权；存在历史硬编码疑似 Key | KbOwnershipSecurityTest 全绿；DemoService 403 透传；当前工作区凭据扫描 0 真实明文 | 独立安全验收（#82） |
| MarkdownView XSS 与双链拦截 | 手写 formatInline 放行 javascript: 伪协议 | 16 项断言全通过（拦截大小写/制表符混淆、data/vbscript/irc/file、协议相对 URL、script 标签与 img onerror；保留双链与代码块） | 内存 esbuild + react-dom/server 实测（#66/#77） |
| 前端生产构建与 WikiPage 拆包 | WikiPage 静态打入 Three.js（Stage A 独立拆出时 931.48 kB；构建 2.75s / 1075 modules） | 构建 2.57s（1339 modules，0 错）；WikiPage 主包降至 33.48 kB（gzip 9.57 kB），WikiGraph3D 独立懒加载 918.96 kB（gzip 249.36 kB）；index.css 由 69.68 kB 降至 60.83 kB | cd frontend && npm run build（#66/#77） |
| 全仓旧主题与危险 API 审计 | 多处 confirm/dangerouslySetInnerHTML/percentages SVG | confirm/alert/prompt、dangerouslySetInnerHTML、points=.*%、旧紫蓝灰硬编码均为 0 命中；4/4 data-tour 完整保留 | 静态扫描复核（#77） |

- 遗留边界与待续修项：
  1. 重要安全待办：EmbeddingRequestTest.java:24 原硬编码第三方 API Key 以及旧版 application.yml 中的 DB 密码与 jwt.secret 仍存在于 git 历史 commit 中，必须由用户在对应服务商与部署后台立即轮换/吊销。
  2. MarkdownView 在流式输出遇到尚未闭合的代码围栏且开启 onWikiLinkClick 时存在暂解析现象（当前场景无阻断影响，#72/#77 已记录）。
  3. 前端 client.ts 401 自动 Refresh Token 并发队列与 uploadFormData/getText 收口仍排在 Phase 1 P1-T07；OWASP Agentic Top 10 红队扫描排在 Phase 3 P3-T08。

##### 7. 可迁移方法论与避坑清单
- 原则一：安全防线必须依赖白名单解析器与框架级拦截器（rehype-sanitize 协议白名单、ReactiveSecurityContextHolder 统一取身份、DNS 解析后校验内网 IP 段），严禁依赖手工正则黑名单。
- 原则二：BYOK 加密密钥解耦一定要预留 legacyKey 平滑回退通道，否则安全改造本身就会变成生产事故。
- 避坑清单：① 测试代码同样纳入密钥扫描红线，外部 live 测试一律走环境变量 + Assumptions.assumeTrue；② 调用链中存在 .onErrorResume 降级时，必须显式排除 AccessDeniedException 与 401/403 异常避免越权被吞成降级；③ WebGL/Three.js 等重依赖必须与文档阅读主包做 React.lazy + ErrorBoundary 物理隔离。

- [x] **案例 P0-C03：PostgreSQL 复杂类型（UUID[]/JSONB/TEXT[]）适配、Flyway V22 基线/V23 幂等修复与线程池治理**
  - **对应路线图 TODO 编号**：P0-T03、P0-T11、P0-T12、P0-T13（关联审计 P0-09、P0-10、P0-13、P1-08、P1-13、P1-14）
  - **当前状态**：[已完成]（2026-12-25 验收通过，PgTypeHandlerTest、KbOwnershipSecurityTest 与 V23 幂等静态核验全部通过）

#### 案例 P0-C03：PostgreSQL 复杂类型（UUID[]/JSONB/TEXT[]）适配、Flyway V22 基线/V23 幂等修复与线程池治理

- 关联信息：对应路线图 P0-T03、P0-T11、P0-T12、P0-T13 ｜ 关联审计 P0-09、P0-10、P0-13、P1-08、P1-13、P1-14 ｜ 涉及模块 后端 MyBatis TypeHandler / KbService / Flyway 基线与 V23 ｜ 完成日期 2026-12-25 ｜ 状态 已完成

##### 1. 场景背景
- 业务目标与触发背景：解决 MyBatis Plus 写入 PostgreSQL 复杂类型（uuid[]、jsonb、text[]）引发的运行时崩溃，修复向量检索漏过滤、文档重试重复切片、回退检索 RRF 碰撞与无界线程池泄漏，并在不修改已提交 Flyway V1–V22 脚本（尤其是含非标 zhparser 扩展的 V18）的铁律下建立新环境标准 PG 16 冷启动基线。
- 当时系统基线与约束：backend/pom.xml 中 postgresql 驱动处于 runtime 作用域；已提交的 V1–V22 迁移脚本校验和不可变更；新迁移只能从 V23 起顺延。

##### 2. 问题现象与复现
- 可观测现象：WikiIndex.docIds 与 PostgreSQL uuid[] 类型错配；SkillSuggestion.suggestedSteps 与 UserActivity.metadata 写 JSONB 缺 PGobject("jsonb") 封装且 UserActivity 缺 autoResultMap = true；DemoService 对 TEXT[] tags 使用 LIKE 报类型不兼容；searchByVector 缺 embedding IS NOT NULL 与 status = 'ready' 过滤；retryDocument 重跑前未清旧分片造成重复切片；searchKbFallback 未赋 doc.id 导致 RRF 合并时多篇折叠成 1 篇；无界固定线程池缺优雅停机且重启后中断的 processing/embedding 文档永久卡死；deleteKb 漏删磁盘目录；embedding_usage.config_id 外键缺失 ON DELETE SET NULL 导致删配置失败；V18 zhparser 阻断全新标准 PG 16 容器启动。
- 影响范围：Wiki 索引、Skills 建议、用户行为记录、Demo 标签搜索、知识库摄取/重试/删除与全新部署冷启动。

##### 3. 根因排查路径
1. 编译作用域陷阱：编写 PgJsonbTypeHandler 时发现 pom.xml 将 org.postgresql:postgresql 声明为 runtime 作用域，直接 import org.postgresql.util.PGobject 会破坏编译解耦，且不能改动无关依赖作用域或冒险影响全站普通 String/Map/List 参数绑定。
2. Flyway 不可变约束：V18 含 CREATE EXTENSION zhparser，直接修改会令存量老库 Flyway checksum 校验失败；必须保留 V1–V22 原样，另辟基线初始化路径。
3. 事务与并发边界：KbService 原先若把远程 Embedding API 放进数据库事务会长期占住连接池，而完全无事务又会在分片半途失败时留脏数据；此外启动恢复中断文档时若重置为新状态 failed，会与既有 retryDocument 与前端 KbPage.tsx 重试按钮判定的 error 状态不兼容。

##### 4. 候选方案对比与架构权衡

| 候选方案 | 核心思路 | 收益亮点 | 成本、限制与风险 | 决策与理由 |
|---|---|---|---|---|
| 方案 A：直接修改 V18 脚本移除 zhparser | 原地删去 CREATE EXTENSION zhparser | 文件改动仅几行 | 破坏 Flyway 校验和，存量数据库启动即报校验失败 | 否决：违反项目不可变迁移硬性规则 |
| 方案 B：将 postgresql 改为 compile 作用域并全局注册 PgJsonbTypeHandler | 直接 import PGobject 并全局拦截 Map/List/String | 代码直白 | 增大编译耦合，且全局注册会劫持普通非 JSONB 字段导致 SQL 参数绑定异常 | 否决：副作用过大 |
| 方案 C：反射 PGobject("jsonb") 显式字段绑定 + V22 基线/V23 幂等增量 + 编程式事务 | 零改动 pom 作用域与 V1–V22；独立 V22 基线跳过 zhparser；V23 幂等重建外键与索引；远程调用移出事务后用 TransactionTemplate 落库 | 零破坏存量库、零类型劫持、兼容既有单测与前端 error 重试态 | 需同时维护基线 SQL 与历史增量脚本的长期一致性 | 采用：兼顾安全性、兼容度与最小侵入 |

##### 5. 最终实现与关键难点攻克
- PostgreSQL 复杂类型适配（UuidArrayTypeHandler.java、PgJsonbTypeHandler.java、MyBatisPlusConfig.java、WikiIndex.java、SkillSuggestion.java、UserActivity.java、DemoService.java）：
  - UuidArrayTypeHandler 实现 UUID[] 与 PG uuid[] 双向转换，兼容 null、jdbcType=null、空数组与 String 元素，全局注册于 MyBatisPlusConfig。
  - PgJsonbTypeHandler 通过反射构造 org.postgresql.util.PGobject(type="jsonb")，兼容 String/Map/List/泛型字段及 null，标注 @MappedJdbcTypes(JdbcType.OTHER) 仅显式绑定于目标 JSONB 字段，杜绝劫持常规参数；WikiIndex 与 UserActivity 均补全 autoResultMap = true。
  - DemoService tags 搜索改写为参数化 COALESCE(array_to_string(tags, ' '), '') ILIKE {0}。
- Flyway V22 冷启动基线与 V23 幂等修复：
  - V1–V22 零改动；新增 db/baseline/V22__baseline_schema.sql（含 V4 种子数据，跳过 V18 zhparser）、db/baseline/README.md 与 docker-compose.yml（pgvector/pgvector:pg16 + 健康检查 + 环境变量密码 + 自动挂载基线），application.yml 设 baseline-on-migrate 与 baseline-version。
  - 新增 V23__fix_indexes_and_fk_constraints.sql（PG 16 全句幂等）：放宽 embedding_usage.config_id 可空并以 DO $$ 块动态删单列外键重建为 ON DELETE SET NULL，同时 CREATE INDEX IF NOT EXISTS 补建 idx_request_traces_user_created 与 idx_user_feedback_user_id。
- RAG 完整性与线程池治理（KbChunkMapper.java、KbService.java）：
  - KbChunkMapper 的 searchByVector 增加 AND c.embedding IS NOT NULL AND d.status = 'ready'，searchByBm25 增加 AND d.status = 'ready'。
  - KbService 将远程 Embedding 调用移出事务后，以编程式 TransactionTemplate 包裹整文档删旧分片、批量写入与更新 chunkCount（setTransactionManager 标 @Autowired(required = false) 兼容纯单测）；retryDocument 先清旧分片；searchKbFallback 赋 r.setId(doc.getId()) 防 RRF 空键碰撞；deleteKb 联动调 rawFileStorageService.deleteKbDirectory(id)。
  - 将无界线程池替换为核心 2 / 最大 4 / 队列 100 / AbortPolicy 的受控有界线程池 + @PreDestroy 优雅停机 + 监听 ApplicationReadyEvent 将中断的 processing/embedding 文档重置为 error（精准匹配 retryDocument 与前端 KbPage.tsx 重试按钮）。

##### 6. 量化验证结果与遗留边界

| 验证维度 | 改造前基线 | 改造后实测 | 验证方式与证据来源 |
|---|---|---|---|
| TypeHandler 与单测覆盖 | 无专项复杂类型单测，运行期易报类型异常 | PgTypeHandlerTest（含 null/空数组/jdbcType=null/双向读写）全部通过 | cd backend && mvn test |
| Flyway 红线与 V23 幂等性 | 无 V22 基线；删已用 Embedding 配置撞外键 | V1–V22 git diff 零改动；V23 对齐 V8/V20/V22 定义且 PG 16 语法全句幂等 | 独立 QA 静态核验（#82） |
| 编译依赖解耦与线程池红线 | 存在 newFixedThreadPool | 编译期零直接引用 org.postgresql.util.PGobject；newFixedThreadPool = 0 | 全仓静态扫描（#64/#82） |
| 检索/重试/回退防错 | NULL 向量未过滤、重试重复切片、回退折叠为 1 篇 | 过滤补齐、事务替换、唯一 doc.id 与 deleteKb 删目录全部经单测覆盖 | KbOwnershipSecurityTest 与源码复核 |

- 遗留边界与待续修项：
  1. 本轮尚未在空白 pgvector/pgvector:pg16 Docker 容器中抓取真实冷启动日志，也未对真实 PG 16 库开展在线 UUID[]/JSONB/TEXT[] 端到端读写压测（以 PgTypeHandlerTest 与全量 SQL 静态核验收口，部署联调时需补跑一次真库验证）。
  2. V23 按 Phase 0 最小修复范围未提前摘除 V3 trg_knowledge_links_search_vector 的 english 触发器与启用 pg_trgm，该项留待 Phase 1 P1-T05 随 UnifiedTextPreprocessor 一并落地。
  3. kb_sections/kb_chunks 物理拆表与 pgvector iterative_scan 仍排在 Phase 2 P2-T03/P2-T04。

##### 7. 可迁移方法论与避坑清单
- 原则一：凡已提交的数据库迁移脚本一律视为不可变账本；冷启动历史包袱应靠独立基线 SQL + baseline-on-migrate 绕行，增量修复一律向后顺延且写成幂等语句。
- 原则二：MyBatis Plus 自定义 TypeHandler 切忌在不确定影响面时全局拦截 String/Map/List，应按目标列 JDBC 类型显式绑定，避免暗中改变普通查询参数行为。
- 避坑清单：① 外部 HTTP/Embedding 调用严禁包裹在 DB 事务中，应“算完再短事务落库”；② 启动中断恢复重置的状态值必须与既有重试 API 及前端按钮判断值逐字一致（如 error 而非 failed）；③ 写自定义基线时需同步在文档记录与增量迁移的演进对应关系。

---

### 3.3 Phase 1 评测基线与意图路由阶段（3 项）

- [ ] **案例 P1-C01：从 0 构建冷启动黄金评测集与去偏 LLM-as-a-Judge 回归门禁**
  - **对应路线图 TODO 编号**：P1-T02、P1-T03、P1-T04（关联审计 P1-07、P2-07）
  - **要解决的核心场景问题**：终结 DevKnowledge “靠体感与在线余弦分盲调”的历史——在现有 docs/test-data/ 实际仅 2 篇文档的冷启动约束下，先快速跑通 40 条五维分层黄金集、离线切分/IR 基线与 Promptfoo PR 门禁，随后补齐至 14 篇语料并借助离线 Ragas 合成与人工复核扩充至 150–200 条完整回归集，解决 LLM 裁判位置偏置、冗长偏置与同源偏置问题。
  - **预期核心难点与权衡点**：冷启动样本如何设计 L4 同域未覆盖负样本陷阱以真实检验幻觉拒答能力；评测端点（POST /api/internal/eval/run）如何仅在 eval profile 开放并严格隔离生产权限；如何组合确定性规则断言（必含事实/禁用符号/代码语法编译校验）与异构 LLM-as-a-Judge（双序互换去位置偏置 + 限冗 Rubric），并将单次 PR 门禁耗时与 Token 成本控制在可承受范围。
  - **完成后必须采集的量化证据**：① 40 条冷启动集与 150–200 条完整集 Schema 100% 校验通过；② 首份四层量化基线报告（代码块完整率、表格完整率、Hit@5、Recall@5、MRR、NDCG@5、Faithfulness、代码可编译率、负样本拒答率）；③ 100 条人工金标校验 LLM Judge 一致性 Cohen Kappa >= 0.75；④ 故意注入退化变更时 GitHub Actions PR 门禁 100% 拦截标红的实测截图/日志。
  - **当前状态**：[待开工]

- [ ] **案例 P1-C02：零新中间件根治 PostgreSQL 中文 + 代码标识符混合分词痛点与真实 Token 账单打通**
  - **对应路线图 TODO 编号**：P1-T01、P1-T05（关联审计 P1-03、P1-07、P1-09）
  - **要解决的核心场景问题**：在不引入任何新搜索中间件的前提下，上线 UnifiedTextPreprocessor 一次性根治全站三套割裂词法通道（knowledge_links 摘除 V3 english 触发器并启用 pg_trgm、kb_chunks 解决代码驼峰零拆分/单字技术词误杀/C++与C#入库查询二次错位/重复 new Jieba、wiki_index 告别空格切词）；同步打通流式真实 Token Usage 采集（stream_options.include_usage + JTokkit 1.1.0 兜底）与全模块统一 llm_usage 账单表，淘汰“输出字符乘 1.5”黑盒估算。
  - **预期核心难点与权衡点**：代码双轨拆分（保留全词 + 拆分驼峰/蛇形/字母数字子词）与编程语言高危符号转写（C++ → cpp、C# → csharp、.NET → dotnet）如何防止 tsv 过度膨胀与噪声误召；如何平衡单字白名单（树、锁、库、表、栈、堆、流、图等）的召回增益与常见字干扰；不同 OpenAI 兼容服务商对 stream_options.include_usage 支持不一时，如何无缝降级至 JTokkit 精准估算并保持全模块（Demo/Wiki/Skills/Router）统计口径一致。
  - **完成后必须采集的量化证据**：① 针对 C++、C#、ViewModelProvider、searchKbVectorWithStats、红黑树、乐观锁、中文知识链接等专项测试集改造前后 BM25 命中率与 Recall@5 对比；② 全站单测验证入库与查询词项 100% 对齐且零重复实例化 Jieba；③ 发起 Demo/Wiki/Skills 调用后 llm_usage 实测 Token 与上游服务商账单误差对比（有 usage 返回时误差 0%，兜底估算误差 <= 5%）。
  - **当前状态**：[待开工]

- [ ] **案例 P1-C03：L0–L3 多级意图识别漏斗打通割裂的五大知识模块与前端高频体验修复**
  - **对应路线图 TODO 编号**：P1-T05、P1-T06、P1-T07、P1-T08（关联审计 P1-02、P1-09、P1-12、P1-13、P2-01、P2-02、P2-03、P2-06、P2-07）
  - **要解决的核心场景问题**：打破知识搜索、知识库 RAG、Wiki 图谱、Skills、Demo 生成五大模块数据孤岛——移除 Demo 系统提示词硬编码“不要调用任何工具”的自相矛盾指令，接通死代码 WikiRetrievalService 与统一检索网关，落地 L0 规则 → L1 Embedding 语义路由 → L3 轻量 Fast 模型结构化路由漏斗实现 6 路分流；同步清理前端高频体验债（DemoPage 停止按钮与引用卡、useSSE 跨页通道隔离、401 Refresh 并发队列、统一 client.ts 消灭私有 fetch、RagMetrics SVG 折线图修复、路由与 3D 图谱懒加载）与仓库 15 处核心文档漂移。
  - **预期核心难点与权衡点**：L1 Embedding 语义路由的相似度阈值与 Top1-Top2 Margin 如何标定，防止把边界模糊问题误送单路；如何在多模块统一检索网关中既保留用户显式选择（none / rag / wiki）的确定性，又在 auto 模式下避免给简单闲聊强行加装无谓 RAG 延迟；前端 401 自动 Refresh Token 在并发多请求同时失效时如何避免重复刷新竞态与无限重定向死循环。
  - **完成后必须采集的量化证据**：① 6 路意图测试集路由 Top-1 准确率 >= 90%，L0+L1 直接拦截占比 >= 70% 且 L0/L1 平均路由耗时 < 30ms；② DemoPage Wiki 模式与知识链接搜索端到端打通实测；③ RagMetrics N+1 消除后 SQL 查询次数（改造前 N+1 次 → 改造后 <= 2 次）；④ 前端首屏主包体积（npm run build 产物 KB 前后对比）、Vitest/ESLint 全绿与 15 项文档漂移清零核对清单。
  - **当前状态**：[待开工]

---

### 3.4 Phase 2 Harness 核心与检索升级阶段（5 项）

- [ ] **案例 P2-C01：KV Cache 友好的多轮对话上下文管理、Compaction 与标准工具协议升级**
  - **对应路线图 TODO 编号**：P2-T01、P2-T02（关联审计 P1-01、P1-03；衔接原 Phase 6 多轮对话计划）
  - **要解决的核心场景问题**：将自研 ReAct 升级为生产级轻量 Agent Harness，解决伪造 assistant/user 伪消息、连续 assistant 冲突、空 tools 数组报 400、A→B→A→B 交替死循环逃逸与长上下文超窗报错；同时将既有 Phase 6 对话化规划升级融合至 V25 迁移（demo_sessions + demo_messages 预留 Checkpoint 挂载点），实现多轮指代消解查询改写（Conversational Query Rewriting）与 JTokkit 驱动的上下文预算治理。
  - **预期核心难点与权衡点**：如何在动态工具集、系统提示词与多轮历史间保持严格的 KV Cache 稳定前缀（严禁头部塞秒级时间戳、严格 Append-Only、固定 JSON 键序）以吃满 Prompt Caching 折扣；上下文水位逼近 70% 触发 Compaction 摘要与超长工具返回 Offloading 时，如何精准保留关键报错堆栈与代码符号而不丢上下文；如何在升级标准 tool_call_id / role=tool 协议的同时，为极少数不兼容 tool role 的老模型保留可配置降级开关。
  - **完成后必须采集的量化证据**：① DeepSeek / OpenAI / Qwen 多服务商兼容性测试 0 次 400 协议报错；② 单轮并发 2+ 工具正确回注、A→B→A→B 交替死循环 100% 拦截；③ 长多轮压测无超窗异常与前缀缓存命中率实测；④ 黄金集 L5 多轮追问指代消解用例通过率 >= 85%；⑤ Harness 核心单测覆盖率 >= 80%。
  - **当前状态**：[待开工]

- [ ] **案例 P2-C02：kb_sections + kb_chunks 物理拆表与零 LLM 成本 AST-PageIndex 目录树落地**
  - **对应路线图 TODO 编号**：P2-T03（关联审计 P1-05；对齐 05 文档三模型评审争议 A1/A2 定案）
  - **要解决的核心场景问题**：彻底根治 MarkdownChunker 拦腰截断超长代码块/表格、丢失 H1 > H2 > H3 多级标题面包屑、纯字符无重叠切分与 DOCX 丢弃表格的结构性失真；借助现有 flexmark-java 单次 AST 遍历零 LLM 成本生成目录树骨架（kb_documents.toc_tree）并落地 kb_sections（父章节 1024–1536t）与纯净 kb_chunks（子块 256–384t + 10%–15% overlap）物理拆表，兼顾精确定位与完整代码回填。
  - **预期核心难点与权衡点**：为何坚决否决“父子同表混存”（避免 300% 文本冗余、污染 BM25 文档均长与 HNSW 过滤开销）以及“toc_tree 存 char_offset 切片大文本”（规避 Java UTF-16 与 PG UTF-8 下标及换行符偏移错位与 TOAST 解压放大），改以 (doc_id, node_id) 唯一约束实现 O(1) 零偏移精读；超长代码块超过父章节上限时如何在语法边界安全拆分并自动补齐围栏与语言标识；何时对复杂 PDF 启用无状态 IBM Docling 容器并在不可用时秒级降级 PDFBox；以及小库显式手动“全库精读 CAG 开关（<= 48K Tokens）”的冷启动成本预警设计。
  - **完成后必须采集的量化证据**：① JUnit 切分静态评估对比（改造前 vs 改造后）：代码块完整率（目标 >= 99%）、表格完整率（目标 >= 98%）、上下文归属完整率（目标 100%）；② 物理拆表前后存储体积与索引大小对比；③ DOCX 含复杂表格解析还原度抽检；④ 确定性低置信门控下最多 2 轮 read_kb_section 有界钻取的 TTFT 与 Recall@5 提升数据。
  - **当前状态**：[待开工]

- [ ] **案例 P2-C03：PG 单库真 BM25 双 Profile SPI 演进实战（默认 PG 原生 vs Docker PG 17+ pg_textsearch / PG 16 VectorChord-BM25）**
  - **对应路线图 TODO 编号**：P2-T03、P2-T04（关联审计 P1-04、P1-06、P1-07；对齐 05 文档三模型评审争议 B1/B2/B3 定案）
  - **要解决的核心场景问题**：在百万切片内坚守 PostgreSQL 单库 ACID 闭环的前提下，解决原生 ts_rank_cd 缺少全局 IDF 导致高频综述水文挤出罕见 API、多租户过滤下 HNSW 过度过滤静默 0 召回、Reranker 精排分被向量余弦覆写丢弃、以及 Embedding 忽略 V15 模型配置与强传 dimensions=1024 的全链路检索短板。
  - **预期核心难点与权衡点**：如何抽象 LexicalSearchRepository 双 Profile SPI，令默认 Profile（100% 兼容 macOS Homebrew PG 16 与托管云 RDS）通过 setweight 三级赋权 + LIMIT 前双通道核心词布尔锚定 UNION SQL + 可选 kb_term_df 撑起高质量召回，而容器化 Profile 按 PG 版本无缝切换至 Timescale pg_textsearch（PG 17+，PostgreSQL License，<@> 负分 ASC）或 VectorChord-BM25（PG 16+，ELv2/Apache-2.0，<&> 负分 ASC 且校验 bm25_limit 过滤召回）；为何明确降级单一 AGPL-3.0 的 ParadeDB pg_search、移出 BGE-M3 sparsevec、否决 Java 内存对 Top-100 重算 BM25；同步落地 pgvector 0.8+ Iterative Index Scans（加 max_scan_tuples 护栏）、独立保留四类分数字段、rerankScore 最低门控与 Caffeine + semantic_cache（绑定 kb_version_hash 失效）。
  - **完成后必须采集的量化证据**：① 150–200 条黄金集离线评测对比 Phase 1 基线：Recall@5 提升 >= 12%、MRR >= 0.78、负样本拒答准确率 >= 90%；② 多租户小知识库高过滤比场景开启 Iterative Scan 前后向量召回对比（0 塌陷）；③ 默认 PG 原生 Profile 与 Docker 真 BM25 Profile 在无 Reranker 降级态下的 NDCG@5 与词法 P95 延迟对照表；④ Caffeine / semantic_cache 命中时检索耗时下降 >= 30% 且删文后缓存立即失效验证。
  - **当前状态**：[待开工]

- [ ] **案例 P2-C04：LLM Wiki 收编为 KB 派生视图与 PG 单主存储血缘一致性治理**
  - **对应路线图 TODO 编号**：P2-T04（关联审计 P1-10；对齐 05 文档三模型评审争议 A3 定案）
  - **要解决的核心场景问题**：根治当前 Wiki 模块脱离 KB 的二进制乱码上传、跨文档同名实体静默覆盖、本地 wiki_vault 磁盘与 PostgreSQL 无锁双写撕裂、删除源文档后旧摘要永久残毒（Un-compile 灾难）、脆弱正则 repairJson 截断 https URL 以及中文检索退化为返回最近 3 篇无关文档的系统性顽疾。
  - **预期核心难点与权衡点**：如何关闭独立 Wiki 上传死胡同并将其收编为 KB 的显式触发异步派生编译视图（触发前估算 Token 成本，严禁 BYOK 后台静默扣费）；如何废除本地磁盘主存储改用 PostgreSQL wiki_entities.compiled_content 配合 (user_id, normalized_name) 唯一索引与行锁保护并发增量合并（本地 vault 降级为只读导出镜像）；如何通过 wiki_entity_sources(entity_id, kb_doc_id, section_id) 血缘表实现 KB 删文秒级标 stale=true；为何在当前规模克制采用 PG 混合检索 + 1-hop SQL 与显式 version_tag / status（active/deprecated/conflicting 只显不藏），坚决暂缓手搓 Java 内存 PPR 与 LLM 猜测 valid_until 静默隐藏。
  - **完成后必须采集的量化证据**：① 多篇含同名实体文档并发增量编译 0 覆盖丢更新验证；② 删除关联 KB 源文档后受影响 Wiki 实体 100% 标记 stale=true 且不留孤儿记录；③ Structured Outputs 替换 repairJson 后含 URL 与英文缩写的实体抽取 JSON 解析成功率（目标 >= 99%）；④ 跨文档对比与多跳评测子集上“Wiki 派生视图 + 1-hop SQL + 回查 kb_sections 原文”的 Recall@5 与引用准确度前后对比。
  - **当前状态**：[待开工]

- [ ] **案例 P2-C05：前端 Sandpack 代码实时沙箱预览与 Agent 轨迹可视化（为何放弃 WebContainer 避开 COOP/COEP 冲突）**
  - **对应路线图 TODO 编号**：P2-T05
  - **要解决的核心场景问题**：让 Demo 生成不再停留在“只读代码块复制粘贴”，而是为 React / TypeScript / JS / HTML 提供浏览器内一键运行预览与报错一键回传 Agent 自修复闭环（Evaluator-Optimizer，最多 2 轮），同时为 Java 17 / Android ViewModel / React Native 提供后端无网络隔离编译校验，并在前端提供清晰的 Agent 推理步骤与检索引用可视化。
  - **预期核心难点与权衡点**：深入对比浏览器沙箱方案——为何放弃能力更全的 StackBlitz WebContainer（强制全站开启 COOP/COEP 跨源隔离响应头，极易击穿 Three.js 外部资源、字体、图片及 OAuth 弹窗，且商业集成受授权约束）而选用无需跨源隔离头的 Sandpack（@codesandbox/sandpack-react）；确认 Sandpack 与 React 19 的依赖兼容与懒加载拆包策略；后端隔离编译容器如何严格落实无外网、只读挂载、CPU/内存/超时硬限制以杜绝代码执行 RCE（OWASP ASI05）。
  - **完成后必须采集的量化证据**：① React / TypeScript Demo 在浏览器实时预览渲染成功率与首屏包体积影响（懒加载隔离）；② 开启 Sandpack 后 Three.js 3D 图谱与外部资源 0 跨源拦截报错；③ 报错回传 Agent 自修复 2 轮内的编译修复成功率；④ 离线评测 L3 代码生成样本后端 tsc / javac 可编译通过率 >= 85%。
  - **当前状态**：[待开工]

---

### 3.5 Phase 3 生态开放与记忆飞轮阶段（3 项）

- [ ] **案例 P3-C01：双向 MCP 集成实战——把个人知识库暴露为外部 IDE 可调用的 MCP Server**
  - **对应路线图 TODO 编号**：P3-T01、P3-T02
  - **要解决的核心场景问题**：通过增量引入 Spring AI 1.1.x WebFlux MCP 模块（不推倒自研 BYOK 主干，规避 Spring AI 2.0 对 Spring Boot 4.0+ 的破坏性依赖），实现双向协议开放——一方面以 2026 标准 Streamable HTTP（单端点 /mcp）将 DevKnowledge 私有知识库目录树、混合检索、按节精读与 Wiki 图谱暴露给 Cursor、Claude Code、Antigravity 等外部 AI IDE；另一方面作为 MCP Client 按白名单桥接 Context7、GitHub MCP 等外部工具补足版本时效短板。
  - **预期核心难点与权衡点**：为何弃用旧版双端点有状态 MCP SSE 传输转向 Streamable HTTP；多用户场景下如何设计独立 Personal Access Token（PAT，仅存 SHA-256 哈希、支持只读/读写作用域与过期吊销）并在 WebFlux Security 链路中无损注入 userId 严守租户隔离；MCP Client 接入外部服务时如何防止大量工具定义撑爆上下文（Tool Search 延迟加载），并叠加 OutboundUrlValidator 防 SSRF、返回长度截断与高危写操作分级拦截。
  - **完成后必须采集的量化证据**：① 在 Cursor / Claude Code / Antigravity 真实挂载远程 /mcp 端点调用全部 4 原语工具（list_kb_toc / search_kb_chunks / read_kb_section / query_wiki_graph）与 devknowledge:// URI 资源的端到端实测；② PAT 吊销即时生效（401）与跨租户文档访问阻断（403）安全测试 100% 通过；③ 外部 Context7 MCP 辅助新版本框架问答的命中提升与超时自动降级验证。
  - **当前状态**：[待开工]

- [ ] **案例 P3-C02：基于 PostgreSQL 的 Agent Checkpoint 断点续跑与 HITL 高风险工具审批流**
  - **对应路线图 TODO 编号**：P3-T03
  - **要解决的核心场景问题**：让长链路多轮 Agent 从“断网或重启即全盘重来、高危动作不受控”演进为具备持久执行（Durable Execution）与人工在环审批（Human-in-the-Loop）的生产系统——每步推理与工具快照 ACID 落盘 PostgreSQL（V27 agent_checkpoints 关联 demo_sessions），SSE 渐进对齐 AG-UI 事件族，高危写操作挂起等待用户审阅参数 Diff 后再从断点恢复续跑。
  - **预期核心难点与权衡点**：为何坚持用 PostgreSQL ACID 事务表而非易失内存/Redis 存储 Checkpoint；如何设计幂等键（run_id + step_index + tool_call_id）彻底防止挂起恢复或网络重试引发的重复写入副作用；如何平衡细粒度落盘开销与流式吞吐，并对旧检查点设计归档清理策略防止 JSONB 膨胀；前端如何在保持旧版 DemoPage 兼容的前提下平滑接入 AG-UI 结构化事件与可交互审批卡片。
  - **完成后必须采集的量化证据**：① 高危工具调用挂起（WAITING_APPROVAL）后，模拟刷新浏览器与重启后端 JVM 进程，用户点击批准/修改参数调用 /resume 100% 精确续跑且前置工具执行次数严格为 1（0 重放）；② 单步 Checkpoint 落盘 P95 附加延迟实测；③ 前端轨迹抽屉完整呈现每步检索通道明细、精排分与耗时。
  - **当前状态**：[待开工]

- [ ] **案例 P3-C03：OTel GenAI + 单容器 Arize Phoenix 可观测链路、CoALA 记忆闭环与 Bad Case 数据飞轮**
  - **对应路线图 TODO 编号**：P3-T04、P3-T05、P3-T06、P3-T07、P3-T08（关联审计 P1-11；衔接 Skills 增强计划）
  - **要解决的核心场景问题**：把分散的请求计时、用户反馈、用户偏好、行为埋点与 Skills 彻底串成一条自进化闭环——在既有 RequestTiming 上桥接 OpenTelemetry GenAI 标准语义并接入单容器 Arize Phoenix（避开重型 5+ 容器 Langfuse v3），落地 CoALA 四层记忆（在线轻读取 + 异步 Sleep-Time 去重巩固防污染）与对齐 SKILL.md 三级渐进披露的 Skills 完整闭环，建设前端 Eval Workbench 与线上 Bad Case 一键沉淀回归集飞轮，最终完成 OWASP Agentic Top 10 红队复审。
  - **预期核心难点与权衡点**：如何贯通现有 X-Request-Id 与 OTel TraceId，并继续经过 SensitiveDataSanitizer 脱敏防止用户 Prompt/API Key 泄入遥测后端；CoALA 记忆提炼如何记录 provenance 来源、严禁不可信外部文档污染高权重记忆（OWASP ASI06）且在 BYOK 模式下严格受用户显式预算开关约束；如何修复 ActivityService 5 分钟去重缺陷、用真实轨迹驱动带步骤的 Skill 推荐并让 Demo Agent 按需渐进加载 SKILL.md；如何将线上差评、低精排分（< 0.25）与高工具试错链路低噪音聚合进 V24 eval_badcase_inbox。
  - **完成后必须采集的量化证据**：① 单容器 Arize Phoenix 复用 PG 常驻内存 <= 4GB 且完整还原单次请求的路由 → 检索 → 重排 → 工具 → Token 瀑布流；② 完成一次“高频使用 → 行为沉淀 → 生成带步骤 Skill 推荐 → 编辑采纳 → 新会话按需激活”端到端闭环与跨用户记忆 0 串扰验证；③ 线上点踩 1 分钟内进入 Bad Case 收件箱并一键导出至 Golden Regression 集；④ 复杂任务连续稳定性 Pass^3 >= 0.75 且 Promptfoo OWASP 红队注入阻断率 >= 95%。
  - **当前状态**：[待开工]

---

## 第四章：持续沉淀与复盘验收纪律

技术实践录最大的敌人不是写得不够华丽，而是“上线后忘了写、回头凭印象凑、只报喜不报忧”。为保证本文档长期鲜活、与代码库保持零漂移，制定以下 4 条与 [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 强绑定的硬性写作纪律。

### 4.1 与 04 路线图绑定的四条硬性写作纪律

1. **先记录量化基线，再改第一行代码**
   - 任何涉及性能、检索准度、切分完整率、路由准确率或成本优化的改造，开工前必须先测出并记下改造前基线（如当前 Recall@5、单次检索 P95、代码块完整率、首屏包体积或 Token 误差），写入临时实验笔记或案例草稿。
   - 严禁改完代码后才发现“没留旧数据”，继而拍脑袋估一个看似合理的提升百分比。

2. **如实写下被否决的方案与踩过的弯路**
   - 案例最有复利价值的部分往往不是最终采用的那几行代码，而是「为什么没选另一个看似更火的框架」「排查时哪个直觉假设被证伪了」「上线后发现了什么新边界」。
   - 每篇案例的候选方案对比表至少保留 2 个真实对比项并写明否决原因，且必须在第 6 节诚实列出尚未解决的遗留边界（参考 H-01 至 H-05 对审计遗留项的披露方式）。

3. **随任务收尾实时成文，禁止事后凭记忆补写**
   - 案例复盘必须在对应任务验收当下完成，趁排障日志、单测输出、SQL 执行计划与压测结果还在眼前时一次性落盘，并逐字核对类名、方法名与常量值。
   - 深刻吸取历史教训（如 H-02 中 进度.md 写 4MB 而实际源码为 2MB、extractApiError 写了却未调用），严禁拖到整个月后靠记忆补档制造二次文档漂移。

4. **每次提 PR / 阶段验收前，强制核对 04 与 07 复选框同步状态**
   - 单个任务提 PR 前，核对是否已触发对应 07 案例卡的数据采集或阶段性记录；
   - 每个 Phase 收官宣布退场前，必须对照 [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 第五章全局验收总门槛，确认本阶段全部对应案例卡已在 07 文档中完成七段式复盘入库并勾选完成状态，同时跑通文档规范机检（非代码块反引号为 0、无 HTML code 标签、无断链、零敏感明文）与双端构建验收。

### 4.2 单案例入库标准闭环流程

```text
[Step 1 领任务录基线]  领取 04 路线图 TODO，先采集并存档改造前量化基线指标与复现样本
          │
          ▼
[Step 2 开发与权衡留痕] 实施修复/升级，随手记下走过的弯路、否决方案理由与真实代码落点
          │
          ▼
[Step 3 验证与七段成文] 跑通双端单测/构建/评测拿到改造后实测数，按第一章模板写入 07 文档
          │
          ▼
[Step 4 勾选同步与机检] 勾选 07 案例卡与 04 路线图/验收门槛复选框，确认无反引号/无断链/零明文
```
