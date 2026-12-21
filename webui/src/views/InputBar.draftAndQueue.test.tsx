import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { $createParagraphNode, $createTextNode, $getRoot, type LexicalEditor } from 'lexical'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { InputBar } from './InputBar'
import type { DraftAttachment } from '../attachments/attachments'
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

  it('preserves pasted image previewUrl across session switches and revokes it only on remove or submit', async () => {
    const originalRevoke = URL.revokeObjectURL
    const revokeSpy = vi.fn()
    URL.revokeObjectURL = revokeSpy as unknown as typeof URL.revokeObjectURL

    try {
      const onSubmit = vi.fn().mockResolvedValue(undefined)
      const imageDraft: DraftAttachment = {
        id: 101,
        name: 'screenshot.png',
        mediaType: 'image/png',
        isImage: true,
        bytes: 4,
        base64: 'iVBORw==',
        previewUrl: 'blob:mock-session-a-img',
      }

      // 1. Open new session (Hero / null) or session A with a pasted image attachment
      useComposerDrafts.getState().setDraft('sess-a', '', [imageDraft])
      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-a" busy={false} />)
        await Promise.resolve()
      })
      expect(container.querySelector('img')?.getAttribute('src')).toBe('blob:mock-session-a-img')
      expect(revokeSpy).not.toHaveBeenCalled()

      // 2. Switch to another session B — AttachmentChip unmounts, but previewUrl MUST NOT be revoked
      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-b" busy={false} />)
        await Promise.resolve()
      })
      expect(container.querySelector('img')).toBeNull()
      expect(revokeSpy).not.toHaveBeenCalled()

      // 3. Switch back to session A — preview thumbnail still has the valid, unrevoked blob URL
      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-a" busy={false} />)
        await Promise.resolve()
      })
      expect(container.querySelector('img')?.getAttribute('src')).toBe('blob:mock-session-a-img')
      expect(revokeSpy).not.toHaveBeenCalled()

      // 4. Removing the attachment explicitly revokes its previewUrl
      const removeBtn = container.querySelector<HTMLButtonElement>('button[aria-label="移除附件 screenshot.png"]')
      expect(removeBtn).not.toBeNull()
      await act(async () => {
        removeBtn!.click()
        await Promise.resolve()
      })
      expect(container.querySelector('img')).toBeNull()
      expect(revokeSpy).toHaveBeenCalledTimes(1)
      expect(revokeSpy).toHaveBeenCalledWith('blob:mock-session-a-img')
    } finally {
      URL.revokeObjectURL = originalRevoke
    }
  })

  it('preserves Hero (new session) image previewUrl across full InputBar unmount/remount and revokes on submit', async () => {
    const originalRevoke = URL.revokeObjectURL
    const revokeSpy = vi.fn()
    URL.revokeObjectURL = revokeSpy as unknown as typeof URL.revokeObjectURL

    try {
      const onSubmit = vi.fn().mockResolvedValue(undefined)
      const heroImage: DraftAttachment = {
        id: 202,
        name: 'hero-paste.png',
        mediaType: 'image/png',
        isImage: true,
        bytes: 4,
        base64: 'iVBORw==',
        previewUrl: 'blob:mock-hero-img',
      }

      useComposerDrafts.getState().setDraft(null, '', [heroImage])
      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId={null} busy={false} />)
        await Promise.resolve()
      })
      expect(container.querySelector('img')?.getAttribute('src')).toBe('blob:mock-hero-img')

      // Simulate navigating away from HeroHome (unmounting InputBar) and returning
      await act(async () => {
        root.render(<div />)
        await Promise.resolve()
      })
      expect(revokeSpy).not.toHaveBeenCalled()

      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId={null} busy={false} />)
        await Promise.resolve()
      })
      expect(container.querySelector('img')?.getAttribute('src')).toBe('blob:mock-hero-img')
      expect(revokeSpy).not.toHaveBeenCalled()

      // Submitting clears the draft and revokes the previewUrl
      const sendBtn = container.querySelector<HTMLButtonElement>('button[aria-label="发送"]')
      expect(sendBtn).not.toBeNull()
      await act(async () => {
        sendBtn!.click()
        await Promise.resolve()
      })
      expect(onSubmit).toHaveBeenCalledTimes(1)
      expect(revokeSpy).toHaveBeenCalledTimes(1)
      expect(revokeSpy).toHaveBeenCalledWith('blob:mock-hero-img')
    } finally {
      URL.revokeObjectURL = originalRevoke
    }
  })

  it('enables Send and captures typed text immediately on a freshly mounted empty session composer', async () => {
    const onSubmit = vi.fn().mockResolvedValue(undefined)

    // Exact HeroHome -> ConversationRoot transition: mount InputBar for a brand-new session with empty draft.
    await act(async () => {
      root.render(
        <InputBar
          disabled={false}
          placeholder="Type…"
          onSubmit={onSubmit}
          sessionId="sess-fresh-empty"
          busy={false}
        />,
      )
      await Promise.resolve()
    })

    const editable = container.querySelector('[contenteditable="true"]') as unknown as {
      __lexicalEditor?: LexicalEditor
    } | null
    expect(editable?.__lexicalEditor).toBeDefined()

    // User types into the freshly mounted empty Lexical editor:
    await act(async () => {
      editable!.__lexicalEditor!.update(() => {
        const rootNode = $getRoot()
        rootNode.clear()
        const p = $createParagraphNode()
        p.append($createTextNode('/goal clear'))
        rootNode.append(p)
      })
      await Promise.resolve()
    })

    const sendBtn = container.querySelector<HTMLButtonElement>('button[aria-label="发送"]')
    expect(sendBtn).not.toBeNull()
    expect(sendBtn!.disabled).toBe(false)

    await act(async () => {
      sendBtn!.click()
      await Promise.resolve()
    })
    expect(onSubmit).toHaveBeenCalledWith('/goal clear')
  })

  it('binds async-read attachments to the originating session when switching sessions mid-read', async () => {
    const onSubmit = vi.fn().mockResolvedValue(undefined)
    const originalCreateObjectURL = URL.createObjectURL
    const originalRevokeObjectURL = URL.revokeObjectURL
    URL.createObjectURL = vi.fn(() => 'blob:async-sess-a-img')
    URL.revokeObjectURL = vi.fn()

    try {
      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-a" busy={false} />)
        await Promise.resolve()
      })

      let resolveBuffer!: (buf: ArrayBuffer) => void
      const pendingBuffer = new Promise<ArrayBuffer>((resolve) => {
        resolveBuffer = resolve
      })
      const slowFile = new File([new Uint8Array([137, 80, 78, 71])], 'slow.png', { type: 'image/png' })
      Object.defineProperty(slowFile, 'arrayBuffer', {
        value: () => pendingBuffer,
      })

      const fileInput = container.querySelector<HTMLInputElement>('input[type="file"]')
      expect(fileInput).not.toBeNull()
      Object.defineProperty(fileInput!, 'files', {
        configurable: true,
        value: [slowFile],
      })

      await act(async () => {
        fileInput!.dispatchEvent(new Event('change', { bubbles: true }))
        await Promise.resolve()
      })

      // Switch to sess-b BEFORE slowFile.arrayBuffer() resolves
      useComposerDrafts.getState().setDraft('sess-b', 'existing B text', [])
      await act(async () => {
        root.render(<InputBar disabled={false} placeholder="Type…" onSubmit={onSubmit} sessionId="sess-b" busy={false} />)
        await Promise.resolve()
      })
      expect(editorContent()).toBe('existing B text')

      // Now finish reading slowFile from sess-a
      await act(async () => {
        resolveBuffer(new Uint8Array([137, 80, 78, 71]).buffer)
        await pendingBuffer
        await Promise.resolve()
        await Promise.resolve()
      })

      // sess-b must remain untouched (no leaked img chip or overwritten draft), while sess-a receives its image!
      expect(container.querySelectorAll('img').length).toBe(0)
      expect(useComposerDrafts.getState().getDraft('sess-b').text).toBe('existing B text')
      expect(useComposerDrafts.getState().getDraft('sess-b').attachments).toHaveLength(0)
      expect(useComposerDrafts.getState().getDraft('sess-a').attachments).toHaveLength(1)
      expect(useComposerDrafts.getState().getDraft('sess-a').attachments[0]?.previewUrl).toBe('blob:async-sess-a-img')
    } finally {
      URL.createObjectURL = originalCreateObjectURL
      URL.revokeObjectURL = originalRevokeObjectURL
    }
  })
})
