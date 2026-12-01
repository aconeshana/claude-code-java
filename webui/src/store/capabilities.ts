import { create } from 'zustand'
import { fetchSessionCapabilities, moveSessionCapability, toggleSessionCapability } from '../api/client'
import type {
  CapabilityMoveScope,
  SessionCapabilities,
  SessionCapabilityKind,
  SessionCapabilityMoveResponse,
} from '../api/types'

export interface CapabilitiesStore {
  readonly bySession: Readonly<Record<string, SessionCapabilities>>
  readonly loadingBySession: Readonly<Record<string, boolean>>
  readonly pendingKeys: Readonly<Record<string, boolean>>
  readonly lastError: string | null
  refresh(sessionId: string | null): Promise<void>
  toggle(params: {
    sessionId: string | null
    kind: SessionCapabilityKind
    name: string
    serverName?: string | undefined
    enabled: boolean
  }): Promise<string | null>
  /**
   * Moves a skill or MCP server to another config scope. A dry run only
   * describes the files it would change; a real move also replaces the
   * session's snapshot. Failures reject, so the caller can show them in place.
   */
  move(params: {
    sessionId: string | null
    kind: 'skill' | 'mcp_server'
    name: string
    target: CapabilityMoveScope
    dryRun: boolean
  }): Promise<SessionCapabilityMoveResponse>
}

let refreshEpoch = 0

function keyOf(sessionId: string | null | undefined): string {
  return sessionId ?? ''
}

export const useCapabilities = create<CapabilitiesStore>((set, get) => ({
  bySession: {},
  loadingBySession: {},
  pendingKeys: {},
  lastError: null,

  async refresh(sessionId) {
    const k = keyOf(sessionId)
    const myEpoch = ++refreshEpoch
    set((s) => ({
      loadingBySession: { ...s.loadingBySession, [k]: true },
      lastError: null,
    }))
    try {
      const res = await fetchSessionCapabilities(sessionId)
      if (myEpoch < refreshEpoch && get().bySession[k] !== undefined) {
        // Newer refresh superseded; still clear loading below.
      }
      set((s) => {
        const nextMap = { ...s.bySession }
        if (res.capabilities !== null) {
          nextMap[k] = res.capabilities
        }
        return {
          bySession: nextMap,
          loadingBySession: { ...s.loadingBySession, [k]: false },
        }
      })
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err)
      set((s) => ({
        loadingBySession: { ...s.loadingBySession, [k]: false },
        lastError: msg,
      }))
    }
  },

  // A switch is always saved for the project and applied to this session; there
  // is no session-only mode to choose, so nothing about scope is sent.
  async toggle({ sessionId, kind, name, serverName, enabled }) {
    const k = keyOf(sessionId)
    const pendingId = `${k}:${kind}:${serverName ?? ''}:${name}`
    set((s) => ({
      pendingKeys: { ...s.pendingKeys, [pendingId]: true },
      lastError: null,
    }))
    try {
      const res = await toggleSessionCapability({
        session_id: sessionId,
        kind,
        name,
        ...(serverName !== undefined ? { server_name: serverName } : {}),
        enabled,
      })
      set((s) => {
        const nextPending = { ...s.pendingKeys }
        delete nextPending[pendingId]
        return {
          bySession: { ...s.bySession, [k]: res.capabilities },
          pendingKeys: nextPending,
        }
      })
      return null
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err)
      set((s) => {
        const nextPending = { ...s.pendingKeys }
        delete nextPending[pendingId]
        return {
          pendingKeys: nextPending,
          lastError: msg,
        }
      })
      return msg
    }
  },

  async move({ sessionId, kind, name, target, dryRun }) {
    const res = await moveSessionCapability({ session_id: sessionId, kind, name, target, dry_run: dryRun })
    const moved = res.capabilities
    if (moved !== null) {
      set((s) => ({ bySession: { ...s.bySession, [keyOf(sessionId)]: moved } }))
    }
    return res
  },
}))
