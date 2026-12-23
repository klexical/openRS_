import { toDriveRecord } from './storage'
import { describe, it, expect } from 'vitest'
import JSZip from 'jszip'
import { importZip, importLoadedZip } from './import'

// #416 ticket 8: a drive's own knock table (android DriveExportBuilder.buildKnockCsv, openrs_knock_csv_v2). The app
// writes it beside the drive CSV only when it caught an event (drive_knock_<ts>.csv; drive_<id>_<ts>_knock.csv in a batch
// export). The session knock log (drive_knock_session_<ts>.csv) covers the whole connection, not the drive, so it is not
// the drive's. Invented values only.

const DRIVE = ['# openrs_csv_v2', 'timestamp_ms,lat,lng,speed_kph,rpm', '1000000,50,19,80,4000', '1001000,50,19,80,4100'].join('\n')
const KNOCK = ['# openrs_knock_csv_v2', 'timestamp_ms,kr_deg,rpm,boost_psi,iat_c,throttle_pct,gear_est,lat,lng,cylinder,boost_source',
  '1000500,1.50,4050,12.10,31.0,96.0,3,50.000100,19.000100,1,TIP_033E',
  '1000900,0.75,4080,,32.0,97.0,3,,,0,'].join('\n')

async function zipOf(files: Record<string, string>): Promise<File> {
  const zip = new JSZip()
  for (const [n, c] of Object.entries(files)) zip.file(n, c)
  return new File([await zip.generateAsync({ type: 'blob' })], 'export.zip', { type: 'application/zip' })
}

describe('#416 ticket 8: the drive\'s knock table', () => {
  it.each([1, 2, 3, 4, 0])('keeps legacy cylinder %i as research only', async (cylinder) => {
    const table = 'timestamp_ms,kr_deg,cylinder\n1000500,2,' + cylinder
    const s = await importZip(await zipOf({ 'drive_20991122_134311.csv': DRIVE, 'drive_knock_20991122_134311.csv': table }))
    expect(s.trip!.knockEvents?.[0]).toMatchObject({ krDeg: 2, cylinder })
    expect(toDriveRecord(s)).toMatchObject({ hasWarnings: false, warnings: { knockEvents: 'not-checked' } })
  })

  it('each row stays with its drive; an empty boost or position is no reading', async () => {
    const s = await importZip(await zipOf({ 'drive_20991122_134311.csv': DRIVE, 'drive_knock_20991122_134311.csv': KNOCK }))
    expect(s.trip!.knockEvents).toEqual([
      { ts: 1000500, krDeg: 1.5, rpm: 4050, boostPsi: 12.1, iatC: 31, throttlePct: 96, gear: 3, lat: 50.0001, lng: 19.0001, cylinder: 1, boostSource: 'TIP_033E' },
      { ts: 1000900, krDeg: 0.75, rpm: 4080, boostPsi: null, iatC: 32, throttlePct: 97, gear: 3, lat: null, lng: null, cylinder: 0, boostSource: null },
    ])
  })

  it('no knock table: the drive has no knock events read (absent, never an empty list)', async () => {
    const s = await importZip(await zipOf({ 'drive_20991122_134311.csv': DRIVE }))
    expect('knockEvents' in s.trip!).toBe(false)
  })

  it('the session knock log and another drive\'s table are not this drive\'s', async () => {
    const s = await importZip(await zipOf({ 'drive_20991122_134311.csv': DRIVE, 'drive_knock_session_20991122_140000.csv': KNOCK,
      'drive_knock_20991121_090000.csv': KNOCK }))
    expect('knockEvents' in s.trip!).toBe(false)
  })

  it('a batch export: each drive takes its own table', async () => {
    const zip = new JSZip()
    zip.file('drive_7_20991122_134311.csv', DRIVE)
    zip.file('drive_7_20991122_134311_knock.csv', KNOCK)
    zip.file('drive_8_20991123_100000.csv', DRIVE.replace(/1000/g, '2000'))
    const [a, b] = await importLoadedZip(await JSZip.loadAsync(await zip.generateAsync({ type: 'uint8array' })), 'batch.zip')
    expect(a.trip!.knockEvents).toHaveLength(2)
    expect(toDriveRecord(a).hasWarnings).toBe(false)
    expect('knockEvents' in b.trip!).toBe(false)
  })
})
