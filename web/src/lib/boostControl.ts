// Engine's boost control (#416 ticket 7; spec #389 stories 17 and 18): TIP actual against the PCM's boost target and the
// wastegate duty, as chart descriptions (lib/chartSpec.ts), and the boost sweep as one row per gear. The sweep follows
// the app's own rule (android data/BoostSweepStats.kt) so the two agree: a sample counts when the target is at least
// 110 kPa absolute (boost asked for) and the same point has an actual reading; 95 % duty or more is a high command.
// TIP and target are kPa absolute; they are shown as gauge pressure against the point's measured baro, else standard
// atmosphere (never invented: the row says which).
import type { TripPoint } from '../types/session'
import type { ChartSeries, ChartSpec } from './chartSpec'
import { measuredBaro, pressureDecimals, pressureIn } from './boost'
import type { BoostUnit } from './units'
import { dutyReading, HIGH_DUTY_PCT } from './readings'

const KPA_PER_PSI = 6.894757
const PSI_PER_KPA = 0.14503773
const STD_ATM_KPA = 101.325
/**
 * How long a run of no reading the polled lines are drawn across. The app polls TIP, its target and WGDC every 1.2 s over
 * Wi-Fi and about 2.6 s over Bluetooth (android CHANGELOG, #333), each on its own, so at one point a second most runs of no
 * reading are the poll's spacing; 5 s spans one missed poll on Bluetooth and breaks at a real outage (the 20 s without
 * polling after a connection, #358).
 */
export const POLLED_SPAN_MS = 5000
export const LOADED_TARGET_KPA_MIN = 110

type Field = 'tipActualKpa' | 'boostTargetKpa' | 'wgdcPct'
/** absent: the export has no such column (or the drive was stored before Sapphire read it); empty: no reading in it. */
export type FieldState = 'absent' | 'empty' | 'read'

export function engineFields(points: readonly TripPoint[]): Record<Field, FieldState> {
  const state = (f: Field): FieldState => {
    if (!points.some((p) => f in p)) return 'absent'
    return points.some((p) => f === 'wgdcPct' ? dutyReading(p.wgdcPct) != null : p[f] != null) ? 'read' : 'empty'
  }
  return { tipActualKpa: state('tipActualKpa'), boostTargetKpa: state('boostTargetKpa'), wgdcPct: state('wgdcPct') }
}

const gaugePsi = (absKpa: number | null | undefined, baro: number | null | undefined): number | null =>
  absKpa == null ? null : (absKpa - (measuredBaro(baro) ?? STD_ATM_KPA)) * PSI_PER_KPA

/** Engine's two charts: actual against target (gauge, in [unit]) and wastegate duty (%). Empty series are dropped. */
export function engineCharts(points: readonly TripPoint[], unit: BoostUnit): ChartSpec[] {
  const t0 = points[0]?.ts ?? 0
  const xs = points.map((p) => p.ts - t0)
  const keep = (s: ChartSeries[]) => s.filter((x) => x.values.some((v) => v !== null))
  const pressure: ChartSpec = {
    id: 'boost-control', title: 'TIP against target', unit, xs, decimals: pressureDecimals(unit),
    series: keep([
      { key: 'tip', label: 'TIP actual', role: 'boostTip', spanGapsMs: POLLED_SPAN_MS,
        values: points.map((p) => pressureIn(gaugePsi(p.tipActualKpa, p.baroKpa), unit)) },
      { key: 'target', label: 'Target', role: 'boostTarget', spanGapsMs: POLLED_SPAN_MS,
        values: points.map((p) => pressureIn(gaugePsi(p.boostTargetKpa, p.baroKpa), unit)) },
    ]),
  }
  const wastegate: ChartSpec = {
    id: 'wastegate', title: 'Wastegate duty', unit: '%', xs, decimals: 0,
    series: keep([{ key: 'wgdc', label: 'Wastegate duty', role: 'wgdc', spanGapsMs: POLLED_SPAN_MS,
      values: points.map((p) => dutyReading(p.wgdcPct)) }]),
  }
  return [pressure, wastegate]
}

export interface GearSweep {
  gear: number
  /** Peak TIP as gauge pressure, psi. */
  peakBoostPsi: number
  /** Target − actual averaged over the gear's samples, psi: positive = short of target, negative = over it. */
  avgShortfallPsi: number
  samples: number
  /** The peak sample had a measured baro; otherwise the peak is against standard atmosphere. */
  baroMeasured: boolean
  /** Highest wastegate duty on the gear's samples; null = no wastegate reading on them. */
  maxWgdcPct: number | null
  /** Duty reached 95 % or more; null = no wastegate reading, so it cannot be said. */
  highDuty: boolean | null
}

/** The boost sweep per gear 1–6, ascending; no row for a gear without a loaded sample. */
export function boostSweep(points: readonly TripPoint[]): GearSweep[] {
  const byGear = new Map<number, TripPoint[]>()
  for (const p of points) {
    if (p.boostTargetKpa == null || p.boostTargetKpa < LOADED_TARGET_KPA_MIN || p.tipActualKpa == null || !(p.tipActualKpa > 0)) continue
    const g = Number.parseInt(p.gear, 10)
    if (!(g >= 1 && g <= 6) || String(g) !== String(p.gear).trim()) continue
    const group = byGear.get(g)
    if (group) group.push(p)
    else byGear.set(g, [p])
  }
  return [...byGear.entries()].sort((a, b) => a[0] - b[0]).map(([gear, pts]) => {
    const wgdc = pts.map((p) => dutyReading(p.wgdcPct)).filter((v): v is number => v != null)
    const maxWgdcPct = wgdc.length ? wgdc.reduce((a, b) => Math.max(a, b)) : null
    const pressure = (p: TripPoint) => gaugePsi(p.tipActualKpa, p.baroKpa)!
    const peak = pts.reduce((best, p) => pressure(p) > pressure(best) ? p : best)
    return {
      gear,
      peakBoostPsi: pressure(peak),
      avgShortfallPsi: pts.reduce((n, p) => n + (p.boostTargetKpa! - p.tipActualKpa!), 0) / pts.length / KPA_PER_PSI,
      samples: pts.length,
      baroMeasured: measuredBaro(peak.baroKpa) != null,
      maxWgdcPct,
      highDuty: maxWgdcPct === null ? null : maxWgdcPct >= HIGH_DUTY_PCT,
    }
  })
}

/** What Engine says beside its charts and table (#416 ticket 7). */
export const ENGINE_WORDS = {
  measurement: "Actual is TIP 0x033E, the pressure before the throttle, against the PCM's boost target, both as gauge pressure",
  baroMeasured: 'against the measured barometric pressure.',
  baroPartly: 'against the measured barometric pressure where the drive has it, else standard atmosphere.',
  noPressure: 'This import has no TIP actual or boost target: its export does not carry them, or the drive was stored before Sapphire read them. To see them, delete the drive and import its export again, if the export has them.',
  noWastegate: 'This import has no wastegate duty: its export does not carry it, or the drive was stored before Sapphire read it. To see it, delete the drive and import its export again, if the export has it.',
  noSweep: `No sample with boost asked for (a target of at least ${LOADED_TARGET_KPA_MIN} kPa absolute with an actual reading in the same recorded point)`,
} as const
