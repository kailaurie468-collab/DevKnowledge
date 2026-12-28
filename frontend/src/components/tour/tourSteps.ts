/** 引导单步定义（纯数据模块，无 React 依赖，tourStore 与 GuidedTour 共用） */
export interface TourStep {
  /** 需要导航到的路由；null 表示留在当前页 */
  page: string | null
  /** 聚光灯目标选择器（[data-tour=...]）；null 表示居中卡片（无目标） */
  target: string | null
  title: string
  content: string
}

export const TOUR_STEPS: TourStep[] = [
  {
    page: null,
    target: '[data-tour="sidebar"]',
    title: '👋 欢迎使用 DevKnowledge',
    content:
      '用 30 秒带你过一遍核心玩法。左侧是全局导航——知识搜索、Demo 生成、Skills、知识库、Wiki 图谱，随时可以点「跳过」。',
  },
  {
    page: '/settings/ai',
    target: '[data-tour="ai-add-btn"]',
    title: '第 1 站：配置 AI 服务',
    content:
      '生成 Demo 前，先在这里添加一个 OpenAI 兼容的 AI 服务（API 地址 + Key）。保存并设为默认配置后点「测试连接」验证通过，即可开始使用。',
  },
  {
    page: '/demos',
    target: '[data-tour="demo-prompt"]',
    title: '第 2 站：智能分流生成 Demo',
    content:
      '一句话描述需求，开启「智能分流 (Auto)」后系统会自动判断意图，按需联动知识库 RAG、Wiki 双链图谱与 ReAct 工具链流式生成可运行代码。',
  },
  {
    page: '/kb',
    target: '[data-tour="kb-create-btn"]',
    title: '第 3 站：搭建你的知识库',
    content:
      '上传 md / pdf / docx 文档建知识库（需先在设置里配好 Embedding AI），还可一键导入 Wiki 抽取实体并生成 3D 知识图谱。',
  },
  {
    page: null,
    target: null,
    title: '🎉 一切就绪！',
    content:
      '主流程就是：配 AI → 建知识库或沉淀 Wiki 双链图谱 → 挂载 Skills 与智能分流生成 Demo。生成后可随时点赞或点踩反馈，遇到问题点右上角的反馈按钮。',
  },
]
