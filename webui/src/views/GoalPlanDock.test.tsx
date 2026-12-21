import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useGoalPlanDock } from '../store/goalPlanDock'
import { GoalDockCard } from './GoalPlanDock'

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  globalThis.IS_REACT_ACT_ENVIRONMENT = true
  localStorage.clear()
  useGoalPlanDock.getState().resetAll()
  container = document.createElement('div')
  document.body.append(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => { root.unmount() })
  container.remove()
  useGoalPlanDock.getState().resetAll()
})

describe('GoalDockCard backend synchronization', () => {
  it('dismisses an already-completed goal card without sending a duplicate /goal clear turn', async () => {
    const onSyncBackendCommand = vi.fn()
    useGoalPlanDock.getState().setGoal('sess-done', 'Ship 0.3.19')
    useGoalPlanDock.getState().completeGoal('sess-done')

    await act(async () => {
      root.render(
        <GoalDockCard
          sessionId="sess-done"
          onSyncBackendCommand={onSyncBackendCommand}
        />,
      )
      await Promise.resolve()
    })

    const closeBtn = container.querySelector<HTMLButtonElement>('[data-goal-action="close"]')
    expect(closeBtn).not.toBeNull()
    await act(async () => {
      closeBtn!.click()
      await Promise.resolve()
    })

    expect(useGoalPlanDock.getState().goals['sess-done']).toBeUndefined()
    expect(onSyncBackendCommand).not.toHaveBeenCalled()
  })

  it('sends /goal clear when closing an active goal card', async () => {
    const onSyncBackendCommand = vi.fn()
    useGoalPlanDock.getState().setGoal('sess-active', 'Fix all regressions')

    await act(async () => {
      root.render(
        <GoalDockCard
          sessionId="sess-active"
          onSyncBackendCommand={onSyncBackendCommand}
        />,
      )
      await Promise.resolve()
    })

    const closeBtn = container.querySelector<HTMLButtonElement>('[data-goal-action="close"]')
    expect(closeBtn).not.toBeNull()
    await act(async () => {
      closeBtn!.click()
      await Promise.resolve()
    })

    expect(useGoalPlanDock.getState().goals['sess-active']).toBeUndefined()
    expect(onSyncBackendCommand).toHaveBeenCalledTimes(1)
    expect(onSyncBackendCommand).toHaveBeenCalledWith('/goal clear')
  })

  it('synchronizes backend /goal clear and /goal <condition> when toggling completion status', async () => {
    const onSyncBackendCommand = vi.fn()
    useGoalPlanDock.getState().setGoal('sess-toggle', 'Verify end-to-end flow')

    await act(async () => {
      root.render(
        <GoalDockCard
          sessionId="sess-toggle"
          onSyncBackendCommand={onSyncBackendCommand}
        />,
      )
      await Promise.resolve()
    })

    const toggleBtn = container.querySelector<HTMLButtonElement>('[data-goal-action="toggle-complete"]')
    expect(toggleBtn).not.toBeNull()

    // Active -> Completed must clear backend activeGoal so StopConditionEvaluator stops blocking turns.
    await act(async () => {
      toggleBtn!.click()
      await Promise.resolve()
    })
    expect(useGoalPlanDock.getState().goals['sess-toggle']?.status).toBe('completed')
    expect(onSyncBackendCommand).toHaveBeenLastCalledWith('/goal clear')

    // Completed -> Active must re-install the goal on the backend.
    await act(async () => {
      toggleBtn!.click()
      await Promise.resolve()
    })
    expect(useGoalPlanDock.getState().goals['sess-toggle']?.status).toBe('active')
    expect(onSyncBackendCommand).toHaveBeenLastCalledWith('/goal Verify end-to-end flow')
    expect(onSyncBackendCommand).toHaveBeenCalledTimes(2)
  })
})
