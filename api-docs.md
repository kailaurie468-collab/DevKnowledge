# DevKnowledge 接口文档

本接口文档与当前仓库 16 个后端控制器源码逐一对齐，为前后端联调提供标准契约。

**Base URL:** http://localhost:8080
**认证方式:** 默认需要携带 HTTP Header Authorization: Bearer <accessToken>；公开接口见各节标注。JWT 强制区分 type=access 与 type=refresh，refreshToken 不能直接访问业务接口。
**链路追踪 Header:** X-Request-Id（客户端传合法 UUID 则复用，否则服务端生成并在响应头回传）、X-Client-Version（默认 dev）。
**统一错误响应:** GlobalExceptionHandler 按异常类型精准映射 400（参数/业务错误）/ 401（未登录或 Token 失效）/ 403（越权或非管理员）/ 404（资源不存在）/ 429（公开接口限流）/ 500（脱敏内部错误）。

---

## 1. 认证与用户接口 (Auth)

### 1.1 注册
- URL: /api/auth/register
- Method: POST
- Auth Required: No
- Request Body:
```json
{
  "email": "user@example.com",
  "password": "password123",
  "displayName": "User Name"
}
```
- Response (200 OK):
```json
{
  "accessToken": "<jwt-access-token>",
  "refreshToken": "<jwt-refresh-token>",
  "expiresIn": 7200000
}
```

### 1.2 登录
- URL: /api/auth/login
- Method: POST
- Auth Required: No
- Request Body: { "email": "...", "password": "..." }
- Response (200 OK): 同注册接口，返回 accessToken、refreshToken、expiresIn（不包含 user 对象，用户信息请调 /api/user/profile）。

### 1.3 刷新 Token
- URL: /api/auth/refresh
- Method: POST
- Auth Required: No（permitAll，仅校验 body 中的 refreshToken 合法且 type=refresh）
- Request Body:
```json
{
  "refreshToken": "<jwt-refresh-token>"
}
```
- Response (200 OK): 同注册接口，返回新签发的 accessToken、refreshToken、expiresIn；空值或非法/非 refresh 类型返回 401。

### 1.4 获取当前用户信息
- URL: /api/user/profile
- Method: GET
- Auth Required: Yes
- Response (200 OK):
```json
{
  "id": "uuid",
  "email": "user@example.com",
  "displayName": "User Name",
  "isAdmin": false
}
```
注：isAdmin 由服务端 DEVKNOWLEDGE_ADMIN_EMAILS 邮箱白名单判定。

---

## 2. AI、Embedding、Reranker 配置与用量接口 (Settings)

### 2.1 AI 服务配置
所有 /api/user/ai-config* 接口均需登录（API Key 经独立 EncryptionService 使用 AES-256-GCM 加密落库，返回仅含脱敏 apiKeyMasked）。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/user/ai-config | Yes | 获取当前激活 AI 配置 |
| GET | /api/user/ai-configs | Yes | 获取用户全部 AI 配置列表 |
| PUT | /api/user/ai-config | Yes | 创建或更新 AI 配置（apiKey 为空或脱敏时保留原密钥） |
| POST | /api/user/ai-configs/{id}/activate | Yes | 切换激活配置 |
| DELETE | /api/user/ai-configs/{id} | Yes | 删除指定配置（204 No Content） |
| POST | /api/user/ai-config/test | Yes | 测试当前激活配置连通性（30s 超时） |
| GET | /api/user/token-usage | Yes | 近 7 天 LLM Token 消耗数组（{ date, tokens }[]） |
| GET | /api/user/rag-metrics | Yes | 近 7 天 RAG 检索指标数组（RagMetricResponse[]） |
| GET | /api/providers | No | 获取支持的服务商列表 |

AI 配置响应示例（AiConfigResponse）:
```json
{
  "id": "uuid",
  "name": "DeepSeek 默认",
  "provider": "deepseek",
  "apiKeyMasked": "sk-****abcd",
  "baseUrl": "https://api.deepseek.com/v1",
  "model": "deepseek-chat",
  "maxTokens": 4096,
  "isActive": true
}
```

服务商列表响应示例（GET /api/providers，ProviderInfo[]）:
```json
[
  {
    "name": "openai",
    "defaultBaseUrl": "https://api.openai.com/v1",
    "models": ["gpt-4o", "gpt-4o-mini"]
  }
]
```

连通性测试响应示例（TestResult）:
```json
{
  "success": true,
  "message": "连接成功"
}
```

RAG 指标响应字段（GET /api/user/rag-metrics，注意真实路径是 /api/user/rag-metrics）:
- demoId、demoTitle、kbId、ragUsed、topK、chunkCount、avgSimilarity、maxSimilarity、minSimilarity（V22 起向量余弦口径，旧记录为 RRF 分数）、bm25Count、vectorCount、mergedCount、rerankUsed、retrievalMs、toolCallCount、createdAt。

### 2.2 Embedding 配置管理
响应体 EmbeddingConfigResponse 字段：id、name、apiKeyMasked、baseUrl、modelName、isActive。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/user/embedding-config | Yes | 获取当前激活 Embedding 配置 |
| GET | /api/user/embedding-configs | Yes | 获取全部 Embedding 配置列表 |
| PUT | /api/user/embedding-config | Yes | 创建或更新 Embedding 配置 |
| POST | /api/user/embedding-configs/{id}/activate | Yes | 切换激活配置 |
| DELETE | /api/user/embedding-configs/{id} | Yes | 删除指定配置（204 No Content，V23 起外键 ON DELETE SET NULL） |
| POST | /api/user/embedding-config/test | Yes | 测试 Embedding 连通性（返回 { success, message }） |
| GET | /api/user/embedding-usage | Yes | 近 7 天 Embedding Token 消耗（{ date, tokens }[]，与 LLM 独立口径） |

### 2.3 Reranker 配置管理
响应体 RerankerConfigResponse 字段：id、name、apiKeyMasked、baseUrl、model、isActive。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/user/reranker-config | Yes | 获取当前激活 Reranker 配置 |
| GET | /api/user/reranker-configs | Yes | 获取全部 Reranker 配置列表 |
| PUT | /api/user/reranker-config | Yes | 创建或更新 Reranker 配置 |
| POST | /api/user/reranker-configs/{id}/activate | Yes | 切换激活配置 |
| DELETE | /api/user/reranker-configs/{id} | Yes | 删除指定配置（204 No Content） |
| POST | /api/user/reranker-config/test | Yes | 测试 Reranker 连通性（返回 { success, message }） |

---

## 3. 知识搜索接口 (Knowledge)

以下公开接口均接入 IpRateLimiter IP 滑动窗口限流（超限返回 429）。本地搜索已切换至 UnifiedTextPreprocessor + simple tsvector + pg_trgm（V24 摘除 V3 english 触发器）。

| Method | URL | Auth | 限流（/分钟/IP） | 说明 |
|---|---|---|---|---|
| GET | /api/frameworks | No | 120 | 获取框架列表 |
| GET | /api/frameworks/{slug}/links | No | 120 | 获取指定框架下链接（slug 仅允许字母数字_-） |
| GET | /api/links/search?q=&framework= | No | 60 | 本地知识链接检索（q 最长 200 字符，framework 可选） |
| GET | /api/links/web-search?q=&limit=10 | No | 15 | 联网搜索代理（limit 自动限制在 1–20） |

---

## 4. Demo 生成接口 (Demos)

### 4.1 流式生成 Demo
- URL: /api/demos/generate
- Method: POST
- Auth Required: Yes（未登录返回 401，未配置活跃 AI 服务返回 400；传入他人 kbId/skillId 返回 403）
- Request Body（GenerateDemoRequest）:
```json
{
  "prompt": "如何用 React useEffect 发起请求",
  "frameworkId": "uuid-optional",
  "language": "typescript",
  "maxIterations": 5,
  "kbId": "uuid-optional",
  "topK": 5,
  "retrievalSource": "auto",
  "skillId": "uuid-optional"
}
```
注：retrievalSource 支持 none / rag / wiki / auto；省略时若传了 kbId 则兼容推断为 rag，否则为 none。

- Response: text/event-stream (SSE)，真实事件集合如下：
  - route: JSON 字符串，auto 模式下发意图路由决策（含 target、targetLabel、tier [L0_RULE/L1_SEMANTIC/L3_LLM/FALLBACK]、confidence、margin、latencyMs、grayZone、rewrittenQuery、metadataFilters、clarifyOptions、secondaryTargets、reason）
  - warning: 降级/检索告警文本
  - sources: JSON 数组，RAG 或 Wiki 参考来源卡片数据
  - thought: 模型思考过程文本片段
  - tool_call: 格式为 functionName:argumentsJson
  - tool_result: 工具执行摘要结果
  - text: 生成正文/代码流式文本片段
  - error: 异常提示文本
  - done: 固定数据 [DONE]

示例：
```text
event: route
data: {"target":"kb_rag","targetLabel":"知识库 RAG 检索","tier":"L1_SEMANTIC","confidence":0.86,"latencyMs":12,"grayZone":false}

event: tool_call
data: search_kb:{"query":"useEffect cleanup"}

event: tool_result
data: 【react-native-basics.md】 相关度: 84% ...

event: text
data: ```tsx\n...

event: done
data: [DONE]
```
取消行为：客户端断开 SSE 会实时取消上游 LLM HTTP 请求与在途工具 Mono；doOnCancel 绝不将半成品保存到 demos 表。

### 4.2 获取历史 Demo 分页列表
- URL: /api/demos?page=1&size=6&keyword=
- Method: GET
- Auth Required: Yes
- Response (200 OK): 返回 MyBatis Plus Page<Demo> 分页对象（含 records、total、size、current、pages），而非裸数组。keyword 支持 title / prompt / language / tags（array_to_string ILIKE 参数化）匹配。

### 4.3 获取单个 Demo / 删除 Demo
- GET /api/demos/{id}（Auth: Yes，校验归属，他人返回 403）
- DELETE /api/demos/{id}（Auth: Yes，校验归属，返回 204 No Content）

---

## 5. Skills 接口 (Skills)

所有接口均需登录（401）并校验归属（403）。

### 5.1 流式提取 Skill
- URL: /api/skills/extract
- Method: POST
- Auth Required: Yes
- Response: text/event-stream (SSE)（非 JSON！）
  - 依次输出 event: text（模型流式正文）→ 解析落库后输出 event: saved（Skill 摘要 JSON）→ event: done（[DONE]）；
  - 若未能解析出结构化 Skill 或自动保存异常，输出 event: warning → event: done；
  - 若上游调用失败，输出 event: error → event: done。

### 5.2 Skills CRUD 与导出
注意：历史文档提及的 GET /api/skills/{id}/export/download 端点后端已不存在；导出统一通过 POST /api/skills/{id}/export 返回 JSON，再由前端 Blob 下载。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/skills | 手工创建 Skill（返回 201 Created） |
| GET | /api/skills?page=1&size=10&category=&keyword= | 分页查询用户 Skills（批量加载 steps） |
| GET | /api/skills/{id} | 获取单个 Skill 详情 |
| PUT | /api/skills/{id} | 更新 Skill 与步骤 |
| DELETE | /api/skills/{id} | 删除 Skill（204 No Content） |
| POST | /api/skills/{id}/export | 导出 Markdown，返回 { "content": "..." } |

### 5.3 Skill 智能推荐
| Method | URL | 说明 |
|---|---|---|
| GET | /api/skills/suggestions | 获取待处理推荐列表 |
| POST | /api/skills/suggestions/refresh | 基于用户行为刷新推荐（全状态同名去重） |
| PUT | /api/skills/suggestions/{id} | 编辑推荐草稿 |
| POST | /api/skills/suggestions/{id}/accept | 采纳推荐并生成正式 Skill |
| POST | /api/skills/suggestions/{id}/dismiss | 忽略推荐（204 No Content） |

---

## 6. 知识库接口 (Knowledge Base / RAG)

所有接口均需登录，并由 KbService.requireKbOwnership 统一校验归属（越权返回 403）。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/kb | 创建知识库 |
| GET | /api/kb | 获取当前用户知识库列表 |
| GET | /api/kb/{id} | 获取单个知识库详情 |
| DELETE | /api/kb/{id} | 删除知识库并级联清理 raw_files/{kbId}（204） |
| PATCH | /api/kb/reorder | 批量拖拽排序，body: { "orderedIds": ["uuid", ...] }（204） |
| POST | /api/kb/{id}/documents | 单文件上传（multipart file，可选 minChunkSize / maxChunkSize） |
| POST | /api/kb/{id}/documents/batch | 批量上传（multipart files，上限 10 个） |
| GET | /api/kb/{id}/documents | 获取知识库文档列表 |
| DELETE | /api/kb/documents/{docId} | 删除文档（204） |
| POST | /api/kb/documents/{docId}/retry | 重试解析/向量化（先清理旧分片再重写） |
| GET | /api/kb/{id}/search?q= | **文档级 LIKE 子串搜索**（status=ready，LIMIT 20，返回 List<KbDocument>） |
| GET | /api/kb/{id}/search/bm25?q=&topK=10 | **切片级 BM25 检索**（UnifiedTextPreprocessor + simple tsvector，返回 List<KbChunkSearchResult>） |
| POST | /api/kb/{id}/reindex-bm25 | 用统一分词重建知识库全部切片 tsv，返回 { "reindexed": count } |

---

## 7. Wiki 知识图谱接口 (Wiki)

所有接口均需登录（401），路径与实体名均做清洗校验防路径穿越。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/wiki/upload | 上传单个文档（multipart file） |
| POST | /api/wiki/upload-vault | 上传 Obsidian Vault 目录（multipart files） |
| POST | /api/wiki/import/{kbDocId} | 校验归属后直接从 kb_documents 读取并导入 Wiki（不再接收 content 参数） |
| GET | /api/wiki/pages?category= | 获取 Wiki 页面索引列表 |
| GET | /api/wiki/documents?status= | 获取 Wiki 文档列表 |
| GET | /api/wiki/page?path= | 读取单个 Wiki Markdown 页面纯文本 |
| GET | /api/wiki/graph | 获取知识图谱数据（实体与关系） |
| POST | /api/wiki/analyze/{docId} | 手动触发文档深度分析 |
| POST | /api/wiki/lint | 执行 Wiki 健康检查 |
| DELETE | /api/wiki/doc/{docId} | 删除文档及关联内容（204） |

---

## 8. 用户行为记录接口 (Activities)

| Method | URL | Auth | 说明 |
|---|---|---|---|
| POST | /api/activities | Yes | 记录用户行为（内置 5 分钟去重） |
| GET | /api/activities?page=1&size=20 | Yes | 分页查询用户行为列表 |
| DELETE | /api/activities/cleanup?keepDays=90 | Yes | 清理过期记录，返回删除条数 |

---

## 9. 评测反馈接口 (Eval Feedback)

### 9.1 提交点赞 / 点踩反馈
- URL: /api/eval-feedback
- Method: POST
- Auth Required: Yes（对非本人 Demo 提交返回 403）
- Request Body（EvalFeedbackRequest）:
```json
{
  "demoId": "uuid",
  "rating": "thumbs_down",
  "reasonTag": "missed_doc",
  "consentForEval": true,
  "kbId": "uuid-optional",
  "requestId": "optional-uuid",
  "comment": "可选补充说明（入箱前严格脱敏，最长 1000 字符）"
}
```
约束：rating 仅允许 thumbs_up / thumbs_down；reasonTag 仅允许 missed_doc / hallucination / code_error / other。
- Response (201 Created): 返回 { id, demoId, sourceType, status, consentForEval, createdAt }。

---

## 10. 错误上报与用户意见反馈 (Telemetry & Feedback)

允许匿名访问，均经 IpRateLimiter 限流（超限 429）。

| Method | URL | Auth | 限流（/分钟/IP） | 说明 |
|---|---|---|---|---|
| POST | /api/telemetry/errors | No | 30 | 上报前端脱敏错误摘要/堆栈（202 Accepted，服务端强制 source=FRONTEND） |
| POST | /api/feedback | No | 10 | 提交意见反馈，feedbackType 仅允许 FEATURE / EXPERIENCE / INACCURATE / BUG / OTHER（202 Accepted） |

---

## 11. 开发者后台接口 (Admin)

所有 /api/admin/** 接口先校验登录（401），再校验邮箱在 DEVKNOWLEDGE_ADMIN_EMAILS 白名单内（403）。

| Method | URL | 说明 |
|---|---|---|
| GET | /api/admin/overview | 概览指标（totalTokens 等于 llmTokens 且独立于 embeddingTokens，含 llmPromptTokens / llmCompletionTokens / llmCachedTokens / llmActualTokens / llmEstimatedTokens / embeddingTokens） |
| GET | /api/admin/token-usage | 独立 LLM 与 Embedding Token 账单拆解（区分实际 vs 估算及按 module 分组明细 byModule） |
| GET | /api/admin/errors?limit=50&requestId= | 最近脱敏错误摘要列表 |
| GET | /api/admin/errors/{id} | 单条错误详情（含脱敏 errorDetail 完整堆栈） |
| GET | /api/admin/traces?page=1&size=20 | 分页请求耗时记录（AdminPageResponse） |
| GET | /api/admin/traces/detail?requestId= | 指定 requestId 的 trace + spans 链路明细 |
| GET | /api/admin/users?page=1&size=20 | 分页用户列表 |
| GET | /api/admin/feedback?page=1&size=20&status= | 分页意见反馈列表（status: NEW / IN_PROGRESS / RESOLVED） |
| PATCH | /api/admin/feedback/{id}/status | 反馈状态流转，body: { "status": "NEW|IN_PROGRESS|RESOLVED" } |

### 11.1 管理员评测收件箱 (/api/admin/eval-inbox)
| Method | URL | 说明 |
|---|---|---|
| GET | /api/admin/eval-inbox?status=&sourceType=&page=1&size=20 | 分页筛选收件箱（EvalInboxPageResponse） |
| PATCH | /api/admin/eval-inbox/{id} | 归因打标与状态流转：attributionTag（chunking/tokenization/rerank/routing/prompt/missing_doc/other）、expectedSources、referenceAnswer、status（pending/triaged/dismissed） |
| POST | /api/admin/eval-inbox/export | 导出符合 eval-sample.schema.json 的 JSONL（application/x-ndjson，可选 body: { "ids": ["uuid"] }，响应头 X-Exported-Count） |
| DELETE | /api/admin/eval-inbox/{id} | 删除记录（204 No Content / 404） |

---

## 12. 受保护内部评测接口 (Internal Eval)

- URL: /api/internal/eval/run
- Method: POST
- 注册条件: 仅在 @Profile("eval") 下注入 Spring 容器，默认开发/生产环境不存在该端点。
- 鉴权方式: 独立 @Order(1) 过滤链，强制校验请求头 X-Eval-Token 与 app.eval.internal-token（SHA-256 常量时间比对）；服务端未配置则 Fail-Closed 返回 403，缺失或不匹配返回 401。
- Request Body: prompt（必填）、kbId、userId、language、topK（最大 20）、retrievalSource、maxIterations、frameworkId、skillId、retrievalOnly（true 时仅跑检索不调大模型）、conversationHistory。
- Response (200 OK): answer、retrievedChunks（含 headingPath/score）、toolTrajectory、retrievalMs、totalTokens、bm25Count、vectorCount、mergedCount、rerankUsed、totalElapsedMs、warnings。

---

## 13. 关键环境变量速查

详见根目录 .env.example（禁止将真实密钥写入仓库或文档）：
- 数据库：DB_URL、DB_USERNAME、DB_PASSWORD
- 鉴权与加密：JWT_SECRET（>=32 字节）、AES_MASTER_KEY（>=16 字符，与 JWT_SECRET 独立）、AES_LEGACY_KEY（可选，兼容存量密文）
- 安全与跨域：CORS_ALLOWED_ORIGINS、OUTBOUND_ALLOWED_HOSTS、OUTBOUND_ALLOW_FAKE_IP（代理 TUN/Fake-IP 198.18.0.0/15 场景设 true）、TRUST_FORWARDED_HEADERS
- 管理后台与邮件：DEVKNOWLEDGE_ADMIN_EMAILS、DEVKNOWLEDGE_DEVELOPER_EMAIL、MAIL_HOST / MAIL_PORT / MAIL_USERNAME / MAIL_PASSWORD / MAIL_FROM
- 内部评测（仅 eval profile）：EVAL_INTERNAL_TOKEN
