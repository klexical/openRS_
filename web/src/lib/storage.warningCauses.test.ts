import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, beforeEach, afterEach } from 'vitest'
import { openDB } from 'idb'
import { waitFor } from '@testing-library/react'
import { useStore } from '../store'
import { loadList } from './driveLibrary'
import { closeStorage, fillWarnings, listDrives, storeImported, toDriveRecord, WARNINGS_VERSION } from './storage'
import type { KnockEvent, Session } from '../types/session'
import type { ThermalRecord } from './thermalRecord'

// #416 ticket 8: knock events and critical temperatures join fault codes and recording gaps as causes of "with warnings".
// Knock (owner, 2026-11-29): found when the drive's own knock table has a row, else not checked, never none, because the
// app's knock reading is not yet confirmed on a car (#337). Critical temperatures: from the drive's thermal record, the
// app's own judgement against the limits saved with the drive. Stored drives are filled in by a background pass.
// At the storage module's public functions over an in-memory IndexedDB. Invented data only (2096).

const T0 = 4_000_000_000_000
const knock = (krDeg: number): KnockEvent => ({ ts: T0 + 500, krDeg, rpm: 4000, boostPsi: 12, iatC: 30, throttlePct: 95, gear: 3,
  lat: null, lng: null, cylinder: 1, boostSource: 'TIP_033E' })
const peak = (peakLevel: 'NORMAL' | 'WARN' | 'CRIT' | null) => ({ peakC: 110, peakProfile: 'street', peakLevel, flag: null })
const profileRecord = (sensors: Record<string, ReturnType<typeof peak>>): ThermalRecord =>
  ({ basis: 'profile', flagged: false, segments: [], sensors }) as ThermalRecord

function drive(id: string, trip: { knockEvents?: KnockEvent[]; thermalRecord?: ThermalRecord } = {}): Session {
  return {
    id, name: `Invented ${id}`, importedAt: T0 + 9_000_000, tags: [],
    trip: {
      points: [0, 1, 2].map((i) => ({ ts: T0 + i * 1000, lat: 10, lng: 20 + i / 1000, speedKph: 50, rpm: 3000 })) as never,
      summary: { distanceKm: 0.1, durationMs: 2000, fuelUsedL: 0, avgSpeedKph: 50, peakRpm: 3000, peakBoostPsi: null, peakLatG: 0,
        peakLongG: 0, peakSpeedKph: 50, peakCoolantC: 90, peakOilTempC: 95, avgRpm: 3000, avgFuelEconomy: 0, modeBreakdown: {}, peakEvents: [] },
      ...(trip.knockEvents ? { knockEvents: trip.knockEvents } : {}),
      ...(trip.thermalRecord ? { profile: { thermalRecord: trip.thermalRecord } as never } : {}),
    },
    diagnostics: null,
    meta: { appVersion: '2.2.7', firmwareVersion: 'unknown', sessionStart: '', generatedAt: '' },
  }
}

beforeEach(() => { (globalThis as { indexedDB: IDBFactory }).indexedDB = new IDBFactory() })
afterEach(() => closeStorage())

describe('#416 ticket 8: knock events as a cause', () => {
  it('a row in the drive\'s knock table is found, and raises the marker', () => {
    const d = toDriveRecord(drive('k', { knockEvents: [knock(1.5)] }))
    expect([d.warnings.knockEvents, d.hasWarnings]).toEqual(['found', true])
  })
  it('no knock table: not checked, never none', () => {
    expect(toDriveRecord(drive('n')).warnings.knockEvents).toBe('not-checked')
  })
  it('a table whose rows show no retard (0°) finds nothing, and is still not checked, never none', () => {
    const d = toDriveRecord(drive('z', { knockEvents: [knock(0)] }))
    expect([d.warnings.knockEvents, d.hasWarnings]).toEqual(['not-checked', false])
  })
})

describe('#416 ticket 8: critical temperatures as a cause', () => {
  it('a sensor whose peak reached its critical limit is found, and raises the marker', () => {
    const d = toDriveRecord(drive('c', { thermalRecord: profileRecord({ oil: peak('CRIT'), coolant: peak('NORMAL') }) }))
    expect([d.warnings.criticalTemperatures, d.hasWarnings]).toEqual(['found', true])
  })
  it('every sensor judged and none critical: none', () => {
    const d = toDriveRecord(drive('w', { thermalRecord: profileRecord({ oil: peak('WARN'), coolant: peak('NORMAL') }) }))
    expect([d.warnings.criticalTemperatures, d.hasWarnings]).toEqual(['none', false])
  })
  it('a sensor the record does not judge, a drive-end (legacy) record, or no record: not checked', () => {
    expect(toDriveRecord(drive('u', { thermalRecord: profileRecord({ oil: peak(null), coolant: peak('NORMAL') }) })).warnings.criticalTemperatures).toBe('not-checked')
    expect(toDriveRecord(drive('e', { thermalRecord: profileRecord({}) })).warnings.criticalTemperatures).toBe('not-checked')
    const legacy = { basis: 'legacy', flagged: true, sensors: { oil: { driveEndC: 130, fixedLimitC: 120, flagThresholdC: 114, flagged: true } } } as ThermalRecord
    expect(toDriveRecord(drive('l', { thermalRecord: legacy })).warnings.criticalTemperatures).toBe('not-checked')
    expect(toDriveRecord(drive('a', { thermalRecord: { basis: 'none', reason: 'absent' } })).warnings.criticalTemperatures).toBe('not-checked')
    expect(toDriveRecord(drive('m')).warnings.criticalTemperatures).toBe('not-checked')
  })
})

describe('#416 ticket 8: drives stored before are filled in by a background pass', () => {
  it('a drive stored before the new causes gets them, keeping what the owner changed; one already filled is not written', async () => {
    await storeImported([drive('old', { thermalRecord: profileRecord({ oil: peak('CRIT') }) }), drive('new')])
    // as delivery B stored it: the two causes not checked, no version, and the owner has renamed it since
    closeStorage()
    const db = await openDB('sapphire')
    const rec = await db.get('drives', 'old')
    delete rec.warningsVersion
    await db.put('drives', { ...rec, name: 'Renamed', hasWarnings: false, warnings: { ...rec.warnings, criticalTemperatures: 'not-checked' } })
    db.close()

    const filled = await fillWarnings('old')
    expect(filled).not.toBeNull()
    expect([filled!.name, filled!.warnings.criticalTemperatures, filled!.hasWarnings, filled!.warningsVersion])
      .toEqual(['Renamed', 'found', true, WARNINGS_VERSION])
    expect(await fillWarnings('new')).toBeNull()                       // already current: nothing written
    expect((await listDrives()).find((d) => d.id === 'old')!.hasWarnings).toBe(true)
  })

  it('at start, the list loads at once and the pass then fills each drive in, mirrored into the list', async () => {
    await storeImported([drive('old', { knockEvents: [knock(2)] })])
    closeStorage()
    const db = await openDB('sapphire')
    const rec = await db.get('drives', 'old')
    delete rec.warningsVersion
    await db.put('drives', { ...rec, hasWarnings: false, warnings: { ...rec.warnings, knockEvents: 'not-checked' } })
    db.close()

    useStore.setState({ drives: [], drivesLoaded: false })
    await loadList()
    expect(useStore.getState().drivesLoaded).toBe(true)
    await waitFor(() => expect(useStore.getState().drives.find((d) => d.id === 'old')?.hasWarnings).toBe(true))
    expect(useStore.getState().drives[0].warnings.knockEvents).toBe('found')
  })
})
