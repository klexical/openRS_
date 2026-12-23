import { storedTripSummary, storedPeakEvents } from '../../lib/tripSummary'
import { exportSchemaNote } from '../../lib/exportSchema'
import { OilPtuNote } from '../ui/OilPtuNote'
import { useMemo } from 'react'
import { useCurrentDrive } from '../../store'
import { TRIP_WHOLE_DRIVE_ONLY } from '../../lib/rangeSummary'
import { clampRange, commitRangeToAddress, driveSpanMs, setRange, useDriveRange, type TimeRange } from '../../lib/selection'
import { EmptyState } from '../ui/EmptyState'
import { SectionLabel } from '../ui/SectionLabel'
import { TpmsSummaryCard } from '../ui/TpmsSummaryCard'
import { TimeSeriesChart } from '../charts/TimeSeriesChart'
import { ModeTimeline } from '../charts/ModeTimeline'
import { GForceScatter } from '../charts/GForceScatter'
import { TempStackChart } from '../charts/TempStackChart'
import { Histogram } from '../charts/Histogram'
import { ThermalProgressionChart } from '../charts/ThermalProgressionChart'
import { ThermalRecordCard } from '../ui/ThermalRecordCard'
import { useUnitFormatters } from '../../lib/format'
import { latestTpms, tripChartData as tripChartData } from '../../lib/readings'
import { primaryBoostSource, pressureSeries, sourceName } from '../../lib/boost'
import { convertBoost, tirePressValue, unitChartRows } from '../../lib/units'
import { fmtDuration } from '../../lib/format'
import { colors, chartColors } from '../../styles/tokens'

/** Said under More charts' heading: what moved to Overview, and that the rest is waiting for slice 4. */
export const MORE_CHARTS_NOTE = 'The route, speed, RPM, boost and the headline numbers are on Overview. These charts keep their older look until a later update gives them views of their own.'

/**
 * More charts (#416 ticket 6): Trip's charts that Overview did not take, the Dashboard's tyre-pressure card and observer's
 * notes, until slice 4's Heat and chassis view replaces them (the owner's choice, 2026-11-29).
 */
export function TripPanel() {
  // ── Hooks (must run on every render path — keep above any early return) ──
  const { state, session } = useCurrentDrive()
  // nothing to draw while the drive is read, or after its read failed (the drive's page says so; #384)
  const opening = state === 'being read' || state === 'read failed'
  const fmt = useUnitFormatters()

  const trip = session?.trip ?? null
  // Stable identity so the useMemo below doesn't rebuild every render
  const points = useMemo(() => trip?.points ?? [], [trip])
  const range = useDriveRange(points)   // the selection, clamped to this drive (#416 ticket 2)

  // Chart rows with relative time in seconds; a missing reading is null → a gap, never a 0 dip
  const chartData = useMemo(() => tripChartData(points), [points])
  // #381: speeds, temperatures and tyre pressures in the selected units (a gap stays a gap); pressure rows below
  const rows = useMemo(() => unitChartRows(chartData, fmt.unitSystem, fmt.tirePressUnit),
    [chartData, fmt.unitSystem, fmt.tirePressUnit])
  // #207: the boost distribution reads one measurement
  const boostSource = useMemo(() => primaryBoostSource(points), [points])
  // TPMS: each corner's most recent valid reading, found independently (corners are polled out of phase, main e9cd565)
  const tpmsData = useMemo(() => latestTpms(points), [points])

  // ── Early returns (after all hooks) ──
  if (opening) return <div aria-busy="true" />   // #384: the selected drive is still being read

  if (!session) {
    return <EmptyState icon="◎" title="No Session Selected" description="Select a session to view trip data." />
  }

  if (!trip || points.length === 0) {
    return (
      <EmptyState
        icon="◎"
        title="No Trip Data"
        description={
          session.diagnostics
            ? 'This session has diagnostic data but no drive recording. To bring a drive in, open openRS_ → TRIP, tap the drive and SHARE it, then import that ZIP.'
            : 'This session does not contain trip data.'
        }
      />
    )
  }

  const schemaNote = exportSchemaNote(session.meta?.exportSchemaVersion, session.meta, !!trip.profile)
  const peakEvents = storedPeakEvents(trip.summary)
  const thermalRecord = trip.profile?.thermalRecord

  const fmtTime = (sec: number) => {
    // Round the elapsed time once so the last half-second carries into the next minute.
    const total = Math.round(sec)
    const m = Math.floor(total / 60)
    const s = total % 60
    return `${m}:${s.toString().padStart(2, '0')}`
  }

  // Check data availability
  const hasThrottle = points.some((p) => p.throttlePct >= 0)
  const hasTpmsPress = tpmsData && [tpmsData.pressLF, tpmsData.pressRF, tpmsData.pressLR, tpmsData.pressRR].some((v) => v >= 0)
  const hasTpmsTemp = tpmsData && [tpmsData.tempLF, tpmsData.tempRF, tpmsData.tempLR, tpmsData.tempRR].some((v) => v > -90)
  const hasBrake = points.some((p) => (p.brakePressure ?? 0) > 0)
  const hasSteering = points.some((p) => p.steeringAngle != null && p.steeringAngle !== 0)
  const hasLongG = points.some((p) => p.longG != null && p.longG !== 0)

  const syncId = 'trip-charts'
  // #416 ticket 2: every chart shows the page's one range; a brush is a writer of it (seconds here, as the rows' times)
  const rangeProps = {
    range: range ? { from: range.from / 1000, to: range.to / 1000 } : null,
    onRange: (r: TimeRange | null) =>
      setRange(clampRange(r ? { from: Math.round(r.from * 1000), to: Math.round(r.to * 1000) } : null, driveSpanMs(points))),
    onRangeDone: commitRangeToAddress,
  }

  return (
    <div className="max-w-6xl mx-auto space-y-2">
      {/* #416 ticket 6 (the owner's choice, 2026-11-29): Overview took the route, speed, RPM, boost and the headline
          numbers; the rest stays here, in the older look, until slice 4 replaces it */}
      <div className="mb-2">
        <h2 className="text-sm font-display tracking-wide text-frost">More charts</h2>
        <p className="text-xs font-mono text-mid">{MORE_CHARTS_NOTE}</p>
      </div>

      {schemaNote && <p className="a-warn">{schemaNote}</p>}
      <OilPtuNote trip={trip} />
      <SectionLabel>Drive Modes</SectionLabel>
      <ModeTimeline points={points} canonicalTimeline={trip.canonicalModeTimeline} />

      {/* Thermal Progression (T2B): a start, peak and end of the whole drive, left out while a range is set (#416 ticket 2),
          and Trip's own line says so */}
      {range && (trip.thermalProgression || tpmsData) && <p className="text-xs font-mono text-mid px-1">{TRIP_WHOLE_DRIVE_ONLY}</p>}
      {!range && trip.thermalProgression && (
        <>
          <SectionLabel>Thermal Progression</SectionLabel>
          <ThermalProgressionChart data={trip.thermalProgression} />
        </>
      )}
      {/* #315: the thermal record saved with the drive (limits per profile, peaks, TEMP flags); a drive imported before
          Sapphire read it has none to show */}
      {!range && thermalRecord && (
        <>
          <SectionLabel>Thermal Record</SectionLabel>
          {storedTripSummary(trip.summary)?.oilPtuMapping === 'unverified' && thermalRecord.basis !== 'none' && (
            <p className="text-xs font-mono text-mid">
              This record uses the saved profile’s labels. Its oil and PTU limits and peaks cannot be matched to the recorded points.
            </p>
          )}
          <ThermalRecordCard record={thermalRecord} progression={trip.thermalProgression} />
        </>
      )}

      {hasThrottle && (
        <>
          <SectionLabel>Throttle (%)</SectionLabel>
          <TimeSeriesChart
            data={rows}
            series={[{ key: 'throttlePct', label: 'Throttle', color: chartColors[5] }]}
            xFormatter={fmtTime}
            syncId={syncId}
            {...rangeProps}
          />
        </>
      )}

      {/* Brake Pressure (T2D) */}
      {hasBrake && (
        <>
          <SectionLabel>Brake Pressure</SectionLabel>
          <TimeSeriesChart
            data={rows}
            series={[{ key: 'brakePressure', label: 'Brake', color: chartColors[5] }]}
            xFormatter={fmtTime}
            syncId={syncId}
            {...rangeProps}
          />
        </>
      )}

      {/* Steering Angle (T2E) */}
      {hasSteering && (
        <>
          <SectionLabel>Steering Angle (°)</SectionLabel>
          <TimeSeriesChart
            data={rows}
            series={[{ key: 'steeringAngle', label: 'Steering', color: chartColors[4] }]}
            xFormatter={fmtTime}
            yFormatter={(v) => `${v.toFixed(0)}°`}
            syncId={syncId}
            {...rangeProps}
          />
        </>
      )}

      <SectionLabel>Temperatures ({fmt.tempUnit})</SectionLabel>
      <TimeSeriesChart
        data={rows}
        series={[
          { key: 'coolantC', label: 'Coolant', color: colors.cyan },
          { key: 'oilTempC', label: 'Oil', color: colors.orange },
          { key: 'rduTempC', label: 'RDU', color: chartColors[4] },
          { key: 'ptuTempC', label: 'PTU', color: chartColors[3] },
        ]}
        xFormatter={fmtTime}
        yFormatter={(v) => `${v}°`}
        height={220}
        syncId={syncId}
        {...rangeProps}
      />

      <SectionLabel>Lateral G</SectionLabel>
      <TimeSeriesChart
        data={rows}
        series={[{ key: 'latG', label: 'Lat G', color: chartColors[3] }]}
        xFormatter={fmtTime}
        yFormatter={(v) => `${v.toFixed(2)}G`}
        syncId={syncId}
        {...rangeProps}
        peakEvents={peakEvents}
        peakFilter="latG"
      />

      {/* Longitudinal G (T2F) */}
      {hasLongG && (
        <>
          <SectionLabel>Longitudinal G</SectionLabel>
          <TimeSeriesChart
            data={rows}
            series={[{ key: 'longG', label: 'Long G', color: chartColors[6] }]}
            xFormatter={fmtTime}
            yFormatter={(v) => `${v.toFixed(2)}G`}
            syncId={syncId}
            {...rangeProps}
          />
        </>
      )}

      <SectionLabel>Fuel Level (%)</SectionLabel>
      <TimeSeriesChart
        data={rows}
        series={[{ key: 'fuelPct', label: 'Fuel %', color: chartColors[6] }]}
        xFormatter={fmtTime}
        syncId={syncId}
        {...rangeProps}
      />

      <SectionLabel>Wheel Speeds ({fmt.speedUnit})</SectionLabel>
      <TimeSeriesChart
        data={rows}
        series={[
          { key: 'wsFL', label: 'FL', color: colors.cyan },
          { key: 'wsFR', label: 'FR', color: chartColors[1] },
          { key: 'wsRL', label: 'RL', color: chartColors[2] },
          { key: 'wsRR', label: 'RR', color: chartColors[3] },
        ]}
        xFormatter={fmtTime}
        height={220}
        syncId={syncId}
        {...rangeProps}
      />

      {/* TPMS (from the Dashboard): each corner's latest reading of the whole drive */}
      {!range && tpmsData && (
        <>
          <SectionLabel>TPMS</SectionLabel>
          <TpmsSummaryCard data={tpmsData} unitSystem={fmt.unitSystem} tirePressUnit={fmt.tirePressUnit} />
        </>
      )}

      {hasTpmsPress && (
        <>
          <SectionLabel>Tire Pressure ({fmt.tirePressUnit})</SectionLabel>
          <TimeSeriesChart
            data={rows}
            series={[
              { key: 'tirePressLF', label: 'LF', color: colors.cyan },
              { key: 'tirePressRF', label: 'RF', color: chartColors[1] },
              { key: 'tirePressLR', label: 'LR', color: chartColors[2] },
              { key: 'tirePressRR', label: 'RR', color: chartColors[3] },
            ]}
            xFormatter={fmtTime}
            yFormatter={(v) => tirePressValue(v, fmt.tirePressUnit)}
            valueFormatter={(v) => `${tirePressValue(v, fmt.tirePressUnit)} ${fmt.tirePressUnit}`}
            height={200}
            syncId={syncId}
            {...rangeProps}
          />
        </>
      )}

      {hasTpmsTemp && (
        <>
          <SectionLabel>Tire Temperature ({fmt.tempUnit})</SectionLabel>
          <TimeSeriesChart
            data={rows}
            series={[
              { key: 'tireTempLF', label: 'LF', color: colors.cyan },
              { key: 'tireTempRF', label: 'RF', color: chartColors[1] },
              { key: 'tireTempLR', label: 'LR', color: chartColors[2] },
              { key: 'tireTempRR', label: 'RR', color: chartColors[3] },
            ]}
            xFormatter={fmtTime}
            yFormatter={(v) => `${v}°`}
            valueFormatter={(v) => `${Math.round(v)}${fmt.tempUnit}`}
            height={200}
            syncId={syncId}
            {...rangeProps}
          />
        </>
      )}

      <SectionLabel>AWD Torque (Nm)</SectionLabel>
      <TimeSeriesChart
        data={rows}
        series={[
          { key: 'awdL', label: 'Left', color: colors.cyan },
          { key: 'awdR', label: 'Right', color: chartColors[1] },
        ]}
        xFormatter={fmtTime}
        syncId={syncId}
        {...rangeProps}
      />

      {/* ── Advanced Visualizations ── */}

      <SectionLabel>G-Force vs Speed</SectionLabel>
      <GForceScatter points={points} />

      <SectionLabel>Thermal Soak ({fmt.tempUnit})</SectionLabel>
      <TempStackChart points={points} syncId={syncId} {...rangeProps} />

      <SectionLabel>RPM Distribution</SectionLabel>
      <Histogram
        values={points.map((p) => p.rpm).filter((v): v is number => v != null)}
        bins={14}
        color={colors.cyan}
        xLabel="RPM"
        yLabel="Samples"
      />

      <SectionLabel>{sourceName(boostSource)} Distribution ({fmt.boostUnit})</SectionLabel>
      <Histogram
        values={pressureSeries(points, boostSource, fmt.boostUnit)
          .filter((v): v is number => v != null && v > convertBoost(-5, fmt.boostUnit))}
        bins={12}
        color={chartColors[1]}
        xLabel={fmt.boostUnit}
        yLabel="Samples"
      />

      {/* Observer's notes typed in the car (from the Dashboard) */}
      {trip.bookmarks && trip.bookmarks.length > 0 && (
        <>
          <SectionLabel>Observer’s notes ({trip.bookmarks.length})</SectionLabel>
          <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
            <div className="max-h-[200px] overflow-y-auto">
              <table className="w-full text-xs font-mono">
                <thead className="sticky top-0 bg-surf3">
                  <tr className="text-left text-dim uppercase tracking-wider">
                    <th className="px-3 py-2">Drive time</th>
                    <th className="px-3 py-2">Note (typed in the car)</th>
                    <th className="px-3 py-2">Speed</th>
                    <th className="px-3 py-2">RPM</th>
                    <th className="px-3 py-2">Boost</th>
                  </tr>
                </thead>
                <tbody>
                  {trip.bookmarks.map((bm, i) => (
                    <tr key={i} className="border-t border-brd hover:bg-surf3/50">
                      <td className="px-3 py-1.5 text-dim">{bm.relMs != null ? fmtDuration(bm.relMs) : '—'}</td>
                      <td className="px-3 py-1.5" style={{ color: '#E040FB' }}>{bm.label || `#${i + 1} (no text)`}</td>
                      <td className="px-3 py-1.5 text-frost">{bm.speedKph == null ? '—' : fmt.speed(bm.speedKph)}</td>
                      <td className="px-3 py-1.5 text-frost">{bm.rpm ?? '—'}</td>
                      <td className="px-3 py-1.5 text-frost">{bm.boostPsi != null ? fmt.boost(bm.boostPsi) : '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </>
      )}
    </div>
  )
}
