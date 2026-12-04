/** React binding over the vendored changed-files stores. */
import { useSyncExternalStore } from 'react'
import { ChangesDiffStore, type ChangesDiffState } from '@vendor/ui-deliverables/changes-diff'
import { ChangesSummaryStore, type ChangesSummaryState } from '@vendor/ui-deliverables/changes-summary'
import type { HostReadStore } from '@vendor/ui-deliverables/host-read-store'
import { changesDiffUrl, changesSummaryUrl } from '@vendor/ui-deliverables/changes'

/** The one comparison store. Upstream's is per client context; this app has one host. */
export const changesDiffStore = new ChangesDiffStore()

/** The one summary store. */
export const changesSummaryStore = new ChangesSummaryStore()

/**
 * The read face the vendored `ChangedFiles` consumes: subscribe to a
 * comparison's live state, and load one unless a kept state already stands.
 */
export const changesDiffAccess = {
  useState: (url: string): ChangesDiffState | undefined => useHostRead(changesDiffStore, url),
  load: (sessionId: string, path: string): Promise<void> => changesDiffStore.load(sessionId, path),
}

/**
 * One state record's value, re-read when the store publishes.
 *
 * @param store - the host-read store to subscribe to.
 * @param url - the record URL to read.
 * @returns the record's live state, or undefined before any read.
 */
function useHostRead<T>(store: HostReadStore<T>, url: string): T | undefined {
  const records = useSyncExternalStore(store.state.subscribe, store.state.getSnapshot, store.state.getSnapshot)
  return records[url]
}

/** One comparison's live state, or undefined before any read. */
export function useChangesDiff(sessionId: string, path: string): ChangesDiffState | undefined {
  return useHostRead(changesDiffStore, changesDiffUrl(sessionId, path))
}

/** One summary's live state, or undefined before any read. */
export function useChangesSummary(sessionId: string, turn: number): ChangesSummaryState | undefined {
  return useHostRead(changesSummaryStore, changesSummaryUrl(sessionId, turn))
}

// The URL builders come from the vendored `changes.ts` rather than being
// rebuilt here, so a hook and the store it reads can never disagree on the key
// a state is filed under. Re-exported so a consumer importing this module for
// its hooks does not also have to reach into the vendor tree.
export { changesDiffUrl, changesSummaryUrl }
export type { ChangesDiff, ChangesSummary, ChangesSummaryFile } from '@vendor/ui-deliverables/changes'