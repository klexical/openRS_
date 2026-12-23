import { useMemo, useState, useRef, useLayoutEffect } from 'react'
import { ResponsiveContainer, LineChart, Brush } from 'recharts'
import { colors } from '../../styles/tokens'
import { indexWindow, rangeOfIndices, type TimeRange } from '../../lib/selection'

/**
 * A brush edits logical elapsed times, never the reading rows. Recharts broadcasts and
 * slices raw indices internally, so keeping the brush in its own unsynchronized chart
 * prevents partial timestamp groups from corrupting the synchronized reading plots.
 */
export function ReadingRangeBrush({ times, range, onRange, onRangeDone, formatter, right = 10 }: {
  times: number[]
  range: TimeRange | null
  onRange?: (range: TimeRange | null) => void
  onRangeDone?: () => void
  formatter?: (value: number) => string
  right?: number
}) {
  const distinct = useMemo(() => [...new Set(times)].filter(Number.isFinite).sort((a, b) => a - b), [times])
  const data = useMemo(() => distinct.map(ts => ({ ts, name: `${ts} s` })), [distinct])
  const root = useRef<HTMLDivElement>(null)
  const restoreFocus = useRef(-1)
  const [revision, setRevision] = useState(0)
  useLayoutEffect(() => {
    const container = root.current
    if (!container || restoreFocus.current < 0) return
    const index = restoreFocus.current
    restoreFocus.current = -1
    // The newly mounted Recharts editor registers its sliders after layout.
    // Restore pointer focus once they exist, unless the user has moved elsewhere.
    const restore = () => {
      const slider = container.querySelectorAll<SVGElement>('.recharts-brush [role="slider"]')[index]
      if (!slider) return false
      if (document.activeElement === document.body || container.contains(document.activeElement)) slider.focus()
      return true
    }
    if (restore()) return
    const observer = new MutationObserver(() => { if (restore()) observer.disconnect() })
    observer.observe(container, { childList: true, subtree: true })
    return () => observer.disconnect()
  }, [revision])
  const window = indexWindow(distinct, range)
  if (data.length < 2 || window == null) return null
  return (
    <div ref={root} onKeyUp={e => {
      if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && (e.target as Element).closest?.('.recharts-brush')) onRangeDone?.()
    }}>
      <ResponsiveContainer width="100%" height={27}>
        <LineChart key={revision} data={data} accessibilityLayer={false} margin={{ top: 0, bottom: 0, left: 45, right }}>
          <Brush dataKey="ts" y={0} height={20} stroke={colors.accent} fill={colors.surf}
            tickFormatter={formatter} travellerWidth={8}
            startIndex={window.startIndex} endIndex={window.endIndex}
            onChange={w => { if (w.startIndex != null && w.endIndex != null) onRange?.(rangeOfIndices(distinct, w.startIndex, w.endIndex)) }}
            onDragEnd={() => {
              // Recharts retains pointer coordinates while dragging, even when the accepted
              // range resets to whole drive or a traveller crosses the opposite endpoint.
              // Rebuild only this tiny editor after settling, using the accepted indices.
              restoreFocus.current = Array.from(root.current?.querySelectorAll('.recharts-brush [role="slider"]') ?? [])
                .indexOf(document.activeElement!)
              setRevision(value => value + 1)
              onRangeDone?.()
            }} />
        </LineChart>
      </ResponsiveContainer>
    </div>
  )
}
