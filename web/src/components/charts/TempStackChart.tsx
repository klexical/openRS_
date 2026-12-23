import { readingTooltip, repeatedReadingRows } from './readingTooltip'
import { isolatedTemperatureDot } from './isolatedTemperatureDot'
import { useMemo } from 'react'
import {
  ResponsiveContainer, AreaChart, Area, XAxis, YAxis, Tooltip,
  CartesianGrid, Legend, Brush,
} from 'recharts'
import { colors, chartColors } from '../../styles/tokens'
import type { TripPoint } from '../../types/session'
import { useUnitFormatters } from '../../lib/format'
import { unitChartRows } from '../../lib/units'
import { indexWindow, rangeOfIndices, type TimeRange } from '../../lib/selection'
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
  // Every synchronized brush indexes the original rows. Use the same controlled brush on long drives;
  // short drives have no brush and every chart consistently filters by elapsed time.
  const rows = useMemo(() => unitChartRows(tempStackData(points), unitSystem, tirePressUnit), [points, unitSystem, tirePressUnit])
  const xs = useMemo(() => rows.map(r => Number(r.ts)), [rows])
  const brushed = rows.length > 100 && (syncId !== undefined || onRange !== undefined)
  const brushWindow = brushed ? indexWindow(xs, range) : null
  const selected = useMemo(() => range ? rows.filter(r => r.ts! >= range.from && r.ts! <= range.to) : rows, [range, rows])
  const data = brushed ? rows : selected
  const repeated = useMemo(() => repeatedReadingRows(data, 'ts'), [data])

  if (selected.length === 0) {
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

  return (
    <div className="rounded-lg border border-brd bg-surf2 p-3" onKeyUp={brushed ? (e) => {
      if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && (e.target as Element).closest?.('.recharts-brush')) onRangeDone?.()
    } : undefined}>
      <ResponsiveContainer width="100%" height={240 + (brushed ? 30 : 0)}>
        <AreaChart data={data} syncId={syncId} syncMethod="value" margin={{ top: 5, right: 10, left: 0, bottom: brushed ? 0 : 5 }}>
          <CartesianGrid strokeDasharray="3 3" stroke={colors.brd} />
          <XAxis
            dataKey="ts"
            type="number"
            domain={['dataMin', 'dataMax']}
            tick={{ fill: colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={fmtTime}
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
            labelFormatter={(label) => fmtTime(Number(label))}
            formatter={(value) => [`${Math.round(Number(value))}${tempUnit}`]}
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
          {brushed && <Brush dataKey="ts" height={20} stroke={colors.accent} fill={colors.surf}
            tickFormatter={fmtTime} travellerWidth={8}
            startIndex={brushWindow?.startIndex} endIndex={brushWindow?.endIndex}
            onChange={w => { if (w.startIndex != null && w.endIndex != null) onRange?.(rangeOfIndices(xs, w.startIndex, w.endIndex)) }}
            onDragEnd={() => onRangeDone?.()} />}
        </AreaChart>
      </ResponsiveContainer>
    </div>
  )
}
