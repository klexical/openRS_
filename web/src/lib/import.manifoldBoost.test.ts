import { describe, it, expect } from 'vitest'
import JSZip from 'jszip'
import { importZip } from './import'
import { tripChartData } from './readings'
import { overviewCharts } from './chartSpec'
import { pointColor } from './mapColors'
import { boostLabel, pressureTitle, primaryBoostSource, sourceName } from './boost'
import { colors } from '../styles/tokens'

// #846: the Android app's boost rule boost-v4-manifold records every reading with source MANIFOLD (manifold boost:
// CAN 0x0F8 byte 5 above 0, vacuum from MAP 0xF40B − baro, so a value can be negative). Sapphire must keep the source,
// name it plain BOOST, and draw it as its own series, never "source not recorded".

async function zipOf(files: Record<string, string>): Promise<File> {
  const zip = new JSZip()
  for (const [n, c] of Object.entries(files)) zip.file(n, c)
  return new File([await zip.generateAsync({ type: 'blob' })], 'export.zip', { type: 'application/zip' })
}

const HEADER = 'timestamp_ms,lat,lng,speed_kph,rpm,boost_psi,boost_source,baro_kpa'
const csv = ['# openrs_csv_v2', HEADER,
  '1000000,50.0000,19.0000,0.0,780,-9.600,MANIFOLD,96.50',     // idle vacuum
  '1001000,50.0001,19.0001,30.0,3100,12.300,MANIFOLD,96.50',   // under boost
  '1002000,50.0002,19.0002,35.0,2900,,NONE,96.50',             // no reading
  '1003000,50.0003,19.0003,40.0,2500,0.000,MANIFOLD,96.50',    // genuine 0
].join('\n')

describe('manifold boost through import (#846)', () => {
  it('keeps the MANIFOLD source on each point and the peak; vacuum stays negative, no reading stays null', async () => {
    const s = await importZip(await zipOf({ 'drive_20261204_120000.csv': csv }))
    const pts = s.trip!.points
    expect(pts.map((p) => p.boostPsi)).toEqual([-9.6, 12.3, null, 0])
    expect(pts.map((p) => p.boostSource ?? null)).toEqual(['MANIFOLD', 'MANIFOLD', null, 'MANIFOLD'])
    expect(s.trip!.summary.peakBoostPsi).toBe(12.3)
    expect(s.trip!.summary.peakBoostSource).toBe('MANIFOLD')
    expect(primaryBoostSource(pts)).toBe('MANIFOLD')
  })

  it('names it plain BOOST everywhere, never "source not recorded"', () => {
    expect(boostLabel('MANIFOLD')).toBe('BOOST')
    expect(sourceName('MANIFOLD')).toBe('BOOST')
    expect(pressureTitle(['boostManifold'])).toBe('Boost')
  })

  it('draws its own series, apart from TIP, CAN 0x0F8 and unsourced values', async () => {
    const pts = (await importZip(await zipOf({ 'drive_20261204_120000.csv': csv }))).trip!.points
    const rows = tripChartData(pts)
    expect(rows.map((r) => r.boostManifold ?? null)).toEqual([-9.6, 12.3, null, 0])
    expect(rows.every((r) => r.boostTip == null && r.boostCan == null && r.boostLegacy == null)).toBe(true)
    const boost = overviewCharts(pts, { unitSystem: 'imperial', boostUnit: 'PSI' }).find((c) => c.id === 'boost')!
    expect(boost.series.map((x) => [x.key, x.label])).toEqual([['boostManifold', 'BOOST']])
  })

  it('the map colours MANIFOLD points when the drive peak is MANIFOLD', async () => {
    const pts = (await importZip(await zipOf({ 'drive_20261204_120000.csv': csv }))).trip!.points
    expect(pointColor(pts[1], 'boost', 'MANIFOLD')).not.toBe(colors.dim)
    expect(pointColor(pts[2], 'boost', 'MANIFOLD')).toBe(colors.dim)
  })
})
