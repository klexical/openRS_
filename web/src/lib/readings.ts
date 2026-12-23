import type { TripPoint } from '../types/session'
import { boostKeyOf } from './boost'

// Chart values for recorded readings. A sample without a reading becomes `null`, which Recharts draws as a
// gap — never a 0 dip. Genuine zeros (0 rpm, 0 % throttle, 0 °C) stay plotted; fuel 0.0 is no reading (#523).
// Sentinels follow the app's recorder: temperatures −99 ("not yet received"), polled values −1.

/** Temperature (°C) or null — anything ≤ −90 is the −99 sentinel. */
export const tempReading = (v: number): number | null => (Number.isFinite(v) && v > -90 ? v : null)

/** Non-negative polled value (throttle %, tyre pressure) or null for the −1 sentinel. */
export const pctReading = (v: number): number | null => (Number.isFinite(v) && v >= 0 ? v : null)

/** PCM 0462 is a commanded percentage. Older drives can hold out-of-range replies. */
export const dutyReading = (v: number | null | undefined): number | null =>
  v != null && Number.isFinite(v) && v >= 0 && v <= 100 ? v : null

export const HIGH_DUTY_PCT = 95

/** Avoid rounding a command below the high-duty threshold up to the threshold. */
export function showDuty(v: number): string {
  const rounded = Math.round(v)
  return v < HIGH_DUTY_PCT && rounded === HIGH_DUTY_PCT ? '<' + HIGH_DUTY_PCT : String(rounded)
}

/** Fuel level (%) or null. A level at or below 0 is not yet received (#523): the app holds 0.0 until 0x380 arrives,
 *  older exports wrote it, and the app reads only a level above 0 (can-decoding.md, "Fuel level 0.0 or below"). */
export const fuelReading = (v: number): number | null => (Number.isFinite(v) && v > 0 ? v : null)

/** Any other number — only NaN / Infinity from a malformed row, or a field the point has no reading for (null), is missing. */
export const numReading = (v: number | null): number | null => (v != null && Number.isFinite(v) ? v : null)

export type TripChartRow = Record<string, number | null>

/** TRIP chart rows: time in seconds from the first sample, readings or null. */
export function tripChartData(points: TripPoint[]): TripChartRow[] {
  const t0 = points[0]?.ts ?? 0
  return points.map((p) => ({
    ts: (p.ts - t0) / 1000,
    rpm: numReading(p.rpm),
    // #207: one series per measurement — a point fills only its own source's key; no reading → null everywhere
    boostTip: p.boostPsi != null && boostKeyOf(p.boostSource) === 'boostTip' ? numReading(p.boostPsi) : null,
    boostCan: p.boostPsi != null && boostKeyOf(p.boostSource) === 'boostCan' ? numReading(p.boostPsi) : null,
    boostLegacy: p.boostPsi != null && boostKeyOf(p.boostSource) === 'boostLegacy' ? numReading(p.boostPsi) : null,
    boostManifold: p.boostPsi != null && boostKeyOf(p.boostSource) === 'boostManifold' ? numReading(p.boostPsi) : null,
    speedKph: numReading(p.speedKph),
    coolantC: tempReading(p.coolantC),
    oilTempC: tempReading(p.oilTempC),
    rduTempC: tempReading(p.rduTempC),
    ptuTempC: tempReading(p.ptuTempC),
    latG: numReading(p.latG),
    longG: numReading(p.longG),
    fuelPct: fuelReading(p.fuelPct),
    wsFL: numReading(p.wheelSpeedFL),
    wsFR: numReading(p.wheelSpeedFR),
    wsRL: numReading(p.wheelSpeedRL),
    wsRR: numReading(p.wheelSpeedRR),
    awdL: numReading(p.awdTorqueL),
    awdR: numReading(p.awdTorqueR),
    throttlePct: pctReading(p.throttlePct),
    brakePressure: numReading(p.brakePressure),
    steeringAngle: numReading(p.steeringAngle),
    tirePressLF: pctReading(p.tirePressLF),
    tirePressRF: pctReading(p.tirePressRF),
    tirePressLR: pctReading(p.tirePressLR),
    tirePressRR: pctReading(p.tirePressRR),
    tireTempLF: tempReading(p.tireTempLF),
    tireTempRF: tempReading(p.tireTempRF),
    tireTempLR: tempReading(p.tireTempLR),
    tireTempRR: tempReading(p.tireTempRR),
  }))
}

/** TempStackChart rows (coolant / oil / RDU / PTU) — a missing layer is a gap, not a 0 floor. */
export function tempStackData(points: TripPoint[]): TripChartRow[] {
  const t0 = points[0]?.ts ?? 0
  return points.map((p) => ({
    ts: (p.ts - t0) / 1000,
    coolantC: tempReading(p.coolantC),
    oilTempC: tempReading(p.oilTempC),
    rduTempC: tempReading(p.rduTempC),
    ptuTempC: tempReading(p.ptuTempC),
  }))
}

export interface TpmsReadings {
  pressLF: number; pressRF: number; pressLR: number; pressRR: number
  tempLF: number; tempRF: number; tempLR: number; tempRR: number
}

/** Latest valid pressure (≥ 0) and temperature (> −90) per corner, or null when no corner ever reported. */
export function latestTpms(points: TripPoint[]): TpmsReadings | null {
  const r: TpmsReadings = { pressLF: -1, pressRF: -1, pressLR: -1, pressRR: -1, tempLF: -99, tempRF: -99, tempLR: -99, tempRR: -99 }
  const corners = ['LF', 'RF', 'LR', 'RR'] as const
  let need = 8
  for (let i = points.length - 1; i >= 0 && need > 0; i--) {
    const p = points[i]
    for (const c of corners) {
      const press = pctReading(p[`tirePress${c}`])
      const temp = tempReading(p[`tireTemp${c}`])
      if (r[`press${c}`] < 0 && press != null) { r[`press${c}`] = press; need-- }
      if (r[`temp${c}`] <= -90 && temp != null) { r[`temp${c}`] = temp; need-- }
    }
  }
  const any = corners.some((c) => r[`press${c}`] >= 0 || r[`temp${c}`] > -90)
  return any ? r : null
}
