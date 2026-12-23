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
}

const series = [
  { key: 'coolantC', label: 'Coolant', color: colors.cyan },
  { key: 'oilTempC', label: 'Oil', color: colors.orange },
  { key: 'rduTempC', label: 'RDU', color: chartColors[4] },
  { key: 'ptuTempC', label: 'PTU', color: chartColors[3] },
] as const

export function TempStackChart({ points, syncId, range = null }: Props) {
  const { unitSystem, tempUnit, tirePressUnit } = useUnitFormatters()
  // Each temperature has its own baseline. Stacking would add unrelated sensor readings.
  const data = useMemo(() => {
    const rows = tempStackData(points)
    return unitChartRows(range ? rows.filter(r => r.ts! >= range.from && r.ts! <= range.to) : rows, unitSystem, tirePressUnit)
  }, [points, range, unitSystem, tirePressUnit])

  if (data.length === 0) {
    return (
      <div className="flex items-center justify-center h-[200px] text-dim text-sm font-mono">
        No temperature data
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
    <div className="rounded-lg border border-brd bg-surf2 p-3">
      <ResponsiveContainer width="100%" height={240}>
        {/* Recharts brush synchronization broadcasts indices into the original arrays.
            A selected window is already sliced, so isolate it and remount rather than applying the indices twice. */}
        <AreaChart key={range ? 'selected' : 'whole'} data={data} syncId={range ? undefined : syncId} syncMethod="value" margin={{ top: 5, right: 10, left: 0, bottom: 5 }}>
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
        </AreaChart>
      </ResponsiveContainer>
    </div>
  )
}
