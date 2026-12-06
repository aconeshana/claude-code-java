import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { InputBar } from './InputBar'
import { useComposerDrafts } from '../store/composerDrafts'
import { useQueuedMessages } from '../store/queuedMessages'
import { useEnterBehavior } from '../store/enterBehavior'

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    fetchCommands: vi.fn().mockResolvedValue({ commands: [] }),
    fetchSessionContext: vi.fn().mockResolvedValue(null),
    fetchPermissionMode: vi.fn().mockResolvedValue(null),
  }
})

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  globalThis.IS_REACT_ACT_ENVIRONMENT = true
  localStorage.clear()
  useComposerDrafts.getState().reset()
  useQueuedMessages.getState().reset()
  useEnterBehavior.setState({ behavior: 'queue' })
  container = document.createElement('div')
  document.body.append(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => { root.unmount() })
  container.remove()
  useComposerDrafts.getState().reset()
  useQueuedMessages.getState().reset()
})

function editorContent(): string {
  const el = container.querySelector('[contenteditable="true"]')
  return (el?.textContent ?? '').trim()
}

describe('InputBar per-session draft isolation and queued auto-flush', () => {
  it('isolates unsent drafts per session and restores each session draft when switching back', async () => {
    const onSubmit = vi.fn().mockResolvedValue(undefined)

    // Mount session A with a saved draft
    useComposerDrafts.getState().setDraft('sess-a', 'draft for A', [])
    await act(async () => {
      root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-a" busy={false} />)
      await Promise.resolve()
    })
    expect(editorContent()).toBe('draft for A')

    // Switch to session B — must NOT carry over session A's draft
    await act(async () => {
      root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-b" busy={false} />)
      await Promise.resolve()
    })
    expect(editorContent()).toBe('')

    // Save a draft for session B and switch back to session A
    useComposerDrafts.getState().setDraft('sess-b', 'draft for B', [])
    await act(async () => {
      root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-a" busy={false} />)
      await Promise.resolve()
    })
    expect(editorContent()).toBe('draft for A')

    // Switch back to session B — restores session B's draft
    await act(async () => {
      root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-b" busy={false} />)
      await Promise.resolve()
    })
    expect(editorContent()).toBe('draft for B')
  })

  it('auto-flushes parked queued messages when switching back to a session that finished while away', async () => {
    const onSubmit = vi.fn().mockResolvedValue(undefined)
    useQueuedMessages.getState().enqueue('sess-a', 'send after agent loop')

    // Render session B while busy
    await act(async () => {
      root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-b" busy={true} />)
      await Promise.resolve()
    })
    expect(onSubmit).not.toHaveBeenCalled()

    // Switch back to session A, which is now idle (finished while viewing B)
    await act(async () => {
      root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-a" busy={false} />)
      await Promise.resolve()
    })
    expect(onSubmit).toHaveBeenCalledTimes(1)
    expect(onSubmit).toHaveBeenCalledWith('send after agent loop', { fromQueue: true })
    expect(useQueuedMessages.getState().getItems('sess-a')).toEqual([])
  })
})
