import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { IconChevronDownOutline14 } from '@primitives'
import type { ConversationState, ToolCallState } from '../store/conversations'
import { buildChatFlowEntries } from '../store/stepGroups'
import { deriveTurnProcessView, openTurnsOf, useTurnProcess } from '../store/turnProcess'
import { useTranscriptView } from '../store/transcriptView'
import { useSpinnerVerbs } from '../store/spinnerVerbs'
import { withStreamingDraft } from '../store/streamingDraft'
import { STATS_NS, statsDicts } from '../i18n/dictionaries/stats'
import { useTranslate } from '../i18n/useTranslate'
import { RunningStatus } from '@vendor/dsh-running-status/RunningStatus.tsx'
import { StepProcessGroup } from './StepProcessGroup'
import { STEP_PROCESS_NS, stepProcessDicts } from '@vendor/dsh-step-process/locales'
import vendorCss from '@chat-styles/ChatView.module.css'
import localCss from '../styles/ChatView.local.module.css'
import { mergeCssModules } from '../styles/mergeCssModules'

const css = mergeCssModules(vendorCss, localCss)
import { MessageItem } from './MessageItem'
import { TurnProcessControl } from './TurnProcessControl'
import { collectTurnDeliverables } from './turnDeliverables'
import { runningVerb } from './runningVerb'

/**
 * Transcript scrollport over the vendored dsh ChatView styles. Follow
 * behavior is the simplified v1: stick to the bottom while the reader is
 * within the follow threshold of the end, surfacing a back-to-bottom control
 * once they scroll away from it.
 */
export function ChatView(
  { conversation, sessionId }: {
    conversation: ConversationState | undefined
    sessionId: string | null
  },
) {
  const scrollRef = useRef<HTMLDivElement>(null)
  const followingRef = useRef(true)
  const [following, setFollowing] = useState(true)
  const setOpen = useTurnProcess((state) => state.setOpen)
  const openTurns = useTurnProcess((state) => openTurnsOf(state, sessionId))
  // The derivation reads the transcript mode and folded-replies preference too,
  // so the view must re-derive when either flips — and the memo must depend on
  // them, or a settings toggle would not repaint.
  const transcriptMode = useTranscriptView((state) => state.mode)
  const foldedReplies = useTranscriptView((state) => state.foldedReplies)
  const chatT = useTranslate(STATS_NS, statsDicts)
  const stepProcessT = useTranslate(STEP_PROCESS_NS, stepProcessDicts)
  const verbs = useSpinnerVerbs((state) => state.vocabulary)
  const loadVerbs = useSpinnerVerbs((state) => state.load)
  useEffect(() => { void loadVerbs() }, [loadVerbs])
  // Keyed on the substrate the derivation actually reads, NOT on the
  // conversation object: the reduction returns a fresh conversation (and a
  // fresh messages array) on every streamed block, so a `conversation` key
  // is dead during streaming. `deriveTurnProcessView` memoizes each turn
  // internally, so the re-run this key admits re-specs the active turn only.
  const foldView = useMemo(
    () => deriveTurnProcessView(conversation, openTurns),
    // eslint-disable-next-line react-hooks/exhaustive-deps -- transcriptMode and foldedReplies are read inside the derivation
    [conversation?.messages, conversation?.turnRunning, openTurns, transcriptMode, foldedReplies],
  )

  useEffect(() => {
    followingRef.current = true
    setFollowing(true)
  }, [sessionId])

  useEffect(() => {
    const scroller = scrollRef.current
    if (scroller == null || !followingRef.current) return
    scroller.scrollTop = scroller.scrollHeight
  })

  const onScroll = (): void => {
    const scroller = scrollRef.current
    if (scroller == null) return
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight
    const next = distance <= 64
    followingRef.current = next
    setFollowing(next)
  }

  const scrollToBottom = useCallback((): void => {
    const scroller = scrollRef.current
    if (scroller == null) return
    if (typeof scroller.scrollTo === 'function') {
      scroller.scrollTo({ top: scroller.scrollHeight, behavior: 'smooth' })
    } else {
      scroller.scrollTop = scroller.scrollHeight
    }
    followingRef.current = true
    setFollowing(true)
  }, [])

  // Maps TUI's scroll:bottom (Ctrl+End) to the Web UI back-to-bottom action.
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent): void => {
      if (event.ctrlKey && event.key === 'End' && !followingRef.current) {
        event.preventDefault()
        scrollToBottom()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => { window.removeEventListener('keydown', onKeyDown) }
  }, [scrollToBottom])

  // A beforematch on a hidden member reveals that node alone in the DOM;
  // flip the owning group's open state too, so the control reflects it and
  // sibling members unhide with it (upstream's shared-group reveal). React
  // 18's typings carry no onBeforeMatch, so this is a native listener.
  useEffect(() => {
    const scroller = scrollRef.current
    if (scroller == null) return
    const onBeforeMatch = (event: Event): void => {
      const target = event.target as HTMLElement | null
      const member = target?.closest('[data-turn-process-member]') ?? null
      if (member == null) return
      const turn = Number(member.getAttribute('data-turn-process-member'))
      if (Number.isFinite(turn)) setOpen(sessionId, turn, true)
    }
    scroller.addEventListener('beforematch', onBeforeMatch)
    return () => { scroller.removeEventListener('beforematch', onBeforeMatch) }
  }, [setOpen, sessionId])

  const messages = conversation?.messages ?? []
  const draft = conversation?.streaming
  const rendered = useMemo(() => withStreamingDraft(messages, draft), [messages, draft])
  const flowEntries = useMemo(
    () => buildChatFlowEntries(rendered, conversation?.turnRunning === true, foldView.inlineReasoningAnswers),
    [rendered, conversation?.turnRunning, foldView.inlineReasoningAnswers],
  )
  const stepGroupingEnabled = transcriptMode === 'compact'

  const turnsWithDeliverables = useMemo(() => {
    const byTurn = new Map<number, readonly (readonly ToolCallState[])[]>()
    for (const message of messages) {
      if (message.kind !== 'assistant' || message.turn === undefined) continue
      const rows = byTurn.get(message.turn) ?? []
      byTurn.set(message.turn, [...rows, message.toolCalls])
    }
    const turns = new Set<number>()
    for (const [turn, rows] of byTurn) {
      if (collectTurnDeliverables(rows).length > 0) turns.add(turn)
    }
    return turns
    // The whole-turn aggregation reads every assistant row's tool calls, so a
    // completed tool on any row of any turn must re-derive.
    // eslint-disable-next-line react-hooks/exhaustive-deps -- keyed on the messages array identity the reducer rebuilds
  }, [messages])

  return (
    <div
      className={css.scroll}
      ref={scrollRef}
      onScroll={onScroll}
    >
      <div className={css.column}>
        {flowEntries.flatMap((entry) => {
          if (entry.kind === 'step-group') {
            const firstId = entry.items[0]?.message.id
            const outerTurn = firstId !== undefined ? foldView.memberTurns[firstId] : undefined
            const allMembers = outerTurn !== undefined && entry.items.every(
              (item) => (foldView.roles[item.message.id] === 'member'
                || foldView.roles[item.message.id] === 'reply')
                && foldView.memberTurns[item.message.id] === outerTurn,
            )
            const outerHidden = allMembers && !foldView.expandedTurns.has(outerTurn)
            return [
              <div
                key={entry.key}
                className={css.flowItem}
                data-chat-flow-kind="step-process"
                data-turn-process-member={allMembers ? String(outerTurn) : undefined}
                hidden={outerHidden ? ('until-found' as unknown as boolean) : undefined}
              >
                <StepProcessGroup
                  groupKey={entry.key}
                  turn={entry.turn}
                  closed={entry.closed}
                  grouped={stepGroupingEnabled}
                  liveProcessDetail
                  summary={entry.summary}
                  t={stepProcessT}
                  outerHidden={outerHidden}
                  outerTurn={allMembers ? outerTurn : undefined}
                >
                  {entry.items.map((item) => (
                    <div key={`${item.message.id}:${item.part}`} data-chat-flow-key={item.message.id}>
                      <MessageItem
                        message={item.message}
                        part={item.part}
                        hideReasoning={false}
                        showTail={false}
                        sessionId={sessionId}
                      />
                    </div>
                  ))}
                </StepProcessGroup>
              </div>,
            ]
          }

          const { message, index, part } = entry
          const role = foldView.roles[message.id]
          const controlTurn = foldView.controlTurns[message.id]
          const rows = []
          const memberTurn = foldView.memberTurns[message.id]
          const collapsed = role === 'member' && memberTurn !== undefined
            && !foldView.expandedTurns.has(memberTurn)
          let lastUserPrompt: string | undefined
          let lastUserMessageId: string | undefined
          for (let i = index - 1; i >= 0; i -= 1) {
            const prev = rendered[i]
            if (prev?.kind === 'user' && prev.text.trim() !== '') {
              lastUserPrompt = prev.text
              lastUserMessageId = prev.id
              break
            }
          }
          rows.push(
            <div
              key={entry.key}
              className={css.flowItem}
              data-chat-flow-kind={message.kind === 'user' ? 'user' : 'assistant'}
              data-turn-process-member={memberTurn !== undefined ? String(memberTurn) : undefined}
              data-turn-process-answer={foldView.compactAnswers.has(message.id) ? '' : undefined}
              hidden={collapsed ? ('until-found' as unknown as boolean) : undefined}
            >
              <MessageItem
                message={message}
                part={part}
                hideReasoning={foldView.inlineReasoningAnswers.has(message.id)}
                showTail={foldView.tailAnchors.has(message.id)}
                changesTurn={foldView.tailAnchorTurns[message.id] !== undefined
                  && turnsWithDeliverables.has(foldView.tailAnchorTurns[message.id])
                  ? foldView.tailAnchorTurns[message.id]
                  : undefined}
                sessionId={sessionId}
                retryPrompt={lastUserPrompt}
                retryUserMessageId={lastUserMessageId}
              />
            </div>,
          )
          // The turn-process fold control is anchored on the user row that starts
          // the turn, so it must render AFTER the user prompt bubble (directly
          // above the assistant's folded steps / final answer).
          if (controlTurn !== undefined && foldView.counts[message.id] !== undefined) {
            rows.push(
              <div key={`${message.id}-process`} className={css.flowItem} data-chat-flow-kind="turn-process">
                <TurnProcessControl
                  turn={controlTurn}
                  counts={foldView.counts[message.id]}
                  open={foldView.expandedTurns.has(controlTurn)}
                  onToggle={(open) => { setOpen(sessionId, controlTurn, open) }}
                />
              </div>,
            )
          }
          return rows
        })}
        {conversation != null && conversation.turnRunning && (
          <RunningStatus
            key="running"
            startTime={conversation.turnStartedAt}
            paused={false}
            verb={conversation.status === 'compacting'
              ? chatT('chat.compacting')
              : runningVerb(verbs, messages, conversation.turnStartedAt)}
            t={chatT}
          />
        )}
        {conversation != null && conversation.lastError != null && (
          <div className={css.openError}>{conversation.lastError}</div>
        )}
        {!following && messages.length > 0 && (
          <div className={css.toBottomSlot}>
            <button
              type="button"
              className={css.toBottom}
              onClick={scrollToBottom}
              aria-label="回到底部"
              title="回到底部 (Ctrl+End)"
            >
              <IconChevronDownOutline14 />
            </button>
          </div>
        )}
      </div>
    </div>
  )
}
