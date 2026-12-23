import { colors } from '../../styles/tokens'
import { pctReading, tempReading, type TpmsReadings } from '../../lib/readings'
import { convertTirePress, fmtTemp, tirePressValue, type TirePressUnit, type UnitSystem } from '../../lib/units'

interface Props {
  data: TpmsReadings
  unitSystem: UnitSystem
  tirePressUnit: TirePressUnit
}

/** The drive does not record the full warning settings. Show readings without guessing alert bands. */
export function TpmsSummaryCard({ data, unitSystem, tirePressUnit }: Props) {
  const tires = [
    { label: 'LF', press: data.pressLF, temp: data.tempLF, col: 0, row: 0 },
    { label: 'RF', press: data.pressRF, temp: data.tempRF, col: 1, row: 0 },
    { label: 'LR', press: data.pressLR, temp: data.tempLR, col: 0, row: 1 },
    { label: 'RR', press: data.pressRR, temp: data.tempRR, col: 1, row: 1 },
  ].map((t) => ({ ...t, press: pctReading(t.press), temp: tempReading(t.temp) }))
  if (tires.every((t) => t.press == null && t.temp == null)) return null

  return (
    <div className="rounded-lg border border-brd bg-surf2 p-4">
      <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 12, maxWidth: 280 }}>
        {tires.map((t) => (
          <div
            key={t.label}
            style={{
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: 2,
              padding: '8px 12px',
              borderRadius: 8,
              background: colors.surf3,
              border: `1px solid ${colors.brd}`,
            }}
          >
            <span style={{
              fontSize: 11,
              fontFamily: 'JetBrains Mono, monospace',
              color: colors.mid,
              textTransform: 'uppercase',
              letterSpacing: '0.1em',
            }}>
              {t.label}
            </span>
            {/* A corner that never reported shows "—", not a 0 PSI reading */}
            <span style={{
              fontSize: 16,
              fontFamily: "'Sapphire Display', sans-serif",
              fontWeight: 700,
              color: t.press != null ? colors.frost : colors.mid,
            }}>
              {t.press != null ? tirePressValue(convertTirePress(t.press, tirePressUnit), tirePressUnit) : '—'}
            </span>
            <span style={{ fontSize: 11, fontFamily: 'JetBrains Mono, monospace', color: colors.mid }}>{tirePressUnit}</span>
            <span style={{
              fontSize: 12,
              fontFamily: 'JetBrains Mono, monospace',
              color: t.temp != null ? colors.frost : colors.mid,
            }}>
              {t.temp != null ? fmtTemp(t.temp, unitSystem) : '—'}
            </span>
          </div>
        ))}
      </div>
      <p className="mt-3 text-xs text-mid">Last recorded values for each wheel. Readings may come from different times.</p>
    </div>
  )
}
