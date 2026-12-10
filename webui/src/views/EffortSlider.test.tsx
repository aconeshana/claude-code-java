import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { EffortSlider } from './EffortSlider'

declare global {
  // eslint-disable-next-line no-var -- React's act() environment flag
  var IS_REACT_ACT_ENVIRONMENT: boolean | undefined
}

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  globalThis.IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.append(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => { root.unmount() })
  container.remove()
})

describe('EffortSlider', () => {
  it('ignores pointermove with buttons=1 when drag did not start on the slider', () => {
    const onChange = vi.fn()
    act(() => {
      root.render(
        <EffortSlider
          choices={['auto', 'low', 'medium', 'high', 'max']}
          value="auto"
          onChange={onChange}
        />,
      )
    })

    const slider = container.querySelector<HTMLElement>('[role="slider"]')
    expect(slider).not.toBeNull()
    vi.spyOn(slider!, 'getBoundingClientRect').mockReturnValue({
      left: 0,
      top: 0,
      right: 200,
      bottom: 28,
      width: 200,
      height: 28,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    })

    // Simulates dragging a textarea resize handle from above across the slider.
    act(() => {
      slider!.dispatchEvent(new PointerEvent('pointermove', {
        bubbles: true,
        buttons: 1,
        clientX: 195,
      }))
    })

    expect(onChange).not.toHaveBeenCalled()
  })

  it('updates value when pointerdown starts on the slider and drags', () => {
    const onChange = vi.fn()
    act(() => {
      root.render(
        <EffortSlider
          choices={['auto', 'low', 'medium', 'high', 'max']}
          value="auto"
          onChange={onChange}
        />,
      )
    })

    const slider = container.querySelector<HTMLElement>('[role="slider"]')!
    slider.setPointerCapture = vi.fn()
    vi.spyOn(slider, 'getBoundingClientRect').mockReturnValue({
      left: 0,
      top: 0,
      right: 200,
      bottom: 28,
      width: 200,
      height: 28,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    })

    act(() => {
      slider.dispatchEvent(new PointerEvent('pointerdown', {
        bubbles: true,
        button: 0,
        buttons: 1,
        pointerId: 1,
        clientX: 100,
      }))
    })
    expect(onChange).toHaveBeenCalledWith('medium')

    act(() => {
      slider.dispatchEvent(new PointerEvent('pointermove', {
        bubbles: true,
        buttons: 1,
        pointerId: 1,
        clientX: 195,
      }))
    })
    expect(onChange).toHaveBeenCalledWith('max')
  })
})
