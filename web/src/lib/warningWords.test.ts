import { describe, it, expect } from 'vitest'
import { alsoNotCheckedLine } from './warningWords'
import type { WarningCauses } from './storage'

// #416 ticket 8: a drive's page says which of the two new causes it could not check, when no warning was found. Knock is
// found or not checked, never none (owner, 2026-11-29, #337).
const causes = (w: Partial<WarningCauses>): WarningCauses =>
  ({ faultCodes: 'none', recordingGaps: 'none', knockEvents: 'not-checked', criticalTemperatures: 'none', ...w })

describe('alsoNotCheckedLine', () => {
  it('knock not checked, temperatures checked', () => {
    expect(alsoNotCheckedLine({ hasWarnings: false, warnings: causes({}) }))
      .toBe("Also not checked: knock (the app's knock reading is not yet confirmed on a car).")
  })
  it('both not checked', () => {
    expect(alsoNotCheckedLine({ hasWarnings: false, warnings: causes({ criticalTemperatures: 'not-checked' }) }))
      .toBe("Also not checked: critical temperatures (this import has no thermal record with each sensor's peak) and knock (the app's knock reading is not yet confirmed on a car).")
  })
  it('a warning found, or both checked: no line', () => {
    expect(alsoNotCheckedLine({ hasWarnings: true, warnings: causes({ criticalTemperatures: 'not-checked' }) })).toBeNull()
    expect(alsoNotCheckedLine({ hasWarnings: false, warnings: causes({ knockEvents: 'found' }) })).toBeNull()
  })
  it('a record stored before the causes were worked out says nothing yet', () => {
    expect(alsoNotCheckedLine({ hasWarnings: false, warnings: undefined as never })).toBeNull()
  })
})
