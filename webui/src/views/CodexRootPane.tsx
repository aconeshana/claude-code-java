import clsx from 'clsx'
import { IconChevronRightOutline14 } from '@primitives'
import { EffortSlider } from './EffortSlider'
import vendorCss from '@vendor/dsh-model-select/ModelSelect.module.css'
import localCss from '../styles/ModelSelect.local.module.css'
import { mergeCssModules } from '../styles/mergeCssModules'

const css = mergeCssModules(vendorCss, localCss)

export interface CodexRootPaneProps {
  readonly error: string | null
  readonly selectError: (error: string) => string
  readonly modelLabel: string
  readonly supportedChoices: readonly string[]
  readonly currentEffort: string
  readonly isDefaultEffort: (level: string) => boolean
  readonly isMaxEffort: (level: string, choices: readonly string[]) => boolean
  readonly effortDisplayLabel: (level: string) => string
  readonly busy: boolean
  readonly trackPct: string
  readonly menuEffortLabel: string
  readonly itemRef: () => (el: HTMLButtonElement | null) => void
  readonly onOpenModels: () => void
  readonly onSelectEffort: (level: string) => void
}

export function CodexRootPane({
  error,
  selectError,
  modelLabel,
  supportedChoices,
  currentEffort,
  isDefaultEffort,
  isMaxEffort,
  effortDisplayLabel,
  busy,
  trackPct,
  menuEffortLabel,
  itemRef,
  onOpenModels,
  onSelectEffort,
}: CodexRootPaneProps) {
  const friendlyError = error == null
    ? null
    : /unsupported effort/i.test(error)
      ? '当前模型不支持该思考强度'
      : selectError(error)

  return (
    <div className={css.codexRoot}>
      {friendlyError !== null && (
        <div className={css.error}>{friendlyError}</div>
      )}
      <button ref={itemRef()} type="button" role="menuitem" className={css.codexModelRow} onClick={onOpenModels}>
        <span className={css.codexModelName}>{modelLabel}</span>
        {supportedChoices.length > 0 && (
          <span
            className={clsx(
              css.codexEffortBadge,
              !isDefaultEffort(currentEffort) && (
                isMaxEffort(currentEffort, supportedChoices)
                  ? css.codexEffortRainbow
                  : css.codexEffortBlue
              ),
            )}
          >
            {effortDisplayLabel(currentEffort)}
          </span>
        )}
        <IconChevronRightOutline14 className={css.cellChevron} />
      </button>
      {supportedChoices.length > 0 && (
        <div className={css.codexSliderWrap}>
          <EffortSlider
            choices={supportedChoices}
            value={currentEffort}
            disabled={busy}
            compact
            trackWidth={trackPct}
            onChange={onSelectEffort}
            ariaLabel={menuEffortLabel}
          />
        </div>
      )}
    </div>
  )
}
