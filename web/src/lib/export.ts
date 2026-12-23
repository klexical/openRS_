import { storedTripSummary } from './tripSummary'
import type { Session, TripData, TripPoint } from '../types/session'
import { readOilPtuMapping } from './oilPtuMapping'
import { pctReading, tempReading } from './readings'

/** Trigger a browser download of a Blob. */
function downloadBlob(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

// ── CSV columns for trip points ──

const CSV_HEADERS: (keyof TripPoint)[] = [
  'ts', 'lat', 'lng', 'rpm', 'boostPsi', 'boostSource', 'speedKph',
  'coolantC', 'oilTempC', 'rduTempC', 'ptuTempC', 'ambientC',
  'latG', 'longG', 'fuelPct',
  'wheelSpeedFL', 'wheelSpeedFR', 'wheelSpeedRL', 'wheelSpeedRR',
  'driveMode', 'awdTorqueL', 'awdTorqueR',
  'gear', 'throttlePct',
  'tirePressLF', 'tirePressRF', 'tirePressLR', 'tirePressRR',
  'tireTempLF', 'tireTempRF', 'tireTempLR', 'tireTempRR',
]

function escapeCsv(v: unknown): string {
  if (v == null) return ''                       // no reading / not recorded — empty, never "null" or 0 (#207)
  const s = String(v)
  if (s.includes(',') || s.includes('"') || s.includes('\n')) {
    return `"${s.replace(/"/g, '""')}"`
  }
  return s
}

export function sessionCsv({ points, summary }: TripData): string {
  const mapping = readOilPtuMapping(storedTripSummary(summary)?.oilPtuMapping) ?? 'not_recorded'
  const rows = [[...CSV_HEADERS, 'oilPtuMapping'].join(',')]
  for (const p of points) {
    const cells = CSV_HEADERS.map((k) => {
      if (k === 'oilTempC' || k === 'coolantC' || k === 'ptuTempC' || k === 'rduTempC') return escapeCsv(tempReading(p[k]))
      if (k === 'tirePressLF' || k === 'tirePressRF' || k === 'tirePressLR' || k === 'tirePressRR') return escapeCsv(pctReading(p[k]))
      if (k === 'tireTempLF' || k === 'tireTempRF' || k === 'tireTempLR' || k === 'tireTempRR') return escapeCsv(tempReading(p[k]))
      return escapeCsv(p[k])
    })
    rows.push([...cells, mapping].join(','))
  }

  return rows.join('\n')
}

// Some supported v1 backups contain only id/trip. A filename is presentation,
// not stored evidence: fall back without changing the exported session.
function sessionFilename(session: Session): string {
  const clean = (value: unknown) => typeof value === 'string' ? value.trim().replace(/[^a-zA-Z0-9_-]/g, '_') : ''
  const name = clean(session.name)
  return /[a-zA-Z0-9]/.test(name) ? name : `drive_${clean(session.id) || 'unnamed'}`
}

/** Export a session's trip data as CSV. */
export function exportSessionCsv(session: Session) {
  if (!session.trip?.points.length) return
  const blob = new Blob([sessionCsv(session.trip)], { type: 'text/csv;charset=utf-8' })
  const safeName = sessionFilename(session)
  downloadBlob(blob, `${safeName}_trip.csv`)
}

/** Export a full session as JSON. */
export function exportSessionJson(session: Session) {
  const blob = new Blob([JSON.stringify(session, null, 2)], { type: 'application/json' })
  const safeName = sessionFilename(session)
  downloadBlob(blob, `${safeName}.json`)
}
