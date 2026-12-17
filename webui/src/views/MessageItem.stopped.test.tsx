import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { MessageItem } from './MessageItem'
import { buildChatFlowEntries } from '../store/stepGroups'
import type { MessageState } from '../store/conversations'
import { useSessions } from '../store/sessions'

vi.mock('../api/client', () => ({
  executeRewind: vi.fn(),
  submitTurn: vi.fn(),
  fetchSnapshot: vi.fn(),
  forkSession: vi.fn(),
  previewRewind: vi.fn(),
}))

let host: HTMLDivElement | null = null
let root: Root | null = null

beforeEach(() => {
  host = document.createElement('div')
  document.body.appendChild(host)
  root = createRoot(host)
  useSessions.setState({ selectedSessionId: 'sess-1' })
})

afterEach(() => {
  act(() => { root?.unmount() })
  host?.remove()
  host = null
  root = null
})

describe('MessageItem stopped marker (upstream AssistantMarkdown.module.css .stopped)', () => {
  it('renders the quiet inline stopped tag without action chrome for a contentless stopped assistant row', async () => {
    const stoppedAssistant: Extract<MessageState, { kind: 'assistant' }> = {
      id: 'a-stopped',
      kind: 'assistant',
      textBlocks: [],
      thinkingBlocks: [],
      toolCalls: [],
      open: false,
      time: 1_700_000_000_000,
      stopped: true,
    }

    await act(async () => {
      root!.render(<MessageItem message={stoppedAssistant} showTail sessionId="sess-1" />)
    })

    const tag = host!.querySelector('[data-turn-stopped="true"]')
    expect(tag).not.toBeNull()
    expect(tag!.textContent?.trim()).toBe('Stopped')
    // No copy/fork/retry footer chrome on a contentless stopped marker row.
    expect(host!.querySelector('[data-message-action="fork"]')).toBeNull()
  })

  it('keeps the stopped marker outside step-process grouping when an interrupted assistant step only had tool calls', () => {
    const messages: readonly MessageState[] = [
      { id: 'u1', kind: 'user', text: 'run' },
      {
        id: 'a1',
        kind: 'assistant',
        textBlocks: [],
        thinkingBlocks: [],
        toolCalls: [{
          toolUseId: 'tu-1',
          name: 'Bash',
          args: { command: 'sleep 10' },
          status: 'failed',
          ready: true,
          resultData: null,
          resultType: null,
          resultError: 'Interrupted',
          transcriptPath: null,
          locations: null,
          progress: [],
        }],
        open: false,
        stopped: true,
      },
    ]

    const entries = buildChatFlowEntries(messages, false)
    expect(entries.some((e) => e.kind === 'message' && e.message.id === 'a1' && e.part === 'response')).toBe(true)
  })
})
