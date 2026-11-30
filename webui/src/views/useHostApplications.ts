import { useCallback, useEffect, useState } from 'react'
import { fetchHostApplications, type HostApplication } from '../api/client'

/** What one file's application query settled on. */
export interface HostApplicationsState {
  readonly applications: readonly HostApplication[]
  /** The query is in flight and the menu still has nothing to list. */
  readonly loading: boolean
  /** The query failed; the control offers reveal and a retry. */
  readonly failed: boolean
  /** The host has no registered application, so reveal is the primary action. */
  readonly revealOnly: boolean
  readonly refresh: () => void
}

/** An empty settled answer, before the query resolves. */
const NOTHING: readonly HostApplication[] = []

/**
 * Ask the host desktop which applications open one workspace file.
 *
 * The answer is stable for a given file — a user grants a new association only
 * by acting outside this app — so this reads once per path and keeps the result
 * rather than re-asking on every render. A failed query is retryable, because
 * the failure is almost always the gateway answering before its board is up.
 *
 * @param sessionId the session whose workspace the path belongs to
 * @param path      the workspace file to query, or null when no card is shown
 * @returns the applications plus their query's state
 */
export function useHostApplications(
  sessionId: string | null | undefined,
  path: string | null,
): HostApplicationsState {
  const [applications, setApplications] = useState<readonly HostApplication[]>(NOTHING)
  const [loading, setLoading] = useState(false)
  const [failed, setFailed] = useState(false)
  const [attempt, setAttempt] = useState(0)
  const refresh = useCallback(() => { setAttempt((value) => value + 1) }, [])

  useEffect(() => {
    if (path == null) {
      setApplications(NOTHING)
      setLoading(false)
      setFailed(false)
      return
    }
    let live = true
    setLoading(true)
    setFailed(false)
    fetchHostApplications(sessionId, path)
      .then((answer) => {
        if (!live) return
        setApplications(answer.applications)
      })
      .catch(() => {
        if (!live) return
        setApplications(NOTHING)
        setFailed(true)
      })
      .finally(() => {
        if (live) setLoading(false)
      })
    return () => { live = false }
  }, [sessionId, path, attempt])

  return {
    applications,
    loading,
    failed,
    // A failed query is not "no applications": the menu must still open so the
    // retry is reachable, which is why this reads the settled list, not `failed`.
    revealOnly: !loading && !failed && applications.length === 0,
    refresh,
  }
}