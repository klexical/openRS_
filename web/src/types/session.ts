import type { BoostSource } from '../lib/boost'
import type { ThermalRecord } from '../lib/thermalRecord'
/** A stored driving session with trip + diagnostic data. */
export interface Session {
  id: string
  name: string
  importedAt: number
  /** User-assigned tags for filtering/grouping. */
  tags: string[]
  /** The owner's own note on the drive (#384 ticket 05); absent when none was written. */
  note?: string
  /** Trip data (may be absent for diagnostic-only exports). */
  trip: TripData | null
  /** Diagnostic data (may be absent for trip-only exports). */
  diagnostics: DiagnosticData | null
  /** Metadata from the export. */
  meta: SessionMeta
  /**
   * Whether the import held a fault-code scan (#384): without one, "no fault codes" cannot be told from "not scanned".
   * Absent = stored before this was recorded.
   */
  dtcScan?: boolean
  /**
   * The scan's own status from its JSON (COMPLETE, PARTIAL, FAILED, CANCELLED, INTERRUPTED, RUNNING); null when the scan
   * states none (an older app, or a scan known from the text file alone). Only COMPLETE lets "no fault codes" be read
   * as none (#384). Absent = stored before this was recorded.
   */
  dtcScanStatus?: string | null
  /**
   * When the fault-code scan finished (the app's `finishedAtMs`: the detail JSON's `dtcScan` block, else the scan
   * JSON's `scan` block; never an export time). Proves that two drive-less sessions are the same one (#384).
   */
  dtcScanFinishedAtMs?: number
  /**
   * The export's manifest says its drive is a saved one (`"drive": "saved"`, a GARAGE export with no drive recording):
   * the fault-code scan and session log beside it are the exporting session's, which can be another connection or day,
   * so they say nothing about this drive. Absent = the drive and the session belong together, as far as the export says.
   */
  savedDrive?: boolean
}

export interface SessionMeta {
  appVersion: string
  firmwareVersion: string
  sessionStart: string
  generatedAt: string
  appBuild?: number
  exportedAt?: number
  /** Export contract version (lib/exportSchema.ts); absent = none stated (rc.7 and earlier). */
  exportSchemaVersion?: number
  /** The later ZIP which supplied this profile, when its schema differs from the original ZIP.
   * Null means the later ZIP did not state a schema; absent means no distinct profile source was recorded. */
  profileExportSchemaVersion?: number | null
  /** Profile parser provenance. True when parsed with schema 4/5 rules, even for a legacy export; absent on older imports/backups. */
  schema4ProfileParsed?: true
}

// ── Trip ──

/** One row of the app's knock table (openrs_knock_csv_v2); null = no reading in that cell. */
export interface KnockEvent {
  ts: number
  /** Legacy kr_deg research value. Sign, units and event identity are unverified (#824). */
  krDeg: number
  rpm: number | null
  /** Boost, gauge psi, by [boostSource]; null when the app had no reading. */
  boostPsi: number | null
  iatC: number | null
  throttlePct: number | null
  gear: number | null
  lat: number | null
  lng: number | null
  /** Legacy label only. Cylinder assignments are unverified and 4 was withdrawn (#222). */
  cylinder: number | null
  boostSource: BoostSource | null
}

export interface TripData {
  points: TripPoint[]
  summary: TripSummary
  /** Structured profile from drive_profile_*.json (rc.3+). */
  profile?: DriveProfile
  /** Thermal start→peak→end (from profile JSON). */
  thermalProgression?: ThermalProgression
  /** User-placed bookmarks during recording (from profile JSON). */
  bookmarks?: Bookmark[]
  /**
   * The drive's own knock table (#416 ticket 8), one entry per row. Absent: the import had no knock table for this drive
   * (#337). With or without rows, knock is not checked.
   */
  knockEvents?: KnockEvent[]
  /** Pre-computed mode timeline segments (from profile JSON). */
  canonicalModeTimeline?: ModeTimelineEntry[]
  /** Lap data (from profile JSON, when available). */
  laps?: Lap[]
  /** Performance runs (from profile JSON, when available). */
  perfRuns?: PerfRun[]
}

export interface TripPoint {
  ts: number         // epoch ms
  lat: number
  lng: number
  /** null = no current reading at the point (#722: an empty cell; never 0 for "none"). The same for latG, longG, the wheel
   *  speeds, brakePressure and steeringAngle. Exports from before #722 always hold a value. */
  rpm: number | null
  /** Gauge psi, or null when the point has no reading (#207 — never 0 for "none"). */
  boostPsi: number | null
  /** Which measurement boostPsi is (lib/boost.ts); null / absent = source not recorded (older exports). */
  boostSource?: BoostSource | null
  /** km/h, or null when the point has no current speed reading (#515: an empty speed_kph — never 0 for "none"). */
  speedKph: number | null
  coolantC: number
  oilTempC: number
  rduTempC: number
  ptuTempC: number
  ambientC: number
  latG: number | null
  longG: number | null
  fuelPct: number
  wheelSpeedFL: number | null
  wheelSpeedFR: number | null
  wheelSpeedRL: number | null
  wheelSpeedRR: number | null
  driveMode: string
  awdTorqueL: number
  awdTorqueR: number
  gear: string
  throttlePct: number
  tirePressLF: number
  tirePressRF: number
  tirePressLR: number
  tirePressRR: number
  tireTempLF: number
  tireTempRF: number
  tireTempLR: number
  tireTempRR: number
  brakePressure: number | null
  steeringAngle: number | null
  raceReady: boolean
  /**
   * Barometric pressure, kPa absolute (#416 ticket 6); null = no reading at this point. Absent on points stored before
   * Sapphire read it: the drive then says it was not read, never "no reading".
   */
  baroKpa?: number | null
  /**
   * TIP actual and the PCM's boost target, kPa absolute, and wastegate duty, % (#416 ticket 7); null = no fresh reading at
   * this point. Absent when the export has no such column, or the drive was stored before Sapphire read them.
   */
  tipActualKpa?: number | null
  boostTargetKpa?: number | null
  wgdcPct?: number | null
}

export interface TripSummary {
  /** #229. Missing on earlier imports. Applies only to this drive, including its saved peaks. */
  oilPtuMapping?: import('../lib/oilPtuMapping').OilPtuMapping
  distanceKm: number
  /**
   * Where distanceKm comes from (#284): 'recorded' = the app's own figure from the export's profile (nothing counted
   * across a pause or a link loss); 'estimate' = the sum of straight lines between GPS points, gaps included.
   * Absent = imported before the source was kept: a point sum (lib/distance.ts treats it as an estimate).
   */
  distanceSource?: 'recorded' | 'estimate'
  durationMs: number
  fuelUsedL: number
  avgSpeedKph: number
  peakRpm: number
  /** Null when the drive has no boost reading. */
  peakBoostPsi: number | null
  /** Source of the peak; null / absent = not recorded (older exports). */
  peakBoostSource?: BoostSource | null
  /** Android boost rule the drive was recorded under (absent = older drive, no provenance). */
  boostPolicy?: string
  peakLatG: number
  peakLongG: number
  peakSpeedKph: number
  peakCoolantC: number
  peakOilTempC: number
  avgRpm: number
  avgFuelEconomy: number
  modeBreakdown: Record<string, number>  // mode → seconds
  peakEvents: PeakEvent[]
}

export interface PeakEvent {
  type: string
  value: number
  ts: number
  lat: number
  lng: number
  /** Boost peaks: the measurement (one peak per source). */
  source?: BoostSource | null
}

// ── Profile JSON (drive_profile_*.json) ──

export interface DriveProfile {
  version: number
  drive: DriveProfileSummary
  peaks: ProfilePeak[]
  thermalProgression: ThermalProgression
  /**
   * The export's thermal record (#315): limits per profile segment, per-sensor peaks, TEMP flags. Absent = imported
   * before Sapphire read it; an export without one reads as basis 'none'.
   */
  thermalRecord?: ThermalRecord
  modeTimeline: ModeTimelineEntry[]
  bookmarks: Bookmark[]
}

export interface DriveProfileSummary {
  startTime: number
  endTime: number
  distanceKm: number
  avgSpeedKph: number
  maxSpeedKph: number
  peakRpm: number
  /** Null when absent: a drive recorded under a boost rule with no reading has no peak. */
  peakBoostPsi: number | null
  peakBoostSource?: BoostSource | null
  boostPolicy?: string
  peakLateralG: number
  peakOilTempC: number
  peakCoolantTempC: number
  fuelUsedL: number
  tags: string
  /** Fuel economy averages (when Android export includes them). */
  avgFuelL100km?: number
  avgFuelMpg?: number
}

export interface ProfilePeak {
  type: 'RPM' | 'BOOST' | 'LATERAL_G' | 'SPEED'
  value: number
  lat: number
  lng: number
  timestampMs: number
  source?: BoostSource | null
}

export interface ThermalProgression {
  oil: ThermalCurve
  coolant: ThermalCurve
  rdu?: ThermalCurve
  ptu?: ThermalCurve
}

export interface ThermalCurve {
  startC: number
  peakC: number
  endC: number
}

export interface ModeTimelineEntry {
  mode: string
  startMs: number
  endMs: number
}

export interface Bookmark {
  timestamp: number
  lat: number
  lng: number
  label: string
  speedKph: number | null
  rpm: number | null
  /** Older exports only — current ones omit it (a bookmark stores no boost source). */
  boostPsi?: number
  /** ms since the drive's start. Absent in exports made before observer notes. */
  relMs?: number
  /** "observer_note": what a person in the car marked or typed, not a measurement. Absent in older exports. */
  kind?: string
}

// ── Lap & Performance (stubs for T5 Android gap-fill) ──

export interface Lap {
  lapNumber: number
  lapTimeMs: number
  peakRpm?: number
  peakBoostPsi?: number
  peakLateralG?: number
  peakSpeedKph?: number
}

export interface PerfRun {
  type: string        // "0-60" | "0-100"
  /** The 0–60 mph time, whatever the type (#441). */
  timeMs: number
  /** The 0–100 mph time, present when the run reached it (#441). */
  timeTo100Ms?: number
  launchRpm?: number
  peakBoostPsi?: number
  densityAltFt?: number
  ambientTempC?: number
}

// ── Diagnostics ──

export interface DiagnosticData {
  canInventory: CanFrame[]
  fpsTimeline: FpsSample[]
  sessionEvents: SessionEvent[]
  decodeTrace: DecodeEntry[]
  probeResults: ProbeResult[]
  dtcResults: DtcEntry[]
  nrcSuppression?: NrcSuppression[]
  /** rc.8 exports (#253). Undefined = the export recorded none; never the same as an empty inventory. */
  didInventory?: DidInventory
  /**
   * false: the import held no diagnostic detail file, only fault codes, so there is no session log (#384); absent: the
   * log came from the detail file (or the record was stored before this was kept).
   */
  sessionLog?: false
  /** The session's length from the detail JSON's `meta.sessionDurationMs` (#384: part of a drive-less session's proof). */
  sessionDurationMs?: number
}

/** Mode 22 requests of one session, per module and DID, as the app counted them (#253). */
export interface DidInventory {
  rows: DidInventoryRow[]
  /** Counts for DIDs past the app's row limit: not listed. */
  overflow: number
  /** Rows of the export this Sapphire could not read: left out, not shown as zeros. */
  unreadable: number
}

export interface DidInventoryRow {
  module: string          // "PCM" | "BCM" | ...
  responseId: string      // CAN response ID, 3 hex digits ("7E8")
  did: string             // 4 hex digits ("033E")
  sent: number
  positive: number
  nrcAttributed: number
  /** Time of the last positive reply since the session start. Absent = no positive reply (not 0). */
  lastPositiveRelMs?: number
}

export interface DtcEntry {
  module: string      // "PCM" | "BCM" | "ABS" | "AWD" | "PSCM"
  code: string        // e.g. "P0101"
  status: string      // the app's DtcStatus: "ACTIVE" | "PENDING" | "PERMANENT" | "UNKNOWN" (JSON), or its label "Active" … (text)
  description: string
  severity?: string   // "CRITICAL" | "WARNING" | "INFO" | "UNKNOWN"
  fullCode?: string  // Base code plus the matching failure type from DTC JSON
  freezeFrame?: FreezeFrame
}

export interface FreezeFrame {
  recordNumber: number
  identifierCount?: number
  dataLength?: number
  entries: FreezeFrameEntry[] // Legacy research data. No verified RS field layout.
}

export interface FreezeFrameEntry {
  did: string
  label: string
  value: string
}

export interface NrcSuppression {
  did: string
  nrcCode: number
  nrcName: string
  firstSeenMs: number
  suppressedAfterCount: number
}

export interface CanFrame {
  id: string          // hex, e.g. "0x090"
  count: number
  changed: boolean
  firstHex: string
  lastHex: string
  samples: string[]
}

export interface FpsSample {
  ts: number
  fps: number
}

export interface SessionEvent {
  ts: number
  type: string        // "error" | "session" | "slcan" | "firmware" | "dm_cmd"
  message: string
}

export interface DecodeEntry {
  ts: number
  canId: string
  rawHex: string
  decoded: string
  issue: string
}

export interface ProbeResult {
  module: string
  did: string
  status: string      // "ok" | "negative" | "timeout"
  responseHex: string
  description: string
}
