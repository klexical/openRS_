import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, cleanup } from '@testing-library/react'
import type { ThermalProgression } from '../../types/session'

// #498: the Thermal Progression chart's axis, peak labels and start-to-peak deltas follow the units setting and name the
// unit; a delta converts as a difference (× 1.8, no +32), as the app's `UserPrefs.displayTempDelta`. Invented curves.

const { useSettings } = await import('../../store/settings')
const { ThermalProgressionChart } = await import('./ThermalProgressionChart')

const curve = (startC: number, peakC: number, endC: number) => ({ startC, peakC, endC })
// The oil and coolant curves of the rc.6 TRACK fixture (import.androidExport.test.tsx, '1-track')
const DATA: ThermalProgression = { oil: curve(62, 131, 112), coolant: curve(58, 104, 96) }
const MONO_ADVANCE = 0.6   // JetBrains Mono: every glyph is 600 / 1000 em wide

function chart(unitSystem: 'metric' | 'imperial', data: ThermalProgression = DATA) {
  useSettings.setState({ unitSystem })
  const { container } = render(<ThermalProgressionChart data={data} />)
  const texts = [...container.querySelectorAll('text')]
  const svg = container.querySelector('svg')!
  const [, , width] = svg.getAttribute('viewBox')!.split(' ').map(Number)
  // y-axis tick labels are anchored "end" at the plot's left edge
  const axis = texts.filter((t) => t.getAttribute('text-anchor') === 'end').map((t) => t.textContent ?? '')
  const bold = texts.filter((t) => t.getAttribute('font-weight') === 'bold').map((t) => t.textContent ?? '')
  const deltaEls = texts.filter((t) => /^[+-]?\d+°/.test(t.textContent ?? '') && t.parentElement?.getAttribute('text-anchor') === 'middle' && !t.hasAttribute('font-weight'))
  return { texts, width, axis, peaks: bold, deltas: deltaEls.map((t) => t.textContent ?? ''), deltaEls }
}

beforeEach(() => {
  vi.stubGlobal('localStorage', { getItem: () => null, setItem: () => {}, removeItem: () => {} })
})
afterEach(() => { cleanup(); vi.unstubAllGlobals(); useSettings.setState({ unitSystem: 'metric' }) })

describe('#498 Thermal Progression follows the units setting', () => {
  it('keeps a real peak without drawing a missing start, an end above the peak or a made-up delta', () => {
    const { peaks, deltas } = chart('metric', { oil: curve(-99, 90, 91), coolant: curve(0, 80, 77) })
    expect(peaks).toEqual(['90°C', '80°C'])
    expect(deltas).toEqual(['+80°C'])
    expect(document.querySelectorAll('circle')).toHaveLength(4)
  })

  it('never draws a non-finite endpoint from a previously stored drive', () => {
    const { deltas } = chart('imperial', { oil: curve(60, 90, Infinity), coolant: curve(0, NaN, 0) })
    expect(deltas).toEqual(['+54°F'])
    expect(document.querySelectorAll('circle')).toHaveLength(2)
    expect(document.querySelector('svg')?.outerHTML).not.toMatch(/NaN|Infinity/)
  })

  it('imperial: peaks in °F, as the Thermal Record card prints them', () => {
    const { peaks } = chart('imperial')
    expect(peaks).toEqual(['268°F', '219°F'])          // 131 °C → 267.8 °F, 104 °C → 219.2 °F
  })

  it('imperial: a delta is a difference, × 1.8 with no +32', () => {
    const { deltas } = chart('imperial')
    expect(deltas).toEqual(['+124°F', '+83°F'])        // Δ 69 °C → 124.2 °F, Δ 46 °C → 82.8 °F
  })

  it('imperial: every axis tick is a °F value, named, on a scale that starts at a round ten of °F', () => {
    const { axis } = chart('imperial')
    expect(axis.length).toBe(5)
    for (const a of axis) expect(a).toMatch(/^-?\d+°F$/)
    const values = axis.map((a) => parseInt(a, 10))
    // the plot spans the converted readings: coolant start 58 °C = 136.4 °F, oil peak 131 °C = 267.8 °F
    expect(Math.min(...values)).toBeLessThanOrEqual(136)
    expect(Math.max(...values)).toBeGreaterThanOrEqual(268)
    expect(values[0] % 10).toBe(0)
  })

  it('metric: the same figures in °C, the unit named', () => {
    const { peaks, deltas, axis } = chart('metric')
    expect(peaks).toEqual(['131°C', '104°C'])
    expect(deltas).toEqual(['+69°C', '+46°C'])
    for (const a of axis) expect(a).toMatch(/^-?\d+°C$/)
  })

  it('an impossible start above the peak gives no delta in either unit, as in the thermal record', () => {
    const cooling: ThermalProgression = { oil: curve(90, 85, 80), coolant: curve(-99, -99, -99) }
    expect(chart('imperial', cooling)).toMatchObject({ peaks: ['185°F'], deltas: [] })
    cleanup()
    expect(chart('metric', cooling)).toMatchObject({ peaks: ['85°C'], deltas: [] })
  })

  it('keeps the minus sign for real sub-zero readings in both units', () => {
    const cold: ThermalProgression = { oil: curve(-25, -20, -22), coolant: curve(-99, -99, -99) }
    expect(chart('imperial', cold)).toMatchObject({ peaks: ['-4°F'], deltas: ['+9°F'] })
    cleanup()
    expect(chart('metric', cold)).toMatchObject({ peaks: ['-20°C'], deltas: ['+5°C'] })
  })

  it.each(['metric', 'imperial'] as const)('separates equal peak and rise labels in %s', (unit) => {
    const same = curve(90, 98, 90)
    const { texts, deltaEls } = chart(unit, { oil: same, coolant: same, rdu: same, ptu: same })
    const values = texts.filter((t) => t.getAttribute('font-weight') === 'bold' || deltaEls.includes(t))
    expect(values).toHaveLength(8)
    expect(values.every((v) => Number(v.getAttribute('font-size') ?? v.closest('g[font-size]')?.getAttribute('font-size')) >= 11)).toBe(true)
    expect(new Set(values.map((t) => [t.getAttribute('x'), t.getAttribute('y')].join(','))).size).toBe(8)
    expect(texts.some((t) => t.textContent === 'Rise')).toBe(true)
  })

  it('keeps distinct axis labels with all readings at zero', () => {
    const same = curve(0, 0, 0)
    const { axis } = chart('metric', { oil: same, coolant: same })
    expect(new Set(axis).size).toBe(axis.length)
  })

  it('the widest delta label fits inside the chart, not clipped at its right edge', () => {
    const { deltaEls, width } = chart('imperial', { oil: curve(-20, 150, 140), coolant: curve(-99, -99, -99) })
    expect(deltaEls.map((t) => t.textContent)).toEqual(['+306°F'])
    for (const t of deltaEls) {
      const half = (t.textContent ?? '').length * MONO_ADVANCE * Number(t.getAttribute('font-size')) / 2
      const x = Number(t.getAttribute('x'))
      expect(x - half).toBeGreaterThanOrEqual(0)
      expect(x + half).toBeLessThanOrEqual(width)
    }
  })
})
