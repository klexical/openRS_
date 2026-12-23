import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { closeStorage, loadDrive, storeImported } from './storage'
import { makeBackup, restoreBackup } from './backup'
import { describe, it, expect, vi, afterEach } from 'vitest'
import { cleanup, render } from '@testing-library/react'
import JSZip from 'jszip'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { importBatchZip, importZip } from './import'
import { boostSweep } from './boostControl'
import { KNOWN_EXPORT_SCHEMA_VERSION, exportSchemaNote } from './exportSchema'
import { useStore } from '../store'
import { ComparePanel } from '../components/panels/ComparePanel'
import { OverviewView } from '../components/drive/OverviewView'
import type { Session } from '../types/session'
import { storeWithSessions } from '../test/storeState'

// Leaflet needs a real layout engine; the map is not what these tests are about.
vi.mock('../components/charts/GpsMap', () => ({ GpsMap: () => null }))

// #253: the export's `exportSchemaVersion` is read at import and never blocks it. Real pipeline (importZip / importBatchZip)
// on ZIPs built here from the checked-in exports: rc.6 / rc.7-era fixtures are the legacy ones, `android-export-rc8/` is what
// the app's exporter writes today (ExportSchemaVersionTest), and everything else is one of those with its version edited.
// Synthetic data only.
const FIXTURES = join(process.cwd(), 'src/lib/__fixtures__/')   // vitest root = web/
const FUTURE = KNOWN_EXPORT_SCHEMA_VERSION + 1

type Files = Record<string, string>

function dirFiles(rel: string): Files {
  const root = FIXTURES + rel
  return Object.fromEntries(readdirSync(root).filter((f) => f !== 'README.md').map((f) => [f, readFileSync(join(root, f), 'utf8')]))
}

async function zipFiles(rel: string): Promise<Files> {
  const zip = await JSZip.loadAsync(readFileSync(FIXTURES + rel))
  const out: Files = {}
  for (const name of Object.keys(zip.files)) out[name] = await zip.files[name].async('string')
  return out
}

async function file(files: Files, name = 'openrs_export_test.zip'): Promise<File> {
  const zip = new JSZip()
  for (const [f, text] of Object.entries(files)) zip.file(f, text)
  return new File([await zip.generateAsync({ type: 'blob' })], name, { type: 'application/zip' })
}

/**
 * The same ZIP with the manifest's version field set to this JSON text, verbatim (so `1e400` stays what a parser would see).
 * A repeated key: the last one wins in JSON.parse.
 */
function withManifestVersion(files: Files, jsonText: string): Files {
  const manifest = files['manifest.json'].trim()
  expect(manifest.endsWith('}')).toBe(true)
  return { ...files, 'manifest.json': `${manifest.slice(0, -1)}, "exportSchemaVersion": ${jsonText} }` }
}

function withoutManifest(files: Files): Files {
  return Object.fromEntries(Object.entries(files).filter(([f]) => f !== 'manifest.json'))
}

/** A session with what differs per import blanked, to compare two imports of one drive. */
function comparable(s: Session): unknown {
  return { ...s, id: '', importedAt: 0 }
}

const LEGACY_DRIVE = 'android-export-rc6/1-track'
const CURRENT_DIAG = 'android-export-rc8/diag-schema-current'

afterEach(() => { cleanup(); closeStorage() })

describe('legacy export (no field)', () => {
  it('rc.6 drive: nothing recorded, session as before', async () => {
    const s = await importZip(await file(dirFiles(LEGACY_DRIVE)))
    expect('exportSchemaVersion' in s.meta).toBe(false)
    expect(s.meta).toEqual({
      appVersion: 'unknown', firmwareVersion: 'unknown', sessionStart: '',
      generatedAt: new Date(1700000000000).toISOString(), appBuild: undefined, exportedAt: 1700000000000, schema4ProfileParsed: true,
    })
    expect(s.trip!.summary.peakOilTempC).toBe(131)
    expect(exportSchemaNote(s.meta.exportSchemaVersion)).toBeNull()
  })

  it('rc.6 diagnostic ZIP with a detail JSON: nothing recorded, diagnostics parsed', async () => {
    const s = await importZip(await file(await zipFiles('android-exports/diag-snapshot-release.zip')))
    expect('exportSchemaVersion' in s.meta).toBe(false)
    expect(s.meta.appVersion).toBe('2.2.7')
    expect(s.diagnostics).toBeTruthy()
  })

  it('a ZIP with no manifest at all: nothing recorded', async () => {
    const files = withoutManifest(dirFiles(LEGACY_DRIVE))
    const s = await importZip(await file(files))
    expect('exportSchemaVersion' in s.meta).toBe(false)
    expect(s.trip).toBeTruthy()
  })
})

describe('current export', () => {
  it.each([10.4, undefined])('uses the schema 4 span average %s without dividing by the full track', async avg => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '4')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 100, fuelSpanKm: 10, fuelUsedL: 1.04, avgFuelL100km: avg }
    files[name] = JSON.stringify(profile)
    const s = await importZip(await file(files))
    expect(s.trip?.summary.avgFuelEconomy).toBe(avg ?? 0)
  })

  it.each([true, [7], '0xA', '10.4'])('rejects a malformed raw span average %j', async avg => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '4')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 100, fuelSpanKm: 10, fuelUsedL: 1.04, avgFuelL100km: avg }
    files[name] = JSON.stringify(profile)
    const s = await importZip(await file(files))
    expect(s.trip?.summary.avgFuelEconomy).toBe(0)
  })

  it.each([4, 5])('keeps the compatibility note for schema %i records from the old parser, including restore and duplicate ZIP', async version => {
    globalThis.indexedDB = new IDBFactory()
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), String(version))
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 100, fuelSpanKm: 10, fuelUsedL: 1.04, avgFuelL100km: 10.4 }
    profile.bookmarks = [{ speedKph: null, rpm: null }, { speedKph: 0, rpm: 0 }]
    files[name] = JSON.stringify(profile)
    const fresh = await importZip(await file(files))
    expect(fresh.trip!.summary.avgFuelEconomy).toBe(10.4)
    expect(fresh.trip!.bookmarks?.map(b => [b.speedKph, b.rpm])).toEqual([[null, null], [0, 0]])
    const old = structuredClone(fresh)
    old.meta = { appVersion: old.meta.appVersion, firmwareVersion: old.meta.firmwareVersion,
      sessionStart: old.meta.sessionStart, generatedAt: old.meta.generatedAt, exportSchemaVersion: version }
    old.trip!.summary.avgFuelEconomy = 1.04
    old.trip!.bookmarks = old.trip!.bookmarks!.map(b => ({ ...b, speedKph: 0, rpm: 0 }))
    await storeImported([old])
    const legacyBackup = await makeBackup()
    closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await restoreBackup(legacyBackup.blob)).toMatchObject({ added: 1 })
    const loaded = (await loadDrive(old.id))!
    expect(exportSchemaNote(loaded.meta.exportSchemaVersion, loaded.meta)).toContain('earlier Sapphire')
    useStore.setState(storeWithSessions([loaded], loaded.id))
    expect(render(<OverviewView />).container.textContent).toContain('earlier Sapphire')
    expect(exportSchemaNote(fresh.meta.exportSchemaVersion, fresh.meta)).toBeNull()
    const duplicate = await storeImported([await importZip(await file(files))])
    expect(duplicate.alreadyImported[0].filled).toEqual([])
    const after = (await loadDrive(old.id))!
    expect(after.trip!.summary.avgFuelEconomy).toBe(1.04)
    expect(after.trip!.bookmarks?.map(b => [b.speedKph, b.rpm])).toEqual([[0, 0], [0, 0]])
    expect(exportSchemaNote(after.meta.exportSchemaVersion, after.meta)).toContain('earlier Sapphire')
  })

  it.each([
    { fuelSpanKm: 0, fuelUsedL: 1.04 }, { fuelSpanKm: -1, fuelUsedL: 1.04 },
    { fuelSpanKm: 10, fuelUsedL: undefined }, { fuelSpanKm: 10, fuelUsedL: '1.04' },
    { fuelSpanKm: '10', fuelUsedL: 1.04 },
  ])('does not promote malformed span basis %j into fuel economy', async fields => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '5')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 100, avgFuelL100km: 10.4, ...fields }
    // Give the CSV a credible fuel estimate: a malformed span must not substitute a full-track average.
    const csvName = Object.keys(files).find(n => n.endsWith('.csv'))!
    const [comment, header, ...rows] = files[csvName].trim().split('\n')
    const fuelIdx = header.split(',').indexOf('fuel_pct')
    files[csvName] = [comment, header, ...rows.map((row, i) => {
      const cells = row.split(',')
      cells[fuelIdx] = String(80 - i * 0.1)
      return cells.join(',')
    })].join('\n')
    files[name] = JSON.stringify(profile)
    const s = await importZip(await file(files))
    expect(s.trip!.summary.avgFuelEconomy).toBe(0)
  })

  it.each(['peaks', 'modeTimeline', 'bookmarks', 'laps', 'perfRuns'])('malformed optional %s cannot bypass raw fuel-span validity', async section => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '5')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 100, fuelSpanKm: 0, fuelUsedL: 1.04, avgFuelL100km: 10.4 }
    profile[section] = [null]
    const csvName = Object.keys(files).find(n => n.endsWith('.csv'))!
    const [comment, header, ...rows] = files[csvName].trim().split('\n')
    const fuelIdx = header.split(',').indexOf('fuel_pct')
    files[csvName] = [comment, header, ...rows.map((row, i) => {
      const cells = row.split(',')
      cells[fuelIdx] = String(80 - i * 0.1)
      return cells.join(',')
    })].join('\n')
    files[name] = JSON.stringify(profile)
    const imported = await importZip(await file(files))
    expect(imported.trip!.summary.avgFuelEconomy).toBe(0)
    expect(imported.trip!.summary.fuelUsedL).toBe(1.04)
    expect(imported.trip!.profile).toBeDefined()
  })

  it('skips an unreadable optional row while retaining its valid neighbor and other sections', async () => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '5')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    const unreadable = { toString: null, valueOf: null }
    profile.drive = { ...profile.drive, fuelSpanKm: 10, fuelUsedL: 1.04, avgFuelL100km: 10.4 }
    profile.peaks = [{ type: unreadable }, { type: 'RPM', value: 5000 }]
    profile.modeTimeline = [{ mode: unreadable }, { mode: 'NORMAL', startMs: 0, endMs: 1000 }]
    profile.bookmarks = [{ label: unreadable }, { label: 'kept', speedKph: 0, rpm: null }]
    profile.laps = [{ lapNumber: unreadable }, { lapNumber: 2, lapTimeMs: 1234 }]
    profile.perfRuns = [{ type: unreadable }, { type: '0-60', timeMs: 4567 }]
    files[name] = JSON.stringify(profile)
    const imported = await importZip(await file(files))
    expect(imported.trip?.summary.avgFuelEconomy).toBe(10.4)
    expect(imported.trip?.profile?.peaks).toMatchObject([{ type: 'RPM', value: 5000 }])
    expect(imported.trip?.canonicalModeTimeline).toEqual([{ mode: 'NORMAL', startMs: 0, endMs: 1000 }])
    expect(imported.trip?.bookmarks).toMatchObject([{ label: 'kept', speedKph: 0, rpm: null }])
    expect(imported.trip?.laps).toMatchObject([{ lapNumber: 2, lapTimeMs: 1234 }])
    expect(imported.trip?.perfRuns).toMatchObject([{ type: '0-60', timeMs: 4567 }])
  })

  it.each([0, 10])('preserves raw span decision even when profile coercion fails (span=%i)', async span => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '5')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 100, fuelSpanKm: span, fuelUsedL: 1.04, avgFuelL100km: 10.4,
      tags: { toString: null, valueOf: null } }
    files[name] = JSON.stringify(profile)
    const imported = await importZip(await file(files))
    expect(imported.trip?.profile).toBeUndefined()
    expect(imported.trip?.summary.fuelUsedL).toBe(1.04)
    expect(imported.trip?.summary.avgFuelEconomy).toBe(span > 0 ? 10.4 : 0)
  })

  it.each([false, true])('keeps the provenance of the profile which actually fills a CSV-only import (verified=%s)', async verified => {
    globalThis.indexedDB = new IDBFactory()
    const files = dirFiles(LEGACY_DRIVE)
    const profileFile = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const csvFiles = { ...files }
    delete csvFiles[profileFile]
    const csv = await importZip(await file(withManifestVersion(csvFiles, verified ? '5' : '2')))
    delete csv.meta.schema4ProfileParsed // old CSV-only record
    const full = await importZip(await file(withManifestVersion(files, '5')))
    // Model old parser profile by removing the current provenance marker; raw original export version stays.
    if (!verified) delete full.meta.schema4ProfileParsed
    await storeImported([csv])
    const outcome = await storeImported([full])
    expect(outcome.alreadyImported[0].filled).toContain('profile')
    const loaded = (await loadDrive(csv.id))!
    expect(loaded.meta.schema4ProfileParsed === true).toBe(verified)
    const note = exportSchemaNote(loaded.meta.exportSchemaVersion, loaded.meta, !!loaded.trip?.profile)
    expect(note === null).toBe(verified)
    const backup = await makeBackup()
    closeStorage()
    globalThis.indexedDB = new IDBFactory()
    await restoreBackup(backup.blob)
    const restored = (await loadDrive(csv.id))!
    expect(exportSchemaNote(restored.meta.exportSchemaVersion, restored.meta, !!restored.trip?.profile) === null).toBe(verified)
  })

  it.each([
    { csvVersion: 5, profileVersion: 6, historical: false },
    { csvVersion: 5, profileVersion: 6, historical: true },
    { csvVersion: 6, profileVersion: 5, historical: false },
    { csvVersion: 6, profileVersion: null, historical: true },
  ])('keeps differing original and profile schema versions through fill, backup and duplicate (%j)', async versions => {
    globalThis.indexedDB = new IDBFactory()
    const files = dirFiles(LEGACY_DRIVE)
    const profileFile = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const csvFiles = { ...files }; delete csvFiles[profileFile]
    const csv = await importZip(await file(withManifestVersion(csvFiles, String(versions.csvVersion))))
    if (versions.historical) {
      delete csv.meta.schema4ProfileParsed
      // Do not carry an obsolete profile source forward when no profile was present.
      Object.assign(csv.meta, { profileExportSchemaVersion: 99 })
    }
    const profileFiles = versions.profileVersion === null ? files : withManifestVersion(files, String(versions.profileVersion))
    const full = await importZip(await file(profileFiles))
    await storeImported([csv])
    expect((await storeImported([full])).alreadyImported[0].filled).toContain('profile')
    const check = async () => {
      const loaded = (await loadDrive(csv.id))!
      expect(loaded.meta.exportSchemaVersion).toBe(versions.csvVersion)
      expect(loaded.meta.profileExportSchemaVersion).toBe(versions.profileVersion)
      expect(loaded.meta.schema4ProfileParsed).toBe(true)
      const note = exportSchemaNote(loaded.meta.exportSchemaVersion, loaded.meta, !!loaded.trip?.profile)
      if (versions.csvVersion === 6) expect(note).toContain('Export schema 6 is newer')
      else expect(note).toContain('Profile export schema 6 is newer')
      expect(note).not.toContain('99')
      expect(note).not.toContain('earlier Sapphire')
      return loaded
    }
    await check()
    const backup = await makeBackup()
    closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await restoreBackup(backup.blob)).toMatchObject({ added: 1 })
    const restored = await check()
    expect((await storeImported([full])).alreadyImported[0].filled).toEqual([])
    await check()
    const comparison = structuredClone(full); comparison.id = 'other'; comparison.name = 'Other drive'
    useStore.setState(storeWithSessions([restored, comparison], null, [restored.id, comparison.id]))
    const { container } = render(<ComparePanel />)
    expect(container.textContent).toContain(versions.csvVersion === 6 ? 'Export schema 6 is newer' : 'Profile export schema 6 is newer')
  })

  it('a historical drive re-exported by schema 4 keeps its distance basis', async () => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '4')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.drive = { ...profile.drive, distanceKm: 10, fuelUsedL: 1.04, avgFuelL100km: 5.2 }
    files[name] = JSON.stringify(profile)
    const s = await importZip(await file(files))
    expect(s.trip?.summary.avgFuelEconomy).toBeCloseTo(10.4)
  })

  it('keeps missing and invalid bookmark readings distinct from measured zero', async () => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '4')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const bookmarks = [{ speedKph: null, rpm: null }, {}, { speedKph: -1, rpm: -1 }, { speedKph: 0, rpm: 0 }]
    files[name] = JSON.stringify({ ...JSON.parse(files[name]), bookmarks })
    const s = await importZip(await file(files))
    expect(s.trip?.bookmarks?.map(b => [b.speedKph, b.rpm])).toEqual([
      [null, null], [null, null], [null, null], [0, 0],
    ])
  })

  it.each([
    [2, { ignCorrCyl4: 2 }],
    [3, { pcm03EfRaw: 0xfc00 }],
  ] as const)('schema %i diagnostic values never create a drive knock event (#222)', async (version, state) => {
    const files = dirFiles(CURRENT_DIAG)
    const name = Object.keys(files).find(n => n.startsWith('diagnostic_detail_'))!
    const detail = { ...JSON.parse(files[name]), exportSchemaVersion: version, vehicleState: state }
    const drive = withManifestVersion(dirFiles(LEGACY_DRIVE), String(version))
    const s = await importZip(await file({ ...drive, [name]: JSON.stringify(detail) }))
    expect(s.meta.exportSchemaVersion).toBe(version)
    expect(exportSchemaNote(version)).toBeNull()
    expect(s.diagnostics).toBeTruthy()
    expect(s.trip?.points.length).toBeGreaterThan(0)
    expect(s.trip?.knockEvents).toBeUndefined()
  })


  it('accepts a schema 5 sweep with unknown duty and reads measured zero separately from missing launch RPM', async () => {
    const files = withManifestVersion(dirFiles(LEGACY_DRIVE), '5')
    const name = Object.keys(files).find(n => n.startsWith('drive_profile_'))!
    const profile = JSON.parse(files[name])
    profile.boostSweep = { maxWgdcPct: null, wgdcSaturated: null, loadedSamples: 1 }
    const csvName = Object.keys(files).find(n => n.endsWith('.csv'))!
    const [comment, header, ...rows] = files[csvName].trim().split('\n')
    const columns = header.split(',')
    files[csvName] = [comment, header, ...rows.map((row, i) => {
      const cells = row.split(',')
      for (const [column, value] of Object.entries({
        gear: i === 0 ? '2' : '3', tip_actual_kpa: '180', boost_target_kpa: '200', wgdc_pct: i === 0 ? '' : '0',
      })) cells[columns.indexOf(column)] = value
      return cells.join(',')
    })].join('\n')
    profile.perfRuns = [{ type: '0-60', timeMs: 4120, launchRpm: 0 }, { type: '0-60', timeMs: 4170 }]
    files[name] = JSON.stringify(profile)
    const session = await importZip(await file(files))
    expect(session.meta.exportSchemaVersion).toBe(5)
    expect(exportSchemaNote(session.meta.exportSchemaVersion)).toBeNull()
    expect(session.trip?.perfRuns?.map(r => r.launchRpm)).toEqual([0, undefined])
    expect(boostSweep(session.trip!.points)).toMatchObject([
      { gear: 2, maxWgdcPct: null, highDuty: null },
      { gear: 3, maxWgdcPct: 0, highDuty: false },
    ])
  })

  it('as the app writes it: recorded from the manifest, no note, diagnostics parsed', async () => {
    const files = dirFiles(CURRENT_DIAG)
    expect(JSON.parse(files['manifest.json']).exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
    const s = await importZip(await file(files))
    expect(s.meta.exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
    expect(s.diagnostics).toBeTruthy()
    expect(exportSchemaNote(s.meta.exportSchemaVersion)).toBeNull()
  })

  it('the field changes nothing else in the session', async () => {
    const files = dirFiles(LEGACY_DRIVE)
    const without = await importZip(await file(files))
    const withField = await importZip(await file(withManifestVersion(files, String(KNOWN_EXPORT_SCHEMA_VERSION))))
    expect(withField.meta.exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
    const meta = { ...withField.meta }
    delete meta.exportSchemaVersion
    expect(comparable({ ...withField, meta })).toEqual(comparable(without))
  })

  it('no manifest: read from the diagnostic detail JSON', async () => {
    const files = withoutManifest(dirFiles(CURRENT_DIAG))
    const s = await importZip(await file(files))
    expect(s.meta.exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
  })

  it('a batch: every session records it', async () => {
    const files = withManifestVersion(await zipFiles('android-exports/batch-typed-manifest.zip'), String(KNOWN_EXPORT_SCHEMA_VERSION))
    const sessions = await importBatchZip(await file(files))
    expect(sessions.length).toBeGreaterThan(1)
    for (const s of sessions) expect(s.meta.exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
  })
})

describe('checked-in sample', () => {
  it('holds no real run time: the only time values are the fixed ones', () => {
    const files = dirFiles(CURRENT_DIAG)
    const text = Object.entries(files).map(([name, body]) => `${name}\n${body}`).join('\n')
    // Any 13-digit number could be an epoch time, so a new time field can't bring a real run time back on regeneration
    expect([...new Set(text.match(/\d{13}/g) ?? [])]).toEqual(['1767225600000'])
    expect([...new Set(text.match(/\d{8}_\d{6}/g) ?? [])]).toEqual(['20260101_000000'])
  })
})

describe('manifest that lists no drive CSV', () => {
  it.each([
    ['an empty list', { files: [] }],
    ['entries of a type this Sapphire does not know', { files: [{ name: 'x.bin', type: 'future_type' }] }],
  ])('%s: the drive in the ZIP is found by name', async (_label, edit) => {
    const f = dirFiles(LEGACY_DRIVE)
    const named = await importZip(await file(f))
    const s = await importZip(await file({ ...f, 'manifest.json': JSON.stringify({ ...JSON.parse(f['manifest.json']), ...edit }) }))
    expect(s.trip?.points.length).toBeGreaterThan(0)
    expect(s.trip?.points.length).toBe(named.trip?.points.length)
  })

  it('an empty list: the diagnostic detail in the ZIP is still read', async () => {
    const f = dirFiles(CURRENT_DIAG)
    const s = await importZip(await file({ ...f, 'manifest.json': JSON.stringify({ ...JSON.parse(f['manifest.json']), files: [] }) }))
    expect(s.diagnostics).toBeTruthy()
    expect(s.meta.exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
  })

  it('a diagnostic-only export stays without a trip', async () => {
    const s = await importZip(await file(dirFiles(CURRENT_DIAG)))
    expect(s.trip).toBeFalsy()
  })
})

describe('manifest identity fields of the wrong type', () => {
  it.each([
    ['appVersion object', { appVersion: { a: 1 } }],
    ['appVersion number', { appVersion: 7 }],
    ['appBuild object', { appBuild: { a: 1 } }],
    ['appBuild string', { appBuild: '39' }],
  ])('%s: imports with printable identity fields', async (_label, edit) => {
    const f = dirFiles(LEGACY_DRIVE)
    const s = await importZip(await file({ ...f, 'manifest.json': JSON.stringify({ ...JSON.parse(f['manifest.json']), ...edit }) }))
    expect(typeof s.meta.appVersion).toBe('string')
    expect(s.meta.appBuild === undefined || typeof s.meta.appBuild === 'number').toBe(true)
  })
})

describe('future version', () => {
  it('a historical future-schema profile retains both the newer-schema and the historical parser warning', async () => {
    const s = await importZip(await file(withManifestVersion(dirFiles(LEGACY_DRIVE), String(FUTURE))))
    expect(s.trip?.profile).toBeDefined()
    const fresh = exportSchemaNote(s.meta.exportSchemaVersion, s.meta, true)
    expect(fresh).toContain(`Export schema ${FUTURE} is newer than this Sapphire knows`)
    expect(fresh).not.toContain('earlier Sapphire')
    delete s.meta.schema4ProfileParsed // saved by a previous parser
    const older = exportSchemaNote(s.meta.exportSchemaVersion, s.meta, true)
    expect(older).toContain(`Export schema ${FUTURE} is newer than this Sapphire knows`)
    expect(older).toContain('earlier Sapphire')
    useStore.setState(storeWithSessions([s], s.id))
    const { container } = render(<OverviewView />)
    expect(container.textContent).toContain(`Export schema ${FUTURE} is newer than this Sapphire knows`)
    expect(container.textContent).toContain('earlier Sapphire')
  })


  it('imports the same, records the number and says so', async () => {
    const files = dirFiles(LEGACY_DRIVE)
    const without = await importZip(await file(files))
    const s = await importZip(await file(withManifestVersion(files, String(FUTURE))))
    expect(s.meta.exportSchemaVersion).toBe(FUTURE)
    expect(s.trip).toEqual(without.trip)
    expect(exportSchemaNote(s.meta.exportSchemaVersion)).toContain(`schema ${FUTURE}`)
  })

  it('the newest number the JS side can hold is still a version', async () => {
    const s = await importZip(await file(withManifestVersion(dirFiles(LEGACY_DRIVE), String(Number.MAX_SAFE_INTEGER))))
    expect(s.meta.exportSchemaVersion).toBe(Number.MAX_SAFE_INTEGER)
    expect(s.trip).toBeTruthy()
  })

  // What a bump is for: the manifest itself may change. The drive must survive that; filenames still identify it.
  it.each([
    ['no list', undefined],
    ['text', 'drive.csv'],
    ['an object', { drive_csv: 'drive_20261026_120000.csv' }],
    ['plain names', ['drive_20261026_120000.csv']],
    ['a null entry', [null]],
  ])('a manifest whose files are %s: the drive still imports by filename, the version is kept', async (_case, listing) => {
    const files = dirFiles(LEGACY_DRIVE)
    const m = { ...JSON.parse(files['manifest.json']), exportSchemaVersion: FUTURE, files: listing }
    const s = await importZip(await file({ ...files, 'manifest.json': JSON.stringify(m) }))
    expect(s.meta.exportSchemaVersion).toBe(FUTURE)
    expect(s.trip!.points.length).toBeGreaterThan(0)
  })

  it.each([
    ['absent', undefined],
    ['text', 'yesterday'],
    ['beyond any date', 1e300],
  ])('a manifest whose exportedAt is %s: still imports, the version is kept', async (_case, exportedAt) => {
    const files = dirFiles(LEGACY_DRIVE)
    const m = { ...JSON.parse(files['manifest.json']), exportSchemaVersion: FUTURE, exportedAt }
    const s = await importZip(await file({ ...files, 'manifest.json': JSON.stringify(m) }))
    expect(s.meta.exportSchemaVersion).toBe(FUTURE)
    expect(s.trip!.points.length).toBeGreaterThan(0)
    expect(Number.isNaN(Date.parse(s.meta.generatedAt))).toBe(false)
  })

  it('the detail JSON can state it when the manifest does not', async () => {
    const files = withoutManifest(dirFiles(CURRENT_DIAG))
    const name = Object.keys(files).find((f) => f.startsWith('diagnostic_detail_'))!
    const s = await importZip(await file({ ...files, [name]: JSON.stringify({ ...JSON.parse(files[name]), exportSchemaVersion: FUTURE }) }))
    expect(s.meta.exportSchemaVersion).toBe(FUTURE)
  })
})

describe('malformed version', () => {
  const MALFORMED: [string, string][] = [
    ['a numeric string', '"2"'], ['text', '"new"'], ['an empty string', '""'],
    ['negative', '-1'], ['zero', '0'], ['fractional', '1.5'],
    ['beyond 2^53', '9007199254740992'], ['huge', '1e300'], ['too big for a double', '1e400'],
    ['null', 'null'], ['true', 'true'], ['an array', '[2]'], ['an object', '{"major":2}'],
  ]

  it.each(MALFORMED)('%s in the manifest: imports like a legacy export, states nothing', async (_case, json) => {
    const files = dirFiles(LEGACY_DRIVE)
    const legacy = await importZip(await file(files))
    const s = await importZip(await file(withManifestVersion(files, json)))
    expect('exportSchemaVersion' in s.meta).toBe(false)
    expect(comparable(s)).toEqual(comparable(legacy))
    expect(exportSchemaNote(s.meta.exportSchemaVersion)).toBeNull()
  })

  it.each(MALFORMED)('%s in the detail JSON (no manifest): imports, states nothing', async (_case, json) => {
    const files = withoutManifest(dirFiles(CURRENT_DIAG))
    const name = Object.keys(files).find((f) => f.startsWith('diagnostic_detail_'))!
    // A repeated key: the last one wins in JSON.parse, so this replaces the fixture's own value
    const edited = `${files[name].trim().slice(0, -1)}, "exportSchemaVersion": ${json} }`
    const s = await importZip(await file({ ...files, [name]: edited }))
    expect('exportSchemaVersion' in s.meta).toBe(false)
    expect(s.diagnostics).toBeTruthy()
  })

  it('a malformed manifest value does not hide a valid one in the detail JSON', async () => {
    const s = await importZip(await file(withManifestVersion(dirFiles(CURRENT_DIAG), '"2"')))
    expect(s.meta.exportSchemaVersion).toBe(KNOWN_EXPORT_SCHEMA_VERSION)
  })

  it('an unreadable or non-object manifest: imports by filename, as an unreadable one always did', async () => {
    for (const text of ['{ not json', 'null', '[]', '7', '"text"']) {
      const s = await importZip(await file({ ...dirFiles(LEGACY_DRIVE), 'manifest.json': text }))
      expect(s.trip!.points.length).toBeGreaterThan(0)
      expect('exportSchemaVersion' in s.meta).toBe(false)
    }
  })
})

describe('note on Overview (never in the way)', () => {
  async function shown(files: Files): Promise<string> {
    const s = await importZip(await file(files))
    useStore.setState(storeWithSessions([s], s.id))
    const { container } = render(<OverviewView />)
    expect(container.textContent).toContain(`App v${s.meta.appVersion}`)   // the session's Overview rendered, not an empty state
    return container.textContent ?? ''
  }

  it('a newer export shows it beside the app version', async () => {
    const text = await shown(withManifestVersion(dirFiles(LEGACY_DRIVE), String(FUTURE)))
    expect(text).toContain(`Export schema ${FUTURE} is newer than this Sapphire knows`)
  })

  it.each([
    ['legacy', () => dirFiles(LEGACY_DRIVE)],
    ['current', () => withManifestVersion(dirFiles(LEGACY_DRIVE), String(KNOWN_EXPORT_SCHEMA_VERSION))],
    ['malformed', () => withManifestVersion(dirFiles(LEGACY_DRIVE), '"2"')],
  ])('%s shows no note', async (_case, files) => {
    expect(await shown(files())).not.toContain('Export schema')
  })
})
