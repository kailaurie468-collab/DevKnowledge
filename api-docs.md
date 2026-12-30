# DevKnowledge 接口文档

本接口文档与当前仓库 26 个后端控制器及 WebSocket 处理器源码逐一对齐（数据库迁移版本已至 V34），为前后端联调提供标准契约。

**Base URL:** http://localhost:8080
**认证方式:** 默认需要携带 HTTP Header Authorization: Bearer <accessToken>；公开接口见各节标注。JWT 强制区分 type=access 与 type=refresh，refreshToken 不能直接访问业务接口。
**链路追踪与跨域暴露头:** X-Request-Id（客户端传合法 UUID 则复用，否则服务端生成并在响应头回传）、X-Client-Version（默认 dev）；CORS 暴露响应头为 X-Request-Id、X-Exported-Count、Content-Disposition。
**统一错误响应:** GlobalExceptionHandler 按异常类型精准映射 400（参数/业务错误）/ 401（未登录或 Token 失效）/ 402（托管额度已用尽）/ 403（越权、非管理员或托管额度已过期停用）/ 404（资源不存在）/ 409（同会话并发生成冲突或重复抽奖）/ 410（已停用接口）/ 429（限流或托管并发上限）/ 503（带明确业务 reason 时透传脱敏文案且不触发崩溃告警邮件风暴）/ 500（脱敏内部错误并自动记录 error_reports 触发告警）。

---

## 1. 认证与用户接口 (Auth)

注：/api/auth/register、/api/auth/login、/api/auth/refresh 均已接入 IpRateLimiter 防暴力破解（超限返回 429）。上述认证端点与 /api/user/profile 同步提取并记录客户端 IP（users.register_ip、users.last_login_ip、users.last_login_at），按动态配置 security.trust_forwarded_headers 决定是否信任反向代理透传头（CF-Connecting-IP → True-Client-IP → X-Forwarded-For 首跳 → X-Real-IP → RemoteAddress，剥离端口/方括号并清洗截断至 64 字符）。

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
| PUT | /api/user/ai-config | Yes | 创建或更新 AI 配置（支持 models 多模型 ID 数组，apiKey 留空保留原密钥） |
| POST | /api/user/ai-configs/{id}/activate | Yes | 切换激活配置（可选 body: { "model": "model-id" } 同步切到该配置下指定模型） |
| DELETE | /api/user/ai-configs/{id} | Yes | 删除指定配置（204 No Content） |
| POST | /api/user/ai-config/test | Yes | 测试指定或当前激活配置连通性（30s 超时，经 IpRateLimiter 限流 15 次/分钟，超限返回 429；可选 body: { "configId": "uuid", "model": "model-id" }；托管配置强校验模型白名单并纳入并发槽与扣费管控，错误文案不暴露上游地址；同步探测上游是否返回 KV Cache 统计字段） |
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
  "models": ["deepseek-chat", "deepseek-reasoner"],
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
  "message": "连接成功！模型 deepseek-chat 响应正常",
  "usageReported": true,
  "kvCacheFieldSupported": true,
  "kvCacheFieldName": "prompt_cache_hit_tokens",
  "kvCacheHint": "上游已返回 KV Cache 统计字段（prompt_cache_hit_tokens），多轮会话可正常统计前缀缓存命中率。"
}
```

RAG 指标响应字段（GET /api/user/rag-metrics，注意真实路径是 /api/user/rag-metrics）:
- demoId、demoTitle、kbId、ragUsed、topK、chunkCount、avgSimilarity、maxSimilarity、minSimilarity（严格仅统计真实 vectorScore，绝不与 BM25/Rerank 混算）、maxRerankScore（V26 新增，交叉编码器精排最高分）、bm25Count、vectorCount、mergedCount、rerankUsed、retrievalMs、toolCallCount、createdAt。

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

## 4. Demo 生成与静态校验接口 (Demos)

### 4.1 流式生成 Demo
- URL: /api/demos/generate
- Method: POST
- Auth Required: Yes（未登录返回 401，未配置活跃 AI 服务返回 400；传入他人 kbId/skillId 返回 403；repairRound 超出 0..2 或 cagMode 知识库超 48000 Tokens 返回 400）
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
  "skillId": "uuid-optional",
  "cagMode": false,
  "repairRound": 0
}
```
注：
- retrievalSource 支持 none / rag / wiki / auto；省略时若传了 kbId 则兼容推断为 rag，否则为 none。
- cagMode：可选布尔值（默认 false），显式手动全库精读开关；仅当选中知识库 0 < totalTokens <= 48000 时可用，后端按 id ASC 确定性拼接并缓存前缀，跳过常规切片检索。
- repairRound：可选整数（默认 0），前端 Sandpack 或静态编译报错回传自动修复轮次，服务端硬限 0..2（越界直接 400 不调模型）。

- Response: text/event-stream (SSE)，真实事件集合如下：
  - route: JSON 字符串，auto 模式下发意图路由决策（含 target、targetLabel、tier [L0_RULE/L1_SEMANTIC/L3_LLM/FALLBACK]、confidence、margin、latencyMs、grayZone、rewrittenQuery、metadataFilters、clarifyOptions、secondaryTargets、reason）
  - warning: 非阻断性降级、检索或输出截断告警文本（含未配置 Embedding 降级、挂载 Skill 不存在、统一检索通道降级、CAG 模式 cachedTokens == 0 冷写计费提示、以及上游返回 finish_reason=length 截断提示）
  - sources: JSON 数组，参考来源卡片数据（sourceType 支持 rag / wiki / knowledge_link，含 title、filename/pagePath、可选 url 外链、snippet、score，以及 Phase 2 新增 headingPath、sectionId、nodeId、bm25Score、vectorScore、rrfScore、rerankScore、scoreChannel）
  - thought: 模型思考过程流式文本片段（OpenAI 兼容接口返回非空 delta.reasoning_content 时实时逐片下发）
  - tool_call: 结构化 JSON 字符串 {"toolCallId":"call_0_0","name":"search_kb","arguments":"{\"query\":\"...\"}"}（前端公共解析器同时向后兼容旧 functionName:argumentsJson 格式）
  - tool_result: 结构化 JSON 字符串 {"toolCallId":"call_0_0","name":"search_kb","result":"...","isError":false}（前端按 toolCallId 精确匹配并发乱序返回）
  - text: 生成正文/代码流式文本片段
  - metadata: JSON 字符串 {"demoId":"<uuid>"}，仅在正常生成并成功落库 demos 后、于 done 事件之前下发；clarify_or_refuse 短路或异常终止不落库且不发此事件
  - error: 异常提示文本
  - done: 固定数据 [DONE]

示例：
```text
event: route
data: {"target":"kb_rag","targetLabel":"知识库 RAG 检索","tier":"L1_SEMANTIC","confidence":0.86,"latencyMs":12,"grayZone":false}

event: thought
data: 先核对知识库中 useEffect 清理函数规范...

event: tool_call
data: {"toolCallId":"call_0_0","name":"search_kb","arguments":"{\"query\":\"useEffect cleanup\"}"}

event: tool_result
data: {"toolCallId":"call_0_0","name":"search_kb","result":"【react-native-basics.md】 ...","isError":false}

event: text
data: ```tsx\n...

event: metadata
data: {"demoId":"11111111-2222-3333-4444-555555555555"}

event: done
data: [DONE]
```
取消行为：客户端断开 SSE 会实时取消上游 LLM HTTP 请求与在途工具 Mono，并在取消态补记已生成 LLM Token；doOnCancel 绝不将半成品保存到 demos 表。

### 4.2 获取历史 Demo 分页列表
- URL: /api/demos?page=1&size=6&keyword=
- Method: GET
- Auth Required: Yes
- Response (200 OK): 返回 MyBatis Plus Page<Demo> 分页对象（含 records、total、size、current、pages），而非裸数组。keyword 支持 title / prompt / language / tags（array_to_string ILIKE 参数化）匹配。

### 4.3 获取单个 Demo / 删除 Demo
- GET /api/demos/{id}（Auth: Yes，校验归属，他人返回 403）
- DELETE /api/demos/{id}（Auth: Yes，校验归属，返回 204 No Content）

### 4.4 零 RCE 静态代码校验
- URL: /api/demos/verify
- Method: POST
- Auth Required: Yes（未登录 401，接入 IpRateLimiter 每分钟 20 次限流，超限 429）
- 说明：严禁执行任何用户代码进程或 Shell 字符串。支持传入纯代码或 Markdown（自动提取首个匹配语言围栏块），源码硬限 64 KB（超限 400），文件名强制白名单防路径穿越。Java/Android 走 JavaParser 3.26.2 + javac（-proc:none -implicit:none -classpath ""）；TS/TSX/RN/JS 走只读 tsc --noEmit + 最小 ambient.d.ts（缺 tsc 时优雅返回 skipped=true 不报 500）。
- Request Body（CodeVerifyRequest）:
```json
{
  "code": "public class Main { public int add(int a, int b) { return a + b; } }",
  "language": "java",
  "filename": "Main.java"
}
```
- Response (200 OK，CodeVerifyResponse):
```json
{
  "verified": true,
  "skipped": false,
  "skipReason": null,
  "language": "java",
  "checker": "javac",
  "diagnostics": [],
  "warnings": [],
  "externalDependencyNotes": [],
  "durationMs": 86
}
```
注：diagnostics 单项字段为 file（脱敏基名）、line、column、severity、code、message；外部缺包（如 androidx.* / org.springframework.* / 未声明第三方 TS2307）记入 externalDependencyNotes 而不产生假阳性失败。

---

## 5. 多轮对话会话接口 (Demo Sessions)

所有 /api/demo-sessions/** 接口均需登录（401）并校验归属（跨用户会话/知识库/Skill 返回 403，资源不存在 404）；同一 sessionId 并发发送或重生成受分布式单飞互斥锁保护（冲突返回 409）。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/demo-sessions | 创建新会话（返回 201 Created；支持 title/language/frameworkId/kbId/topK/retrievalSource/skillId/cagMode/aiConfigId/aiModel，未指定 aiConfigId 时默认跟随设置页全局激活配置） |
| GET | /api/demo-sessions?page=1&size=20&keyword= | 分页查询当前用户的多轮会话列表（Page<DemoSession>） |
| GET | /api/demo-sessions/{id} | 获取会话元数据、按时间升序排列的完整历史消息及实时上下文占用/缓存效率快照（{ session, messages, contextUsage, cacheEfficiency }，优先按会话绑定的 aiConfigId+aiModel 估算上下文窗口） |
| PATCH | /api/demo-sessions/{id} | 增量更新会话标题、状态、检索配置或会话独立模型绑定（支持显式传 null 清空 kbId/frameworkId/skillId/language/aiConfigId/aiModel；不影响设置页全局默认与 /demos 生成模型） |
| DELETE | /api/demo-sessions/{id} | 删除会话及其历史消息（204 No Content） |
| POST | /api/demo-sessions/{id}/messages | SSE 流式发送新消息（按 sessionId 单飞锁 409，不同会话支持并发生成；body 支持 prompt/language/frameworkId/kbId/topK/retrievalSource/skillId/cagMode/aiConfigId/aiModel/repairRound） |
| POST | /api/demo-sessions/{id}/messages/{msgId}/regenerate | SSE 流式重新生成指定助手回答（单飞锁 409；仅正常完成且无 error 帧时事务内原子替换旧消息，中途取消保留原回答） |

多轮 SSE 事件与 4.1 完全对齐，metadata 帧额外包含会话级元数据：
```json
{
  "sessionId": "uuid",
  "messageId": "uuid",
  "userMessageId": "uuid",
  "demoId": "uuid",
  "rewrittenQuery": "将 ViewModel 改为 @HiltViewModel 注入",
  "model": "deepseek-chat",
  "tokensUsed": 1240,
  "reactRounds": 2,
  "repairRound": 0,
  "durationMs": 3180
}
```
注：demo_messages.content 仅保存用户原始提问，不含当轮临时尾置的 reference_data。

---

## 6. Skills 接口 (Skills)

所有接口均需登录（401）并校验归属（403）。

### 6.1 流式提取 Skill
- URL: /api/skills/extract
- Method: POST
- Auth Required: Yes
- Response: text/event-stream (SSE)（非 JSON！）
  - 依次输出 event: text（模型流式正文）→ 解析落库后输出 event: saved（Skill 摘要 JSON）→ event: done（[DONE]）；
  - 若未能解析出结构化 Skill 或自动保存异常，输出 event: warning → event: done；
  - 若上游调用失败，输出 event: error → event: done。

### 6.2 Skills CRUD 与导出
注意：历史文档提及的 GET /api/skills/{id}/export/download 端点后端已不存在；导出统一通过 POST /api/skills/{id}/export 返回 JSON，再由前端 Blob 下载。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/skills | 手工创建 Skill（返回 201 Created） |
| GET | /api/skills?page=1&size=10&category=&keyword= | 分页查询用户 Skills（批量加载 steps） |
| GET | /api/skills/{id} | 获取单个 Skill 详情 |
| PUT | /api/skills/{id} | 更新 Skill 与步骤 |
| DELETE | /api/skills/{id} | 删除 Skill（204 No Content） |
| POST | /api/skills/{id}/export | 导出 Markdown，返回 { "content": "..." } |

### 6.3 Skill 智能推荐
| Method | URL | 说明 |
|---|---|---|
| GET | /api/skills/suggestions | 获取待处理推荐列表 |
| POST | /api/skills/suggestions/refresh | 基于用户行为刷新推荐（全状态同名去重） |
| PUT | /api/skills/suggestions/{id} | 编辑推荐草稿 |
| POST | /api/skills/suggestions/{id}/accept | 采纳推荐并生成正式 Skill |
| POST | /api/skills/suggestions/{id}/dismiss | 忽略推荐（204 No Content） |

---

## 7. 知识库接口 (Knowledge Base / RAG)

所有接口均需登录，并由 KbService.requireKbOwnership 统一校验归属（越权返回 403）。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/kb | 创建知识库 |
| GET | /api/kb | 获取当前用户知识库列表（含聚合 totalTokens 与 versionHash） |
| GET | /api/kb/{id} | 获取单个知识库详情（含 totalTokens 与 versionHash） |
| PATCH | /api/kb/{id}/embedding-model | 更新知识库锁定的 Embedding 模型，body: { "embeddingModel": "..." }，事务内原子刷新 versionHash |
| DELETE | /api/kb/{id} | 删除知识库（前置将关联 Wiki 实体标 stale=TRUE，并级联清理 raw_files/{kbId}，204） |
| PATCH | /api/kb/reorder | 批量拖拽排序，body: { "orderedIds": ["uuid", ...] }（204） |
| POST | /api/kb/{id}/documents | 单文件上传（multipart file，入库前预检文件名防穿越，可选 minChunkSize / maxChunkSize） |
| POST | /api/kb/{id}/documents/batch | 批量上传（multipart files，上限 10 个） |
| GET | /api/kb/{id}/documents | 获取知识库文档列表（含 tocTree 与 totalTokens） |
| GET | /api/kb/{kbId}/docs/{docId}/toc | 获取文档 AST 目录树（验权 kbId + 校验 docId 归属，不存在 404） |
| GET | /api/kb/{kbId}/sections/{docId}/{nodeId} | 按 AST 节点获取完整父章节内容 KbSection（验权 kbId + docId 归属） |
| DELETE | /api/kb/documents/{docId} | 删除文档（前置将关联 Wiki 实体标 stale=TRUE 并刷新 versionHash，204） |
| POST | /api/kb/documents/{docId}/retry | 重试解析/向量化（先清理旧 chunks 与 sections 再事务重写，显式清空 errorMessage） |
| GET | /api/kb/{id}/search?q= | **文档级 LIKE 子串搜索**（status=ready，LIMIT 20，返回 List<KbDocument>） |
| GET | /api/kb/{id}/search/bm25?q=&topK=10 | **切片级 BM25 检索**（LexicalSearchRepository SPI，返回含四分值解耦与 headingPath/sectionId/nodeId 的 List<KbChunkSearchResult>） |
| POST | /api/kb/{id}/reindex-bm25 | 用统一分词重建知识库全部切片 tsv、维护 kb_term_df 并刷新 versionHash，返回 { "reindexed": count } |

---

## 8. Wiki 知识图谱接口 (Wiki — PG 单主知识库派生视图)

所有接口均需登录（401）。Wiki 已升级为知识库的显式派生视图，正文单主存储在 PostgreSQL wiki_entities.compiled_content 中，独立文件直传接口已正式停用（HTTP 410）。

| Method | URL | 说明 |
|---|---|---|
| POST | /api/wiki/upload | **已停用（返回 410 Gone）**，引导先入知识库再调用 /api/wiki/compile/{kbDocId} 显式编译 |
| POST | /api/wiki/upload-vault | **已停用（返回 410 Gone）** |
| GET | /api/wiki/compile/{kbDocId}/estimate | 预估编译知识库就绪文档所需 Token 预算（零 LLM 调用，防 BYOK 静默扣费） |
| POST | /api/wiki/compile/{kbDocId}?dryRun=false | 校验归属后显式触发 KB 就绪文档编译入 PG 单主 Wiki（dryRun=true 仅预估不扣费；保留 /import/{kbDocId} 与 /import-from-kb/{kbDocId} 兼容别名） |
| GET | /api/wiki/pages?category= | 获取 Wiki 页面索引列表（融合返回 versionTag、status [active/deprecated/conflicting]、stale，只显不藏） |
| GET | /api/wiki/documents?status= | 获取编译任务记录列表（默认返回 error，status=all 返回全部） |
| GET | /api/wiki/page?path= | 从 PG 单主读取单个 Wiki Markdown 概念页正文（旧存量为空时懒回读一次旧 vault） |
| GET | /api/wiki/export?path= | 只读导出单篇 Wiki 概念页为 Markdown 文件（text/markdown + Content-Disposition） |
| GET | /api/wiki/graph | 获取知识图谱数据（实体与关系） |
| POST | /api/wiki/analyze/{docId} | 手动触发文档深度分析 |
| POST | /api/wiki/lint | 执行 Wiki 健康检查（含 status 与 stale 标注） |
| DELETE | /api/wiki/doc/{docId} | 删除编译文档及关联内容（204） |

---

## 9. 用户行为记录接口 (Activities)

| Method | URL | Auth | 说明 |
|---|---|---|---|
| POST | /api/activities | Yes | 记录用户行为（内置 5 分钟去重） |
| GET | /api/activities?page=1&size=20 | Yes | 分页查询用户行为列表 |
| DELETE | /api/activities/cleanup?keepDays=90 | Yes | 清理过期记录，返回删除条数 |

---

## 10. 评测反馈接口 (Eval Feedback)

### 10.1 提交点赞 / 点踩反馈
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

## 11. 错误上报与用户意见反馈 (Telemetry & Feedback)

允许匿名访问，均经 IpRateLimiter 限流（超限 429）。

| Method | URL | Auth | 限流（/分钟/IP） | 说明 |
|---|---|---|---|---|
| POST | /api/telemetry/errors | No | 30 | 上报前端脱敏错误摘要/堆栈（202 Accepted，服务端强制 source=FRONTEND） |
| POST | /api/feedback | No | 10 | 提交意见反馈，feedbackType 仅允许 FEATURE / EXPERIENCE / INACCURATE / BUG / OTHER（202 Accepted） |

---

## 12. 开发者后台接口 (Admin)

所有 /api/admin/** 接口先校验登录（401），再校验邮箱在 DEVKNOWLEDGE_ADMIN_EMAILS 白名单内（403）。

| Method | URL | 说明 |
|---|---|---|
| GET | /api/admin/overview | 概览指标（totalTokens 等于 llmTokens 且独立于 embeddingTokens，含 llmPromptTokens / llmCompletionTokens / llmCachedTokens / llmActualTokens / llmEstimatedTokens / embeddingTokens；errorCount 统计未归档错误 archived=FALSE） |
| GET | /api/admin/token-usage | 独立 LLM 与 Embedding Token 账单拆解（区分实际 vs 估算及按 module 分组明细 byModule） |
| GET | /api/admin/errors?limit=50&requestId=&archived= | 最近脱敏错误摘要列表（默认仅返回未归档错误，可选 archived=active\|archived\|all；响应含 archived / archivedAt / archivedBy / archiveNote） |
| GET | /api/admin/errors/page?archived=active&source=&errorType=&keyword=&requestId=&page=1&size=20 | 错误分页与多条件筛选（AdminPageResponse<AdminErrorResponse>，archived 支持 active / archived / all，source 支持 FRONTEND / BACKEND） |
| GET | /api/admin/errors/{id} | 单条错误详情（含脱敏 errorDetail 完整堆栈及归档信息） |
| PATCH | /api/admin/errors/{id}/archive | 单条错误归档或恢复，body: { "archived": true\|false, "note": "可选备注" }，操作后失效概览缓存 |
| POST | /api/admin/errors/archive-batch | 批量归档未处理错误，body: { "ids": ["uuid"], "before": "ISO-8601 时间阈值", "note": "可选备注" }，返回 { archivedCount } |
| GET | /api/admin/traces?page=1&size=20&filter=&keyword=&slowMs=1000 | 分页请求耗时记录（AdminPageResponse） |
| GET | /api/admin/traces/detail?requestId= | 指定 requestId 的 trace + spans 链路明细 |
| GET | /api/admin/users?page=1&size=20&keyword= | 分页用户列表（支持可选 keyword 按邮箱/昵称/ID 模糊搜索，含 registerIp / lastLoginIp / lastLoginAt 客户端 IP 与最近登录时间字段） |
| GET | /api/admin/feedback?page=1&size=20&status= | 分页意见反馈列表（status: NEW / IN_PROGRESS / RESOLVED） |
| PATCH | /api/admin/feedback/{id}/status | 反馈状态流转，body: { "status": "NEW\|IN_PROGRESS\|RESOLVED" } |

### 12.1 管理员评测收件箱 (/api/admin/eval-inbox)
| Method | URL | 说明 |
|---|---|---|
| GET | /api/admin/eval-inbox?status=&sourceType=&excludePositive=false&page=1&size=20 | 分页筛选收件箱（EvalInboxPageResponse；sourceType 支持 user_thumbs_down / user_thumbs_up / route_clarify_refuse / route_fallback / low_rerank / zero_bm25 / tool_loop / error_terminated；传 excludePositive=true 时排除 user_thumbs_up 正向点赞记录，聚焦异常待归因队列） |
| PATCH | /api/admin/eval-inbox/{id} | 归因打标或正样本收编与状态流转：attributionTag（负反馈使用，正向 user_thumbs_up 无需故障归因并自动清空）、expectedSources、referenceAnswer、status（pending/triaged/dismissed） |
| POST | /api/admin/eval-inbox/export | 导出符合 eval-sample.schema.json 的 JSONL（application/x-ndjson，可选 body: { "ids": ["uuid"] }，响应头 X-Exported-Count） |
| DELETE | /api/admin/eval-inbox/{id} | 删除记录（204 No Content / 404） |

### 12.2 管理员动态路由原型库 (/api/admin/router-prototypes)
| Method | URL | 说明 |
|---|---|---|
| GET | /api/admin/router-prototypes?target= | 查看 6 路意图内置与动态生效原型计数、已预热 Embedding 模型数及动态原型列表（RouterPrototypeOverviewResponse） |
| POST | /api/admin/router-prototypes | 新增或从评测收件箱采纳动态路由原型并热生效（201 Created），body: { "target": "direct_llm", "utterance": "...", "sourceInboxId": "uuid(可选)", "note": "可选" }；内置防反向污染校验（禁止向 clarify_or_refuse 写入常规技术/安全词），传入 sourceInboxId 时自动归因为 routing 并更新收件箱记录 |
| PATCH | /api/admin/router-prototypes/{id} | 启停指定动态原型并热刷新 L1 语义路由器，body: { "enabled": true\|false } |
| DELETE | /api/admin/router-prototypes/{id} | 删除指定动态原型并热刷新 L1 语义路由器（204 No Content / 404） |

### 12.3 动态运行配置中心与 Redis 热切换 (/api/config/features 与 /api/admin/configs/**)

数据库表 runtime_configs（V31 新增）持久化动态配置，启动及更新时热推送至内存监听器；is_secret=true 配置项经 EncryptionService 使用 AES-256-GCM 加密存储且仅返回掩码；硬编码安全黑名单拦截 jwt.secret、aes_master_key、db_password、spring.datasource.* 等核心引导密钥（返回 400）。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/config/features | No | 公开功能开关接口，返回 { supportChatEnabled, inboxEnabled, luckyWheelEnabled, luckyWheelOnlyNewUsers } |
| GET | /api/admin/configs | Admin | 查询全部动态配置总览，返回 { items, grouped, redisStatus, envSecurity } |
| PUT | /api/admin/configs | Admin | 批量保存配置并立即热生效（含 Redis 热启停与热重连），body: { "items": [{ "configKey": "...", "value": "...", "clearSecret": false }] }，返回最新配置总览 |
| POST | /api/admin/configs/redis/test | Admin | 临时 Lettuce 连接池执行 2s PING 连通性测试（用完即毁零泄漏），body: { host, port, password, useSavedPassword, database, timeoutMs }，返回 { success, latencyMs, message } |
| POST | /api/admin/configs/reload | Admin | 强制从数据库重载全部运行配置并刷新监听器与 Redis 状态，返回最新配置总览 |

### 12.4 WebSocket 实时通道 (/api/ws/**)

为避免长效 JWT 出现在 WebSocket 握手 URL 访问日志中，前端先携带 Bearer JWT 换取 30 秒一次性票据，再建立 WebSocket 连接。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| POST | /api/ws/ticket | Yes | 签发 32 字节安全随机一次性票据存入 ReactiveCacheClient（TTL 30s，响应头 Cache-Control: no-store），返回 { ticket, expiresInSeconds } |
| WS | /api/ws/connect?ticket=<ticket> | Ticket | 实时推送长连接：校验 Origin 白名单与同源反代（CSWSH 防护），通过互斥锁 + 读取即删实现票据原子单次消费（非法或重放关闭码 4001）；响应应用层 JSON ping → pong 保活（每 25s，防代理空闲断连） |

服务端推送帧结构统一为 JSON：
```json
{
  "type": "connected | pong | chat.message | chat.read | inbox.new",
  "payload": {}
}
```

### 12.5 站内双向实时对话 (/api/chat/** 与 /api/admin/chat/**)

每名用户拥有唯一 1 对 1 会话（support_chat_threads，V31 新增），收发消息与已读回执经 WebSocket 实时推送给在线对端及同账号多标签页。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/chat/my-thread | Yes | 获取或初始化当前用户与开发者的会话元数据（含 userUnreadCount 与 lastMessagePreview） |
| GET | /api/chat/my-thread/messages?limit=50&beforeId= | Yes | 游标分页查询当前会话历史消息列表 |
| POST | /api/chat/my-thread/messages | Yes | 用户发送消息（201 Created），body: { "content": "..." }，实时推送 chat.message |
| POST | /api/chat/my-thread/read | Yes | 标记当前会话内管理员消息为已读（204 No Content）并向双端推送 chat.read（含 threadId / userId / readBy=USER / userUnreadCount / readAt ISO-8601 时间戳） |
| GET | /api/admin/chat/threads?keyword=&page=1&size=20 | Admin | 分页查询全部用户会话（含 userOnline 在线态、userEmail、adminUnreadCount） |
| GET | /api/admin/chat/threads/{threadId}/messages?limit=50&beforeId= | Admin | 拉取指定用户会话历史消息 |
| POST | /api/admin/chat/threads/{threadId}/reply | Admin | 开发者回复指定会话（201 Created），body: { "content": "..." }，实时推送 chat.message |
| POST | /api/admin/chat/threads/{threadId}/read | Admin | 标记指定会话用户消息已读（204 No Content）并向双端推送 chat.read（含 threadId / userId / readBy=ADMIN / adminUnreadCount / readAt ISO-8601 时间戳） |
| GET | /api/admin/chat/unread-count | Admin | 获取全部会话未读用户消息总数，返回 { unreadCount } |

### 12.6 开发者信封收件箱 (/api/inbox/** 与 /api/admin/inbox/**)

支持开发者定向发送通知、全员广播以及加密 API Key 奖品派发（user_envelopes，V31 新增；V34 新增双侧独立软删时间列 user_deleted_at / admin_deleted_at 及活跃列表部分索引）。列表查询严格不读取 encrypted_payload（零解密），仅返回 hasPayload 与脱敏 payloadPreview。用户删除自己收件箱的已读信封不影响后台发件审计；管理员清理后台已读发件记录不影响用户收件箱及已发放/未领取的额度或密钥；双方均已删除时自动物理清理该行。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/inbox?page=1&size=20 | Yes | 分页查询当前用户未删信封列表（AdminPageResponse<UserEnvelopeResponse>，零解密） |
| GET | /api/inbox/unread-count | Yes | 查询未删的未读信封数，返回 { unreadCount } |
| POST | /api/inbox/{id}/read | Yes | 标记单封信封已读，返回更新后的信封对象（已删信封返回 404） |
| POST | /api/inbox/read-all | Yes | 一键将全部未删的未读信封标记为已读，返回 { updatedCount } |
| DELETE | /api/inbox/{id} | Yes | 删除当前用户的单封已读信封（仅软删用户侧，双方均删时自动物理清理；未读返回 409，他人信封返回 403，不存在或已删返回 404），返回 { deleted: true } |
| DELETE | /api/inbox/read | Yes | 一键清空当前用户收件箱中全部已读信封（仅软删用户侧并自动清理双方均已删记录），返回 { deletedCount } |
| POST | /api/inbox/{id}/reveal | Yes | 归属校验后解密返回信封内完整 API Key 凭据（强制响应头 Cache-Control: no-store, no-cache, must-revalidate 与 Pragma: no-cache；已删信封返回 404） |
| POST | /api/inbox/{id}/import-ai-config | Yes | 将信封内的平台托管赠送额度或加密 API Key 一键挂载/导入当前用户 AI 配置列表（可选 body: { "activate": true/false, "name": "可选自定义名" }，托管额度仅写入 MANAGED 占位符与 grant_id，绝不落库平台真实密钥，并记录 claimedAt；已删信封返回 404） |
| POST | /api/admin/inbox/send | Admin | 管理员定向发信或全员广播（201 Created），body 支持 recipientUserId / broadcastAll / idempotencyKey（可选，最长 128 字符）/ senderName / category(DEVELOPER\|PRIZE\|SYSTEM\|BROADCAST) / title / body；支持 grantManagedTokens=true + grantChannelId + tokenAmount + grantExpiresInDays 直接签发平台托管额度，或可选 apiKey / provider / baseUrl / modelName / tokenAmount（AES-256-GCM 加密并实时推送 inbox.new）。全员广播提供跨请求幂等防重（携带 idempotencyKey 时 10 分钟锁并映射确定性 source_ref_id，未携带时基于请求内容哈希 120s 去重，重复提交返回 409 Conflict） |
| GET | /api/admin/inbox/sent?page=1&size=20 | Admin | 分页查询管理员未删的历史发件记录 |
| DELETE | /api/admin/inbox/sent/{id} | Admin | 管理员删除单条已被收件人阅读的发件记录（仅软删管理侧，不影响用户收件箱及已发放/未领取额度或密钥；双方均删时自动物理清理；收件人未读返回 409，不存在或已删返回 404），返回 { deleted: true } |
| DELETE | /api/admin/inbox/sent/read | Admin | 管理员一键清空全部已被收件人阅读的发件记录（仅软删管理侧并自动清理双方均已删记录），返回 { deletedCount } |

### 12.7 新人幸运大转盘 (/api/lucky-wheel/** 与 /api/admin/lucky-wheel/**)

基于 lucky_wheel_prizes、lucky_wheel_key_pool、lucky_wheel_spins（V31 新增）实现服务端 SecureRandom 加权抽奖；每用户经 UNIQUE(user_id) 原子约束限抽 1 次（并发重复返回 409），受 lucky_wheel.max_spins_per_ip_per_day 每日 IP 频控保护（超限返回 429）。中奖后优先从独立 Key 池（FOR UPDATE SKIP LOCKED）或奖品兜底共享 Key 自动经开发者信封派发并标记 FULFILLED，无可用自动发奖源时落 PENDING 待后台手动通过信封发放。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/lucky-wheel/status | Yes | 查询活动启停、当前用户资格、是否已抽、奖品权重概率列表及既有中奖结果（LuckyWheelStatusResponse） |
| POST | /api/lucky-wheel/spin | Yes | 执行一次大转盘抽奖，返回 LuckyWheelSpinResponse（含 prizeName / tokenAmount / fulfillmentStatus / envelopeId / won） |
| GET | /api/admin/lucky-wheel/prizes | Admin | 查询全部奖项配置、实时换算概率、库存与 Key 池统计（AdminLuckyWheelPrizeResponse[]） |
| POST | /api/admin/lucky-wheel/prizes | Admin | 新增奖项（201 Created，兜底 apiKey 经 AES-256-GCM 加密存储） |
| PUT | /api/admin/lucky-wheel/prizes/{id} | Admin | 更新奖项权重、库存、启停状态、Token 额度与兜底 Key |
| DELETE | /api/admin/lucky-wheel/prizes/{id} | Admin | 删除奖项（204 No Content / 404） |
| POST | /api/admin/lucky-wheel/prizes/{id}/keys | Admin | 批量导入加密独立 Key 池，body: { "apiKeys": ["sk-..."] }，返回 { prizeId, importedCount, skippedCount, availableCount } |
| GET | /api/admin/lucky-wheel/spins?fulfillmentStatus=ALL&page=1&size=20 | Admin | 分页查询中奖记录（支持 ALL / PENDING / FULFILLED / NONE，返回含 pendingCount） |
| POST | /api/admin/lucky-wheel/spins/{id}/fulfill | Admin | 针对 PENDING 记录通过开发者信封发奖并原子标记 FULFILLED（行锁防重发）；支持 fulfillMode=MANAGED_GRANT（默认，签发平台托管额度并附带 channelId / tokenAmount / expiresInDays，不暴露平台主 Key）或 fulfillMode=API_KEY（手填外部独立子 Key，附带 apiKey / provider / baseUrl / modelName） |

### 12.8 平台赞助 AI 通道与托管赠送 Token 额度账本 (/api/grants/my 与 /api/admin/grants/**)

基于 platform_ai_channels 与 user_token_grants（V32 新增）实现站内托管赠送 Token 额度治理。平台真实上游 API Key 仅经 AES-256-GCM 加密存放于 platform_ai_channels，绝不暴露给普通用户；用户领取后在 user_ai_configs 中以 source_type=MANAGED_GRANT、grant_id 与 MANAGED 占位符挂载，每次 LLM 调用前经 AiConfigService 校验归属、停用、有效期与剩余 Token（耗尽返回 402），调用时经 OpenAiCompatibleAdapter 限并发在途槽（单账本上限 2，超限返回 429）并在每轮结束或取消时按真实 usage 或 JTokkit 兜底估算原子扣减 used_tokens（耗尽自动置 EXHAUSTED）。

| Method | URL | Auth | 说明 |
|---|---|---|---|
| GET | /api/grants/my | Yes | 查询当前登录用户名下所有平台托管赠送额度账本（UserTokenGrantSummary[]，含 totalTokens / usedTokens / remainingTokens / status / expiresAt / allowedModels） |
| GET | /api/admin/grants/channels | Admin | 查询全部平台赞助 AI 通道（API Key 仅返回脱敏掩码，附带 activeGrantCount） |
| POST | /api/admin/grants/channels | Admin | 新增平台赞助 AI 通道（201 Created，主 Key 经 AES-256-GCM 加密存储） |
| PUT | /api/admin/grants/channels/{id} | Admin | 更新平台赞助 AI 通道名称、Base URL、授权模型列表、默认标记或轮换主 Key |
| DELETE | /api/admin/grants/channels/{id} | Admin | 删除无关联历史账本的赞助通道（204 No Content；存在账本时拒绝物理删除） |
| POST | /api/admin/grants/channels/{id}/test | Admin | 测试平台赞助通道连通性与上游 usage/KV Cache 上报能力（不扣减任何用户额度） |
| GET | /api/admin/grants?status=ALL&keyword=&page=1&size=20 | Admin | 分页查询全站用户托管额度账本（支持 ALL / ACTIVE / EXHAUSTED / REVOKED / EXPIRED 筛选与邮箱/昵称/名称搜索） |
| POST | /api/admin/grants | Admin | 管理员手动向指定用户签发托管额度（201 Created，支持 sendEnvelope=true 同步推送站内信封） |
| POST | /api/admin/grants/{id}/top-up | Admin | 原子追加指定账本的 Token 总额（若原状态为 EXHAUSTED 且未过期则自动恢复为 ACTIVE） |
| PATCH | /api/admin/grants/{id}/status | Admin | 手动停用（REVOKED）或恢复启用（ACTIVE）指定托管额度账本 |

---

## 13. 受保护内部评测接口 (Internal Eval)

- URL: /api/internal/eval/run
- Method: POST
- 注册条件: 仅在 @Profile("eval") 下注入 Spring 容器，默认开发/生产环境不存在该端点。
- 鉴权方式: 独立 @Order(1) 过滤链，强制校验请求头 X-Eval-Token 与 app.eval.internal-token（SHA-256 常量时间比对）；服务端未配置则 Fail-Closed 返回 403，缺失或不匹配返回 401。
- Request Body: prompt（必填）、kbId、userId、language、topK（最大 20）、retrievalSource、maxIterations、frameworkId、skillId、retrievalOnly（true 时仅跑检索不调大模型）、conversationHistory。
- Response (200 OK): answer、retrievedChunks（含 headingPath/score）、toolTrajectory、retrievalMs、totalTokens、bm25Count、vectorCount、mergedCount、rerankUsed、totalElapsedMs、warnings。

---

## 13.5 公开展示页互动接口 (Landing Public)

允许匿名与已登录用户访问（均经 IpRateLimiter 限流）；已登录按 userId、匿名按客户端 IP 的 SHA-256 哈希按 Asia/Shanghai 自然日维限每用户每日 1 次（数据库唯一约束 UNIQUE(actor_key, click_date) 原子防刷）。

| Method | URL | 说明 |
|---|---|---|
| GET | /api/public/landing/fun-clicks | 查询全站总点击数与今日是否已点，返回 { totalCount, clickedToday, alreadyClicked }（限流 60 次/分钟） |
| POST | /api/public/landing/fun-clicks | 记录一次「确实好玩」点击，当日重复点击幂等忽略不涨计数，返回 { totalCount, clickedToday, alreadyClicked }（限流 15 次/分钟） |

---

## 14. 关键环境变量速查

详见根目录 .env.example（禁止将真实密钥写入仓库或文档）：
- 数据库：DB_URL、DB_USERNAME、DB_PASSWORD
- 鉴权与加密：JWT_SECRET（>=32 字节）、AES_MASTER_KEY（>=16 字符，与 JWT_SECRET 独立）、AES_LEGACY_KEY（可选，兼容存量密文）
- 安全与跨域：CORS_ALLOWED_ORIGINS、OUTBOUND_ALLOWED_HOSTS、OUTBOUND_ALLOW_FAKE_IP（代理 TUN/Fake-IP 198.18.0.0/15 场景设 true）、TRUST_FORWARDED_HEADERS
- 管理后台与邮件：DEVKNOWLEDGE_ADMIN_EMAILS、DEVKNOWLEDGE_DEVELOPER_EMAIL、MAIL_HOST / MAIL_PORT / MAIL_USERNAME / MAIL_PASSWORD / MAIL_FROM（内置 5000ms 超时）
- 路由与评测：ROUTER_FAST_MODEL、ROUTER_LLM_TIMEOUT_MS、EVAL_INTERNAL_TOKEN（仅 eval profile）、EVAL_DEFAULT_USER_ID、EVAL_WEAK_SIGNAL_CAPTURE_ENABLED
- 可选响应式 Redis（默认关闭零依赖）：REDIS_ENABLED（默认 false）、REDIS_HOST、REDIS_PORT、REDIS_PASSWORD、REDIS_DATABASE、REDIS_TIMEOUT_MS
- 代码静态校验沙箱：SANDBOX_TSC_BIN（留空自动探测本地 tsc，缺失优雅跳过）
- 数据库迁移版本说明：当前最新脚本为 V34__add_envelope_delete_flags.sql（在 V33 托管额度与代理头安全基线基础上，为 user_envelopes 新增双侧独立软删时间戳列 user_deleted_at / admin_deleted_at 以及活跃列表部分索引 idx_user_envelopes_recipient_active_created / idx_user_envelopes_admin_active_created，支撑用户与管理端已读信封独立删除及双方均删自动物理清理），后续新增迁移须从 V35 开始。
