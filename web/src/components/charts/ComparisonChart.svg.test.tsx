import 'fake-indexeddb/auto'
import { IDBFactory } from 'fake-indexeddb'
import { openDB } from 'idb'
import { afterEach, describe, it, expect, vi } from 'vitest'
import { act, cleanup, fireEvent, render, waitFor } from '@testing-library/react'
import { cloneElement, type ReactElement } from 'react'
import JSZip from 'jszip'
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

const { TripPanel } = await import('../panels/TripPanel')
const { useStore } = await import('../../store')
const { setRange, commitRangeToAddress } = await import('../../lib/selection')
const { storeWithSessions } = await import('../../test/storeState')
const { importZip } = await import('../../lib/import')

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

  it('shows actual zero and gap at the same elapsed coordinate in the Compare tooltip', async () => {
    const drive = session('a', [0, 1000, 1000, 1000, 1000, 2000], [-99, -99, 0, 0, -99, -99])
    const { container } = render(<ComparisonChart sessions={[drive]} dataKey="coolantC" label="Coolant" />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
    const x = Number(container.querySelector('circle.isolated-temperature')!.getAttribute('cx'))
    const wrapper = container.querySelector('.recharts-wrapper') as HTMLElement
    Object.defineProperties(wrapper, { offsetWidth: { value: 960 }, offsetHeight: { value: 200 } })
    vi.spyOn(wrapper, 'getBoundingClientRect').mockReturnValue({ x: 0, y: 0, left: 0, top: 0, right: 960, bottom: 200, width: 960, height: 200, toJSON: () => ({}) })
    fireEvent.mouseMove(wrapper, { clientX: x, clientY: 90 })
    await waitFor(() => {
      const tooltip = container.querySelector('.recharts-tooltip-wrapper')!
      expect(tooltip.textContent).toContain('50% through session')
      expect(tooltip.textContent).toMatch(/a\s*:\s*0.*missing/i)
    })
  })

  it.each(['thermal', 'tyre'])('retains coincident readings and gaps in the %s chart tooltip', async chart => {
    const times = [0, 1, 1, 1, 100]
    const values = [null, null, 0, null, null]
    const points = times.map((ts, i) => ({ ts: ts * 1000, coolantC: values[i] ?? -99, oilTempC: -99, ptuTempC: -99, rduTempC: -99 })) as TripPoint[]
    const data = times.map((ts, i) => ({ ts, tireTempLR: values[i] }))
    const { container } = render(chart === 'thermal'
      ? <TempStackChart points={points} />
      : <TimeSeriesChart data={data} series={[{ key: 'tireTempLR', label: 'LR', color: '#111' }]} />)
    await waitFor(() => expect(container.querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
    const x = Number(container.querySelector('circle.isolated-temperature')!.getAttribute('cx'))
    const wrapper = container.querySelector('.recharts-wrapper') as HTMLElement
    Object.defineProperties(wrapper, { offsetWidth: { value: 960 }, offsetHeight: { value: 200 } })
    vi.spyOn(wrapper, 'getBoundingClientRect').mockReturnValue({ x: 0, y: 0, left: 0, top: 0, right: 960, bottom: 200, width: 960, height: 200, toJSON: () => ({}) })
    fireEvent.mouseMove(wrapper, { clientX: x, clientY: 90 })
    await waitFor(() => expect(container.querySelector('.recharts-tooltip-wrapper')?.textContent)
      .toMatch(chart === 'thermal' ? /Coolant\s*:\s*0°C.*missing/i : /LR\s*:\s*0.*missing/i))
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

  it.each([false, true])('keeps Thermal Soak selected points and synchronized cursor (Soak initiates=%s)', async soakInitiates => {
    const points = Array.from({ length: 110 }, (_, ts) => ({ ts: ts * 1000,
      coolantC: ts === 51 ? 0 : -99, oilTempC: -99, ptuTempC: -99, rduTempC: -99 })) as TripPoint[]
    const data = points.map((_, ts) => ({ ts, rpm: 1000 + ts }))
    const renderPair = (range: { from: number; to: number } | null) => <>
      <div data-testid="brush-source"><TimeSeriesChart data={data} syncId="paired-thermal" series={[{ key: 'rpm', label: 'RPM', color: '#111' }]} range={range} onRange={() => {}} /></div>
      <div data-testid="soak"><TempStackChart points={points} syncId="paired-thermal" range={range} /></div>
    </>
    const { rerender, getByTestId } = render(renderPair(null))
    rerender(renderPair({ from: 50, to: 52 }))
    const soak = getByTestId('soak')
    await waitFor(() => expect(soak.querySelectorAll('.isolated-temperature')).toHaveLength(1))
    const markerX = Number(soak.querySelector('circle.isolated-temperature')!.getAttribute('cx'))
    const other = getByTestId('brush-source')
    const source = (soakInitiates ? soak : other).querySelector('.recharts-wrapper')!
    const receiver = soakInitiates ? other : soak
    const ticks = Array.from(receiver.querySelectorAll('.recharts-cartesian-grid-vertical line'), el => Number(el.getAttribute('x1')))
    const expectedX = soakInitiates ? (Math.min(...ticks) + Math.max(...ticks)) / 2 : markerX
    const cursorX = () => Number(receiver.querySelector('.recharts-tooltip-cursor')?.getAttribute('d')?.match(/^M([\d.]+)/)?.[1] ?? NaN)
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(Number.isFinite(cursorX())).toBe(true))
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(cursorX()).toBeCloseTo(expectedX, 2))
  })

  it.each([100, 101, 110])('TripPanel retains Thermal Soak readings and restores full drive around brush threshold %i', async length => {
    const zip = new JSZip()
    zip.file('drive_synthetic.csv', ['# openrs_csv_v2',
      'timestamp_ms,lat,lng,speed_kph,rpm,coolant_c,oil_c',
      ...Array.from({ length }, (_, i) => `${1000 + i * 1000},10,20,30,1200,${i === 51 || i === 70 ? 0 : -99},90`),
    ].join('\n'))
    const s = await importZip(new File([await zip.generateAsync({ type: 'blob' })], 'synthetic.zip'))
    setRange(null)
    useStore.setState(storeWithSessions([s], s.id))
    try {
      const { getByText } = render(<TripPanel />)
      const soak = () => getByText(/Thermal Soak/).parentElement!.nextElementSibling!
      await waitFor(() => expect(soak().querySelectorAll('circle.isolated-temperature')).toHaveLength(2))
      act(() => setRange({ from: 50_000, to: 52_000 }))
      await waitFor(() => expect(soak().querySelectorAll('circle.isolated-temperature')).toHaveLength(1))
      expect(soak().querySelectorAll('path.recharts-area-curve').length).toBeGreaterThan(0)
      act(() => setRange(null))
      await waitFor(() => expect(soak().querySelectorAll('circle.isolated-temperature')).toHaveLength(2))
    } finally { setRange(null) }
  })

  it.each([{ whole: false, end: 52 }, { whole: false, end: 53 }, { whole: true, end: 109 }])(
    'real Thermal Soak traveller cannot cut a timestamp group (%j)', async ({ whole, end }) => {
      const zip = new JSZip()
      zip.file('drive_synthetic.csv', ['# openrs_csv_v2',
        'timestamp_ms,lat,lng,speed_kph,rpm,coolant_c,oil_c,tire_temp_lr_c',
        ...Array.from({ length: 110 }, (_, i) => {
          const elapsed = whole && i === 1 ? 0 : !whole && i === 51 ? 50 : i
          const temperature = i === (whole ? 0 : 50) ? 0 : -99
          return `${1000 + elapsed * 1000},10,20,30,1200,${temperature},90,${temperature}`
        }),
      ].join('\n'))
      const s = await importZip(new File([await zip.generateAsync({ type: 'blob' })], 'synthetic.zip'))
      const original = whole ? null : { from: 50_000, to: end * 1000 }
      useStore.setState(storeWithSessions([s], s.id))
      setRange(original)
      const originalHash = `#/drive/${s.id}/charts${whole ? '' : `?range=50000-${end * 1000}`}`
      window.history.replaceState(null, '', `/${originalHash}`)
      try {
        const { getByText } = render(<TripPanel />)
        const chart = (name: RegExp) => getByText(name).parentElement!.nextElementSibling!
        const soak = () => chart(/Thermal Soak/)
        const counts = () => [/^Temperatures /, /^Tire Temperature /, /Thermal Soak/].map(name =>
          chart(name).querySelectorAll('circle.isolated-temperature').length)
        await waitFor(() => expect(counts()).toEqual([1, 1, 1]))
        const left = soak().querySelector('.recharts-brush [role="slider"]')!
        fireEvent.focus(left)
        fireEvent.keyDown(left, { key: 'ArrowRight' })
        fireEvent.keyUp(left, { key: 'ArrowRight' })
        await waitFor(() => {
          const range = useStore.getState().selection.range
          if (whole || end === 53) {
            // Moving to the next distinct time is fine, but every view and the saved address must reflect it.
            expect(range).toEqual({ from: whole ? 2000 : 52000, to: end * 1000 })
            expect(window.location.hash).toContain(`range=${range!.from}-${range!.to}`)
            expect(counts()).toEqual([0, 0, 0])
          } else {
            expect(range).toEqual(original)
            expect(window.location.hash).toBe(originalHash)
            expect(counts()).toEqual([1, 1, 1])
          }
        })
        const source = soak().querySelector('.recharts-wrapper')!
        fireEvent.keyDown(source, { key: 'ArrowRight' })
        await waitFor(() => {
          const tooltip = soak().querySelector('.recharts-tooltip-wrapper')?.textContent
          expect(tooltip).toContain('Oil')
          if (whole || end === 53) expect(tooltip).not.toContain('Coolant')
          else expect(tooltip).toMatch(/Coolant.*0°C.*missing/)
        })
        act(() => { setRange(null); commitRangeToAddress() })
        await waitFor(() => expect(counts()).toEqual([1, 1, 1]))
        expect(window.location.hash).toBe(`#/drive/${s.id}/charts`)
        act(() => { setRange(original); commitRangeToAddress() })
        await waitFor(() => expect(counts()).toEqual([1, 1, 1]))
        expect(window.location.hash).toBe(originalHash)
      } finally { setRange(null); window.history.replaceState(null, '', '/') }
    }, 20_000) // Real multi-chart rendering and keyboard updates under parallel CI load.

  it.each(['left', 'right'])('a real %s traveller pointer collapse resets every range and permits the next keyboard move', async side => {
    const zip = new JSZip()
    zip.file('drive_synthetic.csv', ['# openrs_csv_v2',
      'timestamp_ms,lat,lng,speed_kph,rpm,coolant_c,oil_c,tire_temp_lr_c',
      ...Array.from({ length: 110 }, (_, i) => `${1000 + i * 1000},10,20,30,1200,${i === 51 || i === 70 ? 0 : -99},90,${i === 51 || i === 70 ? 0 : -99}`),
    ].join('\n'))
    const s = await importZip(new File([await zip.generateAsync({ type: 'blob' })], 'synthetic.zip'))
    useStore.setState(storeWithSessions([s], s.id))
    setRange({ from: 50000, to: 52000 })
    window.history.replaceState(null, '', `/#/drive/${s.id}/charts?range=50000-52000`)
    try {
      const { getByText } = render(<TripPanel />)
      const chart = (name: RegExp) => getByText(name).parentElement!.nextElementSibling!
      const names = [/^Temperatures /, /^Tire Temperature /, /Thermal Soak/]
      const sliders = (name: RegExp) => Array.from(chart(name).querySelectorAll('.recharts-brush [role="slider"]'))
      const pos = (node: Element) => Number(node.querySelector('rect')?.getAttribute('x'))
      const positions = (name: RegExp) => sliders(name).map(pos)
      const counts = () => names.map(name => chart(name).querySelectorAll('circle.isolated-temperature').length)
      await waitFor(() => expect(counts()).toEqual([1, 1, 1]))
      act(() => { setRange(null); commitRangeToAddress() })
      await waitFor(() => expect(counts()).toEqual([2, 2, 2]))
      const soak = names[2]
      const original = names.map(positions)
      const handles = sliders(soak)
      const moving = side === 'left' ? 0 : 1
      const start = pos(handles[moving]), dest = pos(handles[1 - moving])
      expect(Math.abs(start - dest)).toBeGreaterThan(100)
      ;(handles[moving] as SVGElement).focus()
      expect(document.activeElement).toBe(handles[moving])
      fireEvent.mouseDown(handles[moving], { clientX: start })
      fireEvent.mouseMove(window, { clientX: dest })
      fireEvent.mouseUp(window, { clientX: dest })
      await waitFor(() => {
        expect(useStore.getState().selection.range).toBeNull()
        expect(window.location.hash).toBe(`#/drive/${s.id}/charts`)
        expect(counts()).toEqual([2, 2, 2])
        expect(names.map(positions)).toEqual(original)
        expect(document.activeElement).toBe(sliders(soak)[moving])
      })
      const next = sliders(soak)[1 - moving]
      const key = side === 'left' ? 'ArrowLeft' : 'ArrowRight'
      ;(next as SVGElement).focus()
      fireEvent.keyDown(next, { key })
      fireEvent.keyUp(next, { key })
      await waitFor(() => {
        const expected = side === 'left' ? { from: 0, to: 108000 } : { from: 1000, to: 109000 }
        expect(useStore.getState().selection.range).toEqual(expected)
        expect(window.location.hash).toContain(`range=${expected.from}-${expected.to}`)
        expect(names.map(positions)).not.toEqual(original)
      })
      ;(next as SVGElement).blur() // Whole drive is a separate control: focus leaves this traveller.
      act(() => { setRange(null); commitRangeToAddress() })
      await waitFor(() => expect(names.map(positions)).toEqual(original))
    } finally { setRange(null); window.history.replaceState(null, '', '/') }
  }, 20_000)

  it('restored v1 time-zero history keeps recorded sample order in actual More charts', async () => {
    const zip = new JSZip()
    zip.file('drive_synthetic.csv', ['# openrs_csv_v2',
      'timestamp_ms,lat,lng,speed_kph,rpm,coolant_c,oil_c,throttle_pct',
      ...[80, -99, 0, -99, 80].map((v, i) => `${1000 + i * 1000},10,20,30,1200,${v},90,${i === 2 ? 45 : 10}`),
    ].join('\n'))
    const original = await importZip(new File([await zip.generateAsync({ type: 'blob' })], 'synthetic.zip'))
    original.id = 'historical-zero'
    original.trip!.points = original.trip!.points.map(p => ({ ...p, ts: 0 }))
    const storage = await import('../../lib/storage')
    const backup = await import('../../lib/backup')
    storage.closeStorage()
    globalThis.indexedDB = new IDBFactory()
    const db = await openDB('sapphire', 1, { upgrade(d) { d.createObjectStore('sessions', { keyPath: 'id' }) } })
    await db.put('sessions', original); db.close()
    const saved = await backup.makeBackup()
    storage.closeStorage()
    globalThis.indexedDB = new IDBFactory()
    expect(await backup.restoreBackup(saved.blob)).toMatchObject({ added: 1 })
    const restored = (await storage.loadDrive(original.id))!
    expect(restored.trip?.points.map(p => p.ts)).toEqual([0, 0, 0, 0, 0])
    useStore.setState(storeWithSessions([restored], restored.id))
    setRange(null)
    const { getByText } = render(<TripPanel />)
    const soak = getByText(/Thermal Soak/).parentElement!.nextElementSibling!
    expect(soak.textContent).toContain('Sample order (elapsed time unavailable)')
    await waitFor(() => expect(soak.querySelectorAll('.isolated-temperature')).toHaveLength(3))
    const xs = Array.from(soak.querySelectorAll('.isolated-temperature'), dot => dot.getAttribute('cx'))
    expect(new Set(xs).size).toBe(3)
    expect(soak.querySelector('.recharts-brush')).toBeNull()
    storage.closeStorage()
  })

  it('early stored zero-time histories display sample order, preserving the zero and gaps and syncing cursor', async () => {
    const points = [80, -99, 0, -99, 80].map(coolantC => ({ ts: 0, coolantC, oilTempC: 90, ptuTempC: -99, rduTempC: -99 })) as TripPoint[]
    const data = [80, null, 0, null, 80].map(coolantC => ({ ts: 0, coolantC }))
    const { getByTestId, getAllByText } = render(<>
      <div data-testid="historical-soak"><TempStackChart points={points} syncId="historical" /></div>
      <div data-testid="historical-temp"><TimeSeriesChart data={data} series={[{ key: 'coolantC', label: 'Coolant', color: '#111' }]} syncId="historical" /></div>
    </>)
    expect(getAllByText(/sample order.*time unavailable/i)).toHaveLength(2)
    const soak = getByTestId('historical-soak'), other = getByTestId('historical-temp')
    await waitFor(() => expect(soak.querySelectorAll('circle.isolated-temperature')).toHaveLength(3))
    const dots = Array.from(soak.querySelectorAll('circle.isolated-temperature'))
    expect(new Set(dots.map(d => d.getAttribute('cx'))).size).toBe(3)
    const source = other.querySelector('.recharts-wrapper')!
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(soak.querySelector('.recharts-tooltip-wrapper')?.textContent).toContain('Sample 1'))
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(soak.querySelector('.recharts-tooltip-wrapper')?.textContent).toContain('Sample 2'))
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(soak.querySelector('.recharts-tooltip-wrapper')?.textContent).toMatch(/Sample 3.*Coolant.*0°C/))
  })

  it('uses the same elapsed coordinate for ordinary and thermal series on a shared cursor axis', async () => {
    const data = [0, 1, 100].map((ts, i) => ({ ts, rpm: [10, 20, 30][i], coolantC: ts === 1 ? 0 : null }))
    const { getByTestId } = render(<>
      <div data-testid="rpm-axis"><TimeSeriesChart data={data} syncId="same-axis" series={[{ key: 'rpm', label: 'RPM', color: '#111' }]} /></div>
      <div data-testid="temp-axis"><TimeSeriesChart data={data} syncId="same-axis" series={[{ key: 'coolantC', label: 'Coolant', color: '#222' }]} /></div>
    </>)
    const temp = getByTestId('temp-axis')
    await waitFor(() => expect(temp.querySelector('circle.isolated-temperature')).not.toBeNull())
    const middleX = Number(temp.querySelector('circle.isolated-temperature')!.getAttribute('cx'))
    const path = getByTestId('rpm-axis').querySelector('path.recharts-line-curve')?.getAttribute('d') ?? ''
    // The monotone curve reaches the middle RPM sample at its actual elapsed x, not the midpoint.
    const endpointXs = [...path.matchAll(/(?:M|C|L)([^MLC]+)/g)].map(m => Number(m[1].split(',').at(-2)))
    expect(endpointXs.some(x => Math.abs(x - middleX) < 0.01)).toBe(true)
    const source = getByTestId('rpm-axis').querySelector('.recharts-wrapper')!
    const cursorX = (chart: HTMLElement) => {
      const cursor = chart.querySelector('.recharts-tooltip-cursor')
      return Number(cursor?.getAttribute('d')?.match(/^M([\d.]+)/)?.[1] ?? cursor?.getAttribute('x1') ?? NaN)
    }
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(Number.isFinite(cursorX(temp))).toBe(true))
    fireEvent.keyDown(source, { key: 'ArrowRight' })
    await waitFor(() => expect(cursorX(temp)).toBeCloseTo(middleX, 2))
  })

  it('a selected interval containing no recorded sample never falls back to showing the whole drive', () => {
    const points = Array.from({ length: 110 }, (_, i) => ({ ts: i * 100000, coolantC: 90,
      oilTempC: -99, ptuTempC: -99, rduTempC: -99 })) as TripPoint[]
    const data = points.map((_, i) => ({ ts: i * 100, coolantC: 90 }))
    const { getByText } = render(<>
      <TempStackChart points={points} syncId="empty-range" range={{ from: 10, to: 20 }} />
      <TimeSeriesChart data={data} series={[{ key: 'coolantC', label: 'Coolant', color: '#111' }]}
        syncId="empty-range" range={{ from: 10, to: 20 }} onRange={() => {}} />
    </>)
    expect(getByText('No temperature data in this range')).toBeInTheDocument()
    expect(getByText('No data in this range')).toBeInTheDocument()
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
