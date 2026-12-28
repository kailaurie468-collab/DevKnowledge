import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from '@testing-library/react'
import { useState } from 'react'
import { ChatInput } from '@/components/conversation/ChatInput'
import { matchSlashCommands, SLASH_COMMANDS } from '@/components/ui/SlashCommandMenu'

function ControlledChatInput({ onSend = vi.fn() }: { onSend?: () => void }) {
  const [value, setValue] = useState('')
  return (
    <ChatInput
      value={value}
      isStreaming={false}
      onChange={setValue}
      onSend={onSend}
      onStop={vi.fn()}
    />
  )
}

describe('SlashCommandMenu 与 ChatInput Slash 路由提示', () => {
  it('matchSlashCommands 支持全部命令、前缀过滤、别名匹配与空格收起', () => {
    expect(matchSlashCommands('hello')).toBeNull()
    expect(matchSlashCommands('/')).toHaveLength(SLASH_COMMANDS.length)
    expect(matchSlashCommands('/w')?.map((c) => c.command)).toEqual(['/wiki'])
    expect(matchSlashCommands('/rag')?.map((c) => c.command)).toEqual(['/kb'])
    expect(matchSlashCommands('/chat')?.map((c) => c.command)).toEqual(['/direct'])
    expect(matchSlashCommands('/kb 查询 ViewModel')).toBeNull()
  })

  it('在输入框键入 / 弹出菜单，支持方向键选择与 Enter 补全带空格且不误发', () => {
    const onSend = vi.fn()
    render(<ControlledChatInput onSend={onSend} />)

    const textarea = screen.getByLabelText('多轮对话输入框') as HTMLTextAreaElement
    fireEvent.change(textarea, { target: { value: '/' } })

    expect(screen.getByRole('listbox', { name: 'Slash 路由命令提示' })).toBeInTheDocument()
    expect(screen.getByText('/kb')).toBeInTheDocument()
    expect(screen.getByText('/wiki')).toBeInTheDocument()

    // 向下选第二项 /wiki，再按 Enter 补全为 "/wiki " 且不触发发送
    fireEvent.keyDown(textarea, { key: 'ArrowDown' })
    fireEvent.keyDown(textarea, { key: 'Enter' })

    expect(textarea.value).toBe('/wiki ')
    expect(onSend).not.toHaveBeenCalled()
    expect(screen.queryByRole('listbox', { name: 'Slash 路由命令提示' })).not.toBeInTheDocument()
  })

  it('按 Esc 可关闭提示菜单，输入正文后按 Enter 正常发送', () => {
    const onSend = vi.fn()
    render(<ControlledChatInput onSend={onSend} />)

    const textarea = screen.getByLabelText('多轮对话输入框') as HTMLTextAreaElement
    fireEvent.change(textarea, { target: { value: '/d' } })
    expect(screen.getByRole('listbox', { name: 'Slash 路由命令提示' })).toBeInTheDocument()

    fireEvent.keyDown(textarea, { key: 'Escape' })
    expect(screen.queryByRole('listbox', { name: 'Slash 路由命令提示' })).not.toBeInTheDocument()

    fireEvent.change(textarea, { target: { value: '/direct 你好' } })
    fireEvent.keyDown(textarea, { key: 'Enter' })
    expect(onSend).toHaveBeenCalledTimes(1)
  })
})
