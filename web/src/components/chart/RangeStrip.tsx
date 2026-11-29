// The strip of the whole drive at the top of a drive's page (#416 ticket 5): the chosen range as a window over it, and
// the one cursor. A drag across it picks a stretch, a drag inside the window moves it, a wheel or a pinch zooms, a tap
// places the cursor. By keyboard: arrows move the cursor, Shift + arrows move the range, + and − zoom, Escape returns
// to the whole drive. Every change goes through the one selection (lib/selection.ts).
import { useEffect, useLayoutEffect, useRef, useState, type KeyboardEvent } from 'react'
import { clock, type ChartSpec } from '../../lib/chartSpec'
import { commitRangeToAddress, setCursor, setRange, type TimeRange } from '../../lib/selection'
import { MIN_RANGE_MS, panBy, rangeFromStrip, zoomAt } from '../../lib/rangeGestures'
import { cssColor, loadEngine, ROLE_COLOR, type AlignedData, type UPlot } from './engine'
import { useSelection } from './useSelection'

const HEIGHT = 56
/** A press that moves less than this inside the window is a tap, not a pan. */
const TAP_PX = 4
export const STRIP_HELP = 'Arrow keys move the cursor. Shift with an arrow key moves the range. Plus and minus zoom. Escape shows the whole drive.'

export function RangeStrip({ spec, spanMs }: { spec: ChartSpec | null; spanMs: number | null }) {
  const { range, cursor } = useSelection()
  const holder = useRef<HTMLDivElement>(null)
  const plot = useRef<UPlot | null>(null)
  const sel = useRef({ range, cursor })
  useLayoutEffect(() => { sel.current = { range, cursor } }, [range, cursor])
  const [drawn, setDrawn] = useState(false)
  const series = spec?.series[0] ?? null

  useEffect(() => {
    if (!holder.current || !spec || spanMs === null) return
    let gone = false
    const el = holder.current
    loadEngine().then((UPlot) => {
      if (gone || !UPlot) return
      const tint = cssColor('--color-accent', '#0091EA')
      const u = new UPlot({
        width: Math.max(200, el.clientWidth), height: HEIGHT,
        legend: { show: false }, cursor: { show: false },
        scales: { x: { time: false, min: 0, max: spanMs } },
        axes: [{ show: false }, { show: false }],
        series: [{}, ...(series ? [{ stroke: ROLE_COLOR[series.role], width: 1, spanGaps: false }] : [])],
        hooks: {
          // the window and the cursor, drawn over the whole drive
          draw: [(p) => {
            const { range: r, cursor: c } = sel.current
            const ctx = p.ctx, top = p.bbox.top, h = p.bbox.height
            if (r) {
              const l = p.valToPos(r.from, 'x', true), w = p.valToPos(r.to, 'x', true) - l
              ctx.save(); ctx.globalAlpha = 0.28; ctx.fillStyle = tint; ctx.fillRect(l, top, w, h)
              ctx.globalAlpha = 1; ctx.strokeStyle = tint; ctx.lineWidth = 2; ctx.strokeRect(l, top + 1, w, h - 2); ctx.restore()
            }
            if (c !== null) {
              const x = p.valToPos(c, 'x', true)
              ctx.save(); ctx.strokeStyle = cssColor('--a-ink', '#E8F4FF'); ctx.lineWidth = 1.5
              ctx.beginPath(); ctx.moveTo(x, top); ctx.lineTo(x, top + h); ctx.stroke(); ctx.restore()
            }
          }],
        },
      }, (series ? [spec.xs, series.values] : [spec.xs]) as AlignedData, el)
      plot.current = u
      setDrawn(true)
    })
    const resize = typeof ResizeObserver === 'undefined' ? null
      : new ResizeObserver(() => plot.current?.setSize({ width: Math.max(200, el.clientWidth), height: HEIGHT }))
    resize?.observe(el)
    return () => { gone = true; resize?.disconnect(); plot.current?.destroy(); plot.current = null; setDrawn(false) }
  }, [spec, series, spanMs])

  // redraw the window and the cursor on every change of the selection
  useEffect(() => { plot.current?.redraw(false, false) }, [drawn, range, cursor])

  useStripGestures(holder, spanMs, sel)

  const onKey = (e: KeyboardEvent<HTMLDivElement>) => {
    if (spanMs === null) return
    const r = range ?? { from: 0, to: spanMs }
    const len = r.to - r.from
    const here = cursor ?? (r.from + r.to) / 2
    let next: TimeRange | null | undefined, nextCursor: number | null | undefined
    if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
      const dir = e.key === 'ArrowLeft' ? -1 : 1
      if (e.shiftKey) next = panBy(range, spanMs, dir * len * 0.1)
      else nextCursor = Math.min(r.to, Math.max(r.from, here + dir * Math.max(1000, len / 100)))
    } else if (e.key === '+' || e.key === '=') next = zoomAt(range, spanMs, here, 0.5)
    else if (e.key === '-' || e.key === '_') next = zoomAt(range, spanMs, here, 2)
    else if (e.key === 'Escape' || e.key === 'Home') next = null
    else return
    e.preventDefault()
    if (next !== undefined) { setRange(next); commitRangeToAddress() }
    if (nextCursor !== undefined) setCursor(nextCursor)
  }

  return (
    <div className="a-strip">
      <div ref={holder} className="a-strip-plot" style={{ height: HEIGHT }} tabIndex={0} role="group" onKeyDown={onKey}
        aria-label={`Range strip: ${rangeWords(range, spanMs)}${cursor !== null ? `, cursor at ${clock(cursor)}` : ''}`}
        aria-describedby="a-strip-help" />
      <p id="a-strip-help" className="sr-only">{STRIP_HELP}</p>
    </div>
  )
}

function rangeWords(range: TimeRange | null, spanMs: number | null): string {
  if (!range || spanMs === null) return 'whole drive'
  return `${clock(range.from)} to ${clock(range.to)} of ${clock(spanMs)}`
}

function useStripGestures(holder: React.RefObject<HTMLDivElement | null>, spanMs: number | null,
  sel: React.RefObject<{ range: TimeRange | null; cursor: number | null }>) {
  useEffect(() => {
    const el = holder.current
    if (!el || spanMs === null) return
    const momentAt = (clientX: number) => {
      const box = el.getBoundingClientRect()
      return box.width > 0 ? ((clientX - box.left) / box.width) * spanMs : 0
    }
    let mode: 'pan' | 'pick' | null = null, start = 0, lastX = 0, downX = 0
    const pointers = new Map<number, number>()
    let lastPinch: number | null = null
    const onDown = (e: PointerEvent) => {
      pointers.set(e.pointerId, e.clientX)
      el.setPointerCapture?.(e.pointerId)
      if (pointers.size > 1) { mode = null; return }
      const at = momentAt(e.clientX), r = sel.current.range
      mode = r && at >= r.from && at <= r.to ? 'pan' : 'pick'
      start = at; lastX = e.clientX; downX = e.clientX
    }
    const onMove = (e: PointerEvent) => {
      if (!pointers.has(e.pointerId)) return
      pointers.set(e.pointerId, e.clientX)
      if (pointers.size >= 2) {
        const xs = [...pointers.values()], dist = Math.abs(xs[0] - xs[1])
        if (lastPinch !== null && dist > 0) setRange(zoomAt(sel.current.range, spanMs, momentAt((xs[0] + xs[1]) / 2), lastPinch / dist))
        lastPinch = dist
        return
      }
      const at = momentAt(e.clientX)
      if (mode === 'pan') {
        const box = el.getBoundingClientRect()
        setRange(panBy(sel.current.range, spanMs, ((e.clientX - lastX) / Math.max(1, box.width)) * spanMs))
        lastX = e.clientX
      } else if (mode === 'pick') {
        const r = rangeFromStrip(start, at, spanMs)
        if (r !== 'none') setRange(r)
      }
      setCursor(at)
    }
    const onUp = (e: PointerEvent) => {
      if (!pointers.delete(e.pointerId)) return
      if (pointers.size < 2) lastPinch = null
      if (pointers.size > 0) return
      const at = momentAt(e.clientX)
      // a tap places the cursor: outside the window (a pick shorter than a range) or inside it (a pan that did not move)
      const tap = mode === 'pick' ? Math.abs(at - start) < MIN_RANGE_MS : mode === 'pan' && Math.abs(e.clientX - downX) < TAP_PX
      if (tap) setCursor(at)
      mode = null
      commitRangeToAddress()
    }
    let settle: ReturnType<typeof setTimeout> | null = null
    const onWheel = (e: WheelEvent) => {
      e.preventDefault()
      setRange(zoomAt(sel.current.range, spanMs, momentAt(e.clientX), e.deltaY > 0 ? 1.25 : 0.8))
      if (settle) clearTimeout(settle)
      settle = setTimeout(commitRangeToAddress, 250)
    }
    el.addEventListener('pointerdown', onDown)
    el.addEventListener('pointermove', onMove)
    el.addEventListener('pointerup', onUp)
    el.addEventListener('pointercancel', onUp)
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => {
      if (settle) clearTimeout(settle)
      el.removeEventListener('pointerdown', onDown)
      el.removeEventListener('pointermove', onMove)
      el.removeEventListener('pointerup', onUp)
      el.removeEventListener('pointercancel', onUp)
      el.removeEventListener('wheel', onWheel)
    }
  }, [holder, spanMs, sel])
}
