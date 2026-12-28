import { describe, it, expect, beforeEach } from 'vitest'
import { renderHook, act } from '@testing-library/react'
import {
  extractMetadataDemoId,
  parseSourcesChunk,
  sanitizeHttpUrl,
  useSSE,
  type SSEChunk,
} from '@/hooks/useSSE'
import { useDemoStore } from '@/stores/demoStore'

describe('useSSE 溯源解析、metadata demoId 捕获与零文本拷贝优化', () => {
  beforeEach(() => {
    useDemoStore.getState().reset()
  })

  it('parseSourcesChunk 保留 knowledge_link 的 sourceType 与安全 http/https url，拦截危险协议', () => {
    expect(sanitizeHttpUrl('https://react.dev/reference/react/useEffect')).toBe(
      'https://react.dev/reference/react/useEffect'
    )
    expect(sanitizeHttpUrl('javascript:alert(1)')).toBeUndefined()
    expect(sanitizeHttpUrl('data:text/html,boom')).toBeUndefined()

    const raw = JSON.stringify([
      {
        sourceType: 'knowledge_link',
        title: 'React useEffect 官方文档',
        url: 'https://react.dev/reference/react/useEffect',
        category: 'React',
        snippet: 'Synchronize a component with an external system.',
        score: 0.94,
      },
      {
        sourceType: 'knowledge_link',
        title: '伪造危险外链',
        url: 'javascript:alert(1)',
        snippet: 'bad link',
      },
      {
        sourceType: 'wiki_graph',
        title: 'ReAct Harness',
        pagePath: 'concepts/react-harness.md',
        snippet: '双链概念页',
      },
      {
        sourceType: 'kb_rag',
        title: 'hooks.md',
        filename: 'hooks.md',
        snippet: '知识库切片',
      },
    ])

    const parsed = parseSourcesChunk(raw)
    expect(parsed).toHaveLength(4)
    expect(parsed?.[0]).toMatchObject({
      sourceType: 'knowledge_link',
      type: 'knowledge_link',
      title: 'React useEffect 官方文档',
      url: 'https://react.dev/reference/react/useEffect',
      category: 'React',
      score: 0.94,
    })
    expect(parsed?.[1]?.sourceType).toBe('knowledge_link')
    expect(parsed?.[1]?.url).toBeUndefined()
    expect(parsed?.[2]?.sourceType).toBe('wiki')
    expect(parsed?.[3]?.sourceType).toBe('rag')
  })

  it('parseSourcesChunk 放宽保留 headingPath、sectionId、nodeId 与四通道独立分值字段', () => {
    const raw = JSON.stringify([
      {
        sourceType: 'kb_rag',
        title: 'ViewModel 章节',
        filename: 'android-viewmodel.md',
        headingPath: 'android-viewmodel.md > SavedStateHandle',
        sectionId: 'sec-001',
        nodeId: 'node-1-2',
        bm25Score: 1.42,
        vectorScore: 0.87,
        rrfScore: 0.032,
        rerankScore: 0.91,
        scoreChannel: 'RERANK',
        snippet: 'SavedStateHandle 可在进程重建后恢复状态',
      },
      {
        sourceType: 'kb_rag',
        title: '过滤非有限数值',
        filename: 'bad.md',
        bm25Score: null,
        vectorScore: '0.5',
        snippet: '忽略非法分值',
      },
    ])

    const parsed = parseSourcesChunk(raw)
    expect(parsed).toHaveLength(2)
    expect(parsed?.[0]).toMatchObject({
      sourceType: 'rag',
      headingPath: 'android-viewmodel.md > SavedStateHandle',
      sectionId: 'sec-001',
      nodeId: 'node-1-2',
      bm25Score: 1.42,
      vectorScore: 0.87,
      rrfScore: 0.032,
      rerankScore: 0.91,
      scoreChannel: 'RERANK',
    })
    expect(parsed?.[1]?.bm25Score).toBeUndefined()
    expect(parsed?.[1]?.vectorScore).toBeUndefined()
  })

  it('extractMetadataDemoId 仅从合法 metadata JSON 提取 demoId', () => {
    expect(extractMetadataDemoId('{"demoId":"demo-uuid-001"}')).toBe('demo-uuid-001')
    expect(extractMetadataDemoId('[DONE]')).toBeNull()
    expect(extractMetadataDemoId('{}')).toBeNull()
  })

  it('流式 text chunk 不再追加拷贝 events 数组，且未下发 metadata 时 latestGeneratedDemoId 保持 null', async () => {
    const { result } = renderHook(() => useSSE({ scope: 'demo' }))

    async function* mockClarifyStream(): AsyncGenerator<SSEChunk> {
      yield {
        event: 'route',
        data: '{"target":"clarify_or_refuse","clarifyOptions":["补充框架版本"]}',
      }
      for (let i = 0; i < 25; i += 1) {
        yield { event: 'text', data: `token-${i} ` }
      }
    }

    await act(async () => {
      await result.current.stream(() => mockClarifyStream())
    })

    // 25 个 text chunk 仅拼接到 output，events 数组只保留 1 条非文本 route 事件
    expect(result.current.events).toHaveLength(1)
    expect(result.current.events[0].event).toBe('route')
    expect(result.current.lastEventIsText).toBe(true)
    expect(result.current.output).toContain('token-0 ')
    expect(result.current.output).toContain('token-24 ')
    // clarify_or_refuse 未落库、未下发 metadata，绝不绑定旧 demoId
    expect(useDemoStore.getState().latestGeneratedDemoId).toBeNull()

    // 正常落库流下发 metadata 时，demoStore 持久保存 latestGeneratedDemoId
    async function* mockPersistedStream(): AsyncGenerator<SSEChunk> {
      yield { event: 'text', data: 'ok' }
      yield { event: 'metadata', data: '{"demoId":"persisted-demo-99"}' }
    }

    await act(async () => {
      await result.current.stream(() => mockPersistedStream())
    })
    expect(useDemoStore.getState().latestGeneratedDemoId).toBe('persisted-demo-99')
  })

  it('useLocalSSE 同样不为 text chunk 复制 events 数组', async () => {
    const { result } = renderHook(() => useSSE({ scope: 'local' }))

    async function* mockSkillExtractStream(): AsyncGenerator<SSEChunk> {
      for (let i = 0; i < 15; i += 1) {
        yield { event: 'text', data: `step-${i};` }
      }
      yield { event: 'saved', data: '{"skillId":"sk-1"}' }
    }

    await act(async () => {
      await result.current.stream(() => mockSkillExtractStream())
    })

    expect(result.current.output).toContain('step-0;')
    expect(result.current.events).toHaveLength(1)
    expect(result.current.events[0].event).toBe('saved')
    expect(result.current.lastEventIsText).toBe(false)
  })

  it('相邻 thought 分片原地合并为单条事件，被 tool_call 隔开的思考段保持独立', async () => {
    const demoHook = renderHook(() => useSSE({ scope: 'demo' }))
    const localHook = renderHook(() => useSSE({ scope: 'local' }))

    async function* mockReasoningStream(): AsyncGenerator<SSEChunk> {
      for (let i = 0; i < 30; i += 1) {
        yield { event: 'thought', data: `第1轮-${i} ` }
      }
      yield { event: 'tool_call', data: '{"name":"search_kb","arguments":"{}"}' }
      for (let i = 0; i < 20; i += 1) {
        yield { event: 'thought', data: `第2轮-${i} ` }
      }
      yield { event: 'text', data: '最终答案' }
    }

    await act(async () => {
      await demoHook.result.current.stream(() => mockReasoningStream())
      await localHook.result.current.stream(() => mockReasoningStream())
    })

    for (const events of [demoHook.result.current.events, localHook.result.current.events]) {
      expect(events).toHaveLength(3)
      expect(events[0].event).toBe('thought')
      expect(events[0].data).toContain('第1轮-0 ')
      expect(events[0].data).toContain('第1轮-29 ')
      expect(events[1].event).toBe('tool_call')
      expect(events[2].event).toBe('thought')
      expect(events[2].data).toContain('第2轮-0 ')
      expect(events[2].data).toContain('第2轮-19 ')
    }
  })
})
