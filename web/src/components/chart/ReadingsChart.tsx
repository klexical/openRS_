// "Readings over time" (#806): the readings a drive recorded, picked by the reader and drawn together over the drive.
// One reading is picked out in colour and the rest are muted, each named at its line end; the picked-out reading's saved
// limits are dashed lines and the drive's events are marked. The chart shows and writes the page's one range and cursor
// (lib/selection.ts), as DriveChart does; what it draws is worked out in lib/readingsChart.ts.
import { useEffect, useMemo, useRef, useState } from 'react'
import type { TripData } from '../../types/session'
import { driveSpanMs, setCursor } from '../../lib/selection'
import { clock, nearestIndex } from '../../lib/chartSpec'
import { useUnitFormatters } from '../../lib/format'
import {
  availableReadings, canAdd, driveEvents, kindDecimals, kindUnit, limitLines, limitsCaption, QUICK_SETS, quickSetKeys,
  rangeStats, readingsSummary, readingValues, recallChoice, rememberChoice, showValue,
  type ReadingDef, type ReadingKind,
} from '../../lib/readingsChart'
import { cssColor, LIMIT_COLOR, loadEngine, type AlignedData, type UPlot } from './engine'
import { useChartGestures } from './useChartGestures'
import { spanShortGaps } from './spanShortGaps'
import { useSelection } from './useSelection'

/** Below this width (a phone) the chart is shorter and its time ticks closer. */
const NARROW_PX = 560
/** An event's name on the chart is cut to this many characters; the key under the chart has it whole. */
const EVENT_NAME_MAX = 20
const shortName = (s: string) => (s.length > EVENT_NAME_MAX ? `${s.slice(0, EVENT_NAME_MAX - 1)}…` : s)

export function ReadingsChart({ driveId, trip }: { driveId: string; trip: TripData }) {
  const fmt = useUnitFormatters()
  const units = useMemo(() => ({ unitSystem: fmt.unitSystem, boostUnit: fmt.boostUnit }), [fmt.unitSystem, fmt.boostUnit])
  const points = trip.points
  const spanMs = useMemo(() => driveSpanMs(points), [points])
  const { range, cursor } = useSelection()
  const offered = useMemo(() => availableReadings(points), [points])

  // what is on the chart: as left on this drive earlier in the visit, else the first quick set the drive has readings for
  const [choice, setChoice] = useState(() => {
    const kept = recallChoice(driveId)
    if (kept) return kept
    const first = QUICK_SETS.map((s) => quickSetKeys(s, offered)).find((keys) => keys.length > 0) ?? offered.slice(0, 1).map((r) => r.key)
    return { picked: first, highlight: first[0] ?? null }
  })
  const choose = (picked: string[], highlight: string | null) => { setChoice({ picked, highlight }); rememberChoice(driveId, picked, highlight) }
  const [adding, setAdding] = useState(false)
  const [narrow, setNarrow] = useState(false)
  const [numbered, setNumbered] = useState(false)

  const chosen = useMemo(() => choice.picked.map((k) => offered.find((r) => r.key === k)).filter((r): r is ReadingDef => r !== undefined), [choice.picked, offered])
  const lit = chosen.find((r) => r.key === choice.highlight) ?? null
  // the picked-out reading's kind takes the left axis
  const kinds = useMemo(() => {
    const all = [...new Set(chosen.map((r) => r.kind))]
    return lit ? [lit.kind, ...all.filter((k) => k !== lit.kind)] : all
  }, [chosen, lit])
  const limits = useMemo(() => (lit && spanMs !== null ? limitLines(lit, trip, spanMs, units) : []), [lit, trip, spanMs, units])
  const events = useMemo(() => driveEvents(trip), [trip])
  const xs = useMemo(() => { const t0 = points[0]?.ts ?? 0; return points.map((p) => p.ts - t0) }, [points])
  const values = useMemo(() => chosen.map((r) => readingValues(r, points, units)), [chosen, points, units])
  const summary = useMemo(() => readingsSummary(chosen, values, xs, range, events, units), [chosen, values, xs, range, events, units])

  const toggle = (r: ReadingDef) => {
    if (choice.picked.includes(r.key)) {
      const next = choice.picked.filter((k) => k !== r.key)
      choose(next, choice.highlight === r.key ? next[0] ?? null : choice.highlight)
    } else if (canAdd(r, chosen)) {
      choose([...choice.picked, r.key], choice.highlight ?? r.key)
    }
  }
  const sets = QUICK_SETS.map((s) => ({ name: s.name, keys: quickSetKeys(s, offered) })).filter((s) => s.keys.length > 0)
  const setOn = (keys: string[]) => keys.length === choice.picked.length && keys.every((k) => choice.picked.includes(k))

  const frame = useRef<HTMLElement>(null)
  const holder = useRef<HTMLDivElement>(null)
  const plot = useRef<UPlot | null>(null)
  const [drawn, setDrawn] = useState(false)
  const height = narrow ? 260 : 320

  useEffect(() => {
    const el = frame.current
    if (!el || typeof ResizeObserver === 'undefined') return
    const ro = new ResizeObserver(() => setNarrow(el.clientWidth < NARROW_PX))
    ro.observe(el)
    return () => ro.disconnect()
  }, [])

  // build the plot once per choice; the range and cursor are applied below without rebuilding
  useEffect(() => {
    if (!holder.current || chosen.length === 0) return
    let gone = false
    const el = holder.current
    const highlight = lit?.key ?? null
    loadEngine().then((UPlot) => {
      if (gone || !UPlot) return
      const axis = cssColor('--a-mid', '#7A9AB8'), grid = cssColor('--a-brd2', '#162030'), ink = cssColor('--a-ink', '#E8F4FF')
      const card = cssColor('--a-card', '#0A0D12'), muted = cssColor('--a-dim', '#547A96')
      const px = UPlot.pxRatio
      const font = (size: number, bold = false) => `${bold ? '700 ' : ''}${Math.round(size * px)}px "JetBrains Mono", monospace`
      const two = kinds.length > 1
      const deg = (k: ReadingKind) => (k === 'temp' ? '°' : '')
      const endText = (r: ReadingDef, v: number) => `${r.label} ${showValue(r.kind, v, units)}${deg(r.kind)}`
      // one kind of reading: the right gutter holds each line's name and last value, as wide as the longest of them
      const probe = document.createElement('canvas').getContext('2d')
      if (probe) probe.font = '700 12px "JetBrains Mono", monospace'
      const gutter = two || !probe ? 6 : 14 + Math.ceil(Math.max(...chosen.map((r, ci) => {
        const mags = values[ci].filter((v): v is number => v !== null).map(Math.abs)
        return probe.measureText(endText(r, mags.length ? -Math.max(...mags) : 0)).width
      })))
      // the picked-out line is drawn last, on top
      const order = chosen.map((_, i) => i).sort((a, b) => Number(chosen[a].key === highlight) - Number(chosen[b].key === highlight))
      const limitVals = limits.map((l) => l.value)
      const u = new UPlot({
        width: Math.max(260, el.clientWidth), height,
        padding: [58, gutter, 0, 0],
        legend: { show: false },
        scales: {
          x: { time: false },
          ...Object.fromEntries(kinds.map((k, i) => [`y${i}`, {
            // round numbers at both ends; the picked-out reading's limits stay in view
            range: (_u: UPlot, lo: number | null, hi: number | null): [number, number] => {
              const all = [lo ?? 0, hi ?? 1, ...(i === 0 && lit?.kind === k ? limitVals : [])]
              const a = Math.min(...all), b = Math.max(...all)
              if (kindDecimals(k, units) > 0) {
                const step = b - a > 10 ? 5 : b - a > 2 ? 1 : 0.5
                return [Math.floor(a / step) * step, Math.max(Math.ceil(b / step) * step, Math.floor(a / step) * step + step)]
              }
              const step = b - a > 2000 ? 1000 : b - a > 40 ? 20 : 10
              const pad = (b - a) * 0.04
              const low = Math.floor((a - pad) / step) * step
              return [a >= 0 ? Math.max(0, low) : low, Math.ceil((b + pad) / step) * step || step]
            },
          }])),
        },
        // the cursor is the page's: uPlot's own pointer handling is off, it is placed from the selection
        cursor: { y: false, drag: { x: false, y: false }, points: { show: true },
          bind: { mousedown: () => null, mouseup: () => null, click: () => null, dblclick: () => null, mousemove: () => null, mouseleave: () => null, mouseenter: () => null } },
        axes: [
          { stroke: axis, grid: { stroke: grid, width: 1 }, ticks: { stroke: grid }, space: narrow ? 56 : 70,
            incrs: [5_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000],
            values: (_u, vals) => vals.map((v) => clock(v)) },
          ...kinds.map((k, i) => ({ scale: `y${i}`, side: i === 0 ? 3 : 1, stroke: axis, size: 46,
            grid: { show: i === 0, stroke: grid, width: 1 }, ticks: { stroke: grid },
            values: (_u: UPlot, vals: number[]) => vals.map((v) => `${Number.isInteger(v) ? v : v.toFixed(1)}${deg(k)}`) })),
        ],
        series: [{}, ...order.map((ci) => {
          const r = chosen[ci]
          return { label: r.label, scale: `y${kinds.indexOf(r.kind)}`, spanGaps: false,
            stroke: r.key === highlight ? r.color : muted, width: r.key === highlight ? 2.5 : 1.25,
            ...(r.spanGapsMs !== undefined ? { gaps: spanShortGaps(px, r.spanGapsMs) } : {}) }
        })],
        hooks: {
          draw: [(u: UPlot) => {
            const ctx = u.ctx, { left, top, width, height: h } = u.bbox
            // each axis is headed with what it measures, level with the page's text (never turned on its side)
            ctx.save()
            ctx.font = font(11); ctx.textBaseline = 'bottom'; ctx.fillStyle = axis
            const head = (k: ReadingKind) => {
              const mine = chosen.filter((r) => r.kind === k), unit = kindUnit(k, units)
              return two && mine.length === 1 ? `${mine[0].label} ${unit}`.trim() : unit
            }
            ctx.textAlign = 'left'; ctx.fillText(head(kinds[0]), 4 * px, top - 30 * px)
            if (two) { ctx.textAlign = 'right'; ctx.fillText(head(kinds[1]), u.width * px - 4 * px, top - 30 * px) }
            ctx.restore(); ctx.save()
            // events: a dotted line each. Their names sit above the plot when they all fit side by side; when they would
            // run into each other (a phone, a busy drive) each shows its number, and the key under the chart names them.
            ctx.font = font(10.5)
            const shown = events.map((e, i) => ({ name: shortName(e.label), n: i + 1, x: u.valToPos(e.atMs, 'x', true) }))
              .filter((m) => m.x >= left && m.x <= left + width)
            let fits = true, lastRight = -Infinity
            for (const m of shown) {
              const w = ctx.measureText(m.name).width
              if (m.x - w / 2 < Math.max(0, lastRight + 10 * px) || m.x + w / 2 > u.width * px) { fits = false; break }
              lastRight = m.x + w / 2
            }
            for (const m of shown) {
              ctx.strokeStyle = axis; ctx.globalAlpha = 0.55; ctx.lineWidth = px; ctx.setLineDash([2 * px, 4 * px])
              ctx.beginPath(); ctx.moveTo(m.x, top); ctx.lineTo(m.x, top + h); ctx.stroke()
              ctx.setLineDash([])
              ctx.beginPath(); ctx.moveTo(m.x, top - 6 * px); ctx.lineTo(m.x, top); ctx.stroke()
              ctx.globalAlpha = 1
              if (fits) {
                ctx.fillStyle = ink; ctx.globalAlpha = 0.85; ctx.textAlign = 'center'; ctx.textBaseline = 'bottom'
                ctx.fillText(m.name, m.x, top - 8 * px)
                ctx.globalAlpha = 1
              } else {
                const s = 15 * px, y = top - 7 * px - s
                ctx.fillStyle = card; ctx.strokeStyle = axis
                ctx.beginPath(); ctx.roundRect(m.x - s / 2, y, s, s, 4 * px); ctx.fill(); ctx.stroke()
                ctx.fillStyle = ink; ctx.textAlign = 'center'; ctx.textBaseline = 'middle'
                ctx.fillText(String(m.n), m.x, y + s / 2 + 0.5 * px)
              }
            }
            setNumbered(!fits)
            ctx.restore(); ctx.save()
            // the saved limits, dashed, each over the stretch its profile was in effect; named at the right end, critical
            // above its line and warning below, so the two names never run into each other
            ctx.beginPath(); ctx.rect(left, top - 8 * px, width, h + 8 * px); ctx.clip()
            for (const l of limits) {
              const y = u.valToPos(l.value, 'y0', true)
              const x1 = Math.max(left, u.valToPos(l.fromMs, 'x', true)), x2 = Math.min(left + width, u.valToPos(l.toMs, 'x', true))
              if (x2 <= x1) continue
              const col = l.kind === 'fixed' ? axis : LIMIT_COLOR[l.kind]
              ctx.strokeStyle = col; ctx.globalAlpha = 0.9; ctx.lineWidth = px; ctx.setLineDash([6 * px, 5 * px])
              ctx.beginPath(); ctx.moveTo(x1, y); ctx.lineTo(x2, y); ctx.stroke()
              ctx.setLineDash([]); ctx.globalAlpha = 1
              ctx.font = font(10.5)
              const text = `${l.label} ${Math.round(l.value)}°`, w = ctx.measureText(text).width
              if (w + 16 * px > x2 - x1) continue
              const ty = l.kind === 'warn' ? y + 3 * px : y - 17 * px
              ctx.fillStyle = card; ctx.globalAlpha = 0.85; ctx.fillRect(x2 - w - 10 * px, ty, w + 8 * px, 14 * px); ctx.globalAlpha = 1
              ctx.fillStyle = col; ctx.textAlign = 'right'; ctx.textBaseline = 'middle'
              ctx.fillText(text, x2 - 6 * px, ty + 7.5 * px)
            }
            ctx.restore()
            if (two) return
            // names and values at the line ends, nudged apart where two lines end close together
            ctx.save()
            const scaleMax = u.scales.x.max ?? 0
            const ends = chosen.map((r, ci) => {
              const vals = values[ci]
              let i = nearestIndex(xs, scaleMax)
              while (i > 0 && (vals[i] === null || xs[i] > scaleMax)) i--
              const v = vals[i]
              return v === null || v === undefined ? null : { r, v, y: u.valToPos(v, 'y0', true) }
            }).filter((e): e is { r: ReadingDef; v: number; y: number } => e !== null).sort((a, b) => a.y - b.y)
            const gap = 16 * px
            for (let i = 1; i < ends.length; i++) if (ends[i].y - ends[i - 1].y < gap) ends[i].y = ends[i - 1].y + gap
            const over = ends.length ? ends[ends.length - 1].y - (top + h) : 0
            if (over > 0) for (const e of ends) e.y -= over
            for (const e of ends) {
              const on = e.r.key === highlight
              ctx.font = font(12, on); ctx.fillStyle = on ? e.r.color : ink; ctx.globalAlpha = on ? 1 : 0.7
              ctx.textAlign = 'left'; ctx.textBaseline = 'middle'
              ctx.fillText(endText(e.r, e.v), left + width + 8 * px, e.y)
            }
            ctx.restore()
          }],
        },
      }, [xs, ...order.map((ci) => values[ci])] as AlignedData, el)
      plot.current = u
      setDrawn(true)
    })
    const resize = typeof ResizeObserver === 'undefined' ? null
      : new ResizeObserver(() => { plot.current?.setSize({ width: Math.max(260, el.clientWidth), height }) })
    resize?.observe(el)
    return () => { gone = true; resize?.disconnect(); plot.current?.destroy(); plot.current = null; setDrawn(false) }
  }, [chosen, kinds, values, xs, lit, limits, events, units, narrow, height])

  // the range and the cursor, applied on every change (a drag redraws here, per frame)
  useEffect(() => {
    const u = plot.current
    if (!u || spanMs === null) return
    const r = range ?? { from: 0, to: spanMs }
    u.setScale('x', { min: r.from, max: r.to })
    u.setCursor({ left: cursor === null ? -10 : u.valToPos(cursor, 'x'), top: 0 }, false)
  }, [drawn, range, cursor, spanMs])
  useChartGestures(holder, plot, spanMs, range)

  const groups = [...new Set(offered.map((r) => r.group))]
  const blocked = (r: ReadingDef) => !choice.picked.includes(r.key) && !canAdd(r, chosen)
  const at = cursor === null ? null : nearestIndex(xs, cursor)
  const swatch = (r: ReadingDef) => <i className={r.key === lit?.key ? undefined : 'muted'} style={r.key === lit?.key ? { background: r.color } : undefined} />
  const numberedEvents = events.map((e, i) => ({ e, n: i + 1 })).filter(({ e }) => !range || (e.atMs >= range.from && e.atMs <= range.to))
  const unitOf = (r: ReadingDef) => kindUnit(r.kind, units)
  const kindUnits = kinds.map((k) => kindUnit(k, units)).filter(Boolean)

  return (
    <section aria-labelledby="rd-title" className="a-readings" ref={frame}>
      <h2 id="rd-title" className="a-h2">Readings over time</h2>
      {sets.length > 0 && (
        <div className="a-rd-row" role="group" aria-label="Quick sets">
          <span className="a-rd-gname" aria-hidden="true">Quick sets</span>
          {sets.map((s) => (
            <button key={s.name} type="button" className="a-btn a-rd-small" aria-pressed={setOn(s.keys)} onClick={() => choose(s.keys, s.keys[0])}>{s.name}</button>
          ))}
        </div>
      )}
      <div className="a-rd-row" role="group" aria-label="On the chart">
        <span className="a-rd-gname" aria-hidden="true">On the chart</span>
        {chosen.map((r) => (
          <span key={r.key} className="a-rd-on" data-lit={r.key === lit?.key}>
            <button type="button" aria-pressed={r.key === lit?.key} onClick={() => choose(choice.picked, r.key)}>{swatch(r)}{r.label}</button>
            <button type="button" aria-label={`Remove ${r.label}`} onClick={() => toggle(r)}>×</button>
          </span>
        ))}
        <button type="button" className="a-btn a-rd-small" aria-expanded={adding} aria-controls="rd-list" onClick={() => setAdding(!adding)}>{adding ? 'Done' : '+ Add a reading'}</button>
      </div>
      {chosen.length > 1 && <p className="a-rd-hint">Tap a name to pick that line out in colour.</p>}
      {adding && (
        <div id="rd-list" className="a-rd-panel">
          {groups.map((g) => (
            <div key={g} className="a-rd-group" role="group" aria-label={g}>
              <span className="a-rd-gname" aria-hidden="true">{g}</span>
              <div>
                {offered.filter((r) => r.group === g).map((r) => (
                  <button key={r.key} type="button" aria-pressed={choice.picked.includes(r.key)} disabled={blocked(r)} className="a-rd-chip" onClick={() => toggle(r)}>
                    {choice.picked.includes(r.key) ? '✓ ' : ''}{r.label}
                  </button>
                ))}
              </div>
            </div>
          ))}
          <p className="a-rd-hint">
            Only readings this drive recorded are listed.
            {offered.some(blocked) && ' The chart holds two kinds of reading at once (for example temperature and speed); remove one to add another kind.'}
          </p>
        </div>
      )}
      <figure className="a-chart" aria-labelledby="rd-chart-title">
        {chosen.length === 0 ? <p id="rd-chart-title" className="a-chart-none">Add a reading to chart it.</p> : (
          <>
            <figcaption id="rd-chart-title" className="a-chart-title">
              {chosen.map((r) => r.label).join(', ')}{kindUnits.length > 0 && ` (${kindUnits.join(' and ')})`}
            </figcaption>
            <div ref={holder} className="a-chart-plot" style={{ height }} aria-hidden="true" />
            <p className="a-chart-readout" aria-hidden="true">
              {at === null ? <span className="a-rd-idle">Move over the chart to read every line at one moment.</span> : (
                <>
                  <span>{clock(xs[at])}</span>
                  {chosen.map((r, ci) => <span key={r.key}>{swatch(r)} {r.label} {showValue(r.kind, values[ci][at], units)}{values[ci][at] !== null && unitOf(r) ? ` ${unitOf(r)}` : ''}</span>)}
                </>
              )}
            </p>
            {numbered && numberedEvents.length > 0 && (
              <ol className="a-rd-events" aria-label="Events in this range">
                {numberedEvents.map(({ e, n }) => (
                  <li key={n}><button type="button" onClick={() => setCursor(e.atMs)}><b>{n}</b> {e.label} <span>{clock(e.atMs)}</span></button></li>
                ))}
              </ol>
            )}
          </>
        )}
        <p className="a-baro">Time from the start of the recording. {limitsCaption(lit, trip)}</p>
        <p className="sr-only">{summary}</p>
      </figure>
      {chosen.length > 0 && (
        <div className="a-sweep-wrap">
          <table className="a-sweep a-rd-stats">
            <caption>{range ? `In this range (${clock(range.from)} – ${clock(range.to)})` : 'Over the whole drive'}</caption>
            <thead><tr><th scope="col">Reading</th><th scope="col">At the start</th><th scope="col">Lowest</th><th scope="col">Highest</th><th scope="col">At the end</th></tr></thead>
            <tbody>
              {chosen.map((r, ci) => {
                const s = rangeStats(values[ci], xs, range)
                return (
                  <tr key={r.key} data-lit={r.key === lit?.key}>
                    <th scope="row">{swatch(r)}{r.label}{unitOf(r) && <> <small>{unitOf(r)}</small></>}</th>
                    <td>{showValue(r.kind, s.first, units)}</td><td>{showValue(r.kind, s.lowest, units)}</td>
                    <td>{showValue(r.kind, s.highest, units)}</td><td>{showValue(r.kind, s.last, units)}</td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}
