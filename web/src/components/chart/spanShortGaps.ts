// A polled series' gap refiner (lib/chartSpec.ts, spanGapsMs), kept out of DriveChart so it can be tested without a
// canvas (#667 review). Only the uPlot type is named here; engine.ts stays the one place that loads uPlot.
import type { UPlot } from './engine'

/** uPlot's gap pixels: [from, to] on the canvas, from the reading before a run of no reading to the reading after it. */
export type GapPx = [number, number]

/**
 * uPlot hands each run of no reading as canvas pixels from the reading before it to the reading after it; a run that
 * spans no more than [ms] of drive time is drawn across (dropped from the gaps), a longer one stays a break in the line.
 * Canvas pixels are CSS pixels times [pxRatio], measured from the plot's left edge (`u.bbox.left`, canvas pixels too).
 */
export function spanShortGaps(pxRatio: number, ms: number) {
  return (u: Pick<UPlot, 'bbox' | 'posToVal'>, _s: number, _i0: number, _i1: number, gaps: GapPx[]): GapPx[] =>
    gaps.filter(([from, to]) => {
      const at = (px: number) => u.posToVal((px - u.bbox.left) / pxRatio, 'x')
      return at(to) - at(from) > ms
    })
}
