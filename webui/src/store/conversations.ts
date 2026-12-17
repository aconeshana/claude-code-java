import { create } from 'zustand'
import type { MessageImageAttachment, MessagesSnapshot, MirrorFrame, SnapshotMessage, TurnUsage } from '../api/types'
import { mergeDelta, type StreamingDraft } from './streamingDraft'

/**
 * Per-session conversation state: the snapshot is the authority, mirror
 * frames are the live delta.
 */

interface AssistantMessageState {
  readonly kind: 'assistant'
  readonly id: string
  readonly textBlocks: readonly string[]
  readonly thinkingBlocks: readonly string[]
  readonly toolCalls: readonly ToolCallState[]
  readonly open: boolean
  /**
   * The owning assistant step's identity (frame path: the mirror frame's
   * message_id; snapshot path: the entry id, which is the same fact). Frames
   * sharing it belong to one step; a change closes the row and opens the next.
   */
  readonly messageId?: string
  /** A System-message projection rather than model output (frame path only). */
  readonly synthetic?: boolean
  /** True when the user interrupted this turn before completion (upstream `.stopped` marker). */
  readonly stopped?: boolean
  /** 1-based turn number (snapshot path); absent before the first human prompt. */
  readonly turn?: number
  /** This assistant step's provider-reported buckets (snapshot or frame path). */
  readonly turnUsage?: TurnUsage
  /** Turn wall time in ms (frame path only; the snapshot path has no per-turn clock). */
  readonly runMs?: number
  /** Time to first stream output, ms (frame path; absent when the turn produced none). */
  readonly ttftMs?: number
  /** Durable transcript timestamp, epoch ms — the turn-tail clock label. */
  readonly time?: number
}

export interface ToolCallState {
  readonly toolUseId: string
  readonly name: string
  readonly args: Readonly<Record<string, unknown>> | null
  readonly status: 'pending' | 'executed' | 'failed'
  readonly ready: boolean
  readonly resultData: string | null
  readonly resultType: string | null
  readonly resultError: string | null
  readonly transcriptPath: string | null
  readonly locations: readonly string[] | null
  /**
   * Live sub-agent progress lines, in arrival order (empty for ordinary
   * tools). `tool.progress` frames carry a sub-agent's own message text and
   * status line keyed by the launching tool use id; each frame appends one
   * entry, so this is a discrete update log rather than a token stream.
   */
  readonly progress: readonly ToolProgressEntry[]
}

/** One live sub-agent progress update (a `tool.progress` frame). */
export interface ToolProgressEntry {
  /** The frame's `kind` (the producer's data type, e.g. `agent_progress`). */
  readonly kind: string
  /** The sub-agent id, when the frame carried one — the sidechain key. */
  readonly agentId?: string
  /**
   * One line of sub-agent activity, when the frame carried one — a tool call
   * reads as `Read(path)`, a turn with no tool call reads as its prose. This is
   * a ticker, not the child's transcript: what the sub-agent produced in full
   * lives in its sidechain, which the row loads separately.
   */
  readonly content?: string
  /** The producer's own progress status line, when the frame carried one. */
  readonly message?: string
}

export type MessageState =
  | AssistantMessageState
  | { readonly kind: 'user'; readonly id: string; readonly text: string
    /** Durable transcript timestamp, epoch ms — the user row's leading clock. */
    readonly time?: number
    readonly images?: readonly MessageImageAttachment[] }

export interface ConversationState {
  readonly messages: readonly MessageState[]
  /** Highest mirror frame id applied to this conversation. */
  readonly lastFrameId: number
  /** Turn spinner: a turn.started without its matching completion yet. */
  readonly turnRunning: boolean
  /**
   * The running turn's start clock, epoch ms — the running status's elapsed
   * origin. Frame path: turn.started's time; snapshot path: running_since, so
   * a page opened mid-turn resumes the same clock. Absent while idle.
   */
  readonly turnStartedAt?: number
  /**
   * The block streaming right now (live delta frames, or the snapshot's
   * `streaming` seed for a page opened mid-block). Absent between blocks.
   */
  readonly streaming?: StreamingDraft
  /** Transient live status (e.g. `compacting` during auto or manual /compact). */
  readonly status?: string | null
  readonly lastError: string | null
}

export interface ConversationsStore {
  readonly conversations: Readonly<Record<string, ConversationState>>
  /** Marks a session as loading its snapshot; frames arriving meanwhile park. */
  loadSnapshot(sessionId: string, options?: { preserveLiveFrames?: boolean }): Promise<void>
  applyFrame(frame: MirrorFrame): void
}

const EMPTY: ConversationState = { messages: [], lastFrameId: 0, turnRunning: false, lastError: null }

export const useConversations = create<ConversationsStore>((set, get) => ({
  conversations: {},

  async loadSnapshot(sessionId: string, options?: { preserveLiveFrames?: boolean }) {
    // Pull the snapshot lazily to avoid a module cycle: client.ts imports
    // only wire types from types.ts, so this dynamic import is safe.
    const frameBefore = get().conversations[sessionId]?.lastFrameId ?? 0
    const { fetchSnapshot } = await import('../api/client')
    const snapshot: MessagesSnapshot = await fetchSnapshot(sessionId)
    const messages = snapshot.messages.map(toMessageState)
    set((state) => {
      const currentFrame = state.conversations[sessionId]?.lastFrameId ?? 0
      if (options?.preserveLiveFrames === true && currentFrame > frameBefore) {
        return state
      }
      return {
        conversations: {
          ...state.conversations,
          [sessionId]: snapshotConversation(
            messages, snapshot.running_since, snapshot.streaming,
            currentFrame,
          ),
        },
      }
    })
  },

  applyFrame(frame: MirrorFrame) {
    const sessionId = frame.data.session_id
    if (sessionId == null || sessionId === '') return
    const current = get().conversations[sessionId] ?? EMPTY
    if (frame.id !== 0 && frame.id <= current.lastFrameId) return

    const next = reduceFrame(current, frame)
    if (next === current) return
    set((state) => ({
      conversations: {
        ...state.conversations,
        [sessionId]: { ...next, lastFrameId: frame.id === 0 ? current.lastFrameId : frame.id },
      },
    }))
  },
}))

/**
 * The conversation a snapshot seeds. The snapshot carries running_since only
 * while a turn runs, so a page opened mid-turn shows the running status (and
 * its elapsed clock) before the next frame arrives. Likewise `streaming`
 * seeds the draft of a block caught mid-stream, so the next delta's offset
 * continues it rather than gapping.
 */
function snapshotConversation(
  messages: readonly MessageState[],
  runningSince: number | undefined,
  streaming: StreamingDraft | undefined,
  lastFrameId: number,
): ConversationState {
  return {
    messages,
    lastFrameId,
    turnRunning: runningSince !== undefined,
    ...(runningSince !== undefined ? { turnStartedAt: runningSince } : {}),
    ...(streaming !== undefined ? { streaming: { kind: streaming.kind, content: streaming.content } } : {}),
    lastError: null,
  }
}

/**
 * One wire row reduced to its view state. Shared deliberately: the parent
 * snapshot and a sub-agent's restored transcript come off the wire in the
 * same shape (the gateway projects both through one row builder), so the
 * sub-agent viewer reduces them with this very function rather than a second
 * projection that could drift from it.
 */
export function toMessageState(message: SnapshotMessage): MessageState {
  if (message.role === 'user') {
    return {
      kind: 'user',
      id: message.id,
      text: message.text ?? '',
      ...(message.time !== undefined ? { time: message.time } : {}),
      ...(message.images !== undefined ? { images: message.images } : {}),
    }
  }
  const textBlocks: string[] = []
  const thinkingBlocks: string[] = []
  const toolCalls: ToolCallState[] = []
  for (const block of message.content) {
    if (block.type === 'text') textBlocks.push(block.text)
    else if (block.type === 'thinking') thinkingBlocks.push(block.thinking)
    else {
      const tool = block.tool
      toolCalls.push({
        toolUseId: tool.tool_use_id,
        name: tool.name,
        args: normalizeToolArgs(tool.args),
        status: tool.status,
        ready: tool.ready,
        resultData: tool.result?.data ?? null,
        resultType: tool.result?.type ?? null,
        resultError: tool.result?.errorMessage ?? null,
        transcriptPath: tool.result?.transcript_path ?? null,
        locations: tool.result?.locations ?? null,
        // The snapshot carries settled rows only: a live sub-agent's progress
        // starts empty and fills from tool.progress frames after the pull.
        progress: [],
      })
    }
  }
  return {
    kind: 'assistant',
    id: message.id,
    // The snapshot entry id IS the step identity the frame path reports as
    // message_id, so both paths reduce to the same row identity.
    messageId: message.id,
    textBlocks,
    thinkingBlocks,
    toolCalls,
    open: false,
    ...(message.synthetic === true ? { synthetic: true } : {}),
    ...(message.stopped === true ? { stopped: true } : {}),
    ...(message.time !== undefined ? { time: message.time } : {}),
    ...(message.turn !== undefined ? { turn: message.turn } : {}),
    ...(message.turn_usage !== undefined ? { turnUsage: message.turn_usage } : {}),
  }
}

function reduceFrame(state: ConversationState, frame: MirrorFrame): ConversationState {
  switch (frame.event) {
    case 'turn.started': {
      const text: string = frame.data.display_text
      const turnStartedAt = frame.data.time ?? Date.now()
      let trailing: (MessageState & { readonly kind: 'user' }) | undefined
      for (let i = state.messages.length - 1; i >= 0; i -= 1) {
        const candidate = state.messages[i]!
        if (candidate.kind === 'user') { trailing = candidate; break }
      }
      const alreadyShown = trailing !== undefined
        && trailing.text === text
        // The two clocks are taken at different moments (the snapshot stamps
        // the row when it is written, the frame when the turn is dispatched),
        // so equality is a strong signal, not a requirement: the cursor fix in
        // loadSnapshot is what normally prevents the overlap, and this only
        // needs to catch the case where that cursor was lost.
        && (frame.data.time === undefined || trailing.time === undefined
          || frame.data.time === trailing.time)
      if (alreadyShown) {
        return { ...settleDraft(state), turnRunning: true, turnStartedAt, lastError: null }
      }
      const prevMessages = closeAssistant(
        state.messages,
        (row) => (row.time === undefined ? { ...row, time: frame.data.time ?? Date.now() } : row),
      )
      const userMessage: MessageState = {
        kind: 'user',
        id: `live-user-${frame.id}`,
        text,
        ...(frame.data.time !== undefined ? { time: frame.data.time } : {}),
        ...(frame.data.images !== undefined ? { images: frame.data.images } : {}),
      }
      return {
        ...settleDraft(state),
        messages: [...prevMessages, userMessage],
        turnRunning: true,
        turnStartedAt,
        lastError: null,
      }
    }
    case 'output.text': {
      const messages = appendBlock(state.messages, stepOf(frame.data), (last) => ({
        ...last,
        textBlocks: [...last.textBlocks, frame.data.content],
      }))
      // A System projection is not the streamed block; the draft stays.
      return { ...(frame.data.synthetic === true ? state : settleDraft(state)), messages }
    }
    case 'output.thinking': {
      const messages = appendBlock(state.messages, stepOf(frame.data), (last) => ({
        ...last,
        thinkingBlocks: [...last.thinkingBlocks, frame.data.content],
      }))
      return { ...settleDraft(state), messages }
    }
    case 'tool.started': {
      const toolUseId = typeof frame.data.tool_use_id === 'string' && frame.data.tool_use_id !== ''
        ? frame.data.tool_use_id
        : `remote-tool-${frame.id}`
      const call: ToolCallState = {
        toolUseId,
        name: frame.data.name,
        args: normalizeToolArgs(frame.data.input_raw ?? frame.data.input),
        status: 'pending',
        ready: false,
        resultData: null,
        resultType: null,
        resultError: null,
        transcriptPath: null,
        locations: null,
        progress: [],
      }
      const messages = appendBlock(state.messages, stepOf(frame.data), (last) => ({
        ...last,
        toolCalls: [...last.toolCalls, call],
      }))
      return { ...settleDraft(state), messages }
    }
    case 'output.text.delta':
    case 'output.thinking.delta': {
      const kind = frame.event === 'output.text.delta' ? 'text' : 'thinking'
      const streaming = mergeDelta(state.streaming, kind, frame.data.content, frame.data.offset)
      // An unchanged draft (a gapped slice) leaves the state — and the
      // render — alone; `messages` keeps its identity either way, so the
      // fold derivation never re-runs per slice.
      return streaming === state.streaming || streaming === undefined ? state : { ...state, streaming }
    }
    case 'tool.completed': {
      const rawResult = frame.data.result
      const isStringResult = typeof rawResult === 'string'
      const completedStatus = frame.data.status === 'completed' ? 'executed' : 'failed'
      const targetId = typeof frame.data.tool_use_id === 'string' && frame.data.tool_use_id !== ''
        ? frame.data.tool_use_id
        : null
      let matched = false
      const messages = state.messages.map((message) => {
        if (message.kind !== 'assistant') return message
        const toolCalls: ToolCallState[] = message.toolCalls.map((call) => {
          const idMatch = targetId !== null && call.toolUseId === targetId
          const fallbackMatch = targetId === null && !matched && call.status === 'pending'
            && (frame.data.name === undefined || call.name === frame.data.name)
          if (!idMatch && !fallbackMatch) return call
          matched = true
          const completed: ToolCallState = {
            toolUseId: call.toolUseId,
            name: call.name,
            args: call.args,
            // The mirror frame reports completed|failed; the snapshot's
            // tool vocabulary uses executed for the success case — the same
            // state the snapshot path produces.
            status: completedStatus,
            ready: true,
            resultData: isStringResult ? rawResult : rawResult.data,
            resultType: isStringResult ? inferredResultType(call.name) : rawResult.type,
            resultError: isStringResult
              ? (completedStatus === 'failed' ? rawResult : null)
              : (rawResult.errorMessage ?? null),
            transcriptPath: isStringResult ? null : (rawResult.transcript_path ?? null),
            locations: isStringResult ? null : (rawResult.locations ?? null),
            // The live progress log outlives the result: a settled sub-agent
            // still shows the steps it took on the way there.
            progress: call.progress,
          }
          return completed
        })
        return { ...message, toolCalls }
      })
      return { ...state, messages }
    }
    case 'tool.progress': {
      const content = frame.data.content
      const message = frame.data.message
      const body = content ?? message
      if (body === undefined || body === '') return state
      const entry: ToolProgressEntry = {
        kind: frame.data.kind,
        ...(frame.data.agent_id !== undefined ? { agentId: frame.data.agent_id } : {}),
        ...(content !== undefined ? { content } : {}),
        ...(message !== undefined ? { message } : {}),
      }
      const messages = state.messages.map((each) => {
        if (each.kind !== 'assistant') return each
        if (!each.toolCalls.some((call) => call.toolUseId === frame.data.tool_use_id)) {
          return each
        }
        const toolCalls: ToolCallState[] = each.toolCalls.map((call) => {
          if (call.toolUseId !== frame.data.tool_use_id) return call
          const last = call.progress[call.progress.length - 1]
          if (last !== undefined && (last.content ?? last.message ?? '') === body) return call
          return { ...call, progress: [...call.progress, entry] }
        })
        return { ...each, toolCalls }
      })
      return { ...state, messages }
    }
    case 'status.changed': {
      return { ...state, status: frame.data.status }
    }
    case 'session.error': {
      const messages = settleTurnPendingToolCalls(closeAssistant(
        state.messages,
        (row) => (row.time === undefined ? { ...row, time: Date.now() } : row),
      ))
      return { ...idle(state), messages, lastError: frame.data.message }
    }
    case 'turn.completed': {
      const messages = settleTurnPendingToolCalls(closeTurn(state.messages, (row) => ({
        ...row,
        ...(frame.data.turn !== undefined ? { turn: frame.data.turn } : {}),
        ...(frame.data.turn_usage !== undefined ? { turnUsage: frame.data.turn_usage } : {}),
        runMs: frame.data.elapsed_ms,
        ...(frame.data.ttft_ms !== undefined ? { ttftMs: frame.data.ttft_ms } : {}),
        ...(frame.data.time !== undefined ? { time: frame.data.time } : {}),
      })))
      return { ...idle(state), messages }
    }
    case 'turn.cancelled': {
      const now = Date.now()
      const last = state.messages[state.messages.length - 1]
      let updated: readonly MessageState[]
      if (last?.kind === 'assistant') {
        updated = [
          ...state.messages.slice(0, -1),
          {
            ...last,
            open: false,
            stopped: true,
            ...(last.time === undefined ? { time: now } : {}),
          },
        ]
      } else if (last?.kind === 'user') {
        updated = [
          ...state.messages,
          {
            kind: 'assistant',
            id: `stopped-${frame.id}`,
            textBlocks: [],
            thinkingBlocks: [],
            toolCalls: [],
            open: false,
            stopped: true,
            time: now,
          },
        ]
      } else {
        updated = state.messages
      }
      const messages = settleTurnPendingToolCalls(updated)
      return { ...idle(state), messages }
    }
    case 'session.idle': {
      const messages = settleTurnPendingToolCalls(closeAssistant(
        state.messages,
        (row) => (row.time === undefined ? { ...row, time: Date.now() } : row),
      ))
      return { ...idle(state), messages }
    }
    default:
      // permission.asked/resolved feed the approvals store; session.activated
      // feeds `useSessions.applyFrame`.
      return state
  }
}

/** The state with no turn running: the spinner, its start clock and any draft clear. */
function idle(state: ConversationState): ConversationState {
  const { turnStartedAt: _cleared, status: _clearedStatus, ...rest } = settleDraft(state)
  return { ...rest, turnRunning: false }
}

/** The state without its streaming draft — a settled block replaced it. */
function settleDraft(state: ConversationState): ConversationState {
  if (state.streaming === undefined) return state
  const { streaming: _settled, ...rest } = state
  return rest
}

/**
 * Normalizes tool arguments into a plain object: local sessions send a JSON
 * object, whereas remote TUI workers over Session Link may send a JSON string
 * in `input` alongside `input_raw`. Parsing stringified JSON objects keeps
 * tool summaries (`description`, `command`, `file_path`) working for both.
 */
function normalizeToolArgs(raw: unknown): Readonly<Record<string, unknown>> | null {
  if (raw == null) return null
  if (typeof raw === 'string') {
    const trimmed = raw.trim()
    if (!trimmed.startsWith('{')) return null
    try {
      const parsed: unknown = JSON.parse(trimmed)
      if (parsed != null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        return parsed as Readonly<Record<string, unknown>>
      }
    } catch {
      return null
    }
    return null
  }
  if (typeof raw === 'object' && !Array.isArray(raw)) {
    return raw as Readonly<Record<string, unknown>>
  }
  return null
}

/** Infers the gateway result_type when a remote worker sends a raw string result. */
function inferredResultType(toolName: string): string {
  switch (toolName) {
    case 'Bash':
    case 'PowerShell':
      return 'execute_command_tool_result'
    case 'Read':
      return 'read_file_tool_result'
    case 'Write':
      return 'write_to_file_tool_result'
    case 'Edit':
    case 'MultiEdit':
    case 'NotebookEdit':
      return 'replace_in_file_tool_result'
    case 'Task':
    case 'Agent':
      return 'task_tool_result'
    default:
      return 'generic'
  }
}

/** One step's identity as reported by the frame that carries a block. */
interface StepIdentity {
  readonly messageId?: string
  readonly synthetic?: boolean
}

/** The step identity a block-carrying frame reports. */
function stepOf(data: { message_id?: string; synthetic?: boolean }): StepIdentity {
  return {
    ...(data.message_id !== undefined ? { messageId: data.message_id } : {}),
    ...(data.synthetic === true ? { synthetic: true } : {}),
  }
}

/**
 * Applies {@code edit} to the open assistant row of {@code step}, opening one
 * when the step changed or none is open.
 */
function appendBlock(
  messages: readonly MessageState[],
  step: StepIdentity,
  edit: (last: AssistantMessageState) => AssistantMessageState,
): readonly MessageState[] {
  const last = messages[messages.length - 1]
  const openRow = last != null && last.kind === 'assistant' && last.open ? last : null
  if (openRow != null && !opensNewStep(openRow, step)) {
    return [...messages.slice(0, -1), edit(openRow)]
  }
  const settled = openRow == null
    ? messages
    : [...messages.slice(0, -1), { ...openRow, open: false }]
  return [...settled, edit({
    kind: 'assistant',
    // The step id doubles as the row id, matching the snapshot path's entry
    // id, so a reload keeps the same row identity.
    id: step.messageId ?? `live-${messages.length}`,
    textBlocks: [],
    thinkingBlocks: [],
    toolCalls: [],
    open: true,
    ...(step.messageId !== undefined ? { messageId: step.messageId } : {}),
    ...(step.synthetic === true ? { synthetic: true } : {}),
  })]
}

function opensNewStep(open: AssistantMessageState, step: StepIdentity): boolean {
  if (step.synthetic === true || open.synthetic === true) return true
  if (step.messageId != null && open.messageId != null) {
    return open.messageId !== step.messageId
  }
  // When no step id is reported (remote/legacy gateway without message_id),
  // once any tool in the current open step has already completed, any later
  // block belongs to a subsequent LLM step so the final conclusion never
  // merges into the earlier tool-calling row and renders ABOVE prior tools.
  return open.toolCalls.some((call) => call.ready)
}

function settleTurnPendingToolCalls(messages: readonly MessageState[]): readonly MessageState[] {
  if (messages.length === 0) return messages
  let start = 0
  for (let index = messages.length - 1; index >= 0; index--) {
    if (messages[index].kind === 'user') {
      start = index + 1
      break
    }
  }
  let changed = false
  const next = messages.map((message, index) => {
    if (index < start || message.kind !== 'assistant') return message
    const settled = settlePendingToolCalls(message)
    if (settled !== message) changed = true
    return settled
  })
  return changed ? next : messages
}

function settlePendingToolCalls(row: AssistantMessageState): AssistantMessageState {
  if (!row.toolCalls.some((call) => call.status === 'pending')) return row
  return {
    ...row,
    toolCalls: row.toolCalls.map((call) => (
      call.status === 'pending'
        ? { ...call, status: 'failed' as const, ready: true }
        : call
    )),
  }
}

function closeAssistant(
  messages: readonly MessageState[],
  edit?: (last: AssistantMessageState) => AssistantMessageState,
): readonly MessageState[] {
  const last = messages[messages.length - 1]
  if (last == null || last.kind !== 'assistant' || !last.open) return messages
  const settled = settlePendingToolCalls(last)
  return [...messages.slice(0, -1), edit == null ? { ...settled, open: false } : { ...edit(settled), open: false }]
}

/**
 * Closes the running turn: applies {@code stampRow} to every assistant row of
 * the turn and marks the closing row settled.
 */
function closeTurn(
  messages: readonly MessageState[],
  stampRow: (row: AssistantMessageState) => AssistantMessageState,
): readonly MessageState[] {
  const lastIndex = messages.length - 1
  const last = messages[lastIndex]
  if (last == null || last.kind !== 'assistant' || !last.open) return messages

  // The turn starts after the most recent user row; with none, the whole
  // assistant prefix is one (pre-turn) run.
  let start = 0
  for (let index = lastIndex; index >= 0; index--) {
    if (messages[index].kind === 'user') {
      start = index + 1
      break
    }
  }

  return messages.map((message, index) => {
    if (index < start || message.kind !== 'assistant') return message
    const stamped = stampRow(settlePendingToolCalls(message))
    return index === lastIndex ? { ...stamped, open: false } : stamped
  })
}
