// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ContextCapabilitiesCard } from './ContextCapabilitiesCard'
import { useContextKit } from './useContextKit'
import { useCapabilities } from '../../store/capabilities'
import { useLocale } from '../../store/locale'
import type {
  ModelProtocol,
  SessionCapabilities,
  SessionCapabilityMoveRequest,
  SessionCapabilityToggleRequest,
} from '../../api/types'

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

let currentSnap: SessionCapabilities
const toggleCalls: SessionCapabilityToggleRequest[] = []
const moveCalls: SessionCapabilityMoveRequest[] = []

vi.mock('../../api/client', () => ({
  fetchSessionCapabilities: vi.fn(async () => ({ capabilities: currentSnap })),
  toggleSessionCapability: vi.fn(async (req: SessionCapabilityToggleRequest) => {
    toggleCalls.push(req)
    if (req.kind === 'skill' && req.name === 'deploy-skill') {
      currentSnap = {
        ...currentSnap,
        skills: currentSnap.skills.map((s) =>
          s.name === 'deploy-skill'
            ? {
                ...s,
                session_enabled: req.enabled,
                default_enabled: req.enabled,
              }
            : s),
      }
    }
    return { changed: true, message: 'ok', capabilities: currentSnap }
  }),
  moveSessionCapability: vi.fn(async (req: SessionCapabilityMoveRequest) => {
    moveCalls.push(req)
    if (!req.dry_run) {
      currentSnap = {
        ...currentSnap,
        skills: currentSnap.skills.map((s) =>
          s.name === req.name ? { ...s, source: req.target, move_targets: ['project'] } : s),
      }
    }
    return {
      moved: !req.dry_run,
      from: 'project',
      to: req.target,
      changes: [
        { path: '/repo/.claude/skills/deploy-skill', action: 'remove', detail: '' },
        { path: '/home/.claude/skills/deploy-skill', action: 'add', detail: '' },
      ],
      notes: ['all_projects_gain', 'collaborators_lose'],
      message: 'ok',
      capabilities: req.dry_run ? null : currentSnap,
    }
  }),
}))

function Harness({ sessionId }: { sessionId: string }) {
  const { kit } = useContextKit()
  return <ContextCapabilitiesCard sessionId={sessionId} kit={kit} />
}

let container: HTMLDivElement
let root: Root

async function flushAsync() {
  await act(async () => {
    await Promise.resolve()
    await Promise.resolve()
  })
}

function getByTestId(testId: string): HTMLElement {
  const el = container.querySelector<HTMLElement>(`[data-testid="${testId}"]`)
  if (!el) throw new Error(`Missing element with data-testid="${testId}"`)
  return el
}

function buildSnapshot(sessionId: string, protocol: ModelProtocol, model: string): SessionCapabilities {
  return {
    session_id: sessionId,
    model,
    protocol,
    saved_tokens: 1420,
    tools: [
      {
        name: 'ToolInvoke',
        description: 'Kernel deferred invocation bridge',
        input_schema: {
          type: 'object',
          properties: {
            tool_name: { type: 'string', description: 'Target tool name' },
          },
          required: ['tool_name'],
        },
        tokens: 90,
        kernel: true,
        session_enabled: true,
        default_enabled: true,
        delivery_mode: 'prefix_eager',
      },
      {
        name: 'WebSearch',
        description: 'Searches live web results',
        input_schema: {
          type: 'object',
          properties: {
            query: { type: 'string', description: 'Search query' },
          },
          required: ['query'],
        },
        tokens: 320,
        kernel: false,
        session_enabled: true,
        default_enabled: true,
        delivery_mode: 'progressive_deferred',
      },
    ],
    skills: [
      {
        name: 'deploy-skill',
        source: 'project',
        description: 'Full multi-step deployment workflow description',
        tokens: 45,
        session_enabled: true,
        default_enabled: true,
        protocol_visible: true,
        move_targets: ['user'],
      },
    ],
    mcp_servers: [
      {
        name: 'github',
        scope: 'project',
        transport: 'stdio',
        status: 'connected',
        instructions: 'Use github MCP tools to inspect PRs',
        error: '',
        tokens: 965,
        manageable: true,
        session_enabled: true,
        default_enabled: true,
        move_targets: ['user', 'local'],
        tools: [
          {
            server_name: 'github',
            name: 'create_issue',
            full_name: 'mcp__github__create_issue',
            description: 'Creates a GitHub issue in repository',
            input_schema: { type: 'object', properties: { title: { type: 'string' } }, required: ['title'] },
            tokens: 180,
            session_enabled: true,
            default_enabled: true,
          },
        ],
      },
    ],
  }
}

describe('ContextCapabilitiesCard', () => {
  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true
    window.localStorage.clear()
    toggleCalls.length = 0
    moveCalls.length = 0
    act(() => {
      useCapabilities.setState({
        bySession: {},
        loadingBySession: {},
        pendingKeys: {},
        lastError: null,
      })
    })
    container = document.createElement('div')
    document.body.append(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => { root.unmount() })
    container.remove()
  })

  it('recognizes all 4 protocols (anthropic, chat, responses, gemini)', async () => {
    const cases: Array<[ModelProtocol, string, string]> = [
      ['anthropic', 'claude-haiku-4-5', 'Anthropic Messages · claude-haiku-4-5'],
      ['chat', 'glm-5.3', 'OpenAI Chat · glm-5.3'],
      ['responses', 'glm-5.3', 'OpenAI Responses · glm-5.3'],
      ['gemini', 'gemini-2.5-flash', 'Google Gemini · gemini-2.5-flash'],
    ]

    for (const [protocol, model, expectedLabel] of cases) {
      const sid = `sess-${protocol}`
      currentSnap = buildSnapshot(sid, protocol, model)
      await act(async () => {
        root.render(<Harness sessionId={sid} />)
      })
      await flushAsync()
      expect(getByTestId('context-capabilities-card').textContent).toContain(expectedLabel)
    }
  })

  it('expands Tool/Skill/MCP groups, inspects Description, and toggles a saved switch', async () => {
    currentSnap = buildSnapshot('sess-cap-1', 'responses', 'glm-5.3')

    await act(async () => {
      root.render(<Harness sessionId="sess-cap-1" />)
    })
    await flushAsync()

    expect(getByTestId('context-capabilities-card').textContent).toContain('Tools · MCP · Skill')
    expect(getByTestId('context-capabilities-card').textContent).toContain('OpenAI Responses · glm-5.3')
    act(() => { useLocale.getState().setLocale('zh') })
    expect(getByTestId('context-capabilities-card').textContent).toContain('工具 · MCP · Skill')
    act(() => { useLocale.getState().setLocale('en') })

    // Expand Skill group, select deploy-skill, verify Description on right pane
    act(() => { getByTestId('caps-group-skill').click() })
    const skillRow = getByTestId('caps-skill-row-deploy-skill')
    act(() => { skillRow.querySelector<HTMLButtonElement>('button')?.click() })
    expect(getByTestId('caps-detail-card').textContent).toContain(
      'Full multi-step deployment workflow description',
    )

    // There is no session-only mode left to pick, so the panel offers no
    // scope selector and a switch carries no scope: the server saves it.
    expect(container.querySelector('[data-testid^="caps-scope-"]')).toBeNull()
    act(() => { skillRow.querySelector<HTMLElement>('[role="switch"]')?.click() })
    await flushAsync()
    expect(toggleCalls).toHaveLength(1)
    expect(toggleCalls[0]).toEqual({
      session_id: 'sess-cap-1',
      kind: 'skill',
      name: 'deploy-skill',
      enabled: false,
    })

    // The returned snapshot drives the switch, so the next click turns it back on.
    act(() => { getByTestId('caps-skill-row-deploy-skill').querySelector<HTMLElement>('[role="switch"]')?.click() })
    await flushAsync()
    expect(toggleCalls).toHaveLength(2)
    expect(toggleCalls[1]).toMatchObject({ name: 'deploy-skill', enabled: true })

    // Expand MCP group and inspect nested MCP tool description
    act(() => { getByTestId('caps-group-mcp').click() })
    const mcpToolRow = getByTestId('caps-mcp-tool-row-mcp__github__create_issue')
    act(() => { mcpToolRow.querySelector<HTMLButtonElement>('button')?.click() })
    expect(getByTestId('caps-detail-card').textContent).toContain(
      'Creates a GitHub issue in repository',
    )
  })

  it('shows the recorded connect failure reason instead of a bare "failed" status', async () => {
    const base = buildSnapshot('sess-cap-fail', 'chat', 'glm-5.3')
    currentSnap = {
      ...base,
      mcp_servers: [{
        ...base.mcp_servers[0],
        status: 'failed',
        error: 'MCP error -32000: Connection closed',
      }],
    }

    await act(async () => {
      root.render(<Harness sessionId="sess-cap-fail" />)
    })
    await flushAsync()

    // Before the error was carried across the module boundary the reason was
    // recorded by the provider and silently dropped, so the panel could only
    // ever say "failed" — which is exactly the thing this asserts against.
    act(() => { getByTestId('caps-group-mcp').click() })
    // Clicking anywhere on the server card selects it and toggles expansion.
    act(() => {
      getByTestId('caps-mcp-server-row-github')
        .querySelector<HTMLButtonElement>('button')?.click()
    })
    expect(getByTestId('caps-mcp-error').textContent).toBe('MCP error -32000: Connection closed')
  })

  it('renders a 6-dot drag grip on MCP rows and toggles tool expansion by clicking the card row', async () => {
    const base = buildSnapshot('sess-cap-expand', 'anthropic', 'claude-opus-5-5')
    currentSnap = {
      ...base,
      mcp_servers: [
        ...base.mcp_servers,
        {
          name: 'rea',
          scope: 'user',
          transport: 'stdio',
          status: 'disabled',
          error: '',
          instructions: '',
          tokens: 0,
          session_enabled: false,
          default_enabled: false,
          manageable: true,
          move_targets: ['project', 'local'],
          tools: [],
        },
      ],
    }

    await act(async () => {
      root.render(<Harness sessionId="sess-cap-expand" />)
    })
    await flushAsync()

    act(() => { getByTestId('caps-group-mcp').click() })
    const githubRow = getByTestId('caps-mcp-server-row-github')
    const reaRow = getByTestId('caps-mcp-server-row-rea')

    // Both N-tool and 0-tool MCP rows share the same 6-dot drag grip structure.
    expect(githubRow.querySelector('[data-testid="caps-drag-grip"]')).not.toBeNull()
    expect(reaRow.querySelector('[data-testid="caps-drag-grip"]')).not.toBeNull()

    // Nested tool starts visible; clicking anywhere on the server row collapses, then re-expands it.
    expect(container.querySelector('[data-testid="caps-mcp-tool-row-mcp__github__create_issue"]')).not.toBeNull()
    act(() => { githubRow.click() })
    expect(container.querySelector('[data-testid="caps-mcp-tool-row-mcp__github__create_issue"]')).toBeNull()
    act(() => { githubRow.click() })
    expect(container.querySelector('[data-testid="caps-mcp-tool-row-mcp__github__create_issue"]')).not.toBeNull()
  })

  it('drops a skill on another scope lane, shows the planned files, and moves only on confirm', async () => {
    currentSnap = buildSnapshot('sess-cap-move', 'anthropic', 'claude-opus-5-5')
    await act(async () => {
      root.render(<Harness sessionId="sess-cap-move" />)
    })
    await flushAsync()
    act(() => { getByTestId('caps-group-skill').click() })

    // The skill sits in the project lane; the empty user lane is still shown,
    // because it is somewhere the skill can be dropped.
    expect(getByTestId('caps-lane-skill-project').contains(getByTestId('caps-skill-row-deploy-skill'))).toBe(true)
    const userLane = getByTestId('caps-lane-skill-user')

    const fire = (el: Element, type: string): void => {
      act(() => { el.dispatchEvent(new Event(type, { bubbles: true, cancelable: true })) })
    }
    fire(getByTestId('caps-skill-row-deploy-skill'), 'dragstart')
    fire(userLane, 'dragover')
    fire(userLane, 'drop')
    await flushAsync()

    // A drop never writes: it asks for a dry run and lists what would change.
    expect(moveCalls).toEqual([{
      session_id: 'sess-cap-move', kind: 'skill', name: 'deploy-skill', target: 'user', dry_run: true,
    }])
    const modal = document.querySelector<HTMLElement>('[data-testid="caps-move-modal"]')
    expect(modal?.textContent).toContain('/home/.claude/skills/deploy-skill')
    expect(modal?.textContent).toContain('/repo/.claude/skills/deploy-skill')

    act(() => { document.querySelector<HTMLButtonElement>('[data-testid="caps-move-confirm"]')?.click() })
    await flushAsync()

    expect(moveCalls[1]).toMatchObject({ name: 'deploy-skill', target: 'user', dry_run: false })
    expect(document.querySelector('[data-testid="caps-move-modal"]')).toBeNull()
    expect(getByTestId('caps-lane-skill-user').contains(getByTestId('caps-skill-row-deploy-skill'))).toBe(true)
  })

  it('offers no drop on a lane the item cannot move to', async () => {
    currentSnap = buildSnapshot('sess-cap-nodrop', 'anthropic', 'claude-opus-5-5')
    await act(async () => {
      root.render(<Harness sessionId="sess-cap-nodrop" />)
    })
    await flushAsync()
    act(() => { getByTestId('caps-group-mcp').click() })

    const row = getByTestId('caps-mcp-server-row-github')
    act(() => { row.dispatchEvent(new Event('dragstart', { bubbles: true })) })
    // The project lane is where it already is, so dropping there does nothing.
    const projectLane = getByTestId('caps-lane-mcp-project')
    act(() => { projectLane.dispatchEvent(new Event('drop', { bubbles: true, cancelable: true })) })
    await flushAsync()
    expect(moveCalls).toHaveLength(0)
    expect(document.querySelector('[data-testid="caps-move-modal"]')).toBeNull()
  })

  it('scopes search inside each expanded category instead of a full-width top bar and gives each list its own scroll container', async () => {
    currentSnap = buildSnapshot('sess-cap-search', 'anthropic', 'claude-opus-5-5')
    await act(async () => {
      root.render(<Harness sessionId="sess-cap-search" />)
    })
    await flushAsync()

    // No top-level full-width global search input when groups are collapsed
    expect(container.querySelector('input')).toBeNull()

    const setInput = (input: HTMLInputElement, value: string): void => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set
      setter?.call(input, value)
      input.dispatchEvent(new Event('input', { bubbles: true }))
      input.dispatchEvent(new Event('change', { bubbles: true }))
    }

    // Expand Skill group: has its own search input and scrollable list container
    act(() => { getByTestId('caps-group-skill').click() })
    const skillSearch = container.querySelector<HTMLInputElement>('[data-testid="caps-search-skill"] input')
    expect(skillSearch).not.toBeNull()
    expect(container.querySelector('[data-testid="caps-scroll-skill"]')).not.toBeNull()

    // Filtering inside Skill does not affect Tool group
    act(() => { if (skillSearch) setInput(skillSearch, 'nonexistent-skill') })
    expect(container.querySelector('[data-testid="caps-skill-row-deploy-skill"]')).toBeNull()

    // Expand Tool group: shows all tools independently and has its own search input + scroll container
    act(() => { getByTestId('caps-group-tool').click() })
    expect(container.querySelector('[data-testid="caps-tool-row-WebSearch"]')).not.toBeNull()
    expect(container.querySelector('[data-testid="caps-scroll-tool"]')).not.toBeNull()
    const toolSearch = container.querySelector<HTMLInputElement>('[data-testid="caps-search-tool"] input')
    expect(toolSearch).not.toBeNull()
    act(() => { if (toolSearch) setInput(toolSearch, 'WebSearch') })
    expect(container.querySelector('[data-testid="caps-tool-row-WebSearch"]')).not.toBeNull()
    expect(container.querySelector('[data-testid="caps-tool-row-ToolInvoke"]')).toBeNull()

    // Expand MCP group: has its own search input and scroll container
    act(() => { getByTestId('caps-group-mcp').click() })
    expect(container.querySelector('[data-testid="caps-search-mcp"] input')).not.toBeNull()
    expect(container.querySelector('[data-testid="caps-scroll-mcp"]')).not.toBeNull()
  })

  it('renders empty state feedback when skill or mcp search yields zero matches', async () => {
    currentSnap = buildSnapshot('sess-cap-empty-search', 'anthropic', 'claude-opus-5-5')
    await act(async () => {
      root.render(<Harness sessionId="sess-cap-empty-search" />)
    })
    await flushAsync()

    const setInput = (input: HTMLInputElement, value: string): void => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set
      setter?.call(input, value)
      input.dispatchEvent(new Event('input', { bubbles: true }))
      input.dispatchEvent(new Event('change', { bubbles: true }))
    }

    // Check Tool group empty state text as baseline reference
    act(() => { getByTestId('caps-group-tool').click() })
    const toolSearch = container.querySelector<HTMLInputElement>('[data-testid="caps-search-tool"] input')
    act(() => { if (toolSearch) setInput(toolSearch, 'no-such-item-xyz') })
    const expectedEmptyText = getByTestId('caps-scroll-tool').textContent?.trim() ?? ''
    expect(expectedEmptyText.length).toBeGreaterThan(0)

    // Skill search with zero matches must render the same empty state instead of blank region
    act(() => { getByTestId('caps-group-skill').click() })
    const skillSearch = container.querySelector<HTMLInputElement>('[data-testid="caps-search-skill"] input')
    act(() => { if (skillSearch) setInput(skillSearch, 'no-such-item-xyz') })
    expect(getByTestId('caps-scroll-skill').textContent?.trim()).toBe(expectedEmptyText)

    // MCP search with zero matches must render the same empty state instead of blank region
    act(() => { getByTestId('caps-group-mcp').click() })
    const mcpSearch = container.querySelector<HTMLInputElement>('[data-testid="caps-search-mcp"] input')
    act(() => { if (mcpSearch) setInput(mcpSearch, 'no-such-item-xyz') })
    expect(getByTestId('caps-scroll-mcp').textContent?.trim()).toBe(expectedEmptyText)
  })
})
