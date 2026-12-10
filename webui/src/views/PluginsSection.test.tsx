import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { PluginsSnapshot } from '../api/types'

const fetchMock = vi.fn()
const addMktMock = vi.fn()
const installMock = vi.fn()
const toggleMock = vi.fn()
const saveOptionsMock = vi.fn()

const SAMPLE_SNAPSHOT: PluginsSnapshot = {
  supported: true,
  summary: { command_count: 3, agent_count: 1, skill_count: 1, mcp_count: 0, error_count: 0 },
  installed: [
    {
      plugin_id: 'opencli-browser@poco-plugins',
      name: 'opencli-browser',
      marketplace: 'poco-plugins',
      enabled: true,
      description: 'Non-intrusive CDP Browser Use',
      version: '0.1.0',
      author: 'aconeshana',
      homepage: 'https://github.com/aconeshana/poco-plugins',
      repository: 'https://github.com/aconeshana/poco-plugins',
      installations: [{ scope: 'user', project_path: '', install_path: '/tmp/cache', version: '0.1.0' }],
      user_config: {
        default_session: {
          type: 'string',
          title: 'Default Browser Session',
          description: 'Default OpenCLI session name',
          required: false,
          sensitive: false,
          default: 'poco',
        },
      },
      options: { default_session: 'poco' },
    },
  ],
  marketplaces: [
    {
      name: 'poco-plugins',
      source: 'aconeshana/poco-plugins',
      install_location: '/tmp/marketplaces/poco-plugins',
      last_updated: '2026-11-26T00:00:00Z',
      auto_update: false,
      plugins: [
        {
          name: 'opencli-browser',
          plugin_id: 'opencli-browser@poco-plugins',
          marketplace: 'poco-plugins',
          description: 'Non-intrusive CDP Browser Use',
          version: '0.1.0',
          author: 'aconeshana',
          category: 'browser-automation',
          homepage: '',
          repository: '',
          tags: ['browser', 'cdp'],
        },
        {
          name: 'extra-helper',
          plugin_id: 'extra-helper@poco-plugins',
          marketplace: 'poco-plugins',
          description: 'Extra helper plugin',
          version: '0.2.0',
          author: 'aconeshana',
          category: 'productivity',
          homepage: '',
          repository: '',
          tags: [],
        },
      ],
    },
  ],
  errors: [],
}

vi.mock('../api/client', async () => {
  const actual = await vi.importActual<typeof import('../api/client')>('../api/client')
  return {
    ...actual,
    fetchPluginsSnapshot: () => fetchMock(),
    addPluginMarketplace: (source: string) => addMktMock(source),
    installMarketplacePlugin: (input: unknown) => installMock(input),
    toggleInstalledPlugin: (input: unknown) => toggleMock(input),
    saveInstalledPluginOptions: (input: unknown) => saveOptionsMock(input),
  }
})

vi.mock('../store/commands', () => ({
  useComposerCommands: { getState: () => ({ refresh: vi.fn() }) },
}))

vi.mock('../store/settings', () => ({
  useSettings: { getState: () => ({ refresh: vi.fn() }) },
}))

import { PluginsSection } from './PluginsSection'

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  ;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  fetchMock.mockResolvedValue(SAMPLE_SNAPSHOT)
  addMktMock.mockResolvedValue(SAMPLE_SNAPSHOT)
  installMock.mockResolvedValue(SAMPLE_SNAPSHOT)
  toggleMock.mockResolvedValue(SAMPLE_SNAPSHOT)
  saveOptionsMock.mockResolvedValue(SAMPLE_SNAPSHOT)
})

afterEach(() => {
  act(() => { root.unmount() })
  container.remove()
  vi.clearAllMocks()
})

async function flushPromises(): Promise<void> {
  await act(async () => {
    await new Promise((resolve) => { setTimeout(resolve, 0) })
  })
}

function setInputValue(input: HTMLInputElement, value: string): void {
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set
  setter?.call(input, value)
  input.dispatchEvent(new Event('input', { bubbles: true }))
  input.dispatchEvent(new Event('change', { bubbles: true }))
}

describe('PluginsSection', () => {
  it('renders runtime summary, installs catalog plugin, edits options, and adds marketplace', async () => {
    await act(async () => {
      root.render(<PluginsSection />)
    })
    await flushPromises()

    expect(container.textContent).toContain('已加载 1 个技能 · 3 个斜杠命令 · 1 个子代理')
    expect(container.textContent).toContain('opencli-browser')
    expect(container.textContent).toContain('已安装')

    // Click Install on extra-helper
    const buttons = Array.from(container.querySelectorAll('button'))
    const installBtn = buttons.find((b) => b.textContent?.trim() === '安装')
    expect(installBtn).toBeDefined()
    await act(async () => {
      installBtn?.click()
    })
    await flushPromises()
    expect(installMock).toHaveBeenCalledWith({
      pluginName: 'extra-helper',
      marketplaceName: 'poco-plugins',
      scope: 'user',
    })

    // Open options editor and save
    const optionsBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.trim() === '选项')
    expect(optionsBtn).toBeDefined()
    await act(async () => {
      optionsBtn?.click()
    })
    const sessionInput = container.querySelector('input[aria-label="Default Browser Session"]') as HTMLInputElement | null
    expect(sessionInput).not.toBeNull()
    await act(async () => {
      if (sessionInput) setInputValue(sessionInput, 'work-tab')
    })
    const saveBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.trim() === '保存配置')
    await act(async () => {
      saveBtn?.click()
    })
    await flushPromises()
    expect(saveOptionsMock).toHaveBeenCalledWith({
      pluginId: 'opencli-browser@poco-plugins',
      values: { default_session: 'work-tab' },
    })

    // Add marketplace
    const mktInput = container.querySelector('input[aria-label="plugin marketplace source"]') as HTMLInputElement | null
    expect(mktInput).not.toBeNull()
    await act(async () => {
      if (mktInput) setInputValue(mktInput, 'aconeshana/poco-plugins')
    })
    const addMktBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.trim() === '添加市场')
    await act(async () => {
      addMktBtn?.click()
    })
    await flushPromises()
    expect(addMktMock).toHaveBeenCalledWith('aconeshana/poco-plugins')
  })

  it('groups catalog into collapsible marketplace shelves, collapses large marketplaces by default, supports search, and keeps installed pill nowrap', async () => {
    const largePlugins = Array.from({ length: 8 }, (_, idx) => ({
      name: `official-plugin-${idx + 1}`,
      plugin_id: `official-plugin-${idx + 1}@claude-plugins-official`,
      marketplace: 'claude-plugins-official',
      description: `Official plugin description number ${idx + 1}`,
      version: '1.0.0',
      author: 'anthropic',
      category: idx === 3 ? 'testing' : 'development',
      homepage: '',
      repository: '',
      tags: idx === 3 ? ['qa-special'] : ['dev'],
    }))
    fetchMock.mockResolvedValue({
      ...SAMPLE_SNAPSHOT,
      marketplaces: [
        ...SAMPLE_SNAPSHOT.marketplaces,
        {
          name: 'claude-plugins-official',
          source: 'anthropics/claude-plugins-official',
          install_location: '/tmp/marketplaces/claude-plugins-official',
          last_updated: '2026-11-26T00:00:00Z',
          auto_update: true,
          plugins: largePlugins,
        },
      ],
    })

    await act(async () => {
      root.render(<PluginsSection />)
    })
    await flushPromises()

    // Small marketplace (<= 5 plugins) is expanded by default; large marketplace (> 5) is collapsed by default
    const pocoToggle = container.querySelector('button[aria-controls="shelf-poco-plugins"]') as HTMLButtonElement | null
    const officialToggle = container.querySelector('button[aria-controls="shelf-claude-plugins-official"]') as HTMLButtonElement | null
    expect(pocoToggle).not.toBeNull()
    expect(officialToggle).not.toBeNull()
    expect(pocoToggle?.getAttribute('aria-expanded')).toBe('true')
    expect(officialToggle?.getAttribute('aria-expanded')).toBe('false')
    expect(container.textContent).toContain('extra-helper')
    expect(container.textContent).not.toContain('official-plugin-1')

    // Installed status pill in catalog must have nowrap class so it never wraps vertically
    const installedPill = Array.from(container.querySelectorAll('span')).find(
      (el) => el.textContent?.trim() === '已安装',
    ) ?? null
    expect(installedPill).not.toBeNull()
    expect(installedPill?.className).toMatch(/statusPill/)

    // Expanding large marketplace reveals its plugins
    await act(async () => {
      officialToggle?.click()
    })
    expect(officialToggle?.getAttribute('aria-expanded')).toBe('true')
    expect(container.textContent).toContain('official-plugin-1')

    // Collapsing it hides its plugins again
    await act(async () => {
      officialToggle?.click()
    })
    expect(officialToggle?.getAttribute('aria-expanded')).toBe('false')
    expect(container.textContent).not.toContain('official-plugin-1')

    // Searching auto-expands matching shelf and filters non-matching shelves out
    const searchInput = container.querySelector('input[aria-label="search marketplace plugins"]') as HTMLInputElement | null
    expect(searchInput).not.toBeNull()
    await act(async () => {
      if (searchInput) setInputValue(searchInput, 'qa-special')
    })
    expect(container.textContent).toContain('official-plugin-4')
    expect(container.textContent).not.toContain('official-plugin-1')
    expect(container.textContent).not.toContain('extra-helper')
  })

  it('does not corrupt shelf collapse state when clicking a shelf header during search', async () => {
    await act(async () => {
      root.render(<PluginsSection />)
    })
    await flushPromises()

    const pocoToggleBefore = container.querySelector('button[aria-controls="shelf-poco-plugins"]') as HTMLButtonElement | null
    expect(pocoToggleBefore?.getAttribute('aria-expanded')).toBe('true')

    const searchInput = container.querySelector('input[aria-label="search marketplace plugins"]') as HTMLInputElement | null
    expect(searchInput).not.toBeNull()
    await act(async () => {
      if (searchInput) setInputValue(searchInput, 'extra')
    })

    const pocoToggleDuringSearch = container.querySelector('button[aria-controls="shelf-poco-plugins"]') as HTMLButtonElement | null
    expect(pocoToggleDuringSearch?.getAttribute('aria-expanded')).toBe('true')
    await act(async () => {
      pocoToggleDuringSearch?.click()
    })

    // Clearing search must preserve the pre-search expanded state instead of unexpectedly collapsing.
    await act(async () => {
      if (searchInput) setInputValue(searchInput, '')
    })
    const pocoToggleAfter = container.querySelector('button[aria-controls="shelf-poco-plugins"]') as HTMLButtonElement | null
    expect(pocoToggleAfter?.getAttribute('aria-expanded')).toBe('true')
    expect(container.textContent).toContain('extra-helper')
  })
})
