# backend — AI 开发指南

先读根 CLAUDE.md 的硬性规则，再读本文件。模块落点以 CODE_MAP.md 为准。

## 适用场景

Controller、Service、Mapper、AI 适配层、意图路由、统一检索、RAG、LLM 用量计量、评测反馈与收件箱、安全、Flyway。

## 约定

- 分层：controller/ → service/ → mapper/ → PostgreSQL。DTO 放 dto/，实体与 TypeHandler 放 model/（含 PgJsonbTypeHandler、UuidArrayTypeHandler、VectorTypeHandler）。
- 响应式与非阻塞：WebFlux 线程里禁止阻塞 IO。MyBatis Plus、文件解析、同步外部 HTTP 调用必须包装 boundedElastic()；ToolHandler 返回 Mono，禁止在 Reactor 链路调 block()；流式编排使用纯 Reactor 链确保下游取消实时传播到上游 HTTP 连接。
- 安全收口：
  - API Key 仅通过 security/EncryptionService.java（独立 AES_MASTER_KEY，支持 AES_LEGACY_KEY 兼容旧密文）加解密与脱敏，严禁复用 JWT_SECRET。
  - JWT 强制区分 type=access 与 type=refresh；Controller 统一从 ReactiveSecurityContextHolder 提取已认证 userId（未登录 401）；Admin 端点叠加 AdminAccessService.isAdmin 邮箱白名单强校验（403）。
  - 第三方自定义 Base URL 发起请求前必须经 security/OutboundUrlValidator.java 校验（本地代理 TUN/Fake-IP 198.18.0.0/15 可按需设 OUTBOUND_ALLOW_FAKE_IP=true）。
  - 公开端点（联网搜索、本地搜索、错误上报、用户反馈）必须经 security/IpRateLimiter.java 限流。
  - 内部离线评测端点 EvalInternalController 仅在 @Profile("eval") 下激活，默认环境不暴露。
- Flyway 迁移：当前最新为 V24__create_llm_usage_and_eval_inbox.sql（V23 修复外键与索引，V24 新增 llm_usage、eval_badcase_inbox、清理 V3 english 触发器并启用 pg_trgm）。表结构变更必须新增 V25__xxx.sql 及之后的脚本，**禁止修改已提交脚本**，保持 clean-disabled=true。空白 PG 16 环境通过 db/baseline/V22__baseline_schema.sql 初始化以跳过 V18 zhparser。
- AI 与 ReAct 层：service/ai/（Adapter / ReActAgent / AiChunk / LlmUsageCapture）。DemoToolProvider 真实注册的非阻塞工具为常驻 search_knowledge_links 与按需挂载 search_kb。
- 意图路由与统一检索：多级路由在 service/router/（L0 规则 → L1 语义 → L3 LLM → Fallback，6 路目标）；全站中文+代码双轨预处理复用单例 service/search/UnifiedTextPreprocessor.java（加载 dict/dev-tech-dict.txt）；跨源检索收口在 service/search/UnifiedRetrievalService.java。
- Token 与评测闭环：Token 估算兜底走单例 TokenCounterService（com.knuddels:jtokkit:1.1.0）；LLM 全模块（demo/wiki/skills/router）用量写入 LlmUsageService（llm_usage 表），严禁与 embedding_usage 混加；线上点赞/点踩与弱信号经 EvalBadcaseService 脱敏入箱。
- 接口路径与字段以根目录 api-docs.md 为准；改了契约要同步文档。

## 自检

改 Java / 测试后必须 mvn test（注意 EmbeddingRequestTest 依赖环境变量，缺失时按预期 Skip）。只改 application.yml 或新 Flyway 脚本时至少 mvn compile。
