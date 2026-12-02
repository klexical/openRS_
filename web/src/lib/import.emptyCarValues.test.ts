import { describe, it, expect } from 'vitest'
import JSZip from 'jszip'
import { importZip } from './import'
import { tripChartData } from './readings'
import { pointColor } from './mapColors'
import { normalizePoints } from './compare'
import { gForceSamples } from './gforce'
import { colors } from '../styles/tokens'

// #722 export → import contract: from #722 the app's drive CSV writes a car value's cell empty for a point recorded
// while that value's frames had stopped arriving (rpm, the wheel speeds, lateral and longitudinal G, brake pressure,
// steering angle, throttle). That is no reading, never 0: the import accepts the row, the point keeps no value, charts
// draw a gap, and the drive's averages and peaks leave it out. A genuine 0 stays 0. Only modules that existed before the
// fix are imported, so this file also runs against the previous build (failing-before evidence).

async function zipOf(files: Record<string, string>): Promise<File> {
  const zip = new JSZip()
  for (const [n, c] of Object.entries(files)) zip.file(n, c)
  return new File([await zip.generateAsync({ type: 'blob' })], 'export.zip', { type: 'application/zip' })
}

const HEADER = 'timestamp_ms,lat,lng,speed_kph,rpm,wheel_fl_kph,wheel_fr_kph,wheel_rl_kph,wheel_rr_kph,' +
  'lateral_g,longitudinal_g,brake_pressure,steering_angle,throttle_pct'
const csvOf = (rows: string[], header = HEADER) => ['# openrs_csv_v2', header, ...rows].join('\n')
const rows = [
  '1000000,50.0000,19.0000,0.00,0,0.00,0.00,0.00,0.00,0.0000,0.0000,0.0,0.0,0.0',          // engine off, standing: genuine 0s
  '1001000,50.0001,19.0001,50.00,3000,50.10,50.20,50.30,50.40,0.4000,0.1000,12.0,-30.0,40.0',
  '1002000,50.0002,19.0002,50.00,,,,,,,,,,',                                               // the car's frames stopped
  '1003000,50.0003,19.0003,50.00,,,,,,,,,,',
  '1004000,50.0004,19.0004,60.00,5000,60.10,60.20,60.30,60.40,-0.9000,-0.3000,0.0,10.0,80.0',
]
const load = async (csv = csvOf(rows)) => (await importZip(await zipOf({ 'drive_20261029_120000.csv': csv }))).trip!

describe('empty car values through import (#722)', () => {
  it('a row with an empty rpm imports; an empty cell is no reading, a genuine 0 stays', async () => {
    const pts = (await load()).points
    expect(pts.map((p) => p.rpm)).toEqual([0, 3000, null, null, 5000])
    expect(pts.map((p) => p.latG)).toEqual([0, 0.4, null, null, -0.9])
    expect(pts.map((p) => p.longG)).toEqual([0, 0.1, null, null, -0.3])
    expect(pts.map((p) => p.wheelSpeedFL)).toEqual([0, 50.1, null, null, 60.1])
    expect(pts.map((p) => p.wheelSpeedRR)).toEqual([0, 50.4, null, null, 60.4])
    expect(pts.map((p) => p.brakePressure)).toEqual([0, 12, null, null, 0])
    expect(pts.map((p) => p.steeringAngle)).toEqual([0, -30, null, null, 10])
    expect(tripChartData(pts).map((r) => r.throttlePct)).toEqual([0, 40, null, null, 80])
  })

  it('an rpm that is neither a number nor empty is still refused', async () => {
    await expect(load(csvOf(['1000000,50,19,0.00,abc,,,,,,,,,']))).rejects.toThrow(/rpm "abc" is not a number/)
  })

  it('summary: averages and peaks come from points with a reading only', async () => {
    const sum = (await load()).summary
    expect(sum.avgRpm).toBeCloseTo(8000 / 3, 9)     // (0 + 3000 + 5000) / 3, not / 5
    expect(sum.peakRpm).toBe(5000)
    expect(sum.peakLatG).toBe(0.9)
    expect(sum.peakLongG).toBe(0.3)
    expect(sum.peakEvents.filter((e) => e.type === 'rpm').map((e) => [e.value, e.ts])).toEqual([[5000, 1004000]])
    expect(sum.peakEvents.filter((e) => e.type === 'latG').map((e) => [e.value, e.ts])).toEqual([[0.9, 1004000]])
  })

  it('charts draw a gap, the map dims the point, compare and the G plot leave it out', async () => {
    const pts = (await load()).points
    const chart = tripChartData(pts)
    expect(chart.map((r) => r.rpm)).toEqual([0, 3000, null, null, 5000])
    expect(chart.map((r) => r.latG)).toEqual([0, 0.4, null, null, -0.9])
    expect(chart.map((r) => r.wsFL)).toEqual([0, 50.1, null, null, 60.1])
    expect(chart.map((r) => r.brakePressure)).toEqual([0, 12, null, null, 0])
    expect(pointColor(pts[2], 'latG')).toBe(colors.dim)
    expect(pointColor(pts[0], 'latG')).toBe(colors.cyan)
    expect(normalizePoints(pts).map((p) => p.rpm)).toEqual([0, 3000, null, null, 5000])
    expect(normalizePoints(pts).map((p) => p.steeringAngle)).toEqual([0, -30, null, null, 10])
    // points 3 and 4 are moving (50 km/h) but have no lateral G: no dot, never one at 0 g
    expect(gForceSamples(pts).map((p) => p.latG)).toEqual([0.4, -0.9])
  })

  it('a drive with no rpm or G reading at all has 0 figures and no such peak', async () => {
    const sum = (await load(csvOf(['1000000,50,19,10.00,,,,,,,,,,', '1001000,50.001,19,10.00,,,,,,,,,,']))).summary
    expect(sum.avgRpm).toBe(0)
    expect(sum.peakRpm).toBe(0)
    expect(sum.peakLatG).toBe(0)
    expect(sum.peakLongG).toBe(0)
    expect(sum.peakEvents.some((e) => e.type === 'rpm' || e.type === 'latG')).toBe(false)
  })

  it('an export without a column reads as before (0), not as no reading', async () => {
    const pts = (await load(csvOf(['1000000,50,19,10.00,900', '1001000,50.001,19,10.00,950'],
      'timestamp_ms,lat,lng,speed_kph,rpm'))).points
    expect(pts.map((p) => [p.rpm, p.latG, p.wheelSpeedFL, p.brakePressure])).toEqual([[900, 0, 0, 0], [950, 0, 0, 0]])
  })
})
