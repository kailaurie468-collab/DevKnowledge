import { create } from 'zustand'
import { appendCoalescedEvent, type SSEChunk } from '@/hooks/useSSE'
import type { DemoSourceItem } from '@/types/api'

interface DemoState {
  isStreaming: boolean
  output: string
  events: SSEChunk[]
  sources: DemoSourceItem[]
  lastEventIsText: boolean
  latestGeneratedDemoId: string | null
  setIsStreaming: (v: boolean) => void
  appendOutput: (text: string) => void
  addEvent: (event: SSEChunk) => void
  setSources: (sources: DemoSourceItem[]) => void
  setLatestGeneratedDemoId: (id: string | null) => void
  reset: () => void
}

/**
 * Demo 全局流式状态（切页后保留当前生成进度、产物、引用来源与已落库 demoId）
 */
export const useDemoStore = create<DemoState>((set) => ({
  isStreaming: false,
  output: '',
  events: [],
  sources: [],
  lastEventIsText: false,
  latestGeneratedDemoId: null,
  setIsStreaming: (v) => set({ isStreaming: v }),
  appendOutput: (text) =>
    set((s) =>
      s.lastEventIsText
        ? { output: s.output + text }
        : { output: s.output + text, lastEventIsText: true }
    ),
  addEvent: (event) =>
    set((s) => ({ events: appendCoalescedEvent(s.events, event), lastEventIsText: false })),
  setSources: (sources) => set({ sources }),
  setLatestGeneratedDemoId: (id) => set({ latestGeneratedDemoId: id }),
  reset: () =>
    set({
      isStreaming: false,
      output: '',
      events: [],
      sources: [],
      lastEventIsText: false,
      latestGeneratedDemoId: null,
    }),
}))
