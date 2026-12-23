import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, cleanup, waitFor, act, fireEvent, screen, within } from '@testing-library/react'
import type { Session } from './types/session'

// #416 ticket 7: Engine, a drive's view of boost control. The whole App over an in-memory IndexedDB; what is checked is
// what the page shows (jsdom has no canvas, so the drawing itself is scripts/chart-check's). The drive's points are an
// invented-data copy of a real openrs_csv_v2 export's shape: TIP actual and target (kPa absolute) and WGDC each polled
// on its own, so a point can carry one without the other. Invented data only, dated 2096.

vi.mock('./components/charts/GpsMap', () => ({ GpsMap: () => null }))

const T0 = new Date(2096, 10, 12, 18, 0).getTime()
function drive(id: string, name: string, startOffsetMs = 0): Session {
  const t0 = T0 + startOffsetMs
  // 3rd gear: 0:00–0:03, target 200 kPa; 4th gear: 0:04–0:05, target 240 kPa; baro 100 kPa throughout
  const engine = [
    { gear: '3', tipActualKpa: 190, boostTargetKpa: 200, wgdcPct: 40 },
    { gear: '3', tipActualKpa: null, boostTargetKpa: 200, wgdcPct: null },
    { gear: '3', tipActualKpa: 205, boostTargetKpa: null, wgdcPct: 45 },
    { gear: '3', tipActualKpa: 196, boostTargetKpa: 200, wgdcPct: 50 },
    { gear: '4', tipActualKpa: 220, boostTargetKpa: 240, wgdcPct: 96 },
    { gear: '4', tipActualKpa: 230, boostTargetKpa: 240, wgdcPct: null },
  ]
  const points = engine.map((e, i) => ({
    ts: t0 + i * 1000, lat: 10 + id.charCodeAt(0) / 1000, lng: 20 + i / 1000, speedKph: 60 + i, rpm: 4000 + 100 * i,
    boostPsi: null, coolantC: 90, oilTempC: 95, driveMode: 'Sport', baroKpa: 100, ...e,
  }))
  return {
    id, name, importedAt: t0 + 3_600_000, tags: [],
    trip: { points: points as never,
      summary: { distanceKm: 1, distanceSource: 'recorded', durationMs: 5000, fuelUsedL: 0, avgSpeedKph: 42, peakRpm: 3000,
        peakBoostPsi: null, peakLatG: 0, peakLongG: 0, peakSpeedKph: 44, peakCoolantC: 90, peakOilTempC: 95, avgRpm: 3000,
        avgFuelEconomy: 0, modeBreakdown: {}, peakEvents: [] } },
    diagnostics: null,
    meta: { appVersion: '2.2.7', firmwareVersion: 'unknown', sessionStart: new Date(t0).toISOString(), generatedAt: '' },
  }
}

function memoryStorage(): Storage {
  const m = new Map<string, string>()
  return {
    get length() { return m.size }, clear: () => m.clear(), getItem: (k) => m.get(k) ?? null,
    setItem: (k, v) => { m.set(k, String(v)) }, removeItem: (k) => { m.delete(k) }, key: (i) => [...m.keys()][i] ?? null,
  }
}
async function seed(sessions: Session[]) {
  vi.resetModules()
  const storage = await import('./lib/storage')
  await storage.storeImported(sessions)
  storage.closeStorage()
}
/** Fresh modules and the App at [hash]: a reload. */
async function boot(hash = '') {
  cleanup()
  window.history.replaceState(null, '', `/${hash}`)
  vi.resetModules()
  const { default: App } = await import('./App')
  render(<App />)
}

beforeEach(() => {
  vi.stubGlobal('localStorage', memoryStorage())
  localStorage.setItem('sapphire_whats_new_seen', 'slice-3')     // no dialog over the page
  ;(globalThis as { indexedDB: IDBFactory }).indexedDB = new IDBFactory()
})
afterEach(() => { cleanup(); vi.unstubAllGlobals(); window.history.replaceState(null, '', '/') })



const rowOf = (gear: string) => screen.getByRole('rowheader', { name: gear }).closest('tr')!
const cells = (gear: string) => [...rowOf(gear).querySelectorAll('td')].map((c) => c.textContent)

describe('#416 ticket 7: Engine', () => {
  it('opens from the drive: actual against target and wastegate duty, the measurement named beside them', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a')
    const views = await screen.findByRole('navigation', { name: 'Views of this drive' }, { timeout: 3000 })
    expect(within(views).getAllByRole('button').map((b) => b.textContent)).toEqual(['Overview', 'Engine', 'Readings', 'More charts', 'Diagnostics'])
    await act(async () => { fireEvent.click(within(views).getByRole('button', { name: 'Engine' })) })
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a/engine'))
    expect(await screen.findByRole('figure', { name: 'TIP against target (PSI)' }, { timeout: 3000 })).toBeInTheDocument()
    expect(screen.getByRole('figure', { name: 'Wastegate duty (%)' })).toBeInTheDocument()
    expect(screen.getByText(/TIP 0x033E, the pressure before the throttle, against the PCM's boost target/)).toBeInTheDocument()
    expect(screen.getByText(/gauge pressure against the measured barometric pressure/)).toBeInTheDocument()
  })

  it('the boost sweep: a row per gear with peak boost, average against target and peak commanded duty', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/engine')
    expect(await screen.findByRole('table', { name: /Boost sweep by gear, whole drive/ }, { timeout: 3000 })).toBeInTheDocument()
    expect(screen.getByRole('columnheader', { name: /Peak commanded duty/ })).toBeInTheDocument()
    // 3rd: samples at 0:00 and 0:03 (the others lack a target or an actual); peak 196 − 100 = 96 kPa = 13.9 psi;
    // short by (10 + 4) / 2 = 7 kPa = 1.0 psi; wastegate at most 50 %
    expect(cells('3rd')).toEqual(['13.9 PSI', '1.0 PSI short', '50 %', '2'])
    // 4th: 220 and 230 against 240; peak 130 kPa = 18.9 psi; short by 15 kPa = 2.2 psi; 96 % reached
    expect(cells('4th')).toEqual(['18.9 PSI', '2.2 PSI short', '96 % · high', '2'])
  })

  it('the sweep follows the range', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/engine?range=0-3000')
    expect(await screen.findByRole('table', { name: /Boost sweep by gear, 0:00 – 0:03/ }, { timeout: 3000 })).toBeInTheDocument()
    expect(screen.queryByRole('rowheader', { name: '4th' })).toBeNull()
    expect(cells('3rd')[3]).toBe('2')
  })

  it('does not claim a pressure reference when the pressure columns are empty', async () => {
    const d = drive('a', 'Invented loop')
    for (const p of d.trip!.points) { p.tipActualKpa = null; p.boostTargetKpa = null; p.baroKpa = null }
    await seed([d])
    await boot('#/drive/a/engine')
    expect(await screen.findByText(/No sample with boost asked for/)).toBeInTheDocument()
    expect(screen.queryByText(/measured barometric pressure/)).toBeNull()
  })

  it('a field the export does not carry: its card stays in place and says why', async () => {
    const d = drive('a', 'Invented loop')
    for (const p of d.trip!.points) { delete p.tipActualKpa; delete p.boostTargetKpa; delete p.wgdcPct }   // an export without the columns
    await seed([d])
    await boot('#/drive/a/engine')
    const pressure = await screen.findByRole('figure', { name: 'TIP against target (PSI)' }, { timeout: 3000 })
    expect(pressure.textContent).toContain('This import has no TIP actual or boost target')
    expect(screen.getByRole('figure', { name: 'Wastegate duty (%)' }).textContent).toContain('This import has no wastegate duty')
    expect(screen.getByText(/No sample with boost asked for/)).toBeInTheDocument()
  })
})
