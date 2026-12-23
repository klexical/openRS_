// A chart described as data (#416 ticket 5; spec #389, "a drive's page depends on one selection module and one chart
// seam"). Views build these descriptions and one adapter (components/chart/) draws them: no view imports the chart engine
// (docs/adr/0002-sapphire-chart-engine-uplot.md). Values are in the unit the chart is labelled with, converted once here;
// a sample without a reading is null (a gap), and a genuine 0 stays 0 (lib/readings.ts).
import type { TripPoint } from '../types/session'
import type { TimeRange } from './selection'
import { numReading, showDuty } from './readings'
import { BOOST_SERIES, boostKeyOf, pressureIn } from './boost'
import { convertSpeed, speedUnit, type BoostUnit, type UnitSystem } from './units'

/** What a series is, so the adapter picks its colour from the fixed data colours (never the paint, #384 ticket 08). */
export type SeriesRole = 'speed' | 'rpm' | 'boostTip' | 'boostCan' | 'boostLegacy' | 'boostManifold' | 'boostTarget' | 'wgdc'

export interface ChartSeries {
  key: string
  label: string
  role: SeriesRole
  /** One value per [ChartSpec.xs] entry; null = no reading (a gap). */
  values: (number | null)[]
  /**
   * A polled reading (TIP, its target, WGDC) arrives about once a second on its own cadence, so most points between two
   * readings carry none. The line is drawn across a run of no reading at most this long (the app's freshness window) and
   * breaks at a longer one. Absent: every run of no reading is a gap.
   */
  spanGapsMs?: number
}

export interface ChartSpec {
  id: string
  title: string
  unit: string
  /** Each sample's time in ms from the drive's first point (the selection's units, lib/selection.ts). */
  xs: number[]
  /** Only the series with at least one reading; none means the drive has no reading for this chart. */
  series: ChartSeries[]
  /** Decimals for the readout and summary. */
  decimals: number
}

export interface ChartUnits { unitSystem: UnitSystem; boostUnit: BoostUnit }

/** Overview's charts (#416 ticket 6): speed, RPM and boost, in the chosen units. */
export function overviewCharts(points: readonly TripPoint[], units: ChartUnits): ChartSpec[] {
  const t0 = points[0]?.ts ?? 0
  const xs = points.map((p) => p.ts - t0)
  const keep = (s: ChartSeries[]) => s.filter((x) => x.values.some((v) => v !== null))
  const speed: ChartSpec = {
    id: 'speed', title: 'Speed', unit: speedUnit(units.unitSystem), xs, decimals: 0,
    series: keep([{ key: 'speed', label: 'Speed', role: 'speed',
      values: points.map((p) => { const v = numReading(p.speedKph); return v === null ? null : convertSpeed(v, units.unitSystem) }) }]),
  }
  const rpm: ChartSpec = {
    id: 'rpm', title: 'RPM', unit: 'rpm', xs, decimals: 0,
    series: keep([{ key: 'rpm', label: 'RPM', role: 'rpm', values: points.map((p) => numReading(p.rpm)) }]),
  }
  // #207: one series per measurement, never joined
  const boost: ChartSpec = {
    id: 'boost', title: 'Boost', unit: units.boostUnit, xs, decimals: units.boostUnit === 'bar' ? 2 : units.boostUnit === 'kPa' ? 0 : 1,
    series: keep(BOOST_SERIES.map((b) => ({
      key: b.key, label: b.label, role: b.key,
      values: points.map((p) => (p.boostPsi != null && boostKeyOf(p.boostSource) === b.key ? pressureIn(p.boostPsi, units.boostUnit) : null)),
    }))),
  }
  return [speed, rpm, boost]
}

/** The short text summary a chart carries for a screen reader (#389 story 61), for the samples inside [range]. */
export function chartSummary(spec: ChartSpec, range: TimeRange | null): string {
  if (spec.series.length === 0) return `${spec.title}: no reading in this drive.`
  const where = range ? `${clock(range.from)} – ${clock(range.to)}` : 'whole drive'
  const inside = spec.xs.map((x) => !range || (x >= range.from && x <= range.to))
  const parts = spec.series.map((s) => {
    let lo = Infinity, hi = -Infinity, gaps = 0
    const drawn = drawnReadings(s, spec.xs)
    s.values.forEach((v, i) => {
      if (!inside[i]) return
      if (v === null) { if (drawn[i] === null) gaps++; return }
      if (v < lo) lo = v
      if (v > hi) hi = v
    })
    return { label: s.label, role: s.role, lo, hi, gaps, any: lo !== Infinity }
  })
  if (!parts.some((p) => p.any)) return `${spec.title} (${spec.unit}), ${where}: no reading in this range.`
  const num = (role: SeriesRole, v: number) => role === 'wgdc' ? showDuty(v) : roundTo(v, spec.decimals)
  const gapText = (n: number) => (n === 1 ? '1 sample with no reading' : `${n} samples with no reading`)
  if (parts.length === 1) {
    const p = parts[0]
    return `${spec.title} (${spec.unit}), ${where}: lowest ${num(p.role, p.lo)}, highest ${num(p.role, p.hi)}.` + (p.gaps ? ` ${gapText(p.gaps)}.` : '')
  }
  const each = parts.map((p) => (p.any ? `${p.label} lowest ${num(p.role, p.lo)}, highest ${num(p.role, p.hi)}` : `${p.label} no reading`)
    + (p.any && p.gaps ? `, ${gapText(p.gaps)}` : ''))
  return `${spec.title} (${spec.unit}), ${where}: ${each.join('; ')}.`
}

/**
 * The reading the chart shows at sample [i]: its own, or, inside a run of no reading that the line is drawn across
 * ([ChartSeries.spanGapsMs], bounded by readings on both sides), the nearer of the two; the earlier one on a tie.
 */
export function readingAt(s: ChartSeries, xs: readonly number[], i: number): number | null {
  const v = s.values[i]
  if (v !== null || s.spanGapsMs === undefined) return v
  let b = i - 1, a = i + 1
  while (b >= 0 && s.values[b] === null) b--
  while (a < s.values.length && s.values[a] === null) a++
  if (b < 0 || a >= s.values.length || xs[a] - xs[b] > s.spanGapsMs) return null
  return xs[i] - xs[b] <= xs[a] - xs[i] ? s.values[b] : s.values[a]
}

/**
 * [readingAt] for every sample in one pass (the summary's): each run of no reading is walked once, not once per sample,
 * so an hour of 1 Hz points with no reading costs an hour's reads, not its square (#667 review).
 */
export function drawnReadings(s: ChartSeries, xs: readonly number[]): (number | null)[] {
  const out: (number | null)[] = s.values.slice()
  if (s.spanGapsMs === undefined) return out
  let before = -1
  for (let i = 0; i < out.length; i++) {
    if (out[i] === null) continue
    if (before >= 0 && i - before > 1 && xs[i] - xs[before] <= s.spanGapsMs) {
      for (let j = before + 1; j < i; j++) out[j] = xs[j] - xs[before] <= xs[i] - xs[j] ? out[before] : out[i]
    }
    before = i
  }
  return out
}

/** The index of the sample nearest [at] in [xs] (ascending); the earlier one on a tie. */
export function nearestIndex(xs: readonly number[], at: number): number {
  let lo = 0, hi = xs.length - 1
  while (lo < hi) { const m = (lo + hi) >> 1; if (xs[m] < at) lo = m + 1; else hi = m }
  return lo > 0 && Math.abs(xs[lo - 1] - at) <= Math.abs(xs[lo] - at) ? lo - 1 : lo
}

function roundTo(v: number, decimals: number): string {
  const f = 10 ** decimals
  return String(Math.round(v * f) / f)
}
/** A time from the drive's start: m:ss, or h:mm:ss from an hour (as the page's range line). */
export function clock(ms: number): string {
  const total = Math.floor(ms / 1000)
  const h = Math.floor(total / 3600), m = Math.floor((total % 3600) / 60), s = total % 60
  const ss = String(s).padStart(2, '0')
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${ss}` : `${m}:${ss}`
}
