# backend — AI 开发指南

先读根 CLAUDE.md 的硬性规则，再读本文件。模块落点以 CODE_MAP.md 为准。

## 适用场景

Controller、Service、Mapper、AI Harness 与上下文工程、多轮对话与改写、意图路由、AST 父子分块与统一检索、PG 单主 Wiki、代码静态校验沙箱、本地缓存与可选响应式 Redis、LLM 用量计量、评测收件箱、安全、Flyway。

## 约定

- 分层：controller/ → service/ → mapper/ → PostgreSQL。DTO 放 dto/，实体与 TypeHandler 放 model/（含 PgJsonbTypeHandler、UuidArrayTypeHandler、UuidTypeHandler、VectorTypeHandler）。
- 响应式与非阻塞：WebFlux 线程里禁止阻塞 IO。MyBatis Plus、文件解析、Embedding/Reranker DNS 校验与外部 HTTP、CodeVerificationService 编译与 tsc 子进程均必须包装 boundedElastic()；ToolHandler 返回 Mono，禁止在 Reactor 链路调 block()；流式编排使用纯 Reactor 链确保下游取消实时传播到上游 HTTP 连接并在取消态补记 LLM 用量。
- 安全收口：
  - API Key 仅通过 security/EncryptionService.java（独立 AES_MASTER_KEY，支持 AES_LEGACY_KEY 兼容旧密文）加解密与脱敏，严禁复用 JWT_SECRET。
  - JWT 强制区分 type=access 与 type=refresh；Controller 统一从 ReactiveSecurityContextHolder 提取已认证 userId（未登录 401）；Admin 端点叠加 AdminAccessService.isAdmin 邮箱白名单强校验（403）。
  - 第三方自定义 Base URL 发起请求前必须经 security/OutboundUrlValidator.java 在 boundedElastic 内校验（本地代理 TUN/Fake-IP 198.18.0.0/15 可按需设 OUTBOUND_ALLOW_FAKE_IP=true）。
  - 公开端点（联网搜索、本地搜索、错误上报、用户反馈）及认证端点（/api/auth/*）、代码校验端点（POST /api/demos/verify）均经 security/IpRateLimiter.java 限流。
  - 内部离线评测端点 EvalInternalController 仅在 @Profile("eval") 下激活，默认环境不暴露。
  - 代码校验沙箱 CodeVerificationService 严禁执行用户代码进程或 Shell 字符串；Java 校验强制传入 -proc:none -implicit:none -classpath "" 防 AnnotationProcessor RCE 与宿主类泄露，源码限 64KB 且强制文件名白名单。
- Flyway 迁移：当前最新为 V26__upgrade_chunks_hierarchy_and_wiki_vectors.sql（V23 修复外键与索引；V24 新增 llm_usage、eval_badcase_inbox、清理 V3 english 触发器并启用 pg_trgm；V25 新增 demo_sessions、demo_messages、demos 会话外键与 idx_error_reports_request_id；V26 新增 knowledge_bases.version_hash、kb_documents.toc_tree/total_tokens、kb_sections 父章节物理拆表、kb_chunks 外键与 metadata、kb_term_df、wiki_entities PG 单主存储与向量/tsv、wiki_entity_sources 血缘表、semantic_cache 及 rag_metrics.max_rerank_score）。表结构变更必须新增 V27__xxx.sql 及之后的脚本，**禁止修改已提交脚本**，保持 clean-disabled=true。空白 PG 16 环境通过 db/baseline/V22__baseline_schema.sql 初始化以跳过 V18 zhparser。
- AI Harness 与上下文工程：service/ai/（OpenAiCompatibleAdapter / ReActAgent / ToolCall / ContextOrchestrator / StructuredOutputHelper / AiChunk / LlmUsageCapture）。支持标准 tool_call_id + role=tool、多厂商 reasoning_content 精准保真、单轮并发工具原序回注、KV Cache 稳定前缀与 JTokkit 70% 水位折叠/原子组 Compaction、以及 json_schema → json_object → 安全清理重试三级结构化输出降级；DemoToolProvider 常驻非阻塞 search_knowledge_links 与按需 search_kb。
- 多轮对话与改写：DemoSessionController（/api/demo-sessions/**）、DemoSessionService（单飞互斥锁 409、无损 regenerate 原子替换、cagMode 48K 全库精读与 repairRound 0..2 硬限）、DemoMessageService、QueryRewriterService（指代消解保留代码符号，3s 超时降级）。
- 意图路由、AST 分块与统一检索：多级路由在 service/router/（L0 规则 → L1 语义异步预热 → L3 LLM → Fallback，6 路目标）；MarkdownChunker（Flexmark TablesExtension + JTokkit 单次遍历产出 toc_tree/kb_sections/kb_chunks）与 FileParserService（DOCX getBodyElements 表格转 Markdown）；service/search/ 收口 UnifiedTextPreprocessor（dict/dev-tech-dict.txt）、LexicalSearchRepository 双 Profile SPI（默认 PgNativeLexicalSearchRepository，预留 docker-bm25 的 DockerBm25LexicalSearchRepository）与 UnifiedRetrievalService（四分值解耦、子块精排按 section_id 去重回查父块、按通道分档门控）；向量查询在只读事务内设置 SET LOCAL hnsw.iterative_scan='relaxed_order'。
- PG 单主 Wiki：收编为 KB 派生视图（/api/wiki/upload 与 /upload-vault 返回 410 Gone，显式 POST /api/wiki/compile/{kbDocId} 与 GET /api/wiki/export）；wiki_entities.compiled_content 为单主存储并由行锁保护 (user_id, normalized_name) 增量合并，KbService 删文/删库前先经 wiki_entity_sources 将关联实体标 stale=TRUE；WikiRetrievalService 走 PG 混合检索 Top-3 种子 + 单 SQL 1-Hop 扩展。
- 缓存与异步队列：service/redis/（RedisInfraConfig / ReactiveCacheClient / RedisStreamQueue / LocalBoundedStreamQueue）。默认 app.redis.enabled=false 排除 Spring Data Redis 自动配置（零 6379 连接），自动优雅降级为 Caffeine L1 缓存、本地锁与有界内存队列；配合 PG semantic_cache（绑定 kb_version_hash + embedding_model 失效）。
- 代码校验沙箱：service/sandbox/CodeVerificationService.java（Java 17 JavaParser + javac -proc:none 与 TS/TSX/RN tsc --noEmit + 最小 ambient.d.ts，缺 tsc 优雅 skipped=true）。
- Token 与评测闭环：Token 估算兜底走单例 TokenCounterService（com.knuddels:jtokkit:1.1.0）；LLM 全模块（demo/wiki/skills/router）用量写入 LlmUsageService（llm_usage 表），严禁与 embedding_usage 混加；线上点赞/点踩与弱信号经 EvalBadcaseService 脱敏入箱。
- 接口路径与字段以根目录 api-docs.md 为准；改了契约要同步文档。

## 自检

改 Java / 测试后必须 mvn test（注意 EmbeddingRequestTest 依赖环境变量，缺失时按预期 Skip）。只改 application.yml 或新 Flyway 脚本时至少 mvn compile。
