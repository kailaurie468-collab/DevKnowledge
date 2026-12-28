import { api } from './client'

export interface LandingFunClickStatus {
  totalCount: number
  clickedToday: boolean
  alreadyClicked?: boolean
}

export const landingApi = {
  /** 查询首页「确实好玩」全站总点击数与今日是否已点 */
  getFunClicks: () => api.get<LandingFunClickStatus>('/public/landing/fun-clicks'),

  /** 记录一次「确实好玩」点击（服务端按用户/访客每日限 1 次） */
  clickFun: () => api.post<LandingFunClickStatus>('/public/landing/fun-clicks'),
}
