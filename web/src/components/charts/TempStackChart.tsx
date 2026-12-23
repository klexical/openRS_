import { readingAxis, sampleLabel } from './readingAxis'
import { ReadingRangeBrush } from './ReadingRangeBrush'
import { readingTooltip, repeatedReadingRows } from './readingTooltip'
import { isolatedTemperatureDot } from './isolatedTemperatureDot'
import { useMemo } from 'react'
import {
  ResponsiveContainer, AreaChart, Area, XAxis, YAxis, Tooltip,
  CartesianGrid, Legend,
} from 'recharts'
import { colors, chartColors } from '../../styles/tokens'
import type { TripPoint } from '../../types/session'
import { useUnitFormatters } from '../../lib/format'
import { unitChartRows } from '../../lib/units'
import type { TimeRange } from '../../lib/selection'
import { tempStackData } from '../../lib/readings'

interface Props {
  points: TripPoint[]
  syncId?: string
  /** Selected window in seconds from the original drive start. */
  range?: TimeRange | null
  onRange?: (range: TimeRange | null) => void
  onRangeDone?: () => void
}

const series = [
  { key: 'coolantC', label: 'Coolant', color: colors.cyan },
  { key: 'oilTempC', label: 'Oil', color: colors.orange },
  { key: 'rduTempC', label: 'RDU', color: chartColors[4] },
  { key: 'ptuTempC', label: 'PTU', color: chartColors[3] },
] as const

export function TempStackChart({ points, syncId, range = null, onRange, onRangeDone }: Props) {
  const { unitSystem, tempUnit, tirePressUnit } = useUnitFormatters()
  const rows = useMemo(() => unitChartRows(tempStackData(points), unitSystem, tirePressUnit), [points, unitSystem, tirePressUnit])
  const axis = useMemo(() => readingAxis(rows, 'ts'), [rows])
  const xs = useMemo(() => rows.map(r => Number(r.ts)), [rows])
  const selectedRange = axis.sampleOrder ? null : range
  const brushed = !axis.sampleOrder && rows.length > 100 && (syncId !== undefined || onRange !== undefined)
  const data = useMemo(() => selectedRange ? axis.rows.filter((_, i) => xs[i] >= selectedRange.from && xs[i] <= selectedRange.to) : axis.rows,
    [axis, selectedRange, xs])
  const repeated = useMemo(() => repeatedReadingRows(data, axis.xKey), [data, axis.xKey])

  if (data.length === 0) {
    return (
      <div className="flex items-center justify-center h-[200px] text-dim text-sm font-mono">
        No temperature data in this range
      </div>
    )
  }

  const fmtTime = (sec: number) => {
    const total = Math.round(sec)
    const m = Math.floor(total / 60)
    const s = total % 60
    return `${m}:${s.toString().padStart(2, '0')}`
  }

  const timeFormatter = axis.sampleOrder ? sampleLabel : fmtTime
  return (
    <div className="rounded-lg border border-brd bg-surf2 p-3">
      {axis.sampleOrder && <p className="text-xs font-mono text-dim">Sample order (elapsed time unavailable)</p>}
      <ResponsiveContainer width="100%" height={240}>
        <AreaChart data={data} syncId={syncId} syncMethod="value" margin={{ top: 5, right: 10, left: 0, bottom: 5 }}>
          <CartesianGrid strokeDasharray="3 3" stroke={colors.brd} />
          <XAxis
            dataKey={axis.xKey}
            type="number"
            allowDecimals={!axis.sampleOrder}
            domain={['dataMin', 'dataMax']}
            tick={{ fill: colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={timeFormatter}
            minTickGap={32}
            stroke={colors.brd}
          />
          <YAxis
            tick={{ fill: colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={(v) => `${v}°`}
            stroke={colors.brd}
            width={45}
          />
          <Tooltip
            filterNull={false}
            content={props => readingTooltip(props, repeated, v => `${Math.round(v)}${tempUnit}`)}
            contentStyle={{
              backgroundColor: colors.surf,
              border: `1px solid ${colors.brd}`,
              borderRadius: 6,
              fontSize: 11,
              fontFamily: 'JetBrains Mono, monospace',
              color: colors.frost,
            }}
            labelFormatter={(label) => timeFormatter(Number(label))}
            formatter={(value) => `${Math.round(Number(value))}${tempUnit}`}
          />
          <Legend
            verticalAlign="top"
            height={24}
            iconType="rect"
            wrapperStyle={{ fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
          />
          {series.map((s) => (
            <Area
              key={s.key}
              type="monotone"
              dataKey={s.key}
              name={s.label}
              stroke={s.color}
              fill={s.color}
              fillOpacity={0.15}
              strokeWidth={1.5}
              dot={isolatedTemperatureDot}
              isAnimationActive={false}
            />
          ))}
        </AreaChart>
      </ResponsiveContainer>
      {brushed && <ReadingRangeBrush times={xs} range={selectedRange} onRange={onRange} onRangeDone={onRangeDone}
        formatter={fmtTime} />}
    </div>
  )
}
