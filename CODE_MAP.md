# 代码地图 — DevKnowledge

## 架构概述

前后端分离的单体全栈 AI 知识平台。前端 React 19 SPA（路由级懒加载，/ 为独立前沿技术展示页，/workspace 为工作台首页）通过 REST API + SSE 与后端通信；后端 Spring Boot 3.3.0 WebFlux 提供纯响应式服务，PostgreSQL 16 存储全部业务数据、全文词法索引（simple tsvector/GIN + pg_trgm）、向量检索（pgvector）、LLM 账单与评测收件箱。

## 目录结构

```
DevKnowledge/
├── .env.example                 # 环境变量模板（严禁提交真实 .env）
├── docker-compose.yml           # PG 16 + pgvector 容器，空卷自动执行 V22 基线
├── .github/workflows/
│   └── eval-gate.yml            # CI 评测门禁工作流
├── docs/
│   ├── agent-evolution/         # 架构调研、35 项深度审计、演进路线图与复盘案例库
│   ├── superpowers/             # 历史模块设计规范与实施计划（specs/plans）
│   └── test-data/               # 14 篇 Markdown RAG 测试文档（Android 7 + RN 7）
├── evals/                       # 评测体系目录
│   ├── datasets/                # golden-v1.jsonl（40 条）、golden-v2.jsonl（160 条，362 处原文逐字引文）、golden-regression.jsonl（2 条）、judge-calibration-100.jsonl（100 条）、Promptfoo YAML
│   ├── python/                  # generate_synthetic_testset.py（Ragas 离线合成脚本）+ requirements.txt
│   ├── reports/                 # baseline-v1.json（切分与词法检索基线）、judge-calibration-report.json（裁判校准报告）
│   ├── schemas/                 # eval-sample.schema.json
│   ├── scripts/                 # validate_dataset.mjs / code_check.mjs / calibrate_judge.mjs
│   └── promptfooconfig.yaml     # Promptfoo 去偏裁判 + 确定性代码校验配置
├── frontend/                    # React 19 前端（Vite 6 + Tailwind v4 + Vitest + ESLint）
│   ├── package.json / vitest.config.ts / eslint.config.js
│   ├── package-lock.json        # 自动生成，勿手改
│   └── src/
│       ├── App.tsx              # 全路由 React.lazy 懒加载 + 主题初始化
│       ├── api/                 # API 客户端层（统一走 client.ts）
│       │   ├── client.ts        # HTTP/SSE 封装 + 401 单飞 Refresh 队列 + uploadFormData/getText
│       │   ├── auth.ts          # 认证 API
│       │   ├── demos.ts         # Demo 生成（SSE）与历史分页
│       │   ├── kb.ts            # 知识库 CRUD / 批量上传（上限 10）/ searchBm25 / reindexBm25
│       │   ├── knowledge.ts     # 知识搜索与联网搜索
│       │   ├── settings.ts      # AI 配置 / Token / RAG 指标 / Providers
│       │   ├── embedding.ts     # Embedding 配置与用量
│       │   ├── reranker.ts      # Reranker 配置
│       │   ├── wiki.ts          # Wiki API（复用 client.ts uploadFormData / getText）
│       │   ├── skills.ts        # Skills CRUD / SSE 提取 / 推荐
│       │   ├── evalFeedback.ts  # 点赞点踩反馈 + 管理员评测收件箱 API
│       │   ├── admin.ts         # 开发者后台 API
│       │   └── telemetry.ts     # 前端脱敏错误上报
│       ├── components/
│       │   ├── admin/           # 概览/用户/链路错误/反馈/评测收件箱 + ErrorDetailDrawer
│       │   ├── effects/         # CustomSelect + ThemeToggle（已清理无用重型粒子/Blur 特效）
│       │   ├── home/            # AgentPipelineShowcase + FrontierTechGrid（独立展示页组件）
│       │   ├── knowledge/       # 框架卡片 + 搜索栏 + 链接卡片
│       │   ├── layout/          # Layout + Header + Sidebar
│       │   ├── skills/          # SkillCard + SkillEditor + SkillSuggestionCard
│       │   ├── tour/            # GuidedTour + tourSteps（driver.js 跨页引导）
│       │   ├── ui/              # Button/Card/Badge/ConfirmDialog/CollapsibleStep/MarkdownView（XSS 防护）
│       │   ├── wiki/            # WikiGraph3D（独立懒加载）/ GraphNode / ErrorBoundary / WikiUpload
│       │   ├── ClientErrorReporter.tsx
│       │   └── FeedbackDialog.tsx
│       ├── hooks/
│       │   └── useSSE.ts        # 支持 scope='demo'（跨页保活）/ 'local'（隔离且卸载 abort）
│       ├── pages/
│       │   ├── LandingPage.tsx  # / 独立前沿技术展示页
│       │   ├── HomePage.tsx     # /workspace 工作台首页
│       │   ├── LoginPage.tsx    # /login 登录/注册
│       │   ├── KnowledgePage.tsx# /knowledge 知识搜索 + 框架浏览
│       │   ├── DemoPage.tsx     # /demos SSE 流式生成（Auto 路由/RAG/Wiki/Skill/停止/反馈条）
│       │   ├── SkillsPage.tsx   # /skills Skills 构建与推荐
│       │   ├── KbPage.tsx       # /kb 知识库管理（拖拽排序/BM25 切片搜索/重建索引）
│       │   ├── WikiPage.tsx     # /wiki Wiki 知识图谱
│       │   ├── AdminPage.tsx    # /admin/* 开发者后台（前端权限守卫 + eval-inbox）
│       │   ├── RagMetricsPage.tsx
│       │   ├── SettingsPage.tsx # /settings/* 设置页
│       │   └── settings/        # AiSettings / EmbeddingSettings / RerankerSettings / RagMetrics / StorageSettings
│       ├── stores/              # authStore / demoStore / notify / themeStore / tourStore
│       ├── storage/             # LocalActivityStorage
│       ├── test/                # Vitest 初始化 setup.ts 与各模块 __tests__/
│       ├── types/               # api.ts / wiki.ts / skills.ts
│       └── utils/               # errorReporting.ts
├── backend/                     # Spring Boot 3.3.0 WebFlux 后端
│   ├── pom.xml                  # 含 jtokkit 1.1.0、flexmark-all 0.64.8、jieba-analysis 1.0.2
│   └── src/main/
│       ├── java/com/devknowledge/
│       │   ├── config/          # SecurityConfig / CorsConfig / MyBatisPlusConfig / GlobalExceptionHandler
│       │   ├── controller/      # 16 个 REST/SSE 控制器
│       │   │   ├── AuthController.java          # 注册/登录/Refresh/profile
│       │   │   ├── SettingsController.java      # AI 配置 / Token 统计 / rag-metrics / providers
│       │   │   ├── EmbeddingConfigController.java
│       │   │   ├── RerankerConfigController.java
│       │   │   ├── KnowledgeController.java     # 框架/链接/本地搜索/Bing 搜索（限流）
│       │   │   ├── DemoController.java          # Demo SSE 生成 + 分页历史
│       │   │   ├── KbController.java            # 知识库 CRUD/上传(批量10)/重试/LIKE搜索/BM25搜索/重建索引
│       │   │   ├── WikiController.java          # Wiki 上传/Vault/导入KB/页面/文档/图谱/分析/Lint/删除
│       │   │   ├── ActivityController.java      # 用户行为记录
│       │   │   ├── SkillController.java         # Skills 手工创建/SSE提取/CRUD/导出/推荐
│       │   │   ├── EvalFeedbackController.java  # POST /api/eval-feedback 点赞点踩脱敏入箱
│       │   │   ├── AdminController.java         # 开发者后台指标/独立 Token 账单/错误/链路/用户/反馈
│       │   │   ├── AdminEvalInboxController.java# 评测收件箱分页/归因打标/导出 JSONL/删除
│       │   │   ├── EvalInternalController.java  # @Profile("eval") 内部同步评测入口
│       │   │   ├── FeedbackController.java      # 公开用户意见反馈（限流）
│       │   │   └── TelemetryController.java     # 公开前端脱敏错误上报（限流）
│       │   ├── service/         # 业务服务层
│       │   │   ├── AuthService.java / AiConfigService.java
│       │   │   ├── EmbeddingConfigService.java / EmbeddingService.java（2MB 缓冲 + SSRF 校验）
│       │   │   ├── EmbeddingUsageService.java
│       │   │   ├── RerankerConfigService.java / RerankerService.java
│       │   │   ├── TokenCounterService.java     # 单例 JTokkit BPE Token 计数（兜底估算）
│       │   │   ├── LlmUsageService.java         # 统一 LLM 用量（demo/wiki/skills/router）
│       │   │   ├── EvalBadcaseService.java      # 反馈与弱信号脱敏入箱/打标/JSONL 导出
│       │   │   ├── KnowledgeService.java / WebSearchService.java
│       │   │   ├── DemoService.java             # Auto 路由 + RAG/Wiki/Skill + 弱信号上报
│       │   │   ├── KbService.java               # 有界线程池/事务切片/混合检索/BM25 重建
│       │   │   ├── FileParserService.java / MarkdownChunker.java / RawFileStorageService.java
│       │   │   ├── JiebaSegmenter.java          # 兼容封装，委托 UnifiedTextPreprocessor
│       │   │   ├── RrfRanker.java
│       │   │   ├── RequestTiming.java / RequestObservabilityService.java
│       │   │   ├── NotificationService.java / SensitiveDataSanitizer.java
│       │   │   ├── AdminService.java / AdminHousekeepingService.java
│       │   │   ├── WikiFileService.java / WikiGraphService.java / WikiIngestService.java
│       │   │   ├── WikiLlmService.java / WikiRetrievalService.java
│       │   │   └── ActivityService.java / SkillService.java / SkillStepService.java
│       │   │       / SkillSuggestionService.java / SkillExtractionService.java
│       │   ├── service/ai/      # AI 适配与 ReAct 层
│       │   │   ├── AiProviderAdapter.java / AiProviderFactory.java
│       │   │   ├── OpenAiCompatibleAdapter.java # 流式文本 + 工具调用 + usage 捕获 + SSRF 校验
│       │   │   ├── LlmUsageCapture.java         # 上游真实 usage 与兜底快照
│       │   │   ├── ReActAgent.java              # 纯 Reactor 响应式编排（取消传播/死循环检测/异常终结）
│       │   │   ├── DemoToolProvider.java        # 非阻塞工具：search_knowledge_links + search_kb
│       │   │   ├── AiChunk.java / AiChunkType.java / AiFunction.java / ToolHandler.java
│       │   ├── service/router/  # L0→L1→L3→Fallback 六路意图路由漏斗
│       │   │   ├── IntentTarget.java            # 6 路枚举（kb_rag/wiki_graph/exact_search/agent_demo_tool/direct_llm/clarify_or_refuse）
│       │   │   ├── RoutePlan.java               # 路由决策 DTO 与 SSE payload 序列化
│       │   │   ├── RuleRouter.java              # L0 安全护栏/Slash/正则确定性路由
│       │   │   ├── SemanticIntentRouter.java    # L1 Embedding 原型缓存 + TF-IDF 降级与灰区判定
│       │   │   ├── LlmStructuredRouter.java     # L3 Strict JSON 轻量模型分流与 router 用量记账
│       │   │   └── IntentRouterService.java     # 响应式串联与指标快照
│       │   ├── service/search/  # 统一预处理与检索网关
│       │   │   ├── UnifiedTextPreprocessor.java # 单例 Jieba + 自定义技术词典 + 代码双轨拆分 + 符号转写
│       │   │   └── UnifiedRetrievalService.java # kb_rag/wiki_graph/exact_search/hybrid_auto 统一网关
│       │   ├── security/        # 安全与观测基础设施
│       │   │   ├── JwtTokenProvider.java        # access/refresh type 强区分 JWT
│       │   │   ├── JwtAuthenticationFilter.java # 安全链单次注册过滤器（无 @Component）
│       │   │   ├── EncryptionService.java       # 独立 AES_MASTER_KEY + optional AES_LEGACY_KEY
│       │   │   ├── AesUtil.java                 # AES-256-GCM 原语与脱敏
│       │   │   ├── OutboundUrlValidator.java    # SSRF 校验（含 OUTBOUND_ALLOW_FAKE_IP）
│       │   │   ├── IpRateLimiter.java           # 公开接口内存 IP 滑动窗口限流
│       │   │   ├── AdminAccessService.java      # 邮箱白名单鉴权
│       │   │   └── RequestObservabilityFilter.java
│       │   ├── mapper/          # 27 个 MyBatis Plus Mapper（新增 LlmUsageMapper / EvalBadcaseInboxMapper）
│       │   ├── model/           # 实体与 TypeHandler（含 UuidArrayTypeHandler / PgJsonbTypeHandler / VectorTypeHandler）
│       │   └── dto/             # 请求/响应 DTO
│       └── resources/
│           ├── application.yml
│           ├── logback-spring.xml
│           ├── dict/dev-tech-dict.txt           # 统一技术词典
│           ├── db/baseline/V22__baseline_schema.sql # 空白库基线（跳过 V18 zhparser）
│           └── db/migration/    # Flyway 迁移脚本（V1-V24，已提交脚本禁止修改）
├── logs/                        # 应用日志（gitignore）
├── raw_files/                   # KB 上传原始文件（gitignore）
├── wiki_vault/                  # Wiki 生成文件（gitignore）
├── 进度.md                      # 开发进度记录
└── CODE_MAP.md                  # 本文件
```

## 关键文件

| 文件 | 重要性 | 说明 |
|---|---|---|
| frontend/src/api/client.ts | ★★★ | 统一 HTTP/SSE 封装、401 单飞 Refresh 队列、uploadFormData/getText |
| frontend/src/hooks/useSSE.ts | ★★★ | 作用域隔离 SSE Hook（demo 跨页保活 / local 卸载自动 abort） |
| frontend/src/components/ui/MarkdownView.tsx | ★★☆ | 安全 Markdown 渲染（rehype-sanitize 协议白名单 + wikilinks） |
| frontend/src/pages/DemoPage.tsx | ★★★ | Auto 路由展示、RAG/Wiki/Skill 挂载、停止生成、👍/👎 反馈条 |
| frontend/src/pages/AdminPage.tsx | ★★☆ | 前端 isAdmin 守卫 + 概览/用户/链路/反馈/评测收件箱路由 |
| backend/.../security/EncryptionService.java | ★★★ | 独立 AES 主密钥加解密（与 JWT_SECRET 解耦，支持 legacyKey） |
| backend/.../security/OutboundUrlValidator.java | ★★★ | 出站 URL SSRF 校验（含 198.18/15 Fake-IP 开关） |
| backend/.../service/ai/ReActAgent.java | ★★★ | 纯 Reactor 响应式 ReAct 引擎（取消实时传播/防交替死循环） |
| backend/.../service/ai/DemoToolProvider.java | ★★☆ | 非阻塞工具注册：search_knowledge_links + search_kb |
| backend/.../service/router/IntentRouterService.java | ★★★ | L0→L1→L3→Fallback 六路意图路由编排器 |
| backend/.../service/search/UnifiedTextPreprocessor.java | ★★★ | 单例中文+代码双轨分词与符号转写引擎 |
| backend/.../service/search/UnifiedRetrievalService.java | ★★★ | 统一多源检索网关 |
| backend/.../service/LlmUsageService.java | ★★☆ | 全模块 LLM Token 账单（独立于 Embedding 用量） |
| backend/.../service/TokenCounterService.java | ★★☆ | JTokkit BPE 兜底计数 |
| backend/.../service/EvalBadcaseService.java | ★★☆ | 线上反馈与弱信号脱敏入箱、归因打标与 JSONL 导出 |
| backend/.../controller/EvalInternalController.java | ★★☆ | @Profile("eval") 受保护离线/CI 评测入口 |
| backend/.../service/EmbeddingService.java | ★★☆ | /v1/embeddings 调用（WebClient 2MB 缓冲 + 30s 超时 + SSRF 校验） |
| backend/src/main/resources/db/migration/ | ★★☆ | Flyway 迁移脚本 V1–V24（后续新增从 V25 起） |

## 核心数据流

### Demo 生成（Auto 路由 + SSE 流式）
```
前端 DemoPage → POST /api/demos/generate (SSE)
  → DemoController（Mono.defer 响应前置校验）→ DemoService
    → retrievalSource="auto" 时调用 IntentRouterService（L0→L1→L3→Fallback）并推送 route 事件
    → 按目标调度 UnifiedRetrievalService（kb_rag / wiki_graph / exact_search）或 direct_llm / clarify_or_refuse
    → 挂载非阻塞工具（search_knowledge_links + 可选 search_kb）与可选 skillId 方法论
    → ReActAgent（纯 Reactor 链，取消实时断开上游连接）
    → OpenAiCompatibleAdapter（实时文本 + tool_calls + usage 捕获）
    → 推送 route / warning / sources / thought / tool_call / tool_result / text / error / done
  → 正常完成于 boundedElastic 落库 Demo / RagMetric / LlmUsage（doOnCancel 绝不保存半成品）
  → 异步触发 EvalBadcaseService.captureWeakSignalAsync（异常或低分/灰区弱信号入箱）
```

### 知识库入库与混合检索
```
上传（单文件 / 批量上限 10）→ RawFileStorageService（路径清洗防穿越）
  → 有界线程池解析（FileParserService → MarkdownChunker）
  → UnifiedTextPreprocessor 统一分词写入 tsv
  → EmbeddingService 批量向量化（2MB 缓冲、30s 超时、SSRF 校验）→ pgvector kb_chunks

混合检索（searchKbVectorWithStats / UnifiedRetrievalService）：
  → BM25（UnifiedTextPreprocessor + to_tsquery + ts_rank_cd）
  → Embedding 向量余弦相似度（embedding IS NOT NULL AND status = 'ready'）
  → RRF 融合排序（k=60）
  → Reranker 精排（可选，失败优雅降级）
```

### 线上反馈与离线评测飞轮
```
DemoPage 👍/👎 → POST /api/eval-feedback（或自动弱信号钩子）
  → EvalBadcaseService 脱敏写入 eval_badcase_inbox
  → /admin/eval-inbox 归因打标（PATCH）与导出 JSONL（POST /export）
  → evals/datasets/ + evals/promptfooconfig.yaml → EvalInternalController（@Profile("eval")）
```

## 常见修改场景

| 场景 | 涉及文件 |
|---|---|
| 新增 API 端点 | controller/ + service/ + 前端 api/ + pages/ + 同步 api-docs.md |
| 新增数据库表 | model/ + mapper/ + db/migration/V25__xxx.sql |
| 修改意图路由 | service/router/ + IntentRouterAccuracyTest |
| 修改分词与检索 | service/search/ + dict/dev-tech-dict.txt + KbChunkMapper / KnowledgeLinkMapper |
| 修改 AI 调用逻辑 | service/ai/（Adapter / ReActAgent / LlmUsageCapture） |
| 新增 ReAct 工具 | DemoToolProvider.java（必须返回 Mono）+ 对应 Service |
| 修改 Token 统计 | TokenCounterService.java + LlmUsageService.java + AdminService.java |
| 修改评测与反馈 | EvalBadcaseService.java + EvalFeedbackController / AdminEvalInboxController + evals/ |
| 修改前端页面 / UI | pages/ + components/ + frontend/src/api/ |
| 修改认证与安全 | security/ + SecurityConfig.java |
