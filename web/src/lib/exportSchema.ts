/**
 * Export contract version (`exportSchemaVersion` at the root of manifest.json and of the diagnostic detail JSON; the app's
 * EXPORT_SCHEMA_VERSION, DiagnosticReportBuilder.kt). Absent = exported before the field existed (rc.7 and earlier).
 * manifest.json's own `version` is a different number: it has always been 1.
 *
 * The app bumps it only for a change a reader could misread (a field or file removed or renamed; a type, unit, scale or
 * meaning changed); additive changes keep it. It never blocks an import.
 *
 * 5: a drive profile can carry null maximum duty and threshold status. Engine uses the measured CSV samples.
 * 4: bookmark speed and RPM can be null when no current reading was available.
 * 3 (#222): vehicleState replaces ignCorrCyl4 with optional pcm03EfRaw. Neither field supplies
 * drive events. Those come only from the drive's companion CSV in mergeKnockTable.
 * 2 (#790): the drive profile JSON no longer carries `aggressionScore`, which Sapphire no longer reads.
 */
export const KNOWN_EXPORT_SCHEMA_VERSION = 5

/**
 * The version if `raw` is one: a positive safe integer, exactly as the app writes it. Anything else (text, zero, negative,
 * fractional, beyond 2^53, null, …) states nothing, so it reads like a legacy export. No upper limit: a huge integer is
 * only a very new version.
 */
export function parseExportSchemaVersion(raw: unknown): number | undefined {
  return typeof raw === 'number' && Number.isSafeInteger(raw) && raw >= 1 ? raw : undefined
}

type SchemaProvenance = {
  exportSchemaVersion?: number
  profileExportSchemaVersion?: number | null
  schema4ProfileParsed?: true
}

/** A later imported profile can carry a distinct schema from the first recording ZIP. */
function profileVersion(meta: SchemaProvenance | undefined): number | null | undefined {
  return meta?.profileExportSchemaVersion !== undefined ? meta.profileExportSchemaVersion : meta?.exportSchemaVersion
}

/** Whether historical profile readings have no confirmed parser provenance. */
export function historicalProfileUnverified(meta: SchemaProvenance | undefined, hasProfile = false): boolean {
  const version = profileVersion(meta)
  return (hasProfile || version === 4 || version === 5) && meta?.schema4ProfileParsed !== true
}

export function exportSchemaNote(version: number | undefined, provenance?: SchemaProvenance, hasProfile = false): string | null {
  const notes: string[] = []
  if (version !== undefined && version > KNOWN_EXPORT_SCHEMA_VERSION) {
    notes.push(`Export schema ${version} is newer than this Sapphire knows (${KNOWN_EXPORT_SCHEMA_VERSION}): some values may be missing or misread`)
  }
  const profile = provenance?.profileExportSchemaVersion
  if (profile != null && profile !== version && profile > KNOWN_EXPORT_SCHEMA_VERSION) {
    notes.push(`Profile export schema ${profile} is newer than this Sapphire knows (${KNOWN_EXPORT_SCHEMA_VERSION}): some profile values may be missing or misread`)
  }
  if ((provenance || hasProfile) && historicalProfileUnverified({ ...provenance, exportSchemaVersion: version }, hasProfile)) {
    const sourceVersion = profileVersion({ ...provenance, exportSchemaVersion: version })
    const context = sourceVersion === 4 || sourceVersion === 5 ? `Export schema ${sourceVersion}` : 'This stored profile'
    notes.push(`${context} may have been imported by an earlier Sapphire: bookmark speed/RPM and fuel economy may be misread. A duplicate import does not replace stored data. If you choose to import afresh, first retain the original ZIP and record any edited name, tags and note; restoring a backup skips the matching fresh drive and does not recover these edits automatically.`)
  }
  return notes.length ? notes.join('. ') : null
}
