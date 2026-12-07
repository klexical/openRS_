import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, afterEach } from 'vitest'
import JSZip from 'jszip'
import { importLoadedZip } from './import'
import { storeImported, closeStorage } from './storage'

// #708: the app's two new export screens, built here file by file as the app writes them (staging's
// DiagnosticExporter.export and shareDrive, with ExportSet's three sets). No file format changes, but the same drive now
// arrives in different ZIPs: TRIP's "A drive" carries no diagnostics, "Car check" no drive, "Everything" both (the old
// default), and GARAGE's "Export logs" a drive still being recorded beside crash records. Sapphire reads each shape and
// keeps old exports as they were. Invented data only: every ZIP is built here, with invented times and coordinates.

const TS = '20960101_120000'   // invented export stamp
const T0 = 4_000_000_000_000   // invented time (2096)
const CSV = `# openrs_csv_v2\ntimestamp_ms,lat,lng,speed_kph,rpm\n${T0},10,20,40,3000\n${T0 + 1000},10.001,20,42,3200\n${T0 + 2000},10.002,20,44,3400`
const GPX = '<?xml version="1.0"?><gpx version="1.1"><trk><trkseg><trkpt lat="10" lon="20"/></trkseg></trk></gpx>'
const SUMMARY = 'Drive summary\nApp Version: 2.2.7-invented\n'
const PROFILE = JSON.stringify({ drive: { peakRpm: 6100, tags: 'Invented' } })
const KNOCK = '# openrs_knock_csv_v2\ntimestamp_ms,kr_deg,rpm,cylinder\n' + `${T0 + 1000},1.5,3200,1`
const DIAG_SUMMARY = 'openRS_ diagnostic summary\nApp Version: 2.2.7-invented\n'
/** The detail JSON's `dtcScan` block as DiagnosticReportBuilder.dtcScanJson writes it; {"status":"NONE"} = no scan. */
const scanBlock = (status: string, codeCount: number) => status === 'NONE' ? { status } : {
  status, source: 'MANUAL', finishedAtMs: T0 + 30_000, codeCount, modulesAnswered: 2, modulesTotal: 2, modules: { PCM: 'OK', BCM: 'OK' },
}
const detailWith = (scan: object) => JSON.stringify({
  meta: { app: 'openRS_', appVersion: '2.2.7-invented', generatedAt: TS, sessionDurationMs: 60_000 },
  dtcScan: scan,
  canFrameInventory: {}, fpsTimeline: [], decodeTrace: [],
  sessionEvents: [
    { relMs: 0, type: 'SESSION', message: 'Started' }, { relMs: 1000, type: 'STATE', message: 'Connected' },
    { relMs: 30_000, type: 'DTC', message: 'Scan finished' },
  ],
})
const DETAIL = detailWith(scanBlock('COMPLETE', 1))
const SLCAN = 'invented log line\n'
const DTC_TXT = '─── PCM ───────────────\nP0101  [STORED]  Invented fault'
const DTC_JSON = JSON.stringify({ scan: { status: 'COMPLETE' }, codes: [{ module: 'PCM', code: 'P0101', status: 'STORED', description: 'Invented fault' }] })
const CRASH = JSON.stringify({ snapshots: [{ rpm: 0 }] })
const RACECHRONO = 'Time (s),Speed (m/s)\n0,11\n1,12'
const TRACKADDICT = 'Time,Lap\n0,1\n1,1'

/** The manifest as the app writes it: typed rows for the files it added through addEntry (crash records are not listed). */
function manifest(files: Record<string, string>): string {
  const type = (n: string) =>
    n.startsWith('diagnostic_summary_') ? 'diagnostic_summary'
      : n.startsWith('diagnostic_detail_') ? 'diagnostic_detail'
        : n.startsWith('slcan_log_') ? 'slcan_log'
          : n.startsWith('drive_profile_') ? 'drive_profile'
            : n.startsWith('drive_summary_') ? 'drive_summary'
              : n.endsWith('.gpx') ? 'drive_gpx'
                : n.includes('knock') ? 'knock_csv'
                  : n.startsWith('drive_') ? 'drive_csv'
                    : n.startsWith('dtc_scan_') && n.endsWith('.json') ? 'dtc_json'
                      : n.startsWith('dtc_scan_') ? 'dtc_text' : 'unknown'
  return JSON.stringify({
    version: 1, exportSchemaVersion: 1, app: 'openRS_', appVersion: '2.2.7-invented', appBuild: 1, exportedAt: T0,
    files: Object.keys(files).filter((n) => !n.startsWith('crash_telemetry_')).map((name) => ({ name, type: type(name) })),
  })
}

function zipOf(files: Record<string, string>): JSZip {
  const zip = new JSZip()
  for (const [name, text] of Object.entries(files)) zip.file(name, text)
  zip.file('manifest.json', manifest(files))
  return zip
}

async function load(files: Record<string, string>) {
  const notes: string[] = []
  const sessions = await importLoadedZip(zipOf(files), `openrs_${TS}.zip`, notes)
  return { sessions, notes }
}

// ExportSet's files, by component (DRIVE_FILES, CAR_CHECK_FILES, LAP_TIMER_FILES), as shareDrive names them
const DRIVE_FILES = {
  [`drive_${TS}.gpx`]: GPX, [`drive_${TS}.csv`]: CSV, [`drive_summary_${TS}.txt`]: SUMMARY,
  [`drive_profile_${TS}.json`]: PROFILE, [`drive_knock_${TS}.csv`]: KNOCK,
}
const CAR_CHECK_FILES = {
  [`diagnostic_summary_${TS}.txt`]: DIAG_SUMMARY, [`diagnostic_detail_${TS}.json`]: DETAIL,
  [`slcan_log_${TS}.log`]: SLCAN, [`dtc_scan_${TS}.txt`]: DTC_TXT,
}
const LAP_TIMER_FILES = { [`drive_racechrono_${TS}.csv`]: RACECHRONO, [`drive_trackaddict_${TS}.csv`]: TRACKADDICT }

describe('#708 TRIP "Choose what\'s included": each set imports', () => {
  it('"A drive": the drive, its profile and knock table, and no diagnostics or fault-code scan', async () => {
    const { sessions, notes } = await load(DRIVE_FILES)
    expect(sessions).toHaveLength(1)
    const s = sessions[0]
    expect(s.trip!.points).toHaveLength(3)
    expect(s.trip!.summary.peakRpm).toBe(6100)          // the profile's figure, so the profile was read
    expect(s.trip!.knockEvents).toHaveLength(1)
    expect(s.diagnostics).toBeNull()
    expect(s.dtcScan).toBe(false)                       // no scan in this set: "not checked", never "no codes"
    expect(notes).toEqual([])
  })

  it('"Car check": no drive; the session log and the scan\'s code', async () => {
    const { sessions, notes } = await load(CAR_CHECK_FILES)
    expect(sessions).toHaveLength(1)
    const s = sessions[0]
    expect(s.trip).toBeNull()
    expect(s.diagnostics!.sessionEvents.length).toBeGreaterThan(0)
    expect(s.diagnostics!.dtcResults.map((e) => e.code)).toEqual(['P0101'])
    expect(s.dtcScan).toBe(true)
    expect(notes).toEqual([])
  })

  it('"Everything" with the lap-timer formats: one drive (the lap-timer CSVs are not drives) and its diagnostics', async () => {
    const { sessions } = await load({ ...DRIVE_FILES, ...CAR_CHECK_FILES, ...LAP_TIMER_FILES })
    expect(sessions).toHaveLength(1)
    const s = sessions[0]
    expect(s.trip!.points).toHaveLength(3)
    expect(s.trip!.summary.peakRpm).toBe(6100)
    expect(s.diagnostics!.dtcResults.map((e) => e.code)).toEqual(['P0101'])
    expect(s.dtcScan).toBe(true)
  })

  it('"A drive" with the lap-timer formats picks the drive CSV wherever the lap-timer CSVs sit', async () => {
    const { sessions } = await load({ ...LAP_TIMER_FILES, ...DRIVE_FILES })
    expect(sessions).toHaveLength(1)
    expect(sessions[0].trip!.points).toHaveLength(3)
  })
})

describe('#708 GARAGE "Export logs": every row\'s file imports', () => {
  const LOG = { [`diagnostic_summary_${TS}.txt`]: DIAG_SUMMARY, [`diagnostic_detail_${TS}.json`]: DETAIL, [`slcan_log_${TS}.log`]: SLCAN }

  it('all rows ready: the drive being recorded, the session knock log, the scan, crash records and a DID probe', async () => {
    const { sessions, notes } = await load({
      ...LOG,
      [`drive_${TS}.gpx`]: GPX, [`drive_${TS}.csv`]: CSV, [`drive_summary_${TS}.txt`]: SUMMARY,
      [`drive_knock_session_${TS}.csv`]: KNOCK,
      [`crash_telemetry_${TS}.json`]: CRASH,
      [`dtc_scan_${TS}.txt`]: DTC_TXT, [`dtc_scan_${TS}.json`]: DTC_JSON,
      'did_probe_pcm_1.csv': 'did,response\n0x0304,invented',
    })
    expect(sessions).toHaveLength(1)                     // the session knock log and crash record are not drives
    const s = sessions[0]
    expect(s.trip!.points).toHaveLength(3)
    expect(s.trip!.knockEvents ?? []).toEqual([])        // the session knock log covers the connection, not the drive
    expect(s.dtcScan).toBe(true)
    expect(s.dtcScanStatus).toBe('COMPLETE')
    expect(s.diagnostics!.dtcResults.map((e) => e.code)).toEqual(['P0101'])
    expect(notes).toEqual([])
  })

  it('only the log ready (no drive, no scan, no crash): a session-only entry, fault codes "not checked"', async () => {
    // GARAGE with no scan this session: the detail's block is {"status":"NONE"} and no dtc_scan file is written
    const { sessions } = await load({ ...LOG, [`diagnostic_detail_${TS}.json`]: detailWith(scanBlock('NONE', 0)) })
    expect(sessions).toHaveLength(1)
    expect(sessions[0].trip).toBeNull()
    expect(sessions[0].diagnostics!.sessionEvents.length).toBeGreaterThan(0)
    expect(sessions[0].dtcScan).toBe(false)
  })
})

describe('#708: TRIP sets write no dtc_scan JSON, so the scan\'s state comes from the detail\'s dtcScan block', () => {
  const carCheck = (scan: object, dtcTxt?: string) => ({
    [`diagnostic_summary_${TS}.txt`]: DIAG_SUMMARY, [`diagnostic_detail_${TS}.json`]: detailWith(scan),
    ...(dtcTxt !== undefined ? { [`dtc_scan_${TS}.txt`]: dtcTxt } : {}),
  })

  it('a complete scan with no codes (the app writes no dtc_scan file then) reads as checked, none found', async () => {
    const s = (await load(carCheck(scanBlock('COMPLETE', 0)))).sessions[0]
    expect(s.dtcScan).toBe(true)
    expect(s.dtcScanStatus).toBe('COMPLETE')
    expect(s.diagnostics!.dtcResults).toEqual([])
    const stored = await storeImported([s])
    expect(stored.stored[0].warnings.faultCodes).toBe('none')
    closeStorage()
    ;(globalThis as { indexedDB: IDBFactory }).indexedDB = new IDBFactory()
  })

  it('a complete scan whose codes are all in the ZIP keeps its status', async () => {
    const s = (await load(carCheck(scanBlock('COMPLETE', 1), DTC_TXT))).sessions[0]
    expect(s.dtcScanStatus).toBe('COMPLETE')
    expect(s.diagnostics!.dtcResults.map((e) => e.code)).toEqual(['P0101'])
  })

  it('a scan whose code count differs from the codes in the ZIP never reads as "none found"', async () => {
    for (const files of [carCheck(scanBlock('COMPLETE', 2), DTC_TXT), carCheck(scanBlock('COMPLETE', 1))]) {
      const s = (await load(files)).sessions[0]
      expect(s.dtcScan).toBe(true)
      expect(s.dtcScanStatus).toBeNull()
    }
  })

  it('a partial scan is a scan, not a clean one', async () => {
    const s = (await load(carCheck(scanBlock('PARTIAL', 0)))).sessions[0]
    expect(s.dtcScan).toBe(true)
    expect(s.dtcScanStatus).toBe('PARTIAL')
  })

  it('"NONE" (no scan this session), or a detail with no dtcScan block: not checked, as before', async () => {
    expect((await load(carCheck(scanBlock('NONE', 0)))).sessions[0].dtcScan).toBe(false)
    const old = (await load({ [`diagnostic_detail_${TS}.json`]: JSON.stringify({ sessionEvents: [] }) })).sessions[0]
    expect(old.dtcScan).toBe(false)
    expect(old.dtcScanStatus).toBeNull()
  })

  it('a dtc_scan JSON (GARAGE\'s export) still wins over the detail block', async () => {
    const s = (await load({ ...carCheck(scanBlock('PARTIAL', 1), DTC_TXT), [`dtc_scan_${TS}.json`]: DTC_JSON })).sessions[0]
    expect(s.dtcScanStatus).toBe('COMPLETE')
  })
})

describe('a file this Sapphire does not know yet (a later export part, such as research-run results)', () => {
  it('is left out; the rest of the export imports', async () => {
    const files = { ...DRIVE_FILES, 'research_run_20960101_120000.json': '{"steps":[]}' }
    const zip = zipOf(files)
    const m = JSON.parse(await zip.file('manifest.json')!.async('string'))
    m.files = m.files.map((f: { name: string; type: string }) => f.name.startsWith('research_run_') ? { ...f, type: 'research_run' } : f)
    zip.file('manifest.json', JSON.stringify(m))
    const sessions = await importLoadedZip(zip, 'invented.zip')
    expect(sessions).toHaveLength(1)
    expect(sessions[0].trip!.points).toHaveLength(3)
  })
})

describe('#708: the same drive in two sets fills in, and is never stored twice', () => {
  afterEach(() => {
    closeStorage()
    ;(globalThis as { indexedDB: IDBFactory }).indexedDB = new IDBFactory()
  })

  it('"A drive" first, then "Everything": the stored drive gains the session log and the scan', async () => {
    const first = await storeImported((await load(DRIVE_FILES)).sessions)
    expect(first.stored).toHaveLength(1)
    const again = await storeImported((await load({ ...DRIVE_FILES, ...CAR_CHECK_FILES })).sessions)
    expect(again.stored).toEqual([])
    expect(again.alreadyImported).toHaveLength(1)
    expect(again.alreadyImported[0].existingId).toBe(first.stored[0].id)
    expect([...again.alreadyImported[0].filled].sort()).toEqual(['fault-code scan', 'session log'])
  })

  it('"Everything" first, then "A drive": nothing new, nothing replaced', async () => {
    const first = await storeImported((await load({ ...DRIVE_FILES, ...CAR_CHECK_FILES })).sessions)
    const again = await storeImported((await load(DRIVE_FILES)).sessions)
    expect(again.stored).toEqual([])
    expect(again.alreadyImported).toEqual([{ name: first.stored[0].name, existingId: first.stored[0].id, filled: [] }])
  })

  it('"Car check" alone is stored as its own session-only entry, and only once', async () => {
    const first = await storeImported((await load(CAR_CHECK_FILES)).sessions)
    expect(first.stored).toHaveLength(1)
    expect(first.stored[0].hasDrive).toBe(false)
    const again = await storeImported((await load(CAR_CHECK_FILES)).sessions)
    expect(again.stored).toEqual([])
  })
})
