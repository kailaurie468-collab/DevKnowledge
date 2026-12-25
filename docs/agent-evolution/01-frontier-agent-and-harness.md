# 前沿 Agent 与 Harness Engineering 系统知识手册

> 系列文档导航：[总览与导航](README.md) ｜ **01 前沿 Agent 与 Harness 手册（本文）** ｜ [02 RAG 进阶与评估体系指南](02-rag-and-eval-system.md) ｜ [03 现状架构与代码审计](03-codebase-audit-and-architecture-review.md) ｜ [04 技术栈扩充与演进路线图](04-tech-stack-and-roadmap.md) ｜ [05 知识库全范式与向量检索选型](05-knowledge-paradigms-and-vector-db.md) ｜ [06 术语大白话词典](06-glossary-plain-chinese.md) ｜ [07 场景难点与解决实践录](07-problem-solving-casebook.md)

## 目录

- [导言：2025-2026 Agent 工程的三大结构性转向与 DevKnowledge 定位](#导言2025-2026-agent-工程的三大结构性转向与-devknowledge-定位)
- [1. Agent 架构范式演进](#1-agent-架构范式演进)
- [2. Agent Harness Engineering（核心前沿）](#2-agent-harness-engineering核心前沿)
- [3. 意图识别、多级路由漏斗与查询理解](#3-意图识别多级路由漏斗与查询理解)
- [4. 四层记忆与状态体系](#4-四层记忆与状态体系)
- [5. 前沿开放协议与工程规范](#5-前沿开放协议与工程规范)
- [6. Agent 结合业务落地方法论](#6-agent-结合业务落地方法论)
- [7. 开发者 5 阶段系统学习路径与权威一手参考索引](#7-开发者-5-阶段系统学习路径与权威一手参考索引)

---

## 导言：2025-2026 Agent 工程的三大结构性转向与 DevKnowledge 定位

过去两年，AI Agent 工程经历了从「提示词驱动的演示原型」向「系统工程驱动的生产基础设施」的根本范式转移。综合 Anthropic、OpenAI、Manus、Cognition、LangChain 与 Linux Foundation Agentic AI Foundation（AAIF）在 2025-2026 年发布的一手工程实践与开放标准，行业形成了三条清晰共识：

1. **从 Prompt Engineering 到 Context Engineering 再到 Harness Engineering**：随着前沿推理模型基础能力趋于成熟，决定生产系统上限与可靠性的核心变量不再是单条提示词的措辞，而是环绕模型构建的运行底座（Harness）——包含上下文编排、KV Cache 工程、工具接口设计（ACI）、持久状态管理、确定性验证闭环与沙箱隔离。业界普遍采用操作系统隐喻：**模型是 CPU，上下文窗口是 RAM，Agent Harness 是操作系统**。
2. **从「万物皆自由 ReAct / 失控多智能体」向「确定性 Workflow 为主干 + 受控 Agent 为节点 + Subagent 上下文隔离」务实收敛**：单纯的 ReAct 循环在复杂任务中极易陷入目标漂移、上下文腐化与死循环；盲目堆砌松耦合多智能体则会造成隐式假设冲突与错误级联放大。生产级架构强调最小必要自主性：能用确定性代码编排解决的绝不交给模型自由探索，必须引入多智能体时应优先采用「Subagent 作为上下文压缩器」或明确契约的委派模式。
3. **从封闭私有胶水向「三层开放协议 + 持久执行 + 架构级安全」演进**：连接工具与数据的 MCP、连接跨框架 Agent 的 A2A、连接前端交互的 AG-UI 形成正交互补的三层协议栈，辅以 OpenTelemetry GenAI 可观测标准与 AGENTS.md / Agent Skills（SKILL.md）规范；在运行可靠性与安全上，Durable Execution（持久执行）成为长时运行与人工审批的底座，OWASP Agentic Top 10、Lethal Trifecta 审计模型与 CaMeL 能力隔离重塑了防提示词注入的架构防线。

### 结合 DevKnowledge 现状定位

对照 [《现状架构与代码深度审计报告》](03-codebase-audit-and-architecture-review.md) 的源码核验结果，DevKnowledge 当前基于 Spring Boot 3.3.0 WebFlux + Java 17 + PostgreSQL 16（pgvector、Flyway V22）+ React 19.1 构建了多用户动态 BYOK 加密配置、基础 RAG 混合检索、自研 ReAct 循环（最多 5 轮）、Wiki 原型、Skills 原型与请求链路计时观测，但整体仍处于 **L2.5 早期原型阶段**，在 Agent Harness 维度存在几处亟待跨越的工程断层：

- **工具生态与协议断层**：DemoToolProvider 实际仅注册了 1 个可选工具 search_kb（search_links 与 get_framework_info 为未注册死代码），且 DemoService 系统提示词硬编码“不要调用任何工具”与 RAG 工具注入互相矛盾；ReActAgent 未采用标准 OpenAI tool_call_id 与 role=tool 协议，且在 Netty 非阻塞线程内调用 Mono.block() 导致工具执行必然触发线程异常。
- **控制流与可观测断层**：ReActAgent 丢弃上游 WebClient 订阅句柄导致客户端断联后继续空转烧钱；Token 消耗依赖输出字符数乘 1.5 估算，缺少真实 prompt/completion usage 采集与上下文窗口裁剪预算；无多级意图路由，DemoPage 的 Wiki 模式在后端属于空壳，五大业务模块各自孤立。
- **安全与验证闭环断层**：知识库内容直接拼入 System Prompt 且前端渲染 Markdown 链接未校验协议，面临间接提示词注入演变为 XSS 的风险；生成代码缺乏编译与沙箱验证闭环。

DevKnowledge 向生产级平台跃迁的关键，并非盲目更换更贵的模型或堆叠重型多 Agent 框架，而是沿着「**止血修复与确定性基线 → 多级意图路由打通模块孤岛 → Context/Tool/沙箱 Harness 工程 → 开放协议（MCP + 类 AG-UI）与持久状态记忆 → 架构级安全与评测数据飞轮**」逐层夯实底座。

---

## 1. Agent 架构范式演进

### 1.1 核心分界：Workflow（确定性工作流）vs 自主 Agent

Anthropic 在《Building Effective Agents》与 OpenAI 在《A Practical Guide to Building Agents》中对两类系统作出了明确且一致的架构界定：

- **Workflow（确定性工作流）**：LLM 与工具通过预先编写的确定性代码路径（DAG、状态机、分支/循环）进行编排。控制流归属于工程代码，LLM 仅在节点内完成语义理解、信息抽取、路由分类或内容生成。
- **Autonomous Agent（自主智能体）**：LLM 根据每一步执行后从环境获得的真实观测（Observation），动态决定下一步调用哪些工具、如何调整计划以及何时判定任务完成。控制流部分或全部交由 LLM 闭环驱动。

工程第一原则是**按需升级复杂度**：Workflow 具有可预测性高、延迟与成本可控、易于单元测试与安全审计的天然优势；只有在任务路径高度开放、无法提前穷举分支、且单次问题价值足以覆盖多轮推理延迟与成本时，才引入自主 Agent 循环。

### 1.2 五大经典 Workflow 编排模式与 DevKnowledge 映射

| 编排模式 | 核心机制 | 适用场景 | 风险与控制点 | DevKnowledge 映射示例 |
| :--- | :--- | :--- | :--- | :--- |
| Prompt Chaining（提示词链） | 将任务拆为固定顺序子步骤，每步输出作为下一步输入，步骤间插入确定性 Gate 校验 | 任务可干净分解为固定阶段，希望以少量延迟换取更高单步准确率 | 误差串联传递；每步间应加入代码级 Schema、长度、格式 Gate，失败即早退或重试 | 文档入库流水线：结构化解析 → 摘要与元数据抽取 → 向量化与增量编译入 Wiki 卡片 |
| Routing（路由分发） | 前置分类器将输入分发给专属提示词、专属工具集或不同规格模型 | 存在明显异构意图类别，共用单个超级 Prompt 会导致指令冲突与效果互相稀释 | 路由误判会直接送错通道；应保留置信度阈值与低置信度多路兜底策略 | 统一对话入口分发：知识库 RAG / Wiki 图谱查询 / 精准符号搜索 / Demo 生成 / 直接回答 / 澄清拒答 |
| Parallelization（并行化） | 分为 Sectioning（无依赖子任务并发执行后汇总）与 Voting（同一任务多视角执行取共识） | 子任务相互独立可降延迟，或高风险判断需要多视角投票提升置信度 | 并发成本放大；需设定单分支超时与部分失败降级策略 | 多源并行召回（KB 混合检索 + Wiki 图谱匹配 + 精确标题检索并发）；安全护栏与主生成并行 |
| Orchestrator-Workers（编排者-执行者） | 中央编排 LLM 动态拆解未知数量的子任务，派发给专业 Worker LLM，最后综合汇总 | 无法静态预定义子任务的复杂任务（如跨多文档综合对比、跨文件代码重构） | 编排者拆解粒度失控或子任务重叠；需限制最大子任务数与单 Worker Token 上限 | 复杂多跳研究问答：动态拆解为多个子问题，并行检索不同知识库空间后统一撰写对比报告 |
| Evaluator-Optimizer（评估-优化闭环） | Generator 生成初稿，Evaluator 按明确标准打分并给修改意见，循环迭代直到达标 | 存在清晰客观或可 Rubric 化的评判标准，且迭代修订可带来可观测质量跃升 | 易陷入死循环或审美抖动；必须硬限定最大迭代轮次（通常 2-3 轮）且确定性校验优先 | AI Demo 生成闭环：生成 React/Java 代码 → 语法与编译检查、Sandpack 运行报错捕获 → 根据报错定向修复 |

### 1.3 自主推理范式演进：ReAct → Plan-and-Execute → Reflexion / Self-Refine

#### 1. ReAct（Synergizing Reasoning and Acting，Yao et al., 2022）

核心机制是在同一上下文循环内交替输出推理轨迹（Thought）、工具调用动作（Action）与外部环境返回（Observation），将纯思维链（CoT）与环境事实锚定结合。

ReAct 极适合作为原型起步，但在生产环境中存在四大典型陷阱（其中多项已在 DevKnowledge 现状代码中暴露）：

1. **上下文二次膨胀**：每走一步都会把完整历史轨迹与冗长工具输出重送给模型，10 步循环的累计输入 Token 轻易放大数倍，注意力迅速被中间噪声稀释。
2. **短视贪心与目标漂移**：缺乏显式全局计划，长程任务中极易在局部细节打转，遗忘原始约束（Lost-in-the-Middle）。
3. **死循环与交替震荡**：当工具持续返回空结果或相同报错时，缺乏全会话签名检测的 ReAct 会微调参数反复重试无效调用。例如 DevKnowledge 当前 ReActAgent 仅对比紧邻上一轮的工具签名，A → B → A → B 的两轮交替循环会完全逃逸检测。
4. **单模型绑定导致成本高企**：思考规划、工具参数拼接、简单摘要被迫全部使用同一昂贵主模型。

#### 2. Plan-and-Execute / Plan-and-Solve（Wang et al., 2023 及现代生产变体）

核心机制是将「战略规划」与「战术执行」解耦：先由 Planner 生成显式多步计划（Step List 或 DAG），再由 Executor 逐项或按依赖并行调用工具执行；每步完成后按需触发 Re-planner，基于最新观测动态增删改剩余步骤。

- **工程优势**：支持大小模型分层（强推理模型做 Planner/Re-planner，轻量快速模型做 Executor）；允许在计划确认阶段插入人工审批（HITL），避免方向错误一路烧钱。
- **典型陷阱**：在高度探索性、前期信息严重不足的任务中，初始计划容易脱离实际导致频繁重规划（Re-plan 抖动）。因此现代 Coding / Research Agent（如 Claude Code、Manus）普遍采用**轻量活文档计划（如动态维护任务清单）+ 局部 ReAct 执行**的混合形态。

#### 3. Reflexion（Shinn et al., 2023）与 Self-Refine（Madaan et al., 2023）

核心机制是在不更新模型权重的前提下实现「语言强化学习（Verbal Reinforcement Learning）」。Self-Refine 侧重单任务内多轮生成与自评修订；Reflexion 在接入外部评估器反馈（如单测失败、编译报错、断言不通过）后，由模型提炼结构化失败教训写入情景反思记忆（Episodic Reflection Memory），指导后续重试避开同坑。

**关键工程警示**：大量 2024-2025 实证研究表明，**缺乏外部真实环境反馈（Grounding Signal，如编译器报错、SQL 执行结果、检索证据核验、确定性规则检查）的纯 LLM 自我反思几乎无法稳定提升事实正确率**，反而容易把原本正确的答案改错或诱发讨好式过度修改。Reflexion 必须绑定客观验证信号才有生产价值。

### 1.4 Multi-Agent 架构拓扑与 2025-2026 核心架构之争

2025 年行业爆发了一场极具深度的架构辩论：一方是 Cognition AI 发表的《Don't Build Multi-Agents》，另一方是 Anthropic 发表的《How We Built Our Multi-Agent Research System》。两者表面对立，底层工程原则却高度统一：

- **Cognition 警告的真正敌人（强耦合共享状态写入型多智能体）**：在软件工程等强耦合、高状态依赖场景中，若把任务盲目拆给多个互不可见完整决策轨迹的并行 Subagent，不同 Agent 会基于局部视角做出互相冲突的隐式架构假设，最终拼装时产生灾难性的接口不兼容与错误级联放大。Cognition 提出两条上下文底线：**共享完整轨迹上下文**与**意识到每个动作都隐含了决策，避免并行冲突决策**。
- **Anthropic 成功的必要边界（只读广度探索 + 上下文压缩型多智能体）**：在深度调研（Deep Research）等高并行、弱耦合、以只读信息收集为主的场景中，Lead Agent 负责全局规划与综合，并行派生多个处于独立上下文窗口的 Subagent 分头检索不同子维度；每个 Subagent 在内部消化数万 Token 原始文档噪声后，仅向 Lead Agent 返回高密度提炼结论与出处。其本质是将多智能体用作**并行上下文压缩器**，以可控 Token 增幅换取显著的召回广度跃升。

#### 四大主流 Multi-Agent 拓扑对比与选型指南

| 拓扑模式 | 控制与通信方式 | 核心优势 | 典型陷阱 | 适用场景 |
| :--- | :--- | :--- | :--- | :--- |
| Supervisor（主管编排式） | 中央主管 Agent 统筹路由与汇总，向下属专职 Agent 分发指令并回收结果 | 控制流清晰、审计简单、易于集中做权限与预算管控 | 主管成为单点延迟与上下文瓶颈；过度嵌套会导致信息逐层失真 | 客服分诊、企业多部门知识聚合、需要统一口径汇总的复合问答 |
| Handoff（接力交接式，如 OpenAI Agents SDK） | 当前 Agent 通过显式 Handoff 工具将对话控制权与必要上下文移交给下一个专职 Agent | 交互流畅、各专家只需加载局部 Prompt 与工具集，避免超级提示词膨胀 | 交接时上下文摘要丢失引发用户重复说明；可能出现 A → B → A 乒乓转交 | 明确分阶段的业务办理流程、多角色售前售后流转 |
| Subagent-as-a-Tool（工具化隔离委派） | 主 Agent 保持唯一对话主线，将重噪声子任务封装为子 Agent 工具同步或并行调用 | 兼顾单线程决策一致性与上下文窗口隔离，工程复杂度最低、最易落地 | 需清晰界定传给子 Agent 的最小上下文包，否则子 Agent 缺乏背景理解 | 知识库深度检索子任务、长文档跨库对比、代码库探索（**DevKnowledge 首推模式**） |
| Swarm / Shared Blackboard（去中心化协同/共享黑板） | 多个平等 Agent 通过共享消息板或状态黑板异步协作、认领任务与互相校验 | 支持长时间异步并行开发、角色解耦（如作者-验证者分离）、容错灵活 | 协调开销高、可能出现死锁、空转或重复认领，必须配独立监控与清晰文件边界 | 大型软件工程并行研发、多专家并行研究与交叉审校 |

---

## 2. Agent Harness Engineering（核心前沿）

### 2.1 Harness 的定义、职责边界与二维控制矩阵

2026 年初，OpenAI（Ryan Lopopolo《Harness engineering: leveraging Codex in an agent-first world》）、Anthropic（《Effective harnesses for long-running agents》与《Harness design for long-running application development》）、Thoughtworks / Martin Fowler（Birgitta Böckeler《Harness engineering for coding agent users》）以及 LangChain Deep Agents 共同将 **Harness Engineering** 推向舞台中央。

如果说大模型是动力强劲的引擎，Harness 就是缰绳、底盘、仪表盘与安全护栏；在操作系统隐喻中（Phil Schmid 总结）：**Model = CPU，Context Window = RAM，Agent Harness = Operating System**。Harness 涵盖围绕 LLM 推理循环之外的一切软件工程组件，承担五大核心职责：

1. **上下文调度（Context Orchestration）**：动态决定每轮推理塞进窗口什么信息、何时压缩卸载、如何保活 KV Cache。
2. **环境与工具封装（Tooling & ACI）**：将外部系统包装为 LLM 易理解、难误用、出错可自愈的交互接口。
3. **长程状态与持久化（State & Durable Execution）**：跨轮次、跨会话、跨宕机保存执行进度与检查点。
4. **验证传感与安全护栏（Sensors, Verification & Guardrails）**：提供确定性与语义级反馈闭环、沙箱隔离与人机审批。
5. **可观测与熵减维护（Observability & Entropy Control）**：记录完整轨迹、监控成本与错误率，并定期清理过期文档、记忆与配置腐化。

Thoughtworks 首席工程师 Birgitta Böckeler 总结的 **Harness 二维控制矩阵** 为工程落地提供了极清晰的建设抓手：

| 控制维度 | Computational（确定性计算型，CPU 毫秒级执行，零幻觉） | Inferential（语义推理型，LLM/小模型执行，处理模糊语义） |
| :--- | :--- | :--- |
| Feedforward（前馈引导 Guides）：事前约束，提升一次做对概率 | 强类型 JSON Schema、工具参数枚举与正则约束、只读权限声明、静态规则模板 | System Prompt 指令架构、AGENTS.md 仓库地图、SKILL.md 按需操作手册、Few-shot 工具调用范例 |
| Feedback（反馈传感 Sensors）：事后检测，驱动自主纠偏 | 编译器与类型检查（tsc/javac）、单元测试、自定义架构 Linter、引用 ID 真实性核验、Schema 校验 | LLM-as-a-Judge 忠实度审查、语义 Diff 评审、Evaluator Agent 验收测试 |

一条性价比极高的 Harness 技巧是 **Machine-Readable Feedback（面向 LLM 的正向纠偏反馈）**：将确定性传感器的原始报错特意改写为「违反了哪条规则 + 期望格式是什么 + 推荐如何修改」的结构化说明，使模型无需盲猜即可在下一轮精准自愈。

### 2.2 Context Engineering（上下文工程四大核心战术）

Anthropic 将 Context Engineering 定义为「回答一个系统级问题：在推理时刻，怎样的 Token 集合与结构编排最有可能引导模型产出期望行为」。上下文窗口不是无限廉价的垃圾桶，而是稀缺的**注意力预算（Attention Budget）**——随着上下文拉长、无关噪声堆积，模型会出现 **Context Rot（上下文腐化）**，表现为指令遵循精度下降与关键细节召回退化。

#### 战术一：KV Cache / Prompt Caching 友好设计

Manus 在生产总结中披露，多步 Agent 的输入与输出 Token 比例高达约 100:1；主流推理服务商对前缀缓存命中 Token 通常提供 50%-90% 的价格折扣并显著压低首字延迟（TTFT）。**KV Cache 命中率直接决定了生产 Agent 的成本与响应生命线**。工程硬规则如下：

- **前缀绝对稳定**：严禁在 System Prompt 顶部注入精确到秒的当前时间、随机 Request ID 或每轮变化的动态状态；如必须注入日期，应粗粒度到天，或把动态时间放到最新一条 User Message 末尾。
- **严格 Append-Only 与确定性序列化**：历史消息序列只追加、不中途篡改前序内容；JSON 序列化固定 Key 排序，确保相邻两轮的前缀字节级完全一致。
- **工具定义保持静态稳定**：在运行循环中途动态增删 Tool Schema 会瞬间击穿整段前缀缓存。生产实践应保持工具声明稳定，必要时在采样层或执行层控制可用子集；若工具库极其庞大（数十至上百个），则通过静态的 Tool Search Tool 实现按需延迟发现，而非每步重写工具列表。

#### 战术二：可逆外部化卸载（Offloading）、摘要压缩（Compaction）与注意力调控

面对超长工具输出与多轮积累，需区分两种截然不同的减负手段：

- **可逆外部化卸载（Context Offloading）**：将大体积原始载荷（长文档全文、完整数据库查询表、大段日志）落盘到外部文件系统、对象存储或数据库，上下文中仅保留「紧凑摘要 + 可回查句柄（文件路径 / chunk_id / artifact_id）」，模型需要细节时按句柄精准读取。
- **不可逆摘要压缩（Compaction / Summarization）**：当上下文接近预算水位（例如窗口上限的 60%-75%）时，将较早的中间探索轨迹折叠为结构化状态摘要（保留用户核心目标、已验证事实与出处、已做决策、待解决障碍、产物引用），丢弃冗余过程细节；同时对早期冗长工具返回执行 Observation Masking（仅保留动作和短结果占位符）。
- **Manus 两条反直觉的注意力调控法则**：
  1. **Keep the Wrong Stuff In（保留失败动作与报错信息）**：不要出于洁癖把工具报错或失败尝试从上下文中抹掉。看到自己的错误堆栈会隐式更新模型对当前环境的先验信念，防止它下一轮再次踩进同一个坑。
  2. **Recitation（显式目标复述）**：在长程循环中，定期将结构化进度清单（如任务状态块）更新并推至上下文尾部，利用 Transformer 对最近位置的强注意力抵抗目标漂移。

#### 战术三：Progressive Disclosure（渐进式披露）与 Skills 按需加载

把所有业务规则、操作手册和几十个工具说明一次性塞进 System Prompt，既烧钱又会稀释核心指令权重。以 Agent Skills（agentskills.io）为代表的现代规范采用**三级渐进式披露**：

- **Tier 1 Discovery（常驻元数据层）**：启动时仅加载每个 Skill 的 name 与简短 description（单条约数十 Token），让模型知道有哪些专长可用。
- **Tier 2 Activation（正文按需激活层）**：仅当当前任务语义命中某 Skill 描述时，才按需读取对应 SKILL.md 完整工作流与约束规范。
- **Tier 3 Execution（资源与脚本按需加载层）**：执行过程中按指令引用再读取附属参考文档、模板或运行本地辅助脚本。

#### 战术四：Subagent 上下文隔离（Context Isolation）

对高噪声、强探索型子任务（例如遍历 20 篇文档定位配置冲突、多轮试错排查某个编译错误），不要在主对话上下文中直接铺开全部中间搜索结果。应派生独立上下文窗口的 Subagent 专注消化脏数据，仅向主 Agent 返回结构化摘要与证据引用，维持主线程上下文的高信噪比。

### 2.3 Tool Engineering（ACI 与 Tool Calling 2.0）

#### Agent-Computer Interface（ACI）思维转变

源自普林斯顿 SWE-agent（arXiv:2405.15793）与 Anthropic《Writing Effective Tools for Agents》的核心洞察：**传统 API 是确定性程序间的契约，而 Agent 工具是确定性系统与非确定性推理引擎之间的交互界面（ACI）**。直接把后端 Swagger / REST 接口 1:1 透传给 LLM 是最常见的反模式。

#### 高效工具设计五原则

1. **少而精、面向任务聚合（Task-Shaped）**：把高频连用的多步底层接口封装为一个高语义工具（例如提供 search_knowledge_with_context，而非逼模型先后调用 list_spaces → search_ids → fetch_chunk_metadata → fetch_chunk_body）。
2. **清晰命名空间（Namespacing）**：使用语义前缀划清边界（如 kb_search、wiki_read_page、wiki_search_graph、demo_validate_code），防止相似工具间互相抢单。
3. **Token 效率与可分页**：所有检索或列表工具必须内置默认 limit、字段裁剪、单条最大长度截断及翻页游标，避免一次查询吐出数万 Token 直接撑爆窗口。
4. **Onboarding 级文档与调用范例**：工具 description 应像给新入职工程师写的上手指南，写清「适用场景」「不适用场景（防止误调）」「参数格式与单位约定」，并配合 Tool Use Examples 给出真实可选参数组合范例。
5. **可自愈的结构化错误反馈**：工具失败绝不能只返回 HTTP 500 或笼统的 Invalid Argument，必须返回对模型友好的纠偏指引，明确指出缺失字段、合法枚举值或建议改用哪个工具重试。

#### Tool Calling 2.0：迈向大规模工具生态的三大突破

Anthropic 在《Advanced Tool Use》与《Code Execution with MCP》中系统总结了突破大规模工具调用瓶颈的新一代模式：

- **Tool Search Tool（延迟检索加载）**：工具库仅将轻量搜索器暴露在常驻上下文，模型遇到具体需求时先搜索匹配的工具定义再按需加载，在多 MCP 接入场景下可削减约 85% 的工具定义基准 Token 开销。
- **Programmatic Tool Calling（PTC / Code Execution with MCP）**：传统工具调用要求「模型输出 JSON → 宿主机执行 → 全量结果回传模型 → 模型再推理下一步」，遇到循环批处理（如遍历 30 篇文档提取字段再汇总）会产生高延迟与巨量 Token 浪费。PTC 允许模型在安全沙箱中编写简短编排脚本，脚本内直接循环调用 MCP 工具并完成本地过滤、聚合与去重，仅把最终精炼结果返回给模型上下文。
- **Structured Outputs 与 Constrained Decoding**：生产级工具入参与结构化返回应全面启用基于 JSON Schema 的受限解码（厂商原生 Strict Mode 或自部署推理引擎集成的 XGrammar / Outlines），在采样阶段通过状态机屏蔽非法 Token，从根源消灭 JSON 语法破损与字段类型漂移。

**DevKnowledge 现状映射与协议纠偏**：当前 OpenAiCompatibleAdapter 从未解析 tool_calls 中的 tool_call_id，ReActAgent 用伪造的 assistant + user 文本消息回灌工具结果且会引发连续 assistant 消息冲突，工具列表为空时仍发送空数组 tools: [] 导致部分兼容端点直接报 400；WikiLlmService 依赖脆弱正则 repairJson 修补 JSON，甚至会把链接中的 https:// 截断。升级 Harness 时，第一步即应切换为标准 OpenAI assistant.tool_calls + role=tool 协议、仅在工具非空时传 tools 字段，并为路由与 Wiki/Skills 结构化抽取启用原生 Structured Outputs。

### 2.4 长时运行状态管理：Checkpointing 与 Durable Execution

#### 解决跨会话失忆：Anthropic 双阶段 Harness 模式

当任务持续数十分钟甚至跨越多轮会话时，单上下文窗口终将耗尽，模型还会表现出「上下文焦虑（Context Anxiety，接近上限时草率收尾）」。Anthropic 提出的生产解法是**角色分离 + 外部化持久化状态**：

- **Initializer Agent（初始化规划者）**：首轮一次性运行，建立工作区脚手架、版本基线与结构化任务清单（包含每项子任务的验收标准与通过状态布尔值），确保目标可客观核验。
- **Executor / Coding Agent（增量执行者）**：每次以干净上下文启动，遵循固定循环：① 读取磁盘外部状态（版本历史、进度日志与剩余未完成任务列表）；② 严格只认领**单个未完成子任务**避免摊子铺太大；③ 实施改动并运行端到端验证；④ 提交干净快照并更新进度文件后退出。

#### Checkpointing vs True Durable Execution

| 维度 | 状态检查点 Checkpointing（如 LangGraph PostgresSaver） | 真正持久执行 Durable Execution（如 Temporal、Restate、Cloudflare Workflows） |
| :--- | :--- | :--- |
| 核心机制 | 在状态机每个 Super-step 边界将状态对象序列化写入数据库（按 thread_id / checkpoint_id 索引） | 以确定性事件日志记录每一步外部副作用与执行点，依托引擎级调度实现崩溃重放与断点续跑 |
| 崩溃恢复 | 需业务层外部监控发现进程挂掉后，人工或调度器重新加载 Checkpoint 并拉起 | 进程或容器崩溃、发版重启后自动接管并精确从中断步骤继续，不重复执行已完成步骤 |
| 长时 HITL 挂起 | 通过中断标记暂停并保存快照，外层 API 维护待审批队列与回调唤醒 | 原生支持挂起数小时乃至数天等待人工审批或 Webhook 回调，休眠期近乎零计算资源占用 |
| 适用规模与落地建议 | 中小规模或单服务起步最快，DevKnowledge 可直接在 PostgreSQL 建表实现轻量版 | 企业级多步事务、跨外部系统长时编排、高可靠异步后台 Agent 的工业标准 |

**DevKnowledge 轻量持久化落地参考**：在当前 Spring Boot WebFlux + PostgreSQL 架构下，无需一开始引入重型编排集群；为避免与既有 Phase 6 对话化规划并行维护两套会话表，统一采用融合升级后的 demo_sessions（统一会话/Thread 主表，承载 status、retrieval_source、latest_checkpoint_id，由 Flyway V25 落地）+ agent_checkpoints（外键关联 demo_sessions.id，记录 step_index、node_type、messages_json、pending_approval_json、idempotency_key、token_usage_json，由 Flyway V27 演进），即可一次性支撑多轮连续对话、SSE 断线恢复、半程追溯以及 HITL 人工审批挂起（完整 V23-V27 数据模型蓝图与演进路线参见 [《技术栈扩充方案与可执行 TODO 路线图》](04-tech-stack-and-roadmap.md)）。

### 2.5 验证闭环、分层护栏、HITL 审批与四层沙箱隔离

#### 1. Verification Loop（验证闭环）与能力/稳定性双维指标

没有验证闭环的 Agent 只是概率生成器。不同任务类型需配套对应的确定性传感器：

- **代码 / Demo 生成场景**：语法 AST 解析 + TypeScript/Java 编译校验 + 浏览器沙箱运行无报错断言 + 关键渲染与接口测试。
- **知识检索与问答场景**：引用 ID 存在性核验（核查回答引用的 chunk_id 或 wiki 页面是否真在本次召回集合中）、实体与数字回溯比对、Structured Output Schema 校验。
- **双维可靠性指标（Anthropic《Demystifying Evals for AI Agents》核心区分）**：
  - **pass@k**：同一任务独立运行 k 次，至少成功 1 次的概率——衡量模型的**能力上限**（适合探索型任务）。
  - **pass^k**：同一任务独立运行 k 次，**连续 k 次全部成功**的概率——衡量面向终端用户的**生产稳定性**。单次成功率 80% 的 Agent 在连续 5 次交付中的 pass^5 仅剩 32.8%（0.8 的 5 次方），这正是生产系统必须用 Harness 确定性校验把单步可靠性推向极限的数学原因（完整评估计算参见 [《RAG 进阶架构与从 0 到 1 评估体系实操指南》](02-rag-and-eval-system.md)）。

#### 2. 分层安全护栏（Layered Guardrails）

- **第一层：确定性代码护栏（< 5ms）**：输入长度与频次限制、PII 与 API Key 正则脱敏、工具参数白名单与路径穿越校验、单 Run 步数与 Token 硬上限熔断。
- **第二层：轻量模型护栏（10-50ms）**：Embedding 语义安全路由、轻量分类器检测越狱、提示词注入与离题请求，阻断恶意流量进入主模型。
- **第三层：语义审校护栏（按需或异步）**：针对高风险输出（对外发送、代码写入、敏感问答）启用独立评审模型做忠实度与策略合规复核。

#### 3. HITL（Human-in-the-Loop）风险分级审批

按动作后果的可逆性划分三档自主权，避免陷入「全自动失控」或「每步都弹窗打扰」的极端：

- **Tier A（只读与无副作用操作）**：知识库检索、Wiki 读取、只读代码分析 → 全自动静默执行。
- **Tier B（可逆本地写操作）**：生成草稿、创建 Wiki 建议页面、更新个人偏好 → 自动执行并附带清晰 Diff 展示与一键撤销。
- **Tier C（不可逆或高权限外发操作）**：删除知识库文档、覆盖核心规则、执行未知命令、调用外部 MCP 写 API → 强制触发 Interrupt 断点，向前端展示拟执行动作原始参数与风险提示，用户显式确认后携带审批令牌继续执行。

#### 4. 四层 Sandbox 执行隔离架构对比

| 隔离层级 | 代表技术与平台 | 隔离边界 | 启动延迟 | 典型适用场景 |
| :--- | :--- | :--- | :--- | :--- |
| 硬件虚拟化 MicroVM | Firecracker（E2B、Vercel Sandbox、AWS Nitro） | 独立 Guest Kernel + KVM 硬件边界，内核逃逸无法穿透宿主机 | 中等（快照恢复约 150-700ms） | 多租户 SaaS 云端代码执行、需完整 Linux 工具链的自主 Coding Agent |
| 用户态内核容器 | gVisor（Modal、Google GKE Agent Sandbox） | 用户态 Sentry 内核拦截系统调用，不直接暴露宿主机内核 | 快至中等 | 无嵌套 KVM 的云原生 K8s 集群、需要 GPU 透传的数据或 AI 计算任务 |
| OS 原生轻沙箱 | Linux bubblewrap / macOS seatbelt（Anthropic sandbox-runtime srt） | 进程命名空间 + 严格目录读写隔离 + Unix Socket 网络白名单代理 | 极快（近零启动开销） | 本地开发工具或单机受限 CLI 子进程隔离 |
| 浏览器端轻沙箱 | Sandpack / WebContainer / 隔离 iframe（Strict CSP + sandbox 属性） | 浏览器进程与源隔离，零服务端 RCE 风险 | 毫秒至秒级 | **DevKnowledge React/前端 Demo 实时运行与代码验证首选**（首选零 COOP/COEP 副作用的 Sandpack，Java 编译校验走后端隔离容器） |

---

## 3. 意图识别、多级路由漏斗与查询理解

### 3.1 为什么不能把所有路由都扔给主大模型？

早期原型常把所有工具和提示词堆给一个旗舰模型，让它自己判断“要不要查库、查哪个库、还是直接聊天”。在生产环境下，这种粗放设计会迅速暴露四大短板：

1. **首字延迟劣化**：哪怕用户只是打招呼、问常识或输入精确报错码，也必须等待旗舰模型完整推理一轮再决定动作，首字响应轻易飙升到 1.5-4 秒。
2. **无效成本与检索污染**：闲聊或通用语法问题被误触发 RAG，既白烧 Embedding 与精排算力，又会把不相关文档塞进上下文诱发幻觉。
3. **长尾指令冲突**：当平台同时承载知识搜索、RAG、Wiki、Skills 与 Demo 生成五大能力时，单一超级 System Prompt 很难同时维护精准的触发边界。
4. **安全防线滞后**：把越权或注入请求直接送入具备工具调用权限的主 Agent，本身就违背纵深防御原则。

### 3.2 四级渐进式意图识别与路由漏斗

2025-2026 生产级知识平台普遍采用**多级漏斗路由架构（Multi-Tier Routing Funnel）**：用成本与延迟极低的确定性层和轻量语义层过滤掉 70%-85% 的清晰请求，仅把高歧义、多意图、强上下文依赖的复杂请求升级给 LLM 结构化路由。

```text
                             [ 用户输入 + 会话上下文 ]
                                        │
                                        ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ L0 确定性规则与安全前置层（< 1ms，零模型成本）                          │
│ • 显式 Slash 命令 / UI 模式开关（如 @wiki、/demo、指定知识库空间）      │
│ • 精确模式匹配（报错码、URL、文件路径、固定 ID）                        │
│ • 基础安全与限流拦截（超长截断、明确黑名单、频控熔断）                  │
└───────────────────────────────────────┬─────────────────────────────────┘
                                        │ 未直接命中
                                        ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ L1 Embedding 语义路由层（5-30ms，极低成本，如 Semantic Router 模式）    │
│ • 计算 Query 向量与各 Route 典型 Utterances 簇的余弦相似度              │
│ • 含安全拒答路由（Off-topic / 注入特征簇）优先拦截                      │
│ • 置信度 >= tau_high 且 Top1-Top2 间隔足够大 → 直接分派下游通道         │
└───────────────────────────────────────┬─────────────────────────────────┘
                                        │ 落入灰区 / 多路接近 / 长尾表达
                                        ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ L2 轻量小模型分类层（15-80ms，本地或低成本部署，可选按规模引入）        │
│ • ModernBERT（原生 8k 上下文）/ DeBERTa / SetFit 少样本多标签分类器     │
│ • 识别单句多意图（Multi-Label）并输出校准后概率分布与熵值               │
│ • 高置信单/多标签 → 直接分派；高熵/含复杂指代 → 升级 L3                 │
└───────────────────────────────────────┬─────────────────────────────────┘
                                        │ 复杂追问 / 槽位抽取 / 歧义待解
                                        ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ L3 轻量 LLM 结构化路由与查询理解层（200-700ms，Fast Model + JSON Schema）│
│ • 指代消解与上下文补全（Query Rewriting）                               │
│ • 多意图拆解（Query Decomposition）与结构化槽位抽取（Metadata Filters） │
│ • 歧义检测（requires_clarification）→ 触发主动反问或派发多路执行计划    │
└─────────────────────────────────────────────────────────────────────────┘
```

#### 各层级关键工程细节与选型建议

| 漏斗层级 | 核心技术方案 | 典型延迟 | 相对成本 | 核心优势与冷启动策略 |
| :--- | :--- | :--- | :--- | :--- |
| L0 规则层 | 正则、Trie/关键词、UI 上下文显式标志 | < 1 ms | 0 | 100% 确定性；优先给高频显式意图提供快车道 |
| L1 语义路由层 | Aurelio Labs Semantic Router 思想；在 Java 栈可直接复用现有 Embedding 模型 + 内存向量索引或 pgvector 预置 Route 样本库 | 5-30 ms | 极低 | 无需训练模型，每条路由仅需 10-30 句典型正负样本（Utterances）即可上线；务必同时配置动态阈值调优（score_threshold）与 Top1-Top2 Margin 判定 |
| L2 轻量分类层 | ModernBERT + SetFit（少样本对比学习微调，每类 8-64 条样本即可达到高准确率）或微调 0.5B-3B SLM | 15-80 ms | 很低 | 原生支持多标签意图识别（一句话同时包含两个需求）与更精准的边界切分，适合线上积累数百条真实标注样本后演进引入 |
| L3 LLM 结构化路由 | 快速小档位 LLM（如 Flash / Mini / Qwen-Turbo 级）+ Strict JSON Schema Constrained Decoding | 200-700 ms | 低至中 | 唯一具备深层语用理解、跨轮指代消解、复杂多跳拆解与自然语言澄清生成能力的层级 |

### 3.3 多意图拆解、主动歧义澄清与查询改写

路由不是只输出一个静态枚举标签，而是要完成**从「口语化原始输入」到「可执行检索与执行计划」的语义翻译**：

1. **指代消解与上下文独立化（Conversational Query Rewriting）**：在多轮对话中，用户说“它和上面那个方案的线程模型区别是什么”，若直接拿原句检索必然失败。L3 路由层必须结合最近 2-4 轮对话历史，将模糊指代改写为自包含的完整检索查询，并保留代码符号与版本号。
2. **多意图拆解（Multi-Intent Decomposition）**：当输入包含多个并列或因果子目标（例如“查一下知识库里 WebFlux 异步阻塞的最佳实践，再对照 Wiki 里的数据库规范帮我写一个 Demo”），路由层输出结构化子任务数组，标明每个子任务的路由通道与依赖关系——无依赖子任务并发执行，依赖项串联汇合。
3. **主动歧义澄清（Active Disambiguation）**：当分类概率分布熵过高（Top-1 与 Top-2 分差小于阈值）或关键必填槽位缺失（例如用户只问“帮我改下登录报错”，既没提模块也没贴日志）时，不要盲猜硬答。由 L3 结构化输出 requires_clarification=true 及 2-3 个高信息增益选项，前端渲染为可点击确认芯片，一轮交互即锁定精确方向。
4. **面向混合检索的查询增强（Query Transformation）**：
   - **Self-Querying（结构化元数据抽取）**：自动从自然语言中抽出过滤条件（如技术栈标签、文档空间、时间范围），转化为 PostgreSQL SQL WHERE 条件，大幅收窄检索噪声；若过滤后召回不足则自动降级去掉过滤条件重试。
   - **Step-Back Prompting**：针对过于具体或偏门的排错问题，同步生成一条上位原理性子查询，补足背景知识。
   - **HyDE（假设性文档嵌入，谨慎使用）**：当用户口语提问与技术文档专业措辞存在严重词汇鸿沟时，生成一段假设性答案文本仅送入向量通道召回；但对**专有名词、内部代码标识、版本号类查询严禁使用 HyDE**，以免大模型编造假方法名拉偏检索。

### 3.4 面向 DevKnowledge 的 6 路动态路由设计

当前 DevKnowledge 五大业务模块（知识搜索、知识库 RAG、Wiki 图谱、Skills、Demo 生成）相互割裂，DemoPage 的 Wiki 模式甚至未在后端接通。借助统一路由网关，建议设计 **6 路动态路由目标**，遵循**「确定单路快走、复合意图多路并行融合」**原则（避免一刀切错杀召回）：

| 路由目标 | 典型用户查询特征 | 下游执行链路 | 关键工程策略 |
| :--- | :--- | :--- | :--- |
| kb_rag（知识库混合检索） | 询问具体技术细节、配置项、排查步骤、文档内代码片段 | 混合检索（BM25 + pgvector + Metadata Filter）→ RRF → Reranker → 父块上下文组装与带引用生成 | 低召回分时自动触发 Query Rewriting 二次检索或提示知识库未收录 |
| wiki_graph（Wiki 知识图谱导航） | 询问架构全景、概念间关联、跨文档演进脉络、主题综述 | 改造后的 Wiki 混合检索 + 1-hop 关系邻居遍历 + 跨页综合摘要 | 与 kb_rag 可并行触发：Wiki 供全局骨架，KB 供细粒度段落与代码证据 |
| exact_search（精准全文/符号检索） | 输入精确错误码、异常类名、SQL 表名、API 路径、配置 Key | PostgreSQL 精准词法/前缀/正则过滤检索（绕过模糊语义漂移） | 优先级高于纯向量检索，避免 Embedding 把 401 与 403 混为一谈 |
| agent_demo_tool（Agentic 工具/Demo 生成） | 要求生成可运行示例、对比验证代码、调用外部 MCP 工具或执行 Skill 工作流 | 进入受控 Harness 循环（Skills 按需加载 → 检索参考规范 → 代码生成 → 沙箱编译校验闭环） | 强制接入验证传感器与 Token/步数预算，按需触发 HITL |
| direct_llm（直接轻量回答） | 通用语言语法解释、文本翻译润色、纯概念入门、常规对话 | 跳过全部检索，直接由轻量或标准模型流式回复 | 显著降低平均延迟与检索负载，同时明确提示未参考私有知识库 |
| clarify_or_refuse（澄清/拒答/安全拦截） | 极度模糊输入、越权指令、疑似提示词注入、完全超纲需求 | 返回结构化澄清选项或安全标准拒答模板 | 零工具权限暴露，记录审计日志供后续策略迭代 |

#### L3 结构化路由输出 Schema 参考（可直接映射为 Java 强类型 Record/DTO）

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "DevKnowledgeRoutePlan",
  "type": "object",
  "additionalProperties": false,
  "required": ["primary_route", "confidence", "requires_clarification", "sub_queries"],
  "properties": {
    "primary_route": {
      "type": "string",
      "enum": ["kb_rag", "wiki_graph", "exact_search", "agent_demo_tool", "direct_llm", "clarify_or_refuse"]
    },
    "secondary_routes": {
      "type": "array",
      "items": {
        "type": "string",
        "enum": ["kb_rag", "wiki_graph", "exact_search", "agent_demo_tool"]
      }
    },
    "confidence": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
    "requires_clarification": { "type": "boolean" },
    "clarification_options": {
      "type": "array",
      "maxItems": 3,
      "items": { "type": "string" }
    },
    "rewritten_query": { "type": "string" },
    "metadata_filters": {
      "type": "object",
      "properties": {
        "kb_space": { "type": ["string", "null"] },
        "tech_stack": { "type": "array", "items": { "type": "string" } },
        "time_range_days": { "type": ["integer", "null"] }
      }
    },
    "sub_queries": {
      "type": "array",
      "maxItems": 4,
      "items": {
        "type": "object",
        "required": ["query", "target_route"],
        "properties": {
          "query": { "type": "string" },
          "target_route": {
            "type": "string",
            "enum": ["kb_rag", "wiki_graph", "exact_search", "agent_demo_tool"]
          }
        }
      }
    }
  }
}
```

---

## 4. 四层记忆与状态体系

### 4.1 为什么「静态 RAG ≠ Agent 记忆」与 CoALA 四层框架

传统 RAG 处理的是**静态、只读、面向所有用户一致的客观文档语料**；而生产级 Agent 在跨会话长期协作中，需要记住“我是谁、我常用的技术栈和代码风格是什么、上次类似故障是怎么修好的、哪些工作流规范被团队验证最有效、以及哪些旧事实已经过期失效”。

普林斯顿团队提出的 **CoALA（Cognitive Architectures for Language Agents，arXiv:2309.02427）** 已成为 2025-2026 所有主流记忆框架共同映射的认知蓝图，将 Agent 记忆划分为四个正交层次：

| 记忆类型 | 认知定义 | 存储载体与生命周期 | 读写时机 | DevKnowledge 对应资产与落点 |
| :--- | :--- | :--- | :--- | :--- |
| Working Memory（工作记忆） | 当前任务推理窗口内的活跃信息：系统骨架、当前对话、计划清单、实时工具观测 | LLM 上下文窗口 + PostgreSQL Checkpoint 快照；单次 Run / 会话级 | 实时同步读写（受严格 Token 预算与 KV 缓存约束） | 当前对话上下文、实时计划进度块、本次召回并精炼后的证据片段 |
| Episodic Memory（情景记忆） | 带有时间线与成败结果的过往具体经历与任务轨迹（“上次遇到类似问题做了什么、为何成功或失败”） | PostgreSQL 结构化轨迹表 + pgvector 经验索引；跨会话长期留存 | 异步提炼（任务结束或后台 Sleep-Time 抽取复盘）；相似任务开始前按需 Few-shot 检索 | 历史高分 Demo 轨迹、成功问答范例、排障失败教训库（防重复踩坑） |
| Semantic Memory（语义记忆） | 剥离具体对话场景的抽象事实、实体关系与长期用户或项目画像（“用户偏好 Java 17 WebFlux、回答先给结论”） | 关系表 + 向量索引 / 时序知识图谱；长期演化、支持版本与失效标记 | 后台异步抽取与冲突合并（ADD / UPDATE / INVALIDATE）；对话启动或相关话题时按需注入 | 用户画像与代码风格偏好、项目技术栈上下文、Wiki 实体知识图谱 |
| Procedural Memory（程序性记忆） | 关于“如何把事情做对”的可执行行为规范、操作手册、工具使用技巧与路由规则 | Git 版本化 Markdown 或数据库配置（AGENTS.md、SKILL.md、Prompt 模板、校验规则）；组织级沉淀 | 由开发者审校更新，或由后台反思流水线提议、经人工或评测验收后固化发布 | **DevKnowledge Skills 模块（对齐 SKILL.md）**、Prompt 模板、自定义校验器与路由规则库 |

### 4.2 前沿记忆框架与关键研究对比（2025-2026）

1. **Mem0（arXiv:2504.19413，《Building Production-Ready AI Agents with Scalable Long-Term Memory》）**：
   - 定位为可插拔轻量记忆中间件，采用两阶段流水线：Extraction（从对话与近期摘要抽取候选原子事实）→ Update（检索 Top-K 既有相关记忆，由 LLM 判断执行 ADD / UPDATE / DELETE / NOOP，解决事实重复与冲突）；图增强版本 Mem0g 额外建模实体关系。
   - 量化价值：在 LOCOMO 长程对话记忆基准上，相较全量上下文基线实现了约 90%+ 的 Token 成本削减与显著 p95 延迟下降。
2. **Letta（原 MemGPT）与 Sleep-Time Compute（arXiv:2504.13171）**：
   - 借鉴操作系统分级存储，将记忆拆分为常驻上下文的 Core Memory（类比 RAM，分模块可由 Agent 通过工具自主读写）、可按时间或关键词检索的 Recall Memory（对话归档）以及向量化的 Archival Memory（类比硬盘）。
   - **2025 关键范式创新——Sleep-Time Compute（睡眠期计算）**：由 Letta 与 UC Berkeley 联合提出，核心思想是不把所有记忆整合与推理压力都堆在用户等待响应的在线推理期（Test-Time），而是利用空闲后台时段离线反思历史上下文、聚类归并、消解矛盾、预判高频问题并重写优化记忆表示，从而将在线延迟与成本摊销至离线批处理。
3. **Zep 与 Graphiti（arXiv:2501.13956，《Zep: A Temporal Knowledge Graph Architecture for Agent Memory》）**：
   - 开源时序知识图谱引擎 Graphiti 将非结构化对话与结构化业务数据统一融合为实体与**双时间轴关系边（Bi-Temporal Model）**——同时记录「事实在现实世界的生效与失效时间（valid_at / invalid_at）」与「系统获知或覆盖该事实的时间（created_at / expired_at）」。
   - 当技术架构或依赖版本演进（例如某 API 废弃或框架迁移）时，不直接物理覆盖旧事实，而是标记旧边失效并写入新边，使 Agent 既能准确回答当前状态，也能进行准确的历史时间线推理。
4. **LangMem（LangChain 生态）**：
   - 深度集成跨线程 Store，显式支持将反馈自动转化为 Semantic（用户事实）、Episodic（成功范例）与 Procedural（自动优化系统指令草稿）三类长期记忆，支持在线 Hot-Path 写入与后台异步整理两种模式。

### 4.3 记忆工程的五大生产守则

1. **读写分离，绝不在在线主链路做重度记忆提炼**：在线仅做快速读取与轻量显式写入（如用户明确说“以后请记住...”），复杂的事实抽取、冲突合并与情景复盘一律走后台异步任务（Sleep-Time 模式），确保零首字延迟负担。
2. **严格多租户与作用域隔离**：每条记忆必须强绑定 tenant_id / user_id / workspace_id / project_id，查询强制带作用域过滤，严防跨用户记忆串扰泄漏。
3. **防御记忆投毒（OWASP ASI06）**：严禁将来自外部不可信网页、第三方文档或未经校验工具输出的内容直接固化为高权重长期记忆或 Procedural 规则；写入长期记忆需记录 provenance（来源、时间、置信度）并支持按来源批量回滚。
4. **遗忘机制与时效衰减**：检索排序应综合「语义相似度 × 时间衰减因子 × 访问频次或重要性评分」，对低价值碎片记忆定期归档压缩，避免记忆库膨胀为新的噪声源。
5. **用户可见、可控、可纠偏**：在设置页或侧边栏透明展示当前生效的核心语义记忆（如个人偏好卡片），允许用户一键修改或删除，既提升信任感，又获得高质量人工校准信号。

---

## 5. 前沿开放协议与工程规范

2025 年底至 2026 年，Linux Foundation 成立 **Agentic AI Foundation（AAIF）**，将 Anthropic、Google、OpenAI、Block 等多方贡献的关键协议纳入厂商中立的开放治理体系。现代生产级 Agent 栈由此清晰分化为**三层正交交互协议 + 一套可观测语义规范 + 两套代码与能力声明规范**。

### 5.1 三层 Agent 交互协议栈全景对比

```text
                ┌──────────────────────────────┐
                │   终端用户 / 前端应用 (React) │
                └──────────────┬───────────────┘
                               │  AG-UI（事件流、状态增量同步、生成式 UI、HITL）
                               ▼
┌────────────────────┐   A2A   ┌──────────────────────────────┐
│  外部/同伴自治 Agent ├────────►│  主 Agent Harness 运行时      │
│  (跨框架/跨厂商委派) │◄────────┤  (Spring Boot WebFlux 后端)   │
└────────────────────┘         └──────────────┬───────────────┘
                                              │  MCP（标准化连接工具、数据源与提示词）
                                              ▼
                               ┌──────────────────────────────┐
                               │ 工具 / 知识库 / Wiki / 数据库  │
                               └──────────────────────────────┘
```

| 协议 | 定位与连接方向 | 治理与官方站点 | 核心抽象与传输机制 | 2025-2026 关键演进 |
| :--- | :--- | :--- | :--- | :--- |
| MCP（Model Context Protocol） | 垂直协议：Agent ↔ 工具 / 数据源 / 内部 API | Anthropic 发起，已捐赠 Linux Foundation AAIF（modelcontextprotocol.io） | Tools（模型控动作）、Resources（应用控只读数据）、Prompts（用户模板）、Sampling、Roots、Elicitation（Form/URL 模式反问） | 1) 传输层从旧双端点 HTTP+SSE 升级为 Streamable HTTP，原生支持云原生水平扩展；2) 安全对齐 OAuth 2.1（RFC 8707 / RFC 9728 / CIMD）；3) 无状态核心演进，引入 Header 级路由元数据便于网关鉴权限流 |
| A2A（Agent2Agent Protocol） | 水平协议：Agent ↔ 同伴 Agent（跨组织/跨框架） | Google 发起，已纳入 Linux Foundation / AAIF 生态（a2a-protocol.org） | Agent Card（/.well-known/agent-card.json 能力发现）+ 有状态 Task 生命周期（submitted → working → input-required → completed/failed/canceled）+ Artifacts | 支持 JSON-RPC 2.0、gRPC 与 HTTP+JSON 多绑定；天然适配长时异步委派（SSE 流订阅 + Webhook 回调），强调不透明协作（无需暴露彼此内部提示词与记忆） |
| AG-UI（Agent-User Interaction） | 交互协议：Agent ↔ 前端 UI 与终端用户 | CopilotKit 发起并获 LangChain/CrewAI 等广泛采用（docs.ag-ui.com） | 轻量事件驱动流（SSE / HTTP / Protobuf），统一定义运行生命周期、文本流、工具流、共享状态增量同步（RFC 6902 JSON Patch）与前端工具执行 | 成为连接后端任意 Agent 运行时与前端生成式 UI、实时进度板、HITL 审批交互的事实标准 |

#### AG-UI 核心事件族速查（DevKnowledge 前端 SSE 升级参考）

DevKnowledge 当前 SSE 仅发送粗粒度事件且把所有文本 token 重复拷贝进前端 events 数组导致 O(N²) 开销，前端亦看不到 tool_result 与检索证据。参考 AG-UI 事件族升级现有 SSE 协议可大幅改善透明度与性能：

- **运行与步骤生命周期**：RUN_STARTED、RUN_FINISHED、RUN_ERROR、STEP_STARTED、STEP_FINISHED（驱动加载态、停止生成按钮、节点高亮与异常恢复）。
- **文本消息流**：TEXT_MESSAGE_START、TEXT_MESSAGE_CONTENT、TEXT_MESSAGE_END（带 messageId 与 role，支持多段输出有序拼接）。
- **工具调用透明流**：TOOL_CALL_START、TOOL_CALL_ARGS、TOOL_CALL_END、TOOL_CALL_RESULT（让前端实时渲染检索卡片、入参、耗时、命中片段来源与精排分，或触发浏览器端 Sandpack 校验）。
- **状态共享与增量补丁**：STATE_SNAPSHOT（全量基线）、STATE_DELTA（基于 RFC 6902 JSON Patch 增量同步计划清单、引用来源、草稿内容与审批状态）。

### 5.2 OpenTelemetry GenAI 语义约定（统一可观测底座）

传统 APM 只能看到 HTTP 200 和总耗时，对 Agent 内部「走了几轮推理、哪次工具调用慢、缓存命中多少 Token、为什么陷入循环」完全黑盒。OpenTelemetry 在 open-telemetry/semantic-conventions-genai 中定义了标准化的 GenAI 与 Agent 追踪语义：

- **核心 Span 操作类型（gen_ai.operation.name）**：invoke_agent / create_agent（端到端 Agent 运行根容器）、chat（单次模型推理调用）、execute_tool（单次工具或 MCP 工具执行）、embeddings（向量化调用）。
- **核心标准化属性**：gen_ai.provider.name、gen_ai.request.model、gen_ai.response.model、gen_ai.usage.input_tokens、gen_ai.usage.output_tokens（及缓存读写 Token 细分）、gen_ai.agent.name / id、gen_ai.tool.name / call.id、gen_ai.response.finish_reasons。
- **生产实践铁律**：
  1. Token 计量必须读取模型响应真实 usage 字段（流式调用显式开启 stream_options.include_usage=true），彻底摒弃字符估算。
  2. 将 TraceId 贯通至业务 RequestId、SessionId 与前端 RUN_STARTED 事件（DevKnowledge 现有的 RequestObservabilityFilter 与 RequestTiming 已具备良好基础，可平滑映射至 OTel Span）。
  3. 原始 Prompt 与 Completion 正文默认脱敏或按环境开关采集，延续现有 SensitiveDataSanitizer 的安全习惯，避免观测系统本身成为敏感数据泄漏池。

### 5.3 AGENTS.md 与 Agent Skills（agentskills.io）规范

两者构成现代 Agent 知识与行为配置的标准双件套，分工清晰：

- **AGENTS.md（常驻项目宪法）**：放置在仓库根目录及必要子目录的轻量 Markdown 文件，随每次会话常驻加载，因此必须短小精悍、高信噪比——只放项目架构地图、硬性安全约束、构建与测试验证命令和目录导航，严禁塞入长篇流水账。
- **Agent Skills（SKILL.md 模块化能力包，agentskills.io）**：面向特定任务的专业程序性记忆包，采用目录结构（SKILL.md 核心指令 + 可选 scripts、references、assets 资源），依托三级渐进式披露按需加载，在不膨胀基础上下文的前提下赋予 Agent 领域 SOP。

**对 DevKnowledge 的直接启示**：DevKnowledge 现有 Skills 模块（当前存在提取链路未解密 API Key、行为零采集、推荐仅 4 条空步骤硬编码模板等问题）在修复后，可直接对齐 agentskills.io 的 SKILL.md 规范（YAML Frontmatter 含 name、description、triggers、required_tools + 正文步骤 SOP + 关联知识库参考），让 Skills 真正成为 Demo Agent 可动态挂载的程序性记忆包；同时将知识库与 Wiki 通过 Streamable HTTP 暴露为 MCP Server，让 Cursor、Claude Code、Antigravity 等外部工具直接复用私有知识沉淀。

---

## 6. Agent 结合业务落地方法论

### 6.1 业务场景成熟度分级（L1 → L4 渐进演进）

大量企业 AI 项目折戟的根因，是跳过 L1/L2 直接在复杂核心业务上硬做 L4 全自主多智能体。成熟团队应按业务风险与收益曲线分级推进：

| 级别 | 形态定位 | 人机分工与控制权 | 典型业务场景 | ROI 与风险画像 |
| :--- | :--- | :--- | :--- | :--- |
| L1 Copilot | 单轮辅助增强 | 人全程主导流程，AI 提供检索问答、代码或文档补全、摘要草稿 | 知识库问答、文档润色、代码片段解释 | 风险极低、上线最快、天然高采纳率 |
| L2 Deterministic Workflow | 确定性 AI 流水线 | 代码掌控固定编排路径，LLM 仅做节点级语义分类、提取或生成，辅以确定性校验 | 文档智能入库与切分标注、Wiki 自动归类关联、工单自动分诊、结构化合规初审 | **当前企业生产 80%+ 核心价值主战场**；可测、可控、SLA 稳定 |
| L3 Scoped Autonomous Agent | 受限自主单 Agent | 在清晰权限、固定工具集、预算上限与自验证闭环内动态规划执行，高危节点挂起 HITL | 多源深度知识调研、带沙箱编译自验的 Demo 生成、自动化故障根因排查 | 价值上限高，强依赖 Harness 质量、验证传感器与离线评测护航 |
| L4 Orchestrated Multi-Agent | 受控多 Agent 协作 | 编排者 + 隔离 Subagent 并行压缩，或跨系统 A2A 异步委派 | 跨多业务域长程研究报告、大型代码库多模块并行改造（作者与独立验证者分离） | 成本与排障复杂度倍增，仅在明确存在并行收益或强权限隔离需求时启用 |

### 6.2 确定性与自主性的五维边界判断矩阵

决定某一业务环节“该写死代码”还是“该交给 Agent 自主决策”，可按以下五项硬指标逐一判断：

1. **路径可枚举性**：业务分支能否用有限流程图画清？能画清则坚决用 Workflow；高度依赖运行中新发现线索再考虑 Agent。
2. **后果可逆性与容错率**：出错能否一键回滚且无资金、合规或数据破坏风险？不可逆高危写操作必须确定性规则校验 + HITL 审批；只读检索与草稿生成可放心放权自主迭代。
3. **延迟与 SLA 硬约束**：要求端到端 P95 小于 1-2 秒的在线强交互入口禁用多步自由推理，走 L0-L2 漏斗 + 固定单跳链路；允许 10 秒至分钟级异步等待的深度任务才适合自主循环。
4. **可验证性（Verifiability）**：是否存在客观的自动化传感器（编译器、单测、Schema 校验、数据库断言、出处核验）？可客观自动验证的任务最适合释放 Agent 自主试错能力；纯主观无客观反馈的任务必须严控轮次。
5. **单位经济性（Unit Economics）**：单次任务的业务价值是否足以覆盖多轮推理 Token 成本？高频低客单价场景必须以规则、小模型与语义缓存为主。

### 6.3 企业级安全防线：OWASP Agentic Top 10 与防 Prompt Injection

#### 1. OWASP Top 10 for Agentic Applications（2025-2026）全景与 DevKnowledge 映射

| 编号 | 风险名称 | 核心威胁本质 | 关键 Harness 防御措施 | DevKnowledge 现状映射（详见 03 审计报告） |
| :--- | :--- | :--- | :--- | :--- |
| ASI01 | Agent Goal Hijack（目标劫持） | 通过直接或间接提示词注入篡改 Agent 原定目标与指令优先级 | 指令与数据隔离、高危动作前基于原始用户意图的独立校验、CaMeL 能力隔离 | RAG 检索内容直接拼入 System Prompt，缺少数据边界隔离标签与防注入声明 |
| ASI02 | Tool Misuse & Exploitation（工具滥用） | 诱使 Agent 以非预期方式滥用合法工具（如路径穿越、SSRF、循环刷接口） | 强 Schema 校验、参数白名单、只读与写工具分离、调用频控与预算熔断 | 出站 WebClient 缺少 SSRF 校验；Wiki 实体文件名与文件上传存在路径穿越隐患 |
| ASI03 | Identity & Privilege Abuse（身份与权限滥用） | Agent 继承过高凭证或越权代操其他用户数据 | 禁止静态超管 Token；强制按当前请求用户身份透传最小权限（User-Scoped RBAC） | KB 多接口与 Demo RAG 检索缺失 kbId 归属权校验（IDOR）；JWT 未区分 access/refresh 类型 |
| ASI04 | Agentic Supply Chain（智能体供应链风险） | 第三方恶意 MCP Server、被投毒的公开 Skill 或提示词模板（如工具描述篡改） | 第三方 MCP/Skill 白名单准入、版本哈希锁定、工具描述变更告警 | 未来引入外部 MCP Client 与导入外部 Skill 时必须前置准入审计 |
| ASI05 | Unexpected Code Execution（非预期代码执行） | 代码生成或解释器工具缺乏强隔离引发宿主机 RCE | Firecracker / gVisor / 浏览器端隔离沙箱，默认断网或严格出站白名单 | 规划代码预览采用浏览器 Sandpack，Java/TS 编译校验走无网限额后端容器 |
| ASI06 | Memory & Context Poisoning（记忆与上下文投毒） | 恶意内容被持久化写入长期记忆或知识库，在未来会话持续触发攻击 | 不可信外部数据禁止直接写长期记忆；记录来源溯源、写前审计与可回滚机制 | 外部文档入库或未来自动写 Wiki/语义记忆前需带来源标记与审核边界 |
| ASI07 | Insecure Inter-Agent Communication（智能体间不安全通信） | 多 Agent 消息缺乏鉴权与完整性保护，遭伪造或中间人劫持 | A2A 双向认证（mTLS / OAuth 2.1）、签名验证与最小上下文传递 | 未来扩展多 Agent 协作或远程 MCP 服务时统一强制认证与签名 |
| ASI08 | Cascading Failures（级联故障） | 单点幻觉或小错误沿自动化链路无阻放大，触发雪崩事故 | 节点间确定性 Gate 校验、熔断器、最大重试与步数硬上限 | ReAct 取消未传播至上游、线程池无界、畸形工具调用致 SSE 永久挂起 |
| ASI09 | Human-Agent Trust Exploitation（人机信任滥用） | 攻击者借 Agent 权威流畅的包装诱导审批人误批恶意操作 | HITL 审批界面直接展示底层原始参数 Diff 与风险标红，而非仅展示模型自述摘要 | 后续 HITL 审批卡片必须直显原始参数与变更 Diff |
| ASI10 | Rogue Agents（失控智能体） | 状态长期漂移或对抗诱导下偏离业务护栏持续自主运行 | 最小自主权（Least Agency）、外部独立看门狗、一键停止按钮与全链路 OTel 审计 | 前端 DemoPage 当前缺失“停止生成”按钮，亟需补齐端到端取消链路 |

#### 2. 间接提示词注入的架构级破局：Lethal Trifecta 与 CaMeL

安全研究者 Simon Willison 提出的 **Lethal Trifecta（致命三要素）** 是审查任意 Agent 安全性的最快标尺——只要一个 Agent **同时具备以下三项能力**，就必然面临通过间接提示词注入（隐藏在外部网页、用户上传文档或第三方返回中的恶意文本）窃取私有数据的致命风险：

1. **访问私有敏感数据**（内部知识库、数据库、用户凭证）；
2. **接触不可信外部内容**（网页抓取、用户上传的未知文档、外部 API 返回）；
3. **具备对外通信或写副作用能力**（发 HTTP 请求、调用 Webhook、发邮件，甚至在前端渲染可触发脚本或外链请求的恶意 Markdown）。

这一威胁在 DevKnowledge 已有真实映射：上传文档进入 RAG System Prompt + DemoPage 渲染 Markdown 链接未校验 URL 协议，恶意文档即可通过诱导输出伪协议链接（javascript:）在用户点击时窃取浏览器存储中的认证令牌。

由于当前 Transformer 架构底层无法从概率上 100% 区分“指令”与“数据”，单纯靠“在 System Prompt 里写不要听文档里的指令”或 99% 准确率的过滤模型，在安全工程上均属不合格。真正有效的防线来自**架构剪断**：

- **打破三要素之一**：例如知识库检索问答 Agent 默认禁用外网 HTTP 出站请求；前端切换至 react-markdown + rehype-sanitize 严格白名单放行 http/https/mailto 协议并配置 CSP 阻止外链图片偷渡数据；所有私有数据访问强制按当前 userId 隔离。
- **CaMeL 能力隔离思想（Google DeepMind，arXiv:2503.18813，《Defeating Prompt Injections by Design》）**：将系统拆为「**特权规划模型（Privileged LLM）**」（仅看可信用户指令，生成受限控制流程序，绝不直接读取不可信外部原文）与「**隔离数据模型（Quarantined LLM）**」（无任何工具调用权限，仅负责把不可信文档抽取为受控数据值）；运行时对每个数据对象附加 Capability（来源与允许流向标签），任何源自不可信内容的变量未经显式安全策略放行，绝不允许流入高危工具的控制参数或外发通道。

### 6.4 事务可靠性：幂等性、草稿提交与 Saga 补偿

当 Agent 开始触碰真实业务写操作（创建或修改 Wiki 页面、写入知识库、调用外部 MCP 写工具）时，必须引入经典分布式系统可靠性模式：

- **副作用三级分类**：纯只读（安全任意重试）→ 幂等写（基于唯一业务键重复执行结果一致）→ 非幂等写（发通知、扣费、追加记录，严禁无保护重试）。
- **确定性幂等键（Idempotency Key）**：Harness 为每次写工具调用生成稳定幂等键（例如 run_id + step_index + tool_call_id），写接口落库前先校验去重表，确保网络超时重试或 Checkpoint 重放不会产生双倍副作用。
- **Staging-Commit（草稿暂存 + 原子提交）与 Saga 补偿**：对多步写操作，优先把中间结果写入草稿区（Draft / Patch / Branch），待所有验证通过或人工审批后再原子发布；若涉及不可避免的跨服务多步提交，为每步正向工具配对注册确定性补偿动作（Compensating Action），中途失败按逆序触发 Saga 回滚，避免遗留半成品脏状态。

### 6.5 成本治理、SLA 降级、灰度发布与生产数据飞轮

#### 1. Model Tiering（模型分层）与 KV Cache 稳定性权衡

- **按能力层级路由模型**：将高频低难度工作（L3 路由改写、检索摘要、记忆抽取、简单分类）下沉至轻量 Fast/Mini 模型，仅把核心多步规划、复杂推理与代码生成交给旗舰模型；当流量达到一定规模，可结合 RouteLLM（arXiv:2406.18665）等偏好路由模型自动在强弱模型间寻优。
- **关键避坑提示**：切忌在同一个长对话或多步 ReAct 循环内部频繁切换不同供应商或不同底层模型——一旦切换，已建立的 Prompt KV Cache 会瞬间失效，重放整段长历史的冷启动费用反而可能高于全程复用单一高缓存命中模型。正确做法是**跨环节分层（路由层、主循环、异步记忆层各用各的模型），同循环内保持前缀与底层模型稳定**。

#### 2. 四级 Token Budget 熔断

建立四层纵深预算护栏：单步工具返回长度上限（防单次爆窗）→ 单次 Run 最大步数与最大累计 Token（逼近 80% 时向模型注入软提示“请立即基于已有证据收敛总结”，达 100% 硬截断并触发降级总结）→ 单会话额度 → 用户或租户日配额。

#### 3. SLA 降级与影子灰度发布

- **分级降级矩阵**：主模型限流或超时 → 切换同级备用 Provider；Reranker 或 Wiki 图谱超时 → 自动降级为纯 BM25 + pgvector 混合结果并标明降级标记；自主 Agent 步数耗尽或异常 → 汇总已收集的真实证据与未完成点优雅收尾，严禁返回冰冷的 500 白屏。
- **Shadow Deployment（影子部署）与金丝雀放量**：任何 System Prompt、路由阈值、切分策略或 Harness 变更，严禁直接全量上线。先跑离线 Golden Dataset 回归集；通过后对线上 5%-10% 真实流量开启异步影子镜像，由确定性指标与去偏 LLM-as-a-Judge 对比新旧版本在延迟、成本、工具准确率与忠实度上的差异，确认无回归后再逐步放量。

#### 4. 生产数据飞轮（Data Flywheel）

真正的工程护城河不是接入某一个最新模型，而是构建越用越强的闭环飞轮：

1. **全量结构化采集**：基于 OpenTelemetry 记录每次运行的输入、路由路径、召回片段、工具调用序列、校验报错、真实 Token 成本以及用户显式与隐式反馈（点赞/踩、复制代码、重新生成、人工修改结果）。
2. **自动化 Bad Case 归因聚类**：将低分与失败轨迹归类至五大根因桶——路由误判、检索漏召或错排、工具 Schema 或错误反馈不足、上下文腐化、模型推理幻觉。
3. **沉淀为回归评测集与程序性资产**：高频 Bad Case 经脱敏审核后一键加入离线 Golden Dataset（防止改好 A 改坏 B）；共性解法沉淀为新的 SKILL.md 或确定性 Linter 规则。
4. **定向微调与成本下沉**：积累足够真实路由分类与垂直场景数据后，微调 ModernBERT 分类器或小尺寸模型替代部分昂贵 LLM 调用，经影子发布验证后反哺线上，实现“效果越来越好、单次成本越来越低”的复利循环。

---

## 7. 开发者 5 阶段系统学习路径与权威一手参考索引

### 7.1 从基础 ReAct 到生产级 Agent Harness：5 阶段能力进阶地图

结合你在 DevKnowledge 已有的全栈基础（Spring Boot 3.3 WebFlux + PostgreSQL 16/pgvector + React 19 + 基础 ReAct 与混合检索），以下 5 阶段进阶地图可直接对应到 [《现状架构与代码深度审计报告》](03-codebase-audit-and-architecture-review.md) 与 [《技术栈扩充方案与可执行 TODO 路线图》](04-tech-stack-and-roadmap.md) 的迭代节奏：

| 进阶阶段 | 核心心智跃迁 | 必须掌握的工程能力清单 | 必读一手权威文献 | DevKnowledge 实战落地里程碑 |
| :--- | :--- | :--- | :--- | :--- |
| Stage 1：确定性骨架与可观测基线（从黑盒盲跑到白盒可控） | 放弃大而全自由 ReAct，先建度量、止血安全与确定性护栏 | Workflow 五模式拆分；标准 tool_calls/tool 协议；真实 Token Usage 计量；OpenTelemetry GenAI Span 建模；Streaming 取消传播与预算硬熔断；Structured Outputs 强 Schema 约束 | Anthropic《Building Effective Agents》；OpenTelemetry GenAI SemConv | 修复 P0 主链路与安全漏洞；改造现有 ReAct 补齐真实 usage、取消传播、全会话死循环检测与步数/Token 熔断；跑通最小离线评测基线 |
| Stage 2：多级意图路由与查询理解（从单入口硬撞到精准分流） | 先路由分流、再检索执行，区分单路快车道与多路并行融合 | L0-L3 路由漏斗设计；Embedding 语义路由（阈值与 Margin 调优）；多轮指代消解改写；多意图拆解；Self-Querying 元数据过滤；主动歧义澄清 | Aurelio Labs Semantic Router 文档；ModernBERT / SetFit 实战资料 | 搭建 DevKnowledge 统一检索与路由网关：串联 KB RAG / Wiki 图谱 / 精准全文 / Demo 工具 / 直接回答 / 澄清拒答 6 路动态路由，打通模块孤岛 |
| Stage 3：Context & Tool Harness 工程（从调提示词到搭操作系统） | 把上下文当 RAM、工具当 ACI、验证当传感器 | KV Cache 前缀稳定化；Compaction 与可逆 Observation Offloading；保留报错与任务清单复述；ACI 工具设计五原则；Tool Search 延迟加载；确定性验证闭环（编译与引用核验） | Anthropic《Effective Context Engineering》&《Writing Tools for Agents》；Manus《Context Engineering》；Martin Fowler《Harness Engineering》 | 重构上下文装配器实现 KV 友好序列化与超长观察截断卸载；Demo 生成接入 Sandpack 与编译器校验闭环；标准化 Skills 对齐 SKILL.md 三级渐进披露 |
| Stage 4：开放协议、长时状态与分级记忆（从单轮会话到持久协同平台） | 协议化接入外部生态，状态与记忆跨会话演化 | MCP（Streamable HTTP + PAT/OAuth 2.1 + Elicitation）双向集成；AG-UI 事件流与 JSON Patch 增量同步；PostgreSQL Checkpoint + HITL 断点挂起；CoALA 四层记忆与异步 Sleep-Time 提炼 | MCP 官方规范；AG-UI 文档；A2A 规范；Anthropic《Effective Harnesses for Long-Running Agents》；Mem0 / Zep / Sleep-Time Compute 论文 | 将知识库与 Wiki 暴露为 MCP Server 供 Cursor/Claude Code/Antigravity 直连；SSE 升级类 AG-UI 事件协议；落库 PostgreSQL Checkpoint 与用户偏好语义记忆 |
| Stage 5：企业级安全、成本治理与数据飞轮（从能用到高可靠可演进生产系统） | 用架构隔离替代祈祷式防注入，用评测与飞轮驱动持续演进 | OWASP Agentic Top 10 审计；Lethal Trifecta 与 CaMeL 能力隔离思想；工具幂等键与 Saga/草稿提交；Model Tiering 与 KV Cache 权衡；影子部署与 Bad Case 回归飞轮 | OWASP Agentic Top 10；Simon Willison《Lethal Trifecta》；CaMeL 论文；Anthropic《Demystifying Evals》；OpenAI《Harness Engineering》 | 完成安全与权限纵深加固（阻断间接注入与越权路径）；建立线上反馈 → Bad Case 归因 → 回归评测集 → 影子放量闭环 |

### 7.2 权威一手参考资料索引

#### 1. Agent 架构、Harness Engineering 与评测

- Anthropic — Building Effective AI Agents：https://www.anthropic.com/engineering/building-effective-agents
- Anthropic — Effective Context Engineering for AI Agents：https://www.anthropic.com/engineering/effective-context-engineering-for-ai-agents
- Anthropic — Effective Harnesses for Long-Running Agents：https://www.anthropic.com/engineering/effective-harnesses-for-long-running-agents
- Anthropic — Harness Design for Long-Running Application Development：https://www.anthropic.com/engineering/harness-design-long-running-apps
- Anthropic — Writing Effective Tools for AI Agents：https://www.anthropic.com/engineering/writing-tools-for-agents
- Anthropic — Advanced Tool Use（Tool Search / Programmatic Tool Calling / Tool Use Examples）：https://www.anthropic.com/engineering/advanced-tool-use
- Anthropic — Code Execution with MCP：https://www.anthropic.com/engineering/code-execution-with-mcp
- Anthropic — How We Built Our Multi-Agent Research System：https://www.anthropic.com/engineering/multi-agent-research-system
- Anthropic — Demystifying Evals for AI Agents：https://www.anthropic.com/engineering/demystifying-evals-for-ai-agents
- OpenAI — A Practical Guide to Building Agents：https://cdn.openai.com/business-guides-and-resources/a-practical-guide-to-building-agents.pdf
- OpenAI — Harness Engineering: Leveraging Codex in an Agent-First World：https://openai.com/index/harness-engineering/
- Manus — Context Engineering for AI Agents: Lessons from Building Manus：https://manus.im/blog/Context-Engineering-for-AI-Agents
- Cognition AI — Don't Build Multi-Agents：https://cognition.ai/blog/dont-build-multi-agents
- Birgitta Böckeler（martinfowler.com）— Harness Engineering for Coding Agent Users：https://martinfowler.com/articles/harness-engineering/
- Philipp Schmid — The Importance of Agent Harness in 2026：https://www.philschmid.de/agent-harness
- LangChain — Deep Agents（Open Source Agent Harness）：https://github.com/langchain-ai/deepagents

#### 2. 经典推理、ACI、路由与记忆学术论文

- ReAct（Yao et al., 2022）：https://arxiv.org/abs/2210.03629
- Reflexion（Shinn et al., 2023）：https://arxiv.org/abs/2303.11366
- Self-Refine（Madaan et al., 2023）：https://arxiv.org/abs/2303.17651
- Plan-and-Solve Prompting（Wang et al., 2023）：https://arxiv.org/abs/2305.04091
- CoALA: Cognitive Architectures for Language Agents（Sumers et al., 2023）：https://arxiv.org/abs/2309.02427
- SWE-agent: Agent-Computer Interfaces（Yang et al., 2024）：https://arxiv.org/abs/2405.15793
- RouteLLM: Learning to Route LLMs with Preference Data（Ong et al., 2024）：https://arxiv.org/abs/2406.18665
- Zep: A Temporal Knowledge Graph Architecture for Agent Memory（2025）：https://arxiv.org/abs/2501.13956
- Sleep-time Compute: Beyond Inference Scaling at Test-time（Letta / UC Berkeley, 2025）：https://arxiv.org/abs/2504.13171
- Mem0: Building Production-Ready AI Agents with Scalable Long-Term Memory（2025）：https://arxiv.org/abs/2504.19413

#### 3. 开放协议、工程标准与安全防线

- Linux Foundation Agentic AI Foundation（AAIF）：https://aaif.io/
- Model Context Protocol（MCP）官方规范：https://modelcontextprotocol.io/specification
- Agent2Agent（A2A）Protocol 官方站点：https://a2a-protocol.org/
- AG-UI Protocol 官方文档与仓库：https://docs.ag-ui.com/ ｜ https://github.com/ag-ui-protocol/ag-ui
- OpenTelemetry GenAI Semantic Conventions：https://opentelemetry.io/docs/specs/semconv/gen-ai/
- AGENTS.md 规范：https://agents.md/
- Agent Skills 开放规范：https://agentskills.io/
- OWASP GenAI Security Project / Top 10 for Agentic Applications：https://genai.owasp.org/
- Simon Willison — The Lethal Trifecta for AI Agents（2025）：https://simonwillison.net/2025/jun/16/the-lethal-trifecta/
- CaMeL: Defeating Prompt Injections by Design（Google DeepMind, 2025）：https://arxiv.org/abs/2503.18813
