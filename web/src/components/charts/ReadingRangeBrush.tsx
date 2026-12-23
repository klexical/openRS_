import { useMemo } from 'react'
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
  const window = indexWindow(distinct, range)
  if (data.length < 2 || window == null) return null
  return (
    <div onKeyUp={e => {
      if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && (e.target as Element).closest?.('.recharts-brush')) onRangeDone?.()
    }}>
      <ResponsiveContainer width="100%" height={27}>
        <LineChart data={data} accessibilityLayer={false} margin={{ top: 0, bottom: 0, left: 45, right }}>
          <Brush dataKey="ts" y={0} height={20} stroke={colors.accent} fill={colors.surf}
            tickFormatter={formatter} travellerWidth={8}
            startIndex={window.startIndex} endIndex={window.endIndex}
            onChange={w => { if (w.startIndex != null && w.endIndex != null) onRange?.(rangeOfIndices(distinct, w.startIndex, w.endIndex)) }}
            onDragEnd={() => onRangeDone?.()} />
        </LineChart>
      </ResponsiveContainer>
    </div>
  )
}
