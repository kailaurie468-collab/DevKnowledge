/** 引导单步定义（纯数据模块，无 React 依赖，tourStore 与 GuidedTour 共用） */
export type TourPopoverSide = 'top' | 'right' | 'bottom' | 'left'
export type TourPopoverAlign = 'start' | 'center' | 'end'

export interface TourStep {
  /** 需要导航到的路由；null 表示留在当前页 */
  page: string | null
  /** 聚光灯目标选择器（[data-tour=...]）；null 表示居中卡片（无目标） */
  target: string | null
  /** 聚光灯提示卡片偏好弹出方向（窄屏由 driver.js 自动防溢出调整） */
  side?: TourPopoverSide
  /** 聚光灯提示卡片偏好对齐方式 */
  align?: TourPopoverAlign
  title: string
  content: string
}

export const TOUR_STEPS: TourStep[] = [
  {
    page: null,
    target: '[data-tour="sidebar"]',
    side: 'right',
    align: 'start',
    title: '👋 欢迎使用 DevKnowledge',
    content:
      '用 30 秒带你快速上手。左侧导航分为「工作台」（多轮对话、Demo 生成、Skills）与「知识资产」（知识搜索、知识库、Wiki 图谱）；右上角可随时切换深浅主题、重看引导或提交反馈。',
  },
  {
    page: '/settings/ai',
    target: '[data-tour="ai-add-btn"]',
    side: 'right',
    align: 'center',
    title: '第 1 站：配置 AI 与多模型',
    content:
      '先添加一个 OpenAI 兼容服务（API 地址 + Key），同一配置可维护多个模型 ID。设为默认用于 Demo 生成，保存后点「测试连接」还会自动探测上游是否支持 KV Cache 缓存。',
  },
  {
    page: '/kb',
    target: '[data-tour="kb-create-btn"]',
    side: 'bottom',
    align: 'end',
    title: '第 2 站：知识库与 Wiki 图谱',
    content:
      '上传 md / pdf / docx 自动完成 AST 父子分块与混合检索（需先配置 Embedding AI）；小体量知识库可开启 CAG 全量注入，也能一键编译实体派生 Wiki 双链与 3D 图谱。',
  },
  {
    page: '/demos',
    target: '[data-tour="demo-prompt"]',
    side: 'right',
    align: 'start',
    title: '第 3 站：Demo 生成与实时沙箱',
    content:
      '输入需求或键入 / 切换路由，按需挂载 Skills、知识库与 Wiki；系统经 L0–L3 智能分流与 ReAct 工具链流式输出代码，并支持 Sandpack 实时预览、编译校验与自动修复。',
  },
  {
    page: '/conversations',
    target: '[data-tour="conversation-composer"]',
    side: 'top',
    align: 'center',
    title: '🎉 第 4 站：多轮对话，一切就绪',
    content:
      '支持多轮追问、指代消解与 / 快捷路由；底栏可为单个会话独立切换模型，实时查看上下文占用与 KV 缓存命中率，切走会话也会在后台并行生成不中断。回答可随时点赞或点踩反馈，现在就可以开始提问！',
  },
]
