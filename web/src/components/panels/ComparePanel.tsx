import { storedTripSummary, storedPeakEvents } from '../../lib/tripSummary'
import { useMemo } from 'react'
import { useStore, useCompareSessions } from '../../store'
import { clearCompared, toggleCompared } from '../../lib/driveLibrary'
import { EmptyState } from '../ui/EmptyState'
import { SectionLabel } from '../ui/SectionLabel'
import { DeltaCard } from '../ui/DeltaCard'
import { ComparisonChart } from '../charts/ComparisonChart'
import { GpsMap } from '../charts/GpsMap'
import { comparableOil, oilPtuNote } from '../../lib/oilPtuMapping'
import { compareSessionCards, overlayBoostSource } from '../../lib/compare'
import { exportSchemaNote } from '../../lib/exportSchema'
import { boostLabel } from '../../lib/boost'
import { estimateSuffix } from '../../lib/distance'
import { fmtDateShort, useUnitFormatters } from '../../lib/format'
import { colors, chartColors } from '../../styles/tokens'

const SESSION_COLORS = [chartColors[0], chartColors[1], chartColors[2], chartColors[4]]

export function ComparePanel() {
  // ── Hooks (must run on every render path — keep above any early return) ──
  const fmt = useUnitFormatters()
  const sessions = useStore((s) => s.drives)
  const compareIds = useStore((s) => s.compareSessionIds)
  const compareSessions = useCompareSessions()
  const failedIds = useStore((s) => s.compareFailedIds)

  // Only sessions with trip data are useful for comparison
  const eligibleSessions = useMemo(
    () => sessions.filter((s) => s.hasDrive),
    [sessions]
  )

  // the drives that did open, in ticked order: the first of them is the base (#416 ticket 3)
  const hasEnough = compareSessions.length >= 2
  const baseSession = compareSessions[0]
  const oilMappings = compareSessions.map((s) => storedTripSummary(s.trip?.summary)?.oilPtuMapping)
  const overlayOil = comparableOil(oilMappings)
  const firstTickedFailed = compareIds.length > 0 && failedIds.includes(compareIds[0])
  // the picker's places follow the comparison: a ticked drive that did not open has none, nor one no longer stored here
  // (#416 ticket 3), so the base is the first that did
  const placed = compareIds.filter((id) => !failedIds.includes(id) && sessions.some((d) => d.id === id))
  const nameOf = (id: string) => sessions.find((d) => d.id === id)?.name ?? 'a compared drive'

  // KPI deltas: compare each session against the first (baseline)
  const allDeltas = useMemo(() => {
    if (!hasEnough || !baseSession?.trip) return []
    return compareSessions.slice(1).map((s) => {
      if (!s.trip) return []
      return compareSessionCards(baseSession, s, fmt.unitSystem)
    })
  }, [compareSessions, hasEnough, baseSession, fmt.unitSystem])

  // ── Early returns (after all hooks) ──
  if (eligibleSessions.length < 2) {
    return (
      <EmptyState
        icon="⟺"
        title="Need More Sessions"
        description="Import at least 2 sessions with trip data to compare them."
      />
    )
  }

  return (
    <div className="max-w-6xl mx-auto space-y-2">
      {/* Session picker */}
      <SectionLabel>Select Sessions to Compare (2–4)</SectionLabel>
      <div className="space-y-1.5">
        {eligibleSessions.map((sess) => {
          const idx = placed.indexOf(sess.id)
          const isSelected = compareIds.includes(sess.id)
          const color = idx >= 0 ? SESSION_COLORS[idx % SESSION_COLORS.length] : undefined   // its line's colour, once it has a place

          return (
            <button
              key={sess.id}
              onClick={() => toggleCompared(sess.id)}
              className={`
                w-full flex items-center gap-3 p-3 rounded-lg border text-left transition-all
                ${isSelected
                  ? 'bg-surf3 border-accent/30'
                  : 'bg-surf2 border-brd hover:border-dim'
                }
              `}
            >
              {/* Color indicator */}
              <div
                className="w-3 h-3 rounded-full shrink-0 border-2"
                style={{
                  backgroundColor: color ?? 'transparent',
                  borderColor: color ?? colors.dim,
                }}
              />
              <div className="flex-1 min-w-0">
                <div className="text-sm font-mono text-frost truncate">{sess.name || 'Unnamed drive'}</div>
                <div className="flex gap-3 text-[10px] font-mono text-dim uppercase mt-0.5">
                  <span>{Number.isFinite(sess.importedAt) ? fmtDateShort(sess.importedAt) : 'Date unknown'}</span>
                  {sess.summary && Number.isFinite(sess.summary.distanceKm) && <span>{sess.summary.distanceKm.toFixed(1)} km{estimateSuffix(sess.summary)}</span>}
                  <span>{sess.meta?.appVersion ? `v${sess.meta.appVersion}` : 'App version unknown'}</span>
                </div>
              </div>
              {idx >= 0 && (
                <span className="text-[10px] font-mono uppercase tracking-wider"
                  style={{ color }}
                >
                  {idx === 0 ? 'Base' : `#${idx + 1}`}
                </span>
              )}
            </button>
          )
        })}
      </div>

      {compareIds.length > 0 && (
        <button
          onClick={clearCompared}
          className="text-[10px] font-mono text-dim hover:text-frost uppercase tracking-wider transition-colors"
        >
          Clear Selection
        </button>
      )}

      {/* A compared drive that could not be read (#407), named as the list calls it now */}
      {failedIds.map((id) => (
        <p key={id} role="alert" className="text-sm font-mono" style={{ color: colors.warn }}>
          Couldn't open {nameOf(id)}.
        </p>
      ))}
      {/* the drives that did open are compared (#416 ticket 3): the base they are compared with, or why not */}
      {failedIds.length > 0 && hasEnough && firstTickedFailed && (
        <p className="text-sm font-mono text-frost">Base drive: {baseSession.name} ({nameOf(compareIds[0])} couldn't be opened).</p>
      )}
      {failedIds.length > 0 && !hasEnough && (
        <p className="text-sm font-mono text-frost">Compare needs at least two drives that open.</p>
      )}

      {/* Comparison results */}
      {hasEnough && (
        <>
          {!overlayOil ? (
            <p className="text-sm font-mono text-mid">Oil comparison unavailable across different or unverified oil and PTU mappings. Only matching drives can show an oil difference.</p>
          ) : oilPtuNote(oilMappings[0]) && (
            <p className="text-sm font-mono text-mid">{oilPtuNote(oilMappings[0])}</p>
          )}
          {compareSessions.map(s => {
            const note = exportSchemaNote(s.meta?.exportSchemaVersion, s.meta, !!s.trip?.profile)
            return note ? <p key={s.id} className="text-sm font-mono text-mid">{s.name || 'Unnamed drive'}: {note}</p> : null
          })}
          {/* KPI Deltas — show comparison against baseline */}
          {allDeltas.map((deltas, ci) => (
            <div key={ci}>
              <SectionLabel>
                {compareSessions[ci + 1]?.name ?? 'Session'} vs {baseSession?.name ?? 'Base'}
              </SectionLabel>
              <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
                {deltas.map((d) => (
                  <DeltaCard key={d.label} delta={d} />
                ))}
              </div>
            </div>
          ))}

          {/* Overlay charts */}
          <SectionLabel>Speed Overlay</SectionLabel>
          <ComparisonChart sessions={compareSessions} dataKey="speedKph" label="Speed (KPH)" />

          <SectionLabel>RPM Overlay</SectionLabel>
          <ComparisonChart sessions={compareSessions} dataKey="rpm" label="RPM" />

          {/* #207: one measurement per overlay — sessions whose boost comes from different sources aren't overlaid */}
          {(() => {
            const src = overlayBoostSource(compareSessions)
            return src === undefined ? (
              <>
                <SectionLabel>Boost Overlay</SectionLabel>
                <p className="text-xs font-mono text-dim px-1">
                  Not overlaid — these sessions recorded boost from different sources (TIP vs CAN 0x0F8 vs not recorded).
                </p>
              </>
            ) : (
              <>
                <SectionLabel>{src === 'TIP_033E' ? 'TIP Overlay' : 'Boost Overlay'}</SectionLabel>
                <ComparisonChart sessions={compareSessions} dataKey="boostPsi" label={`${boostLabel(src)} (PSI)`} />
              </>
            )
          })()}

          <SectionLabel>Lateral G Overlay</SectionLabel>
          <ComparisonChart
            sessions={compareSessions}
            dataKey="latG"
            label="Lateral G"
            yFormatter={(v) => `${v.toFixed(2)}G`}
          />

          <SectionLabel>Throttle Overlay</SectionLabel>
          <ComparisonChart sessions={compareSessions} dataKey="throttlePct" label="Throttle (%)" />

          {/* T4B: Thermal overlays */}
          <SectionLabel>Coolant Temperature Overlay</SectionLabel>
          <ComparisonChart
            sessions={compareSessions}
            dataKey="coolantC"
            unitSystem={fmt.unitSystem}
            label={`Coolant (${fmt.tempUnit})`}
            yFormatter={(v) => `${v.toFixed(0)}°`}
          />

          {overlayOil && <>
            <SectionLabel>Oil Temperature Overlay</SectionLabel>
            <ComparisonChart
              sessions={compareSessions}
              dataKey="oilTempC"
              unitSystem={fmt.unitSystem}
              label={`Oil (${fmt.tempUnit})`}
              yFormatter={(v) => `${v.toFixed(0)}°`}
            />
          </>}

          {/* T4C: Extended comparison charts */}
          <SectionLabel>Longitudinal G Overlay</SectionLabel>
          <ComparisonChart
            sessions={compareSessions}
            dataKey="longG"
            label="Longitudinal G"
            yFormatter={(v) => `${v.toFixed(2)}G`}
          />

          <SectionLabel>Brake Pressure Overlay</SectionLabel>
          <ComparisonChart sessions={compareSessions} dataKey="brakePressure" label="Brake Pressure" />

          <SectionLabel>Steering Angle Overlay</SectionLabel>
          <ComparisonChart
            sessions={compareSessions}
            dataKey="steeringAngle"
            label="Steering Angle (°)"
            yFormatter={(v) => `${v.toFixed(0)}°`}
          />

          {/* Split GPS maps */}
          <SectionLabel>Route Comparison</SectionLabel>
          {/* One map per row below md for any number of drives (#344); two per row from md, as before */}
          <div className="grid gap-3 grid-cols-1 md:grid-cols-2">
            {compareSessions.map((s, i) => (
              <div key={s.id}>
                <div className="text-[10px] font-mono uppercase tracking-wider mb-1 flex items-center gap-1.5">
                  <span
                    className="w-2 h-2 rounded-full inline-block"
                    style={{ backgroundColor: SESSION_COLORS[i % SESSION_COLORS.length] }}
                  />
                  <span style={{ color: SESSION_COLORS[i % SESSION_COLORS.length] }}>
                    {s.name}
                  </span>
                </div>
                {s.trip && s.trip.points.some((p) => p.lat !== 0 || p.lng !== 0) ? (
                  <GpsMap
                    points={s.trip.points}
                    peakEvents={storedPeakEvents(s.trip.summary)}
                    height="30vh"
                  />
                ) : (
                  <div className="h-[30vh] flex items-center justify-center rounded-lg border border-brd bg-surf2 text-dim text-xs font-mono">
                    No GPS data
                  </div>
                )}
              </div>
            ))}
          </div>
        </>
      )}
    </div>
  )
}
