import { measuredBaro } from './boost'
// What Overview says in words (#416 ticket 6): the barometric pressure, once for the drive (#389 story 16), and the
// performance runs (story 15). A run is a link to its stretch only once the export gives its time in the drive (#441).
import type { PerfRun } from '../types/session'
import { convertBoost, type BoostUnit } from './units'
import { KPA_TO_PSI } from './format'

/** One line for the drive's barometric pressure: the median of its readings (kPa absolute), in [unit], absolute. */
export function baroLine(points: readonly { baroKpa?: number | null }[], unit: BoostUnit): string {
  if (!points.some((p) => 'baroKpa' in p)) {
    return 'Barometric pressure: not read for this drive (imported before Sapphire read it; to see it, delete the drive and import its export again).'
  }
  const readings = points.map((p) => measuredBaro(p.baroKpa)).filter((v): v is number => v != null && Number.isFinite(v)).sort((a, b) => a - b)
  if (readings.length === 0) return 'Barometric pressure: no reading in this drive.'
  const mid = readings.length >> 1
  const kpa = readings.length % 2 ? readings[mid] : (readings[mid - 1] + readings[mid]) / 2
  const count = readings.length === 1 ? '1 reading' : `${readings.length} readings`
  if (unit === 'kPa') return `Barometric pressure: ${kpa.toFixed(1)} kPa absolute, from ${count}.`
  const value = convertBoost(kpa * KPA_TO_PSI, unit).toFixed(unit === 'bar' ? 3 : 2)
  return `Barometric pressure: ${value} ${unit} absolute (${kpa.toFixed(1)} kPa), from ${count}.`
}

/** One line per run: the 0–60 mph time (timeMs, always), the 0–100 mph time when the run reached it, the launch RPM. */
export function perfRunLines(runs: readonly PerfRun[] | undefined): string[] {
  return (runs ?? []).map((r) => {
    const parts = [`0–60 mph ${(r.timeMs / 1000).toFixed(2)} s`]
    if (r.timeTo100Ms != null) parts.push(`0–100 mph ${(r.timeTo100Ms / 1000).toFixed(2)} s`)
    else if (r.type === '0-100') parts.push('0–100 mph not in this export')
    if (r.launchRpm != null) parts.push(`launch ${r.launchRpm} rpm`)
    return parts.join(', ')
  })
}
