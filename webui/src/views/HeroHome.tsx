import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  IconChevronDownOutline14,
  IconFolderOpenOutline16,
  IconPlusOutline16,
  Menu,
} from '@primitives'
import type { MenuEntry } from '@primitives'
import vendorCss from '@chat-styles/HeroShell.module.css'
import localCss from '../styles/HeroShell.local.module.css'
import { mergeCssModules } from '../styles/mergeCssModules'

const css = mergeCssModules(vendorCss, localCss)
import { DirectoryBrowser } from '@vendor/ui-directory-picker-browse/DirectoryBrowser'
import {
  DIRECTORY_BROWSER_NS,
  directoryBrowserDicts,
} from '../i18n/dictionaries/directoryBrowser'
import {
  buildStaticPermissionModeState,
  normalizePermissionMode,
} from './PermissionModeSelect'
import type { ModelSeatSelection } from '../../vendor/dsh-model-select/ModelSelect'
import {
  createDirectory,
  listDirectory,
  openHeadlessSession,
  selectPermissionMode,
  selectSessionContext,
  submitTurn,
} from '../api/client'
import type { UserContentBlock } from '../api/types'
import { UI_NS, uiDicts } from '../i18n/dictionaries/ui'
import { useTranslate } from '../i18n/useTranslate'
import { useAuth } from '../store/auth'
import { classifyGoalSlashInput, useGoalPlanDock } from '../store/goalPlanDock'
import { useModels } from '../store/models'
import { usePlugins } from '../store/plugins'
import {
  DEFAULT_WORKSPACE_ID,
  DEFAULT_WORKSPACE_LABEL,
  isDefaultWorkspacePath,
  workspaceDisplayTitle,
} from '../store/projects'
import { useSessions } from '../store/sessions'
import { useSettings } from '../store/settings'
import { useWorkspacePrefs } from '../store/workspacePrefs'
import { toast } from '../store/toast'
import { CodeOrbMark } from './brand/CodeOrbMark'
import { InputBar } from './InputBar'
import { stripScheduledSessions } from './scheduledSessions'

const ADD_WORKSPACE_ID = '__add_workspace__'
/** Matches upstream dsh `WorkspacePicker.tsx` (`VISIBLE_WORKSPACE_ROWS = 6`). */
const VISIBLE_WORKSPACE_ROWS = 6
const HERO_MODEL_STORAGE_KEY = 'poco.hero.draftModel'

function readSavedHeroModel(): string {
  try {
    return window.localStorage.getItem(HERO_MODEL_STORAGE_KEY) ?? ''
  } catch {
    return ''
  }
}

function writeSavedHeroModel(model: string): void {
  try {
    if (model !== '') window.localStorage.setItem(HERO_MODEL_STORAGE_KEY, model)
  } catch {
    // ignore storage errors in private/restricted modes
  }
}

function basenameOf(path: string): string {
  const trimmed = path.replace(/[\\/]+$/, '')
  if (trimmed === '') return path
  const slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
  return slash >= 0 ? trimmed.slice(slash + 1) : trimmed
}

export interface HeroHomeProps {
  readonly onClientCommand?: ((command: string) => boolean) | undefined
}

/**
 * Default landing hero (vendored dsh HeroShell.module.css): brand mark + title,
 * workspace chip selector backed by the vendored Miller-column DirectoryBrowser
 * (supports browsing host directories and creating new project folders), and
 * centered InputBar. Submitting the first message creates a fresh headless
 * session in the selected workspace and transitions smoothly into the
 * conversation view.
 */
export function HeroHome({ onClientCommand }: HeroHomeProps) {
  const projects = useSessions((state) => state.projects)
  const addedWorkspaces = useWorkspacePrefs((state) => state.addedWorkspaces)
  const activeHeroWorkspace = useWorkspacePrefs((state) => state.activeHeroWorkspace)
  const addWorkspace = useWorkspacePrefs((state) => state.addWorkspace)
  const setActiveHeroWorkspace = useWorkspacePrefs((state) => state.setActiveHeroWorkspace)
  const uiT = useTranslate(UI_NS, uiDicts)
  const dirT = useTranslate(DIRECTORY_BROWSER_NS, directoryBrowserDicts)

  const { regularProjects } = useMemo(
    () => stripScheduledSessions(projects),
    [projects],
  )

  const [menuOpen, setMenuOpen] = useState(false)
  const [workspaceQuery, setWorkspaceQuery] = useState('')
  const [pickerOpen, setPickerOpen] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const token = useAuth((state) => state.token)
  const catalogModels = useModels((state) => state.models)
  const refreshModels = useModels((state) => state.refresh)
  const settingsEffective = useSettings((state) => state.effective)
  const refreshSettings = useSettings((state) => state.refresh)
  const pluginPanels = usePlugins((state) => state.snapshot?.ui_panels ?? [])
  const runningPanelKey = useMemo(
    () => pluginPanels.map((p) => `${p.plugin_id}:${p.status}`).join(','),
    [pluginPanels],
  )
  const [draftModel, setDraftModel] = useState<string>(() => readSavedHeroModel())
  const [draftEffort, setDraftEffort] = useState<string>('auto')
  const [draftPermissionOverride, setDraftPermissionOverride] = useState<string | null>(null)

  useEffect(() => {
    if (token == null) return
    void refreshModels()
    void refreshSettings()
  }, [token, runningPanelKey, refreshModels, refreshSettings])

  const persistedDefaultPermissionMode = useMemo(() => {
    const perms = settingsEffective?.permissions
    const raw = perms != null && typeof perms === 'object' && !Array.isArray(perms)
      ? (perms as Record<string, unknown>).defaultMode
      : undefined
    return normalizePermissionMode(typeof raw === 'string' ? raw : '')
  }, [settingsEffective])

  const effectiveDraftPermissionMode = draftPermissionOverride ?? persistedDefaultPermissionMode

  const effectiveDraftModel = useMemo(() => {
    if (catalogModels.length === 0) return draftModel
    if (draftModel !== '' && catalogModels.some((m) => m.model_name === draftModel)) {
      return draftModel
    }
    return catalogModels[0]?.model_name ?? ''
  }, [draftModel, catalogModels])

  useEffect(() => {
    if (catalogModels.length > 0 && effectiveDraftModel !== '') {
      writeSavedHeroModel(effectiveDraftModel)
    }
  }, [catalogModels.length, effectiveDraftModel])

  const draftModelSelection = useMemo<ModelSeatSelection>(() => ({
    current: effectiveDraftModel,
    models: catalogModels.map((m, idx) => ({
      name: m.model_name,
      label: m.model_name,
      description: m.source_plugin ? `${m.protocol} · ${m.source_plugin}` : m.protocol,
      default: idx === 0,
    })),
    effort: {
      current: draftEffort,
      effective: draftEffort,
      choices: ['auto', 'low', 'medium', 'high', 'max'],
    },
  }), [catalogModels, draftEffort, effectiveDraftModel])

  const draftPermissionState = useMemo(
    () => buildStaticPermissionModeState(effectiveDraftPermissionMode),
    [effectiveDraftPermissionMode],
  )

  const handleDraftSelectModel = useCallback(async (model: string) => {
    setDraftModel(model)
    writeSavedHeroModel(model)
    return null
  }, [])

  const handleDraftSelectEffort = useCallback(async (effort: string) => {
    setDraftEffort(effort)
    return null
  }, [])

  const handleDraftSelectPermission = useCallback(async (mode: string) => {
    setDraftPermissionOverride(mode)
    return null
  }, [])

  const existingDefaultProject = useMemo(
    () => regularProjects.find((p) => isDefaultWorkspacePath(p.project_path)) ?? null,
    [regularProjects],
  )
  const defaultWorkspaceTarget = existingDefaultProject?.project_path ?? DEFAULT_WORKSPACE_ID

  const effectiveWorkspace = activeHeroWorkspace === DEFAULT_WORKSPACE_ID
    ? defaultWorkspaceTarget
    : (activeHeroWorkspace
      ?? addedWorkspaces[0]
      ?? regularProjects[0]?.project_path
      ?? defaultWorkspaceTarget)

  const workspaceLabel = useMemo(() => {
    if (isDefaultWorkspacePath(effectiveWorkspace)) return DEFAULT_WORKSPACE_LABEL
    const matched = regularProjects.find((p) => p.project_path === effectiveWorkspace)
    return workspaceDisplayTitle(matched?.project_name || basenameOf(effectiveWorkspace))
  }, [effectiveWorkspace, regularProjects])

  const workspaceRows = useMemo(() => {
    const seen = new Set<string>()
    const rows: { id: string; label: string; path: string }[] = []

    // Always surface the default workspace first (matches upstream dsh's
    // `default-workspace` so users can start a session outside any project).
    seen.add(defaultWorkspaceTarget)
    rows.push({
      id: defaultWorkspaceTarget,
      label: DEFAULT_WORKSPACE_LABEL,
      path: existingDefaultProject?.project_path ?? '',
    })

    for (const path of addedWorkspaces) {
      if (seen.has(path) || isDefaultWorkspacePath(path)) continue
      seen.add(path)
      const matched = regularProjects.find((p) => p.project_path === path)
      rows.push({
        id: path,
        label: workspaceDisplayTitle(matched?.project_name || basenameOf(path)),
        path,
      })
    }

    for (const project of regularProjects) {
      if (seen.has(project.project_path) || isDefaultWorkspacePath(project.project_path)) continue
      seen.add(project.project_path)
      rows.push({
        id: project.project_path,
        label: workspaceDisplayTitle(project.project_name || basenameOf(project.project_path)),
        path: project.project_path,
      })
    }

    return rows
  }, [regularProjects, addedWorkspaces, defaultWorkspaceTarget, existingDefaultProject])

  const showWorkspaceSearch = workspaceRows.length > 1
  const normalizedQuery = workspaceQuery.trim().toLowerCase()
  const menuItems = useMemo<readonly MenuEntry[]>(() => {
    const filtered = normalizedQuery === ''
      ? workspaceRows
      : workspaceRows.filter((row) =>
        row.label.toLowerCase().includes(normalizedQuery)
        || row.path.toLowerCase().includes(normalizedQuery))
    return filtered.map((row) => ({
      id: row.id,
      label: row.label,
      icon: <IconFolderOpenOutline16 size={14} />,
    }))
  }, [workspaceRows, normalizedQuery])

  const menuFooter = useMemo<readonly MenuEntry[]>(() => ([
    {
      id: ADD_WORKSPACE_ID,
      label: '添加工作区',
      icon: <IconPlusOutline16 size={14} />,
    },
  ]), [])

  const closeMenu = useCallback(() => {
    setMenuOpen(false)
    setWorkspaceQuery('')
  }, [])

  const handleSelectWorkspace = useCallback((id: string) => {
    closeMenu()
    if (id === ADD_WORKSPACE_ID) {
      setPickerOpen(true)
      return
    }
    setActiveHeroWorkspace(id)
  }, [closeMenu, setActiveHeroWorkspace])

  const handlePickedDirectory = useCallback((pickedPath: string) => {
    addWorkspace(pickedPath)
    setPickerOpen(false)
    toast.success(`已选择工作区「${basenameOf(pickedPath)}」`)
  }, [addWorkspace])

  const handleSubmit = useCallback((content: string | readonly UserContentBlock[]) => {
    if (submitting) return
    setSubmitting(true)
    const run = async () => {
      const opened = await openHeadlessSession(null, effectiveWorkspace)
      if (typeof content === 'string') {
        const classifiedGoal = classifyGoalSlashInput(content)
        if (classifiedGoal?.kind === 'set') {
          useGoalPlanDock.getState().setGoal(opened.session_id, classifiedGoal.condition)
        }
      }
      const sessions = useSessions.getState()
      // Refresh the sidebar catalog in the background so switching out of HeroHome
      // and submitting the first turn never stall behind GET /api/sessions.
      void sessions.refresh()
      // selectByUser latches selectedSessionId synchronously before awaiting the
      // empty snapshot, so the UI transitions into the conversation view immediately.
      const preflight: Array<Promise<unknown>> = [
        sessions.selectByUser(opened.session_id),
      ]
      if (effectiveDraftModel !== '') {
        preflight.push(selectSessionContext({ session_id: opened.session_id, model: effectiveDraftModel }))
      }
      if (draftEffort !== '' && draftEffort !== 'auto') {
        preflight.push(selectSessionContext({ session_id: opened.session_id, effort: draftEffort }))
      }
      if (effectiveDraftPermissionMode !== '' && (draftPermissionOverride != null || effectiveDraftPermissionMode !== 'default')) {
        preflight.push(selectPermissionMode({ session_id: opened.session_id, mode: effectiveDraftPermissionMode }))
      }
      await Promise.all(preflight)
      if (effectiveDraftModel !== '') {
        await submitTurn(opened.session_id, content, { model: effectiveDraftModel })
      } else {
        await submitTurn(opened.session_id, content)
      }
    }
    void run()
      .catch((failure: unknown) => {
        console.error('hero session start failed', failure)
        toast.error(failure instanceof Error ? `启动会话失败：${failure.message}` : '启动会话失败')
      })
      .finally(() => {
        setSubmitting(false)
      })
  }, [draftEffort, draftPermissionOverride, effectiveDraftModel, effectiveDraftPermissionMode, effectiveWorkspace, submitting])

  return (
    <div className={css.root} data-testid="hero-home">
      <div className={css.stack}>
        <h1 className={css.headline}>
          <span className={css.fishHitbox}>
            <CodeOrbMark size={32} className={css.fish} />
          </span>
          <span className={css.titleGroup}>
            <span>Pokemon Code</span>
          </span>
        </h1>
        <div className={css.body}>
          <div className={css.workspaceRow}>
            <Menu
              open={menuOpen}
              onClose={closeMenu}
              onSelect={handleSelectWorkspace}
              selectedId={effectiveWorkspace}
              items={menuItems}
              footer={menuFooter}
              portal
              maxVisibleRows={VISIBLE_WORKSPACE_ROWS}
              search={showWorkspaceSearch ? {
                label: '搜索工作区',
                value: workspaceQuery,
                onChange: setWorkspaceQuery,
                emptyMessage: '未找到匹配的工作区',
              } : undefined}
              anchor={(
                <button
                  type="button"
                  className={css.workspace}
                  aria-expanded={menuOpen}
                  aria-label="选择工作区"
                  data-testid="hero-workspace-button"
                  title={isDefaultWorkspacePath(effectiveWorkspace)
                    ? (existingDefaultProject?.project_path ?? DEFAULT_WORKSPACE_LABEL)
                    : effectiveWorkspace}
                  onClick={() => {
                    setMenuOpen((prev) => {
                      if (prev) setWorkspaceQuery('')
                      return !prev
                    })
                  }}
                >
                  <IconFolderOpenOutline16 size={16} className={css.folder} />
                  <span className={css.workspaceLabel}>{workspaceLabel}</span>
                  <IconChevronDownOutline14 size={14} className={css.chevron} />
                </button>
              )}
            />
          </div>
          <InputBar
            hero
            disabled={submitting}
            busy={submitting}
            placeholder={uiT('composer.placeholder')}
            onSubmit={handleSubmit}
            sessionId={null}
            onClientCommand={onClientCommand}
            draftModelSelection={draftModelSelection}
            onDraftSelectModel={handleDraftSelectModel}
            onDraftSelectEffort={handleDraftSelectEffort}
            draftPermissionState={draftPermissionState}
            onDraftSelectPermissionMode={handleDraftSelectPermission}
          />
        </div>
      </div>

      <DirectoryBrowser
        open={pickerOpen}
        listDirectory={listDirectory}
        createDirectory={createDirectory}
        onOpen={handlePickedDirectory}
        onClose={() => { setPickerOpen(false) }}
        busy={false}
        t={dirT}
      />
    </div>
  )
}
