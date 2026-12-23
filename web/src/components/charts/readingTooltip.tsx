import { DefaultTooltipContent, type TooltipContentProps } from 'recharts'

type Row = Record<string, number | null>

/** The plot must retain every row (including gaps). Recharts' label lookup chooses
 * the first row at coincident numeric coordinates, so keep those groups for the readout. */
export function repeatedReadingRows(rows: readonly Row[], xKey: string): Map<number, Row[]> {
  const groups = new Map<number, Row[]>()
  const first = new Map<number, Row>()
  for (const row of rows) {
    const t = row[xKey]
    if (t == null || !Number.isFinite(t)) continue
    const prior = first.get(t)
    if (!prior) first.set(t, row)
    else {
      const group = groups.get(t)
      if (group) group.push(row)
      else groups.set(t, [prior, row])
    }
  }
  return groups
}

/** At a shared coordinate, list distinct recorded values and explicitly note any gap.
 * Do not turn a gap into a reading or select just one of conflicting readings. */
export function readingTooltip(props: TooltipContentProps, repeated: Map<number, Row[]>, format?: (v: number) => string) {
  if (!props.active) return null
  const visible = props.payload.filter(item => !item.hide)
  const rows = props.label == null ? undefined : repeated.get(Number(props.label))
  if (!rows) {
    const payload = visible.filter(item => item.value != null)
    return payload.length ? <DefaultTooltipContent {...props} payload={payload} /> : null
  }
  const payload = visible.map(item => {
    if (typeof item.dataKey !== 'string') return item
    const key = item.dataKey
    const samples = rows.map(row => row[key])
    const values = [...new Set(samples.filter((v): v is number => v != null && Number.isFinite(v)))]
    const missing = samples.some(v => v == null || !Number.isFinite(v))
    const value = values.map(v => format ? format(v) : String(v)).join(' / ')
    return { ...item, value: value ? value + (missing ? ' (also missing)' : '') : 'missing', formatter: undefined }
  })
  return payload.length ? <DefaultTooltipContent {...props} formatter={undefined} payload={payload} /> : null
}
