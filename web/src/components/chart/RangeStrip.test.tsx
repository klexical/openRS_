import { describe, it, expect, afterEach } from 'vitest'
import { render, cleanup, act } from '@testing-library/react'
import { useStore } from '../../store'
import { RangeStrip } from './RangeStrip'

// #416 ticket 5: the strip's pointer gestures write the one selection (lib/selection.ts). jsdom has no layout, so the
// strip is given a box: 1000 px wide for a 100 s drive, 1 px = 100 ms. The pointer is a plain event carrying clientX.

const SPAN = 100_000
function strip() {
  const { container } = render(<RangeStrip spec={null} spanMs={SPAN} />)
  const el = container.querySelector('.a-strip-plot') as HTMLElement
  el.getBoundingClientRect = () => ({ left: 0, top: 0, width: 1000, height: 56, right: 1000, bottom: 56, x: 0, y: 0, toJSON: () => ({}) })
  return el
}
const fire = (el: HTMLElement, type: string, clientX: number) =>
  act(() => { el.dispatchEvent(new MouseEvent(type, { clientX, bubbles: true })) })
const selection = () => useStore.getState().selection

afterEach(() => { cleanup(); useStore.setState({ selection: { range: null, cursor: null } }) })

describe('#416 ticket 5: the strip by pointer', () => {
  it('a tap outside a range places the cursor and sets no range', () => {
    const el = strip()
    fire(el, 'pointerdown', 700); fire(el, 'pointerup', 700)
    expect(selection().cursor).toBe(70_000)
    expect(selection().range).toBeNull()
  })

  it('a tap inside the range\'s window places the cursor and leaves the range where it was', () => {
    act(() => { useStore.setState({ selection: { range: { from: 20_000, to: 40_000 }, cursor: null } }) })
    const el = strip()
    fire(el, 'pointerdown', 300); fire(el, 'pointerup', 300)
    expect(selection().cursor).toBe(30_000)
    expect(selection().range).toEqual({ from: 20_000, to: 40_000 })
  })

  it('a drag inside the window moves the range', () => {
    act(() => { useStore.setState({ selection: { range: { from: 20_000, to: 40_000 }, cursor: null } }) })
    const el = strip()
    fire(el, 'pointerdown', 300); fire(el, 'pointermove', 400); fire(el, 'pointerup', 400)
    expect(selection().range).toEqual({ from: 30_000, to: 50_000 })
  })
})
