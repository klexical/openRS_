import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, cleanup, waitFor, act, fireEvent, screen, within } from '@testing-library/react'
import { openDB } from 'idb'
import JSZip from 'jszip'
import type { Session } from './types/session'

// The Drive library delivery, commit 1 (PLAN-drive-library.md, section 4): today's rules about the stored drives, the
// Current drive and the compared drives that no test pinned (found by breaking each one on a copy of main 41784f69 and
// running the whole suite: dev/unpinned-main*.py). Each test pins today's behaviour as it is, before any code moves; a
// "kept:" test pins a difference between writers, or a known defect, that this delivery keeps.
//
// The whole App over an in-memory IndexedDB (fake-indexeddb) and the real storage module, passed through a mock that
// can hold a read back (an IndexedDB request cannot be paused inside its transaction), fail one, or hold "clear all".
// Only the map is stubbed. Invented data only, dated 2096.

const gate = vi.hoisted(() => ({
  hold: new Map<string, Promise<void>>(),
  failLoad: new Set<string>(),
  listHold: null as Promise<void> | null,
  failList: false,
  clearHold: null as Promise<void> | null,
  /** Each held read that has answered (resolved or failed), by id: a test waits for it before it looks. */
  answered: [] as string[],
  /** Each held read that has started, by id: a test waits for it before it moves on. */
  started: [] as string[],
  /** "Clear all" reached the database (and is held there while clearHold is set). */
  clearStarted: false,
  /** Renames that have answered, after the caller's own handling of the answer. */
  renamesAnswered: 0,
}))
vi.mock('./lib/storage', async (importOriginal) => {
  const real = await importOriginal<typeof import('./lib/storage')>()
  return {
    ...real,
    loadDrive: async (id: string) => {
      const held = gate.hold.get(id)
      if (!held) {
        if (gate.failLoad.has(id)) throw new DOMException('invented read failure', 'UnknownError')
        return real.loadDrive(id)
      }
      const answered = gate.answered                                  // this test's record, even if it ends first (#569)
      gate.started.push(id)
      await held
      try {
        if (gate.failLoad.has(id)) throw new DOMException('invented read failure', 'UnknownError')
        return await real.loadDrive(id)
      } finally { setTimeout(() => answered.push(id), 0) }             // after the caller's own .then has run
    },
    listDrives: async () => {
      if (gate.listHold) await gate.listHold
      if (gate.failList) throw new DOMException('invented list failure', 'UnknownError')
      return real.listDrives()
    },
    clearAllDrives: async () => {
      gate.clearStarted = true
      if (gate.clearHold) await gate.clearHold
      return real.clearAllDrives()
    },
    renameDrive: async (...a: Parameters<typeof real.renameDrive>) => {
      try { return await real.renameDrive(...a) } finally { setTimeout(() => { gate.renamesAnswered++ }, 0) }   // after the caller's own .then
    },
  }
})
vi.mock('./components/charts/GpsMap', () => ({ GpsMap: () => null }))

/** A promise the test releases, and its release. */
function held(): [Promise<void>, () => void] {
  let release = () => {}
  const p = new Promise<void>((r) => { release = r })
  return [p, release]
}

const T0 = 4_000_000_000_000
const LOG = [{ ts: 0, type: 'SESSION', message: 'Started' }, { ts: 1000, type: 'STATE', message: 'Connected' }, { ts: 2000, type: 'STATE', message: 'Polling' }]
/** The points of invented drive [n]: whole values, so a CSV of them hashes the same (the same drive). */
const pointsOf = (n: number) => [0, 1, 2].map((i) => ({ ts: T0 + n * 1e7 + i * 1000, lat: 10 + n / 100, lng: 20 + i / 1000, speedKph: 40 + i, rpm: 3000 + i }))
function drive(id: string, n: number, extra: Partial<Session> = {}): Session {
  return {
    id, name: `Invented ${id}`, importedAt: T0 + n, tags: [],
    trip: { points: pointsOf(n) as never, summary: { distanceKm: 1, durationMs: 2000, fuelUsedL: 0, avgSpeedKph: 41, peakRpm: 3002,
      peakBoostPsi: null, peakLatG: 0, peakLongG: 0, peakSpeedKph: 42, peakCoolantC: 90, peakOilTempC: 95, avgRpm: 3001,
      avgFuelEconomy: 0, modeBreakdown: {}, peakEvents: [] } },
    diagnostics: null,
    meta: { appVersion: '2.2.7', firmwareVersion: 'unknown', sessionStart: new Date(T0 + n * 1e7).toISOString(), generatedAt: '' },
    ...extra,
  }
}
/** The same drive [n] as an export ZIP with its session log: importing it fills in a stored copy that has none. */
async function withLogZip(n: number, name = `fill-${n}.zip`): Promise<File> {
  const zip = new JSZip()
  zip.file(`drive_invented_${n}.csv`, ['# openrs_csv_v2', 'timestamp_ms,lat,lng,speed_kph,rpm',
    ...pointsOf(n).map((p) => `${p.ts},${p.lat},${p.lng},${p.speedKph},${p.rpm}`)].join('\n'))
  zip.file('diagnostic_detail_invented.json', JSON.stringify({ sessionEvents: LOG }))
  return new File([await zip.generateAsync({ type: 'blob' })], name, { type: 'application/zip' })
}
/** The same drive [n] as an export ZIP with its profile, which states [peakRpm]: importing it fills in a stored copy that
 * has no profile, and the profile's figure replaces the one worked out from the points (#406). */
async function withProfileZip(n: number, peakRpm: number): Promise<File> {
  const ts = `20961010_1010${String(n).padStart(2, '0')}`
  const zip = new JSZip()
  zip.file(`drive_${ts}.csv`, ['# openrs_csv_v2', 'timestamp_ms,lat,lng,speed_kph,rpm',
    ...pointsOf(n).map((p) => `${p.ts},${p.lat},${p.lng},${p.speedKph},${p.rpm}`)].join('\n'))
  zip.file(`drive_profile_${ts}.json`, JSON.stringify({ drive: { peakRpm } }))
  return new File([await zip.generateAsync({ type: 'blob' })], `profile-${n}.zip`, { type: 'application/zip' })
}
async function newDriveZip(n: number): Promise<File> {
  const zip = new JSZip()
  zip.file(`drive_invented_${n}.csv`, ['# openrs_csv_v2', 'timestamp_ms,lat,lng,speed_kph,rpm',
    ...pointsOf(n).map((p) => `${p.ts},${p.lat},${p.lng},${p.speedKph},${p.rpm}`)].join('\n'))
  return new File([await zip.generateAsync({ type: 'blob' })], `new-${n}.zip`, { type: 'application/zip' })
}

async function seed(sessions: Session[]) {
  vi.resetModules()
  const storage = await import('./lib/storage')
  storage.closeStorage()
  await storage.storeImported(sessions)
  storage.closeStorage()
}
async function boot(hash = '') {
  window.history.replaceState(null, '', `/${hash}`)
  vi.resetModules()
  const { useStore } = await import('./store')
  const storage = await import('./lib/storage')
  const { startImport } = await import('./components/importing/startImport')
  const { default: App } = await import('./App')
  render(<App />)
  return { useStore, storage, startImport }
}
/** A change behind the page's back (another tab, or the database itself): the store is not told. */
async function raw<T>(fn: (db: Awaited<ReturnType<typeof openDB>>) => Promise<T>): Promise<T> {
  const db = await openDB('sapphire')
  try { return await fn(db) } finally { db.close() }
}
const go = async (hash: string) => { await act(async () => { window.location.hash = hash }) }

function memoryStorage(): Storage {
  const m = new Map<string, string>()
  return {
    get length() { return m.size }, clear: () => m.clear(), getItem: (k) => m.get(k) ?? null,
    setItem: (k, v) => { m.set(k, String(v)) }, removeItem: (k) => { m.delete(k) }, key: (i) => [...m.keys()][i] ?? null,
  }
}
beforeEach(async () => {
  // the mock's real storage module outlives vi.resetModules: let go of its connection to the previous test's database
  ;(await import('./lib/storage')).closeStorage()
  vi.stubGlobal('localStorage', memoryStorage())
  // a browser that has seen "What's new" (ticket 09): this file's tests seed earlier drives, which would open it
  localStorage.setItem('sapphire_whats_new_seen', 'slice-3')
  ;(globalThis as { indexedDB: IDBFactory }).indexedDB = new IDBFactory()
  gate.hold.clear(); gate.failLoad.clear(); gate.listHold = null; gate.failList = false; gate.clearHold = null; gate.answered = []; gate.started = []
  gate.clearStarted = false; gate.renamesAnswered = 0
})
afterEach(() => { cleanup(); vi.unstubAllGlobals(); window.history.replaceState(null, '', '/') })

describe('the Current drive (pins, Drive library commit 1)', () => {
  it('U1: a late answer for an earlier drive never becomes the Current drive', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const [hold, release] = held()
    gate.hold.set('a', hold)
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await go('#/drive/a')                                           // a's read waits
    await waitFor(() => expect(gate.started).toContain('a'))
    await go('#/drive/b')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('b'))
    release()
    await waitFor(() => expect(gate.answered).toContain('a'))
    expect(useStore.getState().activeSession?.id).toBe('b')
  })

  it('U6: a new Current drive clears "read failed"', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    gate.failLoad.add('a')
    const err = vi.spyOn(console, 'error').mockImplementation(() => {})
    const { useStore } = await boot('#/drive/a')
    await waitFor(() => expect(useStore.getState().openFailedId).toBe('a'))
    await go('#/drive/b')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('b'))
    err.mockRestore()
    expect(useStore.getState().openFailedId).toBeNull()
  })

  it('U8: "read failed" is set only for the newest request', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const [hold, release] = held()
    gate.hold.set('a', hold)
    gate.failLoad.add('a')
    const err = vi.spyOn(console, 'error').mockImplementation(() => {})
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await go('#/drive/a')
    await waitFor(() => expect(gate.started).toContain('a'))
    await go('#/drive/b')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('b'))
    release()
    await waitFor(() => expect(gate.answered).toContain('a'))
    err.mockRestore()
    expect(useStore.getState().openFailedId).toBeNull()
  })

  it('U9: a failed first read of the list leaves it "not loaded" (no empty state)', async () => {
    gate.failList = true
    const err = vi.spyOn(console, 'error').mockImplementation(() => {})
    const { useStore } = await boot()
    await waitFor(() => expect(err).toHaveBeenCalledWith('[Sapphire] Failed to load drives from IndexedDB:', expect.anything()))
    err.mockRestore()
    expect(useStore.getState().drivesLoaded).toBe(false)
    expect(document.body.textContent).not.toMatch(/Welcome to Sapphire/)
  })

  it('P7: the best-lap fill is skipped while the list is not loaded yet', async () => {
    const laps = drive('l', 1)
    laps.trip!.laps = [{ lapNumber: 1, lapTimeMs: 61_000 }, { lapNumber: 2, lapTimeMs: 59_500 }]
    await seed([laps])
    await raw(async (db) => { const r = await db.get('drives', 'l'); delete r.bestLapMs; await db.put('drives', r) })   // as the earlier build stored it
    const [hold, release] = held()
    gate.listHold = hold
    const { useStore } = await boot('#/drive/l')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('l'))
    expect(await raw((db) => db.get('drives', 'l'))).not.toHaveProperty('bestLapMs')
    release()
    await waitFor(() => expect(useStore.getState().drivesLoaded).toBe(true))
  })

  // The spec review's finding 4 (QA's FINAL at 16706a6): main reads an addressed drive once at first load; the library
  // must too. An already-answered hold only counts the reads; nothing waits.
  it('a first load whose address names a drive reads it once, as main does', async () => {
    await seed([drive('a', 1)])
    gate.hold.set('a', Promise.resolve())
    const { useStore } = await boot('#/drive/a')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('a'), { timeout: 5000 })   // #569: 1 s ran out under load
    await waitFor(() => expect(gate.answered).toEqual(['a']), { timeout: 5000 })   // its answer, and the app's handling of it, are done
    await act(async () => {})                                     // and the render that follows
    expect(gate.started).toEqual(['a'])
  }, 15_000)   // the 5 s wait above fails by its own message before the test's limit (F2)

  it('a drive opened from the list is read once', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    gate.hold.set('b', Promise.resolve())
    const { useStore } = await boot('')
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await go('#/drive/b')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('b'), { timeout: 5000 })   // #569: as above
    await waitFor(() => expect(gate.answered).toEqual(['b']), { timeout: 5000 })   // its answer, and the app's handling of it, are done
    await act(async () => {})                                     // and the render that follows
    expect(gate.started).toEqual(['b'])
  }, 15_000)   // the 5 s wait above fails by its own message before the test's limit (F2)
})

// #569: a held read records its answer in the gate's arrays as they were when the read started. A read still in flight
// when its test ends (a test that failed early under load) used to push into the next test's fresh array, so the next
// "read once" test saw a drive it never opened. Only held reads push, and the second test below holds none.
describe('the gate keeps each test to its own reads (#569)', () => {
  let releaseLate = () => {}
  let firstRecord: string[] = []
  it('a read still held when its test ends', async () => {
    await seed([drive('a', 1)])
    const [hold, release] = held()
    gate.hold.set('a', hold)
    const { useStore } = await boot('#/drive/a')
    await waitFor(() => expect(gate.started).toEqual(['a']))
    expect(useStore.getState().activeSession).toBeNull()
    releaseLate = release                                           // answered only in the next test
    firstRecord = gate.answered
  })

  it('never lands in the next test\'s record', async () => {
    releaseLate()
    await waitFor(() => expect([...firstRecord, ...gate.answered]).toContain('a'))   // the late answer has landed
    expect(gate.answered).toEqual([])
    expect(gate.started).toEqual([])
  })
})

describe('the compared drives (pins, Drive library commit 1)', () => {
  async function compareOf(ids: string[], useStore: Awaited<ReturnType<typeof boot>>['useStore']) {
    await act(async () => { useStore.getState().setCompare(ids) })
  }

  it('U2: a late answer for an earlier Compare never replaces a newer one', async () => {
    await seed([drive('a', 1), drive('b', 2), drive('c', 3)])
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(3))
    const [hold, release] = held()
    gate.hold.set('a', hold)
    await compareOf(['a', 'b'], useStore)                         // waits on a
    await waitFor(() => expect(gate.started).toContain('a'))
    gate.hold.delete('a')
    await compareOf(['b', 'c'], useStore)
    await waitFor(() => expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['b', 'c']))
    release()
    await waitFor(() => expect(gate.answered).toContain('a'))
    expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['b', 'c'])
  })

  it('U3: Compare takes the Current drive already in memory, not a second read', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore } = await boot('#/drive/a')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('a'))
    await compareOf(['a', 'b'], useStore)
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    expect(useStore.getState().compareSessions[0]).toBe(useStore.getState().activeSession)
  })

  it('U4: a compared drive that is no longer stored is left out', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await compareOf(['a', 'gone', 'b'], useStore)
    await waitFor(() => expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['a', 'b']))
  })

  it('U5: no compared ids lets the compared copies go', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await compareOf(['a', 'b'], useStore)
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    await act(async () => { useStore.getState().clearCompare() })
    await waitFor(() => expect(useStore.getState().compareSessions).toEqual([]))
  })

  it('U16: Compare takes at most four drives (the first four ticked)', async () => {
    const { useStore } = await boot()
    await act(async () => { useStore.getState().setCompare(['a', 'b', 'c', 'd', 'e']) })
    expect(useStore.getState().compareSessionIds).toEqual(['a', 'b', 'c', 'd'])
  })

  it('P1 kept: opening Compare again with the same drives reads them again (a change made meanwhile shows)', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore, storage } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await compareOf(['a', 'b'], useStore)
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    await storage.renameDrive('a', 'Renamed behind the page')        // the store is not told
    await compareOf(['a', 'b'], useStore)                          // the same ids, a new pick
    await waitFor(() => expect(useStore.getState().compareSessions[0]?.name).toBe('Renamed behind the page'))
  })

  // Q13 as changed by #416 ticket 3: the drives that did open are kept, from this read only
  it('Q13: a failed read of the compared drives clears the copies already shown; the drive this read opened stays', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await compareOf(['a', 'b'], useStore)
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    const [oldA] = useStore.getState().compareSessions
    gate.failLoad.add('b')
    const err = vi.spyOn(console, 'error').mockImplementation(() => {})
    await compareOf(['a', 'b'], useStore)
    await waitFor(() => expect(useStore.getState().compareFailedIds).toEqual(['b']))           // the read has failed (QA F6b)
    err.mockRestore()
    expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['a'])              // no copy of b it failed to read (Q13)
    expect(useStore.getState().compareSessions[0]).not.toBe(oldA)                            // a is this read's copy, not the old one
  })

  it('K6 kept, with #407: a failed read of newly compared drives shows no figures, and names the drive', async () => {
    await seed([drive('a', 1), drive('b', 2), drive('c', 3), drive('d', 4)])
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(4))
    await act(async () => { useStore.getState().setCompare(['a', 'b']); useStore.getState().setCompareOpen(true) })
    expect(await screen.findByText('Invented b vs Invented a', {}, { timeout: 5000 })).toBeInTheDocument()
    gate.failLoad.add('c')
    const err = vi.spyOn(console, 'error').mockImplementation(() => {})
    await compareOf(['c', 'd'], useStore)
    const alert = await screen.findByRole('alert', {}, { timeout: 3000 })                    // the line appears once the read fails (QA F6b)
    err.mockRestore()
    expect(alert.textContent).toBe("Couldn't open Invented c.")                               // the line (#407)
    expect(useStore.getState().compareSessionIds).toEqual(['c', 'd'])
    // the old copies are cleared (owner, Q13); d, which did open, is kept (#416 ticket 3), one drive alone is not compared (#416 ticket 3)
    expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['d'])
    expect(document.body.textContent).not.toMatch(/ vs /)                                    // no figures
    expect(screen.getByText('Compare needs at least two drives that open.')).toBeInTheDocument()
  })

  // K11 changed in delivery C (owner, 2026-11-14, "three grilling questions on Sapphire's Compare", item 2): Compare
  // counts only ticked drives; a ticked session-only entry is left out, and ticking stays (it is how rows are deleted)
  it('Compare counts only ticked drives: one drive and a session-only entry offer no Compare, only Delete', async () => {
    await seed([drive('a', 1), { ...drive('s', 2), trip: null, diagnostics: { canInventory: [], fpsTimeline: [], decodeTrace: [],
      probeResults: [], dtcResults: [], sessionEvents: LOG } as never }])
    await boot()
    const root = await screen.findByRole('region', { name: 'Drives' }, { timeout: 3000 })
    await waitFor(() => expect(within(root).getAllByRole('checkbox')).toHaveLength(2))
    for (const box of within(root).getAllByRole('checkbox')) fireEvent.click(box)
    expect(within(root).getByRole('button', { name: 'Delete selected (2)' })).toBeInTheDocument()
    expect(within(root).queryByRole('button', { name: /^Compare/ })).toBeNull()
  })

  it('Compare counts only ticked drives: two drives and a session-only entry compare the two drives, and say so', async () => {
    await seed([drive('a', 1), drive('b', 2), { ...drive('s', 3), trip: null, diagnostics: { canInventory: [], fpsTimeline: [],
      decodeTrace: [], probeResults: [], dtcResults: [], sessionEvents: LOG } as never }])
    const { useStore } = await boot()
    const root = await screen.findByRole('region', { name: 'Drives' }, { timeout: 3000 })
    await waitFor(() => expect(within(root).getAllByRole('checkbox')).toHaveLength(3))
    for (const box of within(root).getAllByRole('checkbox')) fireEvent.click(box)
    expect(within(root).getByRole('button', { name: 'Delete selected (3)' })).toBeInTheDocument()
    expect(within(root).getByText('Session-only entries are left out of Compare.')).toBeInTheDocument()
    fireEvent.click(within(root).getByRole('button', { name: 'Compare (2)' }))
    await waitFor(() => expect(useStore.getState().compareSessionIds.slice().sort()).toEqual(['a', 'b']))
  })
})

describe('Import and the library (pins, Drive library commit 1)', () => {
  it('U12: an Import adds the drives it stored to the list (the list is not replaced)', async () => {
    await seed([drive('a', 1)])
    const { useStore, startImport } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(1))
    await act(async () => { await startImport([await newDriveZip(5)]) })
    expect(useStore.getState().drives.map((d) => d.id)).toContain('a')
    expect(useStore.getState().drives).toHaveLength(2)
  })

  it('U11: an Import that fills in a stored drive re-reads the list', async () => {
    await seed([drive('x', 4)])
    const { useStore, startImport } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(1))
    expect(useStore.getState().drives[0].hasSession).toBe(false)
    await act(async () => { await startImport([await withLogZip(4)]) })
    expect(useStore.getState().drives[0].hasSession).toBe(true)
  })

  it('U10: an Import\'s re-read of the Current drive is dropped when another drive became current meanwhile', async () => {
    await seed([drive('x', 4), drive('y', 6)])
    const { useStore, startImport } = await boot('#/drive/x')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('x'))
    const [hold, release] = held()
    gate.hold.set('x', hold)                                        // the Import's re-read of x waits
    let importing: Promise<void> = Promise.resolve()
    await act(async () => { importing = startImport([await withLogZip(4)]) })
    await waitFor(() => expect(gate.started).toContain('x'), { timeout: 5000 })
    await go('#/drive/y')
    await waitFor(() => expect(useStore.getState().activeSession?.id).toBe('y'))
    release()
    await act(async () => { await importing })
    await waitFor(() => expect(gate.answered).toContain('x'))
    expect(useStore.getState().activeSession?.id).toBe('y')
  })

  it('U21 (#406): an Import that fills in a compared drive re-reads Compare', async () => {
    await seed([drive('x', 4), drive('y', 6)])
    const { useStore, startImport } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await act(async () => { useStore.getState().setCompare(['x', 'y']) })
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    await act(async () => { await startImport([await withLogZip(4)]) })
    await waitFor(() => expect(useStore.getState().compareSessions[0].diagnostics?.sessionEvents).toHaveLength(3))  // and Compare's copy
    expect(useStore.getState().drives.find((d) => d.id === 'x')?.hasSession).toBe(true)       // the list was re-read
  })

  it('#406: an Import\'s re-read of Compare is dropped when other drives were picked for Compare meanwhile', async () => {
    await seed([drive('x', 4), drive('y', 6), drive('z', 8)])
    const { useStore, startImport } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(3))
    await act(async () => { useStore.getState().setCompare(['x', 'y']) })
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    const [hold, release] = held()
    gate.hold.set('y', hold)                                        // the Import's re-read of Compare waits on y
    let importing: Promise<void> = Promise.resolve()
    await act(async () => { importing = startImport([await withLogZip(4)]) })
    await waitFor(() => expect(gate.started).toContain('y'), { timeout: 5000 })
    await act(async () => { useStore.getState().setCompare(['z', 'x']) })
    await waitFor(() => expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['z', 'x']))
    release()
    await act(async () => { await importing })
    await waitFor(() => expect(gate.answered).toContain('y'))
    expect(useStore.getState().compareSessions.map((s) => s.id)).toEqual(['z', 'x'])
  })
})

describe('Compare after an Import fills a compared drive in (#406)', () => {
  /** The Peak RPM card under "Invented y vs Invented x": the compared drive's figure and its difference from the Base. */
  const peakRpmCard = () => screen.getByText('Peak RPM').parentElement!

  it('#406: Compare shows a filled-in drive\'s new figures without being reopened', async () => {
    await seed([drive('x', 4), drive('y', 6)])
    const { useStore, startImport } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await act(async () => { useStore.getState().setCompare(['x', 'y']); useStore.getState().setCompareOpen(true) })
    expect(await screen.findByText('Invented y vs Invented x', {}, { timeout: 5000 })).toBeInTheDocument()
    expect(peakRpmCard().textContent).toBe('Peak RPM3002RPM— 0base: 3002')           // the same peak as the Base
    await act(async () => { await startImport([await withProfileZip(6, 6500)]) })
    expect(useStore.getState().drives.find((d) => d.id === 'y')?.summary?.peakRpm).toBe(6500)   // y was filled in
    await waitFor(() => expect(peakRpmCard().textContent).toBe('Peak RPM6500RPM▲ +3498(+116.5%)base: 3002'))
    expect(screen.getByText('Invented y vs Invented x')).toBeInTheDocument()             // Compare stayed open
  })
})

describe('Compare when a compared drive cannot be read (#407)', () => {
  /** Compare open on a and b, their figures shown. */
  async function comparing(ids: string[]) {
    await seed(ids.map((id, i) => drive(id, i + 1)))
    const env = await boot()
    await waitFor(() => expect(env.useStore.getState().drives).toHaveLength(ids.length))
    await act(async () => { env.useStore.getState().setCompare(['a', 'b']); env.useStore.getState().setCompareOpen(true) })
    expect(await screen.findByText('Invented b vs Invented a', {}, { timeout: 5000 })).toBeInTheDocument()
    return env
  }
  const lines = () => screen.queryAllByRole('alert').map((e) => e.textContent)

  it('#407: Compare says "Couldn\'t open <name>." when a newly compared drive cannot be read', async () => {
    const { useStore } = await comparing(['a', 'b', 'c', 'd'])
    gate.failLoad.add('c')
    await act(async () => { useStore.getState().setCompare(['c', 'd']) })
    await waitFor(() => expect(lines()).toEqual(["Couldn't open Invented c."]))
    expect(document.body.textContent).not.toMatch(/ vs /)                    // the drives that did open are not compared
  })

  it('#407: one line for each drive that cannot be read, in Compare\'s order', async () => {
    const { useStore } = await comparing(['a', 'b', 'c', 'd'])
    gate.failLoad.add('d'); gate.failLoad.add('c')
    await act(async () => { useStore.getState().setCompare(['c', 'd']) })
    await waitFor(() => expect(lines()).toEqual(["Couldn't open Invented c.", "Couldn't open Invented d."]))
  })

  it('#407: the line names the drive as it is called now, and goes when the drives are read', async () => {
    const { useStore } = await comparing(['a', 'b', 'c'])
    gate.failLoad.add('c')
    await act(async () => { useStore.getState().setCompare(['a', 'b', 'c']) })
    await waitFor(() => expect(lines()).toEqual(["Couldn't open Invented c."]))
    await act(async () => { useStore.getState().updateDrive({ ...useStore.getState().drives.find((d) => d.id === 'c')!, name: 'Renamed c' }) })
    expect(lines()).toEqual(["Couldn't open Renamed c."])
    gate.failLoad.delete('c')
    await act(async () => { useStore.getState().setCompare(['a', 'b']) })                  // c out of Compare: a, b read again
    await waitFor(() => expect(screen.getByText('Invented b vs Invented a')).toBeInTheDocument())
    expect(lines()).toEqual([])
  })

  it('#407: a failed read of drives no longer compared puts up no line', async () => {
    const { useStore } = await comparing(['a', 'b', 'c', 'd'])
    const [hold, release] = held()
    gate.hold.set('c', hold); gate.failLoad.add('c')                       // c's read waits, then fails
    await act(async () => { useStore.getState().setCompare(['c', 'd']) })
    await waitFor(() => expect(gate.started).toContain('c'), { timeout: 5000 })
    await act(async () => { useStore.getState().setCompare(['a', 'b']) })
    await waitFor(() => expect(screen.getByText('Invented b vs Invented a')).toBeInTheDocument())
    release()
    await waitFor(() => expect(gate.answered).toContain('c'))
    expect(lines()).toEqual([])
    expect(screen.getByText('Invented b vs Invented a')).toBeInTheDocument()
  })

  it('#407 with Q13: the same drives picked again, one read failing, shows only the line, no figures beside it', async () => {
    const { useStore } = await comparing(['a', 'b'])
    gate.failLoad.add('b')
    await act(async () => { useStore.getState().setCompare(['a', 'b']) })                  // the same ids, a new pick
    await waitFor(() => expect(lines()).toEqual(["Couldn't open Invented b."]))
    expect(document.body.textContent).not.toMatch(/ vs /)                    // no figures it just failed to read (owner, Q13)
  })
})

describe('list writes and their failures (pins, Drive library commit 1)', () => {
  it('P4: "clear all" empties the list only after the database is emptied', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const [hold, release] = held()
    gate.clearHold = hold
    const { useStore } = await boot('#/settings')
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    fireEvent.click(await screen.findByRole('button', { name: 'Clear all' }, { timeout: 5000 }))   // ticket 07: two steps
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Skip the backup' }))
    await act(async () => { fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Clear all' })) })
    await waitFor(() => expect(gate.clearStarted).toBe(true))                                  // the write reached the database
    expect(useStore.getState().drives).toHaveLength(2)                                          // the write has not finished
    release()
    await waitFor(() => expect(useStore.getState().drives).toEqual([]))
  })

  it('P8 kept: "clear all" leaves the compared drives as they were (delete takes them out; this does not)', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore } = await boot()
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    await act(async () => { useStore.getState().setCompare(['a', 'b']) })
    await waitFor(() => expect(useStore.getState().compareSessions).toHaveLength(2))
    await go('#/settings')
    fireEvent.click(await screen.findByRole('button', { name: 'Clear all' }, { timeout: 5000 }))   // ticket 07: two steps
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Skip the backup' }))
    await act(async () => { fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Clear all' })) })
    await waitFor(() => expect(useStore.getState().drives).toEqual([]))
    expect(useStore.getState().compareSessionIds).toEqual(['a', 'b'])
    expect(useStore.getState().compareSessions).toHaveLength(2)
  })

  it('P5: a restore that fails changes nothing in the list', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore } = await boot('#/settings')
    await waitFor(() => expect(useStore.getState().drives).toHaveLength(2))
    const input = await screen.findByLabelText('Restore from a backup', {}, { timeout: 5000 }) as HTMLInputElement
    Object.defineProperty(input, 'files', { value: [new File(['not a backup'], 'invented-not-a-backup.zip')] })
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    await act(async () => { fireEvent.change(input) })
    await waitFor(() => expect(document.body.textContent).toMatch(/Nothing was restored/))
    warn.mockRestore()
    expect(useStore.getState().drives).toHaveLength(2)
  })

  it('P6 kept: a rename that finds no stored record changes nothing on the page', async () => {
    await seed([drive('a', 1), drive('b', 2)])
    const { useStore, storage } = await boot()
    const root = await screen.findByRole('region', { name: 'Drives' }, { timeout: 3000 })
    await waitFor(() => expect(within(root).getAllByRole('listitem')).toHaveLength(2))
    await storage.deleteDrives(['a'])                                                            // gone behind the page
    const row = within(root).getAllByRole('listitem').find((li) => li.textContent?.includes('Invented a'))!
    fireEvent.click(within(row).getByRole('button', { name: 'Actions for Invented a' }))
    fireEvent.click(within(screen.getByRole('menu')).getByRole('menuitem', { name: 'Rename…' }))
    const input = within(row).getByRole('textbox', { name: 'Name' })
    fireEvent.change(input, { target: { value: 'Never stored' } })
    await act(async () => { fireEvent.keyDown(input, { key: 'Enter' }) })
    await waitFor(() => expect(gate.renamesAnswered).toBe(1))                                   // the write answered, and was handled
    expect(useStore.getState().drives.map((d) => d.name).sort()).toEqual(['Invented a', 'Invented b'])
    expect(within(root).queryByRole('alert')).toBeNull()                                         // and says nothing (REPORT-07)
  })
})
