import { create } from 'zustand'
import type { SSEChunk } from '@/hooks/useSSE'
import type { DemoSourceItem } from '@/types/api'

interface DemoState {
  isStreaming: boolean
  output: string
  events: SSEChunk[]
  sources: DemoSourceItem[]
  setIsStreaming: (v: boolean) => void
  appendOutput: (text: string) => void
  addEvent: (event: SSEChunk) => void
  setSources: (sources: DemoSourceItem[]) => void
  reset: () => void
}

/**
 * Demo 全局流式状态（切页后保留当前生成进度、产物与引用来源）
 */
export const useDemoStore = create<DemoState>((set) => ({
  isStreaming: false,
  output: '',
  events: [],
  sources: [],
  setIsStreaming: (v) => set({ isStreaming: v }),
  appendOutput: (text) => set((s) => ({ output: s.output + text })),
  addEvent: (event) => set((s) => ({ events: [...s.events, event] })),
  setSources: (sources) => set({ sources }),
  reset: () => set({ isStreaming: false, output: '', events: [], sources: [] }),
}))
