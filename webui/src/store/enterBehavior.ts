/**
 * Busy-Enter delivery preference (`'queue'` parks drafts until turn completion;
 * `'steer'` submits immediately with `metadata.steer = true`).
 */
import { create } from 'zustand'

export const BUSY_ENTER_BEHAVIORS = ['queue', 'steer'] as const

export type BusyEnterBehavior = (typeof BUSY_ENTER_BEHAVIORS)[number]

const STORAGE_KEY = 'webui-enter-behavior'
const DEFAULT_BEHAVIOR: BusyEnterBehavior = 'queue'

function readBehavior(): BusyEnterBehavior {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    return (BUSY_ENTER_BEHAVIORS as readonly string[]).includes(raw ?? '')
      ? (raw as BusyEnterBehavior)
      : DEFAULT_BEHAVIOR
  } catch {
    return DEFAULT_BEHAVIOR
  }
}

export interface EnterBehaviorStore {
  readonly behavior: BusyEnterBehavior
  setBehavior(next: BusyEnterBehavior): void
}

export const useEnterBehavior = create<EnterBehaviorStore>(set => ({
  behavior: readBehavior(),

  setBehavior(next) {
    try {
      localStorage.setItem(STORAGE_KEY, next)
    } catch { /* storage unavailable (private mode): preference stays session-only */ }
    set({ behavior: next })
  },
}))

window.addEventListener('storage', (event) => {
  if (event.key === STORAGE_KEY) useEnterBehavior.setState({ behavior: readBehavior() })
})
