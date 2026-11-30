/**
 * Shared file opener: one default action, application menu, and one reported
 * outcome per gesture.
 *
 * Vendored verbatim from `ui-open-in-app/src/client/OpenTargetButton.tsx` at the
 * second pin `fcc0ad462172`. Subtractions, block-by-block:
 * <ul>
 *   <li>The cordis/slot imports are replaced by the `labels` prop. `shortcut` and
 *       the `shortcutKeys` tooltip prop are cut with them — the keycap needs the
 *       session command catalog, which this app has no seat for.</li>
 *   <li>The directory `kind` is kept. Upstream's `Vm`/`Vf` both exist and the
 *       empty-state action is the directory caller, so keeping it costs one
 *       ternary and keeps the split-button geometry undivided.</li>
 *   <li>`Menu`/`Tooltip`/icons come from `@primitives`. The tooltip passes
 *       `portal`, which is a second-pin `Tooltip` capability back-ported into the
 *       pin-1 primitive; without it the bubble is clipped by the card.</li>
 *   <li>`Menu`'s `autoFocus` is dropped: it is a second-pin prop the vendored
 *       pin-1 `Menu` does not have. The menu here is opened from the chevron by
 *       pointer, and the vendored `Menu` already handles Escape and outside
 *       pointerdown, so the only loss is keyboard entry into a list a user
 *       reached by clicking. Re-vendoring `Menu` for it would pull the whole
 *       second-pin list implementation across for one boolean.</li>
 * </ul>
 */
import { useRef, useState } from 'react'
import type { ReactNode } from 'react'
import {
  IconChevronDownOutlineRegular, IconFolderOpenRegular, IconRightUpOutline16, Menu, Tooltip,
} from '@primitives'
import css from './OpenTargetButton.module.css'

/** Localized copy the split button renders; the calling view supplies it. */
export interface OpenTargetLabels {
  /** Primary action, naming the application it will open with. */
  readonly open: (app: string) => string
  /** Primary action when no application is registered, so reveal is the default. */
  readonly reveal: string
  /** Default badge naming the application a menu row selects. */
  readonly appDefault: (app: string) => string
  /** The application list could not be read. */
  readonly appsError: string
  /** Accessible name of the chevron that opens the application menu. */
  readonly more: string
}

/** Application metadata supplied by either the directory catalog or a file association query. */
export interface OpenTargetApplication {
  readonly id: string
  readonly name: string
  readonly icon: string | null
}

/** Opening intent; default selection remains owned by the target's adapter. */
export type OpenTargetOperation = { readonly kind: 'default' } | { readonly kind: 'application'; readonly id: string } | { readonly kind: 'reveal' }

/**
 * Settled result of one gesture; the caller announces it, this control never does.
 *
 * `reason` distinguishes the host finding no openable file at the path from the
 * launcher itself failing, because the two read very differently to a user: the
 * first is a fact about the transcript (the file was removed, or never existed),
 * the second a fault on this machine and worth retrying.
 */
export type OpenTargetOutcome =
  | { readonly kind: 'opened' }
  | { readonly kind: 'revealed' }
  | { readonly kind: 'failed'; readonly reason: 'unresolved' | 'launcher' }
  | { readonly kind: 'skipped' }

/** Seat a contribution sends one settled gesture to for app-wide announcement. */
export interface OpenTargetReporter {
  /** Report the settled outcome; `{ kind: 'skipped' }` announces nothing. */
  readonly report: (outcome: OpenTargetOutcome) => void
}

/** Inputs shared by both target adapters and the file empty-state action. */
export interface OpenTargetButtonProps extends OpenTargetReporter {
  readonly kind: 'file' | 'directory'
  readonly applications: readonly OpenTargetApplication[]
  readonly defaultId: string | undefined
  readonly failed: boolean
  readonly busy?: boolean
  readonly loading?: boolean
  readonly prominent?: boolean
  readonly labels: OpenTargetLabels
  /** Resolve every gesture to an outcome, including Host and transport failures; never reject. */
  readonly execute: (operation: OpenTargetOperation) => Promise<OpenTargetOutcome>
  readonly refresh?: () => void
}

/**
 * Serialize gestures and report the outcome each one settles on to the app-wide
 * announcer, which outlives this control and the panel holding it.
 * @param execute - target adapter that settles on the gesture's outcome.
 * @param report - announcement seat the settled outcome is sent to.
 * @returns the pending state and the guarded action callback.
 */
export function useOpenTargetGesture(
  execute: OpenTargetButtonProps['execute'], report: OpenTargetButtonProps['report'],
): {
  pending: boolean
  act: (operation: OpenTargetOperation) => void
} {
  const [pending, setPending] = useState(false)
  const inFlight = useRef(false)
  return {
    pending,
    act: (operation) => {
      if (inFlight.current) return
      inFlight.current = true
      setPending(true)
      void execute(operation).then(report).finally(() => { inFlight.current = false; setPending(false) })
    },
  }
}

/** One application image with a per-image fallback, shared by main and menu buttons. */
function ApplicationIcon({ source, size = 14 }: { source: string | null; size?: number }): ReactNode {
  const [failed, setFailed] = useState(false)
  return source === null || failed
    ? <IconRightUpOutline16 size={size} />
    : <img src={source} width={size} height={size} className={css.appIcon} alt="" draggable={false} onError={() => { setFailed(true) }} />
}

/**
 * Render identical split buttons for files and directories. File reveal always
 * stays last; it is the default only when no application is registered.
 * @param props - target applications, default selection, and operations.
 * @returns the control alone: its settled outcomes are announced by the seat it reports to.
 */
export function OpenTargetButton(props: OpenTargetButtonProps): ReactNode {
  const { applications, defaultId, kind, labels } = props
  const [menuOpen, setMenuOpen] = useState(false)
  const { pending, act } = useOpenTargetGesture(props.execute, props.report)
  // Files open through an application whenever one is registered: the OS-marked
  // default when the Host reported one, else the first entry in the Shell's
  // preference order. Reveal is only promoted with no registered application, so
  // a missing default marker never hides the applications behind it.
  const preferred = kind === 'file'
    ? applications.find(app => app.id === defaultId) ?? applications[0]
    : applications.find(app => app.id === defaultId)
  const disabled = pending || props.busy === true || props.loading === true
  const hasMenu = props.loading === true || props.failed || applications.length + (kind === 'file' ? 1 : 0) > 1
  const revealDefault = kind === 'file' && preferred === undefined && props.loading !== true
  const primaryLabel = preferred === undefined ? labels.reveal : labels.open(preferred.name)
  const run = (operation: OpenTargetOperation): void => { setMenuOpen(false); act(operation) }
  const primary = (): void => {
    if (revealDefault) { run({ kind: 'reveal' }); return }
    // The Host's default marker is best effort. With none, request the application
    // this control names instead of letting the OS resolve the association again.
    if (preferred !== undefined && preferred.id !== defaultId) { run({ kind: 'application', id: preferred.id }); return }
    run({ kind: 'default' })
  }
  const icon = props.loading === true && preferred === undefined
    ? <span className={css.skeleton} data-open-target-skeleton aria-hidden="true" style={{ width: props.prominent ? 18 : 13, height: props.prominent ? 18 : 13 }} />
    : revealDefault
      ? <IconFolderOpenRegular size={props.prominent ? 18 : 13} />
      : <ApplicationIcon key={preferred?.icon} source={preferred?.icon ?? null} size={props.prominent ? 18 : 13} />
  return (
    <Menu
      className={css.menuAnchor}
      open={menuOpen && !disabled && hasMenu}
      portal
      dense
      align="end"
      onClose={() => { setMenuOpen(false) }}
      items={[
        ...applications.map(app => ({
          id: `app:${app.id}`,
          icon: <ApplicationIcon key={app.icon} source={app.icon} />,
          label: app.id === preferred?.id ? labels.appDefault(app.name) : app.name,
        })),
        ...(props.failed ? [{ id: 'unavailable', label: labels.appsError, disabled: true }] : []),
      ]}
      footer={kind === 'file' ? [{
        id: 'reveal', icon: <IconFolderOpenRegular />,
        label: revealDefault ? labels.appDefault(labels.reveal) : labels.reveal,
      }] : []}
      onSelect={(id) => { run(id === 'reveal' ? { kind: 'reveal' } : { kind: 'application', id: id.slice(4) }) }}
      anchor={(
        <div className={css.split} data-open-target={kind} data-size={props.prominent ? 'large' : 'compact'}
          data-open-path={kind === 'file' && !props.prominent ? '' : undefined} data-state={disabled ? 'busy' : 'idle'}>
          <Tooltip portal label={primaryLabel} side="bottom" delayMs={500}>
            <button type="button" className={css.main} disabled={disabled} aria-label={props.prominent ? undefined : primaryLabel}
              data-open-path-open={kind === 'file' && !props.prominent ? '' : undefined}
              data-open-path-unpreviewable={props.prominent ? '' : undefined} onClick={primary}>
              {icon}{props.prominent && (revealDefault ? labels.reveal : labels.open(''))}
            </button>
          </Tooltip>
          {hasMenu && <button
            type="button" className={css.chevron} disabled={disabled}
            aria-haspopup="menu" aria-expanded={menuOpen && !disabled} aria-label={labels.more}
            data-open-path-more={kind === 'file' && !props.prominent ? '' : undefined}
            onClick={() => {
              if (!menuOpen) props.refresh?.()
              setMenuOpen(value => !value)
            }}
          >
            <IconChevronDownOutlineRegular size={props.prominent ? 14 : 10} />
          </button>}
        </div>
      )}
    />
  )
}
