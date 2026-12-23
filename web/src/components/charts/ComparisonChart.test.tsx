import { describe, it, expect, afterEach, vi } from 'vitest'
import { render, cleanup } from '@testing-library/react'
import type { ReactNode } from 'react'
import type { Session, TripPoint } from '../../types/session'

// Capture the rows handed to Recharts (jsdom has no layout, so ResponsiveContainer would render nothing).
const seen = vi.hoisted(() => ({ data: [] as Record<string, number | null>[] }))
vi.mock('recharts', async (importOriginal) => ({
  ...(await importOriginal<typeof import('recharts')>()),
  ResponsiveContainer: ({ children }: { children: ReactNode }) => <>{children}</>,
  LineChart: ({ data }: { data: Record<string, number | null>[] }) => { seen.data = data; return null },
}))
const { ComparisonChart } = await import('./ComparisonChart')

afterEach(cleanup)

const pt = (ts: number, coolantC: number, throttlePct: number) => ({ ts, coolantC, oilTempC: 90, throttlePct, rpm: 0 }) as TripPoint
const session = (id: string, points: TripPoint[]) => ({ id, name: id, trip: { points } }) as unknown as Session

describe('ComparisonChart missing readings', () => {
  // Session A: coolant not yet received for the first half, then 0 °C (a real cold reading), then warm.
  const a = session('a', [pt(0, -99, -1), pt(1000, -99, -1), pt(2000, 0, 0), pt(3000, 80, 40)])
  const b = session('b', [pt(0, 20, 10), pt(3000, 90, 50)])

  it('a missing temperature is null in the overlay rows (a gap), never a fabricated 0', () => {
    render(<ComparisonChart sessions={[a, b]} dataKey="coolantC" label="Coolant" />)
    expect(seen.data[0]).toMatchObject({ s0: null, s1: 20 })
    expect(seen.data.at(-1)).toMatchObject({ s0: 80, s1: 90 })
    const s0 = seen.data.map((r) => r.s0)
    expect(s0.filter((v) => v === null).length).toBeGreaterThan(0)
    expect(seen.data.find(r => Math.abs(r.t! - 100 / 3) < 1e-8)?.s0).toBeNull()
    expect(seen.data.find(r => Math.abs(r.t! - 200 / 3) < 1e-8)?.s0).toBe(0)
    expect(seen.data.filter(r => r.t! < 200 / 3 - 1e-8).every(r => r.s0 === null)).toBe(true)
    expect(s0).toContain(0)                       // the genuine 0 °C reading is kept
  })

  it('converts overlay values to the selected unit without filling gaps', () => {
    render(<ComparisonChart sessions={[a, b]} dataKey="coolantC" label="Coolant (°F)" unitSystem="imperial" />)
    expect(seen.data[0]).toMatchObject({ s0: null, s1: 68 })
    expect(seen.data.at(-1)).toMatchObject({ s0: 176, s1: 194 })
    expect(seen.data.map((p) => p.s0)).toContain(32)
  })

  it('keeps a one-point gap even between the centers of two overlay bins', () => {
    const points = Array.from({ length: 401 }, (_, i) => pt(i * 1000, i === 37 ? -99 : 90, 10))
    render(<ComparisonChart sessions={[session('long', points)]} dataKey="coolantC" label="Coolant" />)
    const gaps = seen.data.filter(p => p.s0 === null)
    expect(gaps.some(r => Math.abs(r.t! - 3700 / 400) < 1e-8)).toBe(true)
    expect(gaps.every(r => r.t! > 3600 / 400 && r.t! < 3800 / 400)).toBe(true)
    expect(seen.data.filter(r => r.t! > 3600 / 400 + 1e-8 && r.t! < 3800 / 400 - 1e-8).every(r => r.s0 === null)).toBe(true)
    expect(seen.data.find(r => Math.abs(r.t! - 3600 / 400) < 1e-8)?.s0).toBe(90)
    expect(seen.data.find(r => Math.abs(r.t! - 3800 / 400) < 1e-8)?.s0).toBe(90)
    expect(seen.data[0].s0).toBe(90)
    expect(seen.data.at(-1)?.s0).toBe(90)
  })

  it('keeps valid runs and zeros when every interval also holds a gap, independently by session', () => {
    const samples = Array.from({ length: 1991 }, (_, i) => pt(i * 1000, i % 10 === 1 ? -99 : i === 0 ? 0 : 90, 10))
    render(<ComparisonChart sessions={[session('long', samples), b]} dataKey="coolantC" label="Coolant" />)
    expect(seen.data[0]).toMatchObject({ t: 0, s0: 0, s1: 20 })
    expect(seen.data.filter((r) => r.s0 == null)).toHaveLength(199)
    expect(seen.data.filter((r) => r.s0 === 90).length).toBeGreaterThanOrEqual(199)
    expect(seen.data.some((r, i) => r.s0 === 90 && seen.data[i + 1]?.s0 === 90)).toBe(true)
    expect(seen.data.every((r) => r.s1 != null)).toBe(true)
    expect(seen.data.find((r) => r.s0 == null)?.t).toBeCloseTo(100 / 1990, 6)
  })

  it('retains a missing reading between two valid ones at the same timestamp', () => {
    const points = [pt(0, 90, 0), pt(1000, 90, 0), pt(1000, -99, 0), pt(1000, 90, 0), pt(2000, 90, 0)]
    render(<ComparisonChart sessions={[session('repeat', points), b]} dataKey="coolantC" label="Coolant" />)
    expect(seen.data.filter((r) => r.t === 50).map((r) => r.s0)).toEqual([90, null, 90])
    expect(seen.data.every((r) => r.s1 != null)).toBe(true)
  })

  it('missing throttle is null; 0 % stays 0', () => {
    render(<ComparisonChart sessions={[a, b]} dataKey="throttlePct" label="Throttle" />)
    const s0 = seen.data.map((r) => r.s0)
    expect(s0[0]).toBeNull()
    expect(s0).toContain(0)
    expect(s0[199]).toBe(40)
  })

  it('readings that are never missing are unchanged (rpm 0 stays 0)', () => {
    render(<ComparisonChart sessions={[a, b]} dataKey="rpm" label="RPM" />)
    expect(seen.data.every((r) => r.s0 === 0 && r.s1 === 0)).toBe(true)
  })
})
