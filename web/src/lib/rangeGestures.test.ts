import { describe, it, expect } from 'vitest'
import { MIN_RANGE_MS, panBy, rangeFromStrip, zoomAt } from './rangeGestures'

// #416 ticket 5: mouse wheel and drag on a desktop, pinch and drag on a phone, and the keyboard all change the one
// selection through this arithmetic (pure; the adapter only measures pixels). Ranges are ms from the drive's first point;
// null is the whole drive. Every expected value is written by hand. Invented values only.

const SPAN = 600_000 // a ten-minute drive

describe('#416 ticket 5: zooming', () => {
  it('zooming in by 2 about a moment halves the range and keeps that moment where it was', () => {
    expect(zoomAt(null, SPAN, 300_000, 0.5)).toEqual({ from: 150_000, to: 450_000 })
    // the moment at a quarter of the range stays at a quarter
    expect(zoomAt({ from: 100_000, to: 500_000 }, SPAN, 200_000, 0.5)).toEqual({ from: 150_000, to: 350_000 })
  })

  it('zooming out past the drive is the whole drive', () => {
    expect(zoomAt({ from: 100_000, to: 500_000 }, SPAN, 300_000, 4)).toBeNull()
  })

  it('zooming out near an end slides the range inside the drive instead of cutting it', () => {
    expect(zoomAt({ from: 0, to: 100_000 }, SPAN, 0, 2)).toEqual({ from: 0, to: 200_000 })
  })

  it('a range never gets shorter than the smallest range', () => {
    const r = zoomAt({ from: 100_000, to: 110_000 }, SPAN, 105_000, 0.1)!
    expect(r.to - r.from).toBe(MIN_RANGE_MS)
    expect(r.from).toBe(105_000 - MIN_RANGE_MS / 2)
  })

  it('a drive with no span has no range', () => {
    expect(zoomAt(null, null, 0, 0.5)).toBeNull()
  })
})

describe('#416 ticket 5: panning', () => {
  it('a drag moves the range by the time dragged, keeping its length', () => {
    expect(panBy({ from: 100_000, to: 200_000 }, SPAN, 50_000)).toEqual({ from: 150_000, to: 250_000 })
    expect(panBy({ from: 100_000, to: 200_000 }, SPAN, -30_000)).toEqual({ from: 70_000, to: 170_000 })
  })

  it('stops at either end of the drive, keeping its length', () => {
    expect(panBy({ from: 100_000, to: 200_000 }, SPAN, -500_000)).toEqual({ from: 0, to: 100_000 })
    expect(panBy({ from: 100_000, to: 200_000 }, SPAN, 900_000)).toEqual({ from: 500_000, to: 600_000 })
  })

  it('the whole drive does not pan', () => {
    expect(panBy(null, SPAN, 50_000)).toBeNull()
  })
})

describe('#416 ticket 5: choosing a stretch on the strip', () => {
  it('a drag across the strip from one moment to another sets that range, either way round', () => {
    expect(rangeFromStrip(120_000, 240_000, SPAN)).toEqual({ from: 120_000, to: 240_000 })
    expect(rangeFromStrip(240_000, 120_000, SPAN)).toEqual({ from: 120_000, to: 240_000 })
  })

  it('a tap (a drag shorter than the smallest range) sets nothing', () => {
    expect(rangeFromStrip(120_000, 121_000, SPAN)).toBe('none')
  })

  it('is clamped to the drive, and a stretch covering it is the whole drive', () => {
    expect(rangeFromStrip(-10_000, 60_000, SPAN)).toEqual({ from: 0, to: 60_000 })
    expect(rangeFromStrip(-10_000, 700_000, SPAN)).toBeNull()
  })
})
