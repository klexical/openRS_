import { describe, it, expect } from 'vitest'
import type { TripData, TripPoint } from '../types/session'
import {
  availableReadings, canAdd, driveEvents, kindUnit, limitLines, limitsCaption, QUICK_SETS, quickSetKeys, rangeStats,
  READINGS, readingsSummary, readingValues, showValue,
} from './readingsChart'

// #806: Readings over time. What the chart offers, draws and says is worked out here from the drive's own data.
// Invented data only.

const METRIC = { unitSystem: 'metric', boostUnit: 'PSI' } as const
const IMPERIAL = { unitSystem: 'imperial', boostUnit: 'bar' } as const
const reading = (key: string) => READINGS.find((r) => r.key === key)!

/** A point with no reading for anything but time: every sentinel the import writes. */
function point(i: number, over: Partial<TripPoint> = {}): TripPoint {
  return {
    ts: 1_000_000 + i * 1000, lat: 0, lng: 0, rpm: null, boostPsi: null, speedKph: null, coolantC: -99, oilTempC: -99, rduTempC: -99,
    ptuTempC: -99, ambientC: -99, latG: 0, longG: 0, fuelPct: -1, wheelSpeedFL: 0, wheelSpeedFR: 0, wheelSpeedRL: 0, wheelSpeedRR: 0,
    driveMode: 'Normal', awdTorqueL: 0, awdTorqueR: 0, gear: '', throttlePct: -1, tirePressLF: -1, tirePressRF: -1, tirePressLR: -1,
    tirePressRR: -1, tireTempLF: -99, tireTempRF: -99, tireTempLR: -99, tireTempRR: -99, brakePressure: 0, steeringAngle: 0, raceReady: false,
    ...over,
  } as TripPoint
}
const trip = (points: TripPoint[], over: Partial<TripData> = {}): TripData => ({ points, summary: {} as TripData['summary'], ...over })
const lim = (warnC: number, critC: number) => ({ warnC, critC, flagThresholdC: critC * 0.95 })

describe('which readings a drive offers', () => {
  it('a reading with no value, or only its sentinel, is not offered; a genuine 0 is', () => {
    const points = [point(0, { oilTempC: 0, speedKph: 0, fuelPct: 0 }), point(1, { oilTempC: 4 })]
    expect(availableReadings(points).map((r) => r.key)).toEqual(['oil', 'speed'])
  })

  it('a column an older export lacks reads 0 at every point: not offered until it has moved off 0', () => {
    expect(availableReadings([point(0), point(1)]).map((r) => r.key)).toEqual([])
    expect(availableReadings([point(0), point(1, { latG: 0.2, awdTorqueL: 40 })]).map((r) => r.key)).toEqual(['latG', 'awdL'])
  })

  it('boost is one reading per measurement, never joined (#207)', () => {
    const points = [point(0, { boostPsi: 3, boostSource: 'TIP_033E' }), point(1, { boostPsi: 5, boostSource: 'CAN_0F8' }), point(2, { boostPsi: 0 })]
    const offered = availableReadings(points)
    expect(offered.map((r) => r.label)).toEqual(['TIP', 'BOOST 0x0F8', 'BOOST (source not recorded)'])
    expect(readingValues(offered[0], points, METRIC)).toEqual([3, null, null])
    expect(readingValues(offered[1], points, METRIC)).toEqual([null, 5, null])
    expect(readingValues(offered[2], points, METRIC)).toEqual([null, null, 0])
  })

  it('a quick set keeps only the readings the drive has, and is offered only for a reading it is named for', () => {
    const offered = availableReadings([point(0, { oilTempC: 20, coolantC: 30, rpm: 900 })])
    expect(quickSetKeys(QUICK_SETS[0], offered)).toEqual(['oil', 'coolant'])
    // RPM rides along with boost; it does not make a Boost set on its own
    expect(quickSetKeys(QUICK_SETS[1], offered)).toEqual([])
    expect(quickSetKeys(QUICK_SETS[3], offered)).toEqual([])
    const boosted = availableReadings([point(0, { rpm: 900, boostPsi: 2, boostSource: 'TIP_033E' })])
    expect(quickSetKeys(QUICK_SETS[1], boosted)).toEqual(['boostTip', 'rpm'])
  })

  it('two kinds of reading at once: a third kind cannot be added, another of a kind already there can', () => {
    const chosen = [reading('oil'), reading('speed')]
    expect(canAdd(reading('coolant'), chosen)).toBe(true)
    expect(canAdd(reading('rpm'), chosen)).toBe(false)
    expect(canAdd(reading('rpm'), [reading('oil')])).toBe(true)
  })
})

describe('units', () => {
  it('values are converted once, to the unit the axis is headed with; a missing reading stays a gap', () => {
    const points = [point(0, { oilTempC: 100, speedKph: 100, boostPsi: 14.5038, boostSource: 'TIP_033E' }), point(1)]
    expect(readingValues(reading('oil'), points, IMPERIAL)).toEqual([212, null])
    expect(readingValues(reading('speed'), points, IMPERIAL)[0]).toBeCloseTo(62.14, 1)
    expect(readingValues(reading('boostTip'), points, IMPERIAL)[0]).toBeCloseTo(1, 2)
    expect(kindUnit('temp', IMPERIAL)).toBe('°F')
    expect(kindUnit('boost', IMPERIAL)).toBe('bar')
    expect(showValue(reading('boostTip'), 1.004, IMPERIAL)).toBe('1.00')
    expect(showValue(reading('oil'), null, METRIC)).toBe('—')
  })

  it('brake pressure has no unit: the app records it without one', () => {
    expect(kindUnit('brake', METRIC)).toBe('')
  })
})

describe('the saved limits', () => {
  const points = [point(0, { oilTempC: 50 }), point(600, { oilTempC: 90 }), point(1200, { oilTempC: 95 })]
  const profile = (thermalRecord: unknown, startTime = points[0].ts) => ({ version: 1, drive: { startTime }, thermalRecord }) as TripData['profile']

  it('each profile segment gives a warning and a critical line over the stretch it was in effect', () => {
    const t = trip(points, { profile: profile({ basis: 'profile', flagged: false, sensors: {}, segments: [
      { profile: 'street', startOffsetMs: 0, peaksC: {}, limits: { oil: lim(120, 130) } },
      { profile: 'race', startOffsetMs: 600_000, peaksC: {}, limits: { oil: lim(100, 110) } },
    ] }) })
    expect(limitLines(reading('oil'), t, 1_200_000, METRIC)).toEqual([
      { label: 'Oil warning', value: 120, fromMs: 0, toMs: 600_000, kind: 'warn' },
      { label: 'Oil critical', value: 130, fromMs: 0, toMs: 600_000, kind: 'crit' },
      { label: 'Oil warning', value: 100, fromMs: 600_000, toMs: 1_200_000, kind: 'warn' },
      { label: 'Oil critical', value: 110, fromMs: 600_000, toMs: 1_200_000, kind: 'crit' },
    ])
    expect(limitLines(reading('oil'), t, 1_200_000, IMPERIAL)[0].value).toBe(248)
    expect(limitsCaption(reading('oil'), t)).toBe('Dashed lines: the oil warning and critical limits saved with this drive (Street, then Race profile).')
  })

  it('a sensor the record has no limits for, and a reading no limit applies to, get no line', () => {
    const t = trip(points, { profile: profile({ basis: 'profile', flagged: false, sensors: {}, segments: [
      { profile: 'street', startOffsetMs: 0, peaksC: {}, limits: { oil: lim(120, 130) } }] }) })
    expect(limitLines(reading('coolant'), t, 1_200_000, METRIC)).toEqual([])
    expect(limitsCaption(reading('coolant'), t)).toBe('This drive has no saved coolant limits, so none are drawn.')
    expect(limitLines(reading('speed'), t, 1_200_000, METRIC)).toEqual([])
    expect(limitsCaption(reading('speed'), t)).toBe('')
    expect(limitsCaption(null, t)).toBe('')
  })

  it.each([METRIC, IMPERIAL])('does not draw a stored invalid threshold in %o', units => {
    const old = trip(points, { profile: profile({ basis: 'profile', flagged: false, sensors: {}, segments: [
      { profile: 'street', startOffsetMs: 0, peaksC: {}, limits: { oil: lim(-99, 130) } },
      { profile: 'race', startOffsetMs: 600_000, peaksC: {}, limits: { oil: lim(100, 110) } },
    ] }) })
    expect(limitLines(reading('oil'), old, 1_200_000, units)).toHaveLength(2)
    expect(limitLines(reading('oil'), old, 1_200_000, units).every(line => line.fromMs === 600_000)).toBe(true)
    expect(limitsCaption(reading('oil'), old)).not.toContain('Street')
    const legacy = trip(points, { profile: profile({ basis: 'legacy', flagged: false, sensors: {
      oil: { driveEndC: 95, fixedLimitC: -99, flagThresholdC: null, flagged: false },
    } }) })
    expect(limitLines(reading('oil'), legacy, 1_200_000, units)).toEqual([])
    expect(limitsCaption(reading('oil'), legacy)).toContain('none are drawn')
  })

  it('a drive from before limits were saved shows its old fixed limit; a drive with no record shows none', () => {
    const legacy = trip(points, { profile: profile({ basis: 'legacy', flagged: false, sensors: { oil: { driveEndC: 95, fixedLimitC: 125, flagThresholdC: null, flagged: false } } }) })
    expect(limitLines(reading('oil'), legacy, 1_200_000, METRIC)).toEqual([{ label: 'Oil old fixed limit', value: 125, fromMs: 0, toMs: 1_200_000, kind: 'fixed' }])
    expect(limitsCaption(reading('oil'), legacy)).toBe('Dashed line: the old fixed limit this drive was judged against.')
    const none = trip(points, { profile: profile({ basis: 'none', reason: 'absent' }) })
    expect(limitLines(reading('oil'), none, 1_200_000, METRIC)).toEqual([])
    expect(limitsCaption(reading('oil'), none)).toBe('This drive has no saved limits, so none are drawn.')
    expect(limitLines(reading('oil'), trip(points), 1_200_000, METRIC)).toEqual([])
  })
})

describe('the drive\'s events', () => {
  it('moving off after a standing start, each mode change, Race Ready turning on, and bookmarks, in order', () => {
    const points = [
      point(0, { speedKph: 0 }), point(40, { speedKph: 3 }), point(45, { speedKph: 12 }),
      point(100, { speedKph: 60, driveMode: 'Sport' }), point(150, { speedKph: 60, driveMode: 'Sport', raceReady: true }),
      point(200, { speedKph: 60, driveMode: 'Sport', raceReady: true }),
    ]
    const t = trip(points, { bookmarks: [
      { timestamp: points[0].ts + 120_000, lat: 0, lng: 0, label: '', speedKph: 0, rpm: 0 },
      { timestamp: 0, lat: 0, lng: 0, label: 'Noise from the rear', speedKph: 0, rpm: 0, relMs: 170_000 },
      { timestamp: points[0].ts + 900_000, lat: 0, lng: 0, label: 'After the end', speedKph: 0, rpm: 0 },
    ] })
    expect(driveEvents(t)).toEqual([
      { atMs: 45_000, label: 'Moves off' },
      { atMs: 100_000, label: 'Sport mode' },
      { atMs: 120_000, label: 'Bookmark' },
      { atMs: 150_000, label: 'Race Ready' },
      { atMs: 170_000, label: 'Noise from the rear' },
    ])
  })

  it('a recording that starts moving, or moves within 30 s, has no "Moves off" marker', () => {
    expect(driveEvents(trip([point(0, { speedKph: 30 }), point(60, { speedKph: 40 })]))).toEqual([])
    expect(driveEvents(trip([point(0, { speedKph: 0 }), point(20, { speedKph: 40 })]))).toEqual([])
    expect(driveEvents(trip([]))).toEqual([])
  })
})

describe('the table and the summary', () => {
  const xs = [0, 1000, 2000, 3000, 4000]
  const values = [null, 10, 30, 20, null]

  it('first, lowest, highest and last among the samples in the range; no reading there is all "no reading"', () => {
    expect(rangeStats(values, xs, null)).toEqual({ first: 10, lowest: 10, highest: 30, last: 20 })
    expect(rangeStats(values, xs, { from: 2000, to: 4000 })).toEqual({ first: 30, lowest: 20, highest: 30, last: 20 })
    expect(rangeStats(values, xs, { from: 4000, to: 4000 })).toEqual({ first: null, lowest: null, highest: null, last: null })
  })

  it('the summary names each reading\'s lowest and highest in the range and the events in it', () => {
    const chosen = [reading('oil'), reading('brake'), reading('latG')]
    const all = [values, [null, null, null, null, null], [0, 0.25, -0.5, 0, 0]]
    const events = [{ atMs: 1000, label: 'Moves off' }, { atMs: 3500, label: 'Sport mode' }]
    expect(readingsSummary(chosen, all, xs, null, events, METRIC)).toBe(
      'Readings over time, whole drive: Oil (°C) lowest 10, highest 30; Brake pressure no reading; Lateral G (G) lowest -0.50, highest 0.25. Events: Moves off at 0:01; Sport mode at 0:03.')
    expect(readingsSummary([chosen[0]], [values], xs, { from: 2000, to: 3000 }, events, METRIC)).toBe(
      'Readings over time, 0:02 – 0:03: Oil (°C) lowest 20, highest 30.')
    expect(readingsSummary([], [], xs, null, events, METRIC)).toBe('Readings over time: no reading on the chart.')
  })
})

it('omits out-of-range legacy commands from Readings and retains a genuine zero', () => {
  const old = [point(0, { wgdcPct: 199.21875 }), point(1, { wgdcPct: -1 })]
  expect(availableReadings(old)).toEqual([])
  const points = [...old, point(2, { wgdcPct: 0 })]
  expect(availableReadings(points).map((r) => r.key)).toEqual(['wgdc'])
  expect(readingValues(reading('wgdc'), points, METRIC)).toEqual([null, null, 0])
})

it('keeps both sides of the command threshold distinct in Readings summaries', () => {
  const values = [[94.9981689453125, 95.001220703125]]
  expect(readingsSummary([reading('wgdc')], values, [0, 1], null, [], METRIC)).toContain('lowest <95, highest 95')
  expect(readingsSummary([reading('throttle')], values, [0, 1], null, [], METRIC)).toContain('lowest 95, highest 95')
})
