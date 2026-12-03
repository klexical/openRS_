// A chart's gestures on the page's one range and cursor (#416 ticket 5), shared by DriveChart and ReadingsChart (#806).
import { useEffect, useLayoutEffect, useRef } from 'react'
import { commitRangeToAddress, setCursor, setRange } from '../../lib/selection'
import { panBy, zoomAt } from '../../lib/rangeGestures'
import type { UPlot } from './engine'

/**
 * Wheel and pinch zoom about the moment under them, a one-finger or mouse drag pans, a hover or touch moves the cursor.
 * The range is written to the address once a gesture settles (lib/selection.ts, commitRangeToAddress).
 */
export function useChartGestures(holder: React.RefObject<HTMLDivElement | null>, plot: React.RefObject<UPlot | null>,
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
