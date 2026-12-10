import clsx from 'clsx'
import { IconCheckOutline16 } from '@primitives'
import vendorCss from '@vendor/dsh-model-select/ModelSelect.module.css'
import localCss from '../styles/ModelSelect.local.module.css'
import { mergeCssModules } from '../styles/mergeCssModules'

const css = mergeCssModules(vendorCss, localCss)

export interface ModelRowLike {
  readonly name: string
  readonly label: string
  readonly sourcePlugin?: string | undefined
}

export function brandDotColor(name: string): string {
  const lower = name.toLowerCase()
  if (lower.includes('claude') || lower.includes('anthropic')) return '#d97757'
  if (lower.includes('deepseek')) return '#4d6bfe'
  if (lower.includes('glm') || lower.includes('zhipu')) return '#10b981'
  if (lower.includes('qwen')) return '#7c3aed'
  if (lower.includes('kimi') || lower.includes('moonshot')) return '#f59e0b'
  if (lower.includes('doubao') || lower.includes('seed')) return '#0ea5e9'
  if (lower.includes('minimax')) return '#ec4899'
  if (lower.includes('gemini')) return '#3b82f6'
  if (lower.includes('gpt') || lower.includes('o3') || lower.includes('o4')) return '#16a34a'
  return '#8b95a5'
}

export function partitionModelChoices<T extends ModelRowLike>(
  choices: readonly T[],
  query: string,
  activeGroup: string | null,
): {
  readonly q: string
  readonly filteredChoices: readonly T[]
  readonly flat: T[]
  readonly groups: [string, T[]][]
  readonly drilledRows: T[] | null
} {
  const q = query.trim().toLowerCase()
  const filteredChoices = q === ''
    ? choices
    : choices.filter((r) => r.name.toLowerCase().includes(q) || r.label.toLowerCase().includes(q))

  const flat: T[] = []
  const groupMap = new Map<string, T[]>()
  for (const row of filteredChoices) {
    const slash = row.name.indexOf('/')
    if (slash > 0) {
      const g = row.name.slice(0, slash)
      const list = groupMap.get(g) ?? []
      list.push(row)
      groupMap.set(g, list)
    } else {
      flat.push(row)
    }
  }
  const groups = [...groupMap.entries()]
  const drilledRows = q === '' && activeGroup != null ? (groupMap.get(activeGroup) ?? []) : null
  return { q, filteredChoices, flat, groups, drilledRows }
}

export function ModelOptionRow({
  row,
  displayName,
  selected,
  busy,
  itemRef,
  onSelect,
}: {
  readonly row: ModelRowLike
  readonly displayName: string
  readonly selected: boolean
  readonly busy: boolean
  readonly itemRef: (el: HTMLButtonElement | null) => void
  readonly onSelect: (name: string) => void
}) {
  const dotColor = brandDotColor(displayName)
  return (
    <button
      ref={itemRef}
      type="button"
      role="menuitemradio"
      aria-checked={selected}
      className={clsx(css.option, selected && css.selected)}
      title={row.label}
      disabled={busy}
      style={{ padding: '7px 10px', borderRadius: 8 }}
      onClick={() => { onSelect(row.name) }}
    >
      <span
        aria-hidden="true"
        style={{
          width: 7,
          height: 7,
          borderRadius: '50%',
          background: dotColor,
          flexShrink: 0,
          marginRight: 8,
        }}
      />
      <span className={css.optionCopy}>
        <span className={css.modelName} style={{ fontSize: 12.5 }}>{displayName}</span>
      </span>
      <span className={css.check}>
        {selected ? <IconCheckOutline16 /> : null}
      </span>
    </button>
  )
}
