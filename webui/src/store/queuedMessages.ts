import { create } from 'zustand'
import { ApiError } from '../api/types'
import {
  mergeQueuedContents,
  readQueuedItems,
  storeQueuedItems,
  type QueuedContent,
  type QueuedItem,
} from '../views/composerQueue'

export type QueueSubmitFn = (
  content: QueuedContent,
  options?: { readonly steer?: boolean; readonly fromQueue?: boolean },
) => Promise<void> | void

const EMPTY: readonly QueuedItem[] = []

interface SessionFlushState {
  flushing: boolean
  retryAttempt: number
  retryTimer: number | undefined
}

const flushStates = new Map<string, SessionFlushState>()

function flushStateOf(sessionId: string): SessionFlushState {
  let state = flushStates.get(sessionId)
  if (state == null) {
    state = { flushing: false, retryAttempt: 0, retryTimer: undefined }
    flushStates.set(sessionId, state)
  }
  return state
}

function clearSessionTimer(sessionId: string): void {
  const state = flushStates.get(sessionId)
  if (state?.retryTimer !== undefined) {
    window.clearTimeout(state.retryTimer)
    state.retryTimer = undefined
  }
}

export interface QueuedMessagesStore {
  readonly itemsBySession: Readonly<Record<string, readonly QueuedItem[]>>
  readonly pausedByCancel: Readonly<Record<string, boolean>>
  hydrate(sessionId: string): readonly QueuedItem[]
  getItems(sessionId: string): readonly QueuedItem[]
  setItems(sessionId: string, items: readonly QueuedItem[]): void
  enqueue(sessionId: string, content: QueuedContent): void
  remove(sessionId: string, id: string): void
  clear(sessionId: string): void
  markCancelled(sessionId: string): void
  clearCancelPause(sessionId: string): void
  flush(
    sessionId: string,
    submit: QueueSubmitFn,
    options?: { readonly respectCancelPause?: boolean; readonly isBusy?: () => boolean },
  ): Promise<void>
  reset(): void
}

export const useQueuedMessages = create<QueuedMessagesStore>((set, get) => ({
  itemsBySession: {},
  pausedByCancel: {},

  hydrate(sessionId) {
    const stored = readQueuedItems(sessionId)
    set((state) => ({
      itemsBySession: { ...state.itemsBySession, [sessionId]: stored },
    }))
    return stored
  },

  getItems(sessionId) {
    const cached = get().itemsBySession[sessionId]
    if (cached !== undefined) return cached
    return readQueuedItems(sessionId)
  },

  setItems(sessionId, items) {
    storeQueuedItems(sessionId, items)
    set((state) => ({
      itemsBySession: { ...state.itemsBySession, [sessionId]: items },
    }))
  },

  enqueue(sessionId, content) {
    const current = get().getItems(sessionId)
    const nextItem: QueuedItem = {
      id: `q-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
      content,
    }
    const next = [...current, nextItem]
    storeQueuedItems(sessionId, next)
    set((state) => ({
      itemsBySession: { ...state.itemsBySession, [sessionId]: next },
      pausedByCancel: { ...state.pausedByCancel, [sessionId]: false },
    }))
  },

  remove(sessionId, id) {
    const current = get().getItems(sessionId)
    const next = current.filter((item) => item.id !== id)
    storeQueuedItems(sessionId, next)
    set((state) => ({
      itemsBySession: { ...state.itemsBySession, [sessionId]: next },
    }))
  },

  clear(sessionId) {
    clearSessionTimer(sessionId)
    storeQueuedItems(sessionId, [])
    set((state) => ({
      itemsBySession: { ...state.itemsBySession, [sessionId]: EMPTY },
    }))
  },

  markCancelled(sessionId) {
    clearSessionTimer(sessionId)
    set((state) => ({
      pausedByCancel: { ...state.pausedByCancel, [sessionId]: true },
    }))
  },

  clearCancelPause(sessionId) {
    if (get().pausedByCancel[sessionId] !== true) return
    set((state) => ({
      pausedByCancel: { ...state.pausedByCancel, [sessionId]: false },
    }))
  },

  async flush(sessionId, submit, options) {
    if (options?.respectCancelPause === true && get().pausedByCancel[sessionId] === true) {
      return
    }
    if (options?.isBusy?.() === true) return

    const fs = flushStateOf(sessionId)
    if (fs.flushing) return

    const itemsToFlush = get().getItems(sessionId)
    if (itemsToFlush.length === 0) return

    clearSessionTimer(sessionId)
    fs.flushing = true
    const flushedIds = new Set(itemsToFlush.map((item) => item.id))
    const merged = mergeQueuedContents(itemsToFlush.map((item) => item.content))

    const remaining = get().getItems(sessionId).filter((item) => !flushedIds.has(item.id))
    get().setItems(sessionId, remaining)

    try {
      await Promise.resolve(submit(merged, { fromQueue: true }))
      fs.retryAttempt = 0
    } catch (failure: unknown) {
      if (failure instanceof ApiError && failure.status === 429) {
        const existing = get().getItems(sessionId)
        const restored = [
          ...itemsToFlush,
          ...existing.filter((item) => !flushedIds.has(item.id)),
        ]
        get().setItems(sessionId, restored)
        const attempt = fs.retryAttempt
        fs.retryAttempt = attempt + 1
        const delayMs = Math.min(2000, 250 * (2 ** Math.min(attempt, 4)))
          + Math.floor(Math.random() * 100)
        fs.retryTimer = window.setTimeout(() => {
          fs.retryTimer = undefined
          void get().flush(sessionId, submit, options)
        }, delayMs)
      }
    } finally {
      fs.flushing = false
    }
  },

  reset() {
    for (const sid of flushStates.keys()) clearSessionTimer(sid)
    flushStates.clear()
    set({ itemsBySession: {}, pausedByCancel: {} })
  },
}))
