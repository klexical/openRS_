// What a drive's own page says when a warning cause could not be checked (#384 ticket 04). The words are the owner's to
// pick (REPORT-04, owner question 2): every string shown is in this file. Since #416 ticket 8 all four causes are worked
// out (fault codes, recording gaps, critical temperatures, knock), and the list's filter names them.
import type { DriveRecord } from './storage'

/** The list's "With warnings" filter (#416 ticket 8): it names the four causes it counts. */
export const WARNINGS_FILTER_LABEL = 'With warnings: fault codes, gaps, critical temperatures, knock'

export const NOT_CHECKED_WORDS = {
  prefix: 'Warnings not checked: ',
  /** No scan in the import, and no session log. */
  noScanNoLog: 'this import has no fault-code scan or session log.',
  noScan: 'this import has no fault-code scan.',
  noLog: 'this import has no session log.',
  /** A scan whose status is not COMPLETE (partial, failed, cancelled, interrupted, running, none stated, text file only). */
  scanIncomplete: "this import's fault-code scan is not marked complete.",
  scanIncompleteNoLog: "this import's fault-code scan is not marked complete, and it has no session log.",
  /** A drive stored before Sapphire recorded whether its import held a scan. */
  scanUnrecorded: 'this drive was stored before Sapphire recorded its fault-code scan.',
  scanUnrecordedNoLog: 'this drive was stored before Sapphire recorded its fault-code scan, and its import has no session log.',
} as const

/**
 * The line for a drive's page, or null: shown only when no warning was found and a checked-in-this-delivery cause is not
 * checked. A found warning needs no such line (the marker says it).
 */
export function notCheckedLine(d: Pick<DriveRecord, 'hasWarnings' | 'warnings' | 'dtcScan' | 'hasSession'>): string | null {
  if (d.hasWarnings) return null
  const codes = d.warnings?.faultCodes === 'not-checked'
  const log = d.warnings?.recordingGaps === 'not-checked'
  if (!codes && !log) return null
  const w = NOT_CHECKED_WORDS
  if (!codes) return w.prefix + w.noLog
  // why the fault codes were not checked: a scan without COMPLETE, no scan, or not recorded (stored before ticket 01
  // recorded it; a record with no diagnostics at all had no scan either way)
  const why = d.dtcScan === true ? 'incomplete' : d.dtcScan === undefined && d.hasSession ? 'unrecorded' : 'none'
  if (why === 'incomplete') return w.prefix + (log ? w.scanIncompleteNoLog : w.scanIncomplete)
  if (why === 'unrecorded') return w.prefix + (log ? w.scanUnrecordedNoLog : w.scanUnrecorded)
  return w.prefix + (log ? w.noScanNoLog : w.noScan)
}

/**
 * The page's line for the causes #416 ticket 8 added, when no warning was found: which of them could not be checked.
 * Knock is never "none" (owner, 2026-11-29): the app writes a knock table only when it caught an event, and its knock
 * reading is not yet confirmed on a car (#337).
 */
export function alsoNotCheckedLine(d: Pick<DriveRecord, 'hasWarnings' | 'warnings'>): string | null {
  if (d.hasWarnings || !d.warnings) return null
  const parts = [
    d.warnings.criticalTemperatures === 'not-checked' ? "critical temperatures (this import has no thermal record with each sensor's peak)" : null,
    d.warnings.knockEvents === 'not-checked' ? "knock (the app's knock reading is not yet confirmed on a car)" : null,
  ].filter(Boolean)
  return parts.length ? `Also not checked: ${parts.join(' and ')}.` : null
}
