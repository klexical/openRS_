import { Fragment, useState, useMemo } from 'react'
import { useCurrentDrive } from '../../store'
import { EmptyState } from '../ui/EmptyState'
import { SectionLabel } from '../ui/SectionLabel'
import { ObserverNotesSection, eventTypeLabel } from '../ui/ObserverNotes'
import { TimeSeriesChart } from '../charts/TimeSeriesChart'
import { colors } from '../../styles/tokens'
import { eventStyle, NEUTRAL_EVENT_STYLE } from '../../lib/eventTypes'
import { dtcStatusName, isHistory } from '../../lib/dtcStatus'
import type { DidInventory, DtcEntry, NrcSuppression } from '../../types/session'
import { DID_STATUS_LABEL, didInventorySummary, didStatus, lastAnswerText, type DidStatus } from '../../lib/didInventory'


/** An ID cell (CAN ID, DID, module) is data: fixed cyan, never the paint (owner, 2026-11-15, Q7). */
const ID_CELL = { color: colors.cyan }
export function DiagnosticsPanel() {
  const { state, session } = useCurrentDrive()
  // nothing to draw while the drive is read, or after its read failed (the drive's page says so; #384)
  const opening = state === 'being read' || state === 'read failed'

  if (opening) return <div aria-busy="true" />   // #384: the selected drive is still being read

  if (!session) {
    return <EmptyState icon="⬡" title="No Session Selected" description="Select a session to view diagnostics." />
  }

  const diag = session.diagnostics
  if (!diag) {
    return <EmptyState icon="⬡" title="No Diagnostic Data" description="This session does not contain diagnostic data." />
  }

  return (
    <div className="max-w-6xl mx-auto space-y-2">
      {diag.dtcResults.length > 0 && <DtcTable entries={diag.dtcResults} />}
      {diag.fpsTimeline.length > 0 && <FpsChart data={diag.fpsTimeline} />}
      <ObserverNotesSection sessionEvents={diag.sessionEvents} fpsTimeline={diag.fpsTimeline} />
      {diag.canInventory.length > 0 && <CanInventoryTable frames={diag.canInventory} />}
      {diag.sessionEvents.length > 0 && <EventsTable events={diag.sessionEvents} />}
      <DidInventorySection inventory={diag.didInventory} />
      {diag.probeResults.length > 0 && <ProbeTable probes={diag.probeResults} />}
      {diag.decodeTrace.length > 0 && <DecodeTraceTable entries={diag.decodeTrace} />}
      {diag.nrcSuppression && diag.nrcSuppression.length > 0 && (
        <NrcSuppressionTable entries={diag.nrcSuppression} />
      )}
    </div>
  )
}

// ── CAN Inventory ──

function CanInventoryTable({ frames }: { frames: { id: string; count: number; changed: boolean; firstHex: string; lastHex: string }[] }) {
  const [sortKey, setSortKey] = useState<'id' | 'count'>('id')
  const sorted = [...frames].sort((a, b) =>
    sortKey === 'count' ? b.count - a.count : a.id.localeCompare(b.id)
  )

  return (
    <>
      <SectionLabel>CAN Frame Inventory</SectionLabel>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        <div className="max-h-[400px] overflow-y-auto">
          <table className="w-full text-xs font-mono">
            <thead className="sticky top-0 bg-surf3">
              <tr className="text-left text-dim uppercase tracking-wider">
                <th className="px-3 py-2 cursor-pointer hover:text-frost" onClick={() => setSortKey('id')}>
                  CAN ID {sortKey === 'id' ? '▼' : ''}
                </th>
                <th className="px-3 py-2 cursor-pointer hover:text-frost" onClick={() => setSortKey('count')}>
                  Count {sortKey === 'count' ? '▼' : ''}
                </th>
                <th className="px-3 py-2">Changed</th>
                <th className="px-3 py-2">First Hex</th>
                <th className="px-3 py-2">Last Hex</th>
              </tr>
            </thead>
            <tbody>
              {sorted.map((f) => (
                <tr key={f.id} className="border-t border-brd hover:bg-surf3/50 transition-colors">
                  <td className="px-3 py-1.5" style={ID_CELL}>{f.id}</td>
                  <td className="px-3 py-1.5 text-frost">{f.count.toLocaleString()}</td>
                  <td className="px-3 py-1.5">
                    <span className={f.changed ? 'text-ok' : 'text-dim'}>
                      {f.changed ? 'yes' : 'no'}
                    </span>
                  </td>
                  <td className="px-3 py-1.5 text-dim">{f.firstHex}</td>
                  <td className="px-3 py-1.5 text-dim">{f.lastHex}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </>
  )
}

// ── Session Events ──

function EventsTable({ events }: { events: { ts: number; type: string; message: string }[] }) {
  return (
    <>
      <SectionLabel>Session Events</SectionLabel>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        <div className="max-h-[400px] overflow-y-auto">
          <table className="w-full text-xs font-mono">
            <thead className="sticky top-0 bg-surf3">
              <tr className="text-left text-dim uppercase tracking-wider">
                <th className="px-3 py-2 w-24">Time</th>
                <th className="px-3 py-2 w-20">Type</th>
                <th className="px-3 py-2">Message</th>
              </tr>
            </thead>
            <tbody>
              {events.map((e, i) => {
                // #382: group colour by type whatever its letter case; an unknown type keeps the neutral style.
                // #393: a REC_GAP's group names the reason its message gives
                const style = eventStyle(e.type, e.message)
                const known = style !== NEUTRAL_EVENT_STYLE
                return (
                  <tr key={i} className="border-t border-brd hover:bg-surf3/50 transition-colors">
                    <td className="px-3 py-1.5 text-dim">{fmtRelMs(e.ts)}</td>
                    <td className="px-3 py-1.5">
                      <span
                        className="inline-block px-1.5 py-0.5 rounded text-[10px] uppercase"
                        title={style.group}
                        style={{
                          color: style.color,
                          backgroundColor: (known ? style.color : colors.dim) + '15',
                        }}
                      >
                        {eventTypeLabel(e.type)}
                      </span>
                    </td>
                    <td className="px-3 py-1.5 text-frost">{e.message}</td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        </div>
      </div>
    </>
  )
}

// ── DID Inventory (#253) ──

const plural = (n: number, one: string, many: string) => `${n} ${n === 1 ? one : many}`

/** Mode 22 requests per module and DID. `undefined` = the export has no inventory: said in words, never drawn as an empty table. */
function DidInventorySection({ inventory }: { inventory: DidInventory | undefined }) {
  const statusColor: Record<DidStatus, string> = {
    'answered': colors.ok,
    'rejected': colors.orange,
    'never-answered': colors.warn,
    'not-sent': colors.dim,
  }
  const note = 'px-3 py-2 text-xs font-mono text-dim'

  if (!inventory) {
    return (
      <div data-testid="did-inventory">
        <SectionLabel>DID Inventory</SectionLabel>
        <div className="rounded-lg border border-brd bg-surf2">
          <p className={note}>
            Not recorded for this session. The app writes the DID inventory from v2.2.7-rc.8 on; a session imported with an
            earlier Sapphire has to be imported again.
          </p>
        </div>
      </div>
    )
  }

  const sum = didInventorySummary(inventory)
  const headline = [
    plural(sum.total, 'DID', 'DIDs'),
    `${sum.answered} answered`,
    `${sum.rejected} rejected`,
    `${sum.neverAnswered} never answered`,
    ...(sum.notSent > 0 ? [`${sum.notSent} not sent`] : []),
  ].join(' · ')

  return (
    <div data-testid="did-inventory">
      <SectionLabel>DID Inventory ({inventory.rows.length})</SectionLabel>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        {inventory.rows.length === 0 ? (
          <p className={note}>No Mode 22 request was counted in this session.</p>
        ) : (
          <>
            <p className={`${note} text-mid border-b border-brd`}>{headline}</p>
            <div className="max-h-[400px] overflow-y-auto">
              <table className="w-full text-xs font-mono">
                <thead className="sticky top-0 bg-surf3">
                  <tr className="text-left text-dim uppercase tracking-wider">
                    <th className="px-3 py-2">Module</th>
                    <th className="px-3 py-2">DID</th>
                    <th className="px-3 py-2">Sent</th>
                    <th className="px-3 py-2">Answered</th>
                    <th className="px-3 py-2">Rejected</th>
                    <th className="px-3 py-2" title="Time of the last positive reply since the session start">Last answer</th>
                    <th className="px-3 py-2">Status</th>
                  </tr>
                </thead>
                <tbody>
                  {inventory.rows.map((r) => {
                    const status = didStatus(r)
                    return (
                      <tr key={`${r.responseId}-${r.did}`} className="border-t border-brd hover:bg-surf3/50 transition-colors">
                        <td className="px-3 py-1.5 text-frost" title={r.responseId ? `Reply ID 0x${r.responseId}` : undefined}>{r.module || r.responseId || '—'}</td>
                        <td className="px-3 py-1.5" style={ID_CELL}>0x{r.did}</td>
                        <td className="px-3 py-1.5 text-frost">{r.sent.toLocaleString()}</td>
                        <td className="px-3 py-1.5 text-frost">{r.positive.toLocaleString()}</td>
                        <td className="px-3 py-1.5 text-frost">{r.nrcAttributed.toLocaleString()}</td>
                        <td className="px-3 py-1.5 text-dim">{lastAnswerText(r)}</td>
                        <td className="px-3 py-1.5" style={{ color: statusColor[status] }}>{DID_STATUS_LABEL[status]}</td>
                      </tr>
                    )
                  })}
                </tbody>
              </table>
            </div>
          </>
        )}
        {inventory.overflow > 0 && (
          <p className={`${note} border-t border-brd`}>
            {plural(inventory.overflow, 'further count', 'further counts')} of DIDs past the row limit: not listed
          </p>
        )}
        {inventory.unreadable > 0 && (
          <p className={`${note} border-t border-brd`}>
            {plural(inventory.unreadable, 'row', 'rows')} could not be read and {inventory.unreadable === 1 ? 'is' : 'are'} not shown
          </p>
        )}
        <p className={`${note} border-t border-brd`}>
          Counted by the app's pollers: sent = requests not known to be lost; answered = positive replies (DID prober answers
          are not counted); rejected = negative replies charged to that DID.
        </p>
      </div>
    </div>
  )
}

// ── DID Probe Results ──

function ProbeTable({ probes }: { probes: { module: string; did: string; status: string; responseHex: string; description: string }[] }) {
  const statusColor = (s: string) =>
    s === 'ok' || s === 'found' ? colors.ok : s === 'timeout' ? colors.dim : colors.orange

  return (
    <>
      <SectionLabel>DID Probe Results</SectionLabel>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        <div className="max-h-[400px] overflow-y-auto">
          <table className="w-full text-xs font-mono">
            <thead className="sticky top-0 bg-surf3">
              <tr className="text-left text-dim uppercase tracking-wider">
                <th className="px-3 py-2">Module</th>
                <th className="px-3 py-2">DID</th>
                <th className="px-3 py-2">Status</th>
                <th className="px-3 py-2">Response</th>
              </tr>
            </thead>
            <tbody>
              {probes.map((p, i) => (
                <tr key={i} className="border-t border-brd hover:bg-surf3/50 transition-colors">
                  <td className="px-3 py-1.5" style={ID_CELL}>{p.module}</td>
                  <td className="px-3 py-1.5 text-frost">{p.did}</td>
                  <td className="px-3 py-1.5" style={{ color: statusColor(p.status) }}>{p.status}</td>
                  <td className="px-3 py-1.5 text-dim">{p.responseHex}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </>
  )
}

// ── Decode Trace ──

function DecodeTraceTable({ entries }: { entries: { ts: number; canId: string; rawHex: string; decoded: string; issue: string }[] }) {
  const [search, setSearch] = useState('')
  const filtered = search
    ? entries.filter((e) =>
        e.canId.toLowerCase().includes(search.toLowerCase()) ||
        e.decoded.toLowerCase().includes(search.toLowerCase())
      )
    : entries.slice(-500)

  return (
    <>
      <SectionLabel>Decode Trace</SectionLabel>
      <div className="mb-2">
        <input
          type="text"
          placeholder="Filter by CAN ID or decoded value..."
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          className="w-full max-w-sm px-3 py-1.5 rounded-md bg-surf3 border border-brd
                     text-xs font-mono text-frost placeholder:text-dim
                     focus:outline-none focus:border-accent/40"
        />
      </div>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        <div className="max-h-[400px] overflow-y-auto">
          <table className="w-full text-xs font-mono">
            <thead className="sticky top-0 bg-surf3">
              <tr className="text-left text-dim uppercase tracking-wider">
                <th className="px-3 py-2 w-20">Time</th>
                <th className="px-3 py-2 w-16">CAN ID</th>
                <th className="px-3 py-2">Raw Hex</th>
                <th className="px-3 py-2">Decoded</th>
                <th className="px-3 py-2 w-20">Issue</th>
              </tr>
            </thead>
            <tbody>
              {filtered.map((e, i) => (
                <tr key={i} className="border-t border-brd hover:bg-surf3/50 transition-colors">
                  <td className="px-3 py-1.5 text-dim">{fmtRelMs(e.ts)}</td>
                  <td className="px-3 py-1.5" style={ID_CELL}>{e.canId}</td>
                  <td className="px-3 py-1.5 text-dim">{e.rawHex}</td>
                  <td className="px-3 py-1.5 text-frost">{e.decoded}</td>
                  <td className="px-3 py-1.5 text-orange">{e.issue}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </>
  )
}

// ── DTC Fault Codes (T3A + T3B) ──

function DtcTable({ entries }: { entries: DtcEntry[] }) {
  const [expandedIdx, setExpandedIdx] = useState<number | null>(null)
  const [sortKey, setSortKey] = useState<'module' | 'severity'>('module')

  const sorted = useMemo(() => {
    if (sortKey === 'severity') {
      const order: Record<string, number> = { CRITICAL: 0, WARNING: 1, INFO: 2, UNKNOWN: 3 }
      return [...entries].sort((a, b) => (order[a.severity || 'UNKNOWN'] ?? 3) - (order[b.severity || 'UNKNOWN'] ?? 3))
    }
    return entries
  }, [entries, sortKey])

  const statusColor = (s: string) => {
    const sl = s.toUpperCase()
    if (sl === 'ACTIVE' || sl === 'STORED' || isHistory(s)) return colors.orange   // History: the app's colour (#745)
    if (sl === 'PENDING') return colors.warn
    return colors.dim
  }

  const severityColor = (s?: string) => {
    if (!s) return colors.dim
    if (s === 'CRITICAL') return colors.red
    if (s === 'WARNING') return colors.orange
    if (s === 'INFO') return colors.cyan
    return colors.dim
  }

  return (
    <>
      <SectionLabel>Fault Codes ({entries.length})</SectionLabel>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        <div className="max-h-[500px] overflow-y-auto">
          <table className="w-full text-xs font-mono">
            <thead className="sticky top-0 bg-surf3">
              <tr className="text-left text-dim uppercase tracking-wider">
                <th className="px-3 py-2 w-16 cursor-pointer hover:text-frost" onClick={() => setSortKey('module')}>Module</th>
                <th className="px-3 py-2 w-20">Code</th>
                <th className="px-3 py-2 w-24">Status</th>
                <th className="px-3 py-2 w-20 cursor-pointer hover:text-frost" onClick={() => setSortKey('severity')}>Severity</th>
                <th className="px-3 py-2">Description</th>
                <th className="px-3 py-2 w-8"></th>
              </tr>
            </thead>
            <tbody>
              {sorted.map((dtc, i) => (
                <Fragment key={i}>
                  <tr
                    className={`border-t border-brd transition-colors ${dtc.freezeFrame ? 'cursor-pointer hover:bg-surf3/50' : ''}`}
                    onClick={() => dtc.freezeFrame && setExpandedIdx(expandedIdx === i ? null : i)}
                  >
                    <td className="px-3 py-1.5" style={ID_CELL}>{dtc.module}</td>
                    <td className="px-3 py-1.5 text-frost font-semibold">{dtc.fullCode ?? dtc.code}</td>
                    <td className="px-3 py-1.5">
                      <span
                        className="inline-block px-1.5 py-0.5 rounded text-[10px] uppercase font-semibold"
                        style={{ color: statusColor(dtc.status), backgroundColor: statusColor(dtc.status) + '18' }}
                      >
                        {dtcStatusName(dtc.status)}
                      </span>
                    </td>
                    <td className="px-3 py-1.5">
                      {dtc.severity && (
                        <span
                          className="inline-block px-1.5 py-0.5 rounded text-[10px] uppercase font-semibold"
                          style={{ color: severityColor(dtc.severity), backgroundColor: severityColor(dtc.severity) + '15' }}
                        >
                          {dtc.severity}
                        </span>
                      )}
                    </td>
                    <td className="px-3 py-1.5 text-mid">{dtc.description}</td>
                    <td className="px-3 py-1.5 text-dim">
                      {dtc.freezeFrame && (expandedIdx === i ? '▲' : '▼')}
                    </td>
                  </tr>
                  {/* Freeze Frame detail (T3A) */}
                  {expandedIdx === i && dtc.freezeFrame && (
                    <tr key={`ff-${i}`}>
                      <td colSpan={6} className="p-0">
                        <div className="bg-surf3 px-6 py-3 border-t border-brd">
                          {dtc.fullCode && Number.isInteger(dtc.freezeFrame.recordNumber) && dtc.freezeFrame.recordNumber >= 0 &&
                            dtc.freezeFrame.recordNumber < 255 && dtc.freezeFrame.entries.length === 0 &&
                            dtc.freezeFrame.identifierCount !== undefined && dtc.freezeFrame.dataLength !== undefined ? (
                            <>
                              <div className="text-xs text-frost">
                                Freeze Frame — Record #{dtc.freezeFrame.recordNumber} · {dtc.freezeFrame.identifierCount} {dtc.freezeFrame.identifierCount === 1 ? 'DID' : 'DIDs'} · {dtc.freezeFrame.dataLength} bytes
                              </div>
                              <div className="text-xs text-mid">
                                Readings unavailable. The data format for this module is unverified.
                              </div>
                            </>
                          ) : (
                            <div className="text-xs text-mid">
                              Freeze frame retained. The fault association, record number and readings are unverified.
                            </div>
                          )}
                        </div>
                      </td>
                    </tr>
                  )}
                </Fragment>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </>
  )
}

// ── NRC Suppression Table (T3C) ──

function NrcSuppressionTable({ entries }: { entries: NrcSuppression[] }) {
  return (
    <>
      <SectionLabel>NRC Suppression ({entries.length})</SectionLabel>
      <div className="rounded-lg border border-brd bg-surf2 overflow-hidden">
        <div className="max-h-[300px] overflow-y-auto">
          <table className="w-full text-xs font-mono">
            <thead className="sticky top-0 bg-surf3">
              <tr className="text-left text-dim uppercase tracking-wider">
                <th className="px-3 py-2">DID</th>
                <th className="px-3 py-2">NRC Code</th>
                <th className="px-3 py-2">NRC Name</th>
                <th className="px-3 py-2">First Seen</th>
                <th className="px-3 py-2">Suppressed After</th>
              </tr>
            </thead>
            <tbody>
              {entries.map((n, i) => (
                <tr key={i} className="border-t border-brd hover:bg-surf3/50 transition-colors">
                  <td className="px-3 py-1.5" style={ID_CELL}>{n.did}</td>
                  <td className="px-3 py-1.5 text-frost">0x{n.nrcCode.toString(16).toUpperCase().padStart(2, '0')}</td>
                  <td className="px-3 py-1.5 text-mid">{n.nrcName}</td>
                  <td className="px-3 py-1.5 text-dim">{fmtRelMs(n.firstSeenMs)}</td>
                  <td className="px-3 py-1.5 text-dim">{n.suppressedAfterCount} attempts</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </>
  )
}

// ── FPS Timeline ──

function FpsChart({ data }: { data: { ts: number; fps: number }[] }) {
  const chartData = useMemo(() => {
    const t0 = data[0]?.ts ?? 0
    return data.map((d) => ({ ts: (d.ts - t0) / 1000, fps: d.fps }))
  }, [data])

  const fmtTime = (sec: number) => {
    const m = Math.floor(sec / 60)
    const s = Math.round(sec % 60)
    return `${m}:${s.toString().padStart(2, '0')}`
  }

  return (
    <>
      <SectionLabel>App FPS Timeline</SectionLabel>
      <TimeSeriesChart
        data={chartData}
        series={[{ key: 'fps', label: 'FPS', color: colors.ok }]}
        xFormatter={fmtTime}
        height={140}
      />
    </>
  )
}

/** Format relative milliseconds as m:ss. */
function fmtRelMs(ms: number): string {
  const sec = Math.floor(ms / 1000)
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return `${m}:${s.toString().padStart(2, '0')}`
}
