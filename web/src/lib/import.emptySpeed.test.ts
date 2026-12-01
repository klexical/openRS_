import { describe, it, expect } from 'vitest'
import JSZip from 'jszip'
import { importZip } from './import'
import { tripChartData } from './readings'
import { pointColor } from './mapColors'
import { normalizePoints } from './compare'
import { gForceSamples } from './gforce'
import { colors } from '../styles/tokens'

// #515 export → import contract: from #515 the app's drive CSV writes speed_kph empty for a point recorded while no
// current 0x130 speed frame had arrived (the speed was stale or never received). That is no reading, never 0 km/h: the
// point keeps no speed, charts draw a gap, the map dims it, and the drive's average and top speed leave it out. A
// genuine 0.00 (the car standing) stays 0. Only modules that existed before the fix are imported, so this file also
// runs against the previous build (failing-before evidence).

async function zipOf(files: Record<string, string>): Promise<File> {
  const zip = new JSZip()
  for (const [n, c] of Object.entries(files)) zip.file(n, c)
  return new File([await zip.generateAsync({ type: 'blob' })], 'export.zip', { type: 'application/zip' })
}

const HEADER = 'timestamp_ms,lat,lng,speed_kph,rpm,lateral_g'
const csvOf = (rows: string[]) => ['# openrs_csv_v2', HEADER, ...rows].join('\n')
const rows = [
  '1000000,50.0000,19.0000,0.00,780,0.00',   // standing: a genuine 0
  '1001000,50.0001,19.0001,50.00,3100,0.10',
  '1002000,50.0002,19.0002,,2900,0.20',      // no current 0x130: no speed
  '1003000,50.0003,19.0003,,2800,0.00',
  '1004000,50.0004,19.0004,70.00,2500,0.30',
]

describe('empty speed_kph through import (#515)', () => {
  it('an empty speed_kph is no reading, not 0; a genuine 0 stays', async () => {
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csvOf(rows) }))
    expect(s.trip!.points.map((p) => p.speedKph)).toEqual([0, 50, null, null, 70])
  })

  it('summary: average and top speed come from points with a speed only', async () => {
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csvOf(rows) }))
    const sum = s.trip!.summary
    expect(sum.avgSpeedKph).toBeCloseTo(40, 9)      // (0 + 50 + 70) / 3, not / 5
    expect(sum.peakSpeedKph).toBe(70)
    expect(sum.peakEvents.filter((e) => e.type === 'speed').map((e) => e.value)).toEqual([70])
  })

  it('charts draw a gap, the map dims the point, compare leaves it out, the G plot takes it as not moving', async () => {
    const s = await importZip(await zipOf({ 'drive_20261029_120000.csv': csvOf(rows) }))
    const pts = s.trip!.points
    expect(tripChartData(pts).map((r) => r.speedKph)).toEqual([0, 50, null, null, 70])
    expect(pointColor(pts[2], 'speed')).toBe(colors.dim)
    expect(pointColor(pts[0], 'speed')).toBe(colors.ok)
    expect(normalizePoints(pts).map((p) => p.speedKph)).toEqual([0, 50, null, null, 70])
    // point 3 has no lateral G and no speed: not a moving sample
    expect(gForceSamples(pts).map((p) => p.latG)).toEqual([0.1, 0.2, 0.3])
  })

  it('a drive with no speed at all has 0 average and top speed and no speed peak', async () => {
    const csv = csvOf(['1000000,50,19,,800,0.1', '1001000,50.001,19,,800,0.1'])
    const sum = (await importZip(await zipOf({ 'drive_20261029_120000.csv': csv }))).trip!.summary
    expect(sum.avgSpeedKph).toBe(0)
    expect(sum.peakSpeedKph).toBe(0)
    expect(sum.peakEvents.some((e) => e.type === 'speed')).toBe(false)
  })
})
