// One chart of a drive's page, drawn from its description (#416 ticket 5). It shows the page's one range and cursor
// (lib/selection.ts) and writes them: a wheel or a pinch zooms about the moment under it, a drag pans, hovering or
// touching moves the cursor. Every chart carries a short text summary, and a missing value is a gap (lib/chartSpec.ts).
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { chartSummary, clock, nearestIndex, readingAt, type ChartSpec } from '../../lib/chartSpec'
import { commitRangeToAddress, setCursor, setRange } from '../../lib/selection'
import { panBy, zoomAt } from '../../lib/rangeGestures'
import { cssColor, loadEngine, ROLE_COLOR, type AlignedData, type UPlot } from './engine'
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

/**
 * A polled series' gap refiner (lib/chartSpec.ts, spanGapsMs): uPlot hands each run of no reading as canvas pixels from
 * the reading before it to the reading after it; a run that spans no more than [ms] of drive time is drawn across.
 */
function spanShortGaps(pxRatio: number, ms: number) {
  return (u: UPlot, _s: number, _i0: number, _i1: number, gaps: [number, number][]) => gaps.filter(([from, to]) => {
    const at = (px: number) => u.posToVal((px - u.bbox.left) / pxRatio, 'x')
    return at(to) - at(from) > ms
  })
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
        return <span key={s.key}><i style={{ background: ROLE_COLOR[s.role] }} /> {s.label} {v === null ? '—' : v.toFixed(spec.decimals)}</span>
      })}
    </p>
  )
}

/**
 * Wheel and pinch zoom about the moment under them, a one-finger or mouse drag pans, a hover or touch moves the cursor.
 * The range is written to the address once a gesture settles (lib/selection.ts, commitRangeToAddress).
 */
function useChartGestures(holder: React.RefObject<HTMLDivElement | null>, plot: React.RefObject<UPlot | null>,
  spanMs: number | null, range: { from: number; to: number } | null) {
  const latest = useRef({ spanMs, range })
  useLayoutEffect(() => { latest.current = { spanMs, range } }, [spanMs, range])
  useEffect(() => {
    const el = holder.current
    if (!el) return
    const momentAt = (clientX: number) => {
      const u = plot.current
      if (!u) return null
      const left = clientX - u.over.getBoundingClientRect().left
      return u.posToVal(left, 'x')
    }
    const msPerPx = () => {
      const u = plot.current, { range: r, spanMs: s } = latest.current
      if (!u || s === null) return 0
      const len = r ? r.to - r.from : s
      return len / Math.max(1, u.over.clientWidth)
    }
    let settle: ReturnType<typeof setTimeout> | null = null
    const settleSoon = () => { if (settle) clearTimeout(settle); settle = setTimeout(commitRangeToAddress, 250) }

    const onWheel = (e: WheelEvent) => {
      const at = momentAt(e.clientX)
      if (at === null) return
      e.preventDefault()
      setRange(zoomAt(latest.current.range, latest.current.spanMs, at, e.deltaY > 0 ? 1.25 : 0.8))
      settleSoon()
    }
    const pointers = new Map<number, number>()
    let lastPinch: number | null = null
    const onDown = (e: PointerEvent) => { pointers.set(e.pointerId, e.clientX); el.setPointerCapture?.(e.pointerId); setCursor(momentAt(e.clientX)) }
    const onMove = (e: PointerEvent) => {
      const prev = pointers.get(e.pointerId)
      if (prev === undefined) { setCursor(momentAt(e.clientX)); return }   // hover: the cursor follows
      pointers.set(e.pointerId, e.clientX)
      if (pointers.size >= 2) {                                             // pinch: zoom about the middle
        const xs = [...pointers.values()]
        const dist = Math.abs(xs[0] - xs[1]), mid = (xs[0] + xs[1]) / 2
        if (lastPinch !== null && dist > 0) {
          const at = momentAt(mid)
          if (at !== null) setRange(zoomAt(latest.current.range, latest.current.spanMs, at, lastPinch / dist))
        }
        lastPinch = dist
        return
      }
      const dx = e.clientX - prev                                           // drag: pan, the cursor rides along
      if (dx !== 0) setRange(panBy(latest.current.range, latest.current.spanMs, -dx * msPerPx()))
      setCursor(momentAt(e.clientX))
    }
    const onUp = (e: PointerEvent) => {
      if (!pointers.delete(e.pointerId)) return
      if (pointers.size < 2) lastPinch = null
      if (pointers.size === 0) commitRangeToAddress()
    }
    el.addEventListener('wheel', onWheel, { passive: false })
    el.addEventListener('pointerdown', onDown)
    el.addEventListener('pointermove', onMove)
    el.addEventListener('pointerup', onUp)
    el.addEventListener('pointercancel', onUp)
    return () => {
      if (settle) clearTimeout(settle)
      el.removeEventListener('wheel', onWheel)
      el.removeEventListener('pointerdown', onDown)
      el.removeEventListener('pointermove', onMove)
      el.removeEventListener('pointerup', onUp)
      el.removeEventListener('pointercancel', onUp)
    }
  }, [holder, plot])
}
