import { measuredBaro } from '../../lib/boost'
// Engine, a drive's view of boost control (#416 ticket 7; spec #389 stories 17 and 18): TIP actual against the PCM's
// boost target and the wastegate duty, with the measurement named beside them, and the boost sweep as a table per gear.
// Charts and table follow the page's one range (lib/selection.ts); a card whose field the import lacks stays and says why.
import { useMemo } from 'react'
import { exportSchemaNote } from '../../lib/exportSchema'
import { useCurrentDrive } from '../../store'
import { driveSpanMs, pointsInRange, useDriveRange } from '../../lib/selection'
import { boostSweep, ENGINE_WORDS, engineCharts, engineFields, LOADED_TARGET_KPA_MIN, type GearSweep } from '../../lib/boostControl'
import { HIGH_DUTY_PCT, showDuty } from '../../lib/readings'
import { clock } from '../../lib/chartSpec'
import { useUnitFormatters } from '../../lib/format'
import { DriveChart } from '../chart/DriveChart'
import { DriveTop } from './DriveTop'

const ORDINAL = ['', '1st', '2nd', '3rd', '4th', '5th', '6th']

export function EngineView() {
  const { state, session } = useCurrentDrive()
  const fmt = useUnitFormatters()
  const points = useMemo(() => session?.trip?.points ?? [], [session])
  const range = useDriveRange(points)
  const spanMs = useMemo(() => driveSpanMs(points), [points])
  const [pressure, wastegate] = useMemo(() => engineCharts(points, fmt.boostUnit), [points, fmt.boostUnit])
  const fields = useMemo(() => engineFields(points), [points])
  const rows = useMemo(() => boostSweep(pointsInRange(points, range)), [points, range])

  if (state === 'being read' || state === 'read failed' || !session) return <div aria-busy="true" />
  if (points.length === 0) {
    return <p className="a-notice">This import has no drive recording, so there is no boost to show. Its session log is under Diagnostics.</p>
  }
  const schemaNote = exportSchemaNote(session.meta?.exportSchemaVersion, session.meta, !!session.trip?.profile)
  const pressureMissing = fields.tipActualKpa === 'absent' && fields.boostTargetKpa === 'absent'
  const hasPressure = fields.tipActualKpa === 'read' || fields.boostTargetKpa === 'read'
  const baroEverywhere = points.every((p) =>
    (p.tipActualKpa == null && p.boostTargetKpa == null) || measuredBaro(p.baroKpa) != null)
  const where = range ? `${clock(range.from)} – ${clock(range.to)}` : 'whole drive'
  const shortfall = (psi: number) => {
    const text = fmt.boost(Math.abs(psi))
    if (text === fmt.boost(0)) return 'On target'
    return `${text} ${psi > 0 ? 'short' : 'over'}`
  }
  const wastegateText = ({ maxWgdcPct, highDuty }: GearSweep) => {
    if (maxWgdcPct == null) return 'No reading'
    return showDuty(maxWgdcPct) + (highDuty ? ' % · high' : ' %')
  }

  return (
    <div className="a-engine">
      {schemaNote && <p className="a-warn">{schemaNote}</p>}
      <DriveTop trip={session.trip!} />
      <section aria-labelledby="en-control">
        <h2 id="en-control" className="a-h2">Boost control</h2>
        {hasPressure && <p className="a-baro">{ENGINE_WORDS.measurement} {baroEverywhere ? ENGINE_WORDS.baroMeasured : ENGINE_WORDS.baroPartly}</p>}
        <div className="a-charts">
          <DriveChart spec={pressure} spanMs={spanMs} none={pressureMissing ? ENGINE_WORDS.noPressure : undefined} />
          <DriveChart spec={wastegate} spanMs={spanMs} none={fields.wgdcPct === 'absent' ? ENGINE_WORDS.noWastegate : undefined} />
        </div>
      </section>
      <section aria-labelledby="en-sweep">
        <h2 id="en-sweep" className="a-h2">Boost sweep by gear</h2>
        {rows.length === 0 ? <p className="a-chart-none">{ENGINE_WORDS.noSweep} {range ? 'in this range.' : 'in this drive.'}</p> : (
          <>
            <div className="a-sweep-wrap">
            <table className="a-sweep">
              <caption>Boost sweep by gear, {where}</caption>
              <thead><tr><th scope="col">Gear</th><th scope="col">Peak TIP</th><th scope="col">Average against target</th>
                <th scope="col">Peak commanded duty (high at {HIGH_DUTY_PCT} %)</th><th scope="col">Samples</th></tr></thead>
              <tbody>
                {rows.map((r) => (
                  <tr key={r.gear}>
                    <th scope="row">{ORDINAL[r.gear]}</th>
                    <td>{fmt.boost(r.peakBoostPsi)}{!r.baroMeasured && <small> against standard atmosphere</small>}</td>
                    <td>{shortfall(r.avgShortfallPsi)}</td>
                    <td>{wastegateText(r)}</td>
                    <td>{r.samples}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            </div>
            <p className="a-baro">A sample counts when the target is at least {LOADED_TARGET_KPA_MIN} kPa absolute and TIP was read in the same recorded point, as the app counts it.</p>
          </>
        )}
      </section>
    </div>
  )
}
