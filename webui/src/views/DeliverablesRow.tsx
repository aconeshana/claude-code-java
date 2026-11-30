import { useCallback, useState, type ReactNode } from 'react'
import {
  IconChevronDownOutline14,
  IconChevronUpOutline14,
} from '@primitives'
import css from '@vendor/ui-deliverables/Deliverables.module.css'
import {
  OpenTargetButton,
  type OpenTargetLabels,
  type OpenTargetOutcome,
} from '@vendor/ui-open-in-app/OpenTargetButton'
import { openWorkspaceFileInHost } from '../api/client'
import { ApiError } from '../api/types'
import type { ToolCallState } from '../store/conversations'
import { openFileInRightDock } from '../store/rightSidebar'
import { useSessions } from '../store/sessions'
import { toast } from '../store/toast'
import { FileTypeIcon } from './FileTypeIcon'
import { collectAllDeliverables } from './deliverables'
import { useHostApplications } from './useHostApplications'

const COLLAPSED_LIMIT = 4

/** The split button's copy; upstream localizes it, this app has no locale seat. */
const LABELS: OpenTargetLabels = {
  open: (app) => (app === '' ? '用默认应用打开' : `用 ${app} 打开`),
  reveal: '在访达中显示',
  appDefault: (app) => `${app}（默认）`,
  appsError: '无法读取应用列表',
  more: '选择其他应用',
}

function basename(path: string): string {
  return path.split('/').pop() ?? path
}

function extensionLabel(path: string): string {
  const name = basename(path)
  const dot = name.lastIndexOf('.')
  if (dot > 0 && dot < name.length - 1) return name.slice(dot + 1).toUpperCase()
  return '文件'
}

/**
 * Delivered / Presented Files 2-column card grid.
 *
 * The card, its grid, its hover swap and its collapse row are the vendored
 * upstream `Deliverables.module.css`; the split action control is the vendored
 * upstream `OpenTargetButton`, which owns the hairline pill, its chevron half and
 * the application menu. What this file contributes is the seam between them: the
 * gateway's file port answers the application list, and a gesture is reported
 * through the app's toast rather than a slot.
 *
 * @param props.toolCalls the assistant message's settled tool calls; the card
 *   shows the files they touched, deduped in first-seen order
 * @returns the file rows, or null when the message produced nothing
 */
export function DeliverablesRow({ toolCalls }: { toolCalls: readonly ToolCallState[] }): ReactNode {
  const sessionId = useSessions((state) => state.selectedSessionId)
  const [expanded, setExpanded] = useState(false)
  const all = collectAllDeliverables(toolCalls)

  if (all.length === 0) return null

  const visible = expanded ? all : all.slice(0, COLLAPSED_LIMIT)
  const hiddenCount = Math.max(0, all.length - COLLAPSED_LIMIT)

  return (
    <div className={css.root} data-delivered-files>
      <div className={css.presented} data-single={visible.length === 1 ? 'true' : undefined}>
        {visible.map((path) => (
          <DeliveredFileCard key={path} sessionId={sessionId} path={path} />
        ))}
      </div>
      {hiddenCount > 0 && (
        <button
          type="button"
          className={css.toggle}
          aria-expanded={expanded}
          onClick={() => { setExpanded((v) => !v) }}
        >
          <span>{expanded ? '收起文件列表' : `展开其余 ${hiddenCount} 个交付文件`}</span>
          {expanded ? <IconChevronUpOutline14 size={14} /> : <IconChevronDownOutline14 size={14} />}
        </button>
      )}
    </div>
  )
}

/**
 * One delivered file: preview on click, open through a chosen application from
 * the split control.
 *
 * The card's own click target is the absolute overlay the vendored CSS
 * positions, so the actions never nest inside a button — which is the structure
 * upstream's `PresentedFileCard` establishes and why the overlay is a sibling.
 */
function DeliveredFileCard({ sessionId, path }: { sessionId: string | null; path: string }): ReactNode {
  const [busy, setBusy] = useState(false)
  const host = useHostApplications(sessionId, path)
  const name = basename(path)

  const execute = useCallback(
    async (operation: { kind: 'default' } | { kind: 'application'; id: string } | { kind: 'reveal' }): Promise<OpenTargetOutcome> => {
      setBusy(true)
      try {
        await openWorkspaceFileInHost(
          sessionId,
          path,
          operation.kind === 'reveal',
          operation.kind === 'application' ? operation.id : undefined,
        )
        return operation.kind === 'reveal' ? { kind: 'revealed' } : { kind: 'opened' }
      } catch (error: unknown) {
        // 422 is the gateway finding no openable file at this path — the file was
        // removed since the tool recorded it, or never resolved to one. Anything
        // else is the launcher or transport failing, which a retry may fix.
        return error instanceof ApiError && error.status === 422
          ? { kind: 'failed', reason: 'unresolved' }
          : { kind: 'failed', reason: 'launcher' }
      } finally {
        setBusy(false)
      }
    },
    [sessionId, path],
  )

  const report = useCallback((outcome: OpenTargetOutcome) => {
    switch (outcome.kind) {
      case 'opened':
        toast.success(`已用默认应用打开 ${name}`)
        return
      case 'revealed':
        toast.success(`已在访达中显示 ${name}`)
        return
      case 'failed':
        toast.error(outcome.reason === 'unresolved'
          ? `找不到 ${name}，可能已被删除或移动`
          : `无法在宿主打开 ${name}`)
        return
      case 'skipped':
        return
    }
  }, [name])

  return (
    <div className={css.file} data-presented-file>
      <button
        type="button"
        className={css.cardPreview}
        title={path}
        aria-label={`在右侧栏预览 ${path}`}
        onClick={() => {
          if (sessionId != null) openFileInRightDock(sessionId, path)
        }}
      />
      <span className={css.fileIcon}>
        <FileTypeIcon path={path} size={20} />
      </span>
      <div className={css.fileBody}>
        <div className={css.details}>
          <span className={css.fileName}>{name}</span>
          <span className={css.description} data-presented-description>
            <span className={css.secondaryText}>{extensionLabel(path)}</span>
            <span className={css.previewHint}>点击在右侧栏预览</span>
          </span>
        </div>
        <div className={css.actions}>
          <OpenTargetButton
            kind="file"
            applications={host.applications}
            defaultId={host.applications.find((app) => app.default)?.id}
            failed={host.failed}
            busy={busy}
            loading={host.loading}
            labels={LABELS}
            execute={execute}
            report={report}
            refresh={host.refresh}
          />
        </div>
      </div>
    </div>
  )
}