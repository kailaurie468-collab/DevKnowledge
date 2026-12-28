# DevKnowledge — AI 开发指南

响应语言：中文

## 项目概述

全栈知识平台：知识搜索、多级意图路由、标准 ReAct Agent Harness、多轮对话与指代消解、AI Demo 生成与代码沙箱校验（Sandpack + 零 RCE 静态编译校验）、知识库 AST 父子拆表混合检索与显式 CAG、PG 单主 LLM Wiki 知识图谱、Skills 构建、评测收件箱与离线评测门禁。前后端分离——前端 React 19 SPA（/ 为 aiportale 暖纸墨线风格独立技术展示页，/workspace 为工作台首页，/conversations 为多轮对话双栏工作台）通过 REST + SSE 调后端；后端 Spring Boot 3.3 WebFlux + PostgreSQL 16（simple tsvector/GIN + pg_trgm + pgvector 0.8+）+ Caffeine / 可选响应式 Redis。

> AGENTS.md 是本文件的 symlink，供 Codex 等 Agent 读取同一套仓库规则，请勿破坏符号链接。个人偏好写入 CLAUDE.local.md（已 gitignore），不要写进本文件。不要把一次性需求、调试记录、长流程说明写进根 CLAUDE.md。

---

## 目录速查

| 想做的事 | 去哪里 |
|---|---|
| 不确定模块 / 文件落点 | CODE_MAP.md |
| 前后端接口契约（REST + SSE） | api-docs.md |
| 演进调研、审计报告与路线图 | docs/agent-evolution/ |
| 已有模块的设计文档 / 实施计划 | docs/superpowers/specs/、docs/superpowers/plans/ |
| RAG 测试文档（14 篇：Android 7 + RN 7） | docs/test-data/ |
| 评测集、Schema 与 Promptfoo/CI 门禁 | evals/、.github/workflows/eval-gate.yml |
| 开发进度备忘 | 进度.md |
| 数据库迁移（当前最新 V27） | backend/src/main/resources/db/migration/ |
| 空白库初始化基线（跳过 V18 zhparser） | backend/src/main/resources/db/baseline/V22__baseline_schema.sql |
| 运行时配置与环境变量模板 | backend/src/main/resources/application.yml、.env.example、docker-compose.yml |

---

## 分层上下文

根 CLAUDE.md 只保留全局规则和导航。进入具体目录后，优先读取该目录下的 CLAUDE.md：

| 目录 | 先读什么 | 适用场景 |
|---|---|---|
| frontend/ | frontend/CLAUDE.md | 页面、组件、SSE、Zustand、API 客户端、Vitest / ESLint |
| backend/ | backend/CLAUDE.md | Controller / Service / AI / Router / RAG / Eval / 安全 / Flyway |

没有目录级 CLAUDE.md 时，先读 CODE_MAP.md，再按任务命中的文件继续下钻。

---

## 硬性规则

1. **凭据不明文 & 密钥解耦**：API Key 存储必须走独立 EncryptionService（AES_MASTER_KEY，AES-256-GCM，与 JWT_SECRET 彻底解耦，可选 AES_LEGACY_KEY 兼容存量密文）；返回前端只允许脱敏。禁止把真实密钥、JWT_SECRET、数据库密码写进文档、测试代码或提交到 git。
2. **已提交的 Flyway 脚本不可修改**（校验和会失败）。表结构变更只能新增 V28__xxx.sql 及之后的脚本（当前最新 V27），并同步改 model/ + mapper/。禁止启用 clean-on-validation-error，保持 clean-disabled=true。
3. **WebFlux 禁止阻塞调用**：MyBatis Plus、文件解析、Embedding/Reranker HTTP 调用、代码静态编译与 tsc 子进程等阻塞操作必须用 Schedulers.boundedElastic() 包装；ReAct 工具处理器（ToolHandler）必须保持非阻塞返回 Mono，严禁在 Netty 线程调用 block()。CodeVerificationService 严禁执行用户代码或 Shell 字符串。
4. **未经用户确认不得 git commit**。
5. **不要改已 gitignore 的生成物**：frontend/dist/、backend/target/、raw_files/、wiki_vault/、logs/。package-lock.json 由 npm 生成，勿手改。
6. **文档与安全基线**：出站自定义 Base URL 必须经过 OutboundUrlValidator（防 SSRF，本机代理 TUN/Fake-IP 场景按需配置 OUTBOUND_ALLOW_FAKE_IP=true）；公开接口必须经 IpRateLimiter 限流。

> 编码习惯：关键逻辑用简体中文注释。前端函数式组件 + Hooks + Tailwind 原子类。

---

## 执行约束（Karpathy Guidelines）

- 只做当前任务必要改动，不顺手重构、格式化或清理无关代码。
- 优先最小实现；不要为单次需求新增抽象、配置项或预留能力。
- 不确定会导致方向性错误时再提问；能通过读代码、文档或构建结果确认的，先自行确认。
- 每一处代码改动都应能对应到用户需求；改完按变更类型完成对应自检。

---

## 自检命令

```bash
# 前端（含 Vitest、ESLint、tsc）
cd frontend && npm install
cd frontend && npm run dev      # http://localhost:5173
cd frontend && npm run test     # Vitest 单元测试
cd frontend && npm run lint     # ESLint 静态检查
cd frontend && npm run build    # 生产构建（tsc -b && vite build），声明前端通过必须跑这个

# 后端
cd backend && mvn spring-boot:run   # http://localhost:8080
cd backend && mvn compile
cd backend && mvn test              # 声明后端通过必须跑这个
```

环境：Node.js 18+、Java 17+、Maven 3.8+、PostgreSQL 16（pgvector/pgvector:pg16，推荐 docker-compose.yml 冷启动加载 V22 基线后自动迁移至 V27；Redis 默认 REDIS_ENABLED=false 零依赖运行）。环境变量见 .env.example。CORS 默认放行 http://localhost:5173（可通过 CORS_ALLOWED_ORIGINS 配置）。

构建验收规则：

- 只改文档 / 配置时，不需要跑前后端构建，但要说明未运行原因。
- 改 frontend/**（含 .ts / .tsx）必须 cd frontend && npm run build 通过；同时按需跑 npm run test 与 npm run lint。
- 改 backend/** 的 Java / 测试必须 cd backend && mvn test 通过；只动 application.yml 或 Flyway 时至少 mvn compile。
- 同时改前后端时分别验证，不得用一端结果代替另一端。

---

## 项目级 SKILL

本仓库目前没有入库的项目级 Skill（.claude/ 已被 gitignore）。新功能若已有设计，先读 docs/agent-evolution/、docs/superpowers/specs/ 与对应 docs/superpowers/plans/，避免和既有方案打架。

需要长期复用的 Agent 流程时，再新增 Skill，并评估是否应从 gitignore 中放出 .claude/skills/。

---

## 技术栈（速览）

| 层 | 选型 |
|---|---|
| 前端 | React 19.1、TypeScript 5.8 strict、Vite 6.3、Tailwind CSS v4、Zustand 5、react-router-dom 7.6、eventsource-parser 3、react-markdown + rehype-sanitize、driver.js 1.8、@codesandbox/sandpack-react 2.20（独立懒加载分包，无 COOP/COEP）、Three.js / R3F（仅 Wiki 3D 懒加载）、Vitest 4 + ESLint 10（已卸载 motion 仅留纯 CSS 动效） |
| 后端 | Spring Boot 3.3.0 WebFlux、Java 17、MyBatis Plus 3.5.7、Flyway（V26）、JJWT 0.12.6、jieba-analysis 1.0.2、flexmark-all 0.64.8、jtokkit 1.1.0、Caffeine、javaparser-core 3.26.2、可选 spring-boot-starter-data-redis-reactive（默认关闭）、Lombok |
| 数据 | PostgreSQL 16（simple tsvector/GIN + pg_trgm + pgvector 0.8+ iterative_scan + semantic_cache）+ 本地 Caffeine L1 / 可选响应式 Redis L2 |
| 评测 | Promptfoo、evals/ 黄金数据集与离线基准脚本、GitHub Actions eval-gate.yml |
