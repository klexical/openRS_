import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, cleanup, waitFor, act, fireEvent, screen, within } from '@testing-library/react'
import { openDB } from 'idb'
import type { Session } from './types/session'

// #416 slice 3: a drive's page. Ticket 1: the page shows the drive its address names, read from the Drive library, from
// the list, from its address, after a reload, and from one drive's address straight to another's. The whole App over an
// in-memory IndexedDB; what is checked is what the page shows. Invented data only, dated 2096.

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
    meta: { appVersion: `2.2.7-${id}`, firmwareVersion: 'unknown', sessionStart: new Date(t0).toISOString(), generatedAt: '' },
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
async function list() {
  const root = await screen.findByRole('region', { name: 'Drives' }, { timeout: 3000 })
  await waitFor(() => expect(root).toHaveAttribute('aria-busy', 'false'), { timeout: 3000 })
  return root
}
const pageName = () => screen.getByRole('heading', { level: 1 }).textContent
/** The drive the open view was drawn from: Overview's app version, which each invented drive ends with its id. */
const NAMES: Record<string, string> = { a: 'Invented loop', b: 'Invented commute' }
const viewName = () => {
  const v = document.querySelector('.a-about span')?.textContent?.match(/^App v2\.2\.7-(\w+)$/)?.[1]
  return v ? NAMES[v] ?? v : null
}
async function shows(name: string) {
  await waitFor(() => { expect(pageName()).toBe(name); expect(viewName()).toBe(name) }, { timeout: 3000 })
}

beforeEach(() => {
  vi.stubGlobal('localStorage', memoryStorage())
  localStorage.setItem('sapphire_whats_new_seen', 'slice-3')     // no dialog over the page
  ;(globalThis as { indexedDB: IDBFactory }).indexedDB = new IDBFactory()
})
afterEach(() => { cleanup(); vi.unstubAllGlobals(); window.history.replaceState(null, '', '/') })

describe('legacy restored drives without export metadata', () => {
  it.each([['engine', 'Boost control'], ['charts', 'More charts'], ['', 'Whole drive']])('opens the direct %s route of a v1 bare backup', async (view, text) => {
    const bare = { id: 'bare', trip: drive('bare', 'unused').trip }
    const db = await openDB('sapphire', 1, { upgrade(d) { d.createObjectStore('sessions', { keyPath: 'id' }) } })
    await db.put('sessions', bare); db.close()
    vi.resetModules()
    const backup = await import('./lib/backup')
    const storage = await import('./lib/storage')
    const saved = await backup.makeBackup()
    storage.closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await backup.restoreBackup(saved.blob)).toMatchObject({ added: 1 })
    storage.closeStorage()
    await boot(`#/drive/bare${view ? '/' + view : ''}`)
    expect(await screen.findByRole('heading', { name: text }, { timeout: 3000 })).toBeInTheDocument()
  })
  it.each([null, undefined, 42].flatMap(summary => [{ summary, action: 'views' }, { summary, action: 'CSV export' }]))(
    'a restored legacy drive keeps $action with summary $summary', async ({ summary, action }) => {
    const old = drive('r', 'Invented r')
    old.trip!.summary = summary as never
    old.meta = null as never
    old.trip!.points[0].oilTempC = 0
    old.trip!.points[1].oilTempC = -99
    await seed([old])
    const backup = await import('./lib/backup')
    const storage = await import('./lib/storage')
    const saved = await backup.makeBackup()
    storage.closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await backup.restoreBackup(saved.blob)).toMatchObject({ added: 1 })
    expect((await storage.loadDrive('r'))!.trip!.summary).toBe(summary)
    storage.closeStorage()
    if (action === 'views') {
      await boot('#/drive/r/readings')
      expect(await screen.findByRole('heading', { name: 'Readings over time' })).toBeInTheDocument()
      expect(screen.getByText(/Oil and PTU mapping unavailable/)).toBeInTheDocument()
      for (const [path, title] of [['engine', 'Boost control'], ['charts', 'More charts'], ['', 'Whole drive']]) {
        await boot(`#/drive/r${path ? '/' + path : ''}`)
        expect(await screen.findByRole('heading', { name: title })).toBeInTheDocument()
        expect(document.body.textContent).not.toContain('NaNs')
      }
      expect(screen.getByText(/No saved summary/)).toBeInTheDocument()
      return
    }
    await boot()
    await list()
    const files: { name: string; blob: Blob }[] = []
    let blob: Blob
    const oldCreate = URL.createObjectURL, oldRevoke = URL.revokeObjectURL
    URL.createObjectURL = vi.fn((b: Blob) => { blob = b; return 'blob:invented' })
    URL.revokeObjectURL = vi.fn()
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      files.push({ name: this.download, blob })
    })
    try {
      fireEvent.click(screen.getByRole('button', { name: 'Actions for Invented r' }))
      await act(async () => { fireEvent.click(screen.getByRole('menuitem', { name: 'Export trip CSV' })) })
      await waitFor(() => expect(files.map(f => f.name)).toEqual(['Invented_r_trip.csv']))
      const rows = (await files[0].blob.text()).split('\n').map(row => row.split(','))
      const oil = rows[0].indexOf('oilTempC'), mapping = rows[0].indexOf('oilPtuMapping')
      expect(rows[1][oil]).toBe('0')
      expect(rows[2][oil]).toBe('')
      expect(rows[1][mapping]).toBe('not_recorded')
    } finally { click.mockRestore(); URL.createObjectURL = oldCreate; URL.revokeObjectURL = oldRevoke }
  }, 20_000)
  it.each([undefined, '  ', 42, '///'])('exports restored bare-v1 data with name %s through both Overview dropdown actions', async name => {
    const bare = { id: 'bare', trip: drive('bare', 'unused').trip, ...(name === undefined ? {} : { name }) }
    const db = await openDB('sapphire', 1, { upgrade(d) { d.createObjectStore('sessions', { keyPath: 'id' }) } })
    await db.put('sessions', bare); db.close()
    vi.resetModules()
    const backup = await import('./lib/backup')
    const storage = await import('./lib/storage')
    const saved = await backup.makeBackup()
    storage.closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await backup.restoreBackup(saved.blob)).toMatchObject({ added: 1 })
    const restored = await storage.loadDrive('bare')
    storage.closeStorage()
    await boot('#/drive/bare')
    expect(await screen.findByRole('heading', { name: 'Whole drive' })).toBeInTheDocument()
    const files: { name: string; blob: Blob }[] = []
    let blob: Blob
    const create = vi.fn((b: Blob) => { blob = b; return 'blob:invented' })
    const oldCreate = URL.createObjectURL, oldRevoke = URL.revokeObjectURL
    URL.createObjectURL = create
    URL.revokeObjectURL = vi.fn()
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      files.push({ name: this.download, blob })
    })
    try {
      for (const label of ['Trip CSV', 'Full JSON']) {
        fireEvent.click(screen.getByRole('button', { name: /Export/ }))
        fireEvent.click(screen.getByRole('button', { name: label }))
      }
      expect(files.map(f => f.name)).toEqual(['drive_bare_trip.csv', 'drive_bare.json'])
      const { sessionCsv } = await import('./lib/export')
      expect(await files[0].blob.text()).toBe(sessionCsv(restored!.trip!))
      expect(JSON.parse(await files[1].blob.text())).toEqual(restored)
    } finally { click.mockRestore(); URL.createObjectURL = oldCreate; URL.revokeObjectURL = oldRevoke }
  }, 15_000)
})

describe('#416 ticket 1: the page shows the drive its address names, read from the Drive library', () => {
  it('from the list, from its address and after a reload: the same drive, in the page and in its view', async () => {
    await seed([drive('a', 'Invented loop'), drive('b', 'Invented commute', -86_400_000)])
    await boot()
    const link = within(await list()).getByRole('link', { name: 'Invented commute' })
    await act(async () => { fireEvent.click(link); window.location.hash = link.getAttribute('href')! })
    await shows('Invented commute')
    expect(window.location.hash).toBe('#/drive/b')

    await boot('#/drive/b')                                    // the address, typed or after a reload
    await shows('Invented commute')
  }, 15_000)                                                   // two boots: under 1 s alone, past 5 s under load (#422)

  it("from one drive's address straight to another's: the second drive, and the first one's view does not stay", async () => {
    await seed([drive('a', 'Invented loop'), drive('b', 'Invented commute', -86_400_000)])
    await boot('#/drive/a')
    await shows('Invented loop')
    const seen: string[] = []
    const watch = new MutationObserver(() => {
      const h1 = document.querySelector('h1')?.textContent
      const shown = viewName()
      if (h1 && shown && h1 !== shown) seen.push(`${h1} / ${shown}`)
    })
    watch.observe(document.body, { childList: true, subtree: true, characterData: true })
    await act(async () => { window.location.hash = '#/drive/b' })
    await shows('Invented commute')
    watch.disconnect()
    expect(seen).toEqual([])                                   // never one drive's page over the other drive's view
    await act(async () => { window.history.back() })
    await shows('Invented loop')
  })

  it('an unknown drive address shows the list with a plain message', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/not-stored-here')
    await list()
    await waitFor(() => expect(screen.getByText('That drive is not stored in this browser.')).toBeInTheDocument())
    expect(window.location.hash).toBe('#/')
  })

  it("today's views still open from the drive", async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a')
    await shows('Invented loop')
    const views = screen.getByRole('navigation', { name: 'Views of this drive' })
    expect(within(views).getAllByRole('button').map((b) => b.textContent)).toEqual(['Overview', 'Engine', 'Readings', 'More charts', 'Diagnostics'])
    fireEvent.click(within(views).getByRole('button', { name: 'More charts' }))
    // the view is in the address (ticket 2): the switch lands with the hash change
    await waitFor(() => expect(within(views).getByRole('button', { name: 'More charts' })).toHaveAttribute('aria-pressed', 'true'))
    expect(await screen.findByRole('heading', { level: 2, name: 'More charts' }, { timeout: 3000 })).toBeInTheDocument()
    fireEvent.click(within(views).getByRole('button', { name: 'Diagnostics' }))
    await waitFor(() => expect(within(views).getByRole('button', { name: 'Diagnostics' })).toHaveAttribute('aria-pressed', 'true'))
    // this invented drive has no diagnostic log: the view says so for this drive (not "No Session Selected")
    expect(await screen.findByRole('heading', { level: 3, name: 'No Diagnostic Data' }, { timeout: 3000 })).toBeInTheDocument()
  })
})

// Ticket 2: one selection holds the page's time range; the address carries the view and the range. Each invented drive
// has five points a second apart (0:00 to 0:04), RPM 3000, 3100, 3200, 3300, 3400, and a stored average RPM of 3000.
const card = (label: string) => screen.getByText(label, { selector: 'dt' }).parentElement!.textContent
const readout = () => screen.getByRole('status', { name: 'Range' }).textContent
const WHOLE_LINE = 'Fuel used and economy are for the whole drive.'

describe('#416 ticket 2: one selection, held in the address', () => {
  it('loading an address restores the view and the range (a reload keeps the place)', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/charts?range=1000-3000')
    expect(await screen.findByRole('heading', { level: 2, name: 'More charts' }, { timeout: 3000 })).toBeInTheDocument()
    expect(readout()).toBe('Range: 0:01 – 0:03 of 0:04')
    expect(screen.getByRole('button', { name: 'Whole drive' })).toBeInTheDocument()
    expect(window.location.hash).toBe('#/drive/a/charts?range=1000-3000')
  })

  it('the summary numbers follow the range; "Whole drive" resets it in one step, in place', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a?range=1000-2000')
    await waitFor(() => expect(card('Average RPM')).toMatch(/^Average RPM3150$/), { timeout: 3000 })   // (3100 + 3200) / 2
    expect(card('Duration')).toBe('Duration1s')
    expect(screen.getByText(WHOLE_LINE)).toBeInTheDocument()
    const steps = window.history.length
    fireEvent.click(screen.getByRole('button', { name: 'Whole drive' }))
    await waitFor(() => expect(card('Average RPM')).toMatch(/^Average RPM3000$/))                  // the stored summary, as before
    expect(readout()).toBe('Range: Whole drive')
    expect(screen.queryByRole('button', { name: 'Whole drive' })).toBeNull()
    expect(screen.queryByText(WHOLE_LINE)).toBeNull()
    expect(window.location.hash).toBe('#/drive/a')
    expect(window.history.length).toBe(steps)                                              // no Back step for a range
  })

  it('a drive stored with the removed aggression score shows no Aggression figure (#790)', async () => {
    const old = drive('a', 'Invented loop')
    Object.assign(old.trip!.summary, { aggressionScore: 64 })
    Object.assign(old.trip!, { aggressionScore: 64 })
    await seed([old])
    await boot('#/drive/a')
    await waitFor(() => expect(card('Average RPM')).toMatch(/^Average RPM3000$/), { timeout: 3000 })
    expect(screen.queryByText('Aggression', { selector: 'dt' })).toBeNull()
    expect(document.body.textContent).not.toMatch(/64 \/ 100/)
  })

  it('a change of view keeps the range and adds a Back step; Back restores the view and the range', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a?range=1000-2000')
    await waitFor(() => expect(card('Average RPM')).toMatch(/3150$/), { timeout: 3000 })
    const views = screen.getByRole('navigation', { name: 'Views of this drive' })
    await act(async () => { fireEvent.click(within(views).getByRole('button', { name: 'More charts' })) })
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a/charts?range=1000-2000'))
    expect(within(views).getByRole('button', { name: 'More charts' })).toHaveAttribute('aria-pressed', 'true')
    expect(readout()).toBe('Range: 0:01 – 0:02 of 0:04')
    await act(async () => { window.history.back() })
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a?range=1000-2000'))
    await waitFor(() => expect(card('Average RPM')).toMatch(/3150$/))
  })

  it('an unknown view or a garbled range: the first view on the whole drive, no message, the address put right in place', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/heat?range=soon')
    const steps = window.history.length
    await shows('Invented loop')                                                           // Overview: the first view
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a'))
    expect(readout()).toBe('Range: Whole drive')
    expect(screen.queryAllByRole('alert')).toEqual([])
    expect(window.history.length).toBe(steps)
  })

  it('a range is clamped to the drive, in the address too; one that covers the drive is the whole drive', async () => {
    await seed([drive('a', 'Invented loop')])
    await boot('#/drive/a/charts?range=2000-90000')
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a/charts?range=2000-4000'), { timeout: 3000 })
    expect(readout()).toBe('Range: 0:02 – 0:04 of 0:04')
    await boot('#/drive/a?range=0-4000')
    await waitFor(() => expect(window.location.hash).toBe('#/drive/a'), { timeout: 3000 })
    expect(readout()).toBe('Range: Whole drive')
  })

  it('another drive opens on its whole drive: the range was the first drive\'s', async () => {
    await seed([drive('a', 'Invented loop'), drive('b', 'Invented commute', -86_400_000)])
    await boot('#/drive/a?range=1000-2000')
    await waitFor(() => expect(card('Average RPM')).toMatch(/3150$/), { timeout: 3000 })
    await act(async () => { window.location.hash = '#/drive/b' })
    await shows('Invented commute')
    expect(readout()).toBe('Range: Whole drive')
    await waitFor(() => expect(card('Average RPM')).toMatch(/^Average RPM3000$/))
  })
})

// #416 ticket 2: while a range is set, thermal progression (a start, peak and end of the whole drive) is left out on More
// charts (the old Trip view). It says so in its own line, not Overview's: its figures that cannot be cut are not Overview's.
const TRIP_LINE = 'Thermal progression, the thermal record and the TPMS card are for the whole drive.'   // #315 names the record too
describe('#416 ticket 2: thermal progression is whole-drive on More charts', () => {
  const thermal = { oil: { startC: 40, peakC: 101, endC: 96 }, coolant: { startC: 35, peakC: 92, endC: 90 } }
  const withThermal = () => { const d = drive('a', 'Invented loop'); d.trip!.thermalProgression = thermal; return d }
  const heading = () => screen.queryByRole('heading', { level: 3, name: 'Thermal Progression' })

  it('More charts, while a range is set: no thermal progression, and its own line, not Overview\'s', async () => {
    await seed([withThermal()])
    await boot('#/drive/a/charts?range=1000-2000')
    expect(await screen.findByRole('heading', { level: 2, name: 'More charts' }, { timeout: 3000 })).toBeInTheDocument()
    expect(heading()).toBeNull()
    expect(screen.getByText(TRIP_LINE)).toBeInTheDocument()
    expect(screen.queryByText(WHOLE_LINE)).toBeNull()
  })

  it('More charts, on the whole drive: thermal progression as before, no line', async () => {
    await seed([withThermal()])
    await boot('#/drive/a/charts')
    expect(await screen.findByRole('heading', { level: 3, name: 'Thermal Progression' }, { timeout: 3000 })).toBeInTheDocument()
    expect(screen.queryByText(WHOLE_LINE)).toBeNull()
    expect(screen.queryByText(TRIP_LINE)).toBeNull()
  })
})
