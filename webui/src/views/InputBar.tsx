import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { LexicalComposer } from '@lexical/react/LexicalComposer'
import { PlainTextPlugin } from '@lexical/react/LexicalPlainTextPlugin'
import { ContentEditable } from '@lexical/react/LexicalContentEditable'
import { ClearEditorPlugin } from '@lexical/react/LexicalClearEditorPlugin'
import { HistoryPlugin } from '@lexical/react/LexicalHistoryPlugin'
import { useLexicalComposerContext } from '@lexical/react/LexicalComposerContext'
import {
  $createParagraphNode,
  $createTextNode,
  $getRoot,
  CLEAR_EDITOR_COMMAND,
  COMMAND_PRIORITY_CRITICAL,
  KEY_ENTER_COMMAND,
  type EditorState,
  type LexicalEditor,
} from 'lexical'
import {
  IconEditOutline16,
  IconPlusOutline16,
  IconQueueOutline14,
  IconSendOutline14,
  IconSendOutline16,
  IconStopFill16,
  IconTrashOutline16,
} from '@primitives'
import type { FileCandidate, UserContentBlock } from '../api/types'
import {
  AttachmentError,
  buildContentBlocks,
  filesFromTransfer,
  hasSubmittableContent,
  readAttachment,
  type DraftAttachment,
} from '../attachments/attachments'
import { AttachmentStrip } from './AttachmentStrip'
import {
  extractQueuedPreview,
  mergeQueuedContents,
  type QueuedItem,
} from './composerQueue'
import queueCss from './QueueDock.module.css'
import { useEnterBehavior } from '../store/enterBehavior'
import { AtTriggerPlugin } from './AtTriggerPlugin'
import {
  buildMultiSourceAtCandidates,
  formatAgentMention,
  formatMention,
  formatSessionMention,
  type AtAgentCandidateInput,
  type AtSessionCandidateInput,
  type AtToken,
} from './atReference'
import { useSessionAgents } from '../store/contextTimeline'
import { SlashTriggerPlugin } from './SlashTriggerPlugin'
import {
  activeCommandHint,
  applySlashPick,
  atBreadcrumbSegments,
  plusMenuCandidates,
  slashMenuCandidates,
  type SlashToken,
} from './slashCommand'
import { useComposerCommands } from '../store/commands'
import { useComposerDrafts } from '../store/composerDrafts'
import { useQueuedMessages } from '../store/queuedMessages'
import { useFileSuggestions } from '../store/fileSuggestions'
import { ComposerMenu } from '../../vendor/dsh-composer-menu/ComposerMenu'
import { menuReduce, MENU_CLOSED, type MenuCandidate, type MenuState } from '../../vendor/dsh-composer-menu/menuCore'
import { ModelSelect, type ModelSeatSelection } from '../../vendor/dsh-model-select/ModelSelect'
import { ContextMeter } from '../../vendor/dsh-context-meter/ContextMeter'
import { StatsPills } from '../../vendor/dsh-stats-pills/StatsPills'
import { PermissionModeSelect } from './PermissionModeSelect'
import { useSessionContext } from '../store/sessionContext'
import { usePermissionMode } from '../store/permissionMode'
import { useModels } from '../store/models'
import { usePlugins } from '../store/plugins'
import { isInteractive as sessionIsInteractive, useSessions } from '../store/sessions'
import { useTranslate } from '../i18n/useTranslate'
import { STATS_NS, statsDicts } from '../i18n/dictionaries/stats'
import { UI_NS, uiDicts } from '../i18n/dictionaries/ui'
import vendorCss from '@chat-styles/InputBar.module.css'
import localCss from '../styles/InputBar.local.module.css'
import { mergeCssModules } from '../styles/mergeCssModules'

const css = mergeCssModules(vendorCss, localCss)

/**
 * Composer over the vendored dsh InputBar card (22px radius, input-major
 * fill, soft elevation), built on Lexical plain-text editing: paragraphs are
 * <p> blocks exactly as the vendored .input CSS expects, Enter submits,
 * Shift+Enter breaks a line, and IME composition is protected on the keydown
 * edge. The send control reuses the vendored .primary circle (34px,
 * info-fill blue, white glyph) matching figma 34:10465.
 */
/**
 * The composer's primary control is a two-form button: Stop while a turn is
 * running, Send otherwise. Stop wins only on an empty composer, so a
 * queued/steered click over an actionable draft always reaches submit. The
 * rule is the local projection of upstream ui-conversation's `primaryStops`
 * (skeleton/InputBar.tsx); exported so the decision is testable without
 * mounting the Lexical composer.
 *
 * @param input the composer's live state
 * @return true when the primary control should render as Stop
 */
export function resolvesToStop(input: {
  busy: boolean
  stopAvailable: boolean
  hasContent: boolean
}): boolean {
  return input.busy && input.stopAvailable && !input.hasContent
}

export function InputBar({
  disabled, busy, placeholder, onSubmit, onStop, sessionId, onClientCommand, hero,
  draftModelSelection, onDraftSelectModel, onDraftSelectEffort, draftPermissionState, onDraftSelectPermissionMode,
}: {
  disabled: boolean
  busy: boolean
  placeholder: string
  onSubmit: (
    content: string | readonly UserContentBlock[],
    options?: { readonly steer?: boolean; readonly fromQueue?: boolean },
  ) => void | Promise<void>
  /**
   * Stops the running turn. Absent on surfaces that expose no cancellation —
   * the primary control then never renders its stop form.
   */
  onStop?: () => void
  /** The conversation this composer addresses; the model seat and meter follow it. */
  sessionId?: string | null
  /**
   * Client-side slash commands (dsh-context's `/context` registers on the
   * harness slash source and never reaches the model): the trimmed draft
   * is offered here first; `true` = handled, the draft clears, no turn.
   */
  onClientCommand?: ((command: string) => boolean) | undefined
  /** Centered hero landing surface: applies vendored `InputBar.module.css` `.hero` padding. */
  hero?: boolean | undefined
  /** Pre-session model catalogue for the hero composer before a session is opened. */
  draftModelSelection?: ModelSeatSelection | null | undefined
  onDraftSelectModel?: ((model: string) => Promise<string | null>) | undefined
  onDraftSelectEffort?: ((effort: string) => Promise<string | null>) | undefined
  /** Pre-session permission mode state for the hero composer before a session is opened. */
  draftPermissionState?: Parameters<typeof PermissionModeSelect>[0]['state'] | undefined
  onDraftSelectPermissionMode?: ((mode: string) => Promise<string | null>) | undefined
}) {
  const [attachments, setAttachments] = useState<readonly DraftAttachment[]>(() =>
    useComposerDrafts.getState().getDraft(sessionId).attachments,
  )
  const [attachmentError, setAttachmentError] = useState<string | null>(null)
  const [draftText, setDraftText] = useState(() =>
    useComposerDrafts.getState().getDraft(sessionId).text,
  )
  const draftTextRef = useRef(draftText)
  draftTextRef.current = draftText
  const attachmentsRef = useRef(attachments)
  attachmentsRef.current = attachments
  const activeSessionRef = useRef(sessionId)
  const isSwitchingSessionRef = useRef(false)
  // Parked submissions live in `useQueuedMessages` (backed by localStorage) so
  // background sessions auto-flush as soon as their turn completes. When no
  // `sessionId` is addressed (e.g. a sub-agent composer), fall back to local state.
  const storeQueuedItems = useQueuedMessages((state) =>
    sessionId != null ? state.itemsBySession[sessionId] : undefined,
  )
  const [localQueuedItems, setLocalQueuedItems] = useState<readonly QueuedItem[]>([])
  const queuedItems = sessionId != null ? (storeQueuedItems ?? []) : localQueuedItems
  // "+" and typed "/" menu: the vendored reducer state over the /api/commands
  // catalogue. Both entry points share one menu shell (`menuMode` distinguishes
  // the "+" button's Add+Commands pick list from a typed `/` fuzzy-ranked list).
  const [menu, setMenu] = useState<MenuState>(MENU_CLOSED)
  const [menuMode, setMenuMode] = useState<'plus' | 'slash' | null>(null)
  const [slashToken, setSlashToken] = useState<SlashToken | null>(null)
  // The `@`-reference menu is a second, independent menu over the same
  // vendored shell and reducer: it owns a files-only group, opens on a typed
  // `@` token under the caret (AtTriggerPlugin) and closes when that token
  // goes away. The two menus never show together — a `@` pick consumes the
  // key before the command menu sees it, and opening one closes the other.
  const [atToken, setAtToken] = useState<AtToken | null>(null)
  const [fileMenu, setFileMenu] = useState<MenuState>(MENU_CLOSED)
  const sessionContextSelection = useSessionContext((state) => state.selection)
  const sessionContextUsage = useSessionContext((state) => state.usage)
  const sessionContextMetrics = useSessionContext((state) => state.metrics)
  const refreshSessionContext = useSessionContext((state) => state.refresh)
  const selectModel = useSessionContext((state) => state.selectModel)
  const selectEffort = useSessionContext((state) => state.selectEffort)
  const permissionMode = usePermissionMode((state) => state.state)
  const refreshPermissionMode = usePermissionMode((state) => state.refresh)
  const selectPermissionMode = usePermissionMode((state) => state.select)
  // The catalog is the only place that knows whether this session still has a
  // process behind it. Select the array itself, not a derived boolean: a
  // derived value would hand back a fresh `true`/`false` primitive on every
  // store write — which zustand treats as a change — and re-render the
  // composer on each refresh.
  const catalogProjects = useSessions((state) => state.projects)
  const interactive = sessionIsInteractive(catalogProjects, sessionId)
  // The stat pills' locale seat (upstream ui-chat's own 'chat' namespace).
  const statsT = useTranslate(STATS_NS, statsDicts)
  const uiT = useTranslate(UI_NS, uiDicts)
  const editorRef = useRef<LexicalEditor | null>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const enterBehavior = useEnterBehavior((state) => state.behavior)
  const composerCommands = useComposerCommands((state) => state.commands)
  const commandsLoaded = useComposerCommands((state) => state.loaded)
  const commandsFailed = useComposerCommands((state) => state.failed)
  const refreshCommands = useComposerCommands((state) => state.refresh)
  const wasSlashActiveRef = useRef(false)
  const fileFiles = useFileSuggestions((state) => state.files)
  const filePending = useFileSuggestions((state) => state.pending)
  const fileQuery = useFileSuggestions((state) => state.query)
  const searchFiles = useFileSuggestions((state) => state.search)
  const resetFiles = useFileSuggestions((state) => state.reset)
  const wasBusyRef = useRef(busy)
  const busyRef = useRef(busy)
  busyRef.current = busy
  // The session the current queue state was read for: a queue row parked
  // under another session must never flush through this composer.
  const queuedSessionRef = useRef(sessionId)

  // A session switch (or mount) isolates both unsent drafts and queued rows
  // onto the addressed session: unsent text/attachments never bleed across
  // sessions, and each session restores its own draft when revisited.
  useEffect(() => {
    activeSessionRef.current = sessionId
    const saved = useComposerDrafts.getState().getDraft(sessionId)
    draftTextRef.current = saved.text
    attachmentsRef.current = saved.attachments
    setDraftText(saved.text)
    setAttachments(saved.attachments)
    setAttachmentError(null)
    setMenuMode(null)
    setMenu(MENU_CLOSED)
    setSlashToken(null)
    setAtToken(null)
    setFileMenu(MENU_CLOSED)

    isSwitchingSessionRef.current = true
    const editor = editorRef.current
    if (editor != null) {
      let hadMutation = false
      editor.update(() => {
        const root = $getRoot()
        if (root.getChildrenSize() > 0) {
          root.clear()
          hadMutation = true
        }
        if (saved.text !== '') {
          hadMutation = true
          for (const line of saved.text.split('\n')) {
            const p = $createParagraphNode()
            if (line !== '') p.append($createTextNode(line))
            root.append(p)
          }
        }
      }, {
        onUpdate: () => {
          isSwitchingSessionRef.current = false
        },
      })
      if (!hadMutation) {
        isSwitchingSessionRef.current = false
      } else {
        queueMicrotask(() => {
          isSwitchingSessionRef.current = false
        })
      }
    } else {
      isSwitchingSessionRef.current = false
    }

    queuedSessionRef.current = sessionId
    wasBusyRef.current = busy
    if (sessionId != null) {
      useQueuedMessages.getState().hydrate(sessionId)
    }
  }, [sessionId]) // busy is the edge baseline, read once per re-base

  // Auto-flush parked queued messages once the addressed session is idle
  // (covers both live busy→idle transitions and returning to a session whose
  // turn completed while away). Respects explicit user cancellation pause.
  useEffect(() => {
    if (sessionId != null) {
      if (!busy && queuedItems.length > 0 && queuedSessionRef.current === sessionId) {
        void useQueuedMessages.getState().flush(sessionId, onSubmit, {
          respectCancelPause: true,
          isBusy: () => busyRef.current,
        })
      }
    } else if (wasBusyRef.current && !busy && localQueuedItems.length > 0) {
      const merged = mergeQueuedContents(localQueuedItems.map((item) => item.content))
      setLocalQueuedItems([])
      void Promise.resolve(onSubmit(merged, { fromQueue: true }))
    }
    wasBusyRef.current = busy
  }, [busy, queuedItems, localQueuedItems, onSubmit, sessionId])

  // Model seat + context meter: refreshed on mount, on every conversation
  // switch (the addressed session moves), after every settled turn (the
  // finalized usage anchor moves then), after each selection change (the
  // store already refreshes itself there), and when a host attaches (a
  // host-less session answers null for both until then).
  useEffect(() => {
    void refreshSessionContext(sessionId)
  }, [refreshSessionContext, busy, sessionId, interactive])

  // Permission-mode chip: same refresh cadence as the model seat above —
  // mount, conversation switch, host attach, and every settled turn (a hook or
  // /permission command mid-turn can move the mode without a chip-driven
  // refresh).
  useEffect(() => {
    void refreshPermissionMode(sessionId)
  }, [refreshPermissionMode, busy, sessionId, interactive])

  const addFiles = (files: readonly File[]): void => {
    if (files.length === 0) return
    const targetSessionId = activeSessionRef.current
    const totalBytes = attachmentsRef.current.reduce((sum, a) => sum + a.bytes, 0)
    void (async () => {
      const added: DraftAttachment[] = []
      let runningBytes = totalBytes
      try {
        for (const file of files) {
          const draft = await readAttachment(file, runningBytes)
          added.push(draft)
          runningBytes += draft.bytes
        }
        if (activeSessionRef.current !== targetSessionId) {
          const saved = useComposerDrafts.getState().getDraft(targetSessionId)
          useComposerDrafts.getState().setDraft(
            targetSessionId,
            saved.text,
            [...saved.attachments, ...added],
          )
          return
        }
        setAttachments((current) => {
          const next = [...current, ...added]
          attachmentsRef.current = next
          useComposerDrafts.getState().setDraft(targetSessionId, draftTextRef.current, next)
          return next
        })
        setAttachmentError(null)
      } catch (failure) {
        // Validation failures surface as a notice; earlier files stay added.
        releasePreviews(added)
        if (activeSessionRef.current === targetSessionId) {
          setAttachmentError(failure instanceof AttachmentError
            ? failure.message
            : '附件读取失败')
        }
      }
    })()
  }

  const removeAttachment = (id: number): void => {
    setAttachments((current) => {
      const next = current.filter((a) => a.id !== id)
      attachmentsRef.current = next
      useComposerDrafts.getState().setDraft(activeSessionRef.current, draftTextRef.current, next)
      return next
    })
  }

  // --- "+" and "/" menu (vendored dsh ComposerMenu over /api/commands) ---

  const closeMenu = useCallback((): void => {
    setMenuMode(null)
    setMenu((current) => menuReduce(current, { type: 'close' }))
  }, [])

  // A disabled composer (no session selected) closes the menu; its trigger
  // button is disabled anyway, but an open menu must not outlive the state
  // that opened it.
  useEffect(() => {
    if (disabled) closeMenu()
  }, [disabled, closeMenu])

  /** Seeds/refines the single 'command' group in the vendored reducer. */
  const hitCommandMenu = useCallback((): void => {
    setMenu((current) => {
      const hit = menuReduce(current, { type: 'hit' })
      if (hit.groups.some((group) => group.source === 'command')) return hit
      return {
        ...hit,
        groups: [...hit.groups, { source: 'command', status: 'pending' as const, items: [] }],
      }
    })
  }, [])

  /** Opens the "+" menu: seeds the pending group, then refreshes the catalogue. */
  const openMenu = useCallback((): void => {
    if (disabled) return
    setFileMenu((current) => menuReduce(current, { type: 'close' }))
    setMenuMode('plus')
    hitCommandMenu()
    void refreshCommands()
  }, [disabled, hitCommandMenu, refreshCommands])

  /**
   * The SlashTriggerPlugin reports the active `/` token on every editor update.
   * Entering a `/` token opens/refines the command menu and refreshes the
   * catalogue once per `/` session (subsequent keystrokes rank client-side via
   * vendored `rankByName` with zero network latency). Leaving the token closes
   * a slash-opened menu without disturbing a "+"-opened menu.
   */
  useEffect(() => {
    if (slashToken == null) {
      wasSlashActiveRef.current = false
      setMenuMode((current) => {
        if (current !== 'slash') return current
        setMenu((m) => menuReduce(m, { type: 'close' }))
        return null
      })
      return
    }
    if (disabled) return
    setFileMenu((current) => menuReduce(current, { type: 'close' }))
    setMenuMode('slash')
    hitCommandMenu()
    if (!wasSlashActiveRef.current) {
      wasSlashActiveRef.current = true
      void refreshCommands()
    }
  }, [slashToken, disabled, hitCommandMenu, refreshCommands])

  // Settle the command menu whenever the catalogue loads/updates or the typed
  // `/` query refines. Empty ranked results auto-close the menu via reducer.
  useEffect(() => {
    if (menuMode == null) return
    if (commandsFailed && !commandsLoaded) {
      setMenu((current) => menuReduce(current, {
        type: 'source-failed',
        generation: current.generation,
        source: 'command',
      }))
      setMenuMode(null)
      return
    }
    if (!commandsLoaded) return
    const items = menuMode === 'plus'
      ? plusMenuCandidates(composerCommands)
      : slashMenuCandidates(composerCommands, slashToken?.query ?? '')
    setMenu((current) => menuReduce(current, {
      type: 'source-settled',
      generation: current.generation,
      source: 'command',
      items,
    }))
  }, [menuMode, composerCommands, commandsLoaded, commandsFailed, slashToken])

  /**
   * A menu pick: the File row opens the picker; a command row replaces the
   * active `/` token when triggered by typing `/` (or inserts "/name " at the
   * draft head when opened from the "+" button).
   */
  const pickMenuItem = useCallback((source: string, index: number): void => {
    const group = menu.groups.find((g) => g.source === source)
    const item = group?.status === 'ready' ? group.items[index] : undefined
    if (item === undefined) return // pending rows are fenced off picks
    if (item.value === 'file') {
      closeMenu()
      fileInputRef.current?.click()
      return
    }
    if (item.value === 'command') {
      const activeToken = menuMode === 'slash' ? slashToken : null
      closeMenu()
      if (activeToken != null) {
        const editor = editorRef.current
        if (editor == null) return
        editor.update(() => {
          const root = $getRoot()
          const { text: merged, caret } = applySlashPick(root.getTextContent(), activeToken, item.name)
          root.clear()
          const node = $createTextNode(merged)
          root.append($createParagraphNode().append(node))
          node.select(caret, caret)
        })
        return
      }
      insertAtDraftHead(`/${item.name} `)
    }
  }, [menu.groups, menuMode, slashToken, closeMenu])

  // --- "@" reference menu (typed trigger over GET /api/file-suggestions) ---

  /**
   * The AtTriggerPlugin reports the active token on every editor update (a
   * keystroke *and* a caret move). A token opens/refines the file menu and
   * fetches its candidates; a null token closes it. Re-opening the same
   * token+query must not re-issue the fetch, so the effect keys on both.
   */
  const { agents: sessionAgents } = useSessionAgents(sessionId ?? null)

  const atSessionInputs = useMemo<readonly AtSessionCandidateInput[]>(() => {
    const out: AtSessionCandidateInput[] = []
    for (const proj of catalogProjects) {
      for (const s of proj.sessions) {
        if (s.id === sessionId) continue
        out.push({
          id: s.id,
          title: s.custom_title || s.summary || s.first_prompt || s.id.slice(0, 8),
          projectName: proj.project_name || proj.project_path.split('/').filter(Boolean).at(-1),
        })
      }
    }
    return out
  }, [catalogProjects, sessionId])

  const atAgentInputs = useMemo<readonly AtAgentCandidateInput[]>(() => {
    if (sessionAgents == null) return []
    return sessionAgents.map((a) => ({
      id: a.agentId ?? a.id,
      label: a.description || a.type || (a.agentId ?? a.id),
      description: a.type ?? '子智能体',
      type: a.type,
    }))
  }, [sessionAgents])

  const multiAt = useMemo(
    () => buildMultiSourceAtCandidates(atToken?.query ?? '', {
      files: fileFiles,
      sessions: atSessionInputs,
      agents: atAgentInputs,
    }),
    [atToken?.query, fileFiles, atSessionInputs, atAgentInputs],
  )

  useEffect(() => {
    if (atToken == null) {
      setFileMenu((current) => menuReduce(current, { type: 'close' }))
      return
    }
    closeMenu()
    const lowerQ = atToken.query.trim().toLowerCase()
    const skipFileFetch = lowerQ.startsWith('session:') || lowerQ.startsWith('agent:')
    setFileMenu((current) => {
      const hit = menuReduce(current, { type: 'hit' })
      const ensureGroup = (groups: typeof hit.groups, source: string, status: 'pending' | 'ready') =>
        groups.some((g) => g.source === source) ? groups : [...groups, { source, status, items: [] }]
      let groups = ensureGroup(hit.groups, 'file', skipFileFetch ? 'ready' : 'pending')
      groups = ensureGroup(groups, 'session', 'ready')
      groups = ensureGroup(groups, 'agent', 'ready')
      return { ...hit, groups }
    })
    if (!skipFileFetch) {
      void searchFiles(atToken.query)
    }
  }, [atToken, searchFiles, closeMenu])

  useEffect(() => {
    if (atToken == null) return
    const lowerQ = atToken.query.trim().toLowerCase()
    const skipFileFetch = lowerQ.startsWith('session:') || lowerQ.startsWith('agent:')
    setFileMenu((current) => {
      let next = menuReduce(current, {
        type: 'source-settled',
        generation: current.generation,
        source: 'session',
        items: multiAt.sessions.map((s) => ({
          name: s.title,
          alias: `session:${s.id.slice(0, 8)}`,
          description: s.projectName ?? '历史会话',
          value: 'session',
        })),
      })
      next = menuReduce(next, {
        type: 'source-settled',
        generation: next.generation,
        source: 'agent',
        items: multiAt.agents.map((a) => ({
          name: a.label,
          alias: `agent:${a.id}`,
          description: a.description ?? '智能体',
          value: 'agent',
        })),
      })
      if (skipFileFetch || (!filePending && fileQuery === atToken.query)) {
        next = menuReduce(next, {
          type: 'source-settled',
          generation: next.generation,
          source: 'file',
          items: fileCandidates(multiAt.files),
        })
      }
      return next
    })
  }, [multiAt, filePending, fileQuery, atToken])

  const pickAtCandidate = useCallback((source: string, index: number, action: 'settle' | 'drill'): void => {
    if (atToken == null) return
    let mention: string | null = null
    let drilling = false
    if (source === 'file') {
      const candidate = multiAt.files[index]
      if (candidate === undefined) return
      mention = formatMention(candidate.path)
      drilling = action === 'drill' && candidate.directory
    } else if (source === 'session') {
      const candidate = multiAt.sessions[index]
      if (candidate === undefined) return
      mention = formatSessionMention(candidate.id)
    } else if (source === 'agent') {
      const candidate = multiAt.agents[index]
      if (candidate === undefined) return
      mention = formatAgentMention(candidate.id)
    }
    if (mention === null) return
    const editor = editorRef.current
    if (editor == null) return
    const inserted = drilling ? mention : mention + ' '
    editor.update(() => {
      const root = $getRoot()
      const text = root.getTextContent()
      const merged = text.slice(0, atToken.start) + inserted + text.slice(atToken.end)
      root.clear()
      const node = $createTextNode(merged)
      root.append($createParagraphNode().append(node))
      const caret = atToken.start + inserted.length
      node.select(caret, caret)
    })
    if (drilling) return
    setFileMenu((current) => menuReduce(current, { type: 'close' }))
    resetFiles()
    setAtToken(null)
  }, [multiAt, atToken, resetFiles])

  const hoverFile = useCallback((source: string, index: number): void => {
    setFileMenu((current) => menuReduce(current, { type: 'hover', source, index }))
  }, [])

  /** Jump back up to a parent directory prefix from the `@` menu breadcrumb. */
  const navigateAtDirectory = useCallback((prefix: string): void => {
    if (atToken == null) return
    const editor = editorRef.current
    if (editor == null) return
    const inserted = formatMention(prefix)
    editor.update(() => {
      const root = $getRoot()
      const text = root.getTextContent()
      const merged = text.slice(0, atToken.start) + inserted + text.slice(atToken.end)
      root.clear()
      const node = $createTextNode(merged)
      root.append($createParagraphNode().append(node))
      const caret = atToken.start + inserted.length
      node.select(caret, caret)
    })
  }, [atToken])

  /**
   * The file menu's keyboard share. Runs before the "+" menu's handler (the
   * two are exclusive in practice — the file menu only exists while a token
   * does) and returns true only when it consumed the key.
   */
  const onFileMenuKeyDown = useCallback((event: KeyboardEvent): boolean => {
    if (!fileMenu.open) return false
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      setFileMenu((current) => menuReduce(current, { type: 'move', dir: event.key === 'ArrowDown' ? 1 : -1 }))
      return true
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      setFileMenu((current) => menuReduce(current, { type: 'close' }))
      return true
    }
    if (event.key === 'Enter' && fileMenu.highlight !== null) {
      event.preventDefault()
      pickAtCandidate(fileMenu.highlight.source, fileMenu.highlight.index, 'settle')
      return true
    }
    if (event.key === 'Tab' && fileMenu.highlight !== null && fileMenu.highlight.source === 'file') {
      const candidate = multiAt.files[fileMenu.highlight.index]
      if (candidate?.directory === true) {
        event.preventDefault()
        pickAtCandidate('file', fileMenu.highlight.index, 'drill')
        return true
      }
    }
    return false
  }, [fileMenu.open, fileMenu.highlight, pickAtCandidate, multiAt.files])

  /** Inserts text at the draft head over the Lexical root, keeping focus. */
  const insertAtDraftHead = (text: string): void => {
    const editor = editorRef.current
    if (editor == null) return
    editor.update(() => {
      const root = $getRoot()
      const current = root.getTextContent()
      root.clear()
      const textNode = $createTextNode(text + current)
      root.append($createParagraphNode().append(textNode))
      // Park the caret at the end of the merged line so typing continues
      // the command's arguments.
      textNode.select()
    })
  }

  const hoverMenuItem = useCallback((source: string, index: number): void => {
    setMenu((current) => menuReduce(current, { type: 'hover', source, index }))
  }, [])

  /**
   * The open command menu's keyboard share (combobox pattern): ArrowUp/ArrowDown
   * cycle the shared highlight, Escape closes, Enter (and Tab in typed `/` mode)
   * settles the highlighted row. Returns true only when the key was consumed; a
   * closed menu or active IME composition consumes nothing.
   */
  const onMenuKeyDown = useCallback((event: KeyboardEvent): boolean => {
    if (!menu.open) return false
    if (event.isComposing || event.keyCode === 229) return false
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      setMenu((current) => menuReduce(current, { type: 'move', dir: event.key === 'ArrowDown' ? 1 : -1 }))
      return true
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      closeMenu()
      return true
    }
    if ((event.key === 'Enter' || (event.key === 'Tab' && menuMode === 'slash')) && menu.highlight !== null) {
      event.preventDefault()
      pickMenuItem(menu.highlight.source, menu.highlight.index)
      return true
    }
    return false
  }, [menu.open, menu.highlight, menuMode, closeMenu, pickMenuItem])

  const updateQueuedItems = useCallback((next: readonly QueuedItem[]): void => {
    if (sessionId != null) {
      useQueuedMessages.getState().setItems(sessionId, next)
    } else {
      setLocalQueuedItems(next)
    }
  }, [sessionId])

  const removeQueuedItem = useCallback((id: string): void => {
    updateQueuedItems(queuedItems.filter((item) => item.id !== id))
  }, [queuedItems, updateQueuedItems])

  const editQueuedItem = useCallback((id: string): void => {
    const target = queuedItems.find((item) => item.id === id)
    if (target == null) return
    updateQueuedItems(queuedItems.filter((item) => item.id !== id))
    const text = extractQueuedPreview(target.content)
    const nextText = draftText.trim() === '' ? text : `${draftText}\n${text}`
    draftTextRef.current = nextText
    setDraftText(nextText)
    useComposerDrafts.getState().setDraft(activeSessionRef.current, nextText, attachmentsRef.current)
    editorRef.current?.update(() => {
      const root = $getRoot()
      root.clear()
      const p = $createParagraphNode()
      p.append($createTextNode(nextText))
      root.append(p)
      p.selectEnd()
    })
    editorRef.current?.focus()
  }, [queuedItems, updateQueuedItems, draftText])

  const steerQueuedItem = useCallback((id: string): void => {
    const target = queuedItems.find((item) => item.id === id)
    if (target == null) return
    updateQueuedItems(queuedItems.filter((item) => item.id !== id))
    onSubmit(target.content, { steer: true })
  }, [queuedItems, updateQueuedItems, onSubmit])

  const submit = useCallback((options?: { readonly forceSteer?: boolean }): void => {
    const forceSteer = options?.forceSteer === true
    if (disabled) return
    if (!hasSubmittableContent(draftText, attachments)) {
      // Cmd/Ctrl+Enter on an empty composer while busy promotes ALL parked
      // queued submissions to interrupt and send immediately (matches upstream DSH).
      if (forceSteer && busy && queuedItems.length > 0) {
        const merged = mergeQueuedContents(queuedItems.map((item) => item.content))
        updateQueuedItems([])
        onSubmit(merged, { steer: true })
      }
      return
    }
    const text = draftText.trim()
    if (attachments.length === 0 && onClientCommand?.(text) === true) {
      draftTextRef.current = ''
      setDraftText('')
      useComposerDrafts.getState().clearDraft(sessionId)
      editorRef.current?.dispatchCommand(CLEAR_EDITOR_COMMAND, undefined)
      return
    }
    const content = attachments.length === 0
      ? text
      : buildContentBlocks(text, attachments)
    draftTextRef.current = ''
    attachmentsRef.current = []
    setDraftText('')
    setAttachments([])
    useComposerDrafts.getState().clearDraft(sessionId)
    editorRef.current?.dispatchCommand(CLEAR_EDITOR_COMMAND, undefined)
    if (busy && (forceSteer || enterBehavior === 'steer')) {
      if (queuedItems.length > 0) {
        const merged = mergeQueuedContents([...queuedItems.map((item) => item.content), content])
        updateQueuedItems([])
        onSubmit(merged, { steer: true })
      } else {
        onSubmit(content, { steer: true })
      }
      return
    }
    if (busy && enterBehavior === 'queue') {
      // Append under the addressed session only; another session's composer
      // never reads it back.
      if (sessionId != null) {
        useQueuedMessages.getState().enqueue(sessionId, content)
      } else {
        const nextItem: QueuedItem = {
          id: `q-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
          content,
        }
        setLocalQueuedItems((prev) => [...prev, nextItem])
      }
      return
    }
    onSubmit(content)
  }, [disabled, draftText, attachments, onSubmit, busy, enterBehavior, onClientCommand, queuedItems, updateQueuedItems, sessionId])

  // Stop is offered only where a cancellation callback is wired; a composer
  // with no onStop never renders a stop affordance whose click does nothing.
  const stop = resolvesToStop({
    busy,
    stopAvailable: onStop != null,
    hasContent: hasSubmittableContent(draftText, attachments),
  })

  const onChange = useCallback((state: EditorState) => {
    if (isSwitchingSessionRef.current) return
    state.read(() => {
      const nextText = $getRoot().getTextContent()
      draftTextRef.current = nextText
      setDraftText(nextText)
      useComposerDrafts.getState().setDraft(activeSessionRef.current, nextText, attachmentsRef.current)
    })
  }, [])

  const commandHint = activeCommandHint(draftText, composerCommands)
  const fileBreadcrumbSegments = atToken == null ? [] : atBreadcrumbSegments(atToken.query)

  const effectivePlaceholder = queuedItems.length > 0 && busy
    ? uiT('composer.placeholderQueued')
    : placeholder

  return (
    <div
      className={hero ? `${css.root} ${css.hero}` : css.root}
      style={hero && (menu.open || fileMenu.open) ? { zIndex: 20 } : undefined}
    >
      {queuedItems.length > 0 && (
        <div className={queueCss.dock} data-testid="composer-queue-dock" role="region" aria-label="排队消息">
          {queuedItems.map((item) => (
            <div key={item.id} className={queueCss.row}>
              <span className={queueCss.icon} aria-hidden="true">
                <IconQueueOutline14 />
              </span>
              <span className={queueCss.text}>{extractQueuedPreview(item.content)}</span>
              <div className={queueCss.actions}>
                <button
                  type="button"
                  className={queueCss.actionBtn}
                  onClick={() => { editQueuedItem(item.id) }}
                  aria-label={uiT('composer.queueEdit')}
                  title={uiT('composer.queueEdit')}
                >
                  <IconEditOutline16 />
                </button>
                <button
                  type="button"
                  className={queueCss.actionBtn}
                  onClick={() => { removeQueuedItem(item.id) }}
                  aria-label={uiT('composer.queueDelete')}
                  title={uiT('composer.queueDelete')}
                >
                  <IconTrashOutline16 />
                </button>
                <button
                  type="button"
                  className={queueCss.actionBtn}
                  onClick={() => { steerQueuedItem(item.id) }}
                  aria-label={uiT('composer.queueSteer')}
                  title={uiT('composer.queueSteer')}
                >
                  <IconSendOutline14 />
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
      <div
        className={`ccj-composer-card ${css.card}`}
        style={{ zIndex: 1 }}
        onDragOver={(event) => {
          // Allow drops without navigating the browser to the file.
          if (event.dataTransfer.types.includes('Files')) event.preventDefault()
        }}
        onDrop={(event) => {
          if (!event.dataTransfer.types.includes('Files')) return
          event.preventDefault()
          addFiles(filesFromTransfer(event.dataTransfer))
        }}
      >
        <ComposerMenu
          state={menu}
          onPick={pickMenuItem}
          onHover={hoverMenuItem}
          onDismiss={closeMenu}
          groupTitle={() => '指令'}
          loadingLabel="正在加载…"
          listboxLabel="命令候选建议"
        />
        <ComposerMenu
          state={fileMenu}
          onPick={(source, index) => pickAtCandidate(source, index, 'settle')}
          onDrill={(source, index) => pickAtCandidate(source, index, 'drill')}
          breadcrumb={fileBreadcrumbSegments.length > 0
            ? {
                segments: fileBreadcrumbSegments,
                hasFilter: atToken != null && !atToken.query.endsWith('/'),
                onNavigate: navigateAtDirectory,
              }
            : undefined}
          onHover={(source, index) => hoverFile(source, index)}
          onDismiss={() => {
            setFileMenu((current) => menuReduce(current, { type: 'close' }))
            resetFiles()
          }}
          groupTitle={(source) =>
            source === 'session' ? '历史会话' : source === 'agent' ? '智能体专家' : '文件'}
          loadingLabel="正在查找上下文引用…"
          listboxLabel="上下文引用候选建议"
        />
        {attachmentError != null && (
          <div className={css.notice} role="alert">{attachmentError}</div>
        )}
        <AttachmentStrip attachments={attachments} onRemove={removeAttachment} />
        <LexicalComposer
          initialConfig={{
            namespace: 'ccj-composer',
            onError(error) { throw error },
          }}
        >
          <div className={css.scroll}>
            <div className={css.grow}>
              <PlainTextPlugin
                contentEditable={
                  <ContentEditable
                    className={css.input}
                    style={{
                      // The vendored .input styles the Lexical contenteditable;
                      // this keeps the textarea-era box metrics contract with
                      // ConversationRoot's ResizeObserver.
                      boxSizing: 'border-box',
                      minHeight: 28,
                    }}
                    ariaLabel="消息输入框"
                  />
                }
                placeholder={null}
                ErrorBoundary={ComposerErrorBoundary}
              />
              {draftText === '' && (
                <span className={css.placeholder}>{effectivePlaceholder}</span>
              )}
              <HistoryPlugin />
              <ClearEditorPlugin />
              <EditorRefPlugin editorRef={editorRef} />
              <ComposerChangePlugin onChange={onChange} />
              <SubmitKeyPlugin
                disabled={disabled}
                onSubmit={submit}
                onMenuKeyDown={onMenuKeyDown}
                onFileMenuKeyDown={onFileMenuKeyDown}
              />
              <MenuArrowKeysPlugin onMenuKeyDown={(event) =>
                onFileMenuKeyDown(event) || onMenuKeyDown(event)} />
              <PasteFilesPlugin onFiles={addFiles} />
              <AtTriggerPlugin onToken={setAtToken} />
              <SlashTriggerPlugin onToken={setSlashToken} />
              {commandHint != null && (
                <div
                  aria-live="polite"
                  style={{
                    padding: '0 2px 4px',
                    fontSize: 12,
                    lineHeight: '16px',
                    color: 'var(--dsw-alias-label-caption)',
                    pointerEvents: 'none',
                    userSelect: 'none',
                  }}
                >
                  参数提示：/{commandHint.name} {commandHint.hint}
                </div>
              )}
            </div>
          </div>
        </LexicalComposer>
        <div className={css.row}>
          {/* Upstream (skeleton/InputBar.tsx): the mode chips are a child of
              .tools, not a sibling of it. The vendored .row is a wrapping
              space-between flex, so a sibling .modes loses its left anchor and
              drifts to the right edge as soon as .trailing wraps. */}
          <div className={css.tools}>
            <button
              type="button"
              className={css.add}
              disabled={disabled}
              // mousedown, not click: the composer keeps focus (combobox
              // pattern), so typing continues right after the menu opens.
              onMouseDown={(event) => { event.preventDefault() }}
              onClick={openMenu}
              aria-label="命令与技能菜单"
              aria-haspopup="listbox"
              aria-expanded={menu.open}
            >
              <IconPlusOutline16 />
            </button>
            <div className={css.modes}>
              {interactive && (
                <PermissionModeSelect
                  state={permissionMode ?? draftPermissionState ?? null}
                  busy={disabled}
                  select={permissionMode != null ? selectPermissionMode : (onDraftSelectPermissionMode ?? selectPermissionMode)}
                />
              )}
              {/* Upstream carries no inline shortcut legend (Enter behaviour is
                  described in Settings; the running hint rides the
                  placeholder). Only the no-host state, which has no other
                  surface, keeps a line here. */}
              {!interactive && (
                <span style={{ fontSize: 12, color: 'var(--dsw-alias-label-tertiary)' }}>
                  {uiT('composer.attaching')}
                </span>
              )}
            </div>
          </div>
          <div className={css.trailing}>
            {interactive && (() => {
              const rawSelection = sessionContextSelection ?? draftModelSelection ?? null
              const catalogModels = useModels.getState().models
              const sourceByModel = new Map<string, string>()
              for (const m of catalogModels) {
                if (m.source_plugin) sourceByModel.set(m.model_name, m.source_plugin)
              }
              const enrichedSelection = rawSelection == null ? null : {
                ...rawSelection,
                models: rawSelection.models.map((row) => {
                  const existing = 'sourcePlugin' in row && typeof row.sourcePlugin === 'string'
                    ? row.sourcePlugin
                    : undefined
                  const sp = existing ?? sourceByModel.get(row.name)
                  return sp ? { ...row, sourcePlugin: sp } : row
                }),
              }
              return (
                <ModelSelect
                  selection={enrichedSelection}
                  available={enrichedSelection != null}
                  busy={busy}
                  select={sessionContextSelection != null ? selectModel : (onDraftSelectModel ?? selectModel)}
                  selectEffort={sessionContextSelection != null ? selectEffort : (onDraftSelectEffort ?? selectEffort)}
                  onManagePlugin={(pluginId) => {
                    usePlugins.getState().openPluginSettingsTab(pluginId)
                  }}
                  s={MODEL_SELECT_STRINGS}
                />
              )
            })()}
            <ContextMeter
              pressure={sessionContextUsage == null
                ? null
                : sessionContextUsage.used_tokens == null
                  ? { contextWindow: sessionContextUsage.context_window }
                  : { usedTokens: sessionContextUsage.used_tokens, contextWindow: sessionContextUsage.context_window }}
              breakdown={sessionContextUsage?.breakdown == null ? undefined : {
                systemTokens: sessionContextUsage.breakdown.system_tokens,
                toolsTokens: sessionContextUsage.breakdown.tools_tokens,
                messageTokens: sessionContextUsage.breakdown.message_tokens,
              }}
              ariaLabel={(percent) => `已用上下文 ${percent}%`}
              headline={['上下文已用', '']}
              segmentLabels={['系统提示词', '工具定义', '对话消息']}
            />
            <button
              type="button"
              className={css.primary}
              disabled={stop ? false : disabled || !hasSubmittableContent(draftText, attachments)}
              onClick={stop ? onStop : () => { submit() }}
              aria-label={stop ? '停止' : '发送'}
            >
              {stop ? <IconStopFill16 /> : <IconSendOutline16 />}
            </button>
          </div>
        </div>
        <input
          ref={fileInputRef}
          type="file"
          multiple
          hidden
          onChange={(event) => {
            addFiles([...event.target.files ?? []])
            // Reset so picking the same file again re-fires change.
            event.target.value = ''
          }}
        />
      </div>
      {/* Inside .root (not the card): the vendored `:has([data-composer-stats])`
          rule keys on this subtree, and the row inherits the ancestor tokens. */}
      <StatsPills metrics={sessionContextMetrics} t={statsT} />
    </div>
  )
}

/** Lexical render crash surface: reraise so onError's contract holds. */
function ComposerErrorBoundary({ children }: { children: React.ReactNode }) {
  return <>{children}</>
}

/**
 * The vendored ModelSelect's label strings (upstream locales.ts's `model`
 * namespace, zh column, minus the directory-load lifecycle keys this app's
 * synchronous catalogue never uses).
 */
const MODEL_SELECT_STRINGS = {
  triggerLoading: '正在加载模型…',
  triggerFallback: '选择模型',
  menuAria: '模型与推理等级',
  menuModel: '模型',
  menuEffort: '推理等级',
  effortDefault: 'Default',
  emptyModels: '没有可用的模型。',
  emptyEfforts: '当前模型未提供推理等级。',
  loadError: (message: string) => `目录加载失败：${message}`,
  selectError: (message: string) => `模型操作失败：${message}`,
}

/**
 * Projects the gateway's file candidates onto the menu's one 'file' group.
 * A directory row keeps its trailing slash and takes the folder glyph, so the
 * row reads as drillable; the pick inserts the same slash-terminated path,
 * which is what makes descending another level work by plain typing.
 */
function fileCandidates(files: readonly FileCandidate[]): readonly MenuCandidate[] {
  return files.map((file) => ({
    name: file.path,
    ...(file.directory ? { icon: 'folder' as const, drillable: true } : {}),
    value: 'file',
  }))
}

/**
 * Publishes the editor instance to the parent's ref at mount. OnChangePlugin
 * cannot serve this: its listener only fires on real content updates (and
 * skips empty-prev-state ones), so a command-menu pick landing before the
 * user's first keystroke would find the ref null and silently drop the
 * insert.
 */
function EditorRefPlugin({ editorRef }: {
  editorRef: React.MutableRefObject<LexicalEditor | null>
}) {
  const [editor] = useLexicalComposerContext()
  useEffect(() => {
    editorRef.current = editor
  }, [editor, editorRef])
  return null
}

/**
 * Content-dirty change listener without Lexical's `OnChangePlugin`
 * `prevEditorState.isEmpty()` guard — a single-shot paste, `insertText`, or
 * slash-command insertion into a freshly mounted empty composer (`HeroHome` →
 * `ConversationRoot`) has `prevEditorState.isEmpty() === true` and would
 * otherwise be silently dropped, leaving `draftText` empty and Send disabled.
 */
function ComposerChangePlugin({ onChange }: {
  onChange: (state: EditorState) => void
}) {
  const [editor] = useLexicalComposerContext()
  useEffect(() => {
    return editor.registerUpdateListener(({ editorState, dirtyElements, dirtyLeaves }) => {
      if (dirtyElements.size === 0 && dirtyLeaves.size === 0) return
      onChange(editorState)
    })
  }, [editor, onChange])
  return null
}

/**
 * Enter submits (Shift+Enter inserts a newline via the default handler);
 * IME composition never submits. The keydown confirming an IME candidate is
 * also an Enter — submitting then would eat the candidate, so composing
 * events pass through untouched.
 */
function SubmitKeyPlugin({ disabled, onSubmit, onMenuKeyDown, onFileMenuKeyDown }: {
  disabled: boolean
  onSubmit: (options?: { readonly forceSteer?: boolean }) => void
  onMenuKeyDown: (event: KeyboardEvent) => boolean
  onFileMenuKeyDown: (event: KeyboardEvent) => boolean
}) {
  const [editor] = useLexicalComposerContext()
  useEffect(() => {
    return editor.registerCommand(
      KEY_ENTER_COMMAND,
      (event: KeyboardEvent | null) => {
        if (event == null) return false
        // The open "+" menu owns Enter while it is open (combobox pattern:
        // focus stays here, so the menu's key handling rides this hook).
        if (onFileMenuKeyDown(event)) return true
        if (onMenuKeyDown(event)) return true
        if (disabled) return false
        if (event.isComposing || event.keyCode === 229) return false
        if (event.shiftKey) return false
        event.preventDefault()
        onSubmit({ forceSteer: event.ctrlKey || event.metaKey })
        return true
      },
      COMMAND_PRIORITY_CRITICAL,
    )
  }, [editor, disabled, onSubmit, onMenuKeyDown, onFileMenuKeyDown])
  return null
}

/**
 * ArrowUp/ArrowDown/Escape for the open "+" menu. Registered on the editor
 * (the composer keeps focus while the menu is open), so these ride the
 * same KEY_ENTER_COMMAND-style interception: the menu handler consumes the
 * key when the menu is open and returns false otherwise, leaving plain
 * editing untouched.
 */
function MenuArrowKeysPlugin({ onMenuKeyDown }: {
  onMenuKeyDown: (event: KeyboardEvent) => boolean
}) {
  const [editor] = useLexicalComposerContext()
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent): void => {
      // Enter is handled exclusively by SubmitKeyPlugin's KEY_ENTER_COMMAND so
      // a single keypress cannot settle a menu pick twice in one event tick.
      if (event.key === 'Enter') return
      if (onMenuKeyDown(event)) event.preventDefault()
    }
    return editor.registerRootListener((root, previous) => {
      previous?.removeEventListener('keydown', onKeyDown)
      root?.addEventListener('keydown', onKeyDown)
      return () => {
        root?.removeEventListener('keydown', onKeyDown)
      }
    })
  }, [editor, onMenuKeyDown])
  return null
}

/**
 * Intercepts file pastes (screenshots, dragged file copies) before the
 * plain-text plugin can insert anything; text pastes flow through untouched.
 */
function PasteFilesPlugin({ onFiles }: { onFiles: (files: readonly File[]) => void }) {
  const [editor] = useLexicalComposerContext()
  useEffect(() => {
    return editor.registerRootListener((root, previous) => {
      const handlePaste = (event: ClipboardEvent): void => {
        const files = filesFromTransfer(event.clipboardData)
        if (files.length === 0) return
        // Image pastes never insert the file name as text.
        event.preventDefault()
        onFiles(files)
      }
      previous?.removeEventListener('paste', handlePaste)
      root?.addEventListener('paste', handlePaste)
      return () => {
        root?.removeEventListener('paste', handlePaste)
      }
    })
  }, [editor, onFiles])
  return null
}

/** Revokes preview URLs for drafts that never made it into the strip. */
function releasePreviews(drafts: readonly DraftAttachment[]): void {
  for (const draft of drafts) {
    if (draft.previewUrl != null) URL.revokeObjectURL(draft.previewUrl)
  }
}
