import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, cleanup, waitFor, fireEvent, screen, within } from '@testing-library/react'
import type { Session } from './types/session'

// #806: Readings, a drive's view of any readings it recorded, charted over time. The whole App over an in-memory
// IndexedDB; what is checked is what the page shows and says (jsdom has no canvas, so the drawing itself is not seen
// here). Invented data only, dated 2096.

vi.mock('./components/charts/GpsMap', () => ({ GpsMap: () => null }))

const T0 = new Date(2096, 10, 12, 18, 0).getTime()
function drive(id: string, name: string): Session {
  // 0:00–0:40 standing, moving from 0:50; Sport from 1:40; oil 10 → 60 °C, coolant 20 → 70 °C; no PTU, RDU or tyre reading
  const points = Array.from({ length: 6 }, (_, i) => ({
    ts: T0 + i * 50_000, lat: 0, lng: 0, speedKph: i === 0 ? 0 : 40 + i, rpm: 1000 + 500 * i, boostPsi: null,
    coolantC: 20 + 10 * i, oilTempC: 10 + 10 * i, rduTempC: -99, ptuTempC: -99, ambientC: -99, latG: 0, longG: 0, fuelPct: -1,
    wheelSpeedFL: 0, wheelSpeedFR: 0, wheelSpeedRL: 0, wheelSpeedRR: 0, awdTorqueL: 0, awdTorqueR: 0, gear: '', throttlePct: -1,
    tirePressLF: -1, tirePressRF: -1, tirePressLR: -1, tirePressRR: -1, tireTempLF: -99, tireTempRF: -99, tireTempLR: -99, tireTempRR: -99,
    brakePressure: 0, steeringAngle: 0, driveMode: i >= 2 ? 'Sport' : 'Normal', raceReady: false,
  }))
  return {
    id, name, importedAt: T0 + 3_600_000, tags: [],
    trip: { points: points as never,
      summary: { distanceKm: 1, distanceSource: 'recorded', durationMs: 250_000, fuelUsedL: 0, avgSpeedKph: 42, peakRpm: 3500,
        peakBoostPsi: null, peakLatG: 0, peakLongG: 0, peakSpeedKph: 45, peakCoolantC: 70, peakOilTempC: 60, avgRpm: 2000,
        avgFuelEconomy: 0, modeBreakdown: {}, peakEvents: [] },
      profile: { version: 1, drive: { startTime: T0 }, peaks: [], modeTimeline: [], bookmarks: [],
        thermalProgression: { oil: { startC: 10, peakC: 60, endC: 60 }, coolant: { startC: 20, peakC: 70, endC: 70 } },
        thermalRecord: { basis: 'profile', flagged: false, sensors: {}, segments: [{ profile: 'street', startOffsetMs: 0, peaksC: {},
          limits: { oil: { warnC: 120, critC: 130, flagThresholdC: 123.5 } } }] } } as never },
    diagnostics: null,
    meta: { appVersion: '2.2.7', firmwareVersion: 'unknown', sessionStart: new Date(T0).toISOString(), generatedAt: '' },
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

const onChart = () => within(screen.getByRole('group', { name: 'On the chart' }))
const pickedOut = () => onChart().getAllByRole('button', { pressed: true }).map((b) => b.textContent)
const cells = (name: RegExp) => [...screen.getByRole('rowheader', { name }).closest('tr')!.querySelectorAll('td')].map((c) => c.textContent)
const summary = () => document.querySelector('.a-readings .sr-only')!.textContent

describe('#806: Readings', () => {
  it('opens from the drive on its first quick set, the first reading picked out, with the saved limits and events named', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a')
    const views = await screen.findByRole('navigation', { name: 'Views of this drive' }, { timeout: 3000 })
    fireEvent.click(within(views).getByRole('button', { name: 'Readings' }))
    expect(await screen.findByRole('heading', { level: 2, name: 'Readings over time' }, { timeout: 3000 })).toBeInTheDocument()
    expect(window.location.hash).toBe('#/drive/a/readings')

    // Warm-up, cut to what the drive recorded (no PTU or RDU); the drive has no boost, AWD torque or tyre reading, so
    // those sets are not offered
    const sets = within(screen.getByRole('group', { name: 'Quick sets' }))
    expect(sets.getAllByRole('button').map((b) => b.textContent)).toEqual(['Warm-up'])
    expect(sets.getByRole('button', { name: 'Warm-up' })).toHaveAttribute('aria-pressed', 'true')
    expect(pickedOut()).toEqual(['Oil'])
    expect(screen.getByText('Oil, Coolant (°C)')).toBeInTheDocument()
    expect(screen.getByText(/Dashed lines: the oil warning and critical limits saved with this drive \(Street profile\)\./)).toBeInTheDocument()
    expect(cells(/^Oil/)).toEqual(['10', '10', '60', '60'])
    expect(cells(/^Coolant/)).toEqual(['20', '20', '70', '70'])
    expect(summary()).toBe('Readings over time, whole drive: Oil (°C) lowest 10, highest 60; Coolant (°C) lowest 20, highest 70. Events: Moves off at 0:50; Sport mode at 1:40.')
  })

  it('a name picks its line out; the list adds and removes readings and holds two kinds at once', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/readings')
    await screen.findByRole('heading', { level: 2, name: 'Readings over time' }, { timeout: 3000 })

    fireEvent.click(onChart().getByRole('button', { name: 'Coolant' }))
    expect(pickedOut()).toEqual(['Coolant'])
    expect(screen.getByText('This drive has no saved coolant limits, so none are drawn.', { exact: false })).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: '+ Add a reading' }))
    const driving = within(screen.getByRole('group', { name: 'Driving' }))
    const engine = within(screen.getByRole('group', { name: 'Engine' }))
    // only what the drive recorded: no lateral G, brake pressure or steering angle (all 0), no boost, no tyres
    expect(driving.getAllByRole('button').map((b) => b.textContent)).toEqual(['Speed'])
    expect(engine.getAllByRole('button').map((b) => b.textContent)).toEqual(['RPM'])
    expect(screen.queryByRole('group', { name: 'Tyres' })).toBeNull()

    fireEvent.click(driving.getByRole('button', { name: 'Speed' }))
    expect(screen.getByText('Oil, Coolant, Speed (°C and KPH)')).toBeInTheDocument()
    expect(cells(/^Speed/)).toEqual(['0', '0', '45', '45'])
    // a third kind waits until one is removed, and the list says why
    expect(engine.getByRole('button', { name: 'RPM' })).toBeDisabled()
    expect(screen.getByText(/The chart holds two kinds of reading at once/)).toBeInTheDocument()
    fireEvent.click(onChart().getByRole('button', { name: 'Remove Speed' }))
    expect(engine.getByRole('button', { name: 'RPM' })).toBeEnabled()

    // removing the picked-out reading picks out the next; removing the last leaves the chart asking for one
    fireEvent.click(onChart().getByRole('button', { name: 'Remove Coolant' }))
    expect(pickedOut()).toEqual(['Oil'])
    fireEvent.click(onChart().getByRole('button', { name: 'Remove Oil' }))
    expect(screen.getByText('Add a reading to chart it.')).toBeInTheDocument()
    expect(screen.queryByRole('table')).toBeNull()
  })

  it('follows the page\'s range, and keeps what was on the chart through a change of view', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/readings?range=100000-200000')
    await screen.findByRole('heading', { level: 2, name: 'Readings over time' }, { timeout: 3000 })
    expect(screen.getByText('In this range (1:40 – 3:20)')).toBeInTheDocument()
    expect(cells(/^Oil/)).toEqual(['30', '30', '50', '50'])
    expect(summary()).toBe('Readings over time, 1:40 – 3:20: Oil (°C) lowest 30, highest 50; Coolant (°C) lowest 40, highest 60. Events: Sport mode at 1:40.')

    fireEvent.click(onChart().getByRole('button', { name: 'Remove Oil' }))
    const views = screen.getByRole('navigation', { name: 'Views of this drive' })
    fireEvent.click(within(views).getByRole('button', { name: 'Engine' }))
    await waitFor(() => expect(screen.queryByRole('heading', { level: 2, name: 'Readings over time' })).toBeNull())
    fireEvent.click(within(views).getByRole('button', { name: 'Readings' }))
    await screen.findByRole('heading', { level: 2, name: 'Readings over time' }, { timeout: 3000 })
    expect(onChart().getAllByRole('button', { name: /^Remove/ }).map((b) => b.getAttribute('aria-label'))).toEqual(['Remove Coolant'])
  })
})
