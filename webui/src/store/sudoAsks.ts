import { create } from 'zustand'
import type { MirrorFrame, SudoAsk } from '../api/types'

/** Pending sudo password asks. */

export interface SudoAsksStore {
  readonly asks: readonly SudoAsk[]
  applyFrame(frame: MirrorFrame): void
  dismiss(requestId: string): void
}

/**
 * The sudo ask `sessionId` owns, or undefined when it has none.
 *
 * No fallback to another session's ask, for the same reason approvals has
 * none: a password typed into the wrong session's card authorizes a command
 * the user never saw.
 */
export function pendingSudoFor(
  asks: readonly SudoAsk[],
  sessionId: string | null,
): SudoAsk | undefined {
  if (sessionId == null) return undefined
  return asks.find((ask) => ask.session_id === sessionId)
}

export const useSudoAsks = create<SudoAsksStore>((set) => ({
  asks: [],

  applyFrame(frame: MirrorFrame) {
    if (frame.event === 'sudo.asked') {
      const ask = frame.data
      set((state) => ({
        asks: state.asks.some((existing) => existing.request_id === ask.request_id)
          ? state.asks
          : [...state.asks, ask],
      }))
      return
    }
    if (frame.event === 'sudo.resolved') {
      const requestId = frame.data.request_id
      set((state) => ({
        asks: state.asks.filter((ask) => ask.request_id !== requestId),
      }))
      return
    }
    if (frame.event === 'turn.cancelled' || frame.event === 'session.error' || frame.event === 'session.idle') {
      const sessionId = frame.data.session_id
      if (typeof sessionId === 'string' && sessionId !== '') {
        set((state) => (
          state.asks.some((ask) => ask.session_id === sessionId)
            ? { asks: state.asks.filter((ask) => ask.session_id !== sessionId) }
            : state
        ))
      }
    }
  },

  dismiss(requestId: string) {
    set((state) => ({
      asks: state.asks.filter((ask) => ask.request_id !== requestId),
    }))
  },
}))
