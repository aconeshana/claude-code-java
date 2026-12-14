/**
 * Which turn's review occupies the right column, and the vendored review
 * store's instance behind it.
 */
import { useSyncExternalStore } from 'react'
import { create } from 'zustand'
import { createReviewStore } from '@vendor/ui-deliverables/review-store'
import { closeContentInRightDock, openReviewInRightDock } from './rightSidebar'
import { useSessions } from './sessions'

/** One open review and the file a navigation asked it to show. */
export interface OpenReview {
  readonly sessionId: string
  /** The 1-based turn number the review shows. */
  readonly turn: number
  /**
   * The summary index the opening navigation named, or undefined to keep
   * whatever the tab already showed. Passed through to the vendored store's
   * `navigated` action, which is what applies it exactly once.
   */
  readonly index: number | undefined
  /**
   * Bumped on every open of the same review, so a second click on a different
   * file of an already-open turn still applies its index (the vendored store
   * applies an index once per revision).
   */
  readonly revision: number
}

interface ReviewSeatState {
  readonly open: OpenReview | null
  readonly openReview: (sessionId: string, turn: number, index: number | undefined) => void
  readonly closeReview: () => void
}

/** The review store handle's one instance; its buckets key on the review's coordinates. */
const reviewStoreHandle = createReviewStore()

export const reviewStore = reviewStoreHandle.create()

/**
 * Monotonic navigation revision shared across every review seat opening.
 * Starts at 1 so `0` remains the un-navigated fallback in `RightPanel.tsx`;
 * never resets to 0 after closing a tab, so reopening a turn whose
 * `reviewStore.byTab[tabId]` still carries `navigated` from an earlier open
 * always applies the newly requested `fileIndex`.
 */
let nextNavigationRevision = 1

/** The right column's occupant. */
export const useReviewSeat = create<ReviewSeatState>()((set, get) => ({
  open: null,

  openReview(sessionId, turn, index) {
    const current = get().open
    const sameReview = current !== null && current.sessionId === sessionId && current.turn === turn
    const revision = nextNavigationRevision++
    set({
      open: { sessionId, turn, index, revision },
    })
    openReviewInRightDock(sessionId, turn, !sameReview || index === 0)
  },

  closeReview() {
    const current = get().open
    set({ open: null })
    if (current !== null) {
      closeContentInRightDock(current.sessionId, `review:${current.sessionId}:${current.turn}`)
    }
  },
}))

// Synchronously clear the active review seat whenever the user leaves a session
// for the new-conversation hero (`selectedSessionId: non-null -> null`), so
// standalone mode never flashes a stale docked session's review for one frame.
useSessions.subscribe((state, prev) => {
  if (prev.selectedSessionId != null && state.selectedSessionId == null && useReviewSeat.getState().open !== null) {
    useReviewSeat.setState({ open: null })
  }
})

/**
 * The review the right column shows, or null while it is closed. The column's
 * presence follows this, which is also what the layout store's `rightbarShown`
 * reports.
 * @returns the open review, or null.
 */
export function useOpenReview(): OpenReview | null {
  return useReviewSeat((state) => state.open)
}

/**
 * The review store's key for one review. Coordinates rather than a minted id,
 * so reopening a turn restores that turn's chosen file and view flags.
 * @param sessionId - the viewed Session.
 * @param turn - the 1-based turn number.
 * @returns the store key.
 */
export function reviewTabId(sessionId: string, turn: number): string {
  return `${sessionId}/${turn}`
}

/**
 * One review tab's choices, re-read when the vendored store publishes.
 *
 * @param tabId - the review's store key.
 * @returns the tab's choices, or undefined before its first navigation.
 */
export function useReviewTabState(tabId: string) {
  return useSyncExternalStore(
    reviewStore.subscribe,
    () => reviewStore.getSnapshot().byTab[tabId],
    () => reviewStore.getSnapshot().byTab[tabId],
  )
}