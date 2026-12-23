import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { describe, it, expect, beforeEach, afterEach } from 'vitest'
import { makeBackup, restoreBackup } from './backup'
import { openDB } from 'idb'
import { waitFor } from '@testing-library/react'
import { useStore } from '../store'
import { loadList } from './driveLibrary'
import { closeStorage, fillWarnings, listDrives, loadDrive, renameDrive, storeImported, toDriveRecord, WARNINGS_VERSION } from './storage'
import type { KnockEvent, Session } from '../types/session'
import type { ThermalRecord } from './thermalRecord'

// #824: keep legacy ignition samples, including withdrawn cylinder 4, without treating them as confirmed knock.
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

describe('#824: ignition research', () => {
  it.each([false, true])('keeps positive rows unverified with savedDrive=%s', (savedDrive) => {
    const d = toDriveRecord({ ...drive('k', { knockEvents: [knock(1.5)] }), savedDrive })
    expect([d.warnings.knockEvents, d.hasWarnings]).toEqual(['not-checked', false])
  })
  it('does not interpret a pre-versioned research row as a warning during backfill', async () => {
    await storeImported([drive('old', { knockEvents: [knock(2)] })])
    closeStorage()
    const db = await openDB('sapphire')
    const rec = await db.get('drives', 'old')
    delete rec.warningsVersion
    await db.put('drives', rec)
    db.close()
    expect(await fillWarnings('old')).toMatchObject({ hasWarnings: false, warnings: { knockEvents: 'not-checked' } })
  })
  it.each([false, true])('keeps stored rows when adding a profile with a filtered table=%s', async (filtered) => {
    const rows = [knock(1), { ...knock(2), cylinder: 4 }]
    await storeImported([drive('original', { knockEvents: rows })])
    const incoming = drive('again', {
      thermalRecord: profileRecord({ oil: peak('CRIT') }),
      ...(filtered ? { knockEvents: [knock(1)] } : {}),
    })
    const result = await storeImported([incoming])
    expect(result.alreadyImported[0].filled).toContain('profile')
    expect((await loadDrive('original'))?.trip?.knockEvents).toEqual(rows)
    expect((await listDrives())[0]).toMatchObject({
      hasWarnings: true, warnings: { criticalTemperatures: 'found', knockEvents: 'not-checked' },
    })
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
  it.each([2,3])('repairs only the invalid peak warning from stored version %i, including restored backups', async version => {
    const old = drive('old', { thermalRecord: profileRecord({ oil: { ...peak('CRIT'), peakC: -99 } }) })
    const record = toDriveRecord(old)
    const stale = { ...record, warningsVersion: version, hasWarnings: true,
      warnings: { ...record.warnings, criticalTemperatures: 'found' as const, faultCodes: 'found' as const } }
    old.diagnostics = { dtcResults: [{ module: 'PCM', code: 'P0000', status: 'ACTIVE', description: 'invented' }],
      canInventory: [], fpsTimeline: [], sessionEvents: [], decodeTrace: [], probeResults: [] }
    await storeImported([old])
    closeStorage()
    const db = await openDB('sapphire')
    await db.put('drives', stale)
    db.close()
    const backup = await makeBackup()
    await fillWarnings(old.id)
    const stored = (await listDrives())[0]
    expect(stored.warnings).toMatchObject({ criticalTemperatures: 'not-checked', faultCodes: 'found' })
    expect(stored.hasWarnings).toBe(true)
    expect((await loadDrive(old.id))?.trip?.profile?.thermalRecord).toEqual(old.trip?.profile?.thermalRecord)
    expect(toDriveRecord(old).warnings.criticalTemperatures).toBe('not-checked')
    closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await restoreBackup(backup.blob)).toMatchObject({ added: 1 })
    expect((await listDrives())[0].warnings).toMatchObject({ criticalTemperatures: 'not-checked', faultCodes: 'found' })
    expect((await loadDrive(old.id))?.trip?.profile?.thermalRecord).toEqual(old.trip?.profile?.thermalRecord)
  })

  it.each([2, 3, 4])('reclassifies an invalid NORMAL peak in version %i as not checked', async version => {
    const old = drive('normal', { thermalRecord: profileRecord({ oil: { ...peak('NORMAL'), peakC: -99 } }) })
    await storeImported([old])
    closeStorage()
    const db = await openDB('sapphire')
    const rec = await db.get('drives', old.id)
    await db.put('drives', { ...rec, warningsVersion: version,
      warnings: { ...rec.warnings, criticalTemperatures: 'none' } })
    db.close()
    const backup = await makeBackup()
    expect((await fillWarnings(old.id))?.warnings.criticalTemperatures).toBe('not-checked')
    expect((await loadDrive(old.id))?.trip?.profile?.thermalRecord).toEqual(old.trip?.profile?.thermalRecord)
    closeStorage()
    globalThis.indexedDB = new IDBFactory()
    await restoreBackup(backup.blob)
    expect((await listDrives())[0].warnings.criticalTemperatures).toBe('not-checked')
  })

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

  it('hides legacy knock warnings before the background pass and preserves the original rows', async () => {
    const events = [{ ...knock(2), cylinder: 4 }, knock(1)]
    await storeImported([drive('old', { knockEvents: events })])
    closeStorage()
    const db = await openDB('sapphire')
    const rec = await db.get('drives', 'old')
    await db.put('drives', { ...rec, warningsVersion: 2, hasWarnings: true, warnings: { ...rec.warnings, knockEvents: 'found' } })
    db.close()
    expect((await listDrives())[0].hasWarnings).toBe(false)
    expect((await renameDrive('old', 'Mine'))?.hasWarnings).toBe(false)
    useStore.setState({ drives: [], drivesLoaded: false })
    await loadList()
    expect(useStore.getState().drivesLoaded).toBe(true)
    await waitFor(() => expect(useStore.getState().drives[0].warningsVersion).toBe(WARNINGS_VERSION))
    expect(useStore.getState().drives[0].warnings.knockEvents).toBe('not-checked')
    expect((await loadDrive('old'))?.trip?.knockEvents).toEqual(events)
    expect((await listDrives())[0]).toMatchObject({ name: 'Mine', hasWarnings: false, warningsVersion: WARNINGS_VERSION })
  })

  it.each(['criticalTemperatures', 'recordingGaps', 'faultCodes'])('keeps a concurrent %s warning', async (cause) => {
    await storeImported([drive('old', { knockEvents: [knock(2)] })])
    closeStorage()
    const db = await openDB('sapphire')
    const rec = await db.get('drives', 'old')
    await db.put('drives', { ...rec, warningsVersion: 2, hasWarnings: true,
      warnings: { ...rec.warnings, knockEvents: 'found', [cause]: 'found' } })
    db.close()
    const expected = { hasWarnings: true, warnings: { knockEvents: 'not-checked', [cause]: 'found' } }
    expect((await listDrives())[0]).toMatchObject(expected)
    expect(await fillWarnings('old')).toMatchObject(expected)
  })
})
