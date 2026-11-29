// An invented drive for scripts/chart-check (#416 ticket 5): [minutes] of 1 Hz points in the app's drive CSV layout,
// made from the committed rc6 fixture's header and first row, written as a ZIP holding that one CSV. No real data.
import { readFile, writeFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
const JSZip = createRequire(import.meta.url)('jszip')

export async function inventedDriveZip(out, minutes = 60) {
  const csv = await readFile(new URL('../../src/lib/__fixtures__/android-export-rc6/1-track/drive_20261026_120000.csv', import.meta.url), 'utf8')
  const lines = csv.split('\n')
  const header = lines[1], h = header.split(','), row = lines[2].split(',')
  const at = (k) => h.indexOf(k)
  const rows = []
  let v = 0, seed = 7
  const rnd = () => ((seed = (seed * 16807) % 2147483647) / 2147483647)
  for (let i = 0; i < minutes * 60; i++) {
    const r = [...row]
    v = Math.max(0, Math.min(190, v + (rnd() - 0.48) * 6 + 2 * Math.sin(i / 90)))
    r[at('timestamp_ms')] = String(1700000001000 + i * 1000)
    r[at('lat')] = (51.5 + Math.sin(i / 600) * 0.05).toFixed(6)
    r[at('lng')] = (-0.12 + Math.cos(i / 600) * 0.08).toFixed(6)
    r[at('speed_kph')] = v.toFixed(2)
    r[at('rpm')] = String(Math.round(900 + v * 28 + rnd() * 300))
    r[at('boost_psi')] = (v > 60 ? rnd() * 22 : rnd() * 3).toFixed(3)
    rows.push(r.join(','))
  }
  const zip = new JSZip()
  zip.file('drive_20261026_120000.csv', [lines[0], header, ...rows].join('\n') + '\n')
  await writeFile(out, await zip.generateAsync({ type: 'nodebuffer' }))
}
