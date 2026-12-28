import { api } from './client'

export interface FeedbackRequest {
  feedbackType: string
  content: string
  contact?: string
  page?: string
  requestId?: string
}

export const telemetryApi = {
  submitFeedback: (request: FeedbackRequest) =>
    api.post<void>('/feedback', request),
}
