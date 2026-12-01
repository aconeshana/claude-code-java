import { useEffect, useState, type ReactElement } from 'react'
import { Button, Modal } from '@primitives'
import type { ViewKit } from '@dsh-context/client/viewkit'
import type { CapabilityMoveScope, SessionCapabilityMoveResponse } from '../../api/types'
import { useCapabilities } from '../../store/capabilities'
import css from './CapabilityMoveModal.module.css'

export interface CapabilityMoveRequest {
  readonly kind: 'skill' | 'mcp_server'
  readonly name: string
  readonly target: CapabilityMoveScope
}

/**
 * Confirms a scope move before anything is written. Opening it asks the
 * gateway for a dry run, so the list of files is the server's own plan rather
 * than a guess; a move into `.mcp.json` or `.claude/skills` touches files that
 * are usually committed, which is why the move never happens on drop alone.
 */
export function CapabilityMoveModal({
  sessionId,
  request,
  kit,
  onClose,
}: {
  sessionId: string | null
  request: CapabilityMoveRequest | null
  kit: ViewKit
  onClose: () => void
}): ReactElement | null {
  const { t } = kit
  const move = useCapabilities((s) => s.move)
  const [plan, setPlan] = useState<SessionCapabilityMoveResponse | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [submitting, setSubmitting] = useState(false)

  useEffect(() => {
    setPlan(null)
    setError(null)
    setSubmitting(false)
    if (request === null) return
    let cancelled = false
    move({ sessionId, ...request, dryRun: true })
      .then((res) => { if (!cancelled) setPlan(res) })
      .catch((failure: unknown) => {
        if (!cancelled) setError(failure instanceof Error ? failure.message : String(failure))
      })
    return () => { cancelled = true }
  }, [sessionId, request, move])

  if (request === null) return null

  const confirm = (): void => {
    setSubmitting(true)
    setError(null)
    move({ sessionId, ...request, dryRun: false })
      .then(() => { onClose() })
      .catch((failure: unknown) => {
        setSubmitting(false)
        setError(failure instanceof Error ? failure.message : String(failure))
      })
  }

  return (
    <Modal
      open
      onClose={onClose}
      title={t('caps.move.title', { name: request.name })}
      closeLabel={t('caps.move.cancel')}
      {...(plan !== null
        ? { description: t('caps.move.desc', { from: t(`caps.scope.${plan.from}`), to: t(`caps.scope.${plan.to}`) }) }
        : {})}
      footer={(
        <>
          <Button variant="outline" disabled={submitting} onClick={onClose}>
            {t('caps.move.cancel')}
          </Button>
          <Button
            variant="primary"
            disabled={plan === null || submitting}
            data-testid="caps-move-confirm"
            onClick={confirm}
          >
            {t('caps.move.confirm')}
          </Button>
        </>
      )}
    >
      <div className={css.body} data-testid="caps-move-modal">
        {plan === null && error === null ? <div className={css.muted}>{t('caps.move.loading')}</div> : null}
        {plan !== null ? (
          <ul className={css.changes}>
            {plan.changes.map((change) => (
              <li key={`${change.action}:${change.path}:${change.detail}`} className={css.change}>
                <span className={css.action} data-action={change.action}>
                  {t(`caps.move.action.${change.action}`)}
                </span>
                <span className={css.path} title={change.path}>{change.path}</span>
                {change.detail !== '' ? <code className={css.detail}>{change.detail}</code> : null}
              </li>
            ))}
          </ul>
        ) : null}
        {plan !== null && plan.notes.length > 0 ? (
          <ul className={css.notes}>
            {plan.notes.map((note) => <li key={note}>{t(`caps.move.note.${note}`)}</li>)}
          </ul>
        ) : null}
        {error !== null ? <div className={css.error}>{error}</div> : null}
      </div>
    </Modal>
  )
}
