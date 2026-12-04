import { useEffect, type ReactNode } from 'react'
import { Pill, Switch } from '@primitives'
import { ccTargetKey, useCcConnect } from '../store/ccConnect'
import css from './SessionCollaborationControl.module.css'

/**
 * The conversation header's IM-collaboration control: a switch that binds *this*
 * session to the configured IM channel and back.
 */
export function SessionCollaborationControl({ sessionId }: { readonly sessionId: string | null }): ReactNode {
  const target = useCcConnect((state) => state.snapshot?.targets.find(
    (candidate) => candidate.session_id !== '' && candidate.session_id === sessionId,
  ))
  const configured = useCcConnect((state) => state.snapshot?.configured ?? false)
  const supported = useCcConnect((state) => state.snapshot?.supported ?? false)
  const busy = useCcConnect((state) => (target != null
    ? state.busyTargets[ccTargetKey(target.pid, target.session_id)] === true
    : false))
  const refresh = useCcConnect((state) => state.refresh)
  const attach = useCcConnect((state) => state.attach)
  const detach = useCcConnect((state) => state.detach)

  // The snapshot is the only source for this session's target, and the header
  // mounts before the first poll lands; read it once so a session that is
  // already attached does not show as off until some other action refreshes.
  useEffect(() => {
    void refresh()
  }, [refresh])

  if (!supported || !configured || sessionId == null || target == null) return null

  const attached = target.attached
  const channel = target.channel !== '' ? target.channel : 'feishu'

  function toggle(checked: boolean) {
    if (target == null) return
    if (checked) void attach(target.pid, target.session_id, channel)
    else void detach(target.pid, target.session_id)
  }

  return (
    <div className={css.control}>
      <Pill>{attached ? `已接入 ${channel}` : 'IM 协作'}</Pill>
      <Switch
        checked={attached}
        disabled={busy}
        label={`切换本会话的 ${channel} 协作`}
        title={attached ? `断开本会话的 ${channel} 协作` : '让本会话接入外部 IM'}
        onChange={toggle}
      />
    </div>
  )
}