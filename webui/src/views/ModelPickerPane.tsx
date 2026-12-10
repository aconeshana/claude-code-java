import clsx from 'clsx'
import { IconChevronRightOutline14, IconSettingsOutline16 } from '@primitives'
import { ModelOptionRow, partitionModelChoices, type ModelRowLike } from '../adapters/modelSelectHelpers'
import vendorCss from '@vendor/dsh-model-select/ModelSelect.module.css'
import localCss from '../styles/ModelSelect.local.module.css'
import { mergeCssModules } from '../styles/mergeCssModules'

const css = mergeCssModules(vendorCss, localCss)

export interface ModelPickerPaneProps<T extends ModelRowLike> {
  readonly choices: readonly T[]
  readonly currentModel: string | null
  readonly error: string | null
  readonly selectError: (error: string) => string
  readonly emptyModelsLabel: string
  readonly busy: boolean
  readonly modelQuery: string
  readonly onModelQueryChange: (q: string) => void
  readonly activeGroup: string | null
  readonly onActiveGroupChange: (group: string | null) => void
  readonly itemRef: () => (el: HTMLButtonElement | null) => void
  readonly onChoose: (name: string) => void
  readonly onClose: () => void
  readonly onManagePlugin?: ((pluginId: string) => void) | undefined
}

export function ModelPickerPane<T extends ModelRowLike>({
  choices,
  currentModel,
  error,
  selectError,
  emptyModelsLabel,
  busy,
  modelQuery,
  onModelQueryChange,
  activeGroup,
  onActiveGroupChange,
  itemRef,
  onChoose,
  onClose,
  onManagePlugin,
}: ModelPickerPaneProps<T>) {
  const { q, filteredChoices, flat, groups, drilledRows } = partitionModelChoices(choices, modelQuery, activeGroup)
  const renderModelButton = (row: T, displayName: string) => (
    <ModelOptionRow
      key={row.name}
      row={row}
      displayName={displayName}
      selected={currentModel === row.name}
      busy={busy}
      itemRef={itemRef()}
      onSelect={(name) => {
        onModelQueryChange('')
        onActiveGroupChange(null)
        onChoose(name)
      }}
    />
  )

  return (
    <>
      {error !== null && (
        <div className={css.error}>{selectError(error)}</div>
      )}
      {choices.length > 5 && (
        <div className={css.searchWrap}>
          <input
            type="text"
            value={modelQuery}
            placeholder="搜索模型…"
            aria-label="搜索模型"
            className={css.searchInput}
            onChange={(e) => { onModelQueryChange(e.target.value) }}
            onKeyDown={(e) => { e.stopPropagation() }}
          />
        </div>
      )}
      {drilledRows != null ? (
        <div className={clsx(css.groups, 'scrollable')} style={{ padding: '4px 6px 6px' }}>
          {(() => {
            const groupPluginId = drilledRows.find((r) => r.sourcePlugin)?.sourcePlugin
            return (
              <div style={{ display: 'flex', alignItems: 'center', gap: 4, marginBottom: 4, minWidth: 0 }}>
                <button
                  ref={itemRef()}
                  type="button"
                  role="menuitem"
                  className={css.option}
                  onClick={() => { onActiveGroupChange(null) }}
                  style={{
                    flex: 1,
                    minWidth: 0,
                    width: 'auto',
                    padding: '6px 10px',
                    borderRadius: 8,
                    fontSize: 12,
                    fontWeight: 600,
                    opacity: 0.72,
                  }}
                >
                  <span className={css.optionCopy}>
                    <span className={css.modelName}>{`‹ ${activeGroup}`}</span>
                  </span>
                </button>
                {groupPluginId && onManagePlugin && (
                  <button
                    type="button"
                    title="打开桥接管理"
                    aria-label="打开桥接管理"
                    onClick={(e) => {
                      e.stopPropagation()
                      onClose()
                      onManagePlugin(groupPluginId)
                    }}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 4,
                      padding: '5px 8px',
                      borderRadius: 7,
                      border: '1px solid var(--dsw-alias-border-l2)',
                      background: 'var(--dsw-alias-interactive-bg-hover)',
                      color: 'inherit',
                      fontSize: 11,
                      fontWeight: 500,
                      opacity: 0.8,
                      cursor: 'pointer',
                      flexShrink: 0,
                    }}
                  >
                    <IconSettingsOutline16 size={12} />
                    <span>管理</span>
                  </button>
                )}
              </div>
            )
          })()}
          {drilledRows.map((row) => renderModelButton(row, row.name.slice((activeGroup ?? '').length + 1)))}
        </div>
      ) : (
        <div className={clsx(css.groups, 'scrollable')} style={{ padding: '4px 6px 6px' }}>
          {flat.length > 0 && groups.length > 0 && (
            <div style={{ fontSize: 10.5, fontWeight: 600, opacity: 0.5, padding: '4px 10px 3px', letterSpacing: '0.04em' }}>
              MODELS
            </div>
          )}
          {flat.map((row) => renderModelButton(row, row.label))}
          {groups.length > 0 && (
            <>
              {flat.length > 0 && (
                <div style={{ height: 1, background: 'var(--dsw-alias-border-l2)', margin: '6px 8px' }} />
              )}
              <div style={{ fontSize: 10.5, fontWeight: 600, opacity: 0.5, padding: '3px 10px 3px', letterSpacing: '0.04em' }}>
                PROVIDERS
              </div>
              {q !== ''
                ? groups.flatMap(([, rows]) => rows.map((row) => renderModelButton(row, row.label)))
                : groups.map(([groupName, rows]) => {
                  const hasSelected = rows.some((r) => currentModel === r.name)
                  const groupPluginId = rows.find((r) => r.sourcePlugin)?.sourcePlugin
                  return (
                    <div key={`group:${groupName}`} style={{ display: 'flex', alignItems: 'center', gap: 3, minWidth: 0 }}>
                      <button
                        ref={itemRef()}
                        type="button"
                        role="menuitem"
                        className={clsx(css.option, hasSelected && css.selected)}
                        style={{ flex: 1, minWidth: 0, width: 'auto', padding: '7px 10px', borderRadius: 8 }}
                        onClick={() => { onActiveGroupChange(groupName) }}
                      >
                        <span
                          aria-hidden="true"
                          style={{
                            width: 18,
                            height: 18,
                            borderRadius: 5,
                            background: 'var(--dsw-alias-interactive-bg-active)',
                            display: 'inline-flex',
                            alignItems: 'center',
                            justifyContent: 'center',
                            fontSize: 10,
                            fontWeight: 700,
                            flexShrink: 0,
                            marginRight: 8,
                          }}
                        >
                          {groupName.charAt(0).toUpperCase()}
                        </span>
                        <span className={css.optionCopy}>
                          <span className={css.modelName} style={{ fontSize: 12.5, fontWeight: 500 }}>{groupName}</span>
                        </span>
                        <span
                          style={{
                            fontSize: 10.5,
                            padding: '1px 6px',
                            borderRadius: 999,
                            background: 'var(--dsw-alias-interactive-bg-active)',
                            opacity: 0.75,
                            marginRight: 4,
                          }}
                        >
                          {rows.length}
                        </span>
                        <IconChevronRightOutline14 className={css.cellChevron} />
                      </button>
                      {groupPluginId && onManagePlugin && (
                        <button
                          type="button"
                          title="管理此供应商（过滤模型 / 授权）"
                          aria-label={`管理 ${groupName}`}
                          onClick={(e) => {
                            e.stopPropagation()
                            onClose()
                            onManagePlugin(groupPluginId)
                          }}
                          style={{
                            width: 26,
                            height: 26,
                            padding: 0,
                            borderRadius: 7,
                            border: '1px solid var(--dsw-alias-border-l2)',
                            background: 'var(--dsw-alias-interactive-bg-hover)',
                            color: 'inherit',
                            opacity: 0.72,
                            display: 'inline-flex',
                            alignItems: 'center',
                            justifyContent: 'center',
                            cursor: 'pointer',
                            flexShrink: 0,
                          }}
                        >
                          <IconSettingsOutline16 size={13} />
                        </button>
                      )}
                    </div>
                  )
                })}
            </>
          )}
        </div>
      )}
      {filteredChoices.length === 0 && (
        <div className={css.empty}>{emptyModelsLabel}</div>
      )}
    </>
  )
}
