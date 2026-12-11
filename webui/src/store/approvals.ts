import { create } from 'zustand'
import type { MirrorFrame, PermissionAsk } from '../api/types'

/** Pending permission asks (approval cards). */

export interface ApprovalsStore {
  readonly asks: readonly PermissionAsk[]
  applyFrame(frame: MirrorFrame): void
  dismiss(requestId: string): void
}

/**
 * What a session is waiting on, mirroring the pending-interaction kinds this
 * gateway can produce. Upstream dsh's `PendingInteractionStatus` also has
 * `plan-review`, which has no wire equivalent here.
 */
export type PendingInteraction = 'approval' | 'question'

/** An ask's kind, off the same reading that picks QuestionCard over ApprovalCard. */
function interactionOf(ask: PermissionAsk): PendingInteraction {
  return (ask.questions?.length ?? 0) > 0 ? 'question' : 'approval'
}

/**
 * The ask `sessionId` owns, or undefined when it has none.
 *
 * There is deliberately no fallback to another session's ask: the card is
 * answered in place, so rendering session B's approval under session A's
 * composer asks the user to authorize a tool they never saw run. "Nothing
 * pending here" is the honest answer for a session that isn't waiting.
 */
export function pendingAskFor(
  asks: readonly PermissionAsk[],
  sessionId: string | null,
): PermissionAsk | undefined {
  if (sessionId == null) return undefined
  return asks.find((ask) => ask.session_id === sessionId)
}

/**
 * Session id → what it is waiting on, for the sidebar's status dots. The first
 * ask per session wins; a session with several queued is still one dot.
 */
export function pendingInteractions(
  asks: readonly PermissionAsk[],
): ReadonlyMap<string, PendingInteraction> {
  const pending = new Map<string, PendingInteraction>()
  for (const ask of asks) {
    if (!pending.has(ask.session_id)) pending.set(ask.session_id, interactionOf(ask))
  }
  return pending
}

export const useApprovals = create<ApprovalsStore>((set) => ({
  asks: [],

  applyFrame(frame: MirrorFrame) {
    if (frame.event === 'permission.asked') {
      const ask = frame.data
      set((state) => ({
        asks: state.asks.some((existing) => existing.request_id === ask.request_id)
          ? state.asks
          : [...state.asks, ask],
      }))
      return
    }
    if (frame.event === 'permission.resolved') {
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
