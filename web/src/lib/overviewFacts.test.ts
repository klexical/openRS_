import { describe, it, expect } from 'vitest'
import { baroLine, perfRunLines } from './overviewFacts'

// #416 ticket 6: the facts Overview states in words: the barometric pressure, once for the drive, and the performance
// runs. Every expected value is written by hand. Invented values only.

const pts = (baro: (number | null | undefined)[]) => baro.map((b) => (b === undefined ? {} : { baroKpa: b }))

describe('#416 ticket 6: barometric pressure, shown once', () => {
  it('the median of the readings, absolute, in the chosen pressure unit, with kPa beside it', () => {
    expect(baroLine(pts([98.4, 98.6, null, 98.5]), 'PSI')).toBe('Barometric pressure: 14.29 PSI absolute (98.5 kPa), from 3 readings.')
    expect(baroLine(pts([98.4, 98.6, 98.5]), 'kPa')).toBe('Barometric pressure: 98.5 kPa absolute, from 3 readings.')
    expect(baroLine(pts([100]), 'bar')).toBe('Barometric pressure: 1.000 bar absolute (100.0 kPa), from 1 reading.')
  })

  it('a drive with no reading says so; a drive stored before Sapphire read it says that instead', () => {
    expect(baroLine(pts([null, null]), 'PSI')).toBe('Barometric pressure: no reading in this drive.')
    expect(baroLine(pts([undefined, undefined]), 'PSI'))
      .toBe('Barometric pressure: not read for this drive (imported before Sapphire read it; to see it, delete the drive and import its export again).')
  })
})

describe('#416 ticket 6: performance runs', () => {
  it('each run with its 0–60 time, its 0–100 time when it reached 100 (#441), and its launch RPM', () => {
    expect(perfRunLines([
      { type: '0-100', timeMs: 4800, timeTo100Ms: 11900, launchRpm: 4000 },
      { type: '0-60', timeMs: 5100 },
    ])).toEqual(['0–60 mph 4.80 s, 0–100 mph 11.90 s, launch 4000 rpm', '0–60 mph 5.10 s'])
  })

  it('a 0–100 run whose export carries no 0–100 time does not show its 0–60 time as one (#441)', () => {
    expect(perfRunLines([{ type: '0-100', timeMs: 4800 }])).toEqual(['0–60 mph 4.80 s, 0–100 mph not in this export'])
  })

  it('no runs, no lines', () => {
    expect(perfRunLines(undefined)).toEqual([])
    expect(perfRunLines([])).toEqual([])
  })
})
