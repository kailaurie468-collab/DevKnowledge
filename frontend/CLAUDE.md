# frontend — AI 开发指南

先读根 CLAUDE.md 的硬性规则，再读本文件。模块落点以 CODE_MAP.md 为准。

## 适用场景

页面、组件、路由、SSE 流式、Zustand、前端 API 客户端、单元测试与静态检查。

## 约定

- 函数式组件 + Hooks；样式用 Tailwind CSS v4 原子类，保持全站温暖纸感阅读美学，不新增 CSS 框架，不引入重型粒子/动画特效库。
- 路由拆分与按需加载：/ 为独立前沿技术展示页（LandingPage.tsx），/workspace 为工作台首页（HomePage.tsx）；App.tsx 使用 React.lazy 全路由懒加载，WikiGraph3D 独立拆包隔离 three 依赖。
- 目录规范：接口客户端放 src/api/，类型放 src/types/，页面放 src/pages/，可复用组件放 src/components/，状态放 src/stores/，测试放各模块 __tests__/ 或 src/test/。
- HTTP / SSE 基础能力统一收敛在 src/api/client.ts（含 401 单飞 Refresh 并发队列、uploadFormData、getText、postRaw 与 X-Request-Id / X-Client-Version 透传），业务模块不要各自手写 fetch 封装。
- SSE 状态隔离：统一使用 src/hooks/useSSE.ts。Demo 生成走默认 scope=demo（绑定 demoStore 与模块级 controller，切页保活且不误杀旧流）；Skills 提取等场景走 scope=local（独立本地状态，组件卸载自动 abort）。
- 认证与后台守卫：认证状态只走 src/stores/authStore.ts，请求带 Authorization: Bearer <accessToken>；/admin/* 由 AdminPage 先按登录态与 user.isAdmin 拦截（后端邮箱白名单为最终强鉴权）。
- 安全渲染：LLM 输出 Markdown 一律经 src/components/ui/MarkdownView.tsx（react-markdown + rehype-sanitize 协议白名单）。

## 自检

改动 .ts / .tsx 后必须在 frontend/ 下运行以下全部命令并确认通过：

```bash
npm run test    # Vitest 4 单元测试（vitest run）
npm run lint    # ESLint 10 静态检查（eslint src，要求 0 error）
npm run build   # 生产构建（tsc -b && vite build）
```
