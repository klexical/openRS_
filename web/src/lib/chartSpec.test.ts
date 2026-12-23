import { describe, it, expect } from 'vitest'
import type { TripPoint } from '../types/session'
import { chartSummary, overviewCharts, drawnReadings, readingAt, type ChartSpec, type ChartUnits } from './chartSpec'

// #416 ticket 5: a view describes a chart as data, and one adapter draws it. These tests hold the description at the
// module's public functions: units converted once, an empty value a gap (never 0), a genuine 0 kept, and the short text
// summary each chart carries. Every expected value is written by hand. Invented values only.

const T0 = 4_000_000_000_000
function pt(offsetMs: number, over: Partial<TripPoint> = {}): TripPoint {
  return {
    ts: T0 + offsetMs, lat: 0, lng: 0, rpm: 2000, boostPsi: 5, boostSource: 'TIP_033E', speedKph: 100,
    coolantC: 90, oilTempC: 100, rduTempC: -99, ptuTempC: -99, latG: 0, longG: 0, fuelPct: 50,
    wheelSpeedFL: 0, wheelSpeedFR: 0, wheelSpeedRL: 0, wheelSpeedRR: 0, awdTorqueL: 0, awdTorqueR: 0,
    throttlePct: -1, brakePressure: 0, steeringAngle: 0, tirePressLF: -1, tirePressRF: -1, tirePressLR: -1, tirePressRR: -1,
    tireTempLF: -99, tireTempRF: -99, tireTempLR: -99, tireTempRR: -99, driveMode: 'NORMAL', raceReady: false,
    ...over,
  } as TripPoint
}
const metric: ChartUnits = { unitSystem: 'metric', boostUnit: 'PSI' }
const imperial: ChartUnits = { unitSystem: 'imperial', boostUnit: 'bar' }

describe('#416 ticket 5: charts described as data', () => {
  it('Overview describes speed, RPM and boost, timed in ms from the first point', () => {
    const specs = overviewCharts([pt(0), pt(1000), pt(2500)], metric)
    expect(specs.map((s) => s.id)).toEqual(['speed', 'rpm', 'boost'])
    for (const s of specs) expect(s.xs).toEqual([0, 1000, 2500])
  })

  it('units are converted once, in the description: a chart never sees km/h when the setting is mph', () => {
    const [speed, , boost] = overviewCharts([pt(0, { speedKph: 100, boostPsi: 14.5038 })], imperial)
    expect(speed.unit).toBe('MPH')
    expect(speed.series[0].values[0]).toBeCloseTo(62.137, 2)
    expect(boost.unit).toBe('bar')
    expect(boost.series[0].values[0]).toBeCloseTo(1.0, 3)
  })

  it('an empty value is a gap (null), never 0; a genuine 0 stays a 0', () => {
    const [speed, rpm, boost] = overviewCharts([
      pt(0, { speedKph: 0, rpm: 0, boostPsi: 0 }),
      pt(1000, { speedKph: NaN, rpm: NaN, boostPsi: null }),
    ], metric)
    expect(speed.series[0].values).toEqual([0, null])
    expect(rpm.series[0].values).toEqual([0, null])
    expect(boost.series[0].values).toEqual([0, null])
  })

  it('boost keeps one series per measurement, never joined (#207); a measurement the drive lacks has no series', () => {
    const [, , boost] = overviewCharts([
      pt(0, { boostPsi: 6, boostSource: 'TIP_033E' }),
      pt(1000, { boostPsi: 4, boostSource: 'CAN_0F8' }),
    ], metric)
    expect(boost.series.map((s) => s.key)).toEqual(['boostTip', 'boostCan'])
    expect(boost.series[0].values).toEqual([6, null])
    expect(boost.series[1].values).toEqual([null, 4])
  })

  it('a chart with no reading at all says so instead of drawing an empty chart', () => {
    const [, , boost] = overviewCharts([pt(0, { boostPsi: null }), pt(1000, { boostPsi: null })], metric)
    expect(boost.series).toEqual([])
    expect(chartSummary(boost, null)).toBe('Boost: no reading in this drive.')
  })
})

describe('#416 ticket 5: each chart has a short text summary', () => {
  const pts = [pt(0, { speedKph: 20 }), pt(60_000, { speedKph: 140 }), pt(120_000, { speedKph: NaN }), pt(180_000, { speedKph: 60 })]
  const [speed] = overviewCharts(pts, metric)

  it('names the chart, its unit, the lowest and highest reading over the whole drive, and the gaps', () => {
    expect(chartSummary(speed, null)).toBe('Speed (KPH), whole drive: lowest 20, highest 140. 1 sample with no reading.')
  })

  it('follows the range: only the readings inside it', () => {
    expect(chartSummary(speed, { from: 100_000, to: 180_000 }))
      .toBe('Speed (KPH), 1:40 – 3:00: lowest 60, highest 60. 1 sample with no reading.')
    expect(chartSummary(speed, { from: 150_000, to: 170_000 })).toBe('Speed (KPH), 2:30 – 2:50: no reading in this range.')
  })

  it('a chart of several series names each one', () => {
    const [, , boost] = overviewCharts([
      pt(0, { boostPsi: 6, boostSource: 'TIP_033E' }),
      pt(1000, { boostPsi: 4, boostSource: 'CAN_0F8' }),
    ], metric)
    expect(chartSummary(boost, null))
      .toBe('Boost (PSI), whole drive: TIP lowest 6, highest 6, 1 sample with no reading; BOOST 0x0F8 lowest 4, highest 4, 1 sample with no reading.')
  })
})

// #667 review: a polled line is drawn across a run of no reading up to spanGapsMs, so the readout and the summary
// follow what is drawn: inside such a run the readout shows the nearer reading, and the summary does not count it.
describe('#416 ticket 7: readout and summary follow a spanned polled line', () => {
  const spec: ChartSpec = {
    id: 'p', title: 'Polled', unit: '%', xs: [0, 1000, 2000, 3000, 10000, 11000], decimals: 0,
    series: [{ key: 'w', label: 'WGDC', role: 'wgdc', spanGapsMs: 5000, values: [10, null, null, 40, null, 60] }],
  }
  it('inside a short run the readout shows the nearer reading; the earlier one on a tie', () => {
    expect(readingAt(spec.series[0], spec.xs, 1)).toBe(10)
    expect(readingAt(spec.series[0], spec.xs, 2)).toBe(40)
  })
  it('a run longer than spanGapsMs stays a gap; a series without spanGapsMs is unchanged', () => {
    expect(readingAt(spec.series[0], spec.xs, 4)).toBeNull()
    expect(readingAt({ ...spec.series[0], spanGapsMs: undefined }, spec.xs, 1)).toBeNull()
  })
  it('the summary counts only the samples in runs the line breaks at', () => {
    expect(chartSummary(spec, null)).toBe('Polled (%), whole drive: lowest 10, highest 60. 1 sample with no reading.')
  })
})

// #667 review nit: the summary worked each sample of a run of no reading out on its own, walking the run both ways, so
// a long run cost the square of its length. It is one pass now: the reads of the values stay in proportion to the drive.
describe('#416 ticket 7: the summary reads a long spanned run once', () => {
  it('a run of 2,000 samples with no reading costs reads in proportion to it, not to its square', () => {
    const n = 2002
    const raw: (number | null)[] = Array.from({ length: n }, (_, i) => (i === 0 ? 5 : i === n - 1 ? 7 : null))
    let reads = 0
    const values = new Proxy(raw, {
      get(t, p, r) { if (typeof p === 'string' && /^\d+$/.test(p)) reads++; return Reflect.get(t, p, r) },
    })
    const spec: ChartSpec = { id: 'p', title: 'Polled', unit: '%', decimals: 0, xs: raw.map((_, i) => i),
      series: [{ key: 'w', label: 'WGDC', role: 'wgdc', spanGapsMs: 10_000, values }] }
    expect(chartSummary(spec, null)).toBe('Polled (%), whole drive: lowest 5, highest 7.')
    expect(reads).toBeLessThan(10 * n)
  })
  it('the summary and the readout agree at every sample', () => {
    const xs = [0, 1000, 2000, 3000, 9000, 10_000, 11_000, 12_000]
    const s = { key: 'w', label: 'WGDC', role: 'wgdc' as const, spanGapsMs: 5000, values: [null, 10, null, 40, null, null, 60, null] }
    expect(drawnReadings(s, xs)).toEqual(xs.map((_, i) => readingAt(s, xs, i)))
    expect(drawnReadings(s, xs)).toEqual([null, 10, 10, 40, null, null, 60, null])
  })
})

it('reports the actual side of the high command threshold in the Engine chart summary', () => {
  const spec: ChartSpec = {
    id: 'wastegate', title: 'Wastegate duty', unit: '%', xs: [0, 1], decimals: 0,
    series: [{ key: 'wgdc', label: 'Wastegate duty', role: 'wgdc', values: [94.9981689453125, 95.001220703125] }],
  }
  expect(chartSummary(spec, null)).toContain('lowest <95, highest 95')
})
