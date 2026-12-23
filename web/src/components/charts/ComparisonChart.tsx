import { readingTooltip, repeatedReadingRows } from './readingTooltip'
import { isolatedTemperatureDot } from './isolatedTemperatureDot'
import { useMemo, useState, useCallback } from 'react'
import {
  ResponsiveContainer, LineChart, Line, XAxis, YAxis, Tooltip, CartesianGrid, Legend,
} from 'recharts'
import { colors, chartColors } from '../../styles/tokens'
import type { Session } from '../../types/session'
import { convertTemp, type UnitSystem } from '../../lib/units'
import { normalizePoints, overlayTimes, resampleNormalized, sessionShortName } from '../../lib/compare'

/** Resample resolution for the overlay (0..100 % of each session). */
const BINS = 200

/** Colors assigned to each session in the overlay. */
const SESSION_COLORS = [chartColors[0], chartColors[1], chartColors[2], chartColors[4]]

interface ComparisonChartProps {
  sessions: Session[]
  dataKey: 'rpm' | 'boostPsi' | 'speedKph' | 'coolantC' | 'oilTempC' | 'latG' | 'longG' | 'throttlePct' | 'brakePressure' | 'steeringAngle'
  label: string
  yFormatter?: (v: number) => string
  unitSystem?: UnitSystem
  height?: number
}

export function ComparisonChart({ sessions, dataKey, label, yFormatter, unitSystem = 'metric', height = 200 }: ComparisonChartProps) {
  const [hidden, setHidden] = useState<Set<string>>(new Set())

  const handleLegendClick = useCallback((key: string) => {
    setHidden((prev) => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  }, [])

  const temperature = dataKey === 'oilTempC' || dataKey === 'coolantC' ? dataKey : undefined
  const { times, resampled } = useMemo(() => {
    const series = sessions.map((s) => normalizePoints(s.trip?.points ?? []))
    const times = overlayTimes(series, BINS, temperature)
    return { times, resampled: series.map((pts) => resampleNormalized(pts, times, temperature)) }
  }, [sessions, temperature])

  // Build merged data: each row has { t, s0, s1, ... } for dataKey; a missing reading stays null → a gap
  const { chartData, seriesInfo } = useMemo(() => {
    const rows: Record<string, number | null>[] = []
    for (let i = 0; i < times.length; i++) {
      const row: Record<string, number | null> = { t: times[i] * 100 } // 0..100%
      resampled.forEach((pts, si) => {
        if (pts[i]) {
          const value = pts[i][dataKey]
          row[`s${si}`] = value != null && (dataKey === 'oilTempC' || dataKey === 'coolantC')
            ? convertTemp(value, unitSystem) : value
        }
      })
      rows.push(row)
    }

    const info = sessions.map((s, i) => ({
      key: `s${i}`,
      label: sessionShortName(s),
      color: SESSION_COLORS[i % SESSION_COLORS.length],
    }))

    return { chartData: rows, seriesInfo: info }
  }, [times, resampled, sessions, dataKey, unitSystem])

  const repeated = useMemo(() => repeatedReadingRows(chartData, 't'), [chartData])
  if (chartData.length === 0) return null

  return (
    <div className="rounded-lg border border-brd bg-surf2 p-3">
      <div className="text-[10px] font-mono uppercase tracking-widest text-dim mb-2">{label}</div>
      <ResponsiveContainer width="100%" height={height}>
        <LineChart data={chartData} margin={{ top: 5, right: 10, left: 0, bottom: 5 }}>
          <CartesianGrid strokeDasharray="3 3" stroke={colors.brd} />
          <XAxis
            dataKey="t"
            type="number"
            domain={[0, 100]}
            tick={{ fill: colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={(v) => `${Math.round(v)}%`}
            stroke={colors.brd}
          />
          <YAxis
            tick={{ fill: colors.dim, fontSize: 10, fontFamily: 'JetBrains Mono, monospace' }}
            tickFormatter={yFormatter}
            stroke={colors.brd}
            width={45}
          />
          <Tooltip
            filterNull={false}
            content={props => readingTooltip(props, repeated)}
            contentStyle={{
              backgroundColor: colors.surf,
              border: `1px solid ${colors.brd}`,
              borderRadius: 6,
              fontSize: 11,
              fontFamily: 'JetBrains Mono, monospace',
              color: colors.frost,
            }}
            labelFormatter={(v) => `${Math.round(Number(v))}% through session`}
          />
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
          {seriesInfo.map((s) => (
            <Line
              key={s.key}
              type="monotone"
              dataKey={s.key}
              name={s.label}
              stroke={s.color}
              strokeWidth={1.5}
              dot={temperature ? isolatedTemperatureDot : false}
              isAnimationActive={false}
              hide={hidden.has(s.key)}
            />
          ))}
        </LineChart>
      </ResponsiveContainer>
    </div>
  )
}
