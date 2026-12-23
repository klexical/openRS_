import JSZip from 'jszip'
import { describe, expect, it } from 'vitest'
import { importLoadedZip } from './import'
import { sessionCsv } from './export'
import { limitLines, limitsCaption, READINGS } from './readingsChart'
import { compareCards } from './compare'

const current = '0f8-oil-b7-ptu-b1'
const csv = (mapping?: string) => [
  mapping === undefined ? '' : '# openrs_csv_v2 oil_ptu_mapping=' + mapping,
  'timestamp_ms,rpm,oil_c,ptu_c,coolant_c',
  '1000,800,0,-5,0',
  '2000,950,73,45,85',
].join('\r\n')

async function load(source: string, profile?: object) {
  const zip = new JSZip().file('drive_20990101_000000.csv', source)
  if (profile) zip.file('drive_profile_20990101_000000.json', JSON.stringify(profile))
  return (await importLoadedZip(zip, 'test.zip'))[0].trip!
}

describe('#229 drive-specific oil and PTU assignments', () => {
  it('reads the format line per drive, including a BOM, without swapping historical readings', async () => {
    const zip = new JSZip()
      .file('drive_1_20990101_000000.csv', '\uFEFF' + csv(current))
      .file('drive_2_20990101_000000.csv', csv('not_recorded'))
      .file('drive_3_20990101_000000.csv', csv())
      .file('drive_3_20990101_000000_profile.json', JSON.stringify({ drive: { oilPtuMapping: current } }))
    const trips = (await importLoadedZip(zip, 'batch.zip')).map((s) => s.trip!)
    expect(trips.map((t) => t.summary.oilPtuMapping)).toEqual([current, 'not_recorded', current])
    for (const t of trips) expect(t.points.map((p) => [p.oilTempC, p.ptuTempC])).toEqual([[0, -5], [73, 45]])
  })

  it('never infers an assignment from dates, diagnostic snapshots or thermal record format', async () => {
    const trip = await load(csv(), { thermalRecord: { version: 2 }, vehicleState: { oilPtuMapping: current } })
    expect(trip.summary.oilPtuMapping).toBeUndefined()
    expect((await load(csv(), { thermalRecord: { oilPtuMapping: current } })).summary.oilPtuMapping).toBe(current)
  })

  it('keeps unknown, damaged or conflicting labels out of comparisons', async () => {
    const corrected = await load(csv(current))
    const legacy = await load(csv())
    const ambiguous = [
      await load(csv('future')),
      await load(csv(current), { drive: { oilPtuMapping: 'not_recorded' } }),
      await load(csv('not_recorded'), { drive: { oilPtuMapping: current } }),
      await load(csv(current), { thermalRecord: { oilPtuMapping: null } }),
      await load(csv(current), { thermalRecord: { oilPtuMapping: 'future' } }),
      await load('# openrs_csv_v2 oil_ptu_mapping=not_recorded\n' + csv(current)),
    ]
    for (const b of ambiguous) expect(b.summary.oilPtuMapping).toBe('unverified')
    for (const b of [legacy, ...ambiguous]) {
      const cards = compareCards(corrected, b).map((c) => c.label)
      expect(cards).not.toContain('Peak Oil')
      expect(cards).toContain('Peak Coolant')
    }
    expect(compareCards(ambiguous[0], legacy).map((c) => c.label)).not.toContain('Peak Oil')
    expect(compareCards(corrected, corrected).map((c) => c.label)).toContain('Peak Oil')
  })

  it.each(['\n', '# other metadata\n'])('checks every format line before the header, even after %j', async (between) => {
    const b = await load('# openrs_csv_v2 oil_ptu_mapping=' + current + '\n' + between + csv('not_recorded'))
    expect(b.summary.oilPtuMapping).toBe('unverified')
  })

  it('collects conflicting labels even when a different part of the profile is malformed', async () => {
    const b = await load(csv(current), { drive: { oilPtuMapping: 'not_recorded' }, peaks: [null] })
    expect(b.summary.oilPtuMapping).toBe('unverified')
  })

  it('does not silently accept the last of two mapping columns', async () => {
    const data = sessionCsv(await load(csv(current))).split('\n')
    const b = await load(data.map((line, i) => line ? line + (i === 0 ? ',oilPtuMapping' : ',not_recorded') : '').join('\n'))
    expect(b.summary.oilPtuMapping).toBe('unverified')
  })

  it('keeps point labels and profile evidence separate on the first import of a conflicting ZIP', async () => {
    const limits = { warnC: 120, critC: 130, flagThresholdC: 123.5 }
    const other = {
      drive: { oilPtuMapping: 'not_recorded', peakOilTempC: 45 },
      thermalProgression: { oil: { peakC: 45 }, ptu: { peakC: 73 }, coolant: { peakC: 85 } },
      thermalRecord: { basis: 'profile', flagged: true, sensors: { oil: { peakC: 45 }, coolant: { peakC: 85 } },
        segments: [{ profile: 'street', startOffsetMs: 0, limits: { oil: limits, ptu: limits, coolant: limits } }] },
    }
    const trip = await load(csv(current), other)
    expect(trip.summary).toMatchObject({ oilPtuMapping: 'unverified', peakOilTempC: 73 })
    expect(trip.profile!.drive.peakOilTempC).toBe(45)
    expect(trip.profile!.thermalRecord).toMatchObject({ flagged: true, sensors: { oil: { peakC: 45 } } })
    const units = { unitSystem: 'metric', boostUnit: 'PSI' } as const
    for (const key of ['oil', 'ptu']) {
      const r = READINGS.find((r) => r.key === key)!
      expect(limitLines(r, trip, 1000, units)).toEqual([])
      expect(limitsCaption(r, trip)).toContain('unverified')
    }
    expect(limitLines(READINGS.find((r) => r.key === 'coolant')!, trip, 1000, units)).toHaveLength(2)
    expect(trip.thermalProgression?.oil.peakC).toBe(-99)
    expect(trip.thermalProgression?.ptu).toBeUndefined()
    expect(trip.thermalProgression?.coolant.peakC).toBe(85)
  })

  it('a Sapphire CSV round trip preserves the mapping and leaves missing temperatures empty', async () => {
    const trip = await load(csv(current).replace('73,45,85', ',45,85'))
    const data = sessionCsv(trip)
    expect(data.split('\n')[0]).toMatch(/^ts,.*oilPtuMapping$/)
    expect(data.split('\n')[2].split(',')[8]).toBe('')
    const again = await load(data)
    expect(again.summary.oilPtuMapping).toBe(current)
    expect(again.points.map((p) => p.oilTempC)).toEqual([0, -99])
  })

  it('keeps genuine zero peaks in both drives even in Fahrenheit', async () => {
    const trip = await load(csv(current).replace('73,45,85', '0,45,0'))
    const cards = compareCards(trip, trip, 'imperial')
    for (const label of ['Peak Oil', 'Peak Coolant']) {
      expect(cards.find((d) => d.label === label)).toMatchObject({ baseValue: 32, compValue: 32, diff: 0 })
    }
  })

  it('converts temperature comparisons as differences, never applying the Fahrenheit offset to a change', async () => {
    const a = await load(csv(current))
    const b = await load(csv(current).replace('73,45,85', '78,45,84'))
    const cards = compareCards(a, b, 'imperial')
    expect(cards.find((d) => d.label === 'Peak Oil')).toMatchObject({ diff: 9, unit: '°F', pctChange: null })
    expect(cards.find((d) => d.label === 'Peak Coolant')).toMatchObject({ diff: -1.8, unit: '°F', baseValue: 185 })
  })

  it('imports genuine zero and signed temperatures, leaving broken values and blank profile peaks out', async () => {
    const t = await load(csv(current).replace('73,45,85', '73x,Infinity,85 C'), {
      drive: { peakOilTempC: ' ', peakCoolantTempC: true },
      thermalProgression: { oil: { startC: '', peakC: 0, endC: false } },
    })
    expect(t.points[1]).toMatchObject({ oilTempC: -99, ptuTempC: -99, coolantC: -99 })
    expect(t.summary).toMatchObject({ peakOilTempC: 0, peakCoolantC: 0 })
    expect(t.thermalProgression?.oil).toEqual({ startC: -99, peakC: 0, endC: -99 })
  })
})
