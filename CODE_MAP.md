# 代码地图 — DevKnowledge

## 架构概述

前后端分离的单体全栈 AI 知识平台。前端 React 19 SPA（路由及 Layout 懒加载，/ 为 aiportale 暖纸墨线风格独立技术展示页，/workspace 为工作台首页，/conversations 为独立多轮对话双栏页，Sandpack 与 Three.js 均独立懒加载分包且已卸载 motion）通过 REST API + SSE + WebSocket 与后端通信；后端 Spring Boot 3.3.0 WebFlux 提供纯响应式服务，PostgreSQL 16 存储全部业务数据、AST 父子分块（kb_sections/kb_chunks）、全文词法索引（simple tsvector/GIN + pg_trgm + kb_term_df）、向量检索（pgvector 0.8+ iterative_scan）、PG 单主 Wiki、语义缓存（semantic_cache）、多轮会话、LLM 账单、评测收件箱、动态运行配置中心（runtime_configs）、站内实时客服聊天与加密开发者信封（support_chat_*/user_envelopes）及新人幸运大转盘（lucky_wheel_*），配合本地 Caffeine L1 与支持后台热切换的可选响应式 Redis L2 底座。

## 目录结构

```
DevKnowledge/
├── .env.example                 # 环境变量模板（含可选 Redis 与代码校验 tsc 路径，严禁提交真实 .env）
├── docker-compose.yml           # PG 16 + pgvector 容器，空卷自动执行 V22 基线
├── .github/workflows/
│   └── eval-gate.yml            # CI 评测门禁工作流
├── docs/
│   ├── agent-evolution/         # 架构调研、35 项深度审计、演进路线图（04）与复盘案例库（07）
│   ├── superpowers/             # 历史模块设计规范与实施计划（specs/plans）
│   └── test-data/               # 14 篇 Markdown RAG 测试文档（Android 7 + RN 7）
├── evals/                       # 评测体系目录
│   ├── datasets/                # golden-v1.jsonl（40 条）、golden-v2.jsonl（160 条，362 处原文逐字引文）、golden-regression.jsonl（2 条）、judge-calibration-100.jsonl（100 条）、Promptfoo YAML
│   ├── python/                  # generate_synthetic_testset.py（Ragas 离线合成脚本）+ requirements.txt
│   ├── reports/                 # baseline-v1.json（切分与词法检索基线）、judge-calibration-report.json（裁判校准报告）
│   ├── schemas/                 # eval-sample.schema.json
│   ├── scripts/                 # validate_dataset.mjs / code_check.mjs / calibrate_judge.mjs / export_regression_to_promptfoo.mjs
│   └── promptfooconfig.yaml     # Promptfoo 去偏裁判 + 确定性代码校验配置
├── frontend/                    # React 19 前端（Vite 6 + Tailwind v4 + Vitest + ESLint，已卸载 motion）
│   ├── package.json / vite.config.ts（manualChunks 拆分 react-vendor 与 sandpack，零 COOP/COEP）/ vitest.config.ts / eslint.config.js
│   ├── package-lock.json        # 自动生成，勿手改
│   └── src/
│       ├── App.tsx              # 全路由 + Layout React.lazy 懒加载 + 主题初始化（含 /conversations）
│       ├── api/                 # API 客户端层（统一走 client.ts）
│       │   ├── client.ts        # HTTP/SSE 封装 + 401 单飞 Refresh 队列（公开页静默清令牌）+ patch/uploadFormData/getText
│       │   ├── auth.ts          # 认证 API
│       │   ├── demos.ts         # Demo 生成（SSE，透传 cagMode/repairRound）、静态校验 verifyCode 与历史分页
│       │   ├── conversations.ts # 多轮会话 CRUD 与流式消息 / 重新生成 SSE API
│       │   ├── kb.ts            # 知识库 CRUD / 批量上传（上限 10）/ searchBm25 / reindexBm25 / getDocumentToc / getSection
│       │   ├── knowledge.ts     # 知识搜索与联网搜索
│       │   ├── settings.ts      # AI 配置 / Token / RAG 指标 / Providers
│       │   ├── embedding.ts     # Embedding 配置与用量
│       │   ├── reranker.ts      # Reranker 配置
│       │   ├── wiki.ts          # Wiki API（compileFromKb / 只读导出 / 兼容别名，复用 client.ts）
│       │   ├── skills.ts        # Skills CRUD / SSE 提取 / 推荐
│       │   ├── evalFeedback.ts  # 点赞点踩反馈 + 管理员评测收件箱 API
│       │   ├── admin.ts         # 开发者后台 API（含 /api/admin/token-usage、错误分页归档与用户 IP）
│       │   ├── runtimeConfig.ts # 动态运行配置中心、Redis 连通性测试与公开功能开关 API
│       │   ├── communication.ts # WebSocket 票据、站内双向对话与开发者信封收件箱 API
│       │   ├── luckyWheel.ts    # 新人幸运大转盘用户抽奖与管理端奖品/Key 池/发奖 API
│       │   ├── tokenGrants.ts   # 平台赞助 AI 通道与用户托管赠送 Token 额度账本 API
│       │   └── telemetry.ts     # 前端脱敏错误上报
│       ├── components/
│       │   ├── admin/           # 概览（含 LLM 四模块账单）/用户（含注册与最近登录 IP）/链路错误（含状态归档筛选）/反馈/评测收件箱/运行配置/站内通信/幸运转盘（含 AdminTokenGrantsPanel 赞助通道与额度账本）+ ErrorDetailDrawer
│       │   ├── communication/   # SupportChatWidget（站内双向实时客服浮窗）+ InboxDrawer（开发者加密信封抽屉）
│       │   ├── conversation/    # 多轮对话组件：SessionList / SessionConfigBar / MessageBubble / ReActTrace / ChatInput
│       │   ├── demo/            # SandpackPreview（@codesandbox/sandpack-react 懒加载实时预览与 2 轮自修复）
│       │   ├── effects/         # CustomSelect（纯 CSS 动效，已卸载 motion）+ ThemeToggle
│       │   ├── home/            # aiportale 风格独立展示页组件：InkPortalGraphic / BentoFeaturesSection / InteractiveShowcaseSection
│       │   ├── knowledge/       # 框架卡片 + 搜索栏 + 链接卡片
│       │   ├── layout/          # Layout（懒加载，统筹功能开关、WS 实时通道与按需挂载通信/转盘浮层）+ Header（含客服/信封角标与转盘入口）+ Sidebar（含「多轮对话」入口）
│       │   ├── skills/          # SkillCard + SkillEditor + SkillSuggestionCard
│       │   ├── tour/            # GuidedTour + tourSteps（driver.js 跨页引导）
│       │   ├── ui/              # Button/Card/Badge/ConfirmDialog/CollapsibleStep/MarkdownView（XSS 防护与非 HTTPS 复制兜底）
│       │   ├── wheel/           # LuckyWheelModal（暖纸风纯 SVG 7 扇区幸运大转盘弹窗）
│       │   ├── wiki/            # WikiGraph3D（独立懒加载）/ GraphNode / ErrorBoundary / WikiUpload（KB 派生引导卡）
│       │   ├── ClientErrorReporter.tsx
│       │   └── FeedbackDialog.tsx
│       ├── hooks/
│       │   └── useSSE.ts        # scope='demo' / 'local'，消除 O(N^2) 拷贝，完整透传四分值与章节 sources
│       ├── pages/
│       │   ├── LandingPage.tsx  # / aiportale 暖纸墨线风格独立技术展示页
│       │   ├── HomePage.tsx     # /workspace 工作台首页（含未抽奖用户新人转盘温和邀请横幅）
│       │   ├── LoginPage.tsx    # /login 登录/注册（支持安全回跳原路径，新注册成功写入转盘自动弹窗标记）
│       │   ├── KnowledgePage.tsx# /knowledge 知识搜索（同步 URL ?q=）+ 框架浏览
│       │   ├── DemoPage.tsx     # /demos SSE 生成（Auto/RAG/Wiki/CAG/实时预览/编译校验/2 轮自修复/反馈条）
│       │   ├── ConversationPage.tsx # /conversations 独立多轮对话双栏工作台
│       │   ├── SkillsPage.tsx   # /skills Skills 构建与推荐
│       │   ├── KbPage.tsx       # /kb 知识库（totalTokens/versionHash/目录树与父章节抽屉/编译入 Wiki 预估确认/BM25）
│       │   ├── WikiPage.tsx     # /wiki PG 单主 Wiki 图谱（versionTag/status/stale 只显不藏/导出 MD/3D 懒加载）
│       │   ├── AdminPage.tsx    # /admin/* 开发者后台（前端权限守卫 + eval-inbox + 懒加载 configs/comm/wheel 子页签与未读角标）
│       │   ├── RagMetricsPage.tsx
│       │   ├── SettingsPage.tsx # /settings/* 设置页
│       │   └── settings/        # AiSettings / EmbeddingSettings / RerankerSettings / RagMetrics / StorageSettings
│       ├── stores/              # authStore / communicationStore（WS 实时角标与抽屉状态）/ conversationStore（纯 Zustand 5）/ demoStore / featureConfigStore（单飞公开开关）/ notify / themeStore / tourStore
│       ├── storage/             # LocalActivityStorage
│       ├── test/                # Vitest 初始化 setup.ts 与各模块 *.test.ts(x)
│       ├── types/               # api.ts / conversation.ts / wiki.ts / skills.ts
│       └── utils/               # aiConfigEvents.ts（跨组件 AI 配置变更广播）/ conversationStreamManager.ts / reasoningSteps.ts / codeExtract.ts / errorReporting.ts / lazyWithRetry.ts / wsClient.ts（30s Ticket + 25s 心跳 + pong 超时与退避重连）
├── backend/                     # Spring Boot 3.3.0 WebFlux 后端
│   ├── pom.xml                  # 含 jtokkit 1.1.0、flexmark-all 0.64.8、jieba-analysis 1.0.2、caffeine、可选 redis-reactive、javaparser-core 3.26.2
│   └── src/main/
│       ├── java/com/devknowledge/
│       │   ├── config/          # SecurityConfig / CorsConfig（暴露追踪与导出头）/ MyBatisPlusConfig / GlobalExceptionHandler / WebSocketConfig（/api/ws/connect 路由映射）
│       │   ├── controller/      # 26 个 REST/SSE 控制器
│       │   │   ├── AuthController.java          # 注册/登录/Refresh（限流）/profile（同步提取记录客户端 IP）
│       │   │   ├── SettingsController.java      # AI 配置 / 连通性测试（15 次/分钟限流）/ Token 统计 / rag-metrics / providers
│       │   │   ├── EmbeddingConfigController.java
│       │   │   ├── RerankerConfigController.java
│       │   │   ├── KnowledgeController.java     # 框架/链接/本地搜索/Bing 搜索（限流）
│       │   │   ├── LandingPublicController.java # 公开展示页互动点击统计（限流 + 日频去重）
│       │   │   ├── DemoController.java          # Demo SSE 生成 + POST /api/demos/verify（限流）+ 分页历史
│       │   │   ├── DemoSessionController.java   # /api/demo-sessions/** 7 大多轮会话 REST/SSE 端点
│       │   │   ├── KbController.java            # 知识库 CRUD/改模型/上传/重试/TOC/父章节/LIKE 与 BM25 搜索/重建索引
│       │   │   ├── WikiController.java          # /upload(410)/显式编译与预估/页面/文档/只读导出/图谱/分析/Lint/删除
│       │   │   ├── ActivityController.java      # 用户行为记录
│       │   │   ├── SkillController.java         # Skills 手工创建/SSE提取/CRUD/导出/推荐
│       │   │   ├── EvalFeedbackController.java  # POST /api/eval-feedback 点赞点踩脱敏入箱
│       │   │   ├── AdminController.java         # 开发者后台指标/独立 Token 账单/错误分页与归档/链路/用户（含 IP）/反馈
│       │   │   ├── AdminConfigController.java   # 动态运行配置总览/批量热更新/Redis 连通性测试/重载
│       │   │   ├── RuntimeFeatureController.java# GET /api/config/features 公开功能开关
│       │   │   ├── AdminEvalInboxController.java# 评测收件箱分页/归因打标/导出 JSONL/删除
│       │   │   ├── AdminRouterPrototypeController.java # 动态路由原型库 CRUD 与热刷新
│       │   │   ├── WsTicketController.java      # POST /api/ws/ticket 签发 30s 一次性 WS 票据
│       │   │   ├── SupportChatController.java   # 用户端与管理端站内 1 对 1 双向聊天端点
│       │   │   ├── InboxController.java         # 用户端加密信封查看/一键导入 AI 配置/已读删除 + 管理端定向/广播发信与已读发件记录清理
│       │   │   ├── LuckyWheelController.java    # 用户端转盘状态/抽奖 + 管理端奖项 CRUD/Key 池导入/中奖发奖
│       │   │   ├── PlatformTokenGrantController.java # 用户端 /api/grants/my + 管理端平台赞助通道与托管额度账本 API
│       │   │   ├── EvalInternalController.java  # @Profile("eval") 内部同步评测入口
│       │   │   ├── FeedbackController.java      # 公开用户意见反馈（限流）
│       │   │   └── TelemetryController.java     # 公开前端脱敏错误上报（限流）
│       │   ├── service/         # 业务服务层
│       │   │   ├── AuthService.java / AiConfigService.java
│       │   │   ├── EmbeddingConfigService.java / EmbeddingService.java（单例 2MB WebClient/Matryoshka/退避重试/缓存）
│       │   │   ├── EmbeddingUsageService.java
│       │   │   ├── RerankerConfigService.java / RerankerService.java（单例 2MB WebClient/4s 超时/1024t 护头截断/缓存）
│       │   │   ├── TokenCounterService.java     # 单例 JTokkit BPE Token 计数（含 toolCalls/toolCallId）
│       │   │   ├── LlmUsageService.java         # 统一 LLM 用量（demo/wiki/skills/router）
│       │   │   ├── EvalBadcaseService.java      # 反馈与弱信号脱敏入箱/打标/JSONL 导出
│       │   │   ├── KnowledgeService.java / WebSearchService.java
│       │   │   ├── DemoService.java             # Auto 路由 + RAG/Wiki/CAG/Skill + repairRound 硬限 + 结构化轨迹
│       │   │   ├── DemoSessionService.java / DemoMessageService.java # 多轮会话管理、分布式单飞锁 409 与无损重生成
│       │   │   ├── QueryRewriterService.java    # 多轮指代消解查询改写（保留代码符号，3s 超时降级）
│       │   │   ├── KbService.java               # 父子拆表落库/version_hash 刷新/pgvector 事务/semantic_cache/删文标 Wiki stale
│       │   │   ├── FileParserService.java       # 大文件缓冲与 DOCX getBodyElements 表格转 Markdown
│       │   │   ├── MarkdownChunker.java         # Flexmark TablesExtension + JTokkit 分层 AST 切分（toc_tree/父节/子块）
│       │   │   ├── RawFileStorageService.java / JiebaSegmenter.java / RrfRanker.java（可配置加权融合）
│       │   │   ├── RequestTiming.java / RequestObservabilityService.java
│       │   │   ├── NotificationService.java / SensitiveDataSanitizer.java
│       │   │   ├── AdminService.java / AdminHousekeepingService.java
│       │   │   ├── WikiFileService.java / WikiGraphService.java / WikiIngestService.java（PG 单主+行锁合并）
│       │   │   ├── WikiLlmService.java / WikiRetrievalService.java（PG 混合+1-Hop+回查父节）
│       │   │   └── ActivityService.java / SkillService.java / SkillStepService.java
│       │   │       / SkillSuggestionService.java / SkillExtractionService.java
│       │   ├── service/ai/      # 标准 ReAct Harness 与上下文工程
│       │   │   ├── AiProviderAdapter.java / AiProviderFactory.java / ToolCall.java
│       │   │   ├── OpenAiCompatibleAdapter.java # 标准 tool_call_id/reasoning_content 精准保真/取消态记账/completeStructured
│       │   │   ├── LlmUsageCapture.java         # 上游真实 usage 与兜底快照
│       │   │   ├── ReActAgent.java              # 纯 Reactor 并发工具原序回注 + runWithHistory + 防交替死循环
│       │   │   ├── ContextOrchestrator.java     # KV Cache 稳定前缀 + JTokkit 70% 水位折叠与原子组 Compaction
│       │   │   ├── StructuredOutputHelper.java  # json_schema → json_object → 清理重试三级结构化输出降级
│       │   │   ├── DemoToolProvider.java        # 非阻塞工具：search_knowledge_links + search_kb
│       │   │   └── AiChunk.java / AiChunkType.java / AiFunction.java / ToolHandler.java
│       │   ├── service/router/  # L0→L1→L3→Fallback 六路意图路由漏斗
│       │   │   ├── IntentTarget.java            # 6 路枚举（kb_rag/wiki_graph/exact_search/agent_demo_tool/direct_llm/clarify_or_refuse）
│       │   │   ├── RoutePlan.java               # 路由决策 DTO 与 SSE payload 序列化
│       │   │   ├── RuleRouter.java              # L0 安全护栏/Slash/正则确定性路由
│       │   │   ├── SemanticIntentRouter.java    # L1 单飞异步预热原型缓存 + TF-IDF 降级 + 2s 超时与用量计量
│       │   │   ├── LlmStructuredRouter.java     # L3 复用 StructuredOutputHelper 轻量模型分流与 router 用量记账
│       │   │   └── IntentRouterService.java     # 响应式串联与指标快照
│       │   ├── service/search/  # 统一预处理、双 Profile 词法 SPI 与统一检索网关
│       │   │   ├── UnifiedTextPreprocessor.java # 单例 Jieba + 自定义技术词典 + 代码双轨拆分 + 符号转写
│       │   │   ├── LexicalSearchRepository.java # 双 Profile 词法检索 SPI
│       │   │   ├── PgNativeLexicalSearchRepository.java  # 默认 PG16 原生 setweight + kb_term_df + 锚定 UNION
│       │   │   ├── DockerBm25LexicalSearchRepository.java# 预留 @Profile("docker-bm25") pg_textsearch / VectorChord-BM25
│       │   │   └── UnifiedRetrievalService.java # 四分值解耦/分档门控/按 section_id 回填父章节统一网关
│       │   ├── service/sandbox/ # 零 RCE 代码静态校验沙箱
│       │   │   └── CodeVerificationService.java # Java 17 JavaParser+javac(-proc:none) + TS/TSX tsc --noEmit + 最小 ambient.d.ts
│       │   ├── service/config/  # 动态运行配置中心
│       │   │   ├── RuntimeConfigReader.java     # 零耦合动态配置读取接口（供安全/AI/路由/RAG/转盘模块热读）
│       │   │   └── DynamicConfigService.java    # DB 覆盖 + Environment 回退 + 密钥黑名单 + AES 加密 + 前缀监听器推送
│       │   ├── service/redis/   # 本地 Caffeine L1 + 可选响应式 Redis L2、热切换管理器与 Stream 队列
│       │   │   ├── RedisInfraConfig.java        # app.redis.enabled=false 零连接排除自动配置
│       │   │   ├── DynamicRedisManager.java     # 无锁串行 Redis 热启停/热重连、老连接销毁与 2s 临时池 PING 测试
│       │   │   ├── ReactiveCacheClient.java     # Caffeine AsyncCache 单飞 + volatile 热切 Lettuce L2/分布式锁（优雅降级本地锁）
│       │   │   ├── RedisStreamQueue.java        # volatile 热切 XGROUP/XREADGROUP/XACK/XAUTOCLAIM/DLQ 封装
│       │   │   └── LocalBoundedStreamQueue.java # 无 Redis 时的有界内存队列降级实现
│       │   ├── service/ws/      # 实时 WebSocket 推送基础设施
│       │   │   ├── RealtimeEventPublisher.java  # 跨模块推送接口（pushToUser / pushToAdmins / isUserOnline）
│       │   │   ├── WsSessionRegistry.java       # 用户多标签页与在线管理员会话注册表（有界 Sink + 并发安全发射）
│       │   │   └── AppWebSocketHandler.java     # /api/ws/connect Origin CSWSH 校验 + 30s 一次性票据原子消费 + 25s ping/pong
│       │   ├── service/chat/    # 站内双向客服聊天
│       │   │   └── SupportChatService.java      # 会话管理、消息落库、未读统计与 chat.message/chat.read（含 readAt）实时广播
│       │   ├── service/inbox/   # 开发者信封收件箱
│       │   │   ├── EnvelopeDeliveryService.java # 跨模块同步信封投递接口（供转盘与后台共用）
│       │   │   ├── EnvelopeDeliverRequest.java  # 信封投递载荷 DTO
│       │   │   └── InboxService.java            # 列表零解密、AES-256-GCM 凭据加密/显式解密、一键导入 AI 配置、定向/全员派发与双侧已读软删/互删物理清理
│       │   ├── service/wheel/   # 新人幸运大转盘
│       │   │   └── LuckyWheelService.java       # SecureRandom 加权抽奖、UNIQUE(user_id) 防重、IP 日限、托管通道/Key 池自动与手动信封发奖
│       │   ├── service/grant/   # 平台赞助通道与托管赠送 Token 额度账本（方案 2）
│       │   │   └── PlatformTokenGrantService.java # 赞助通道加密管理、归属/有效期/余额强校验、并发在途槽限流与原子扣费
│       │   ├── security/        # 安全与观测基础设施
│       │   │   ├── JwtTokenProvider.java        # access/refresh type 强区分 JWT
│       │   │   ├── JwtAuthenticationFilter.java # 安全链单次注册过滤器（无 @Component）
│       │   │   ├── EncryptionService.java       # 独立 AES 主密钥加解密 + optional AES_LEGACY_KEY
│       │   │   ├── AesUtil.java                 # AES-256-GCM 原语与脱敏
│       │   │   ├── OutboundUrlValidator.java    # SSRF 校验（boundedElastic 执行，动态读取 OUTBOUND_ALLOW_FAKE_IP 与白名单）
│       │   │   ├── IpRateLimiter.java           # 公开/认证/校验接口内存 IP 滑动窗口限流与动态代理头客户端 IP 提取
│       │   │   ├── AdminAccessService.java      # 邮箱白名单鉴权
│       │   │   └── RequestObservabilityFilter.java
│       │   ├── mapper/          # 44 个 MyBatis Plus Mapper（含 PlatformAiChannel/UserTokenGrant/RuntimeConfig/SupportChat*/UserEnvelope/LuckyWheel*/RouterPrototype/LandingFunClick）
│       │   ├── model/           # 实体与 TypeHandler（含 UuidArrayTypeHandler / UuidTypeHandler / PgJsonbTypeHandler / VectorTypeHandler）
│       │   └── dto/             # 请求/响应 DTO（含托管额度、运行配置、错误归档、聊天信封、转盘、多轮会话、代码校验与四分值 KbChunkSearchResult）
│       └── resources/
│           ├── application.yml
│           ├── logback-spring.xml
│           ├── dict/dev-tech-dict.txt           # 统一技术词典
│           ├── db/baseline/V22__baseline_schema.sql # 空白库基线（跳过 V18 zhparser）
│           └── db/migration/    # Flyway 迁移脚本（V1-V34，已提交脚本禁止修改；V34 新增 user_envelopes 双侧软删列与活跃部分索引）
├── logs/                        # 应用日志（gitignore）
├── raw_files/                   # KB 上传原始文件（gitignore）
├── wiki_vault/                  # Wiki 兼容导出目录（gitignore，PG 为单主）
├── 进度.md                      # 开发进度记录
└── CODE_MAP.md                  # 本文件
```

## 关键文件

| 文件 | 重要性 | 说明 |
|---|---|---|
| frontend/src/api/client.ts | ★★★ | 统一 HTTP/SSE 封装、401 单飞 Refresh 队列、公开页静默清令牌、patch/uploadFormData/getText |
| frontend/src/hooks/useSSE.ts | ★★★ | 作用域隔离 SSE Hook（零 O(N^2) 拷贝、透传四分值与章节 sources） |
| frontend/src/utils/reasoningSteps.ts | ★★★ | DemoPage 与 ConversationPage 共享轨迹解析器（兼容新 JSON 与旧字符串，按 toolCallId 精确匹配） |
| frontend/src/components/demo/SandpackPreview.tsx | ★★☆ | @codesandbox/sandpack-react 独立懒加载实时预览与 2 轮自修复诊断条 |
| frontend/src/pages/LandingPage.tsx | ★★☆ | aiportale 暖纸墨线风格独立技术展示页（手绘 SVG 传送门 + Bento + 交互视窗 + 手风琴） |
| frontend/src/pages/ConversationPage.tsx | ★★★ | /conversations 独立多轮对话双栏工作台（会话 CRUD、消解徽章、无损重生成、CAG、代码校验） |
| frontend/src/pages/DemoPage.tsx | ★★★ | Auto 路由、RAG/Wiki/CAG/Skill、实时预览、编译校验、2 轮自修复、👍/👎 反馈条 |
| frontend/src/components/ui/MarkdownView.tsx | ★★☆ | 安全 Markdown 渲染（rehype-sanitize 协议白名单 + wikilinks + 非 HTTPS 复制兜底） |
| backend/.../security/EncryptionService.java | ★★★ | 独立 AES 主密钥加解密（与 JWT_SECRET 解耦，支持 legacyKey） |
| backend/.../security/OutboundUrlValidator.java | ★★★ | 出站 URL SSRF 校验（含 198.18/15 Fake-IP 开关） |
| backend/.../service/ai/ReActAgent.java | ★★★ | 纯 Reactor 并发工具原序回注 + runWithHistory + 取消实时传播与防交替死循环 |
| backend/.../service/ai/ContextOrchestrator.java | ★★★ | KV Cache 稳定前缀 + JTokkit 70% 水位折叠与原子组 Compaction |
| backend/.../service/ai/StructuredOutputHelper.java | ★★☆ | json_schema → json_object → 清理重试三级降级结构化输出辅助器 |
| backend/.../service/DemoSessionService.java | ★★★ | 多轮会话编排、分布式单飞锁 409、无损 regenerate 原子替换与 CAG/repairRound 治理 |
| backend/.../service/QueryRewriterService.java | ★★☆ | 多轮指代消解查询改写（保留代码符号，3s 超时降级） |
| backend/.../service/MarkdownChunker.java | ★★★ | Flexmark TablesExtension + JTokkit 单次 AST 遍历产出 toc_tree / kb_sections / kb_chunks |
| backend/.../service/search/LexicalSearchRepository.java | ★★★ | 双 Profile 词法检索 SPI（PG16 原生默认 + 预留 docker-bm25） |
| backend/.../service/search/UnifiedRetrievalService.java | ★★★ | 四分值解耦、子块精排回填父章节、分档门控统一检索网关 |
| backend/.../service/sandbox/CodeVerificationService.java | ★★★ | 零 RCE Java 17（JavaParser+javac -proc:none）与 TS/TSX（tsc --noEmit）静态校验 |
| backend/.../service/redis/ReactiveCacheClient.java | ★★☆ | Caffeine L1 单飞 + 支持热切换的 Lettuce L2 缓存与分布式锁（默认零 Redis 优雅降级） |
| backend/.../service/config/DynamicConfigService.java | ★★★ | 动态运行配置中心（DB 覆盖 + 环境变量回退 + 密钥黑名单 + AES 加密 + 前缀监听器热生效） |
| backend/.../service/redis/DynamicRedisManager.java | ★★☆ | 后台动态 Redis 热启停/热重连管理与 2s 临时池 PING 连通性测试 |
| backend/.../service/ws/AppWebSocketHandler.java | ★★☆ | /api/ws/connect Origin CSWSH 校验 + 30s 一次性票据原子消费 + 25s ping/pong 保活 |
| backend/.../service/inbox/InboxService.java | ★★☆ | 开发者加密信封收件箱（列表零解密、AES-256-GCM 凭据揭示、一键导入 AI 配置、实时推送与双侧已读软删/互删清理） |
| backend/.../service/wheel/LuckyWheelService.java | ★★☆ | 新人幸运大转盘加权抽奖、UNIQUE(user_id) 防重、IP 日限与托管通道/Key 池自动与手动信封发奖 |
| backend/.../service/grant/PlatformTokenGrantService.java | ★★★ | 平台赞助 AI 通道加密管理与用户托管赠送 Token 额度账本（零主 Key 暴露、402 耗尽拦截、429 并发限流与原子扣费） |
| backend/.../service/router/IntentRouterService.java | ★★★ | L0→L1→L3→Fallback 六路意图路由编排器 |
| backend/.../service/LlmUsageService.java | ★★☆ | 全模块 LLM Token 账单（独立于 Embedding 用量） |
| backend/.../service/EvalBadcaseService.java | ★★☆ | 线上反馈与弱信号脱敏入箱、归因打标与 JSONL 导出 |
| backend/src/main/resources/db/migration/ | ★★☆ | Flyway 迁移脚本 V1–V34（V34 新增 user_envelopes 双侧独立软删时间戳列及活跃列表部分索引，后续新增从 V35 起） |

## 核心数据流

### 多轮对话与 Demo 生成（Auto 路由 + 上下文工程 + 代码自修复）
```
前端 DemoPage / ConversationPage → POST /api/demos/generate 或 POST /api/demo-sessions/{id}/messages (SSE)
  → 鉴权 + 同会话单飞锁 409 + repairRound(0..2) 硬限校验
  → 多轮追问命中指代词时经 QueryRewriterService 改写查询并强制保留代码符号
  → cagMode=true 时验权校验 <=48K Tokens 按 id ASC 确定性拼接并缓存前缀；否则走 IntentRouterService（L0→L1→L3→Fallback）与 UnifiedRetrievalService
  → ContextOrchestrator 固化 KV Cache 前缀（reference_data 尾置且不入历史）+ JTokkit 70% 水位折叠与原子组 Compaction
  → ReActAgent（纯 Reactor 并发工具原序回注 + 取消实时断开上游连接并补记取消态用量）
  → 推送 route / warning / sources（含四分值与章节）/ thought / tool_call(JSON) / tool_result(JSON) / text / metadata / error / done
  → 正常完成于 boundedElastic 落库 demo_messages / demos / rag_metrics / llm_usage（regenerate 仅成功时事务原子替换）
  → 前端按需懒加载 SandpackPreview 实时预览或调用 POST /api/demos/verify 静态校验，报错回传最多 2 轮自动修复
```

### 知识库 AST 父子拆表入库与混合检索
```
上传（单文件 / 批量上限 10）→ RawFileStorageService（文件名预检防穿越）
  → 有界线程池解析（FileParserService 含 DOCX 表格 → MarkdownChunker AST 单次遍历）
  → 事务按先删 chunks → 后删 sections → 先插 sections(1024-1536t) → 后插 chunks(256-384t, overlap) 落库，同步写入 toc_tree / total_tokens / kb_term_df 并刷新 knowledge_bases.version_hash
  → EmbeddingService 批量向量化（单例 2MB WebClient、Matryoshka 白名单、index 重排与 429/5xx 退避重试）→ pgvector kb_chunks

混合检索（KbService / UnifiedRetrievalService）：
  → 优先查 semantic_cache（余弦 >= 0.96 且 version_hash + embedding_model 一致）
  → 词法通道：LexicalSearchRepository SPI（默认 PG16 setweight + kb_term_df + LIMIT 前双通道锚定 UNION）
  → 向量通道：只读事务内 SET LOCAL hnsw.iterative_scan='relaxed_order' + max_scan_tuples=20000
  → 可配置加权 RRF 融合 + Reranker 精排（单例 WebClient、4s 超时、1024t 护头截断、保留四独立分值）
  → Top-K 后按非空 section_id 批量去重回查 kb_sections 注入完整父块给 LLM（sources 保留子块摘要）
```

### PG 单主 Wiki 派生视图与血缘一致性
```
知识库文档就绪 → GET /api/wiki/compile/{kbDocId}/estimate（预估 Token 防静默扣费）
  → POST /api/wiki/compile/{kbDocId}（锁外 LLM StructuredOutputHelper 抽取 + 事务内字典序 FOR UPDATE 行锁合并）
  → 写入 PG wiki_entities.compiled_content / version_tag / status / tsv / embedding 与 wiki_entity_sources 血缘表
  → 删除 KB 文档或知识库前，前置将关联 wiki_entities 置 stale=TRUE（WikiPage 只显不藏）
  → WikiRetrievalService：PG 词法+向量 RRF Top-3 种子 + 单 SQL 1-Hop Top-6 扩展 + 回查 kb_sections
```

### 线上反馈与离线评测飞轮
```
DemoPage / ConversationPage 👍/👎 → POST /api/eval-feedback（或自动弱信号钩子）
  → EvalBadcaseService 脱敏写入 eval_badcase_inbox
  → /admin/eval-inbox 归因打标（PATCH）与导出 JSONL（POST /export）
  → evals/datasets/ + export_regression_to_promptfoo.mjs + evals/promptfooconfig.yaml → EvalInternalController（@Profile("eval")）
```

### 动态运行配置热生效与站内实时通信 / 幸运大转盘
```
/admin/configs → PUT /api/admin/configs → DynamicConfigService 落库 runtime_configs（敏感项 AES-256-GCM 加密）
  → 即时刷新内存并触发监听器（DynamicRedisManager 热切 Redis L2 / OutboundUrlValidator / IpRateLimiter / AI / Router / RAG）
  → 前端 Layout 挂载拉取 GET /api/config/features 更新 featureConfigStore 控制顶栏客服/信封/转盘入口可见性

登录后 Layout → POST /api/ws/ticket 换取 30s 一次性票据 → WS /api/ws/connect?ticket=...（Origin + 原子单次消费 + 25s ping/pong）
  → SupportChatWidget ↔ SupportChatController ↔ AdminChatInboxSection 实时双向推送 chat.message / chat.read
  → LuckyWheelModal（新注册自动弹出或 HomePage/Header 触发）→ POST /api/lucky-wheel/spin
  → Key 池（SKIP LOCKED）/ 兜底 Key 自动调用 EnvelopeDeliveryService 加密投递至 user_envelopes（无可用 Key 则落 PENDING 由 /admin/wheel 手动发奖）
  → WebSocket 实时推送 inbox.new → Layout 温和 Toast 提示 + Header 信封角标 → InboxDrawer 显式 reveal 或一键导入 AI 配置
```

## 常见修改场景

| 场景 | 涉及文件 |
|---|---|
| 新增 API 端点 | controller/ + service/ + 前端 api/ + pages/ + 同步 api-docs.md |
| 新增数据库表 | model/ + mapper/ + db/migration/V34__xxx.sql |
| 修改平台赞助通道与托管 Token 额度 | service/grant/PlatformTokenGrantService + PlatformTokenGrantController + AiConfigService + OpenAiCompatibleAdapter + tokenGrants.ts + AdminTokenGrantsPanel |
| 修改动态配置与 Redis 热切换 | service/config/ + service/redis/DynamicRedisManager + AdminConfigController + AdminRuntimeConfigSection + featureConfigStore |
| 修改 WebSocket / 聊天 / 信封 | service/ws/ + service/chat/ + service/inbox/ + wsClient.ts + communicationStore + SupportChatWidget / InboxDrawer / AdminChatInboxSection |
| 修改新人幸运大转盘 | service/wheel/LuckyWheelService + LuckyWheelController + LuckyWheelModal + AdminLuckyWheelSection + Layout / HomePage / LoginPage |
| 修改后台错误归档与用户 IP | AdminController / AdminService / AuthService / IpRateLimiter + AdminTracesSection / ErrorDetailDrawer / AdminUsersSection |
| 修改 ReAct 与上下文工程 | service/ai/（OpenAiCompatibleAdapter / ReActAgent / ContextOrchestrator / StructuredOutputHelper） |
| 修改多轮对话与改写 | DemoSessionController / DemoSessionService / QueryRewriterService + ConversationPage / conversationStore |
| 修改意图路由 | service/router/ + IntentRouterAccuracyTest |
| 修改 AST 切分与检索 | MarkdownChunker / FileParserService / service/search/ + KbService / KbChunkMapper / OfflineEvalBaselineTest |
| 修改 PG 单主 Wiki | WikiController / WikiIngestService / WikiRetrievalService + WikiPage |
| 修改代码校验与沙箱 | service/sandbox/CodeVerificationService + SandpackPreview / codeExtract |
| 修改缓存与异步队列 | service/redis/（RedisInfraConfig / ReactiveCacheClient / RedisStreamQueue） |
| 修改 Token 统计与评测 | TokenCounterService / LlmUsageService / EvalBadcaseService + evals/ |
| 修改认证与安全 | security/ + SecurityConfig.java |
