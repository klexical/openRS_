import { storedTripSummary } from './tripSummary'
import { historicalProfileUnverified } from './exportSchema'
import { convertTemp, tempUnit, type UnitSystem } from './units'
import { comparableOil } from './oilPtuMapping'
import type { Session, TripData, TripSummary, TripPoint } from '../types/session'
import { tempReading, pctReading } from './readings'
import { boostFor, boostLabel, primaryBoostSource, type BoostSource } from './boost'
import { hasPosition } from './distance'

/**
 * One card of Compare: a figure of two drives (the base and one other) and their difference. A drive without the reading
 * has no figure (null; the card draws "—"), and then the pair has no difference or percentage (#416 ticket 3).
 */
export interface KpiDelta {
  label: string
  unit: string
  /** Value from first (baseline) session; null when it has no reading. */
  baseValue: number | null
  /** Value from second session; null when it has no reading. */
  compValue: number | null
  /** Absolute difference (comp - base); null unless both drives have the reading. */
  diff: number | null
  /** Percentage change; null unless both drives have the reading. */
  pctChange: number | null
  /** true = higher is better (speed, boost); false = lower is better (fuel economy). */
  higherIsBetter: boolean
}

/** Normalized point — time expressed as 0..1 fraction of session duration. Missing readings are null (a gap). */
export interface NormalizedPoint {
  /** 0..1 fraction through the session. */
  t: number
  /** null = no current reading at the point (#722), a gap in the line; the same for the other car values below. */
  rpm: number | null
  /** Only the session's primary boost measurement (lib/boost.ts); other sources / no reading → null (a gap). */
  boostPsi: number | null
  speedKph: number | null
  coolantC: number | null
  oilTempC: number | null
  latG: number | null
  longG: number | null
  throttlePct: number | null
  brakePressure: number | null
  steeringAngle: number | null
}

/**
 * Compare's cards for two trip summaries. A figure is a reading only when the drive received it: a field an older record
 * lacks, a value that is not a finite number, the import's −99 temperature marker (#414), a fuel used or fuel economy of
 * 0 (the import's "could not compute") are no reading. A card stays when one drive has the reading, with
 * no figure for the other and no difference (#416 ticket 3); a card with no reading on either side, or with 0
 * on both, is left out.
 */
export function computeDeltas(base: Partial<TripSummary>, comp: Partial<TripSummary>): KpiDelta[] {
  const kpis: { key: keyof TripSummary; label: string; unit: string; higherIsBetter: boolean; reading?: (v: number) => number | null }[] = [
    { key: 'peakSpeedKph', label: 'Peak Speed', unit: 'kph', higherIsBetter: true },
    { key: 'avgSpeedKph', label: 'Avg Speed', unit: 'kph', higherIsBetter: true },
    { key: 'peakRpm', label: 'Peak RPM', unit: 'RPM', higherIsBetter: true },
    { key: 'avgRpm', label: 'Avg RPM', unit: 'RPM', higherIsBetter: true },
    { key: 'peakLatG', label: 'Peak Lat G', unit: 'G', higherIsBetter: true },
    { key: 'peakLongG', label: 'Peak Long G', unit: 'G', higherIsBetter: false },
    { key: 'distanceKm', label: 'Distance', unit: 'km', higherIsBetter: true },
    { key: 'durationMs', label: 'Duration', unit: 'ms', higherIsBetter: false },
    { key: 'avgFuelEconomy', label: 'Fuel Economy', unit: 'L/100km', higherIsBetter: false, reading: positive },
    { key: 'peakCoolantC', label: 'Peak Coolant', unit: '°C', higherIsBetter: false, reading: tempReading },   // #414
    { key: 'peakOilTempC', label: 'Peak Oil', unit: '°C', higherIsBetter: false, reading: tempReading },
    { key: 'fuelUsedL', label: 'Fuel Used', unit: 'L', higherIsBetter: false, reading: positive },   // T4A
  ]

  return kpis
    .map(({ key, label, unit, higherIsBetter, reading }) => {
      const read = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? (reading ? reading(v) : v) : null)
      if (key === 'peakOilTempC' && !comparableOil([base.oilPtuMapping, comp.oilPtuMapping])) return null
      const card = pair(label, unit, higherIsBetter, read(base[key]), read(comp[key]))
      return card && unit !== '°C' && card.baseValue === 0 && card.compValue === 0 ? null : card
    })
    .filter((d): d is KpiDelta => d !== null)
    .concat(boostDelta(base, comp))
}

/**
 * Compare's cards for two drives (the page's call). A drive whose points have no coordinates never received a distance:
 * its summary's 0 is the sum of 0/0 points, so it has no distance reading here (#416). Read from
 * the points, so it holds for drives stored before as well.
 */
export function compareCards(base: TripData, comp: TripData, unitSystem: UnitSystem = 'metric'): KpiDelta[] {
  return computeDeltas(withDistanceReading(base), withDistanceReading(comp)).map((d) => {
    if (d.unit !== '°C') return d
    // Neither scale has an absolute zero. Don't display a scale-dependent percentage.
    return {
      ...d, unit: tempUnit(unitSystem), pctChange: null,
      baseValue: d.baseValue == null ? null : convertTemp(d.baseValue, unitSystem),
      compValue: d.compValue == null ? null : convertTemp(d.compValue, unitSystem),
      diff: d.diff == null || unitSystem === 'metric' ? d.diff : d.diff * 9 / 5,
    }
  })
}
/** Use parser provenance at the session boundary; never treat a stale historical average as a reading. */
export function compareSessionCards(base: Session, comp: Session, unitSystem: UnitSystem = 'metric'): KpiDelta[] {
  if (!base.trip || !comp.trip) return []
  const safeTrip = (s: Session): TripData => historicalProfileUnverified(s.meta, !!s.trip?.profile)
    ? { ...s.trip!, summary: { ...storedTripSummary(s.trip!.summary), avgFuelEconomy: NaN } as TripSummary }
    : s.trip!
  return compareCards(safeTrip(base), safeTrip(comp), unitSystem)
}
function withDistanceReading(trip: TripData): Partial<TripSummary> {
  const summary = storedTripSummary(trip.summary) ?? {}
  return trip.points.some(hasPosition) ? summary : { ...summary, distanceKm: NaN }   // NaN: no reading
}

/** A value only above 0: the import stores 0 (or nothing) for a fuel figure it could not compute. */
const positive = (v: number) => (v > 0 ? v : null)

/** One card from two readings (null = no reading): none when neither has it, no difference unless both have it. */
function pair(label: string, unit: string, higherIsBetter: boolean, baseValue: number | null, compValue: number | null): KpiDelta | null {
  if (baseValue === null && compValue === null) return null
  if (baseValue === null || compValue === null) return { label, unit, baseValue, compValue, diff: null, pctChange: null, higherIsBetter }
  const diff = compValue - baseValue
  const pctChange = baseValue !== 0 ? (diff / Math.abs(baseValue)) * 100 : 0
  return { label, unit, baseValue, compValue, diff, pctChange, higherIsBetter }
}

/**
 * Peak boost card (#207): two peaks side by side only when they are the same measurement (both TIP, both CAN 0x0F8, or
 * both from exports without sources); a genuine 0 peak compares. A drive with no boost reading keeps the card with no
 * figure for it, named by the other drive's measurement (#416 ticket 3).
 */
function boostDelta(base: Partial<TripSummary>, comp: Partial<TripSummary>): KpiDelta[] {
  const value = (v: number | null | undefined) => (v != null && Number.isFinite(v) ? v : null)
  const a = value(base.peakBoostPsi), b = value(comp.peakBoostPsi)
  if (a !== null && b !== null && (base.peakBoostSource ?? null) !== (comp.peakBoostSource ?? null)) return []
  const source = a !== null ? base.peakBoostSource : comp.peakBoostSource
  const card = pair(`Peak ${boostLabel(source) === 'TIP' ? 'TIP' : 'Boost'}`, 'PSI', true, a, b)
  return card ? [card] : []
}

/** The boost measurement an overlay of these sessions can show, or undefined when they differ (#207). */
export function overlayBoostSource(sessions: Session[]): BoostSource | null | undefined {
  const sources = sessions.map((s) => primaryBoostSource(s.trip?.points ?? []))
  return sources.every((x) => x === sources[0]) ? sources[0] : undefined
}

/** Normalize trip points to 0..1 time fraction for overlay comparison. Sentinel temps / throttle → null, genuine zeros kept. */
export function normalizePoints(points: TripPoint[]): NormalizedPoint[] {
  if (points.length < 2) return []
  const t0 = points[0].ts
  const duration = points[points.length - 1].ts - t0
  if (duration <= 0) return []

  const boostSource = primaryBoostSource(points)
  return points.map((p) => ({
    t: (p.ts - t0) / duration,
    rpm: p.rpm,
    boostPsi: boostFor(p, boostSource),
    speedKph: p.speedKph,
    coolantC: tempReading(p.coolantC),
    oilTempC: tempReading(p.oilTempC),
    latG: p.latG,
    longG: p.longG,
    throttlePct: pctReading(p.throttlePct),
    brakePressure: p.brakePressure,
    steeringAngle: p.steeringAngle,
  }))
}

// Share one time axis across all drives. Retain the exact coordinates on both sides of every
// temperature gap, even when all sides fall within one grid step.
export function overlayTimes(series: NormalizedPoint[][], bins: number, key?: 'oilTempC' | 'coolantC'): number[] {
  const grid = Array.from({ length: bins }, (_, i) => i / (bins - 1))
  if (!key) return grid
  const counts = new Map(grid.map((t) => [t, 1]))
  for (const points of series) {
    let count = 1
    for (let i = 1; i < points.length; i++) {
      const a = points[i - 1], b = points[i]
      // Multiple samples can share a timestamp. Preserve their order, including any gap.
      count = a.t === b.t ? count + 1 : 1
      if (count > 1) counts.set(b.t, Math.max(count, counts.get(b.t) ?? 0))
      if ((a[key] === null) === (b[key] === null)) continue
      if (!counts.has(a.t)) counts.set(a.t, 1)
      if (!counts.has(b.t)) counts.set(b.t, 1)
    }
  }
  return [...counts].sort(([a], [b]) => a - b).flatMap(([t, n]) => Array<number>(n).fill(t))
}

/** Nearest recorded point at each increasing sample time. Walk the series once even with many gaps. */
export function resampleNormalized(points: NormalizedPoint[], bins: number | number[] = 200, temperature?: 'oilTempC' | 'coolantC'): NormalizedPoint[] {
  if (points.length === 0) return []
  const times = typeof bins === 'number' ? overlayTimes([], bins) : bins
  const sorted = points.some((p, i) => i > 0 && p.t < points[i - 1].t)
    ? [...points].sort((a, b) => a.t - b.t) : points
  let i = 0
  return times.map((t) => {
    while (i + 1 < sorted.length && sorted[i].t < t) i++
    const a = sorted[i - 1], b = sorted[i]
    const best = a && t !== b.t && Math.abs(t - a.t) <= Math.abs(b.t - t) ? a : b
    if (b.t === t && sorted[i + 1]?.t === t) i++
    // Only interpolate within an uninterrupted recorded run; never extend isolated readings into gaps.
    if (temperature && best.t !== t && (!a || t <= a.t || a[temperature] === null || b[temperature] === null || t > b.t)) {
      return { ...best, [temperature]: null, t }
    }
    return { ...best, t }
  })
}

/** Get a display-friendly short name for a session. */
export function sessionShortName(session: Session): string {
  const name = session.name || 'Unnamed drive'
  return name.length > 25 ? name.slice(0, 22) + '...' : name
}
