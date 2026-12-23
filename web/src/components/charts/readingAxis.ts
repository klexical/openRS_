type Row = Record<string, number | null>

/** Earlier Sapphire recordings may have no elapsed time at all. Keep their recorded order
 * on a separate, honestly labelled coordinate; do not rewrite or fabricate timestamps. */
export function readingAxis(rows: Row[], timeKey: string) {
  const time = rows[0]?.[timeKey]
  const sampleOrder = rows.length > 0 && !rows.some(row => row[timeKey] != null && Number.isFinite(row[timeKey]) && row[timeKey] !== time)
  if (!sampleOrder) return { rows, xKey: timeKey, sampleOrder }
  return { rows: rows.map((r, i) => ({ ...r, sampleOrder: i + 1 })), xKey: 'sampleOrder', sampleOrder }
}

export const sampleLabel = (n: number) => `Sample ${n}`

