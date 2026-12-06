import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../api/types'
import { useQueuedMessages } from './queuedMessages'

describe('useQueuedMessages store', () => {
  beforeEach(() => {
    localStorage.clear()
    useQueuedMessages.getState().reset()
    vi.useFakeTimers()
  })

  afterEach(() => {
    useQueuedMessages.getState().reset()
    vi.useRealTimers()
  })

  it('flushes queued messages for a session (including background sessions) on turn completion', async () => {
    useQueuedMessages.getState().enqueue('sess-a', 'follow up 1')
    useQueuedMessages.getState().enqueue('sess-a', 'follow up 2')
    useQueuedMessages.getState().enqueue('sess-b', 'other session work')

    const submit = vi.fn().mockResolvedValue(undefined)
    await useQueuedMessages.getState().flush('sess-a', submit)

    expect(submit).toHaveBeenCalledTimes(1)
    expect(submit).toHaveBeenCalledWith('follow up 1\n\nfollow up 2', { fromQueue: true })
    expect(useQueuedMessages.getState().getItems('sess-a')).toEqual([])
    expect(useQueuedMessages.getState().getItems('sess-b')).toHaveLength(1)
  })

  it('re-queues and retries on HTTP 429 until the turn slot is released', async () => {
    useQueuedMessages.getState().enqueue('sess-a', 'retry me')

    const submit = vi.fn()
      .mockRejectedValueOnce(new ApiError(429, 'overloaded_error', 'busy'))
      .mockResolvedValueOnce(undefined)

    await useQueuedMessages.getState().flush('sess-a', submit)
    expect(submit).toHaveBeenCalledTimes(1)
    expect(useQueuedMessages.getState().getItems('sess-a')).toHaveLength(1)

    await vi.advanceTimersByTimeAsync(500)
    expect(submit).toHaveBeenCalledTimes(2)
    expect(useQueuedMessages.getState().getItems('sess-a')).toEqual([])
  })

  it('pauses auto-flush after user cancellation until a new item is queued or turn starts', async () => {
    useQueuedMessages.getState().enqueue('sess-a', 'held after cancel')
    useQueuedMessages.getState().markCancelled('sess-a')

    const submit = vi.fn().mockResolvedValue(undefined)
    await useQueuedMessages.getState().flush('sess-a', submit, { respectCancelPause: true })
    expect(submit).not.toHaveBeenCalled()
    expect(useQueuedMessages.getState().getItems('sess-a')).toHaveLength(1)

    useQueuedMessages.getState().clearCancelPause('sess-a')
    await useQueuedMessages.getState().flush('sess-a', submit, { respectCancelPause: true })
    expect(submit).toHaveBeenCalledTimes(1)
  })
})
