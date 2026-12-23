import { describe, it, expect } from 'vitest'
import JSZip from 'jszip'
import { importZip } from './import'

// #416 ticket 6: what Overview reads from a drive export that the import used to drop. The drive CSV's baro_kpa
// (absolute kPa; empty when the app had no fresh reading) and a performance run's timeTo100Ms (#441: the 0–100 time is
// its own field; timeMs is always the 0–60 time). Invented values only.

async function zipOf(files: Record<string, string>): Promise<File> {
  const zip = new JSZip()
  for (const [n, c] of Object.entries(files)) zip.file(n, c)
  return new File([await zip.generateAsync({ type: 'blob' })], 'export.zip', { type: 'application/zip' })
}
const HEADER = 'timestamp_ms,lat,lng,speed_kph,rpm,boost_psi,boost_source,baro_kpa'

describe('#416 ticket 6: barometric pressure from the drive CSV', () => {
  it('each point keeps its baro_kpa; an empty cell is no reading (null), never 0', async () => {
    const csv = ['# openrs_csv_v2', HEADER, '1000000,50,19,0,800,0,CAN_0F8,98.4', '1001000,50,19,0,800,0,CAN_0F8,', '1002000,50,19,0,800,0,CAN_0F8,98.6'].join('\n')
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csv }))
    expect(s.trip!.points.map((p) => p.baroKpa)).toEqual([98.4, null, 98.6])
  })

  it('accepts only decimal absolute barometer readings in the Android range', async () => {
    const rows = ['0', '59.9', '60', '96.5', '115', '115.1', '97junk', '0x61'].map((v, i) =>
      String(1000000 + i * 1000) + ',50,19,0,800,0,CAN_0F8,' + v)
    const csv = ['# openrs_csv_v2', HEADER, ...rows].join('\n')
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csv }))
    expect(s.trip!.points.map((p) => p.baroKpa)).toEqual([null, null, 60, 96.5, 115, null, null, null])
  })

  it('an export without the column has no reading on any point (null), so the drive says it has none', async () => {
    const csv = ['timestamp_ms,lat,lng,speed_kph,rpm', '1000000,50,19,0,800', '1001000,50,19,0,800'].join('\n')
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csv }))
    expect(s.trip!.points.map((p) => p.baroKpa)).toEqual([null, null])
  })
})

describe('#416 ticket 6, #441: a performance run keeps its 0–100 time apart from its 0–60 time', () => {
  it('timeTo100Ms is read; timeMs stays the 0–60 time', async () => {
    const csv = ['# openrs_csv_v2', HEADER, '1000000,50,19,0,800,0,CAN_0F8,98.4', '1001000,50,19,0,800,0,CAN_0F8,98.4'].join('\n')
    const profile = JSON.stringify({ version: 2, drive: { startTime: 1000000, endTime: 1001000 }, peaks: [],
      perfRuns: [{ type: '0-100', timeMs: 4800, timeTo100Ms: 11900, launchRpm: 4000 }, { type: '0-60', timeMs: 5100 }] })
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csv, 'drive_profile_20261029_120000.json': profile }))
    expect(s.trip!.perfRuns).toEqual([
      { type: '0-100', timeMs: 4800, timeTo100Ms: 11900, launchRpm: 4000, peakBoostPsi: undefined, densityAltFt: undefined, ambientTempC: undefined },
      { type: '0-60', timeMs: 5100, timeTo100Ms: undefined, launchRpm: undefined, peakBoostPsi: undefined, densityAltFt: undefined, ambientTempC: undefined },
    ])
  })
})
