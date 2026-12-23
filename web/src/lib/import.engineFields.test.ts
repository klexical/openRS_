import { describe, it, expect } from 'vitest'
import { boostSweep } from './boostControl'
import JSZip from 'jszip'
import { importZip } from './import'

// #416 ticket 7: what Engine reads from the drive CSV. The shape is an invented-data copy of a real openrs_csv_v2 export:
// TIP actual and the boost target are kPa absolute, written 0.00 (or, from #523, empty) when the
// app had no fresh decode at the point; WGDC is written -1 (or empty) then, and 0 is a reading. Each is polled on its
// own, so a point can carry one and not the other. Invented values only.

async function zipOf(csv: string): Promise<File> {
  const zip = new JSZip()
  zip.file('drive_20991122_134311.csv', csv)
  return new File([await zip.generateAsync({ type: 'blob' })], 'export.zip', { type: 'application/zip' })
}
const HEADER = 'timestamp_ms,lat,lng,speed_kph,rpm,gear,boost_psi,throttle_pct,drive_mode,race_ready,' +
  'tip_actual_kpa,boost_target_kpa,wgdc_pct,boost_source,baro_kpa'

describe('#416 ticket 7: TIP actual, boost target and wastegate duty from the drive CSV', () => {
  it('a fresh reading is kept; 0.00 or an empty cell is no reading; WGDC -1 is no reading and 0 is one', async () => {
    const csv = ['# openrs_csv_v2 oil_ptu_mapping=not_recorded', HEADER,
      '1000000,50,19,80,4200,3,12.000,95.0,Sport,false,180.50,182.00,35.0,TIP_033E,98.5',
      '1001000,50,19,80,4200,3,,95.0,Sport,false,0.00,181.00,-1.0,NONE,98.5',
      '1002000,50,19,80,4200,3,,95.0,Sport,false,179.00,0.00,0.0,TIP_033E,98.5',
      '1003000,50,19,80,4200,3,,95.0,Sport,false,,,,NONE,98.5',
    ].join('\n')
    const pts = (await importZip(await zipOf(csv))).trip!.points
    expect(pts.map((p) => p.tipActualKpa)).toEqual([180.5, null, 179, null])
    expect(pts.map((p) => p.boostTargetKpa)).toEqual([182, 181, null, null])
    expect(pts.map((p) => p.wgdcPct)).toEqual([35, null, 0, null])
  })

  it('keeps both sides of 95% distinct and separates missing, out-of-range and zero duty', async () => {
    const duty = ['94.9981689453125', '95.001220703125', '', '0.0', '100.1']
    const csv = [HEADER, ...duty.map((value, i) =>
      [1000000 + i * 1000, 50, 19, 80, 4200, i + 1, 12, 95, 'Sport', false, 180, 182, value, 'MANIFOLD', 98.5].join(','))].join('\n')
    const pts = (await importZip(await zipOf(csv))).trip!.points
    expect(pts.map((p) => p.wgdcPct)).toEqual([94.9981689453125, 95.001220703125, null, 0, null])
    expect(boostSweep(pts).map((r) => r.highDuty)).toEqual([false, true, null, false, null])
  })

  it('does not accept a numeric prefix as pressure and retains genuine vacuum', async () => {
    const csv = [HEADER,
      '1000000,50,19,80,4200,3,12psi,95.0,Sport,false,180kPa,182.00junk,35.0,MANIFOLD,98.5',
      '1001000,50,19,80,4200,3,-9.4,95.0,Sport,false,180.50,182.00,35.0,MANIFOLD,98.5',
    ].join('\n')
    const pts = (await importZip(await zipOf(csv))).trip!.points
    expect(pts.map((p) => [p.boostPsi, p.tipActualKpa, p.boostTargetKpa])).toEqual([
      [null, null, null], [-9.4, 180.5, 182],
    ])
  })

  it('an export without the columns leaves them out, so Engine can say the export does not carry them', async () => {
    const csv = ['timestamp_ms,lat,lng,speed_kph,rpm', '1000000,50,19,0,800', '1001000,50,19,0,800'].join('\n')
    const pts = (await importZip(await zipOf(csv))).trip!.points
    for (const p of pts) {
      expect('tipActualKpa' in p).toBe(false)
      expect('boostTargetKpa' in p).toBe(false)
      expect('wgdcPct' in p).toBe(false)
    }
  })
})

it('does not turn malformed duty into a command or infer zero from hex', async () => {
  const cells = ['95junk', '0xFF', '95.0oops', '3e1', '0.0030517578125']
  const csv = [HEADER, ...cells.map((d, i) =>
    [1000000 + i * 1000, 50, 19, 80, 4200, i + 1, 12, 95, 'Sport', false, 180, 182, d, 'MANIFOLD', 98.5].join(','))].join('\n')
  const pts = (await importZip(await zipOf(csv))).trip!.points
  expect(pts.map((p) => p.wgdcPct)).toEqual([null, null, null, null, 0.0030517578125])
  expect(boostSweep(pts).map((r) => r.highDuty)).toEqual([null, null, null, null, false])
})
