import { create } from 'zustand'
import type { DraftAttachment } from '../attachments/attachments'

export interface ComposerDraft {
  readonly text: string
  readonly attachments: readonly DraftAttachment[]
}

const EMPTY_DRAFT: ComposerDraft = { text: '', attachments: [] }
const HERO_DRAFT_KEY = '__hero__'

function draftKey(sessionId: string | null | undefined): string {
  return sessionId == null || sessionId === '' ? HERO_DRAFT_KEY : sessionId
}

function revokePreviewUrl(url: string | null): void {
  if (url != null && typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(url)
  }
}

function revokeUnusedPreviews(
  previous: readonly DraftAttachment[] | undefined,
  kept: readonly DraftAttachment[] = [],
): void {
  if (previous == null || previous.length === 0) return
  const keptUrls = new Set<string>()
  for (const attachment of kept) {
    if (attachment.previewUrl != null) keptUrls.add(attachment.previewUrl)
  }
  for (const attachment of previous) {
    if (attachment.previewUrl != null && !keptUrls.has(attachment.previewUrl)) {
      revokePreviewUrl(attachment.previewUrl)
    }
  }
}

export interface ComposerDraftsStore {
  readonly drafts: Readonly<Record<string, ComposerDraft>>
  getDraft(sessionId: string | null | undefined): ComposerDraft
  setDraft(
    sessionId: string | null | undefined,
    text: string,
    attachments: readonly DraftAttachment[],
  ): void
  clearDraft(sessionId: string | null | undefined): void
  reset(): void
}

export const useComposerDrafts = create<ComposerDraftsStore>((set, get) => ({
  drafts: {},

  getDraft(sessionId) {
    return get().drafts[draftKey(sessionId)] ?? EMPTY_DRAFT
  },

  setDraft(sessionId, text, attachments) {
    const key = draftKey(sessionId)
    const prev = get().drafts[key]
    revokeUnusedPreviews(prev?.attachments, attachments)
    if (text === '' && attachments.length === 0) {
      if (prev === undefined) return
      set((state) => {
        const next = { ...state.drafts }
        delete next[key]
        return { drafts: next }
      })
      return
    }
    set((state) => ({
      drafts: {
        ...state.drafts,
        [key]: { text, attachments },
      },
    }))
  },

  clearDraft(sessionId) {
    const key = draftKey(sessionId)
    const prev = get().drafts[key]
    if (prev === undefined) return
    revokeUnusedPreviews(prev.attachments)
    set((state) => {
      const next = { ...state.drafts }
      delete next[key]
      return { drafts: next }
    })
  },

  reset() {
    for (const draft of Object.values(get().drafts)) {
      revokeUnusedPreviews(draft.attachments)
    }
    set({ drafts: {} })
  },
}))
