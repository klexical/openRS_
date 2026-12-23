import { storedTripSummary } from './tripSummary'
// "Readings over time" (#806): any readings a drive recorded, charted together over the drive. One reading is picked
// out in colour; the drive's saved warning and critical limits are drawn for it, and the drive's own events are marked.
// Everything comes from the drive's export: the per-sample columns (TripPoint), the thermal record's saved limits and
// the bookmarks. Nothing is invented: a reading the drive lacks is not offered, and a limit the export does not carry is
// not drawn (the export has no warm-up minimums, so there are none here).
import type { TripPoint, TripData } from '../types/session'
import type { TimeRange } from './selection'
import { convertBoost, convertSpeed, convertTemp, speedUnit, tempUnit, type BoostUnit, type UnitSystem } from './units'
import { BOOST_SERIES, boostKeyOf, measuredBaro } from './boost'
import { POLLED_SPAN_MS } from './boostControl'
import { clock } from './chartSpec'
import { dutyReading, fuelReading, numReading, pctReading, showDuty, tempReading } from './readings'
import { readThermalLimits, type ThermalSensor } from './thermalRecord'

/** What a reading measures: readings of one kind share an axis. */
export type ReadingKind = 'temp' | 'speed' | 'rpm' | 'pct' | 'boost' | 'g' | 'kpa' | 'deg' | 'brake' | 'nm'
export type ReadingGroup = 'Temperatures' | 'Driving' | 'Engine' | 'AWD' | 'Tyres' | 'Fuel'
export interface ReadingUnits { unitSystem: UnitSystem; boostUnit: BoostUnit }

export interface ReadingDef {
  key: string
  label: string
  group: ReadingGroup
  kind: ReadingKind
  /** The value as recorded (°C, km/h, gauge psi …), or null = no reading at this point. */
  read: (p: TripPoint) => number | null
  /** The thermal record's sensor, when the drive's saved limits apply to this reading. */
  thermal?: ThermalSensor
  /** A column an older export lacks reads as 0 at every point: such a reading is offered only once it has moved off 0. */
  zeroIsAbsent?: boolean
  /** A polled reading: the line is drawn across a run of no reading at most this long (lib/chartSpec.ts, spanGapsMs). */
  spanGapsMs?: number
  /** Its colour when picked out: a fixed data colour, whatever the paint (styles/tokens.ts). */
  color: string
}

const temp = (f: (p: TripPoint) => number) => (p: TripPoint) => tempReading(f(p))

export const READINGS: ReadingDef[] = [
  { key: 'oil', label: 'Oil', group: 'Temperatures', kind: 'temp', read: temp((p) => p.oilTempC), thermal: 'oil', color: '#0091EA' },
  { key: 'coolant', label: 'Coolant', group: 'Temperatures', kind: 'temp', read: temp((p) => p.coolantC), thermal: 'coolant', color: '#00E5FF' },
  { key: 'ptu', label: 'PTU', group: 'Temperatures', kind: 'temp', read: temp((p) => p.ptuTempC), thermal: 'ptu', color: '#FFCC00' },
  { key: 'rdu', label: 'RDU', group: 'Temperatures', kind: 'temp', read: temp((p) => p.rduTempC), thermal: 'rdu', color: '#E040FB' },
  { key: 'ambient', label: 'Outside air', group: 'Temperatures', kind: 'temp', read: temp((p) => p.ambientC), color: '#00FF88' },
  { key: 'speed', label: 'Speed', group: 'Driving', kind: 'speed', read: (p) => numReading(p.speedKph), color: '#00FF88' },
  { key: 'latG', label: 'Lateral G', group: 'Driving', kind: 'g', read: (p) => numReading(p.latG), zeroIsAbsent: true, color: '#FF4D00' },
  { key: 'longG', label: 'Longitudinal G', group: 'Driving', kind: 'g', read: (p) => numReading(p.longG), zeroIsAbsent: true, color: '#FFCC00' },
  { key: 'brake', label: 'Brake pressure', group: 'Driving', kind: 'brake', read: (p) => numReading(p.brakePressure), zeroIsAbsent: true, color: '#FF4D00' },
  { key: 'steer', label: 'Steering angle', group: 'Driving', kind: 'deg', read: (p) => numReading(p.steeringAngle), zeroIsAbsent: true, color: '#E040FB' },
  { key: 'rpm', label: 'RPM', group: 'Engine', kind: 'rpm', read: (p) => numReading(p.rpm), color: '#0091EA' },
  { key: 'throttle', label: 'Throttle', group: 'Engine', kind: 'pct', read: (p) => pctReading(p.throttlePct), color: '#00FF88' },
  // #207: one reading per boost measurement, never joined, under the names Overview's boost chart gives them
  ...BOOST_SERIES.map((b, i): ReadingDef => ({
    key: b.key, label: b.label, group: 'Engine', kind: 'boost', color: ['#FF4D00', '#FFCC00', '#E040FB', '#FFCC00'][i],
    read: (p) => (p.boostPsi != null && boostKeyOf(p.boostSource) === b.key ? numReading(p.boostPsi) : null),
  })),
  { key: 'wgdc', label: 'Wastegate duty', group: 'Engine', kind: 'pct', read: (p) => dutyReading(p.wgdcPct), spanGapsMs: POLLED_SPAN_MS, color: '#00E5FF' },
  { key: 'baro', label: 'Baro', group: 'Engine', kind: 'kpa', read: (p) => numReading(measuredBaro(p.baroKpa)), color: '#00E5FF' },
  { key: 'awdL', label: 'AWD torque left', group: 'AWD', kind: 'nm', read: (p) => numReading(p.awdTorqueL), zeroIsAbsent: true, color: '#0091EA' },
  { key: 'awdR', label: 'AWD torque right', group: 'AWD', kind: 'nm', read: (p) => numReading(p.awdTorqueR), zeroIsAbsent: true, color: '#FF4D00' },
  { key: 'tyreLF', label: 'Tyre temp LF', group: 'Tyres', kind: 'temp', read: temp((p) => p.tireTempLF), color: '#0091EA' },
  { key: 'tyreRF', label: 'Tyre temp RF', group: 'Tyres', kind: 'temp', read: temp((p) => p.tireTempRF), color: '#00E5FF' },
  { key: 'tyreLR', label: 'Tyre temp LR', group: 'Tyres', kind: 'temp', read: temp((p) => p.tireTempLR), color: '#FFCC00' },
  { key: 'tyreRR', label: 'Tyre temp RR', group: 'Tyres', kind: 'temp', read: temp((p) => p.tireTempRR), color: '#E040FB' },
  { key: 'fuel', label: 'Fuel level', group: 'Fuel', kind: 'pct', read: (p) => fuelReading(p.fuelPct), color: '#00FF88' },
]

/**
 * A quick set: readings that are often read together, the first of them picked out. It is offered when the drive has at
 * least one of the readings it is named for ([core]); what rides along (RPM with boost, speed with AWD torque) does not
 * make a set on its own.
 */
export interface QuickSet { name: string; keys: string[]; core: string[] }
const WARM_UP = ['oil', 'coolant', 'ptu', 'rdu'], BOOST = BOOST_SERIES.map((b) => b.key), TYRES = ['tyreLF', 'tyreRF', 'tyreLR', 'tyreRR']
export const QUICK_SETS: QuickSet[] = [
  { name: 'Warm-up', keys: WARM_UP, core: WARM_UP },
  { name: 'Boost', keys: [...BOOST, 'rpm'], core: BOOST },
  { name: 'AWD', keys: ['awdL', 'awdR', 'speed'], core: ['awdL', 'awdR'] },
  { name: 'Tyres', keys: TYRES, core: TYRES },
]

/** How many kinds of reading the chart holds at once: one per axis, left and right. */
export const MAX_KINDS = 2

/** The readings this drive has at least one value for, in the catalogue's order. */
export function availableReadings(points: readonly TripPoint[]): ReadingDef[] {
  return READINGS.filter((r) => points.some((p) => { const v = r.read(p); return v !== null && !(r.zeroIsAbsent && v === 0) }))
}

/** A quick set's readings that the drive has, in the set's order; none when the drive has none of the set's own. */
export function quickSetKeys(set: QuickSet, offered: readonly ReadingDef[]): string[] {
  const has = (k: string) => offered.some((r) => r.key === k)
  return set.core.some(has) ? set.keys.filter(has) : []
}

/** Whether [r] can be added to [chosen]: not when it would bring a third kind of reading. */
export function canAdd(r: ReadingDef, chosen: readonly ReadingDef[]): boolean {
  const kinds = new Set(chosen.map((c) => c.kind))
  return kinds.has(r.kind) || kinds.size < MAX_KINDS
}

/** The unit a kind is shown in; brake pressure has none (the app records it without one). */
export function kindUnit(kind: ReadingKind, u: ReadingUnits): string {
  switch (kind) {
    case 'temp': return tempUnit(u.unitSystem)
    case 'speed': return speedUnit(u.unitSystem)
    case 'rpm': return 'rpm'
    case 'pct': return '%'
    case 'boost': return u.boostUnit
    case 'g': return 'G'
    case 'kpa': return 'kPa'
    case 'deg': return '°'
    case 'brake': return ''
    case 'nm': return 'Nm'
  }
}

export function kindDecimals(kind: ReadingKind, u: ReadingUnits): number {
  if (kind === 'g') return 2
  if (kind === 'boost') return u.boostUnit === 'bar' ? 2 : u.boostUnit === 'kPa' ? 0 : 1
  return 0
}

/** A recorded value in the unit its kind is shown in. */
export function toDisplay(kind: ReadingKind, v: number, u: ReadingUnits): number {
  if (kind === 'temp') return convertTemp(v, u.unitSystem)
  if (kind === 'speed') return convertSpeed(v, u.unitSystem)
  if (kind === 'boost') return convertBoost(v, u.boostUnit)
  return v
}

/** A value as the readout and the table write it: its kind's decimals, no unit; "—" for no reading. */
export function showValue(r: ReadingDef, v: number | null, u: ReadingUnits): string {
  return v === null ? '—' : r.key === 'wgdc' ? showDuty(v) : v.toFixed(kindDecimals(r.kind, u))
}

/** [r]'s values in display units, one per point; null = no reading (a gap). */
export function readingValues(r: ReadingDef, points: readonly TripPoint[], u: ReadingUnits): (number | null)[] {
  return points.map((p) => { const v = r.read(p); return v === null ? null : toDisplay(r.kind, v, u) })
}

export interface LimitLine {
  /** "Oil warning": the label drawn at the line. */
  label: string
  /** In display units. */
  value: number
  /** The stretch of the drive the limit was in effect, ms from the first point. */
  fromMs: number
  toMs: number
  kind: 'warn' | 'crit' | 'fixed'
}

function incompatibleLimits(sensor: ThermalSensor, trip: TripData) {
  return (sensor === 'oil' || sensor === 'ptu') && storedTripSummary(trip.summary)?.oilPtuMapping === 'unverified'
}

/** The drive's saved limits for [r], in display units, each over the stretch of the drive its profile was in effect. */
export function limitLines(r: ReadingDef, trip: TripData, spanMs: number, u: ReadingUnits): LimitLine[] {
  const rec = trip.profile?.thermalRecord
  const sensor = r.thermal
  if (!sensor || !rec || incompatibleLimits(sensor, trip)) return []
  if (rec.basis === 'profile') {
    const t0 = trip.points[0]?.ts ?? 0
    const start = trip.profile?.drive?.startTime || t0
    const out: LimitLine[] = []
    rec.segments.forEach((s, i) => {
      const l = readThermalLimits(s.limits[sensor])
      if (!l) return
      const fromMs = Math.max(0, start + s.startOffsetMs - t0)
      const next = rec.segments[i + 1]
      const toMs = next ? Math.min(spanMs, Math.max(fromMs, start + next.startOffsetMs - t0)) : spanMs
      if (toMs <= fromMs) return
      out.push({ label: `${r.label} warning`, value: toDisplay('temp', l.warnC, u), fromMs, toMs, kind: 'warn' })
      out.push({ label: `${r.label} critical`, value: toDisplay('temp', l.critC, u), fromMs, toMs, kind: 'crit' })
    })
    return out
  }
  if (rec.basis === 'legacy') {
    const fixed = rec.sensors[sensor]?.fixedLimitC
    return fixed == null || tempReading(fixed) === null ? [] : [{ label: `${r.label} old fixed limit`, value: toDisplay('temp', fixed, u), fromMs: 0, toMs: spanMs, kind: 'fixed' }]
  }
  return []
}

/** The caption's sentence about the dashed lines, for the picked-out reading; '' when it has no saved limits to speak of. */
export function limitsCaption(r: ReadingDef | null, trip: TripData): string {
  if (!r?.thermal) return ''
  if (incompatibleLimits(r.thermal, trip)) return 'Oil and PTU labels are unverified. Profile limits are hidden for this reading.'
  const rec = trip.profile?.thermalRecord
  if (rec?.basis === 'profile') {
    const names = [...new Set(rec.segments.filter((s) => readThermalLimits(s.limits[r.thermal!])).map((s) => s.profile.charAt(0).toUpperCase() + s.profile.slice(1)))]
    if (names.length === 0) return `This drive has no saved ${r.label.toLowerCase()} limits, so none are drawn.`
    return `Dashed lines: the ${r.label.toLowerCase()} warning and critical limits saved with this drive (${names.join(', then ')} profile).`
  }
  if (rec?.basis === 'legacy') {
    const fixed = rec.sensors[r.thermal]?.fixedLimitC
    if (fixed != null && tempReading(fixed) !== null) return 'Dashed line: the old fixed limit this drive was judged against.'
  }
  return 'This drive has no saved limits, so none are drawn.'
}

/** A recording that starts standing for at least this long gets a "Moves off" marker at its first movement. */
export const STANDING_START_MS = 30_000
/** Moving: at or above this speed. */
export const MOVING_KPH = 5

export interface DriveEvent { atMs: number; label: string }

/** Moments worth a marker, all read from the drive itself: moving off, drive-mode changes, Race Ready, bookmarks. */
export function driveEvents(trip: TripData): DriveEvent[] {
  const pts = trip.points
  if (pts.length === 0) return []
  const t0 = pts[0].ts, span = pts[pts.length - 1].ts - t0
  const out: DriveEvent[] = []
  const firstMoving = pts.findIndex((p) => (numReading(p.speedKph) ?? 0) >= MOVING_KPH)
  if (firstMoving > 0 && pts[firstMoving].ts - t0 >= STANDING_START_MS) out.push({ atMs: pts[firstMoving].ts - t0, label: 'Moves off' })
  let mode = pts[0].driveMode ?? ''
  let ready = pts[0].raceReady ?? false
  for (const p of pts) {
    if (p.driveMode && p.driveMode !== mode) { out.push({ atMs: p.ts - t0, label: `${p.driveMode} mode` }); mode = p.driveMode }
    if (p.raceReady && !ready) out.push({ atMs: p.ts - t0, label: 'Race Ready' })
    ready = p.raceReady ?? false
  }
  for (const b of trip.bookmarks ?? []) {
    const atMs = b.relMs ?? b.timestamp - t0
    if (Number.isFinite(atMs) && atMs >= 0 && atMs <= span) out.push({ atMs, label: b.label.trim() || 'Bookmark' })
  }
  return out.sort((a, b) => a.atMs - b.atMs)
}

export interface ReadingStats { first: number | null; lowest: number | null; highest: number | null; last: number | null }

/** A reading's first, lowest, highest and last value among the samples inside [range] (the whole drive when null). */
export function rangeStats(values: readonly (number | null)[], xs: readonly number[], range: TimeRange | null): ReadingStats {
  const out: ReadingStats = { first: null, lowest: null, highest: null, last: null }
  values.forEach((v, i) => {
    if (v === null || (range && (xs[i] < range.from || xs[i] > range.to))) return
    if (out.first === null) out.first = v
    out.last = v
    if (out.lowest === null || v < out.lowest) out.lowest = v
    if (out.highest === null || v > out.highest) out.highest = v
  })
  return out
}

/** The chart's short text for a screen reader: each reading's lowest and highest in the range, then the events in it. */
export function readingsSummary(
  chosen: readonly ReadingDef[], values: readonly (readonly (number | null)[])[], xs: readonly number[],
  range: TimeRange | null, events: readonly DriveEvent[], u: ReadingUnits,
): string {
  const where = range ? `${clock(range.from)} – ${clock(range.to)}` : 'whole drive'
  if (chosen.length === 0) return 'Readings over time: no reading on the chart.'
  const each = chosen.map((r, i) => {
    const s = rangeStats(values[i], xs, range)
    const unit = kindUnit(r.kind, u)
    const name = unit ? `${r.label} (${unit})` : r.label
    return s.lowest === null ? `${name} no reading` : `${name} lowest ${showValue(r, s.lowest, u)}, highest ${showValue(r, s.highest, u)}`
  })
  const inside = events.filter((e) => !range || (e.atMs >= range.from && e.atMs <= range.to))
  const eventText = inside.length ? ` Events: ${inside.map((e) => `${e.label} at ${clock(e.atMs)}`).join('; ')}.` : ''
  return `Readings over time, ${where}: ${each.join('; ')}.${eventText}`
}

/** What was on the chart for each drive, kept for the visit so a change of view and back does not lose it. */
const remembered = new Map<string, { picked: string[]; highlight: string | null }>()
export function rememberChoice(driveId: string, picked: string[], highlight: string | null): void { remembered.set(driveId, { picked, highlight }) }
export function recallChoice(driveId: string): { picked: string[]; highlight: string | null } | undefined { return remembered.get(driveId) }
