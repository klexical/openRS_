import type { ThermalProgression } from '../types/session'

// #229. Android saves this identifier with each drive. Earlier drives can have the two names reversed.
const CURRENT = '0f8-oil-b7-ptu-b1'
export type OilPtuMapping = typeof CURRENT | 'not_recorded' | 'unverified'

/** Only explicit, consistent declarations on this drive count. Never use a session snapshot or export version. */
export function readOilPtuMapping(...values: unknown[]): OilPtuMapping | undefined {
  let result: OilPtuMapping | undefined
  for (const value of values) {
    if (value === undefined) continue
    if (value !== CURRENT && value !== 'not_recorded') return 'unverified'
    if (result && result !== value) return 'unverified'
    result = value
  }
  return result
}

/** As on Android, older drives may be compared as recorded, with their missing assignment called out. */
export function comparableOil(mappings: (OilPtuMapping | undefined)[]): boolean {
  const first = mappings[0] ?? 'not_recorded'
  return first !== 'unverified' && mappings.every((m) => (m ?? 'not_recorded') === first) &&
    (first === CURRENT || first === 'not_recorded')
}

// Retain the original profile (including its own labels, limits and flags). The plotted curves and
// point summaries can only use the two signals when the assignments agree.
export function pointProgression(curves: ThermalProgression, mapping?: OilPtuMapping): ThermalProgression {
  if (mapping !== 'unverified') return curves
  const { coolant, rdu } = curves
  return { coolant, rdu, oil: { startC: -99, peakC: -99, endC: -99 } }
}

export function oilPtuNote(mapping: OilPtuMapping | undefined): string | null {
  if (mapping === CURRENT) return null
  return !mapping || mapping === 'not_recorded'
    ? 'Oil and PTU mapping unavailable. The two labels may be reversed. Values are shown as recorded.'
    : 'Oil and PTU mapping could not be verified. Values are shown as recorded.'
}
