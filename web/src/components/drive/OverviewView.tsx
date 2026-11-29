// Overview, the first view of a drive's page (#416 tickets 5 and 6; spec #389 stories 9–14). The route map and the
// strip of the whole drive stay fixed at the top; below them the headline numbers and the speed, RPM and boost charts,
// all following the one range and cursor (lib/selection.ts). Charts are described as data (lib/chartSpec.ts) and drawn
// by the adapter (components/chart/), which loads the chart engine with this view only.
import { useMemo } from 'react'
import { useCurrentDrive, useStore } from '../../store'
import { overviewCharts, type ChartSpec } from '../../lib/chartSpec'
import { driveSpanMs, useDriveRange } from '../../lib/selection'
import { OVERVIEW_WHOLE_DRIVE_ONLY, summaryInRange } from '../../lib/rangeSummary'
import { exportSchemaNote } from '../../lib/exportSchema'
import { ExportDropdown } from '../ui/ExportDropdown'
import { primaryBoostSource, sourceName } from '../../lib/boost'
import { fmtDuration, fmtNumber, useUnitFormatters } from '../../lib/format'
import { DISTANCE_ESTIMATE_NOTE, isDistanceEstimate } from '../../lib/distance'
import { baroLine, perfRunLines } from '../../lib/overviewFacts'
import { DriveChart } from '../chart/DriveChart'
import { RangeStrip } from '../chart/RangeStrip'
import { GpsMap } from '../charts/GpsMap'

export function OverviewView() {
  const { state, session } = useCurrentDrive()
  const fmt = useUnitFormatters()
  const trip = session?.trip ?? null
  const points = useMemo(() => trip?.points ?? [], [trip])
  const range = useDriveRange(points)
  const cursor = useStore((s) => s.selection.cursor)
  const spanMs = useMemo(() => driveSpanMs(points), [points])
  const specs = useMemo(() => overviewCharts(points, { unitSystem: fmt.unitSystem, boostUnit: fmt.boostUnit }),
    [points, fmt.unitSystem, fmt.boostUnit])
  const boostSource = useMemo(() => primaryBoostSource(points), [points])
  const ranged = useMemo(() => summaryInRange(points, range, boostSource), [points, range, boostSource])

  if (state === 'being read' || state === 'read failed' || !session) return <div aria-busy="true" />
  const schemaNote = exportSchemaNote(session.meta.exportSchemaVersion)
  // the import's identity: the app and firmware that wrote it, a newer export than this Sapphire knows, Race Ready
  const about = (
    <div className="a-about">
      <p>
        <span>App v{session.meta.appVersion}</span>
        {session.meta.firmwareVersion !== 'unknown' && <span>Firmware {session.meta.firmwareVersion}</span>}
        {points.some((p) => p.raceReady) && <span className="a-tag">Race Ready detected</span>}
      </p>
      {schemaNote && <p className="a-warn">{schemaNote}</p>}
      <ExportDropdown session={session} />
    </div>
  )
  if (!trip || points.length === 0) {
    return <>{about}<p className="a-notice">This import has no drive recording, so there is no route or chart to show. Its session log is under Diagnostics.</p></>
  }

  const s = trip.summary
  const orDash = (v: number | null | undefined, f: (v: number) => string) => (v == null || !Number.isFinite(v) ? '—' : f(v))
  const runs = perfRunLines(trip.perfRuns)
  const strip = specs.find((c) => c.series.length > 0) ?? null
  const headline: { label: string; value: string; note?: string }[] = [
    { label: 'Distance', value: ranged ? orDash(ranged.distanceKm, fmt.distance) : fmt.distance(s.distanceKm),
      note: ranged || isDistanceEstimate(s) ? DISTANCE_ESTIMATE_NOTE : undefined },
    { label: 'Duration', value: fmtDuration(ranged ? ranged.durationMs : s.durationMs) },
    { label: 'Average speed', value: orDash(ranged ? ranged.avgSpeedKph : s.avgSpeedKph, fmt.speed) },
    { label: 'Top speed', value: orDash(ranged ? ranged.peakSpeedKph : s.peakSpeedKph, fmt.speed) },
    { label: 'Average RPM', value: orDash(ranged ? ranged.avgRpm : s.avgRpm, (v) => fmtNumber(v, 0)) },
    { label: 'Peak RPM', value: orDash(ranged ? ranged.peakRpm : s.peakRpm, (v) => fmtNumber(v, 0)) },
    { label: `Peak boost (${sourceName(boostSource)})`, value: orDash(ranged ? ranged.peakBoostPsi : s.peakBoostPsi, fmt.boost) },
    { label: 'Peak lateral G', value: orDash(ranged ? ranged.peakLatG : s.peakLatG, (v) => `${fmtNumber(v, 2)} G`) },
    { label: 'Peak longitudinal G', value: orDash(ranged ? ranged.peakLongG : s.peakLongG, (v) => `${fmtNumber(v, 2)} G`) },
    { label: 'Peak coolant', value: fmt.temp(ranged ? ranged.peakCoolantC : s.peakCoolantC) },
    { label: 'Peak oil', value: fmt.temp(ranged ? ranged.peakOilTempC : s.peakOilTempC) },
    // whole-drive figures: they cannot be cut to a range, so they are left out while one is set
    ...(!ranged && s.fuelUsedL > 0 ? [
      { label: 'Fuel used', value: `${fmtNumber(s.fuelUsedL)} L` },
      { label: 'Economy', value: fmt.fuelEconomy(s.avgFuelEconomy) },
    ] : []),
    ...(!ranged && s.aggressionScore != null && s.aggressionScore > 0 ? [{ label: 'Aggression', value: `${Math.round(s.aggressionScore)} / 100` }] : []),
  ]

  return (
    <div className="a-overview">
      {about}
      <div className="a-top">
        <GpsMap points={points} peakEvents={s.peakEvents} bookmarks={trip.bookmarks} height="clamp(140px, 26vh, 320px)"
          range={range} cursor={cursor} />
        <RangeStrip spec={strip} spanMs={spanMs} />
      </div>
      <section aria-labelledby="ov-numbers">
        <h2 id="ov-numbers" className="a-h2">{ranged ? 'This range' : 'Whole drive'}</h2>
        <dl className="a-headline">
          {headline.map((h) => (
            <div key={h.label}><dt>{h.label}</dt><dd>{h.value}{h.note && <small>{h.note}</small>}</dd></div>
          ))}
        </dl>
        {ranged && <p className="a-baro">{OVERVIEW_WHOLE_DRIVE_ONLY}</p>}
      </section>
      {/* the boost figures' context, once for the drive (#389 story 16) */}
      <p className="a-baro">{baroLine(points, fmt.boostUnit)}</p>
      <section aria-label="Charts" className="a-charts">
        {specs.map((spec: ChartSpec) => <DriveChart key={spec.id} spec={spec} spanMs={spanMs} />)}
      </section>
      <section aria-labelledby="ov-runs">
        <h2 id="ov-runs" className="a-h2">Performance runs</h2>
        {runs.length === 0 ? <p className="a-chart-none">No performance run in this drive.</p> : (
          <>
            <ul className="a-runs">{runs.map((r, i) => <li key={i}>{r}</li>)}</ul>
            {/* #441: a run becomes a link to its stretch once the export gives its time in the drive */}
            <p className="a-chart-none">The app's export does not yet say when in the drive each run happened, so a run cannot set the range yet.</p>
          </>
        )}
      </section>
    </div>
  )
}
