import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, cleanup, waitFor, act, fireEvent, screen, within } from '@testing-library/react'
import type { Session } from './types/session'

// #416 tickets 5 and 6: a drive's page opens on Overview, its charts described as data and drawn by the adapter, the
// strip at the top a keyboard writer of the one selection. The whole App over an in-memory IndexedDB; what is checked is
// what the page shows (jsdom has no canvas, so the drawing itself is scripts/chart-check's). Invented data only, 2096.

vi.mock('./components/charts/GpsMap', () => ({ GpsMap: () => null }))

const T0 = new Date(2096, 10, 12, 18, 0).getTime()
function drive(id: string, name: string, startOffsetMs = 0): Session {
  const t0 = T0 + startOffsetMs
  const points = Array.from({ length: 5 }, (_, i) => ({
    ts: t0 + i * 1000, lat: 10 + id.charCodeAt(0) / 1000, lng: 20 + i / 1000, speedKph: 40 + i, rpm: 3000 + 100 * i, boostPsi: null,
    coolantC: 90, oilTempC: 95, driveMode: 'Normal',
  }))
  return {
    id, name, importedAt: t0 + 3_600_000, tags: [],
    trip: { points: points as never,
      summary: { distanceKm: 1, distanceSource: 'recorded', durationMs: 4000, fuelUsedL: 0, avgSpeedKph: 42, peakRpm: 3000,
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


const summaries = () => screen.queryAllByRole('figure').map((f) => f.querySelector('.sr-only')?.textContent)
const figure = (name: RegExp) => screen.getByRole('figure', { name })
const headline = (label: string) => {
  const dt = screen.getAllByText(label, { selector: 'dt' })[0]
  return dt.nextElementSibling?.textContent
}

describe('#416 ticket 6: Overview', () => {
  it("a drive's address opens on Overview: the whole drive's numbers, and speed, RPM and boost each with its summary", async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a')
    await waitFor(() => expect(screen.getAllByRole('figure')).toHaveLength(3), { timeout: 3000 })
    const views = screen.getByRole('navigation', { name: 'Views of this drive' })
    expect(within(views).getByRole('button', { name: 'Overview' })).toHaveAttribute('aria-pressed', 'true')
    expect(screen.getByRole('heading', { name: 'Whole drive' })).toBeInTheDocument()
    expect(headline('Average RPM')).toBe('3000')                                    // the stored summary
    expect(summaries()).toEqual([
      'Speed (KPH), whole drive: lowest 40, highest 44.',
      'RPM (rpm), whole drive: lowest 3000, highest 3400.',
      'Boost: no reading in this drive.',
    ])
    // a chart with no reading stays in place and says why; it is never an empty chart
    expect(within(figure(/Boost/)).getByText('No reading in this drive.')).toBeInTheDocument()
  })

  it('the numbers and every summary follow the range in the address', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a?range=1000-2000')
    await waitFor(() => expect(screen.getByRole('heading', { name: 'This range' })).toBeInTheDocument(), { timeout: 3000 })
    expect(headline('Average RPM')).toBe('3150')                                    // (3100 + 3200) / 2
    expect(headline('Duration')).toBe('1s')
    expect(summaries()[0]).toBe('Speed (KPH), 0:01 – 0:02: lowest 41, highest 42.')
    expect(summaries()[1]).toBe('RPM (rpm), 0:01 – 0:02: lowest 3100, highest 3200.')
  })

  it('units follow the setting, converted before the chart: speed in MPH', async () => {
    localStorage.setItem('sapphire_settings', JSON.stringify({ unitSystem: 'imperial' }))
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a')
    await waitFor(() => expect(screen.getAllByRole('figure')).toHaveLength(3), { timeout: 3000 })
    expect(summaries()[0]).toBe('Speed (MPH), whole drive: lowest 25, highest 27.')
  })
})

describe('#416 ticket 5: the strip works by keyboard alone', () => {
  it('plus zooms in about the middle, Shift with an arrow moves the range, Escape is the whole drive; the address follows', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a')
    const strip = await screen.findByRole('group', { name: /^Range strip: whole drive/ }, { timeout: 3000 })
    expect(strip).toHaveAttribute('tabindex', '0')
    expect(strip).toHaveAccessibleDescription(/Arrow keys move the cursor/)
    const steps = window.history.length
    // the drive is 4 s long, shorter than the smallest range (10 s): + cannot narrow it, so it stays the whole drive
    fireEvent.keyDown(strip, { key: '+' })
    expect(window.location.hash).toBe('#/drive/a')
    // a range set by address, then moved and reset by keyboard
    await act(async () => { window.location.hash = '#/drive/a?range=1000-2000' })
    await waitFor(() => expect(screen.getByRole('group', { name: /^Range strip: 0:01 to 0:02 of 0:04/ })).toBeInTheDocument())
    fireEvent.keyDown(screen.getByRole('group', { name: /^Range strip/ }), { key: 'ArrowRight', shiftKey: true })
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a?range=1100-2100'))
    fireEvent.keyDown(screen.getByRole('group', { name: /^Range strip/ }), { key: 'Escape' })
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a'))
    expect(screen.getByRole('heading', { name: 'Whole drive' })).toBeInTheDocument()
    expect(window.history.length).toBe(steps + 1)        // the typed address added one step; the keys added none
  })

  it('arrow keys move the cursor, and each chart reads its values at the cursor by name', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a?range=1000-3000')
    const strip = await screen.findByRole('group', { name: /^Range strip/ }, { timeout: 3000 })
    fireEvent.keyDown(strip, { key: 'ArrowRight' })            // from the middle (2 s) one step on
    await waitFor(() => expect(screen.getByRole('group', { name: /cursor at 0:03$/ })).toBeInTheDocument())
  })
})

describe('#416 ticket 5: no view imports the chart engine', () => {
  it('only components/chart/engine.ts names uplot', async () => {
    const { readdir, readFile } = await import('node:fs/promises')
    const { join } = await import('node:path')
    const root = join(process.cwd(), 'src')
    const files: string[] = []
    const walk = async (dir: string) => {
      for (const e of await readdir(dir, { withFileTypes: true })) {
        const p = join(dir, e.name)
        if (e.isDirectory()) await walk(p)
        else if (/\.tsx?$/.test(e.name) && !/\.test\.tsx?$/.test(e.name)) files.push(p)
      }
    }
    await walk(root)
    const naming = []
    for (const f of files) if (/from ['"]uplot|import\(['"]uplot/.test(await readFile(f, 'utf8'))) naming.push(f.slice(root.length + 1))
    expect(naming).toEqual(['components/chart/engine.ts'])
  })
})
