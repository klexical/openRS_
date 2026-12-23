// One chart of a drive's page, drawn from its description (#416 ticket 5). It shows the page's one range and cursor
// (lib/selection.ts) and writes them: a wheel or a pinch zooms about the moment under it, a drag pans, hovering or
// touching moves the cursor. Every chart carries a short text summary, and a missing value is a gap (lib/chartSpec.ts).
import { useEffect, useMemo, useRef, useState } from 'react'
import { chartSummary, clock, nearestIndex, readingAt, type ChartSpec } from '../../lib/chartSpec'
import { showDuty } from '../../lib/readings'
import { cssColor, loadEngine, ROLE_COLOR, type AlignedData, type UPlot } from './engine'
import { spanShortGaps } from './spanShortGaps'
import { useChartGestures } from './useChartGestures'
import { useSelection } from './useSelection'

const HEIGHT = 150

/** [none]: why the chart has no line, when it is not simply that the drive has no reading (#416 ticket 7). */
export function DriveChart({ spec, spanMs, none }: { spec: ChartSpec; spanMs: number | null; none?: string }) {
  const { range, cursor } = useSelection()
  const holder = useRef<HTMLDivElement>(null)
  const plot = useRef<UPlot | null>(null)
  const [drawn, setDrawn] = useState(false)
  const summary = useMemo(() => chartSummary(spec, range), [spec, range])
  const empty = spec.series.length === 0
  const titleId = `chart-${spec.id}-title`

  // build the plot once per description; the range and cursor are applied below without rebuilding
  useEffect(() => {
    if (empty || !holder.current) return
    let gone = false
    const el = holder.current
    loadEngine().then((UPlot) => {
      if (gone || !UPlot) return
      const axis = cssColor('--a-mid', '#7A9AB8'), grid = cssColor('--a-brd2', '#162030')
      const u = new UPlot({
        width: Math.max(200, el.clientWidth), height: HEIGHT,
        legend: { show: false },
        scales: { x: { time: false } },
        // the cursor is the page's: uPlot's own pointer handling is off, it is placed from the selection
        cursor: { y: false, drag: { x: false, y: false }, points: { show: true },
          bind: { mousedown: () => null, mouseup: () => null, click: () => null, dblclick: () => null, mousemove: () => null, mouseleave: () => null, mouseenter: () => null } },
        axes: [
          { stroke: axis, grid: { stroke: grid, width: 1 }, ticks: { stroke: grid }, values: (_u, vals) => vals.map((v) => clock(v)) },
          { stroke: axis, grid: { stroke: grid, width: 1 }, ticks: { stroke: grid }, size: 48 },
        ],
        series: [{}, ...spec.series.map((s) => ({ label: s.label, stroke: ROLE_COLOR[s.role], width: 1.5, spanGaps: false,
          ...(s.spanGapsMs !== undefined ? { gaps: spanShortGaps(UPlot.pxRatio, s.spanGapsMs) } : {}) }))],
      }, [spec.xs, ...spec.series.map((s) => s.values)] as AlignedData, el)
      plot.current = u
      setDrawn(true)
    })
    const resize = typeof ResizeObserver === 'undefined' ? null
      : new ResizeObserver(() => { plot.current?.setSize({ width: Math.max(200, el.clientWidth), height: HEIGHT }) })
    resize?.observe(el)
    return () => { gone = true; resize?.disconnect(); plot.current?.destroy(); plot.current = null; setDrawn(false) }
  }, [spec, empty])

  // the range and the cursor, applied on every change (a drag redraws here, per frame)
  useEffect(() => {
    const u = plot.current
    if (!u || spanMs === null) return
    const r = range ?? { from: 0, to: spanMs }
    u.setScale('x', { min: r.from, max: r.to })
    u.setCursor({ left: cursor === null ? -10 : u.valToPos(cursor, 'x'), top: 0 }, false)
  }, [drawn, range, cursor, spanMs])

  useChartGestures(holder, plot, spanMs, range)

  return (
    <figure className="a-chart" aria-labelledby={titleId}>
      <figcaption id={titleId} className="a-chart-title">{spec.title} ({spec.unit})</figcaption>
      {empty ? (
        // the card stays in place and says why (#389 story 27)
        <p className="a-chart-none">{none ?? 'No reading in this drive.'}</p>
      ) : (
        <>
          <div ref={holder} className="a-chart-plot" style={{ height: HEIGHT }} aria-hidden="true" />
          <Readout spec={spec} cursor={cursor} />
        </>
      )}
      <p className="sr-only">{summary}</p>
    </figure>
  )
}

/** The values at the cursor, by name and unit: a meaning is never carried by colour alone. */
function Readout({ spec, cursor }: { spec: ChartSpec; cursor: number | null }) {
  if (cursor === null) return <p className="a-chart-readout" aria-hidden="true">&nbsp;</p>
  const i = nearestIndex(spec.xs, cursor)
  return (
    <p className="a-chart-readout" aria-hidden="true">
      <span>{clock(spec.xs[i])}</span>
      {spec.series.map((s) => {
        const v = readingAt(s, spec.xs, i)
        return <span key={s.key}><i style={{ background: ROLE_COLOR[s.role] }} /> {s.label} {v === null ? '—' : s.role === 'wgdc' ? showDuty(v) : v.toFixed(spec.decimals)}</span>
      })}
    </p>
  )
}
