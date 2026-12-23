import type { TripSummary, PeakEvent } from '../types/session'

// The storage/backup contract predates the current parser. A valid point record
// may have no summary or an invalid summary container. Interpret that as absent
// at read boundaries, without rewriting the stored evidence or inventing zeros.
// A historical object can also lack individual fields; consumers must check them.
export function storedTripSummary(value: unknown): TripSummary | null {
  return value != null && typeof value === 'object' && !Array.isArray(value) ? value as TripSummary : null
}

export function storedPeakEvents(value: unknown): PeakEvent[] {
  const events = storedTripSummary(value)?.peakEvents
  return Array.isArray(events) ? events : []
}
