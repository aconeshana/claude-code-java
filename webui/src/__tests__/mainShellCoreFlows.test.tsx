/**
 * Main-shell integration tests for core WebUI interaction flows.
 *
 * Unlike isolated leaf-component unit tests, every test here mounts the real
 * `AppFrame` + `ConversationRoot` + `RightPanel` + Zustand stores with a live
 * `selectedSessionId` so cross-boundary contracts between vendored UI layers
 * and local gateway/dock adapters are verified end-to-end.
 */
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ChangedFiles } from '@vendor/ui-deliverables/ChangedFiles'
import { ComposerMenu } from '@vendor/dsh-composer-menu/ComposerMenu'
import composerVendorCssRaw from '@vendor/dsh-composer-menu/ComposerMenu.module.css?raw'
import composerLocalCssRaw from '../styles/ComposerMenu.local.module.css?raw'
import scrollbarCssRaw from '@vendor/theme/styles/scrollbar.css?raw'
import { SubagentCatalogMenu } from '@vendor/ui-subagent/SubagentCatalogMenu'
import subagentVendorCssRaw from '@vendor/ui-subagent/SubagentCatalogMenu.module.css?raw'
import subagentLocalCssRaw from '../styles/SubagentCatalogMenu.local.module.css?raw'
import { layoutActions } from '../adapters/layout'
import { useAgentTranscript } from '../store/agentTranscript'
import { changesDiffAccess, changesDiffStore, changesSummaryStore } from '../store/changes'
import { useContextTimeline } from '../store/contextTimeline'
import { useLocale } from '../store/locale'
import { reviewStore, reviewTabId, useReviewSeat } from '../store/review'
import {
  openShellInRightDock,
  openSubagentInRightDock,
  useRightSidebar,
} from '../store/rightSidebar'
import { useSessions } from '../store/sessions'
import { useShells } from '../store/shells'
import { AppFrame } from '../views/AppFrame'
import { ConversationRoot } from '../views/ConversationRoot'
import { DeliverablesRow } from '../views/DeliverablesRow'
import { RightPanel } from '../views/RightPanel'
import { RightPanelToggle } from '../views/RightPanelToggle'
import { ShellCatalogMenu } from '../views/ShellCatalogMenu'

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

const SESSION = 'sess-main-shell-pilot'
const TURN = 1
const PATH = 'platform-merge-plan.md'

const SUMMARY = {
  turn: TURN,
  total: 1,
  added: 4,
  deleted: 1,
  files: [{ path: PATH, display: PATH, added: 4, deleted: 1 }],
}

const TEXT_DIFF = {
  kind: 'text',
  path: PATH,
  display: PATH,
  before: true,
  after: true,
  coarse: false,
  hunks: [{
    oldStart: 1,
    oldLines: 2,
    newStart: 1,
    newLines: 3,
    lines: [' # Plan', '-Status: Draft', '+Status: Ready'],
  }],
}

let container: HTMLDivElement
let root: Root
let originalScrollIntoViewDesc: PropertyDescriptor | undefined

beforeEach(() => {
  globalThis.IS_REACT_ACT_ENVIRONMENT = true
  vi.stubGlobal('ResizeObserver', class {
    observe(): void {}
    unobserve(): void {}
    disconnect(): void {}
  })
  originalScrollIntoViewDesc = Object.getOwnPropertyDescriptor(Element.prototype, 'scrollIntoView')
  if (typeof Element !== 'undefined' && typeof Element.prototype.scrollIntoView !== 'function') {
    Object.defineProperty(Element.prototype, 'scrollIntoView', {
      value: () => {},
      configurable: true,
      writable: true,
    })
  }
  useLocale.setState({ locale: 'zh' })
  sessionStorage.setItem('gateway-token', 'pilot-token')
  changesSummaryStore.reset()
  changesDiffStore.reset()
  reviewStore.actions.forget(reviewTabId(SESSION, TURN))
  useSessions.setState({ selectedSessionId: SESSION })
  useReviewSeat.setState({ open: null })
  useRightSidebar.setState({ surfaces: {} })
  layoutActions.setViewportWidth(1440)

  container = document.createElement('div')
  document.body.append(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => {
    root.unmount()
    useSessions.setState({ selectedSessionId: null })
    useReviewSeat.setState({ open: null })
    useRightSidebar.setState({ surfaces: {} })
    useAgentTranscript.setState({ transcripts: {} })
    useContextTimeline.setState({ sessions: {}, jump: null })
    useShells.setState({ shells: [], details: {}, detailLoading: {}, loaded: false, failed: false })
  })
  vi.unstubAllGlobals()
  if (originalScrollIntoViewDesc !== undefined) {
    Object.defineProperty(Element.prototype, 'scrollIntoView', originalScrollIntoViewDesc)
  } else {
    delete (Element.prototype as { scrollIntoView?: unknown }).scrollIntoView
  }
  sessionStorage.removeItem('gateway-token')
  localStorage.clear()
  container.remove()
})

function stubApiFetch(): void {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input)
    const body = url.includes('/api/changes.summary')
      ? SUMMARY
      : url.includes('/api/changes.diff')
        ? TEXT_DIFF
        : url.includes('/api/shells/')
          ? { id: 'shell-1', command: 'npm run dev', status: 'running', output: 'ready\n' }
          : url.includes('/transcript')
            ? { session_id: SESSION, agent_id: 'agent-1', messages: [] }
            : url.includes('/api/spinner-verbs')
              ? { active: ['Thinking'], tools: {} }
              : url.includes('/api/workspace-file')
                ? { path: PATH, kind: 'text', text: '# Platform Merge Plan\nStatus: Ready\n' }
                : url.includes('/api/workspace-tree')
                  ? {
                      path: '',
                      entries: [
                        { name: PATH, path: PATH, directory: false, size: 128 },
                      ],
                    }
                  : url.includes('/api/workspace-open')
                    ? { applications: [] }
                    : {}
    return {
      ok: true,
      status: 200,
      json: async () => body,
    } as Response
  }))
}

describe('Main-shell core interaction flows', () => {
  it('Flow 1: clicking ChangedFiles card opens and retains the right dock review tab inside AppFrame', async () => {
    stubApiFetch()

    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ConversationRoot
            title="sess-main"
            transcript={(
              <ChangedFiles
                changes={SUMMARY}
                sessionId={SESSION}
                openReview={(idx) => { useReviewSeat.getState().openReview(SESSION, TURN, idx) }}
                diff={changesDiffAccess}
                t={(k) => k}
              />
            )}
          />
        </AppFrame>,
      )
    })

    const cardBtn = container.querySelector<HTMLButtonElement>('[data-changed-files] button')
    expect(cardBtn).not.toBeNull()

    await act(async () => { cardBtn!.click() })

    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
    expect(container.querySelector('[data-changes-review]')).not.toBeNull()
    expect(container.querySelectorAll('[data-diff-line]').length).toBeGreaterThan(0)
    expect(container.firstElementChild?.getAttribute('data-rightbar-collapsed')).toBeNull()

    const reviewTab = Object.values(useRightSidebar.getState().surfaces[SESSION]?.state.tabs ?? {})
      .find((tab) => tab.kind === 'review')
    expect(reviewTab).toBeDefined()

    await act(async () => { useRightSidebar.getState().closeTab(SESSION, reviewTab!.id) })
    expect(useReviewSeat.getState().open).toBeNull()
  })

  it('Flow 2: SubagentCatalogMenu uses upstream 14x14 centered activitySlot, hides users icon on running state, and opens subagent tab in right dock', async () => {
    stubApiFetch()

    // Upstream 0e8bfc1b contract: 14px icon sits inside a 14x14 centered slot (not legacy 10x10),
    // and local CSS stays a minimal MenuSurface shim rather than duplicating 170+ lines of upstream CSS.
    const activitySlotMatch = subagentVendorCssRaw.match(/\.activitySlot\s*\{([^}]*)\}/)
    expect(activitySlotMatch?.[1]).toContain('width: 14px')
    expect(activitySlotMatch?.[1]).toContain('height: 14px')
    expect(activitySlotMatch?.[1]).toContain('align-items: center')
    expect(activitySlotMatch?.[1]).toContain('justify-content: center')
    expect(subagentLocalCssRaw.split('\n').length).toBeLessThan(35)

    const runningAgents = [
      {
        seq: 1,
        id: 'tu-1',
        agentId: 'agent-1',
        type: 'Explore',
        description: 'Map existing capabilities',
        status: 'running' as const,
        tokens: 159_000,
        durationMs: 305_000,
      },
      {
        seq: 2,
        id: 'tu-2',
        agentId: 'agent-2',
        type: 'general-purpose',
        description: 'Research upstream project',
        status: 'done' as const,
        tokens: 203_000,
        durationMs: 635_000,
      },
    ]

    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ConversationRoot
            title="sess-main"
            headerActions={(
              <SubagentCatalogMenu
                agents={runningAgents}
                onOpen={(agentId) => {
                  openSubagentInRightDock(SESSION, agentId, 'Map existing capabilities')
                }}
              />
            )}
            transcript={<div>chat</div>}
          />
        </AppFrame>,
      )
    })

    // When runningCount > 0, upstream hides the users icon in wide mode via compactIcon
    // so only the ongoing StateDot occupies the 14x14 activitySlot without overflowing it.
    const triggerSvg = container.querySelector('[data-subagent-action] button svg[data-icon="users-outline"]')
    expect(triggerSvg).not.toBeNull()
    expect(triggerSvg?.getAttribute('class') ?? '').toContain('compactIcon')

    // High #1 (pass-2): header tooltips inside .titleRow (container-type: inline-size)
    // MUST portal to document.body so they are not trapped beneath .tabs (z-index: 1).
    const triggerBtn = container.querySelector<HTMLButtonElement>('[data-subagent-action] button')
    await act(async () => { triggerBtn!.focus() })
    const subagentTooltip = document.body.querySelector('[role="tooltip"][data-portal="true"]')
    expect(subagentTooltip).not.toBeNull()
    expect(container.contains(subagentTooltip)).toBe(false)
    await act(async () => { triggerBtn!.blur() })

    await act(async () => { triggerBtn!.click() })

    const panel = document.body.querySelector('[data-subagent-panel]')
    expect(panel).not.toBeNull()

    const firstRow = panel!.querySelector<HTMLElement>('[role="treeitem"]')
    expect(firstRow).not.toBeNull()
    await act(async () => { firstRow!.click() })

    const surface = useRightSidebar.getState().surfaces[SESSION]
    expect(surface?.state.expanded).toBe(true)
    expect(Object.values(surface?.state.tabs ?? {}).some((t) => t.kind === 'subagent')).toBe(true)
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
  })

  it('Flow 3: ShellCatalogMenu handles idle/running icons, aligns row activity & checkmark classes, and opens shell tab in right dock', async () => {
    stubApiFetch()

    // Upstream 4b399c39 scrollbar.css contract: width reads --dsh-scrollbar-width (not hardcoded 8px).
    expect(scrollbarCssRaw).toContain('width: var(--dsh-scrollbar-width)')

    const idleShells = [
      {
        id: 'shell-1',
        command: 'npm run dev',
        description: 'Vite dev server',
        status: 'completed' as const,
        exit_code: 0,
        start_time_ms: Date.now() - 5_000,
        end_time_ms: Date.now() - 1_000,
      },
    ]

    const runningShells = [
      {
        id: 'shell-1',
        command: 'npm run dev',
        description: 'Vite dev server',
        status: 'running' as const,
        start_time_ms: Date.now() - 5_000,
      },
      {
        id: 'shell-2',
        command: 'pnpm test',
        description: 'Unit tests',
        status: 'completed' as const,
        exit_code: 0,
        start_time_ms: Date.now() - 10_000,
        end_time_ms: Date.now() - 2_000,
      },
    ]

    // First render idle: icon stays visible without compactIcon, no running StateDot.
    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ConversationRoot
            title="sess-main"
            headerActions={(
              <ShellCatalogMenu
                shells={idleShells}
                currentShellId="shell-1"
                onOpen={(taskId) => { openShellInRightDock(SESSION, taskId, 'npm run dev') }}
              />
            )}
            transcript={<div>chat</div>}
          />
        </AppFrame>,
      )
    })
    const idleSvg = container.querySelector('[data-shell-action] button svg')
    expect(idleSvg?.getAttribute('class') ?? '').not.toContain('compactIcon')
    expect(container.querySelector('[data-shell-action] button [data-state="ongoing"]')).toBeNull()

    // Re-render with running shell: icon takes compactIcon and StateDot appears.
    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ConversationRoot
            title="sess-main"
            headerActions={(
              <ShellCatalogMenu
                shells={runningShells}
                currentShellId="shell-1"
                onOpen={(taskId) => { openShellInRightDock(SESSION, taskId, 'npm run dev') }}
              />
            )}
            transcript={<div>chat</div>}
          />
        </AppFrame>,
      )
    })

    const triggerSvg = container.querySelector('[data-shell-action] button svg')
    expect(triggerSvg).not.toBeNull()
    expect(triggerSvg?.getAttribute('class') ?? '').toContain('compactIcon')

    const triggerBtn = container.querySelector<HTMLButtonElement>('[data-shell-action] button')
    await act(async () => { triggerBtn!.focus() })
    const shellTooltip = document.body.querySelector('[role="tooltip"][data-portal="true"]')
    expect(shellTooltip).not.toBeNull()
    expect(container.contains(shellTooltip)).toBe(false)
    await act(async () => { triggerBtn!.blur() })

    await act(async () => { triggerBtn!.click() })

    const panel = document.body.querySelector('[data-shell-panel]')
    expect(panel).not.toBeNull()

    // Every row wraps its status indicator in rowActivitySlot (14x17 centered),
    // and the current shell row centers its checkmark with currentCheck.
    const rowBtns = Array.from(panel!.querySelectorAll<HTMLButtonElement>('button'))
    expect(rowBtns.length).toBe(2)
    for (const rowBtn of rowBtns) {
      const slot = rowBtn.querySelector('[class*="rowActivitySlot"]')
      expect(slot).not.toBeNull()
    }
    expect(rowBtns[0]!.querySelector('[class*="currentCheck"]')).not.toBeNull()

    await act(async () => { rowBtns[0]!.click() })

    const surface = useRightSidebar.getState().surfaces[SESSION]
    expect(surface?.state.expanded).toBe(true)
    expect(Object.values(surface?.state.tabs ?? {}).some((t) => t.kind === 'shell')).toBe(true)
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
  })

  it('Flow 4: ComposerMenu aligns with upstream 4b399c39 CSS contract and handles breadcrumbs, drill, and pick', async () => {
    // Upstream 4b399c39 contract: overflow hint + native .crumbs + 14x14 .itemIcon,
    // and local shim stays compact rather than duplicating upstream breadcrumb/drill styles.
    expect(composerVendorCssRaw).toContain('.menu[data-overflow-below]::after')
    expect(composerVendorCssRaw).toContain('.crumbs')
    expect(composerVendorCssRaw).toMatch(/\.itemIcon\s*\{[^}]*width:\s*14px/)
    expect(composerLocalCssRaw.split('\n').length).toBeLessThan(30)

    const onNavigate = vi.fn()
    const onDrill = vi.fn()
    const onPick = vi.fn()

    await act(async () => {
      root.render(
        <ComposerMenu
          state={{
            open: true,
            generation: 1,
            highlight: { source: 'files', index: 0 },
            groups: [{
              source: 'files',
              status: 'ready',
              items: [
                { name: 'src/', label: 'src/', icon: 'folder', drillable: true, description: '目录' },
                { name: 'platform-merge-plan.md', icon: 'file', description: '文档' },
              ],
            }],
          }}
          onPick={onPick}
          onHover={() => {}}
          onDismiss={() => {}}
          onDrill={onDrill}
          breadcrumb={{ segments: ['docs', 'plans'], onNavigate }}
          groupTitle={() => '文件'}
          listboxLabel="文件候选"
          loadingLabel="加载中"
        />,
      )
    })

    // Upstream 4b399c39 14px icon sizing inside 14x14 .itemIcon
    const firstSvg = container.querySelector('[data-trigger-menu] [role="option"] svg')
    expect(firstSvg?.getAttribute('width')).toBe('14')
    expect(firstSvg?.getAttribute('height')).toBe('14')

    // Breadcrumb container uses semantic <nav> (upstream 4b399c39 MenuView.tsx:107)
    expect(container.querySelector('nav[aria-label="目录路径"]')).not.toBeNull()

    // Last breadcrumb segment renders as a non-clickable span when not filtering
    const currentCrumb = container.querySelector('[aria-current="location"]')
    expect(currentCrumb?.tagName).toBe('SPAN')
    expect(currentCrumb?.textContent).toBe('plans')

    // Medium #2 (pass-2): when filtering inside a directory (`@docs/plans/In`),
    // the last breadcrumb segment stays clickable to clear the filter back to `docs/plans/`.
    await act(async () => {
      root.render(
        <ComposerMenu
          state={{
            open: true,
            generation: 2,
            highlight: { source: 'files', index: 0 },
            groups: [{
              source: 'files',
              status: 'ready',
              items: [
                { name: 'src/', label: 'src/', icon: 'folder', drillable: true, description: '目录' },
                { name: 'platform-merge-plan.md', icon: 'file', description: '文档' },
              ],
            }],
          }}
          onPick={onPick}
          onHover={() => {}}
          onDismiss={() => {}}
          onDrill={onDrill}
          breadcrumb={{ segments: ['docs', 'plans'], hasFilter: true, onNavigate }}
          groupTitle={() => '文件'}
          listboxLabel="文件候选"
          loadingLabel="加载中"
        />,
      )
    })
    const plansBtn = Array.from(container.querySelectorAll('nav[aria-label="目录路径"] button'))
      .find((b) => b.textContent === 'plans')
    expect(plansBtn).toBeDefined()
    await act(async () => {
      plansBtn!.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
    })
    expect(onNavigate).toHaveBeenCalledWith('docs/plans/')

    // Click breadcrumb root navigates to ''
    const rootCrumb = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '根目录')
    expect(rootCrumb).toBeDefined()
    await act(async () => {
      rootCrumb!.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
    })
    expect(onNavigate).toHaveBeenCalledWith('')

    // Click drill seat triggers onDrill without firing onPick
    const drillTarget = container.querySelector<HTMLElement>('[title="按 Tab 或点击进入下级目录"]')
    expect(drillTarget).not.toBeNull()
    await act(async () => {
      drillTarget!.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
    })
    expect(onDrill).toHaveBeenCalledWith('files', 0)
    expect(onPick).not.toHaveBeenCalled()

    // Click second row triggers onPick
    const options = container.querySelectorAll<HTMLButtonElement>('[role="option"]')
    await act(async () => {
      options[1]!.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
    })
    expect(onPick).toHaveBeenCalledWith('files', 1)
  })

  it('Flow 5: clicking DeliverablesRow file card opens a file preview tab in RightPanel inside AppFrame', async () => {
    stubApiFetch()

    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ConversationRoot
            title="sess-main"
            transcript={(
              <DeliverablesRow
                toolCalls={[{
                  toolUseId: 'tc-deliver-1',
                  name: 'Edit',
                  status: 'executed',
                  ready: true,
                  args: { file_path: PATH },
                  resultType: 'text',
                  resultData: 'ok',
                  resultError: null,
                  transcriptPath: null,
                  progress: [],
                  locations: [PATH],
                }]}
              />
            )}
          />
        </AppFrame>,
      )
    })

    const previewBtn = container.querySelector<HTMLButtonElement>('[data-presented-file] button')
    expect(previewBtn).not.toBeNull()
    await act(async () => { previewBtn!.click() })

    const surface = useRightSidebar.getState().surfaces[SESSION]
    expect(surface?.state.expanded).toBe(true)
    expect(Object.values(surface?.state.tabs ?? {}).some((t) => t.kind === 'file')).toBe(true)
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
    expect(container.querySelector('[data-file-preview]')).not.toBeNull()
    expect(container.textContent).toContain('# Platform Merge Plan')
  })

  it('Flow 6: RightPanelToggle expands the dock onto GuideTab and opens WorkspaceFilesTab -> FilePreview', async () => {
    stubApiFetch()

    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ConversationRoot
            title="sess-main"
            headerActions={<RightPanelToggle />}
            transcript={<div>chat</div>}
          />
        </AppFrame>,
      )
    })

    const toggleBtn = container.querySelector<HTMLButtonElement>('[data-right-panel-toggle]')
    expect(toggleBtn).not.toBeNull()
    await act(async () => { toggleBtn!.focus() })
    const toggleTooltip = document.body.querySelector('[role="tooltip"][data-portal="true"]')
    expect(toggleTooltip).not.toBeNull()
    expect(container.contains(toggleTooltip)).toBe(false)
    await act(async () => { toggleBtn!.blur() })

    await act(async () => { toggleBtn!.click() })

    expect(container.querySelector('[data-right-panel]')).not.toBeNull()

    const filesCard = Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.includes('工作区文件'))
    expect(filesCard).toBeDefined()
    await act(async () => { filesCard!.click() })

    expect(container.querySelector('[data-workspace-files-tab]')).not.toBeNull()

    const fileRow = Array.from(container.querySelectorAll<HTMLButtonElement>('[data-workspace-files-tab] button'))
      .find((b) => b.textContent?.includes(PATH))
    expect(fileRow).toBeDefined()
    await act(async () => { fileRow!.click() })

    expect(container.querySelector('[data-file-preview]')).not.toBeNull()
    expect(container.textContent).toContain('# Platform Merge Plan')
  })
})
