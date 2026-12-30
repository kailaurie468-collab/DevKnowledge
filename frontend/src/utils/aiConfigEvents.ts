/** 跨组件 AI 配置变更通知事件名 */
export const AI_CONFIGS_CHANGED_EVENT = 'devknowledge:ai-configs-changed'

/**
 * 广播 AI 配置列表已变更（如信封领取托管额度、导入 API Key 或对话流扣减余额），
 * 供当前挂载的设置页、首页提醒条与多轮对话页静默刷新配置与余额状态。
 */
export function emitAiConfigsChanged(): void {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent(AI_CONFIGS_CHANGED_EVENT))
}

/** 订阅 AI 配置变更事件，返回取消订阅清理函数 */
export function onAiConfigsChanged(listener: () => void): () => void {
  if (typeof window === 'undefined') return () => {}
  const handler = () => listener()
  window.addEventListener(AI_CONFIGS_CHANGED_EVENT, handler)
  return () => window.removeEventListener(AI_CONFIGS_CHANGED_EVENT, handler)
}
