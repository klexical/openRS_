import { thermalEndpoint } from '../../lib/thermalRecord'
import { tempReading } from '../../lib/readings'
import { colors } from '../../styles/tokens'
import { useUnitFormatters } from '../../lib/format'
import { convertTemp } from '../../lib/units'
import type { ThermalProgression } from '../../types/session'

/**
 * Waterfall chart showing start → peak → end temperatures for oil + coolant, in the chosen units (#498). The axis runs on
 * round values of the shown unit; a delta converts as a difference (°F = Δ°C × 1.8, no +32, the app's `displayTempDelta`).
 */
export function ThermalProgressionChart({ data }: { data: ThermalProgression }) {
  const { temp, tempUnit, unitSystem } = useUnitFormatters()
  const toUnit = (c: number) => convertTemp(c, unitSystem)

  const sensors = [
    { key: 'oil', label: 'Oil', curve: data.oil, color: colors.orange },
    { key: 'coolant', label: 'Coolant', curve: data.coolant, color: colors.cyan },
    ...(data.rdu ? [{ key: 'rdu', label: 'RDU', curve: data.rdu, color: '#E040FB' }] : []),
    ...(data.ptu ? [{ key: 'ptu', label: 'PTU', curve: data.ptu, color: '#FFCC00' }] : []),
  ].filter((s) => tempReading(s.curve.peakC) !== null).map(({ curve, ...sensor }) => ({
    ...sensor,
    start: thermalEndpoint(curve.startC, curve.peakC),
    peak: curve.peakC,
    end: thermalEndpoint(curve.endC, curve.peakC),
  }))

  if (sensors.length === 0) return null

  const allTemps = sensors.flatMap((s) => [s.start, s.peak, s.end]).filter((v) => v !== null).map(toUnit)
  const minT = Math.floor(Math.min(...allTemps) / 10) * 10
  const maxT = Math.ceil(Math.max(...allTemps) / 10) * 10
  const range = maxT - minT || 10

  const w = 400
  const h = 212
  const padL = 44
  const padR = 24
  const padT = 72
  const padB = 28
  const plotW = w - padL - padR
  const plotH = h - padT - padB

  const stageX = [0, 0.5, 1]
  const labels = ['Start', 'Peak', 'End']
  const toX = (frac: number) => padL + frac * plotW
  const toY = (c: number) => padT + plotH - ((toUnit(c) - minT) / range) * plotH

  // Y axis gridlines
  const gridCount = 4
  const gridStep = range / gridCount

  return (
    <div className="rounded-lg border border-brd bg-surf2 p-4">
      <svg viewBox={`0 0 ${w} ${h}`} className="w-full" style={{ maxHeight: 265 }}>
        {/* Separate columns keep close or identical peaks legible. Rise is measured from the start. */}
        <g fontFamily="JetBrains Mono" fontSize={12} fill={colors.dim}>
          <text x={0} y={34}>Peak</text>
          <text x={0} y={54}>Rise</text>
          {sensors.map((sensor, i) => {
            const x = padL + (i + 0.5) * (w - padL) / sensors.length
            const rise = sensor.start == null ? null : Math.round(toUnit(sensor.peak) - toUnit(sensor.start))
            return (
              <g key={sensor.key} fill={sensor.color} textAnchor="middle">
                <text x={x} y={14}>{sensor.label}</text>
                <text x={x} y={34} fontWeight="bold">{temp(sensor.peak)}</text>
                <text x={x} y={54} fontSize={12}>
                  {rise == null ? '—' : `${rise > 0 ? '+' : ''}${rise}${tempUnit}`}
                </text>
              </g>
            )
          })}
        </g>

        {/* Y gridlines */}
        {Array.from({ length: gridCount + 1 }).map((_, i) => {
          const t = minT + i * gridStep
          const y = padT + plotH - (i / gridCount) * plotH
          return (
            <g key={i}>
              <line x1={padL} y1={y} x2={w - padR} y2={y} stroke={colors.brd} strokeWidth={0.5} />
              <text x={padL - 4} y={y + 3} textAnchor="end" fill={colors.dim} fontSize={10} fontFamily="JetBrains Mono">
                {Math.round(t)}{tempUnit}
              </text>
            </g>
          )
        })}

        {/* X labels */}
        {labels.map((label, i) => (
          <text key={label} x={toX(stageX[i])} y={h - 6} textAnchor="middle" fill={colors.dim} fontSize={10} fontFamily="JetBrains Mono">
            {label}
          </text>
        ))}

        {/* Sensor lines */}
        {sensors.map((sensor) => {
          const peak = { x: toX(0.5), y: toY(sensor.peak) }
          const pts = [
            ...(sensor.start == null ? [] : [{ x: toX(0), y: toY(sensor.start) }]),
            peak,
            ...(sensor.end == null ? [] : [{ x: toX(1), y: toY(sensor.end) }]),
          ]
          const pathD = `M${pts.map((p) => `${p.x},${p.y}`).join(' L')}`

          return (
            <g key={sensor.key}>
              {/* Glow */}
              <path d={pathD} fill="none" stroke={sensor.color} strokeWidth={4} opacity={0.15} />
              {/* Line */}
              <path d={pathD} fill="none" stroke={sensor.color} strokeWidth={1.5} strokeLinejoin="round" />
              {/* Dots */}
              {pts.map((p, i) => (
                <circle key={i} cx={p.x} cy={p.y} r={3} fill={sensor.color} />
              ))}
            </g>
          )
        })}
      </svg>
    </div>
  )
}
