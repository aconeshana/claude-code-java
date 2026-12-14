/** The right column's review, driven through the real vendored stores. */
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useLocale } from '../store/locale'
import { changesDiffAccess, changesDiffStore, changesSummaryStore } from '../store/changes'
import { reviewStore, reviewTabId, useReviewSeat } from '../store/review'
import { useFilePreviewSeat } from '../store/filePreview'
import { useSessions } from '../store/sessions'
import { useConversations } from '../store/conversations'
import { useRightSidebar } from '../store/rightSidebar'
import { layoutActions } from '../adapters/layout'
import { ChangedFiles } from '@vendor/ui-deliverables/ChangedFiles'
import { AppFrame } from './AppFrame'
import { RightPanel } from './RightPanel'

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

const SESSION = 'sess-review'
const TURN = 3
const PATH = 'src/App.tsx'

const SUMMARY = {
  turn: TURN,
  total: 1,
  added: 1,
  deleted: 1,
  files: [{ path: PATH, display: PATH, added: 1, deleted: 1 }],
}

const TEXT_DIFF = {
  kind: 'text',
  path: PATH,
  display: PATH,
  before: true,
  after: true,
  coarse: false,
  hunks: [{
    oldStart: 1, oldLines: 3, newStart: 1, newLines: 3,
    lines: [' import x', '-const a = 1', '+const a = 2', ' export y'],
  }],
}

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  globalThis.IS_REACT_ACT_ENVIRONMENT = true
  // The assertions read the copy, so the locale is pinned rather than left to
  // the environment's `navigator.languages`.
  useLocale.setState({ locale: 'zh' })
  // `reset()` is the store's own isolation lever: it abandons in-flight reads
  // and clears every cached state, so no case inherits another's answer.
  changesSummaryStore.reset()
  changesDiffStore.reset()
  reviewStore.actions.forget(reviewTabId(SESSION, TURN))
  // The launch token a real tab captures from its landing URL; the shared
  // `readAuthorized` helper refuses to read without one.
  sessionStorage.setItem('gateway-token', 'test-token')
  container = document.createElement('div')
  document.body.append(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => {
    root.unmount()
    useSessions.setState({ selectedSessionId: null })
    useReviewSeat.setState({ open: null })
    useFilePreviewSeat.setState({ preview: null })
    useRightSidebar.setState({ surfaces: {} })
  })
  vi.unstubAllGlobals()
  sessionStorage.removeItem('gateway-token')
  localStorage.clear()
  container.remove()
})

/**
 * Answer reads from a routing table keyed on the endpoint's extension segment.
 * A route that is absent answers 404, which is what an endpoint that no longer
 * serves the record does.
 */
function stubFetch(routes: Record<string, { status?: number; body?: unknown }>): void {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input)
    const endpoint = url.match(/\.(summary|diff|open)\b/)?.[1] ?? ''
    const route = routes[`.${endpoint}`] ?? { status: 404 }
    const status = route.status ?? 200
    return {
      ok: status >= 200 && status < 300,
      status,
      json: async () => route.body,
    } as Response
  }))
}

/** Mount the panel, then open this turn's review on it and settle both reads. */
async function openReview(index = 0): Promise<void> {
  await act(async () => { root.render(<RightPanel canShow viewportWidth={1440} width={432} />) })
  await act(async () => { useReviewSeat.getState().openReview(SESSION, TURN, index) })
}

/** Every drawn diff line, in document order. */
function diffLines(): HTMLElement[] {
  return [...container.querySelectorAll<HTMLElement>('[data-diff-line]')]
}

describe('RightPanel', () => {
  it('renders no panel while no review is open', async () => {
    await act(async () => { root.render(<RightPanel canShow viewportWidth={1440} width={432} />) })
    expect(container.querySelector('[data-right-panel]')).toBeNull()
  })

  // The frame solves eligibility and the track separately: a frame too narrow
  // to keep a 300px panel reports the opening but not the room, and the panel
  // stays out until the frame widens rather than render at zero width. The
  // opening itself survives, so widening brings the review back on its own.
  it('stays out while the frame has no room, keeping the opening', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })
    await act(async () => {
      root.render(<RightPanel canShow={false} viewportWidth={700} width={0} />)
    })
    await act(async () => { useReviewSeat.getState().openReview(SESSION, TURN, 0) })
    expect(container.querySelector('[data-right-panel]')).toBeNull()
    expect(useReviewSeat.getState().open?.turn).toBe(TURN)
  })

  it('draws the removed and added lines of each hunk', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })
    await openReview()
    const drawn = diffLines()
    expect(drawn.length).toBeGreaterThan(0)
    expect(container.textContent).toContain('const a = 1')
    expect(container.textContent).toContain('const a = 2')
  })

  it('heads each hunk with its @@ header', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })
    await openReview()
    expect(container.querySelector('[data-diff-hunk-header]')?.textContent).toContain('@@')
  })

  it('states that a hunkless text diff has identical sides', async () => {
    stubFetch({
      '.summary': { body: SUMMARY },
      '.diff': { body: { ...TEXT_DIFF, hunks: [] } },
    })
    await openReview()
    expect(container.querySelector('[data-diff-note]')?.textContent).toContain('两侧内容相同')
  })

  it('names a created file from its before flag', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: { ...TEXT_DIFF, before: false } } })
    await openReview()
    expect(container.querySelector('[data-diff-note]')?.textContent).toContain('本轮新建的文件')
  })

  it('names a deleted file from its after flag', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: { ...TEXT_DIFF, after: false } } })
    await openReview()
    expect(container.querySelector('[data-diff-note]')?.textContent).toContain('本轮删除的文件')
  })

  it('says a coarse comparison is a whole-file replacement', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: { ...TEXT_DIFF, coarse: true } } })
    await openReview()
    expect(container.querySelector('[data-diff-coarse]')).not.toBeNull()
  })

  it('reports a binary file as a notice instead of an empty diff', async () => {
    stubFetch({
      '.summary': { body: { ...SUMMARY, files: [{ ...SUMMARY.files[0], binary: true }] } },
      '.diff': { body: { kind: 'binary', path: PATH, display: PATH } },
    })
    await openReview()
    expect(container.textContent).toContain('二进制文件，无法显示改动')
    expect(diffLines().length).toBe(0)
  })

  it('reports an oversized file as a notice instead of an empty diff', async () => {
    stubFetch({
      '.summary': { body: { ...SUMMARY, files: [{ ...SUMMARY.files[0], oversized: true }] } },
      '.diff': { body: { kind: 'oversized', path: PATH, display: PATH } },
    })
    await openReview()
    expect(container.textContent).toContain('文件过大，无法显示改动')
    expect(diffLines().length).toBe(0)
  })

  it('reports a failed comparison as an error it offers to retry', async () => {
    // The comparison endpoint fails while the summary serves. 500 is not
    // "gone": the diff store publishes `error`, the one state a later request
    // replaces, so the viewer keeps the file list and offers the retry.
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { status: 500 } })
    await openReview()
    expect(container.textContent).toContain('无法读取改动')
    expect(container.querySelector('[data-review-file]')).not.toBeNull()
  })

  it('says the turn is gone when the summary itself is unavailable', async () => {
    // The summary store maps every failure, 404 and 500 alike, onto `missing`:
    // without a file list there is nothing to compare, so no read is attempted
    // and the tab reports the turn as unavailable rather than an empty viewer.
    stubFetch({ '.summary': { status: 404 }, '.diff': { body: TEXT_DIFF } })
    await openReview()
    expect(container.textContent).toContain('这轮改动的内容已不可用')
    expect(container.querySelector('[data-review-file]')).toBeNull()
  })

  it('degrades rather than throwing on a diff the guards reject', async () => {
    // The white-screen shape: a body that parses but is not drawable. The
    // guard must turn it into `error` inside the store, so the renderer never
    // reaches for a `hunks` field that is not there.
    stubFetch({
      '.summary': { body: SUMMARY },
      '.diff': { body: { kind: 'text', path: PATH, display: PATH, hunks: [{ lines: ['+x'] }] } },
    })
    await openReview()
    expect(container.textContent).toContain('无法读取改动')
    expect(diffLines().length).toBe(0)
  })

  it('shows the turn selector even before any file has a comparison', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { status: 404 } })
    await openReview()
    expect(container.querySelector('[data-review-file]')?.getAttribute('title')).toBe(PATH)
  })
})

describe('RightPanel review and preview', () => {
  beforeEach(() => {
    useFilePreviewSeat.setState({ preview: null })
  })

  it('opens a file preview over the review and keeps the review mounted beneath it', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF }, '.file': { status: 404 } })
    await openReview()
    expect(diffLines().length).toBeGreaterThan(0)
    await act(async () => { useFilePreviewSeat.getState().openPreview(SESSION, PATH) })
    expect(container.querySelector('[data-file-preview]')).not.toBeNull()
    const reviewWrap = container.querySelector<HTMLElement>('[data-right-panel] > div[hidden]')
    expect(reviewWrap).not.toBeNull()
    expect(useReviewSeat.getState().open?.turn).toBe(TURN)
  })

  it('returns to the same review when the preview closes', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF }, '.file': { status: 404 } })
    await openReview()
    await act(async () => { useFilePreviewSeat.getState().openPreview(SESSION, PATH) })
    await act(async () => { useFilePreviewSeat.getState().closePreview() })
    expect(container.querySelector('[data-file-preview]')).toBeNull()
    expect(useReviewSeat.getState().open?.turn).toBe(TURN)
    expect(diffLines().length).toBeGreaterThan(0)
  })

  it('opens the real 1-based turn number rather than assistant step count from the guide tab', async () => {
    const requestedUrls: string[] = []
    vi.stubGlobal('fetch', vi.fn((input: string | URL) => {
      const url = typeof input === 'string' ? input : input.toString()
      requestedUrls.push(url)
      return Promise.resolve(new Response(JSON.stringify({ ...SUMMARY, turn: 2 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }))
    }))

    const guideSession = 'sess-guide-turn'
    useReviewSeat.setState({ open: null })
    useSessions.setState({ selectedSessionId: guideSession })
    useConversations.setState({
      conversations: {
        [guideSession]: {
          messages: [
            { id: 'u1', kind: 'user', text: 'first', images: [] },
            { id: 'a1', kind: 'assistant', open: false, textBlocks: ['step 1'], thinkingBlocks: [], toolCalls: [] },
            { id: 'a2', kind: 'assistant', open: false, textBlocks: ['step 2'], thinkingBlocks: [], toolCalls: [], turn: 1 },
            { id: 'u2', kind: 'user', text: 'second', images: [] },
            { id: 'a3', kind: 'assistant', open: false, textBlocks: ['step 3'], thinkingBlocks: [], toolCalls: [] },
            { id: 'a4', kind: 'assistant', open: false, textBlocks: ['step 4'], thinkingBlocks: [], toolCalls: [] },
            { id: 'a5', kind: 'assistant', open: false, textBlocks: ['done'], thinkingBlocks: [], toolCalls: [], turn: 2 },
          ],
          lastFrameId: 0,
          turnRunning: false,
          lastError: null,
        },
      },
    })
    useRightSidebar.getState().ensure(guideSession)
    useRightSidebar.getState().expand(guideSession)
    await act(async () => {
      root.render(<RightPanel canShow viewportWidth={1440} width={432} />)
    })

    const reviewBtn = Array.from(container.querySelectorAll('button'))
      .find((btn) => btn.textContent?.includes('改动评审'))
    expect(reviewBtn).toBeDefined()
    await act(async () => {
      reviewBtn!.click()
    })

    expect(requestedUrls.some((u) => u.includes('turn=2'))).toBe(true)
    expect(requestedUrls.some((u) => u.includes('turn=5'))).toBe(false)
    expect(useRightSidebar.getState().surfaces[guideSession]?.state.expanded).toBe(true)
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
  })

  it('keeps the right dock expanded and renders diff when clicking ChangedFiles in a selected session', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })

    const dockedSession = 'sess-docked-click'
    useSessions.setState({ selectedSessionId: dockedSession })
    useReviewSeat.setState({ open: null })
    useRightSidebar.setState({ surfaces: {} })
    layoutActions.setViewportWidth(1440)

    await act(async () => {
      root.render(
        <AppFrame sidebar={<div>sidebar</div>} right={(owner) => <RightPanel {...owner} />}>
          <ChangedFiles
            changes={SUMMARY}
            sessionId={dockedSession}
            openReview={(idx) => { useReviewSeat.getState().openReview(dockedSession, TURN, idx) }}
            diff={changesDiffAccess}
            t={(k) => k}
          />
        </AppFrame>,
      )
    })

    const headerBtn = container.querySelector<HTMLButtonElement>('[data-changed-files] button')
    expect(headerBtn).not.toBeNull()

    await act(async () => {
      headerBtn!.click()
    })

    const surface = useRightSidebar.getState().surfaces[dockedSession]
    expect(surface?.state.expanded).toBe(true)
    expect(Object.values(surface?.state.tabs ?? {}).some((tab) => tab.kind === 'review')).toBe(true)
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
    expect(container.querySelector('[data-changes-review]')).not.toBeNull()
    expect(diffLines().length).toBeGreaterThan(0)
    expect(container.firstElementChild?.getAttribute('data-rightbar-collapsed')).toBeNull()

    // Collapsing and re-expanding must not drop the review tab via ReviewTab's unmount effect.
    await act(async () => { useRightSidebar.getState().collapse(dockedSession) })
    await act(async () => { useRightSidebar.getState().expand(dockedSession) })
    const afterReopen = useRightSidebar.getState().surfaces[dockedSession]
    expect(afterReopen?.state.expanded).toBe(true)
    expect(Object.values(afterReopen?.state.tabs ?? {}).some((tab) => tab.kind === 'review')).toBe(true)
    expect(container.querySelector('[data-changes-review]')).not.toBeNull()
  })

  it('clears useReviewSeat when the review tab is closed from the dock', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })

    const dockedSession = 'sess-close-tab'
    useSessions.setState({ selectedSessionId: dockedSession })
    useReviewSeat.setState({ open: null })
    useRightSidebar.setState({ surfaces: {} })
    layoutActions.setViewportWidth(1440)

    await act(async () => {
      root.render(<RightPanel canShow viewportWidth={1440} width={432} />)
    })
    await act(async () => {
      useReviewSeat.getState().openReview(dockedSession, TURN, 0)
    })

    const surface = useRightSidebar.getState().surfaces[dockedSession]
    const reviewTab = Object.values(surface?.state.tabs ?? {}).find((t) => t.kind === 'review')
    expect(reviewTab).toBeDefined()
    expect(useReviewSeat.getState().open?.turn).toBe(TURN)

    await act(async () => {
      useRightSidebar.getState().closeTab(dockedSession, reviewTab!.id)
    })

    expect(useReviewSeat.getState().open).toBeNull()
  })

  it('clears useReviewSeat when leaving a session for a new conversation', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })

    const dockedSession = 'sess-leave-to-home'
    useSessions.setState({ selectedSessionId: dockedSession })
    useReviewSeat.setState({ open: null })
    useRightSidebar.setState({ surfaces: {} })
    layoutActions.setViewportWidth(1440)

    await act(async () => {
      root.render(<RightPanel canShow viewportWidth={1440} width={432} />)
    })
    await act(async () => {
      useReviewSeat.getState().openReview(dockedSession, TURN, 0)
    })
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()

    await act(async () => {
      useSessions.setState({ selectedSessionId: null })
    })

    expect(useReviewSeat.getState().open).toBeNull()
    expect(container.querySelector('[data-right-panel]')).toBeNull()
  })

  it('navigates to a different file when reopening a closed review tab on the same turn (High #1)', async () => {
    const PATH_B = 'src/Other.tsx'
    const MULTI_SUMMARY = {
      turn: TURN,
      total: 2,
      added: 2,
      deleted: 1,
      files: [
        { path: PATH, display: PATH, added: 1, deleted: 1 },
        { path: PATH_B, display: PATH_B, added: 1, deleted: 0 },
      ],
    }
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.includes('.summary')) {
        return { ok: true, status: 200, json: async () => MULTI_SUMMARY } as Response
      }
      const path = url.includes('Other.tsx') ? PATH_B : PATH
      return {
        ok: true,
        status: 200,
        json: async () => ({ ...TEXT_DIFF, path, display: path }),
      } as Response
    }))

    const multiSession = 'sess-reopen-file'
    reviewStore.actions.forget(reviewTabId(multiSession, TURN))
    useSessions.setState({ selectedSessionId: multiSession })
    useReviewSeat.setState({ open: null })
    useRightSidebar.setState({ surfaces: {} })
    layoutActions.setViewportWidth(1440)

    await act(async () => {
      root.render(<RightPanel canShow viewportWidth={1440} width={432} />)
    })

    // 1. Open file #0
    await act(async () => { useReviewSeat.getState().openReview(multiSession, TURN, 0) })
    expect(container.querySelector('[data-review-file]')?.getAttribute('data-review-file')).toBe(PATH)

    // 2. Close review tab from the dock (clears useReviewSeat.open while keeping reviewStore bucket)
    const tab = Object.values(useRightSidebar.getState().surfaces[multiSession]?.state.tabs ?? {})
      .find((t) => t.kind === 'review')
    expect(tab).toBeDefined()
    await act(async () => { useRightSidebar.getState().closeTab(multiSession, tab!.id) })
    expect(useReviewSeat.getState().open).toBeNull()

    // 3. Reopen the same turn on file #1 — must land on PATH_B, not stay stuck on PATH
    await act(async () => { useReviewSeat.getState().openReview(multiSession, TURN, 1) })
    expect(container.querySelector('[data-review-file]')?.getAttribute('data-review-file')).toBe(PATH_B)
  })

  it('preserves standalone openReview across narrow-resize hide and widen restore (Medium #3)', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })
    await openReview()
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()

    // Narrow viewport unmounts the standalone panel — must NOT wipe useReviewSeat.open via unmount effect.
    await act(async () => {
      root.render(<RightPanel canShow={false} viewportWidth={700} width={0} />)
    })
    expect(container.querySelector('[data-right-panel]')).toBeNull()
    expect(useReviewSeat.getState().open?.turn).toBe(TURN)

    // Widening restores the review automatically.
    await act(async () => {
      root.render(<RightPanel canShow viewportWidth={1440} width={432} />)
    })
    expect(container.querySelector('[data-right-panel]')).not.toBeNull()
    expect(diffLines().length).toBeGreaterThan(0)
  })

  it('clears useReviewSeat synchronously on clearSelection with zero standalone flash (Medium #4)', async () => {
    stubFetch({ '.summary': { body: SUMMARY }, '.diff': { body: TEXT_DIFF } })
    const dockedSession = 'sess-sync-clear'
    useSessions.setState({ selectedSessionId: dockedSession })
    useRightSidebar.setState({ surfaces: {} })

    await act(async () => {
      root.render(<RightPanel canShow viewportWidth={1440} width={432} />)
    })
    await act(async () => { useReviewSeat.getState().openReview(dockedSession, TURN, 0) })
    expect(useReviewSeat.getState().open?.sessionId).toBe(dockedSession)

    // Synchronous check immediately after clearSelection (before any React effect runs).
    await act(async () => {
      useFilePreviewSeat.getState().openPreview(dockedSession, PATH)
      expect(useFilePreviewSeat.getState().preview?.sessionId).toBe(dockedSession)
      useSessions.getState().clearSelection()
      expect(useReviewSeat.getState().open).toBeNull()
      expect(useFilePreviewSeat.getState().preview).toBeNull()
    })
    expect(container.querySelector('[data-right-panel]')).toBeNull()
  })
})
