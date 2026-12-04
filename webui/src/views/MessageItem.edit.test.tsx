import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { MessageItem } from './MessageItem'
import { useConversations, type MessageState } from '../store/conversations'
import { useSessions } from '../store/sessions'

const executeRewindMock = vi.fn()
const submitTurnMock = vi.fn()
const fetchSnapshotMock = vi.fn()

vi.mock('../api/client', () => ({
  executeRewind: (...args: unknown[]) => executeRewindMock(...args),
  submitTurn: (...args: unknown[]) => submitTurnMock(...args),
  fetchSnapshot: (...args: unknown[]) => fetchSnapshotMock(...args),
  forkSession: vi.fn(),
  previewRewind: vi.fn(),
}))

let host: HTMLDivElement | null = null
let root: Root | null = null

beforeEach(() => {
  host = document.createElement('div')
  document.body.appendChild(host)
  root = createRoot(host)
  executeRewindMock.mockReset()
  submitTurnMock.mockReset()
  fetchSnapshotMock.mockReset()
  executeRewindMock.mockResolvedValue({
    rewound_conversation: true,
    rewound_code: false,
    restored_files: [],
    retained_messages: 0,
  })
  submitTurnMock.mockResolvedValue(undefined)
  fetchSnapshotMock.mockResolvedValue({
    session_id: 'sess-1',
    messages: [],
  })
  useSessions.setState({ selectedSessionId: 'sess-1' })
  useConversations.setState({
    conversations: {
      'sess-1': {
        messages: [],
        lastFrameId: 0,
        turnRunning: false,
        lastError: null,
      },
    },
  })
})

afterEach(() => {
  act(() => { root?.unmount() })
  host?.remove()
  host = null
  root = null
})

describe('MessageItem inline edit-and-resend (flat rounded UI, no secondary modal)', () => {
  const userMessage: Extract<MessageState, { kind: 'user' }> = {
    id: 'msg-u1',
    kind: 'user',
    text: '原始问题',
  }

  it('renders a flat full-width rounded editor with 取消/发送 buttons and no hint text, and submits directly without opening RewindConfirmModal', async () => {
    await act(async () => {
      root!.render(<MessageItem message={userMessage} sessionId="sess-1" />)
    })

    const editBtn = host!.querySelector('[data-message-action="edit-resend"]') as HTMLButtonElement | null
    expect(editBtn).not.toBeNull()

    await act(async () => { editBtn!.click() })

    const editor = host!.querySelector('[data-testid="user-inline-editor"]') as HTMLDivElement | null
    expect(editor).not.toBeNull()
    expect(editor!.style.width).toBe('100%')
    expect(editor!.style.boxShadow).toBe('none')
    expect(editor!.textContent).not.toContain('Enter 继续')
    expect(editor!.textContent).not.toContain('Esc 取消')

    const submitBtn = host!.querySelector('[data-testid="user-edit-submit"]') as HTMLButtonElement | null
    expect(submitBtn).not.toBeNull()
    expect(submitBtn!.textContent?.trim()).toBe('发送')

    await act(async () => { submitBtn!.click() })

    // No secondary confirmation modal should ever appear
    expect(document.querySelector('[data-testid="rewind-confirm-modal"]')).toBeNull()
    expect(executeRewindMock).toHaveBeenCalledWith('sess-1', 'msg-u1', 'conversation_only')
    expect(submitTurnMock).toHaveBeenCalledWith('sess-1', '原始问题')
  })
})
