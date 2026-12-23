import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { render, cleanup, fireEvent, screen } from '@testing-library/react'
import { useStore } from '../../store'
import type { DiagnosticData, DtcEntry, Session } from '../../types/session'
import { DiagnosticsPanel } from './DiagnosticsPanel'
import { storeWithSessions } from '../../test/storeState'

// #745: the app names a code its module holds from an earlier failure "History" (it was "Permanent", and a clear does
// remove it). The scan's JSON keeps the stored name PERMANENT; the text summary holds the label, "Permanent" from older
// builds and "History" from newer ones. All three read History here, in one colour (the app's). Invented codes only.

function renderCodes(dtcResults: DtcEntry[]) {
  const diagnostics: DiagnosticData = { canInventory: [], fpsTimeline: [], decodeTrace: [], probeResults: [], dtcResults, sessionEvents: [] }
  const session = { id: 'a', name: 'A', importedAt: 1, tags: [], trip: null, diagnostics,
    meta: { appVersion: '2.2.7', firmwareVersion: 'unknown', sessionStart: '', exportedAt: '' } } as unknown as Session
  useStore.setState(storeWithSessions([session], 'a'))
  return render(<DiagnosticsPanel />).container
}

function pills(statuses: string[]): HTMLElement[] {
  const dtcResults: DtcEntry[] = statuses.map((status, i) => ({ module: 'PCM', code: `P00${10 + i}`, status, description: 'invented' }))
  const rows = [...renderCodes(dtcResults).querySelectorAll('tr')].filter((tr) => /^P00\d\d$/.test(tr.cells[1]?.textContent ?? ''))
  return rows.map((tr) => tr.cells[2].querySelector('span')!)
}

beforeEach(() => vi.stubGlobal('localStorage', { getItem: () => null, setItem: () => {}, removeItem: () => {} }))
afterEach(() => { cleanup(); vi.unstubAllGlobals() })

describe('#745 fault-code status names', () => {
  it('a held code reads History, whatever the export called it', () => {
    expect(pills(['PERMANENT', 'Permanent', 'History']).map((p) => p.textContent)).toEqual(['History', 'History', 'History'])
  })

  it('History has one colour, the app\'s (the same as Active), from the JSON and from the text summary', () => {
    const [json, oldText, newText, active, unknown] = pills(['PERMANENT', 'Permanent', 'History', 'ACTIVE', 'UNKNOWN']).map((p) => p.style.color)
    expect([json, oldText, newText]).toEqual([active, active, active])
    expect(unknown).not.toEqual(active)
  })

  it('the other statuses read as the export wrote them', () => {
    expect(pills(['ACTIVE', 'Pending', 'UNKNOWN', 'STORED']).map((p) => p.textContent)).toEqual(['ACTIVE', 'Pending', 'UNKNOWN', 'STORED'])
  })
})

describe('fault snapshots', () => {
  const fault = { module: 'PCM', code: 'P0123', status: 'ACTIVE', description: 'invented' }

  it('keeps legacy data without presenting unsupported DIDs, names or values as readings', () => {
    const entries = [{ did: '0xF405', label: 'Fuel Pressure', value: '372 kPa' }]
    renderCodes([{ ...fault, freezeFrame: { recordNumber: 1, entries } }])
    fireEvent.click(screen.getByText('P0123'))
    expect(screen.getByText(/unverified/i)).toBeDefined()
    expect(screen.queryByText(/Record #|0xF405|Fuel Pressure|372 kPa/)).toBeNull()
    expect(entries[0].value).toBe('372 kPa')
  })

  it('does not attribute an older snapshot to one of two faults sharing a base code', () => {
    renderCodes([
      { ...fault, fullCode: 'P0123-01', freezeFrame: { recordNumber: 1, entries: [{ did: '0xF405', label: 'Fuel Pressure', value: '372 kPa' }] } },
      { ...fault, fullCode: 'P0123-81' },
    ])
    fireEvent.click(screen.getByText('P0123-01'))
    expect(screen.getByText(/fault association.*unverified/i)).toBeDefined()
    expect(screen.queryByText(/Record #|Fuel Pressure/)).toBeNull()
  })

  it('does not present stored record 255 as verified opaque metadata', () => {
    renderCodes([{ ...fault, fullCode: 'P0123-81', freezeFrame: { recordNumber: 255, entries: [], identifierCount: 3, dataLength: 9 } }])
    fireEvent.click(screen.getByText('P0123-81'))
    expect(screen.getByText(/fault association.*unverified/i)).toBeDefined()
    expect(screen.queryByText(/Record #255|3 DIDs/)).toBeNull()
  })

  it('shows a new opaque record with the full fault identity and no invented readings', () => {
    renderCodes([{ ...fault, fullCode: 'P0123-81', freezeFrame: { recordNumber: 0, entries: [], identifierCount: 3, dataLength: 9 } }])
    fireEvent.click(screen.getByText('P0123-81'))
    expect(screen.getByText(/Record #0/)).toBeDefined()
    expect(screen.getByText(/3 DIDs.*9 bytes/)).toBeDefined()
    expect(screen.getByText(/unverified/i)).toBeDefined()
  })
})
