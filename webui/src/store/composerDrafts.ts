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
    if (text === '' && attachments.length === 0) {
      if (get().drafts[key] === undefined) return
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
    if (get().drafts[key] === undefined) return
    set((state) => {
      const next = { ...state.drafts }
      delete next[key]
      return { drafts: next }
    })
  },

  reset() {
    set({ drafts: {} })
  },
}))
