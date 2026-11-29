import { describe, it, expect } from 'vitest'
import JSZip from 'jszip'
import { importZip } from './import'

// #416 ticket 7: what Engine reads from the drive CSV. The shape is an invented-data copy of a real openrs_csv_v2 export
// (2026-11-22, 53 min): TIP actual and the boost target are kPa absolute, written 0.00 (or, from #523, empty) when the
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
