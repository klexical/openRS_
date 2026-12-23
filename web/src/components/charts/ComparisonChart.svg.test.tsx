import { afterEach, describe, it, expect, vi } from 'vitest'
import { cleanup, render, waitFor } from '@testing-library/react'
import { cloneElement, type ReactElement } from 'react'
import type { Session, TripPoint } from '../../types/session'

// TempStackChart reads unit preferences. Keep this SVG check independent of browser storage.
vi.mock('../../store/settings', () => ({
  useSettings: () => ({ unitSystem: 'metric', tirePressUnit: 'PSI', boostUnit: 'PSI' }),
}))

// Give Recharts a layout in jsdom. Inspect its real SVG paths and markers.
vi.mock('recharts', async (original) => ({
  ...(await original<typeof import('recharts')>()),
  ResponsiveContainer: ({ children }: { children: ReactElement<{ width: number; height: number }> }) =>
    cloneElement(children, { width: 960, height: 200 }),
}))
const { ComparisonChart } = await import('./ComparisonChart')

const { TempStackChart } = await import('./TempStackChart')
const { TimeSeriesChart } = await import('./TimeSeriesChart')

afterEach(cleanup)

describe('isolated temperature readings', () => {
  const session = (id: string, times: number[], coolant: number[]) => ({
    id, name: id, trip: { points: times.map((ts, i) => ({ ts, coolantC: coolant[i] })) },
  }) as unknown as Session

  it('marks an isolated, long-gap reading only at its actual off-grid timestamp', async () => {
    const drive = session('a', [0, 417, 1000], [-99, 0, -99])
    const { container } = render(<ComparisonChart sessions={[drive]} dataKey="coolantC" label="Coolant" />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
  })

  it('marks a single coordinate when the same reading repeats between gaps', async () => {
    const drive = session('a', [0, 1000, 1000, 1000, 1000, 2000], [-99, -99, 0, 0, -99, -99])
    const { container } = render(<ComparisonChart sessions={[drive]} dataKey="coolantC" label="Coolant" />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
  })

  it('keeps a zero when a different drive repeats that timestamp', async () => {
    const a = session('a', [0, 499000, 500000, 501000, 1000000], [-99, -99, 0, -99, -99])
    const b = session('b', [0, 500000, 500000, 1000000], [90, 90, 90, 90])
    const { container } = render(<ComparisonChart sessions={[a, b]} dataKey="coolantC" label="Coolant" />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
  })

  it('leaves repeated coordinates unmarked when the same run has a real segment', async () => {
    const drive = session('a', [0, 1000, 1000, 2000, 3000], [-99, 0, 0, 5, -99])
    const { container } = render(<ComparisonChart sessions={[drive]} dataKey="coolantC" label="Coolant" />)
    await waitFor(() => expect(container.querySelector('path.recharts-line-curve')?.getAttribute('d')).toContain('C'))
    expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(0)
  })

  it.each([false, true])('uses elapsed time for sparse thermal and tyre readings (duplicate timestamp=%s)', async repeat => {
    const times = repeat ? [0, 1, 1, 100] : [0, 1, 100]
    const points = times.map(ts => ({ ts: ts * 1000, coolantC: ts === 1 ? 0 : -99, oilTempC: -99, ptuTempC: -99, rduTempC: -99 })) as TripPoint[]
    const tyre = times.map(ts => ({ ts, tireTempLR: ts === 1 ? 0 : null }))
    for (const chart of [<TempStackChart points={points} />, <TimeSeriesChart data={tyre} series={[{ key: 'tireTempLR', label: 'LR', color: '#111' }]} />]) {
      const { container, unmount } = render(chart)
      await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
      const marker = Number(container.querySelector('circle.isolated-temperature')?.getAttribute('cx'))
      const grid = Array.from(container.querySelectorAll('.recharts-cartesian-grid-vertical line'), el => Number(el.getAttribute('x1')))
      expect(grid.length).toBeGreaterThan(1)
      const left = Math.min(...grid), right = Math.max(...grid)
      expect((marker - left) / (right - left)).toBeCloseTo(0.01, 2)
      unmount()
    }
  })

  it('Thermal Soak hides an isolated reading outside the selected elapsed range', async () => {
    const points = [0, 1, 2, 4, 100].map(ts => ({ ts: ts * 1000,
      coolantC: ts === 1 ? 0 : -99, oilTempC: -99, ptuTempC: -99, rduTempC: -99 })) as TripPoint[]
    const { container } = render(<TempStackChart points={points} range={{ from: 2, to: 4 }} />)
    expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(0)
  })

  it('shows an isolated zero on Thermal Soak without marking gaps or continuous lines', async () => {
    const points = [-99, 0, -99].map((coolantC, i) => ({
      ts: i * 1000, coolantC, oilTempC: 90, ptuTempC: -99, rduTempC: -99,
    })) as TripPoint[]
    const { container } = render(<TempStackChart points={points} />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
  })

  it('draws isolated rear tyre pressures and temperatures across gaps with no invented segment', async () => {
    const data = [null, 0, null, 35.5, null].map((v, ts) => ({
      ts, tirePressRR: v, tireTempLR: ts === 1 ? 0 : null, tirePressLF: null,
    }))
    const series = [{ key: 'tirePressRR', label: 'RR', color: '#011' }, { key: 'tireTempLR', label: 'LR', color: '#023' },
      { key: 'tirePressLF', label: 'LF', color: '#034' }]
    const { container } = render(<TimeSeriesChart data={data} series={series} />)
    await waitFor(() => expect(container.querySelectorAll('circle[fill="#011"]')).toHaveLength(2))
    expect(container.querySelectorAll('circle[fill="#023"]')).toHaveLength(1)
    expect(container.querySelectorAll('circle[fill="#034"]')).toHaveLength(0)
  })

  it('uses the visible points for a brushed temperature series, without marking other metrics', async () => {
    const data = Array.from({ length: 110 }, (_, ts) => ({
      ts, oilTempC: ts === 51 ? 0 : null, rpm: ts === 51 ? 1500 : null,
    }))
    const series = [{ key: 'oilTempC', label: 'Oil', color: '#f80' }, { key: 'rpm', label: 'RPM', color: '#888' }]
    const { container } = render(<TimeSeriesChart data={data} series={series} range={{ from: 50, to: 52 }} onRange={() => {}} />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
    expect(container.querySelector('circle.isolated-temperature')?.getAttribute('fill')).toBe('#f80')
  })

  it.each([399, 400])('draws each isolated zero (%i samples), with no dots on the continuous series and no bridge through missing rows', async (length) => {
    const drive = (id: string, gaps: boolean) => ({
      id, name: id, trip: { points: Array.from({ length }, (_, i) => ({
        ts: i * 1000, coolantC: gaps ? (i % 2 ? -99 : 0) : 90,
      })) },
    }) as unknown as Session
    const { container } = render(<ComparisonChart sessions={[drive('a', true), drive('b', false)]} dataKey="coolantC" label="Coolant" />)
    await waitFor(() => expect(container.querySelectorAll('path.recharts-line-curve')).toHaveLength(2))
    const dots = container.querySelectorAll('circle.isolated-temperature')
    expect(dots).toHaveLength(200)
    expect(new Set(Array.from(dots, (el) => el.getAttribute('cx'))).size).toBe(200)
    expect(new Set(Array.from(dots, (el) => el.getAttribute('cy'))).size).toBe(1)
  })
})
