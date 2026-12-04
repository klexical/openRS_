// The sample drive behind the Drives page's "Try a sample drive" (#843): made-up data, never from a car. A drive CSV in
// the app's layout (the same columns as the committed rc6 export fixture), written into a ZIP and handed to the normal
// import, so the sample is stored and opened exactly like a real export. Seeded, so every visitor gets the same drive,
// and a second import is recognised as the same drive. The route is invented; the time is a fixed invented one.
import JSZip from 'jszip'

/** The name the Drives page gives the sample once it is stored. */
export const SAMPLE_DRIVE_NAME = 'Sample drive (made-up data)'
export const SAMPLE_FILE_NAME = 'sample-drive.zip'

const HEADER = 'timestamp_ms,lat,lng,speed_kph,rpm,gear,boost_psi,coolant_c,oil_c,ambient_c,rdu_c,ptu_c,fuel_pct,' +
  'tire_press_lf_psi,tire_press_rf_psi,tire_press_lr_psi,tire_press_rr_psi,tire_temp_lf_c,tire_temp_rf_c,tire_temp_lr_c,' +
  'tire_temp_rr_c,wheel_fl_kph,wheel_fr_kph,wheel_rl_kph,wheel_rr_kph,lateral_g,longitudinal_g,brake_pressure,' +
  'steering_angle,throttle_pct,drive_mode,race_ready,tip_actual_kpa,boost_target_kpa,wgdc_pct'
const BASE = '1700000001000,51.507400,-0.127800,30.00,1800,,0.000,85.0,90.0,-99.0,50.0,60.0,-1.0,-1.0,-1.0,-1.0,-1.0,' +
  '-99.0,-99.0,-99.0,-99.0,0.00,0.00,0.00,0.00,0.0000,0.0000,0.0,0.0,0.0,Normal,false,0.00,0.00,0.0'
const T0 = 1_700_000_001_000

/** The sample's CSV: [minutes] of 1 Hz points. */
export function sampleDriveCsv(minutes = 25): string {
  const h = HEADER.split(','), row = BASE.split(',')
  const at = (k: string) => h.indexOf(k)
  const rows: string[] = []
  let v = 0, seed = 7
  const rnd = () => ((seed = (seed * 16807) % 2147483647) / 2147483647)
  for (let i = 0; i < minutes * 60; i++) {
    const r = [...row]
    v = Math.max(0, Math.min(190, v + (rnd() - 0.48) * 6 + 2 * Math.sin(i / 90)))
    r[at('timestamp_ms')] = String(T0 + i * 1000)
    r[at('lat')] = (51.5 + Math.sin(i / 600) * 0.05).toFixed(6)
    r[at('lng')] = (-0.12 + Math.cos(i / 600) * 0.08).toFixed(6)
    r[at('speed_kph')] = v.toFixed(2)
    r[at('rpm')] = String(Math.round(900 + v * 28 + rnd() * 300))
    r[at('boost_psi')] = (v > 60 ? rnd() * 22 : rnd() * 3).toFixed(3)
    const target = v > 60 ? 140 + v * 0.6 : 98, actual = target - 6 + rnd() * 10
    r[at('gear')] = String(Math.min(6, 1 + Math.floor(v / 32)))
    r[at('boost_target_kpa')] = rnd() < 0.5 ? target.toFixed(2) : '0.00'
    r[at('tip_actual_kpa')] = rnd() < 0.5 ? actual.toFixed(2) : '0.00'
    r[at('wgdc_pct')] = rnd() < 0.55 ? (v > 60 ? 30 + v * 0.3 : 5).toFixed(1) : '-1.0'
    rows.push(r.join(','))
  }
  return ['# openrs_csv_v2', HEADER, ...rows].join('\n') + '\n'
}

/** The sample as the ZIP file an import takes. */
export async function sampleDriveFile(): Promise<File> {
  const zip = new JSZip()
  zip.file('drive_20231114_221321.csv', sampleDriveCsv())
  return new File([await zip.generateAsync({ type: 'blob' })], SAMPLE_FILE_NAME, { type: 'application/zip' })
}
