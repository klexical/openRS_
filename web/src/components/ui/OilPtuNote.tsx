import { storedTripSummary } from '../../lib/tripSummary'
import { useMemo } from 'react'
import type { TripData } from '../../types/session'
import { oilPtuNote } from '../../lib/oilPtuMapping'
import { tempReading } from '../../lib/readings'

export function OilPtuNote({ trip }: { trip: TripData }) {
  const note = oilPtuNote(storedTripSummary(trip.summary)?.oilPtuMapping)
  const relevant = useMemo(() => {
    if (!note) return false
    const record = trip.profile?.thermalRecord
    return tempReading(storedTripSummary(trip.summary)?.peakOilTempC ?? -99) != null ||
      [trip.thermalProgression?.oil, trip.thermalProgression?.ptu].some((curve) => curve && tempReading(curve.peakC) != null) ||
      (record && record.basis !== 'none' && (record.sensors?.oil || record.sensors?.ptu)) ||
      trip.points.some((p) => tempReading(p.oilTempC) != null || tempReading(p.ptuTempC) != null)
  }, [note, trip])
  return relevant ? <p className="text-xs font-mono text-mid">{note}</p> : null
}
