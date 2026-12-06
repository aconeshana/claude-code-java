import type { MirrorFrame } from './types'
import { currentToken } from './token'

/** Mirror stream subscription (/api/events). */

const TRANSIENT_EVENTS: ReadonlySet<string> = new Set([
  'output.text.delta', 'output.thinking.delta', 'sessions.changed', 'cc_connect.changed',
  'status.changed',
])

export interface MirrorConnection {
  close(): void
}

export function subscribeMirror(
  onFrame: (frame: MirrorFrame) => void,
  onStateChange?: (state: 'connecting' | 'open' | 'error') => void,
): MirrorConnection {
  const token = currentToken()
  const url = token == null ? '/api/events' : `/api/events?token=${encodeURIComponent(token)}`
  const source = new EventSource(url)

  source.onopen = () => { onStateChange?.('open') }
  source.onerror = () => { onStateChange?.('error') }

  const forward = (event: string) => (ev: MessageEvent<string>) => {
    if (ev.data == null || ev.data === '') return
    try {
      const data: unknown = JSON.parse(ev.data)
      if (data == null || typeof data !== 'object') return
      const id = TRANSIENT_EVENTS.has(event) ? 0 : Number(ev.lastEventId)
      onFrame({ event, id, data: data as Record<string, unknown> } as MirrorFrame)
    } catch { /* malformed frame: skip, the ring keeps moving */ }
  }

  for (const name of [
    'turn.started', 'output.text', 'output.thinking', ...TRANSIENT_EVENTS, 'tool.started',
    'tool.progress', 'tool.completed', 'permission.asked',
    'permission.resolved', 'sudo.asked', 'sudo.resolved',
    'permission.mode', 'session.activated', 'session.error',
    'session.idle', 'turn.cancelled', 'turn.completed', 'task_board',
  ]) {
    source.addEventListener(name, forward(name) as EventListener)
  }

  return { close() { source.close() } }
}
