import { readingAxis, sampleLabel } from './readingAxis'
import { ReadingRangeBrush } from './ReadingRangeBrush'
import { readingTooltip, repeatedReadingRows } from './readingTooltip'
import { isolatedTemperatureDot } from './isolatedTemperatureDot'
import { useState, useCallback, useMemo } from 'react'
import {
  ResponsiveContainer, LineChart, Line, XAxis, YAxis, Tooltip, CartesianGrid,
  ReferenceLine, Legend,
} from 'recharts'
import { colors } from '../../styles/tokens'
import type { PeakEvent } from '../../types/session'
import type { TimeRange } from '../../lib/selection'

const temperatureKeys = new Set(['coolantC', 'oilTempC', 'ptuTempC', 'rduTempC'])
const tyreKeys = new Set([
  'tireTempLF', 'tireTempRF', 'tireTempLR', 'tireTempRR',
  'tirePressLF', 'tirePressRF', 'tirePressLR', 'tirePressRR',
])

interface Series {
  key: string
  label: string
  color: string
}

interface TimeSeriesChartProps {
  /** null = no reading at that sample — drawn as a gap in the line, never a dip to 0 */
  data: Record<string, number | null>[]
  series: Series[]
  height?: number
  xKey?: string
  xFormatter?: (value: number) => string
  yFormatter?: (value: number) => string
  valueFormatter?: (value: number) => string
  syncId?: string
  peakEvents?: PeakEvent[]
  /** Map peak event type → data key to show reference line only on relevant chart */
  peakFilter?: string
  /** Peak line label (default: the value); pressure charts name the source and use the unit's decimals */
  peakLabel?: (peak: PeakEvent) => string
  /**
   * The page's one time range (#416 ticket 2), in [xKey]'s units; null = the whole drive. A chart with a brush shows it as
   * the brush's window; every reading plot uses all rows within the inclusive elapsed range.
   */
  range?: TimeRange | null
  /**
   * Given, a chart of more than 100 rows has a brush, and the brush is a writer of the page's selection: each move sets
   * the range ([onRange]), and the drag's end ([onRangeDone]) lets the page write its address once. Not given: no brush,
   * so the chart holds no range of its own (#416 ticket 2: nothing else on the page holds a range).
   */
  onRange?: (range: TimeRange | null) => void
  onRangeDone?: () => void
}

export function TimeSeriesChart({
  data,
  series,
  height = 200,
  xKey = 'ts',
  xFormatter,
  yFormatter,
  valueFormatter,
  syncId,
  peakEvents,
  peakFilter,
  peakLabel,
  range = null,
  onRange,
  onRangeDone,
}: TimeSeriesChartProps) {
  // Track hidden series for legend toggle
  const [hidden, setHidden] = useState<Set<string>>(new Set())

  const handleLegendClick = useCallback((dataKey: string) => {
    setHidden((prev) => {
      const next = new Set(prev)
      if (next.has(dataKey)) next.delete(dataKey)
      else next.add(dataKey)
      return next
    })
  }, [])

  const axis = useMemo(() => readingAxis(data, xKey), [data, xKey])
  const xs = useMemo(() => data.map(r => Number(r[xKey])), [data, xKey])
  const selectedRange = axis.sampleOrder ? null : range
  const rows = useMemo(() => selectedRange ? axis.rows.filter((_, i) => xs[i] >= selectedRange.from && xs[i] <= selectedRange.to) : axis.rows,
    [axis, selectedRange, xs])
  const repeated = useMemo(() => repeatedReadingRows(rows, axis.xKey), [rows, axis.xKey])
  const timeFormatter = axis.sampleOrder ? sampleLabel : xFormatter
  const brushed = !axis.sampleOrder && onRange !== undefined && data.length > 100

  if (rows.length === 0) {
    return (
      <div className="flex items-center justify-center h-[200px] text-dim text-sm font-mono">
        {range ? 'No data in this range' : 'No data'}
      </div>
    )
  }

  // Filter peaks to only those relevant to this chart
  const relevantPeaks = peakEvents?.filter((p) => !peakFilter || p.type === peakFilter) ?? []

  const showLegend = series.length > 1
  const tyreChart = series.some((s) => tyreKeys.has(s.key))

  return (
    <div className="rounded-lg border border-brd bg-surf2 p-3">
      {axis.sampleOrder && <p className="text-xs font-mono text-dim">Sample order (elapsed time unavailable)</p>}
      <ResponsiveContainer width="100%" height={height}>
        <LineChart
          data={rows}
          syncId={syncId}
          syncMethod="value"
          margin={{ top: 5, right: tyreChart ? 24 : 10, left: 0, bottom: 5 }}
        >
          <CartesianGrid strokeDasharray="3 3" stroke={colors.brd} />
          <XAxis
            dataKey={axis.xKey}
            type="number"
            allowDecimals={!axis.sampleOrder}
            domain={['dataMin', 'dataMax']}
            minTickGap={tyreChart ? 18 : undefined}
            tick={{ fill: tyreChart ? colors.mid : colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={timeFormatter}
            stroke={colors.brd}
          />
          <YAxis
            tick={{ fill: tyreChart ? colors.mid : colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={yFormatter}
            stroke={colors.brd}
            width={45}
          />
          <Tooltip
            filterNull={false}
            content={props => readingTooltip(props, repeated, valueFormatter)}
            contentStyle={{
              backgroundColor: colors.surf,
              border: `1px solid ${colors.brd}`,
              borderRadius: 6,
              fontSize: 11,
              fontFamily: 'JetBrains Mono, monospace',
              color: colors.frost,
            }}
            formatter={valueFormatter ? (v) => valueFormatter(Number(v)) : undefined}
            labelFormatter={timeFormatter ? (label) => timeFormatter(Number(label)) : undefined}
          />

          {/* Peak event reference lines */}
          {relevantPeaks.map((peak, i) => (
            <ReferenceLine
              key={`peak-${i}`}
              y={peak.value}
              stroke={colors.warn}
              strokeDasharray="4 4"
              strokeWidth={1}
              label={{
                value: peakLabel ? peakLabel(peak) : `▲ ${peak.value.toFixed(peak.type === 'rpm' || peak.type === 'speed' ? 0 : 1)}`,
                position: 'right',
                fill: colors.warn,
                fontSize: 9,
                fontFamily: 'JetBrains Mono, monospace',
              }}
            />
          ))}

          {series.map((s) => (
            <Line
              key={s.key}
              type="monotone"
              dataKey={s.key}
              name={s.label}
              stroke={s.color}
              strokeWidth={1.5}
              dot={temperatureKeys.has(s.key) || tyreKeys.has(s.key) ? isolatedTemperatureDot : false}
              isAnimationActive={false}
              hide={hidden.has(s.key)}
            />
          ))}

          {showLegend && (
            <Legend
              verticalAlign="top"
              height={24}
              iconType="line"
              wrapperStyle={{ fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
              onClick={(e) => {
                if (e && typeof e.dataKey === 'string') handleLegendClick(e.dataKey)
              }}
              formatter={(value, entry) => (
                <span style={{
                  color: hidden.has(entry.dataKey as string) ? colors.dim : colors.frost,
                  cursor: 'pointer',
                  textDecoration: hidden.has(entry.dataKey as string) ? 'line-through' : 'none',
                }}>
                  {value}
                </span>
              )}
            />
          )}

        </LineChart>
      </ResponsiveContainer>
      {brushed && <ReadingRangeBrush times={xs} range={selectedRange} onRange={onRange} onRangeDone={onRangeDone}
        formatter={xFormatter} right={tyreChart ? 24 : 10} />}
    </div>
  )
}
