import { describe, it, expect } from 'vitest'
import type { TripPoint } from '../types/session'
import { boostSweep, engineCharts, engineFields } from './boostControl'

// #416 ticket 7: Engine's charts and boost sweep, from points shaped like a real openrs_csv_v2 export (invented values).
// TIP actual and target are kPa absolute; the charts show them as gauge pressure against the point's measured baro.

const pt = (i: number, f: Partial<TripPoint>): TripPoint =>
  ({ ts: 1_000_000 + i * 1000, gear: '3', rpm: 4000, baroKpa: 100, ...f }) as TripPoint

describe('engineCharts', () => {
  it('labels the winning gauge sample even when another sample lacks a reference', () => {
    const measured = pt(0, { tipActualKpa: 200, boostTargetKpa: 200, baroKpa: 96.5 })
    const fallback = pt(1, { tipActualKpa: 202, boostTargetKpa: 200, baroKpa: null })
    const [row] = boostSweep([fallback, measured])
    expect(row.baroMeasured).toBe(true)
    expect(row.peakBoostPsi).toBeCloseTo(103.5 * 0.14503773)
    expect(boostSweep([measured, { ...fallback, tipActualKpa: 210 }])[0].baroMeasured).toBe(false)
  })

  it('rejects impossible references already stored in a drive', () => {
    const p = pt(0, { tipActualKpa: 201.325, boostTargetKpa: 210, baroKpa: 0 })
    expect(engineCharts([p], 'kPa')[0].series[0].values[0]).toBeCloseTo(100, 2)
    expect(boostSweep([p])[0].baroMeasured).toBe(false)
  })

  it('actual against target as gauge pressure in the chosen unit, and wastegate duty in %', () => {
    const [pressure, wastegate] = engineCharts([pt(0, { tipActualKpa: 200, boostTargetKpa: 210, wgdcPct: 40 })], 'kPa')
    expect(pressure.unit).toBe('kPa')
    expect(pressure.series.map((s) => s.label)).toEqual(['TIP actual', 'Target'])
    expect(pressure.series[0].values[0]).toBeCloseTo(100, 2)               // 200 kPa absolute − 100 kPa baro
    expect(pressure.series[1].values[0]).toBeCloseTo(110, 2)
    expect(wastegate.unit).toBe('%')
    expect(wastegate.series[0].values).toEqual([40])
  })

  it('no reading is a gap; a point without measured baro is read against standard atmosphere', () => {
    const [pressure] = engineCharts([
      pt(0, { tipActualKpa: null, boostTargetKpa: 150 }),
      pt(1, { tipActualKpa: 201.325, boostTargetKpa: null, baroKpa: null }),
    ], 'kPa')
    expect(pressure.series[0].values[0]).toBeNull()
    expect(pressure.series[0].values[1]).toBeCloseTo(100, 2)               // 201.325 − 101.325
    expect(pressure.series[1].values[0]).toBeCloseTo(50, 2)
    expect(pressure.series[1].values[1]).toBeNull()
  })

  it('polled series are drawn across a run of no reading up to 5 s (the poll\'s spacing), and break at a longer one', () => {
    const [pressure, wastegate] = engineCharts([pt(0, { tipActualKpa: 150, wgdcPct: 30 })], 'PSI')
    expect(pressure.series[0].spanGapsMs).toBe(5000)
    expect(wastegate.series[0].spanGapsMs).toBe(5000)
  })
})

describe('engineFields: why a card is empty', () => {
  it('a column the export does not carry, a column with no reading, or readings', () => {
    expect(engineFields([pt(0, {})])).toEqual({ tipActualKpa: 'absent', boostTargetKpa: 'absent', wgdcPct: 'absent' })
    expect(engineFields([pt(0, { tipActualKpa: null, boostTargetKpa: 150, wgdcPct: null })]))
      .toEqual({ tipActualKpa: 'empty', boostTargetKpa: 'read', wgdcPct: 'empty' })
  })
})

describe('boostSweep: one row per gear, by the app\'s rule (BoostSweepStats)', () => {
  // loaded = target >= 110 kPa and an actual reading on the same point
  const pts = [
    pt(0, { gear: '3', tipActualKpa: 190, boostTargetKpa: 200, wgdcPct: 50 }),   // 10 kPa short
    pt(1, { gear: '3', tipActualKpa: 205, boostTargetKpa: 200, wgdcPct: null }), // 5 kPa over
    pt(2, { gear: '3', tipActualKpa: 180, boostTargetKpa: 100, wgdcPct: 99 }),   // not loaded: target under 110
    pt(3, { gear: '4', tipActualKpa: 220, boostTargetKpa: 240, wgdcPct: 96 }),   // 20 short, wastegate at 96 %
    pt(4, { gear: '4', tipActualKpa: null, boostTargetKpa: 240, wgdcPct: 97 }),  // not loaded: no actual
    pt(5, { gear: 'N', tipActualKpa: 150, boostTargetKpa: 150 }),                // not a gear 1–6
  ]

  it('peak boost, average shortfall, samples and whether duty reached 95 %', () => {
    const rows = boostSweep(pts)
    expect(rows.map((r) => r.gear)).toEqual([3, 4])
    const [g3, g4] = rows
    expect(g3.samples).toBe(2)
    expect(g3.peakBoostPsi).toBeCloseTo(105 * 0.14503773, 4)              // 205 − 100 baro
    expect(g3.avgShortfallPsi).toBeCloseTo(2.5 * 0.14503773, 4)           // (10 + −5) / 2
    expect(g3.maxWgdcPct).toBe(50)
    expect(g3.highDuty).toBe(false)
    expect(g4.samples).toBe(1)
    expect(g4.avgShortfallPsi).toBeCloseTo(20 * 0.14503773, 4)
    expect(g4.highDuty).toBe(true)
  })

  it('keeps a stored out-of-range duty out of both the chart and sweep', () => {
    const old = pt(0, { gear: '3', tipActualKpa: 160, boostTargetKpa: 170, wgdcPct: 199 })
    expect(engineFields([old]).wgdcPct).toBe('empty')
    expect(engineCharts([old], 'kPa')[1].series).toEqual([])
    expect(boostSweep([old])[0].highDuty).toBeNull()
    expect(old.wgdcPct).toBe(199)
  })

  it('a gear with no wastegate reading has no threshold result', () => {
    const [row] = boostSweep([pt(0, { gear: '2', tipActualKpa: 150, boostTargetKpa: 160, wgdcPct: null })])
    expect(row.maxWgdcPct).toBeNull()
    expect(row.highDuty).toBeNull()
  })

  it('peak against standard atmosphere when a sample had no measured baro, and says so', () => {
    const [row] = boostSweep([pt(0, { gear: '2', tipActualKpa: 201.325, boostTargetKpa: 200, baroKpa: null })])
    expect(row.peakBoostPsi).toBeCloseTo(100 * 0.14503773, 4)
    expect(row.baroMeasured).toBe(false)
  })

  it('no loaded sample: no rows', () => {
    expect(boostSweep([pt(0, { tipActualKpa: 100, boostTargetKpa: 105 })])).toEqual([])
  })
})
