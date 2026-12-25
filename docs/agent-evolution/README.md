# DevKnowledge Agent 与 Harness 体系演进总览

本系列文档面向 DevKnowledge 全栈知识平台（Spring Boot 3.3.0 WebFlux + Java 17 + MyBatis Plus 3.5.7 + PostgreSQL 16 / pgvector + React 19.1 + TypeScript 5.8 + Zustand 5 + Three.js），结合 2025-2026 前沿 Agent Harness Engineering 工程实践、RAG 与评估体系方法论、以及对本仓库全量源码的只读深度审计，给出从「早期原型」迈向「生产级 Agentic 知识平台」的完整知识底座与可执行演进蓝图。

---

## 一、系列文档导航地图

| 文档 | 核心主题 | 适合解决什么问题 |
|---|---|---|
| [README.md](README.md) | 演进总览与一页决策地图（本篇） | 快速掌握项目现状定位、Top 5 致命隐患、前沿能力缺口、技术栈结论与四阶段里程碑 |
| [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) | 前沿 Agent 与 Harness Engineering 系统知识手册 | 系统建立 Workflow 与自主 Agent、Context 与 Tool 工程、意图路由漏斗、四层记忆、MCP/A2A/AG-UI 协议与安全护栏的知识体系 |
| [02-rag-and-eval-system.md](02-rag-and-eval-system.md) | RAG 进阶架构与从 0 到 1 评估体系实操指南 | 掌握 AST 与层次切分、真 BM25 与 pgvector 检索深化、三层知识融合、黄金评测集构建、四层指标与去偏 LLM-as-a-Judge 实操 |
| [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md) | 现状架构与代码深度审计报告 | 逐行核查当前代码库 6 大亮点与 35 项缺陷（P0 14 项、P1 14 项、P2 7 项），定位精确文件、行号、根因与修复方案 |
| [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) | 技术栈扩充方案与可执行 TODO 路线图 | 获取后端 AI/检索/缓存/MCP/可观测/前端沙箱选型决策矩阵、既有计划衔接说明，以及可直接拆解为迭代任务的四阶段 TODO 清单 |
| [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) | 知识库全范式演进、向量数据库选型与中文代码分词根治指南 | 掌握 RAG vs LLM Wiki 与 7 大前沿知识库范式、PG vs 专业向量库分规模阈值、中文与代码分词源码根因及三模型交叉评审 6 大争议终局定案 |
| [06-glossary-plain-chinese.md](06-glossary-plain-chinese.md) | 前沿 Agent、RAG 与工程术语大白话词典 | 遇到生僻英文缩写、架构概念、数据库/检索术语、评测指标、安全漏洞或开源协议随时查阅，142 组词条全部「一句话大白话 + 类比 + 项目落点」零套娃拆解 |
| [07-problem-solving-casebook.md](07-problem-solving-casebook.md) | 场景问题、技术难点与解决实践录 | 沉淀本项目 5 个真实历史踩坑复盘与后续四阶段 14 个核心场景难点 TODO 复盘总账，提供标准七段式复盘模板与持续沉淀纪律，适用于工程复盘与项目面试/分享 |

### 推荐阅读顺序

1. **立即排雷与开工迭代（开发执行路线）**：[README.md](README.md) → [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md)（重点通读 P0 全部 14 项）→ [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md)（按 Phase 0 至 Phase 3 逐项勾选实施）。
2. **系统补课前沿体系（架构学习路线）**：[README.md](README.md) → [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) → [02-rag-and-eval-system.md](02-rag-and-eval-system.md) → [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) → 再回到 [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md) 与 [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 对照落地。
3. **专项攻克评估与检索痛点（RAG 与分词路线）**：[03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md)（P0-13 及 P1-04 至 P1-07）→ [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md)（中文代码分词根治与三模型定案）→ [02-rag-and-eval-system.md](02-rag-and-eval-system.md) → [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md)（Phase 1 评估冷启动与 Phase 2 检索深化）。
4. **随时查词与零门槛伴读（随身工具书）**：阅读上述任意文档遇到陌生术语或英文缩写（如 Harness、KV Cache、BM25/IDF、HNSW、CaMeL、Pass^k、IDOR、AGPL-3.0 等），随时跳转 [06-glossary-plain-chinese.md](06-glossary-plain-chinese.md) 按 Ctrl+F 或顶部首字母索引 10 秒看懂。
5. **踩坑复盘与面试/分享沉淀（实战案例路线）**：回顾项目已解决的 5 个真实核心难题（BM25 零召回、Embedding 200 OK 缓冲溢出、RAG 1.6% 相似度假象、WebFlux 流式治理、AST 切分与可重试），或按阶段攻克并沉淀后续 14 个场景难点，直接阅读并持续维护 [07-problem-solving-casebook.md](07-problem-solving-casebook.md)。

---

## 二、项目现状精准定位（源码事实基线）

经过对后端 Java 源码、22 个 Flyway SQL 脚本、18 个单测文件、前端核心页面/状态/网络层及仓库文档的全量只读核验，DevKnowledge 当前处于 **L2.5 早期原型阶段**：

- **已有扎实骨架**：前后端分离架构清晰；具备多用户动态 BYOK 的 AES-256-GCM 密钥加密原语；完成了 Jieba 分词 + PostgreSQL tsvector + pgvector + RRF + Qwen3-Reranker 基础混合检索链路；已落地轻量化请求链路观测（RequestObservabilityFilter + RequestTiming + SensitiveDataSanitizer + 开发者后台链路抽屉）与跨页新手引导。
- **尚未跨过生产门槛**：主链路存在多处 100% 不可用回归与响应式线程模型缺陷；安全防线存在明文凭据、越权、路径穿越与 XSS 缺口；离线评测集与自动化回归门禁完全空白；ReAct 停留在单工具非标协议原型；五大业务模块（知识搜索 / 知识库 RAG / Wiki 图谱 / Skills / Demo）数据孤岛化严重。
- **关键文档事实纠偏**：
  - Flyway 数据库迁移实际最新脚本为 V22__rag_metrics_channels.sql，而非根文档记载的 V20；后续新表与变更一律从 V23 顺延，严禁修改已提交脚本。
  - docs/test-data/ 目录在当前主分支实际仅提交 2 篇文档（android-jetpack-viewmodel.md、react-native-basics.md），而非 进度.md 声称的 14 篇。
  - ReAct Agent 当前仅注册了 search_kb 一个可选工具，DemoToolProvider 中的 SEARCH_LINKS 与 GET_FRAMEWORK_INFO 均已移除为死代码；DemoPage 的 Wiki 检索模式在后端完全未接线。

---

## 三、最致命的 Top 5 现状问题（直击要害）

以下 5 类问题是阻断 DevKnowledge 演进的最大瓶颈，必须在进入新特性开发前优先清零（完整 35 项清单与精确行号见 [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md)）：

| 排序 | 致命问题 | 对应审计编号 | 核心根因与实际杀伤力 |
|---|---|---|---|
| Top 1 | 多条核心 AI 主链路直接断路与响应式线程崩坏 | P0-01、P0-02、P0-03、P0-08、P0-14 | OpenAiCompatibleAdapter.streamCompletion 文本提取逻辑被注释替换为仅输出 usage.total_tokens，致 Wiki LLM 全链路 100% 失效；SkillExtractionService 未解密 AES API Key 致 Skill 提取 100% 401；search_kb 在 Reactor Netty 非阻塞线程调用 block() 必抛异常；ReActAgent 丢弃 subscribe() 返回的 Disposable，SSE 断联后上游 LLM 持续空转烧钱，且 doOnCancel 同步阻塞写库保存半成品 |
| Top 2 | 整库静默清空风险与多维生产安全漏洞 | P0-04、P0-05、P0-06、P0-07、P0-10、P0-11、P0-12 | application.yml 开启 flyway.clean-on-validation-error=true 且 clean-disabled=false，校验和漂移即可清空整库；仓库明文提交数据库密码与密钥且全仓 6 处 Service 将 JWT Secret 直接复用为 AES 主密钥；KB 读写与 Demo RAG 检索大面积缺失归属校验（IDOR）；RawFileStorageService 存在上传文件名路径穿越，出站 WebClient 缺 SSRF 拦截，DemoPage 渲染 LLM Markdown 链接未检协议存在 XSS；V18 强依赖非标 zhparser 阻断全新环境初始化 |
| Top 3 | 切分与检索存在结构性失真，且完全缺失评估基线 | P0-09、P0-13、P1-04、P1-05、P1-06、P1-07 | MarkdownChunker 遇超长章节逐行硬切拦腰斩断代码块与表格、丢失多级标题面包屑；KbService 精排后用向量余弦强行覆写 Reranker 得分，并与 BM25 原始分混算进指标；Embedding 忽略 V15 配置模型名且强传 dimensions=1024；BM25 无语料级 IDF 且全链路无最低相关性截断阈值；完全没有 Golden Dataset 与离线 IR/生成指标，调优只能凭体感盲猜 |
| Top 4 | ReAct 原型自相矛盾，上下文与成本全面黑盒 | P1-01、P1-02、P1-03 | DemoService.buildSystemPrompt 硬编码“不要调用任何工具”，与 RAG 注入 search_kb 工具直接冲突；ReAct 采用伪造 assistant/user 文本替代标准 tool_call_id 与 tool role，产生连续 assistant 消息冲突并在无工具时仍发空 tools 数组触发 400；Token 统计仅靠输出字符乘 1.5 估算且忽略 Wiki/Skills，无上下文窗口预算裁剪与 KV Cache 前缀稳定设计 |
| Top 5 | 五大业务模块数据孤岛与核心测试 0% 覆盖 | P1-09、P1-10、P1-11、P1-12、P1-14 | WikiRetrievalService 全仓零引用，DemoPage 的 Wiki 切换纯属空壳；Skills 行为零采集且推荐仅有 4 条硬编码空步骤模板；知识搜索使用 english 分词对中文几乎失效；DemoPage 缺少停止生成按钮、AiSettings 点击双重激活、RagMetrics SVG 折线图语法错误不渲染；service/ai、Demo、Wiki、Security、KB 检索核心主链路单测覆盖率为 0% |

---

## 四、前沿能力雷达对照表（现状已学 vs 缺失的关键板块）

| 能力维度 | DevKnowledge 当前已具备 | 2026 生产级缺失的关键板块 | 目标演进方向 | 参考文档 |
|---|---|---|---|---|
| Agent 编排范式 | 单一固定 ReAct 循环（最多 5 轮） | Workflow 五大确定性模式与自主 Agent 分界、Plan-and-Execute、带客观验证的 Reflexion、Subagent 上下文隔离 | 确定性主干 + 受控 Agent 节点 + 广度只读 Subagent 压缩 | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) |
| Harness 与上下文工程 | 静态系统提示词拼接 + 简单 RAG 文本附加 | KV Cache 友好前缀设计、Token 预算管控、Compaction 摘要与 Observation Offloading、保留报错与目标复述、前馈/反馈二维控制矩阵 | 将上下文按 RAM 治理，用 JTokkit 与结构化装配器防 Context Rot | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) |
| Tool 工程与验证闭环 | 单个 search_kb 工具、裸字符串回传 | 标准 tool_call_id + tool role 协议、ACI 面向任务聚合、并行工具执行、Structured Outputs、代码编译/沙箱验证闭环 | 协议标准化 + Sandpack 前端预览 + 后端 tsc/javac 静态校验 | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) / [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) |
| 意图识别与路由 | 无路由，单入口硬撞主大模型 | L0 规则 → L1 Embedding 语义路由 → L2 轻量分类 → L3 LLM 结构化改写/多意图拆解/歧义澄清四级漏斗 | 搭建 6 路动态路由，打通 KB / Wiki / 精准全文 / Demo / 直答 / 拒答 | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) |
| 文档解析与切分 | PDFBox 纯文本、POI 仅段落、flexmark 按字符切分 | DOCX/PDF 表格解析、JTokkit 按 Token 切分、代码块/表格原子保护、多级标题面包屑、kb_sections 与 kb_chunks 物理拆表 + 免费 AST-PageIndex 目录树、可选 Docling 解析 | 保护技术文档代码与表格完整率至 99%+，实现零冗余父子拆表与按节精读 | [02-rag-and-eval-system.md](02-rag-and-eval-system.md) / [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) |
| 混合检索与图谱融合 | Jieba + PG tsvector + pgvector + 等权 RRF + Qwen3-Reranker | UnifiedTextPreprocessor 全站收口、setweight 多级权重与双通道布尔锚定、双 Profile SPI 真 BM25、pgvector 0.8+ Iterative Scan、精排分独立保留与门控、PG 单主存储派生 Wiki 视图 | 单库 PG 16 闭环（阶段一零扩展根治，阶段二容器化切 pg_textsearch 或 VectorChord-BM25）+ 派生 Wiki 1-hop 与有界钻取 | [02-rag-and-eval-system.md](02-rag-and-eval-system.md) / [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md) |
| 评估体系与数据飞轮 | 线上 rag_metrics 与基础反馈表（无真值基准） | 分层 Golden Dataset、切分/IR/生成与编译/轨迹与 Pass^k 四层指标、确定性校验 + 去偏 LLM-as-a-Judge、CI 回归门禁与 Bad Case 沉淀 | 先建 40 条冷启动集，补齐 14 篇扩至 150-200 条，Promptfoo + Ragas 跑通门禁 | [02-rag-and-eval-system.md](02-rag-and-eval-system.md) |
| 记忆与长时状态 | 无多轮会话持久化、无检查点、Skills 未闭环 | PostgreSQL Agent Checkpoint、HITL 断点挂起与恢复、CoALA 四层记忆（Working/Episodic/Semantic/Procedural）、Sleep-Time 异步提炼 | 融合 Phase 6 对话化建表，补全 Checkpoint + HITL + SKILL.md 渐进披露 | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) / [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) |
| 开放协议与可观测性 | 私有 SSE 事件、基于 nanoTime 的内部 Stage Span | 双向 MCP（Streamable HTTP + PAT）、AG-UI 启发事件与状态补丁、OpenTelemetry GenAI 语义约定、Arize Phoenix 轨迹观测 | 知识库与 Wiki 对外暴露为 MCP Server，内部观测统一至 OTel GenAI | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) / [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) |
| 安全防线与治理 | AES-256-GCM 密钥加密、基础日志脱敏 | OWASP Agentic Top 10 防护、Lethal Trifecta 架构剪断、间接提示注入隔离、IDOR/SSRF/路径穿越/XSS 封堵、模型分层与 Token 预算熔断 | 先补全基础 Web/数据安全红线，再构建 Agent 级权限最小化与预算熔断 | [01-frontier-agent-and-harness.md](01-frontier-agent-and-harness.md) / [03-codebase-audit-and-architecture-review.md](03-codebase-audit-and-architecture-review.md) |

---

## 五、核心技术栈选型一页决策表

决策遵循三大原则：**原生适配多用户动态 BYOK、控制常驻中间件数量、不盲目做跨主版本推倒重构**（详细对比、分规模阈值与三模型交叉评审定案见 [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 与 [05-knowledge-paradigms-and-vector-db.md](05-knowledge-paradigms-and-vector-db.md)）：

| 技术领域 | 推荐选型 | 暂不引入 / 避坑原因 |
|---|---|---|
| 后端 AI / Agent 运行时 | 保留并加固自研响应式 Harness + 增量引入 Spring AI 1.1.x MCP/OTel 模块 | 暂不强升 Spring AI 2.0 GA（强制依赖 Spring Boot 4.0+ 与 Jackson 3，不兼容当前 Boot 3.3.0）；不迁 LangChain4j（WebFlux 异步适配阻力大）；不把在线主链路迁至 Python |
| 文档解析与 Token 计数 | 短期补齐 POI 表格 + Flexmark AST 免费目录树（toc_tree）+ kb_sections/kb_chunks 物理拆表 + JTokkit 1.1.0；中期复杂 PDF 外挂可选无状态 IBM Docling（MIT）容器 | 暂不主推 Late Chunking（无法适配用户 BYOK 黑盒云端 Embedding API 且对 BM25 无增益）；无 GPU 严禁硬上 ColPali/ColQwen2.5 多向量视觉索引；不默认内置付费闭源解析 API |
| 混合检索与知识底座 | 百万切片内坚守 PG 单库闭环与双 Profile SPI：阶段一零扩展（UnifiedTextPreprocessor + setweight + 双通道锚定 SQL + 可选 kb_term_df + pg_trgm + pgvector 0.8 Iterative Scan）；阶段二按阈值容器化切换真 BM25（升 PG 17+ 首选 PostgreSQL License 的 Timescale pg_textsearch，留 PG 16 首选 ELv2/Apache-2.0 的 VectorChord-BM25）+ halfvec；Wiki 收编为 PG 单主存储派生视图 | ParadeDB pg_search 因单一 AGPL-3.0 协议商用合规红线与 macOS 编译摩擦已明确降级；BGE-M3 sparsevec 不进默认主干（标准 OpenAI API 不吐 sparse 且无 GPU 入库卡顿）；< 500 万向量不拆 Qdrant/Milvus/Elasticsearch；Meilisearch 非统计全局 IDF，仅作云 RDS 受限或强容错框搜备选；小库 CAG 否决自动路由仅作显式手动开关 |
| 缓存与长时状态层 | 进程内 Caffeine + PostgreSQL 轻量语义缓存表；Agent Checkpoint 强制落 PostgreSQL（ACID 保障） | 单实例阶段暂不引入 Redis / Valkey（待多节点水平扩容后再上）；禁止用易失内存替代 Checkpoint 持久化 |
| 协议开放与工具生态 | Spring AI 1.1.x MCP WebFlux Starter（Streamable HTTP /mcp + PAT 认证）实现双向 MCP；SSE 渐进对齐 AG-UI 事件族 | 弃用旧版双端点有状态 MCP SSE 传输；外部 MCP 工具强制加 SSRF 校验与高危操作 HITL 审批 |
| 评估与可观测工具链 | Java JUnit（切分与离线 IR 单测）+ Promptfoo（HTTP Provider + CI 门禁）+ 离线 Ragas 脚本 + OTel GenAI + 单容器 Arize Phoenix（复用现有 PG） | 避坑自托管 Langfuse v3（强依赖 ClickHouse + Redis + MinIO 等 5+ 容器，资源与运维过重）；Spring AI Evaluators 仅作轻量辅助 |
| 前端代码沙箱与 UX | 前端实时预览选用 Sandpack；Java/Android/RN 编译校验走后端受控隔离容器；复杂多分支轨迹按需引入 React Flow（@xyflow/react v12+） | 避坑 StackBlitz WebContainer（强制全站 COOP/COEP 跨源隔离易破坏 Three.js 与外部资源，且商业集成需授权） |

---

## 六、总体演进里程碑（P0 → P1 → P2 → P3）

```text
Phase 0 (第 1-2 周)          Phase 1 (第 3-5 周)          Phase 2 (第 6-9 周)          Phase 3 (第 10-14 周)
[立即止血与安全加固]   ──►   [评测基线与意图路由]   ──►   [Harness核心与检索升级] ──►  [生态开放与记忆飞轮]
────────────────────         ────────────────────         ────────────────────         ────────────────────
• 清零 14 项 P0 缺陷         • 真实流式 Token 统计        • 标准 Tool 协议与并行       • 双向 MCP Server/Client
• 修复 Wiki/Skill/Tool       • 40条冷启动集 + CI 门禁     • KV 友好上下文工程          • PG Checkpoint + HITL
• 关闭清库与分离密钥         • 补齐 14 篇扩至 150-200条   • 融合 Phase 6 多轮对话      • CoALA 四层记忆 + Skills
• 封堵 IDOR/SSRF/XSS         • 四级意图路由漏斗           • AST拆表+免费目录树         • OTel + Arize Phoenix
• 修复类型崩溃与取消         • 打通 KB/Wiki/搜索孤岛      • Unified分词+双Profile BM25 • Eval Workbench + 飞轮
• 核心主链路首批单测         • 修复高频前端债与文档       • Sandpack + 编译校验        • OWASP 复审与灰度治理
```

| 演进阶段 | 核心目标 | 关键里程碑与硬性退场条件（Exit Criteria） | 详细任务拆解 |
|---|---|---|---|
| Phase 0：止血修复 | 恢复断裂主链路，彻底消除数据毁灭与安全高危隐患 | 全部 14 项 P0 缺陷清零；Wiki LLM、Skill 提取、search_kb 均端到端可用；无硬编码凭据与清库配置；核心修复均配回归单测，后端 mvn test 与前端 npm run build 全部通过 | [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 第四章 Phase 0 |
| Phase 1：评测基线与意图路由 | 结束盲调时代，建立真实成本口径，打通五大模块孤岛 | 流式采集真实 Token usage；40 条冷启动集与 Promptfoo PR 门禁跑通，补齐 14 篇文档后扩至 150-200 条且裁判人工校准 Cohen Kappa >= 0.75；统一检索网关与多级意图路由上线，DemoPage Wiki 模式真实可用 | [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 第四章 Phase 1 |
| Phase 2：Harness 核心与检索升级 | 构建生产级轻量 Agent 底座与高精度代码/文档检索 | ReAct 升级为标准 tool_call_id/tool 协议与上下文预算管理；平滑融合既有 Phase 6 多轮对话计划（V23+ 迁移）；代码块完整率 >= 99%、Recall@5 较基线提升 >= 12%、代码可编译率 >= 85%；Sandpack 实时预览与报错自修复跑通 | [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 第四章 Phase 2 |
| Phase 3：生态开放、记忆与产品化 | 对外释放知识资产杠杆，形成可观测、可恢复、自进化闭环 | Cursor/Claude Code 成功挂载 DevKnowledge MCP Server；PostgreSQL Checkpoint + HITL 审批流可用；CoALA 四层记忆与 SKILL.md 渐进披露闭环；OTel GenAI + Arize Phoenix 与 Eval Workbench 上线，线上 Bad Case 可一键转入回归集 | [04-tech-stack-and-roadmap.md](04-tech-stack-and-roadmap.md) 第四章 Phase 3 |
