# frontend — AI 开发指南

先读根 CLAUDE.md 的硬性规则，再读本文件。模块落点以 CODE_MAP.md 为准。

## 适用场景

页面、组件、路由、SSE 流式、Zustand、前端 API 客户端、单元测试与静态检查。

## 约定

- 函数式组件 + Hooks；样式用 Tailwind CSS v4 原子类，保持全站温暖纸感阅读美学（/ 独立技术展示页采用 aiportale 暖纸墨线美学与手绘 SVG 交互传送门），已卸载 motion 依赖，全站动效仅保留纯 CSS，不新增 CSS 框架，不引入重型粒子/动画特效库。
- 路由拆分与按需加载：/ 为独立前沿技术展示页（LandingPage.tsx），/workspace 为工作台首页（HomePage.tsx），/conversations 为独立多轮对话双栏工作台（ConversationPage.tsx）；App.tsx 使用 React.lazy 全路由及 Layout 懒加载；WikiGraph3D（three）与 SandpackPreview（@codesandbox/sandpack-react 2.20.0，经 vite.config.ts manualChunks 独立拆出 sandpack chunk，零 COOP/COEP 响应头）均严格懒加载隔离，不进入首屏主包。
- 目录规范：接口客户端放 src/api/，类型放 src/types/，页面放 src/pages/，可复用组件放 src/components/（含 home/、conversation/、demo/、wiki/、skills/、admin/、ui/），状态放 src/stores/（conversationStore 使用纯 Zustand 5 不可变更新，不引入 immer），公共工具放 src/utils/（reasoningSteps.ts、codeExtract.ts、errorReporting.ts），测试放各模块 __tests__/ 或同级 *.test.ts(x)。
- HTTP / SSE 基础能力统一收敛在 src/api/client.ts（含 401 单飞 Refresh 并发队列、公开页静默清令牌不强跳登录、uploadFormData、getText、postRaw、patch 与 X-Request-Id / X-Client-Version 透传），业务模块不要各自手写 fetch 封装。
- SSE 状态隔离与轨迹兼容：统一使用 src/hooks/useSSE.ts（已消除文本分片 O(N^2) 数组拷贝，parseSourcesChunk 完整透传 headingPath/sectionId/nodeId 与四通道分值）。Demo 生成走默认 scope=demo（绑定 demoStore 与模块级 controller，切页保活且不误杀旧流）；多轮对话与 Skills 提取走 scope=local（独立本地状态，组件卸载自动 abort）。ReAct 推理轨迹统一经 src/utils/reasoningSteps.ts 解析，同时兼容新结构化 JSON 与旧字符串 tool_call/tool_result 并按 toolCallId 精确配对。
- 代码实时预览与自修复：代码块提取与模板识别统一经 src/utils/codeExtract.ts；DemoPage 与 ConversationPage/MessageBubble 均按需懒加载 SandpackPreview 并对接 POST /api/demos/verify，报错回传 Agent 自动修复严格受 repairRound <= 2 硬限约束。
- 认证与后台守卫：认证状态只走 src/stores/authStore.ts（监听 auth-session-expired 同步清理，LoginPage 支持登录后安全回跳原访问路径），请求带 Authorization: Bearer <accessToken>；/admin/* 由 AdminPage 先按登录态与 user.isAdmin 拦截（后端邮箱白名单为最终强鉴权）。
- 安全渲染：LLM 输出 Markdown 一律经 src/components/ui/MarkdownView.tsx（react-markdown + rehype-sanitize 协议白名单）。

## 自检

改动 .ts / .tsx 后必须在 frontend/ 下运行以下全部命令并确认通过：

```bash
npm run test    # Vitest 4 单元测试（vitest run）
npm run lint    # ESLint 10 静态检查（eslint src，要求 0 error）
npm run build   # 生产构建（tsc -b && vite build）
```
