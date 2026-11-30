import { describe, it, expect } from 'vitest'
import { spanShortGaps, type GapPx } from './spanShortGaps'

// #667 review nit: the refiner turns uPlot's gap pixels back into drive time through the plot's left edge and the
// device pixel ratio, and was checked only by a screenshot. A fake plot pins it: its x axis runs 100 ms per CSS pixel
// from the plot's left edge, which sits 20 canvas pixels in. Invented values only.
const plot = { bbox: { left: 20, top: 0, width: 800, height: 300 }, posToVal: (css: number) => css * 100 }

function kept(pxRatio: number, ms: number, gaps: GapPx[]): GapPx[] {
  return spanShortGaps(pxRatio, ms)(plot, 1, 0, 10, gaps)
}

describe('#416 ticket 7: a polled line is drawn across short runs of no reading', () => {
  it('a run up to spanGapsMs is drawn across; a longer one stays a break', () => {
    // at pxRatio 2: 100 canvas px = 50 CSS px = 5,000 ms; 102 canvas px = 5,100 ms
    expect(kept(2, 5000, [[20, 120], [220, 322]])).toEqual([[220, 322]])
  })
  it('reads the device pixel ratio: the same pixels at ratio 1 are twice the time', () => {
    // at pxRatio 1: 50 canvas px = 5,000 ms, 51 canvas px = 5,100 ms
    expect(kept(1, 5000, [[20, 70], [100, 151]])).toEqual([[100, 151]])
    expect(kept(1, 5000, [[20, 120]])).toEqual([[20, 120]])
  })
  it('measures from the plot left edge, so a gap is the same time wherever it sits', () => {
    expect(kept(2, 5000, [[20, 120], [700, 800]])).toEqual([])
  })
})
