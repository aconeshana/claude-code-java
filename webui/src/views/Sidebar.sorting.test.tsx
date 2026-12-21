import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { Sidebar } from './Sidebar'
import { useSessions } from '../store/sessions'
import { useApprovals } from '../store/approvals'
import { useProjects } from '../store/projects'
import { useWorkspacePrefs } from '../store/workspacePrefs'
import { useSidebarCollapse } from '../store/sidebarCollapse'
import { useCcConnect } from '../store/ccConnect'
import type { CatalogProject, CatalogSession } from '../api/types'

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

vi.mock('../api/client', async () => {
  const actual = await vi.importActual<typeof import('../api/client')>('../api/client')
  return {
    ...actual,
    fetchWebProjects: vi.fn().mockResolvedValue({ projects: [] }),
    fetchCatalog: vi.fn().mockResolvedValue({ projects: [] }),
  }
})

function makeSession(overrides: Partial<CatalogSession> & { id: string }): CatalogSession {
  return {
    summary: null,
    custom_title: null,
    first_prompt: null,
    git_branch: 'main',
    cwd: '/work/draft',
    modified_at: '2026-12-20T00:00:00Z',
    message_count: 2,
    active: false,
    interactive: false,
    headless_open: false,
    ...overrides,
  }
}

describe('Sidebar running session and recency ordering', () => {
  let host: HTMLDivElement
  let root: Root

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true
    window.localStorage.clear()
    useWorkspacePrefs.getState().reset()
    useSidebarCollapse.setState({ collapsed: false })
    useProjects.setState({ projects: [], loading: false, error: null })
    useApprovals.setState({ asks: [] })
    useCcConnect.setState({ snapshot: null, busyTargets: {} })
    host = document.createElement('div')
    document.body.appendChild(host)
    root = createRoot(host)
  })

  afterEach(async () => {
    await act(async () => { root.unmount() })
    host.remove()
  })

  it('floats a project with a live SSE running session to the top in grouped and flat views', async () => {
    const projects: CatalogProject[] = [
      {
        project_path: '/work/deepgate',
        project_name: 'deepgate',
        session_count: 1,
        sessions: [
          makeSession({
            id: 'dg-1',
            summary: 'Skill 激活埋点方案调研',
            cwd: '/work/deepgate',
            modified_at: '2026-10-20T00:00:00Z',
          }),
        ],
      },
      {
        project_path: '/work/Downloads',
        project_name: 'Downloads',
        session_count: 1,
        sessions: [
          makeSession({
            id: 'dl-1',
            summary: '安装 JetBrains Thinkrail',
            cwd: '/work/Downloads',
            modified_at: '2026-12-09T00:00:00Z',
          }),
        ],
      },
      {
        project_path: '/work/draft',
        project_name: 'draft',
        session_count: 2,
        sessions: [
          makeSession({
            id: 'dr-idle',
            summary: '同步内容安全进度到OKR',
            cwd: '/work/draft',
            modified_at: '2026-12-18T00:00:00Z',
          }),
          makeSession({
            id: 'dr-running',
            summary: '磁盘空间快满了，排查一下',
            cwd: '/work/draft',
            modified_at: '2026-12-17T00:00:00Z',
          }),
        ],
      },
    ]

    // User is currently inspecting Downloads/dl-1, while draft/dr-running starts running via SSE.
    useSessions.setState({
      projects,
      selectedSessionId: 'dl-1',
      activity: {
        'dr-running': { running: true, completed: false },
      },
      loading: false,
      error: null,
    })

    await act(async () => {
      root.render(<Sidebar />)
    })

    const treeItems = Array.from(host.querySelectorAll('[role="treeitem"]'))
      .map((el) => el.textContent?.trim() ?? '')

    const draftIdx = treeItems.findIndex((text) => text.includes('draft'))
    const downloadsIdx = treeItems.findIndex((text) => text.includes('Downloads'))
    const deepgateIdx = treeItems.findIndex((text) => text.includes('deepgate'))
    const runningRowIdx = treeItems.findIndex((text) => text.includes('磁盘空间快满了'))
    const idleDraftRowIdx = treeItems.findIndex((text) => text.includes('同步内容安全进度到OKR'))

    expect(draftIdx).toBeGreaterThanOrEqual(0)
    expect(draftIdx).toBeLessThan(downloadsIdx)
    expect(downloadsIdx).toBeLessThan(deepgateIdx)
    expect(runningRowIdx).toBeLessThan(idleDraftRowIdx)

    // Switch to flat view: the live SSE running session must still be row #1.
    await act(async () => {
      useWorkspacePrefs.getState().setViewMode('flat')
    })

    const flatRows = Array.from(host.querySelectorAll('[role="treeitem"]'))
      .map((el) => el.textContent?.trim() ?? '')
    expect(flatRows[0]).toContain('磁盘空间快满了')
  })

  it('floats a session awaiting approval above idle sessions and workspaces', async () => {
    const projects: CatalogProject[] = [
      {
        project_path: '/work/alpha',
        project_name: 'alpha',
        session_count: 1,
        sessions: [
          makeSession({
            id: 'alpha-1',
            summary: 'Alpha idle',
            cwd: '/work/alpha',
            modified_at: '2026-12-20T22:00:00Z',
          }),
        ],
      },
      {
        project_path: '/work/zeta',
        project_name: 'zeta',
        session_count: 1,
        sessions: [
          makeSession({
            id: 'zeta-ask',
            summary: 'Zeta waiting approval',
            cwd: '/work/zeta',
            modified_at: '2026-12-19T00:00:00Z',
          }),
        ],
      },
    ]

    useSessions.setState({
      projects,
      selectedSessionId: 'alpha-1',
      activity: {},
      loading: false,
      error: null,
    })
    useApprovals.setState({
      asks: [
        {
          request_id: 'ask-1',
          session_id: 'zeta-ask',
          tool: 'Bash',
          input: { command: 'rm -rf /tmp/x' },
        },
      ],
    })

    await act(async () => {
      root.render(<Sidebar />)
    })

    const treeItems = Array.from(host.querySelectorAll('[role="treeitem"]'))
      .map((el) => el.textContent?.trim() ?? '')
    const zetaIdx = treeItems.findIndex((text) => text.includes('zeta'))
    const alphaIdx = treeItems.findIndex((text) => text.includes('alpha'))
    expect(zetaIdx).toBeGreaterThanOrEqual(0)
    expect(zetaIdx).toBeLessThan(alphaIdx)
  })
})
