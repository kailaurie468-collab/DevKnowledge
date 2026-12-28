import { describe, it, expect } from 'vitest'
import {
  buildReasoningSteps,
  buildReasoningStepsFromTrajectory,
  extractRouteClarifyOptions,
} from './reasoningSteps'

describe('buildReasoningSteps 公共推理轨迹解析器', () => {
  it('合并同轮相邻流式 thought 增量，并兼容旧字符串格式 tool_call/tool_result 顺序配对', () => {
    const steps = buildReasoningSteps([
      { event: 'thought', data: '先分析' },
      { event: 'thought', data: '并发工具' },
      { event: 'tool_call', data: 'search_kb:{"query":"WebFlux"}' },
      { event: 'tool_call', data: 'search_wiki:{"entity":"SSE"}' },
      { event: 'tool_result', data: 'KB 片段结果' },
      { event: 'tool_result', data: '{"pages":["SSE.md"]}' },
    ])

    expect(steps).toHaveLength(3)
    expect(steps[0]).toMatchObject({
      type: 'thought',
      detail: '先分析并发工具',
    })
    expect(steps[1]).toMatchObject({
      type: 'tool_call',
      title: '调用工具 · search_kb',
      toolResult: 'KB 片段结果',
    })
    // 旧格式普通 JSON 返回文本（无 toolCallId/result/isError 契约键）应按原文完整保留
    expect(steps[2]).toMatchObject({
      type: 'tool_call',
      title: '调用工具 · search_wiki',
      toolResult: '{"pages":["SSE.md"]}',
    })
  })

  it('支持新结构化 JSON 并发乱序 toolCallId 精确配对与 isError 错误标记', () => {
    const steps = buildReasoningSteps([
      {
        event: 'tool_call',
        data: JSON.stringify({
          toolCallId: 'call_1',
          name: 'search_kb',
          arguments: { query: 'useTransition', topK: 5 },
        }),
      },
      {
        event: 'tool_call',
        data: JSON.stringify({
          toolCallId: 'call_2',
          name: 'search_wiki',
          arguments: '{"entity":"React 19"}',
        }),
      },
      // call_2 先返回且失败
      {
        event: 'tool_result',
        data: JSON.stringify({
          toolCallId: 'call_2',
          name: 'search_wiki',
          result: 'Wiki 服务超时（15s）',
          isError: true,
          durationMs: 15000,
        }),
      },
      // call_1 后返回且成功
      {
        event: 'tool_result',
        data: JSON.stringify({
          toolCallId: 'call_1',
          name: 'search_kb',
          result: '命中 3 条相关切片',
          isError: false,
          durationMs: 420,
        }),
      },
    ])

    expect(steps).toHaveLength(2)
    expect(steps[0]).toMatchObject({
      id: 'tool-call_1',
      toolCallId: 'call_1',
      toolName: 'search_kb',
      title: '调用工具 · search_kb',
      toolResult: '命中 3 条相关切片',
      durationMs: 420,
    })
    expect(steps[0].isError).toBeUndefined()

    expect(steps[1]).toMatchObject({
      id: 'tool-call_2',
      toolCallId: 'call_2',
      toolName: 'search_wiki',
      title: '调用工具 · search_wiki',
      toolResult: 'Wiki 服务超时（15s）',
      isError: true,
      durationMs: 15000,
    })
  })

  it('带未知 toolCallId 的 tool_result 不误配给其他未完成 tool_call', () => {
    const steps = buildReasoningSteps([
      {
        event: 'tool_call',
        data: JSON.stringify({
          toolCallId: 'call_a',
          name: 'search_kb',
          arguments: { query: 'A' },
        }),
      },
      {
        event: 'tool_result',
        data: JSON.stringify({
          toolCallId: 'call_orphan',
          name: 'search_wiki',
          result: '',
          isError: true,
        }),
      },
    ])

    expect(steps).toHaveLength(2)
    expect(steps[0].toolResult).toBeUndefined()
    expect(steps[1]).toMatchObject({
      type: 'tool_result',
      title: '工具执行失败 · search_wiki',
      isError: true,
      toolCallId: 'call_orphan',
    })
  })

  it('无 toolCallId 的 tool_result 在混合格式下优先匹配同名未填充工具，否则回退首个未填充步骤', () => {
    const steps = buildReasoningSteps([
      {
        event: 'tool_call',
        data: JSON.stringify({ toolCallId: 'call_1', name: 'search_kb', arguments: {} }),
      },
      {
        event: 'tool_call',
        data: JSON.stringify({ toolCallId: 'call_2', name: 'search_wiki', arguments: {} }),
      },
      {
        event: 'tool_result',
        data: JSON.stringify({ name: 'search_wiki', result: 'Wiki OK', isError: false }),
      },
      {
        event: 'tool_result',
        data: 'KB OK',
      },
    ])

    expect(steps[0].toolResult).toBe('KB OK')
    expect(steps[1].toolResult).toBe('Wiki OK')
  })

  it('buildReasoningStepsFromTrajectory 兼容持久化历史 routeInfo 与扁平轨迹条目', () => {
    const steps = buildReasoningStepsFromTrajectory(
      [
        { event: 'thought', data: '先定位关键文档' },
        {
          toolCallId: 'c1',
          name: 'rag_search',
          arguments: { q: 'Flyway V25' },
          result: '找到迁移规范',
          durationMs: 180,
        },
      ],
      { tier: 'l1_semantic', target: 'kb_rag', latencyMs: 42 }
    )

    expect(steps).toHaveLength(3)
    expect(steps[0].title).toBe('智能分流路由')
    expect(steps[0].durationMs).toBe(42)
    expect(steps[1].type).toBe('thought')
    expect(steps[2]).toMatchObject({
      toolCallId: 'c1',
      toolName: 'rag_search',
      toolResult: '找到迁移规范',
      durationMs: 180,
    })
  })

  it('extractRouteClarifyOptions 从最近 route 事件去重提取建议选项', () => {
    const opts = extractRouteClarifyOptions([
      {
        event: 'route',
        data: JSON.stringify({ clarifyOptions: ['旧建议'] }),
      },
      {
        event: 'route',
        data: JSON.stringify({ clarifyOptions: [' 补充版本 ', '补充报错', '补充版本', ''] }),
      },
    ])
    expect(opts).toEqual(['补充版本', '补充报错'])
  })
})
