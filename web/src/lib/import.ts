import JSZip from 'jszip'
import type {
  Session, SessionMeta, TripData, TripPoint, TripSummary, PeakEvent, KnockEvent,
  DiagnosticData, DtcEntry, CanFrame, FpsSample, SessionEvent, DecodeEntry, ProbeResult,
  DriveProfile, Bookmark, ThermalProgression, ModeTimelineEntry, NrcSuppression,
  FreezeFrameEntry,
} from '../types/session'
import { measuredBaro, parseBoostSource, type BoostSource } from './boost'
import { parseExportSchemaVersion } from './exportSchema'
import { haversine, recordedDistanceKm } from './distance'
import { parseDidInventory } from './didInventory'
import { parseThermalRecord } from './thermalRecord'
import { dutyReading, fuelReading, pctReading, tempReading } from './readings'
import { pointProgression, readOilPtuMapping } from './oilPtuMapping'

/** Thrown when an imported ZIP cannot be parsed — named with its file by the import action (lib/importFiles.ts). */
export class ImportError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'ImportError'
  }
}

/** Manifest schema for typed file identification in exported ZIPs. */
interface ManifestEntry {
  name: string
  type: string
}

interface ExportManifest {
  /** The manifest's own format, always 1; the export's contract is `exportSchemaVersion` (lib/exportSchema.ts). */
  version: number
  app: string
  appVersion: string
  appBuild?: number
  exportedAt: number
  files: ManifestEntry[]
  /** A GARAGE export that holds a drive: `recording` (the session's own drive) or `saved` (the latest saved one). */
  drive?: string
}

/**
 * True for a drive telemetry CSV (`drive_*.csv` / legacy `trip_*.csv`). Excludes the
 * companion CSVs the app writes beside it — RaceChrono / TrackAddict exports and the
 * knock-event table (`drive_knock_*.csv`, `drive_<id>_<ts>_knock.csv`), which would
 * otherwise import as phantom sessions (#183).
 */
export function isDriveCsvName(name: string): boolean {
  return (name.startsWith('trip_') || name.startsWith('drive_')) && name.endsWith('.csv') &&
    !name.includes('racechrono') && !name.includes('trackaddict') && !name.includes('knock')
}

/**
 * Manifest entry for a drive CSV. Also checks the name: openRS_ v2.2.7-rc.4 manifests
 * tag the knock CSV as `drive_csv`, so the type alone can't be trusted.
 */
export function isDriveCsvEntry(e: { name: string; type: string }): boolean {
  return e.type === 'drive_csv' && isDriveCsvName(e.name)
}

/** manifest.json's root if it's a JSON object; null when absent or unreadable. */
async function readManifestObject(zip: JSZip): Promise<Record<string, unknown> | null> {
  const f = zip.files['manifest.json']
  if (!f) return null
  try {
    const m: unknown = JSON.parse(await f.async('string'))
    return m && typeof m === 'object' && !Array.isArray(m) ? (m as Record<string, unknown>) : null
  } catch {
    return null
  }
}

const isManifestEntry = (e: unknown): boolean =>
  !!e && typeof (e as ManifestEntry).name === 'string' && typeof (e as ManifestEntry).type === 'string'

/**
 * Read manifest.json from ZIP if present. One without a usable file list (a shape this Sapphire doesn't know, e.g. from a
 * newer export) counts as no manifest: the files are then found by name, so the drive isn't lost or the import stopped.
 */
async function readManifest(zip: JSZip): Promise<ExportManifest | null> {
  const m = await readManifestObject(zip)
  return m && Array.isArray(m.files) && m.files.every(isManifestEntry) ? (m as unknown as ExportManifest) : null
}

/** Import a ZIP file exported by the openRS_ Android app. */
export async function importZip(file: File): Promise<Session> {
  const zip = await JSZip.loadAsync(file)
  const manifest = await readManifest(zip)

  // Detect batch ZIP (multiple drive CSVs)
  const driveCsvCount = countDriveCsvs(zip, manifest)
  if (driveCsvCount > 1) {
    // For single importZip, import the first drive only.
    // Use importBatchZip for full batch import.
    const sessions = await importBatchZipInner(zip, manifest, file.name)
    if (sessions.length > 0) return sessions[0]
  }

  return importSingleDrive(zip, manifest, file.name)
}

/** Import a batch ZIP containing multiple drives. Returns one Session per drive. */
export async function importBatchZip(file: File): Promise<Session[]> {
  const zip = await JSZip.loadAsync(file)
  const manifest = await readManifest(zip)
  return importBatchZipInner(zip, manifest, file.name)
}

/**
 * Import an export ZIP already read into memory (#384 ticket 06): every drive of a batch export (all of them, or the
 * first malformed one throws), else the one drive or session-only entry. The import action reads the ZIP itself, so
 * it can report reading and parsing as separate stages. [notes] gets one line per part of the ZIP that was skipped
 * (#266: a damaged diagnostic detail file), for the import's outcome; nothing of it is stored.
 */
export async function importLoadedZip(zip: JSZip, filename: string, notes: string[] = []): Promise<Session[]> {
  const manifest = await readManifest(zip)
  if (countDriveCsvs(zip, manifest) > 1) return importBatchZipInner(zip, manifest, filename, notes)
  return [await importSingleDrive(zip, manifest, filename, notes)]
}

/** Drive CSVs in the ZIP — from the manifest when it lists any, else by filename (a list this Sapphire can't read loses no drive). */
function driveCsvFiles(zip: JSZip, manifest: ExportManifest | null): string[] {
  const listed = manifest ? manifest.files.filter(isDriveCsvEntry).map((e) => e.name) : []
  return listed.length > 0 ? listed : Object.keys(zip.files).filter(isDriveCsvName)
}

function countDriveCsvs(zip: JSZip, manifest: ExportManifest | null): number {
  return driveCsvFiles(zip, manifest).length
}

async function importBatchZipInner(zip: JSZip, manifest: ExportManifest | null, filename: string, notes: string[] = []): Promise<Session[]> {
  const csvFiles = driveCsvFiles(zip, manifest)
  const detail = await readDetailFile(zip, manifest)   // read once (#266): every drive shares it

  const sessions: Session[] = []
  for (const csvFile of csvFiles) {
    const id = crypto.randomUUID()
    const trip = await parseTripDataFromCsv(zip, csvFile)
    if (!trip) continue

    const profileFile = findProfileFor(zip, manifest, csvFile, csvFiles.length)
    if (profileFile) {
      await mergeProfileJson(zip, profileFile, trip)
    }
    await mergeKnockTable(zip, csvFile, trip)

    // DTC data (shared across batch — use first found)
    const dtcResults = await parseDtcData(zip, manifest)
    const dtcScan = dtcTextFile(zip, manifest) !== undefined   // a text-only scan states no status
    const diagnostics = parseDiagnosticData(detail, dtcResults, notes)
    const meta = await parseMeta(zip, filename, manifest, detail)
    if (trip?.profile) meta.schema4ProfileParsed = true
    const name = buildSessionName(meta, trip, csvFile)

    const tags: string[] = []
    if (trip.profile?.drive.tags) {
      tags.push(...trip.profile.drive.tags.split(',').map((t) => t.trim()).filter(Boolean))
    }

    sessions.push({ id, name, importedAt: Date.now(), tags, trip, diagnostics, meta, dtcScan, dtcScanStatus: null })
  }
  return sessions
}

// Drive identity in export filenames: id (batch) + start time. Single export: drive_<ts>.csv +
// drive_profile_<ts>.json; batch: drive_<id>_<ts>.csv + drive_<id>_<ts>_profile.json.
const SINGLE_CSV = /^drive_(\d{8}_\d{6})\.csv$/
const BATCH_CSV = /^drive_(\d+)_(\d{8}_\d{6})\.csv$/
const SINGLE_PROFILE = /^drive_profile_(\d{8}_\d{6})\.json$/
const BATCH_PROFILE = /^drive_(\d+)_(\d{8}_\d{6})_profile\.json$/

const baseName = (path: string) => path.slice(path.lastIndexOf('/') + 1)
const dirName = (path: string) => path.slice(0, path.lastIndexOf('/') + 1)

/** Drive identity ("<id>_<ts>" or "_<ts>") from a drive CSV / profile filename, or null. */
function driveIdentity(path: string): string | null {
  const name = baseName(path)
  let m = name.match(BATCH_CSV) ?? name.match(BATCH_PROFILE)
  if (m) return `${m[1]}_${m[2]}`
  m = name.match(SINGLE_CSV) ?? name.match(SINGLE_PROFILE)
  return m ? `_${m[1]}` : null
}

function isProfileName(path: string, manifest: ExportManifest | null): boolean {
  const name = baseName(path)
  return SINGLE_PROFILE.test(name) || BATCH_PROFILE.test(name) ||
    (name.endsWith('.json') && !!manifest?.files.some((e) => e.name === path && e.type === 'drive_profile'))
}

/**
 * The profile JSON belonging to one drive CSV — the same rule for single and batch imports.
 * 1. By name in the same folder: drive_<ts>.csv → drive_profile_<ts>.json, drive_<id>_<ts>.csv →
 *    drive_<id>_<ts>_profile.json. The name carries the drive's id + start time, so the manifest
 *    type isn't needed (batch manifests up to rc.6 label these files "unknown").
 * 2. Only when the ZIP has one drive CSV and exactly one profile, and their names don't identify
 *    different drives: that pair (older exports with other CSV names).
 * Otherwise null — the drive keeps its CSV-only summary. Never chosen by ZIP order.
 */
function findProfileFor(zip: JSZip, manifest: ExportManifest | null, csvFile: string, driveCsvCount: number): string | null {
  const name = baseName(csvFile)
  const dir = dirName(csvFile)
  const batch = name.match(BATCH_CSV)
  const single = name.match(SINGLE_CSV)
  const expected = batch ? `${dir}drive_${batch[1]}_${batch[2]}_profile.json`
    : single ? `${dir}drive_profile_${single[1]}.json` : null
  if (expected && zip.files[expected] && !zip.files[expected].dir) return expected

  if (driveCsvCount !== 1) return null
  const candidates = Object.keys(zip.files).filter((f) => !zip.files[f].dir && isProfileName(f, manifest))
  if (candidates.length !== 1) return null
  const csvId = driveIdentity(csvFile)
  const profileId = driveIdentity(candidates[0])
  return csvId && profileId && csvId !== profileId ? null : candidates[0]
}

/**
 * The drive's own knock table (#416 ticket 8): `drive_knock_<ts>.csv` beside `drive_<ts>.csv`, or
 * `drive_<id>_<ts>_knock.csv` beside `drive_<id>_<ts>.csv` in a batch export, by that exact name only. The app writes it
 * only for research samples (#824); the session knock log (`drive_knock_session_*`) covers the connection, not the drive, and
 * is never taken. No table: [TripData.knockEvents] stays absent (not read), never an empty list.
 */
async function mergeKnockTable(zip: JSZip, csvFile: string, trip: TripData): Promise<void> {
  const name = baseName(csvFile), dir = dirName(csvFile)
  const batch = name.match(BATCH_CSV), single = name.match(SINGLE_CSV)
  const expected = batch ? `${dir}drive_${batch[1]}_${batch[2]}_knock.csv` : single ? `${dir}drive_knock_${single[1]}.csv` : null
  const file = expected ? zip.files[expected] : undefined
  if (!file || file.dir) return
  const lines = (await file.async('string')).replace(/^\uFEFF/, '').split('\n').map((l) => l.replace(/\r$/, ''))
    .filter((l) => l.trim() !== '' && !l.startsWith('#'))
  if (lines.length === 0) return
  const headers = lines[0].split(',').map((h) => h.trim())
  const num = (v: string | undefined): number | null => {
    const t = (v ?? '').trim()
    const n = t === '' ? NaN : parseFloat(t)
    return Number.isFinite(n) ? n : null
  }
  const events: KnockEvent[] = []
  for (const line of lines.slice(1)) {
    const cells = line.split(',')
    const row: Record<string, string> = {}
    headers.forEach((h, i) => { row[h] = cells[i] ?? '' })
    const ts = num(row['timestamp_ms']), krDeg = num(row['kr_deg'])
    if (ts === null || krDeg === null) continue
    const source = (row['boost_source'] ?? '').trim()
    events.push({
      ts, krDeg, rpm: num(row['rpm']), boostPsi: num(row['boost_psi']), iatC: num(row['iat_c']), throttlePct: num(row['throttle_pct']),
      gear: num(row['gear_est']), lat: num(row['lat']), lng: num(row['lng']), cylinder: num(row['cylinder']),
      boostSource: source === '' || source === 'NONE' ? null : parseBoostSource(source),
    })
  }
  trip.knockEvents = events
}

async function importSingleDrive(zip: JSZip, manifest: ExportManifest | null, filename: string, notes: string[] = []): Promise<Session> {
  const id = crypto.randomUUID()
  const trip = await parseTripData(zip, manifest)

  // Parse profile JSON and merge into trip data (same association rule as batch imports)
  const csvFiles = driveCsvFiles(zip, manifest)
  if (trip && csvFiles.length > 0) {
    const profileFile = findProfileFor(zip, manifest, csvFiles[0], csvFiles.length)
    if (profileFile) {
      await mergeProfileJson(zip, profileFile, trip)
    }
    await mergeKnockTable(zip, csvFiles[0], trip)
  }

  // Prefer DTC JSON over TXT when available
  const dtcJson = await parseDtcJsonData(zip, manifest)
  const dtcResults = dtcJson?.codes ?? await parseDtcData(zip, manifest)
  // #384: a scan with no codes is not "no scan", and only a scan marked COMPLETE lets "no codes" mean none
  const dtcScan = dtcJson !== null || dtcTextFile(zip, manifest) !== undefined
  const dtcScanStatus = dtcJson?.status ?? null
  const detail = await readDetailFile(zip, manifest)
  const diagnostics = parseDiagnosticData(detail, dtcResults, notes)
  const dtcScanFinishedAtMs = detailScanFinishedAtMs(detail) ?? dtcJson?.finishedAtMs
  const meta = await parseMeta(zip, filename, manifest, detail)
  if (trip?.profile) meta.schema4ProfileParsed = true
  const name = buildSessionName(meta, trip, filename)

  const tags: string[] = []
  if (trip?.profile?.drive.tags) {
    tags.push(...trip.profile.drive.tags.split(',').map((t) => t.trim()).filter(Boolean))
  }

  return { id, name, importedAt: Date.now(), tags, trip, diagnostics, meta, dtcScan, dtcScanStatus,
    ...(dtcScanFinishedAtMs !== undefined ? { dtcScanFinishedAtMs } : {}),
    ...(trip !== null && manifest?.drive === 'saved' ? { savedDrive: true } : {}) }
}

// ── Trip CSV parsing ──

// Required column synonyms — at least one variant from each group must be present in the
// drive CSV header (names as parseTripRow reads them). Only drive CSVs reach this check:
// companion CSVs (RaceChrono / TrackAddict / knock) are filtered out by isDriveCsvName.
const REQUIRED_COLUMN_GROUPS: { name: string; aliases: string[] }[] = [
  { name: 'timestamp', aliases: ['timestamp_ms', 'timestamp', 'ts'] },
  { name: 'rpm', aliases: ['rpm'] },
]

/** A decimal digit of any script other than 0-9 (Arabic-Indic, Persian, Devanagari, …). */
const NON_LATIN_DIGIT = /(?![0-9])\p{Nd}/u

async function parseTripData(zip: JSZip, manifest: ExportManifest | null): Promise<TripData | null> {
  const csvFile = driveCsvFiles(zip, manifest)[0]
  if (!csvFile) return null
  return parseTripDataFromCsv(zip, csvFile)
}

async function parseTripDataFromCsv(zip: JSZip, csvFile: string): Promise<TripData | null> {
  const file = zip.files[csvFile]
  if (!file) return null

  // Strip a UTF-8 BOM first (as on main) — it must be gone before the `#` format-line check
  // below. trim() also removes U+FEFF; the explicit strip keeps that if the parsing changes.
  const csv = (await file.async('string')).replace(/^\uFEFF/, '')
  // openRS_ v2.2.7-rc.4+ starts its CSVs with a `# openrs_csv_v2` format line — not a header row
  // Keep each line's physical number (1-based, in the file as exported) for row errors — trim() drops leading blank
  // lines, so count them back in
  const leadingLines = csv.slice(0, csv.length - csv.trimStart().length).split('\n').length - 1
  const rows = csv.trim().split('\n')
    .map((text, i) => ({ text: text.replace(/\r$/, ''), lineNo: leadingLines + i + 1 }))
  const lines = rows.filter((l) => !l.text.startsWith('#') && l.text.trim() !== '')
  let mapping: TripSummary['oilPtuMapping']
  for (const { text } of rows) {
    if (!text.trim()) continue
    if (!text.startsWith('#')) break
    if (!/^#\s+openrs_csv_v2\b/.test(text)) continue
    for (const token of text.split(/\s+/)) {
      if (token.startsWith('oil_ptu_mapping=')) mapping = readOilPtuMapping(mapping, token.slice('oil_ptu_mapping='.length))
    }
  }
  if (lines.length < 2) return null

  const headers = lines[0].text.split(',').map((h) => h.trim())
  // Object.fromEntries would keep only the last declaration under a duplicate header.
  if (headers.filter((h) => h === 'oilPtuMapping').length > 1) mapping = 'unverified'

  // Validate headers — surface a clear error instead of silently producing
  // structurally-valid TripPoints filled with default values.
  const headerSet = new Set(headers)
  const missing = REQUIRED_COLUMN_GROUPS
    .filter((g) => !g.aliases.some((a) => headerSet.has(a)))
    .map((g) => `${g.name} (one of: ${g.aliases.join(', ')})`)
  if (missing.length > 0) {
    throw new ImportError(`CSV ${csvFile} is missing required columns: ${missing.join('; ')}`)
  }

  // Every data row must line up with the header. A row with extra fields is what openRS_ before v2.2.7-rc.7 wrote on
  // decimal-comma phones ("100,25" splits into two fields) — importing it would shift every later column into
  // plausible-looking but wrong telemetry, and the decimals can't be reconstructed reliably, so the file is rejected.
  const tsKey = ['timestamp_ms', 'timestamp', 'ts'].find((k) => headerSet.has(k))!
  const points: TripPoint[] = []
  for (let i = 1; i < lines.length; i++) {
    const { text, lineNo } = lines[i]
    const vals = text.split(',')
    if (vals.length !== headers.length) {
      throw new ImportError(
        `CSV ${csvFile} row ${lineNo}: expected ${headers.length} fields, found ${vals.length}. ` +
        'The file is damaged — exports from openRS_ before v2.2.7-rc.7 on phones that use a decimal comma are ' +
        'affected. Export the drive again with v2.2.7-rc.7 or later.',
      )
    }
    const row = Object.fromEntries(headers.map((h, j) => [h, vals[j]?.trim() ?? '']))
    // openRS_ before v2.2.7-rc.7 formatted most numbers with the phone's locale: a phone writing Arabic-Indic or
    // Persian digits gave cells parseFloat reads as no number, while time and rpm stayed Latin and pass the checks
    // below — the drive would import with every formatted column empty, so the file is refused (#396)
    const nonLatin = headers.find((h) => NON_LATIN_DIGIT.test(row[h]))
    if (nonLatin !== undefined) {
      throw new ImportError(
        `CSV ${csvFile} row ${lineNo}: ${nonLatin} holds digits other than 0-9. ` +
        'The file is damaged — exports from openRS_ before v2.2.7-rc.7 on phones that write numbers in another ' +
        'script are affected. Export the drive again with v2.2.7-rc.7 or later.',
      )
    }
    for (const key of [tsKey, 'rpm']) {
      // #722: an empty rpm is a point recorded with no current RPM reading, not a damaged row
      if (key === 'rpm' && row[key] === '') continue
      if (!/^-?\d+(\.\d+)?$/.test(row[key])) {
        throw new ImportError(`CSV ${csvFile} row ${lineNo}: ${key} "${row[key]}" is not a number.`)
      }
      // The token check passes any digit run; one too long for a double parses to Infinity
      if (!Number.isFinite(parseFloat(row[key]))) {
        const shown = row[key].length > 24 ? `${row[key].slice(0, 24)}…` : row[key]
        throw new ImportError(`CSV ${csvFile} row ${lineNo}: ${key} "${shown}" is not a finite number.`)
      }
    }
    // A Sapphire CSV keeps the header first and carries the drive label on each row.
    if ('oilPtuMapping' in row) mapping = readOilPtuMapping(mapping, row.oilPtuMapping)
    points.push(parseTripRow(row))
  }

  const summary = computeSummary(points)
  if (mapping) summary.oilPtuMapping = mapping
  return { points, summary }
}

// Blank, malformed and missing temperatures keep the existing no-reading marker. A real zero is a reading.
function temperature(value: unknown): number {
  const n = typeof value === 'string' ? decimalCell(value) : value
  return typeof n === 'number' ? tempReading(n) ?? -99 : -99
}

// Require a complete decimal cell. parseFloat would turn "97junk" into a reading.
function decimalCell(raw: string): number {
  return /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)$/.test(raw) ? Number(raw) : NaN
}

/**
 * Boost cell + provenance (#207). Android writes an empty boost_psi for a point without a reading (boost_source NONE)
 * — that is no reading, never 0; a genuine 0.000 stays 0. boost_source MANIFOLD / CAN_0F8 / TIP_033E names the measurement; an
 * empty boost_source (or no such column — older exports) means the source wasn't recorded: the value is kept as
 * recorded and never given a source.
 */
function parseBoost(row: Record<string, string>): { boostPsi: number | null; boostSource: BoostSource | null } {
  const rawSource = (row['boost_source'] ?? row['boostSource'] ?? '').trim()
  const rawPsi = (row['boost_psi'] ?? row['boostPsi'] ?? '').trim()
  const psi = decimalCell(rawPsi)
  if (rawSource === 'NONE' || !Number.isFinite(psi)) return { boostPsi: null, boostSource: null }
  return { boostPsi: psi, boostSource: parseBoostSource(rawSource) }
}

/**
 * Speed cell (#515). From #515 the app writes an empty speed_kph for a point recorded while no current 0x130 speed frame
 * had arrived: that is no reading, never 0 km/h. A genuine 0.00 (the car standing) stays 0. A drive CSV without a speed
 * column reads as no speed on every point.
 */
function parseSpeed(row: Record<string, string>): number | null {
  const raw = (row['speedKph'] ?? row['speed_kph'] ?? '').trim()
  const kph = raw === '' ? NaN : parseFloat(raw)
  return Number.isFinite(kph) ? kph : null
}

/**
 * A car value's cell (#722). From #722 the app writes an empty cell for a point recorded while the value's frames had
 * stopped arriving: that is no reading (null), never 0. A column the export does not have reads as [absent], as before.
 */
function carValue(row: Record<string, string>, keys: string[], absent: number): number | null {
  const key = keys.find((k) => k in row)
  if (key === undefined) return absent
  const raw = row[key].trim()
  if (raw === '') return null
  const v = parseFloat(raw)
  return Number.isFinite(v) ? v : null
}

function tyrePressure(cell: string | undefined): number {
  return pctReading(decimalCell(cell ?? '')) ?? -1
}

function parseTripRow(row: Record<string, string>): TripPoint {
  return {
    ts: parseFloat(row['timestamp_ms'] || row['timestamp'] || row['ts'] || '0'),
    lat: parseFloat(row['lat'] || '0'),
    lng: parseFloat(row['lng'] || row['lon'] || '0'),
    rpm: carValue(row, ['rpm'], 0),
    ...parseBoost(row),
    speedKph: parseSpeed(row),
    coolantC: temperature(row['coolantC'] ?? row['coolant_c']),
    oilTempC: temperature(row['oilTempC'] ?? row['oil_c'] ?? row['oil_temp_c']),
    rduTempC: temperature(row['rduTempC'] ?? row['rdu_c'] ?? row['rdu_temp_c']),
    ptuTempC: temperature(row['ptuTempC'] ?? row['ptu_c'] ?? row['ptu_temp_c']),
    ambientC: parseFloat(row['ambientC'] || row['ambient_c'] || '-99'),
    latG: carValue(row, ['latG', 'lateral_g', 'lat_g'], 0),
    longG: carValue(row, ['longG', 'longitudinal_g', 'long_g'], 0),
    fuelPct: parseFloat(row['fuelPct'] || row['fuel_pct'] || '-1'),
    wheelSpeedFL: carValue(row, ['wheelSpeedFL', 'wheel_fl_kph', 'ws_fl'], 0),
    wheelSpeedFR: carValue(row, ['wheelSpeedFR', 'wheel_fr_kph', 'ws_fr'], 0),
    wheelSpeedRL: carValue(row, ['wheelSpeedRL', 'wheel_rl_kph', 'ws_rl'], 0),
    wheelSpeedRR: carValue(row, ['wheelSpeedRR', 'wheel_rr_kph', 'ws_rr'], 0),
    driveMode: row['driveMode'] || row['drive_mode'] || 'NORMAL',
    awdTorqueL: parseFloat(row['awdTorqueL'] || row['awd_torque_l'] || '0'),
    awdTorqueR: parseFloat(row['awdTorqueR'] || row['awd_torque_r'] || '0'),
    gear: row['gear'] || '',
    throttlePct: parseFloat(row['throttlePct'] || row['throttle_pct'] || '-1'),
    tirePressLF: tyrePressure(row['tirePressLF'] ?? row['tire_press_lf_psi']),
    tirePressRF: tyrePressure(row['tirePressRF'] ?? row['tire_press_rf_psi']),
    tirePressLR: tyrePressure(row['tirePressLR'] ?? row['tire_press_lr_psi']),
    tirePressRR: tyrePressure(row['tirePressRR'] ?? row['tire_press_rr_psi']),
    tireTempLF: temperature(row['tireTempLF'] ?? row['tire_temp_lf_c']),
    tireTempRF: temperature(row['tireTempRF'] ?? row['tire_temp_rf_c']),
    tireTempLR: temperature(row['tireTempLR'] ?? row['tire_temp_lr_c']),
    tireTempRR: temperature(row['tireTempRR'] ?? row['tire_temp_rr_c']),
    brakePressure: carValue(row, ['brakePressure', 'brake_pressure'], 0),
    steeringAngle: carValue(row, ['steeringAngle', 'steering_angle'], 0),
    raceReady: (row['raceReady'] || row['race_ready'] || 'false') === 'true',             // T1A
    baroKpa: parseBaro(row),                                                              // #416 ticket 6
    ...parseBoostControl(row),                                                            // #416 ticket 7
  }
}

/**
 * TIP actual and the boost target (kPa absolute) and wastegate duty (%), each polled on its own (#416 ticket 7). The app
 * writes 0.00 kPa (from #523, an empty cell) when it had no fresh decode at the point, and WGDC -1 (or empty); those are
 * no reading (null), and a WGDC of 0 is a reading. A column the export does not have is left out of the point, so Engine
 * can say the export does not carry it rather than that it read nothing.
 */
function parseBoostControl(row: Record<string, string>): Pick<TripPoint, 'tipActualKpa' | 'boostTargetKpa' | 'wgdcPct'> {
  const out: Pick<TripPoint, 'tipActualKpa' | 'boostTargetKpa' | 'wgdcPct'> = {}
  const read = (key: string, valid: (v: number) => boolean): number | null | undefined => {
    if (!(key in row)) return undefined
    const raw = (row[key] ?? '').trim()
    const v = decimalCell(raw)
    return Number.isFinite(v) && valid(v) ? v : null
  }
  const tip = read('tip_actual_kpa', (v) => v > 0), target = read('boost_target_kpa', (v) => v > 0), wgdc = read('wgdc_pct', (v) => dutyReading(v) != null)
  if (tip !== undefined) out.tipActualKpa = tip
  if (target !== undefined) out.boostTargetKpa = target
  if (wgdc !== undefined) out.wgdcPct = wgdc
  return out
}

/** baro_kpa, absolute kPa: an empty cell or no such column is no reading (null), never 0 (#416 ticket 6). */
function parseBaro(row: Record<string, string>): number | null {
  const raw = (row['baro_kpa'] ?? row['baroKpa'] ?? '').trim()
  return measuredBaro(decimalCell(raw))
}

// ── Profile JSON parsing (T1D) ──

// Nullable or malformed optional rows must not discard the valid profile sections around them.
function profileRows<T>(raw: unknown, read: (row: Record<string, unknown>) => T): T[] {
  if (!Array.isArray(raw)) return []
  const out: T[] = []
  for (const row of raw) {
    if (row == null || typeof row !== 'object' || Array.isArray(row)) continue
    try { out.push(read(row)) } catch { /* a damaged optional row is not a reading */ }
  }
  return out
}

/** A stated span is the authority even when other parts of the profile are unreadable. */
function applyFuelSpan(s: TripSummary, drive: Record<string, unknown> | undefined) {
  const span = drive?.fuelSpanKm
  if (span === undefined) return // older profiles retain the legacy distance rule
  const fuel = drive?.fuelUsedL, avg = drive?.avgFuelL100km
  const validFuel = typeof fuel === 'number' && Number.isFinite(fuel) && fuel > 0
  s.fuelUsedL = validFuel ? fuel : 0
  s.avgFuelEconomy = validFuel && typeof span === 'number' && Number.isFinite(span) && span > 0
    && typeof avg === 'number' && Number.isFinite(avg) && avg > 0 ? avg : 0
}

async function mergeProfileJson(zip: JSZip, profileFile: string, trip: TripData): Promise<void> {
  const file = zip.files[profileFile]
  if (!file) return
  let rawDrive: Record<string, unknown> | undefined

  try {
    const raw = await file.async('string')
    const data = JSON.parse(raw)
    if (data?.drive && typeof data.drive === 'object' && !Array.isArray(data.drive)) rawDrive = data.drive
    // A malformed optional section (such as peaks) cannot erase a conflicting declaration.
    const s = trip.summary
    const mapping = readOilPtuMapping(s.oilPtuMapping,
      (data.drive as Record<string, unknown> | undefined)?.oilPtuMapping,
      (data.thermalRecord as Record<string, unknown> | undefined)?.oilPtuMapping)
    if (mapping) s.oilPtuMapping = mapping
    const profile = parseProfile(data)
    trip.profile = profile

    // Promote profile data to TripData for ergonomic access
    if (profile.thermalProgression) trip.thermalProgression = pointProgression(profile.thermalProgression, mapping)
    if (profile.bookmarks?.length) trip.bookmarks = profile.bookmarks
    if (profile.modeTimeline?.length) trip.canonicalModeTimeline = profile.modeTimeline

    // Override CSV-computed summary with canonical profile values
    const d = profile.drive
    if (d.peakRpm > 0) s.peakRpm = d.peakRpm
    // #207: a drive recorded under a boost rule states its peak and source (none = no reading); an older profile's
    // positive peak is kept as recorded with no source
    if (d.boostPolicy) {
      s.boostPolicy = d.boostPolicy
      s.peakBoostPsi = d.peakBoostPsi
      s.peakBoostSource = d.peakBoostPsi == null ? null : (d.peakBoostSource ?? null)
    } else if (d.peakBoostPsi != null && d.peakBoostPsi > 0) {
      s.peakBoostPsi = d.peakBoostPsi
      s.peakBoostSource = null
    }
    if (d.peakLateralG > 0) s.peakLatG = d.peakLateralG
    if (d.maxSpeedKph > 0) s.peakSpeedKph = d.maxSpeedKph
    if (mapping !== 'unverified' && d.peakOilTempC > -90) s.peakOilTempC = d.peakOilTempC
    if (d.peakCoolantTempC > -90) s.peakCoolantC = d.peakCoolantTempC
    // #443: a drive JSON that states its fuel used as a number is the app's figure; 0 is no figure (the level fell by
    // fewer than four gauge steps, #336), so the CSV's level difference and an economy from it are dropped
    const statedFuel = (data.drive as Record<string, unknown> | undefined)?.fuelUsedL
    if (d.fuelUsedL > 0) s.fuelUsedL = d.fuelUsedL
    else if (typeof statedFuel === 'number' && Number.isFinite(statedFuel)) {
      s.fuelUsedL = 0
      s.avgFuelEconomy = 0
    }
    // #284: the app's distance leaves out what it did not record (a pause, a link loss); the point sum does not.
    // A drive without coordinates keeps no distance, as on the app's TRIP (it shows DIST only with GPS)
    const recorded = recordedDistanceKm((data.drive as Record<string, unknown> | undefined)?.distanceKm)
    if (recorded != null && trip.points.some((p) => p.lat !== 0 || p.lng !== 0)) {
      s.distanceKm = recorded
      s.distanceSource = 'recorded'
      s.avgFuelEconomy = computeAvgFuelEconomy(s.fuelUsedL, recorded)
    }

    // Override peak events with profile peaks (GPS-tagged, canonical)
    if (profile.peaks.length > 0) {
      s.peakEvents = profile.peaks.map((p) => ({
        type: p.type === 'RPM' ? 'rpm' : p.type === 'BOOST' ? 'boost' : p.type === 'LATERAL_G' ? 'latG' : 'speed',
        value: p.value,
        ts: p.timestampMs,
        lat: p.lat,
        lng: p.lng,
        ...(p.type === 'BOOST' ? { source: p.source ?? null } : {}),
      }))
    }

    // Parse laps/perfRuns if present (T5B/T5C stubs)
    if (data.laps && Array.isArray(data.laps)) {
      trip.laps = profileRows(data.laps, (l) => ({
        lapNumber: Number(l.lapNumber || 0),
        lapTimeMs: Number(l.lapTimeMs || 0),
        peakRpm: l.peakRpm != null ? Number(l.peakRpm) : undefined,
        peakBoostPsi: l.peakBoostPsi != null ? Number(l.peakBoostPsi) : undefined,
        peakLateralG: l.peakLateralG != null ? Number(l.peakLateralG) : undefined,
        peakSpeedKph: l.peakSpeedKph != null ? Number(l.peakSpeedKph) : undefined,
      }))
    }
    if (data.perfRuns && Array.isArray(data.perfRuns)) {
      trip.perfRuns = profileRows(data.perfRuns, (r) => ({
        type: String(r.type || ''),
        timeMs: Number(r.timeMs || 0),
        // #441: the 0–100 time is its own field; timeMs is always the 0–60 time
        timeTo100Ms: r.timeTo100Ms != null ? Number(r.timeTo100Ms) : undefined,
        launchRpm: r.launchRpm != null ? Number(r.launchRpm) : undefined,
        peakBoostPsi: r.peakBoostPsi != null ? Number(r.peakBoostPsi) : undefined,
        densityAltFt: r.densityAltFt != null ? Number(r.densityAltFt) : undefined,
        ambientTempC: r.ambientTempC != null ? Number(r.ambientTempC) : undefined,
      }))
    }
  } catch {
    // Profile JSON parse failure is non-fatal
  } finally {
    // A failure in peaks, bookmarks, another optional section or profile coercion must not restore the
    // unrelated CSV/full-drive economy. Run last so the legacy distance calculation cannot overwrite it.
    applyFuelSpan(trip.summary, rawDrive)
  }
}

function parseProfile(data: Record<string, unknown>): DriveProfile {
  const d = (data.drive || {}) as Record<string, unknown>
  const drive = {
    startTime: Number(d.startTime || 0),
    endTime: Number(d.endTime || 0),
    distanceKm: Number(d.distanceKm || 0),
    avgSpeedKph: Number(d.avgSpeedKph || 0),
    maxSpeedKph: Number(d.maxSpeedKph || 0),
    peakRpm: Number(d.peakRpm || 0),
    peakBoostPsi: d.peakBoostPsi != null && Number.isFinite(Number(d.peakBoostPsi)) ? Number(d.peakBoostPsi) : null,
    peakBoostSource: parseBoostSource(d.peakBoostSource),
    boostPolicy: typeof d.boostPolicy === 'string' ? d.boostPolicy : undefined,
    peakLateralG: Number(d.peakLateralG || 0),
    peakOilTempC: temperature(d.peakOilTempC),
    peakCoolantTempC: temperature(d.peakCoolantTempC),
    fuelUsedL: Number(d.fuelUsedL || 0),
    tags: String(d.tags || ''),
    avgFuelL100km: typeof d.avgFuelL100km === 'number' && Number.isFinite(d.avgFuelL100km) ? d.avgFuelL100km : undefined,
    avgFuelMpg: d.avgFuelMpg != null ? Number(d.avgFuelMpg) : undefined,
  }

  const peaks = profileRows(data.peaks, (p) => ({
    type: String(p.type || 'RPM') as 'RPM' | 'BOOST' | 'LATERAL_G' | 'SPEED',
    value: Number(p.value || 0),
    lat: Number(p.lat || 0),
    lng: Number(p.lng || 0),
    timestampMs: Number(p.timestampMs || 0),
    source: parseBoostSource(p.source),
  }))

  const thermalRaw = (data.thermalProgression || {}) as Record<string, unknown>
  const parseCurve = (c: unknown) => {
    const obj = (c || {}) as Record<string, unknown>
    return { startC: temperature(obj.startC), peakC: temperature(obj.peakC), endC: temperature(obj.endC) }
  }
  const thermalProgression: ThermalProgression = {
    oil: parseCurve(thermalRaw.oil),
    coolant: parseCurve(thermalRaw.coolant),
    ...(thermalRaw.rdu ? { rdu: parseCurve(thermalRaw.rdu) } : {}),
    ...(thermalRaw.ptu ? { ptu: parseCurve(thermalRaw.ptu) } : {}),
  }

  const modeTimeline: ModeTimelineEntry[] = profileRows(data.modeTimeline, (e) => ({
    mode: String(e.mode || 'NORMAL'),
    startMs: Number(e.startMs || 0),
    endMs: Number(e.endMs || 0),
  }))

  const reading = (value: unknown) =>
    typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : null
  const bookmarks: Bookmark[] = profileRows(data.bookmarks, (b) => ({
    timestamp: Number(b.timestamp || 0),
    lat: Number(b.lat || 0),
    lng: Number(b.lng || 0),
    label: String(b.label || ''),
    speedKph: reading(b.speedKph),
    rpm: reading(b.rpm),
    // older exports only; current ones omit it (no source) — absent stays absent, never 0
    ...(b.boostPsi != null && Number.isFinite(Number(b.boostPsi)) ? { boostPsi: Number(b.boostPsi) } : {}),
    // observer notes (additive): absent in older exports; 0 is a real time (a note at the drive's start)
    ...(typeof b.relMs === 'number' && Number.isFinite(b.relMs) ? { relMs: b.relMs } : {}),
    ...(typeof b.kind === 'string' && b.kind ? { kind: b.kind } : {}),
  }))

  // #315: the drive's thermal record; a missing or empty block reads as none, a damaged one as unreadable
  const thermalRecord = parseThermalRecord(data.thermalRecord)

  return { version: Number(data.version || 1), drive, peaks, thermalProgression, thermalRecord, modeTimeline, bookmarks }
}

// ── Summary computation ──

function computeSummary(points: TripPoint[]): TripSummary {
  if (points.length === 0) return emptySummary()

  const durationMs = points[points.length - 1].ts - points[0].ts
  let distanceKm = 0
  for (let i = 1; i < points.length; i++) {
    distanceKm += haversine(points[i - 1].lat, points[i - 1].lng, points[i].lat, points[i].lng)
  }

  // #722: points with no current reading of a value take no part in its average or its peak
  const rpmPts = points.filter((p) => p.rpm != null)
  const rpmArr = rpmPts.map((p) => p.rpm!)
  // #515: points with no speed reading take no part in the average, the top speed or the speed peak
  const speedPts = points.filter((p) => p.speedKph != null)
  const speedArr = speedPts.map((p) => p.speedKph!)
  const latGPts = points.filter((p) => p.latG != null)
  const latGArr = latGPts.map((p) => Math.abs(p.latG!))
  const longGArr = points.filter((p) => p.longG != null).map((p) => Math.abs(p.longG!))
  const coolantArr = points.map((p) => p.coolantC).filter((v) => v > -90)
  const oilArr = points.map((p) => p.oilTempC).filter((v) => v > -90)

  const modeBreakdown: Record<string, number> = {}
  for (let i = 1; i < points.length; i++) {
    const mode = points[i - 1].driveMode
    const dt = (points[i].ts - points[i - 1].ts) / 1000
    modeBreakdown[mode] = (modeBreakdown[mode] || 0) + dt
  }

  const peakEvents: PeakEvent[] = []
  const addPeak = (type: string, arr: number[], pts: TripPoint[]) => {
    const maxVal = Math.max(...arr)
    const idx = arr.indexOf(maxVal)
    if (idx >= 0 && pts[idx]) {
      peakEvents.push({ type, value: maxVal, ts: pts[idx].ts, lat: pts[idx].lat, lng: pts[idx].lng })
    }
  }
  if (rpmArr.length > 0) addPeak('rpm', rpmArr, rpmPts)
  // #207: one boost peak per measurement (TIP, CAN 0x0F8, source not recorded) — never one max across them; points
  // without a reading take no part
  const boostGroups = new Map<string, TripPoint[]>()
  for (const p of points) {
    if (p.boostPsi == null) continue
    const k = p.boostSource ?? ''
    boostGroups.set(k, [...(boostGroups.get(k) ?? []), p])
  }
  let peakBoost: { psi: number; source: BoostSource | null } | null = null
  for (const [k, pts] of boostGroups) {
    const best = pts.reduce((a, b) => ((b.boostPsi ?? -Infinity) > (a.boostPsi ?? -Infinity) ? b : a))
    const source = parseBoostSource(k)
    peakEvents.push({ type: 'boost', value: best.boostPsi!, ts: best.ts, lat: best.lat, lng: best.lng, source })
    // The drive peak: the highest sourced reading with its source (as Android); unsourced values only without one
    if (!peakBoost || (source && (!peakBoost.source || best.boostPsi! > peakBoost.psi)) ||
        (!source && !peakBoost.source && best.boostPsi! > peakBoost.psi)) peakBoost = { psi: best.boostPsi!, source }
  }
  if (speedArr.length > 0) addPeak('speed', speedArr, speedPts)
  if (latGArr.length > 0) addPeak('latG', latGArr, latGPts)

  return {
    distanceKm,
    distanceSource: 'estimate',
    durationMs,
    fuelUsedL: computeFuelUsedL(points),
    avgSpeedKph: avg(speedArr),
    peakRpm: rpmArr.length > 0 ? Math.max(...rpmArr) : 0,
    peakBoostPsi: peakBoost?.psi ?? null,
    peakBoostSource: peakBoost?.source ?? null,
    peakLatG: latGArr.length > 0 ? Math.max(...latGArr) : 0,
    peakLongG: longGArr.length > 0 ? Math.max(...longGArr) : 0,
    peakSpeedKph: speedArr.length > 0 ? Math.max(...speedArr) : 0,
    peakCoolantC: coolantArr.length > 0 ? Math.max(...coolantArr) : -99,
    peakOilTempC: oilArr.length > 0 ? Math.max(...oilArr) : -99,
    avgRpm: avg(rpmArr),
    avgFuelEconomy: computeAvgFuelEconomy(computeFuelUsedL(points), distanceKm),
    modeBreakdown,
    peakEvents,
  }
}

function emptySummary(): TripSummary {
  return {
    distanceKm: 0, durationMs: 0, fuelUsedL: 0, avgSpeedKph: 0,
    peakRpm: 0, peakBoostPsi: 0, peakLatG: 0, peakLongG: 0, peakSpeedKph: 0,
    peakCoolantC: -99, peakOilTempC: -99, avgRpm: 0, avgFuelEconomy: 0,
    modeBreakdown: {}, peakEvents: [],
  }
}

function avg(arr: number[]): number {
  return arr.length === 0 ? 0 : arr.reduce((a, b) => a + b, 0) / arr.length
}


// The app's tank size (DriveState.TANK_L, FuelUsed.TANK_CAPACITY_L), so a CSV-only figure matches the app's (#523):
// 52 L, the fill capacity Ford's Focus RS owner's manual supplement gives (#756). The app used 49.8 L up to 2.2.6, so a
// CSV-only figure from such an export reads about 4 % above the one that app showed.
const FOCUS_RS_TANK_LITRES = 52

function computeFuelUsedL(points: TripPoint[]): number {
  const validFuel = points.map((p) => p.fuelPct).filter((v) => fuelReading(v) != null)   // 0.0 is no reading (#523)
  if (validFuel.length < 2) return 0
  const delta = validFuel[0] - validFuel[validFuel.length - 1]
  return delta > 0 ? (delta / 100) * FOCUS_RS_TANK_LITRES : 0
}

function computeAvgFuelEconomy(fuelUsedL: number, distanceKm: number): number {
  if (fuelUsedL <= 0 || distanceKm <= 0.1) return 0
  return (fuelUsedL / distanceKm) * 100 // L/100km
}

// ── DTC text parsing ──

/** The fault-code scan's text file, when the import holds one. */
function dtcTextFile(zip: JSZip, manifest: ExportManifest | null): string | undefined {
  const name = manifest?.files.find((e) => e.type === 'dtc_text')?.name
    ?? Object.keys(zip.files).find((f) => f.startsWith('dtc_scan_') && f.endsWith('.txt'))
  return name && zip.files[name] ? name : undefined
}

async function parseDtcData(zip: JSZip, manifest: ExportManifest | null): Promise<DtcEntry[]> {
  const dtcFile = dtcTextFile(zip, manifest)
  if (!dtcFile) return []

  const text = await zip.files[dtcFile].async('string')
  const results: DtcEntry[] = []
  let currentModule = ''

  for (const line of text.split('\n')) {
    const trimmed = line.trim()
    const modMatch = trimmed.match(/^─+\s+(\w+)\s+─/)
    if (modMatch) {
      currentModule = modMatch[1]
      continue
    }
    // The app writes the code with its failure type when known ("P0123-1C", displayCode): keep the base code (L104)
    const dtcMatch = trimmed.match(/^([A-Z]\d{4})(?:-[0-9A-F]{2})?\s+\[(\w+)]\s+(.*)/)
    if (dtcMatch && currentModule) {
      results.push({
        module: currentModule,
        code: dtcMatch[1],
        status: dtcMatch[2],
        description: dtcMatch[3].trim(),
      })
    }
  }
  return results
}

// ── DTC JSON parsing (T1E — preferred over TXT) ──

/**
 * The fault-code scan's JSON: its codes, its own status (`scan.status`, rc.8 and later; null when it states none) and
 * when it finished (`scan.finishedAtMs`; never the root `timestamp`, which is the export's time).
 */
async function parseDtcJsonData(zip: JSZip, manifest: ExportManifest | null): Promise<{ codes: DtcEntry[]; status: string | null; finishedAtMs?: number } | null> {
  const jsonFile = manifest?.files.find((e) => e.type === 'dtc_json')?.name
    ?? Object.keys(zip.files).find((f) => f.startsWith('dtc_scan_') && f.endsWith('.json'))
  if (!jsonFile || !zip.files[jsonFile]) return null

  try {
    const raw = await zip.files[jsonFile].async('string')
    const data = JSON.parse(raw)
    const codes = Array.isArray(data.codes) ? data.codes : []
    const status = data.scan && typeof data.scan.status === 'string' ? data.scan.status : null
    const finished = data.scan?.finishedAtMs
    const finishedAtMs = typeof finished === 'number' && Number.isFinite(finished) ? finished : undefined

    return { status, ...(finishedAtMs !== undefined ? { finishedAtMs } : {}), codes: codes.map((c: Record<string, unknown>): DtcEntry => {
      const entry: DtcEntry = {
        module: String(c.module || ''),
        code: String(c.code || ''),
        status: String(c.status || 'UNKNOWN'),
        description: String(c.description || ''),
        severity: c.severity ? String(c.severity) : undefined,
      }
      if (/^[PCBU][0-3][0-9A-F]{3}$/.test(entry.code) && typeof c.failureType === 'string' && /^[0-9A-F]{2}$/.test(c.failureType)
        && c.fullCode === `${entry.code}-${c.failureType}`) {
        entry.fullCode = c.fullCode
      }
      // A damaged snapshot must never take the fault list down with it. Keep historical
      // entries for research, but their field widths, labels and units are unverified.
      const ff = c.freezeFrame as Record<string, unknown> | undefined
      if (ff && Array.isArray(ff.entries) && typeof ff.recordNumber === 'number'
        && Number.isInteger(ff.recordNumber) && ff.recordNumber >= 0 && ff.recordNumber <= 255) {
        const entries = ff.entries.filter((e) => e && typeof e === 'object')
        const field = (value: unknown) => typeof value === 'string' || typeof value === 'number' ? String(value) : ''
        entry.freezeFrame = {
          recordNumber: ff.recordNumber,
          entries: entries.map((e: Record<string, unknown>): FreezeFrameEntry => ({
            did: field(e.did),
            label: field(e.label),
            value: field(e.value),
          })),
        }
        const { identifierCount, dataLength } = ff
        if (ff.recordNumber < 255 && entry.fullCode && ff.entries.length === 0 && typeof identifierCount === 'number' && Number.isInteger(identifierCount)
          && identifierCount >= 1 && identifierCount <= 255 && typeof dataLength === 'number'
          && Number.isInteger(dataLength) && dataLength >= 3 * identifierCount && dataLength <= 4095 - 8) {
          entry.freezeFrame.identifierCount = identifierCount
          entry.freezeFrame.dataLength = dataLength
        }
      }
      return entry
    }) }
  } catch {
    return null
  }
}

// ── Diagnostic JSON parsing ──

function diagnosticDetailFile(zip: JSZip, manifest: ExportManifest | null): string | undefined {
  return manifest?.files.find((e) => e.type === 'diagnostic_detail')?.name
    ?? Object.keys(zip.files).find((f) => f.startsWith('diagnostic_detail_') && f.endsWith('.json'))
}

/** The import's note for a diagnostic detail file it skipped (#266; owner, 2026-11-23). Text users see. */
export function skippedDetailNote(jsonFile: string): string {
  return `${jsonFile} could not be read (damaged or missing) and was skipped: this import has no session log.`
}

/**
 * The import's diagnostic detail file, read once (#266). [data] is its root when it can be read: JSON, an object, and
 * every part the parsers read reads; else null (absent, damaged, or named by the manifest but not in the ZIP). A
 * skipped file feeds nothing: not the diagnostics, not the scan's finish time, not the export schema version.
 */
interface DetailFile {
  /** The file's name in the ZIP; absent when the import names none. */
  file?: string
  data: Record<string, unknown> | null
}

async function readDetailFile(zip: JSZip, manifest: ExportManifest | null): Promise<DetailFile> {
  const file = diagnosticDetailFile(zip, manifest)
  if (!file) return { data: null }
  try {
    const entry = zip.files[file]
    if (!entry || entry.dir) return { file, data: null }
    const data: unknown = JSON.parse(await entry.async('string'))
    if (!data || typeof data !== 'object' || Array.isArray(data)) return { file, data: null }
    const root = data as Record<string, unknown>
    diagnosticsFrom(root, [])   // a part the parsers cannot read throws here: the file is skipped as a whole
    return { file, data: root }
  } catch {
    return { file, data: null }
  }
}

/**
 * The import's diagnostics. A detail file that cannot be read is skipped as a whole, with one note in [notes]: the
 * drive and the fault codes still load, as an import with no session log (#266; owner, 2026-11-23).
 */
function parseDiagnosticData(detail: DetailFile, dtcResults: DtcEntry[], notes: string[] = []): DiagnosticData | null {
  if (detail.data) return diagnosticsFrom(detail.data, dtcResults)
  if (detail.file) {
    const note = skippedDetailNote(detail.file)
    if (!notes.includes(note)) notes.push(note)   // a batch gives each drive the shared detail file: one note
  }
  if (dtcResults.length > 0) {
    // fault codes only: no session log in this import (#384: recording gaps are then not checked)
    return { canInventory: [], fpsTimeline: [], sessionEvents: [], decodeTrace: [], probeResults: [], dtcResults, sessionLog: false }
  }
  return null
}

function diagnosticsFrom(data: Record<string, unknown>, dtcResults: DtcEntry[]): DiagnosticData {
  // #384: the session's length (part of a drive-less session's proof), when the detail states it
  const meta = data.meta as { sessionDurationMs?: unknown } | null | undefined
  const durationMs = typeof meta?.sessionDurationMs === 'number' ? meta.sessionDurationMs : undefined
  return {
    canInventory: parseCanInventory(data),
    fpsTimeline: parseFpsTimeline(data),
    sessionEvents: parseSessionEvents(data),
    decodeTrace: parseDecodeTrace(data),
    probeResults: parseProbeResults(data),
    dtcResults,
    nrcSuppression: parseNrcSuppression(data),
    didInventory: parseDidInventory(data),
    ...(durationMs !== undefined ? { sessionDurationMs: durationMs } : {}),
  }
}

/**
 * When the fault-code scan finished, from the detail JSON's own `dtcScan` block (#384). Absent when the detail states
 * none ({"status":"NONE"}, no scan this session), or there is no detail file, or it was skipped (#266).
 */
function detailScanFinishedAtMs(detail: DetailFile): number | undefined {
  const v = (detail.data?.dtcScan as { finishedAtMs?: unknown } | null | undefined)?.finishedAtMs
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined
}

// T0A: Fixed — Android uses "canFrameInventory" object keyed by CAN ID, not an array
function parseCanInventory(data: Record<string, unknown>): CanFrame[] {
  // Try object format first (Android actual output)
  const inv = data.canFrameInventory || data.canInventory || data.can_inventory
  if (!inv) return []

  // Object keyed by CAN ID hex (actual Android format)
  if (typeof inv === 'object' && !Array.isArray(inv)) {
    return Object.entries(inv as Record<string, Record<string, unknown>>)
      .map(([id, info]) => ({
        id,
        count: Number(info.totalReceived || info.count || 0),
        changed: Boolean(info.hasChanged ?? info.changed),
        firstHex: String(info.firstRawHex || info.firstHex || ''),
        lastHex: String(info.lastRawHex || info.lastHex || ''),
        samples: Array.isArray(info.periodicSamples)
          ? (info.periodicSamples as Record<string, unknown>[]).map((s) => String(s.rawHex || ''))
          : Array.isArray(info.samples) ? (info.samples as string[]).map(String) : [],
      }))
      .sort((a, b) => a.id.localeCompare(b.id))
  }

  // Array format (legacy/fallback)
  if (Array.isArray(inv)) {
    return (inv as Record<string, unknown>[]).map((f) => ({
      id: String(f.id || f.canId || ''),
      count: Number(f.count || 0),
      changed: Boolean(f.changed),
      firstHex: String(f.firstHex || f.first_hex || ''),
      lastHex: String(f.lastHex || f.last_hex || ''),
      samples: Array.isArray(f.samples) ? (f.samples as string[]).map(String) : [],
    }))
  }

  return []
}

// T0B: Fixed — Android uses "relMs", not "ts"/"timestamp"
function parseFpsTimeline(data: Record<string, unknown>): FpsSample[] {
  const fps = data.fpsTimeline || data.fps_timeline || []
  if (!Array.isArray(fps)) return []
  return (fps as Record<string, unknown>[]).map((s) => ({
    ts: Number(s.relMs || s.ts || s.timestamp || 0),
    fps: Number(s.fps || 0),
  }))
}

// T0D: Fixed — Android uses "relMs", not "ts"/"timestamp"
function parseSessionEvents(data: Record<string, unknown>): SessionEvent[] {
  const events = data.sessionEvents || data.session_events || []
  if (!Array.isArray(events)) return []
  return (events as Record<string, unknown>[]).map((e) => ({
    ts: Number(e.relMs || e.ts || e.timestamp || 0),
    type: String(e.type || 'info'),
    message: String(e.message || e.msg || ''),
  }))
}

// T0C: Fixed — Android uses "id", not "canId"/"can_id"
function parseDecodeTrace(data: Record<string, unknown>): DecodeEntry[] {
  const trace = data.decodeTrace || data.decode_trace || []
  if (!Array.isArray(trace)) return []
  return (trace as Record<string, unknown>[]).map((d) => ({
    ts: Number(d.relMs || d.ts || d.timestamp || 0),
    canId: String(d.id || d.canId || d.can_id || ''),
    rawHex: String(d.raw || d.rawHex || d.raw_hex || ''),
    decoded: String(d.decoded || ''),
    issue: String(d.issue || ''),
  }))
}

// T0E: Fixed — Android nests results under probe sessions
function parseProbeResults(data: Record<string, unknown>): ProbeResult[] {
  const probes = data.probeResults || data.probe_results || []
  if (!Array.isArray(probes)) return []

  const results: ProbeResult[] = []
  for (const p of probes as Record<string, unknown>[]) {
    // Check if this is a nested probe session (Android format)
    if (p.results && Array.isArray(p.results)) {
      const module = String(p.module || '')
      for (const r of p.results as Record<string, unknown>[]) {
        results.push({
          module,
          did: String(r.did || ''),
          status: String(r.status || '').toLowerCase(),
          responseHex: String(r.response || r.responseHex || ''),
          description: '',
        })
      }
    } else {
      // Flat format (legacy/fallback)
      results.push({
        module: String(p.module || ''),
        did: String(p.did || ''),
        status: String(p.status || ''),
        responseHex: String(p.responseHex || p.response_hex || ''),
        description: String(p.description || ''),
      })
    }
  }
  return results
}

// T1F: Parse NRC suppression
function parseNrcSuppression(data: Record<string, unknown>): NrcSuppression[] | undefined {
  const nrc = data.nrcSuppression || data.nrc_suppression
  if (!Array.isArray(nrc) || nrc.length === 0) return undefined
  return (nrc as Record<string, unknown>[]).map((n) => ({
    did: String(n.did || ''),
    nrcCode: Number(n.nrcCode || 0),
    nrcName: String(n.nrcName || 'unknown'),
    firstSeenMs: Number(n.firstSeenMs || 0),
    suppressedAfterCount: Number(n.suppressedAfterCount || 0),
  }))
}

// ── Meta (T1G: manifest metadata) ──

/**
 * The export's contract version: the manifest's, else the detail JSON's (none from a skipped detail file, #266).
 * Undefined = none stated; never blocks an import.
 */
async function readExportSchemaVersion(zip: JSZip, detail: DetailFile): Promise<number | undefined> {
  const fromManifest = parseExportSchemaVersion((await readManifestObject(zip))?.exportSchemaVersion)
  if (fromManifest !== undefined) return fromManifest
  return parseExportSchemaVersion(detail.data?.exportSchemaVersion)
}

async function parseMeta(zip: JSZip, filename: string, manifest: ExportManifest | null, detail: DetailFile): Promise<SessionMeta> {
  const meta = await parseExportMeta(zip, filename, manifest)
  const exportSchemaVersion = await readExportSchemaVersion(zip, detail)
  // No key at all without a version: a legacy export's session stays as it was
  return exportSchemaVersion === undefined ? meta : { ...meta, exportSchemaVersion,
    ...(exportSchemaVersion >= 4 && exportSchemaVersion <= 5 ? { schema4ProfileParsed: true as const } : {}) }
}

async function parseExportMeta(zip: JSZip, filename: string, manifest: ExportManifest | null): Promise<SessionMeta> {
  if (manifest) {
    // Only a date that exists: new Date(x).toISOString() throws on anything else and would stop the import
    const exportedAt = typeof manifest.exportedAt === 'number' && !Number.isNaN(new Date(manifest.exportedAt).getTime())
      ? manifest.exportedAt : undefined
    return {
      appVersion: typeof manifest.appVersion === 'string' && manifest.appVersion ? manifest.appVersion : 'unknown',
      firmwareVersion: 'unknown',
      sessionStart: '',
      generatedAt: new Date(exportedAt ?? Date.now()).toISOString(),
      appBuild: typeof manifest.appBuild === 'number' ? manifest.appBuild : undefined,
      exportedAt,
    }
  }

  const summaryFile = Object.keys(zip.files).find(
    (f) => f.startsWith('diagnostic_summary_') || f.startsWith('trip_summary_') || f.startsWith('drive_summary_')
  )

  let appVersion = 'unknown'
  let firmwareVersion = 'unknown'
  let sessionStart = ''

  if (summaryFile) {
    const text = await zip.files[summaryFile].async('string')
    const versionMatch = text.match(/App Version:\s*(.+)/i)
    if (versionMatch) appVersion = versionMatch[1].trim()
    const fwMatch = text.match(/Firmware:\s*(.+)/i)
    if (fwMatch) firmwareVersion = fwMatch[1].trim()
    const startMatch = text.match(/Session Start:\s*(.+)/i)
    if (startMatch) sessionStart = startMatch[1].trim()
  }

  if (!sessionStart) {
    const tsMatch = filename.match(/(\d{8}_\d{6})/)
    if (tsMatch) {
      const [d, t] = tsMatch[1].split('_')
      sessionStart = `${d.slice(0, 4)}-${d.slice(4, 6)}-${d.slice(6, 8)} ${t.slice(0, 2)}:${t.slice(2, 4)}:${t.slice(4, 6)}`
    }
  }

  return { appVersion, firmwareVersion, sessionStart, generatedAt: new Date().toISOString() }
}

function buildSessionName(meta: SessionMeta, trip: TripData | null, filename: string): string {
  const date = meta.sessionStart || fmtDateFromFilename(filename)
  const type = trip ? 'Trip' : 'Diagnostic'
  return `${type} — ${date}`
}

function fmtDateFromFilename(filename: string): string {
  const match = filename.match(/(\d{8})/)
  if (!match) return filename.replace('.zip', '')
  const d = match[1]
  return `${d.slice(0, 4)}-${d.slice(4, 6)}-${d.slice(6, 8)}`
}
