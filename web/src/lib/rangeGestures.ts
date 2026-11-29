// How a gesture changes the page's range (#416 ticket 5): wheel and pinch zoom about a moment, a drag pans, a drag
// across the range strip picks a stretch, and the keyboard does the same in steps. Pure arithmetic in ms from the
// drive's first point; null is the whole drive (lib/selection.ts). The chart adapter turns pixels into moments and
// writes the result through setRange.
import { clampRange, type TimeRange } from './selection'

/** The shortest range a gesture makes: ten seconds, about ten samples at the recorder's 1 Hz. */
export const MIN_RANGE_MS = 10_000

/**
 * [range] zoomed by [factor] about [at] (factor < 1 zooms in): [at] keeps its place within the range. Never shorter than
 * [MIN_RANGE_MS]; slid back inside the drive at either end; the whole drive once it covers it.
 */
export function zoomAt(range: TimeRange | null, spanMs: number | null, at: number, factor: number): TimeRange | null {
  if (spanMs === null) return null
  const r = range ?? { from: 0, to: spanMs }
  const len = Math.min(spanMs, Math.max(MIN_RANGE_MS, (r.to - r.from) * factor))
  if (len >= spanMs) return null
  const share = r.to > r.from ? (at - r.from) / (r.to - r.from) : 0.5
  return slideInside(at - share * len, len, spanMs)
}

/** [range] moved by [deltaMs], keeping its length and stopping at the drive's ends. The whole drive does not move. */
export function panBy(range: TimeRange | null, spanMs: number | null, deltaMs: number): TimeRange | null {
  if (!range || spanMs === null) return range
  return slideInside(range.from + deltaMs, range.to - range.from, spanMs)
}

/**
 * The stretch a drag across the strip picks, from [a] to [b] in either order, clamped to the drive. 'none' for a drag
 * shorter than [MIN_RANGE_MS] (a tap): the range stays as it was.
 */
export function rangeFromStrip(a: number, b: number, spanMs: number | null): TimeRange | null | 'none' {
  const from = Math.min(a, b), to = Math.max(a, b)
  if (to - from < MIN_RANGE_MS) return 'none'
  return clampRange({ from, to }, spanMs)
}

function slideInside(from: number, len: number, spanMs: number): TimeRange | null {
  const start = Math.min(Math.max(0, from), spanMs - len)
  return clampRange({ from: start, to: start + len }, spanMs)
}
