import { storedPeakEvents } from '../../lib/tripSummary'
// The fixed top of a drive's page (#416 ticket 5; spec #389): the route map and the strip of the whole drive, shared by
// the views drawn on the chart engine (Overview, Engine). Both read and write the page's one range and cursor. Readings
// (#806) keeps the strip and leaves the map out ([map] false), so its chart is on the first screen.
import { OilPtuNote } from '../ui/OilPtuNote'
import { useMemo } from 'react'
import type { TripData } from '../../types/session'
import { useStore } from '../../store'
import { overviewCharts } from '../../lib/chartSpec'
import { driveSpanMs, useDriveRange } from '../../lib/selection'
import { useUnitFormatters } from '../../lib/format'
import { RangeStrip } from '../chart/RangeStrip'
import { GpsMap } from '../charts/GpsMap'

export function DriveTop({ trip, map = true }: { trip: TripData; map?: boolean }) {
  const fmt = useUnitFormatters()
  const points = trip.points
  const range = useDriveRange(points)
  const cursor = useStore((s) => s.selection.cursor)
  const spanMs = useMemo(() => driveSpanMs(points), [points])
  // the strip draws the drive's first chart that has a reading (speed, else RPM, else boost)
  const strip = useMemo(() => overviewCharts(points, { unitSystem: fmt.unitSystem, boostUnit: fmt.boostUnit })
    .find((c) => c.series.length > 0) ?? null, [points, fmt.unitSystem, fmt.boostUnit])
  return (
    <div className="a-top">
      {map && <GpsMap points={points} peakEvents={storedPeakEvents(trip.summary)} bookmarks={trip.bookmarks} height="clamp(140px, 26vh, 320px)"
        range={range} cursor={cursor} />}
      <RangeStrip spec={strip} spanMs={spanMs} />
      <OilPtuNote trip={trip} />
    </div>
  )
}
