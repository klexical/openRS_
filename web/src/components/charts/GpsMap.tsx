import { useState, useMemo, useEffect, useRef } from 'react'
import { MapContainer, TileLayer, Polyline, CircleMarker, Popup, useMap } from 'react-leaflet'
import 'leaflet/dist/leaflet.css'
import type { TripPoint, PeakEvent, Bookmark } from '../../types/session'
import { colors } from '../../styles/tokens'
import { boostLabel, primaryBoostSource, sourceName } from '../../lib/boost'
import { useUnitFormatters } from '../../lib/format'
import { noteHeading } from '../../lib/observerNotes'
import {
  type ColorMode,
  colorModes,
  pointColor,
  colorLegend,
  peakMarkerStyle,
} from '../../lib/mapColors'

// ── Basemap (#240) ─────────────────────────────────────────────────
// OpenStreetMap's standard tiles (no key in the bundle), darkened by the `basemap-dark` display filter in index.css.
// Their tile usage policy requires the attribution to be shown, so the attribution control stays on. The keyless CARTO
// dark_all endpoint used before answers every tile with one placeholder image.
const BASEMAP_URL = 'https://tile.openstreetmap.org/{z}/{x}/{y}.png'
const BASEMAP_ATTRIBUTION =
  '<a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener">© OpenStreetMap contributors</a>'

interface GpsMapProps {
  points: TripPoint[]
  peakEvents: PeakEvent[]
  bookmarks?: Bookmark[]
  height?: string
  /**
   * The drive page's selection (#416 ticket 5), in ms from the first point: the stretch inside [range] is drawn over the
   * route in the palette's ink colour, and the [cursor] as a ring with a dot, so the route follows the strip and the charts.
   */
  range?: { from: number; to: number } | null
  cursor?: number | null
}

// ── Color-segmented polyline builder ────────────────────────────────

interface ColorSegment {
  positions: [number, number][]
  color: string
}

function buildColorSegments(points: TripPoint[], mode: ColorMode): ColorSegment[] {
  if (points.length === 0) return []
  const segments: ColorSegment[] = []
  const boostSource = mode === 'boost' ? primaryBoostSource(points) : null
  let currentColor = pointColor(points[0], mode, boostSource)
  let currentPositions: [number, number][] = [[points[0].lat, points[0].lng]]

  for (let i = 1; i < points.length; i++) {
    const p = points[i]
    const prev = points[i - 1]
    const gap = p.ts - prev.ts > 5000

    const color = pointColor(p, mode, boostSource)
    if (color !== currentColor || gap) {
      segments.push({ positions: currentPositions, color: currentColor })
      currentColor = color
      currentPositions = gap
        ? [[p.lat, p.lng]]
        : [[prev.lat, prev.lng]] // overlap for seamless join
    }
    currentPositions.push([p.lat, p.lng])
  }
  if (currentPositions.length >= 2) {
    segments.push({ positions: currentPositions, color: currentColor })
  }
  return segments
}

// ── Zoom-to-fit helper ──────────────────────────────────────────────

function ZoomToFit({ points }: { points: TripPoint[] }) {
  const map = useMap()
  const fitted = useRef(false)

  useEffect(() => {
    if (fitted.current || points.length < 2) return
    const lats = points.map((p) => p.lat).filter((v) => v !== 0)
    const lngs = points.map((p) => p.lng).filter((v) => v !== 0)
    if (lats.length < 2) return

    const bounds: [[number, number], [number, number]] = [
      [Math.min(...lats), Math.min(...lngs)],
      [Math.max(...lats), Math.max(...lngs)],
    ]
    // no zoom animation: one still running when the map is left (a drive closed within moments of opening) threw
    // Leaflet's "_leaflet_pos" page error (L108, #384 ticket 03); the map now opens at the fitted view at once
    map.fitBounds(bounds, { padding: [40, 40], animate: false })
    fitted.current = true
  }, [map, points])

  return null
}

// ── Attribution height (#240) ───────────────────────────────────────
// OpenStreetMap's attribution must stay visible. Leaflet draws it in the bottom-right corner and wraps it on a narrow map
// (three lines on a phone, where the map is about 135 px wide beside the nav rail), so the legend is placed above its
// measured height instead of at a fixed offset.

function AttributionHeight({ onHeight }: { onHeight: (px: number) => void }) {
  const map = useMap()
  useEffect(() => {
    const el = map.attributionControl?.getContainer()
    if (!el) return
    const report = () => onHeight(el.offsetHeight)
    report()
    if (typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(report)
    observer.observe(el)
    return () => observer.disconnect()
  }, [map, onHeight])
  return null
}

// ── Main component ──────────────────────────────────────────────────

export function GpsMap({ points, peakEvents, bookmarks, height = '55vh', range = null, cursor = null }: GpsMapProps) {
  const [colorMode, setColorMode] = useState<ColorMode>('speed')
  const [attributionPx, setAttributionPx] = useState(18)          // one line until measured
  // #384 ticket 09: when the map server cannot be reached, the route is drawn on a plain background and says so. A tile
  // that fails before any has loaded marks the background unavailable; a tile that loads later takes it back.
  const [basemapUnavailable, setBasemapUnavailable] = useState(false)
  const tileLoaded = useRef(false)

  // All colour modes are built once per trip (main e9cd565) — switching SPD / BOOST / … is a lookup, not
  // another walk of a long route.
  const segmentsByMode = useMemo(() => {
    const byMode = {} as Record<ColorMode, ColorSegment[]>
    for (const m of colorModes) byMode[m.id] = buildColorSegments(points, m.id)
    return byMode
  }, [points])
  const segments = segmentsByMode[colorMode]
  const fmt = useUnitFormatters()
  const legend = useMemo(() => colorLegend(colorMode, fmt.boostUnit, fmt.unitSystem), [colorMode, fmt.boostUnit, fmt.unitSystem])
  // #207: the BOOST colour mode colours one measurement — named in the legend (TIP / BOOST 0x0F8 / source not recorded)
  const boostSourceName = useMemo(() => sourceName(primaryBoostSource(points)), [points])

  // Spacings over 5 s between points (#392). The points do not say why: the app records a point only when a position
  // update arrives, so the same spacing follows a pause, a lost adapter connection or a missing fix. The marker says
  // only that no points were recorded for that long.
  const gapPoints = useMemo(() => {
    const gaps: { lat: number; lng: number; gapSec: number }[] = []
    for (let i = 1; i < points.length; i++) {
      const gap = points[i].ts - points[i - 1].ts
      if (gap > 5000) {
        gaps.push({ lat: points[i - 1].lat, lng: points[i - 1].lng, gapSec: gap / 1000 })
      }
    }
    return gaps
  }, [points])

  const hasValidGps = points.some((p) => p.lat !== 0 && p.lng !== 0)
  if (!hasValidGps) {
    return (
      <div
        style={{ height, background: colors.surf, borderRadius: 12, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
      >
        <span style={{ color: colors.dim, fontFamily: 'JetBrains Mono, monospace', fontSize: 13 }}>
          No GPS data available
        </span>
      </div>
    )
  }

  const center: [number, number] = [points[0].lat, points[0].lng]

  return (
    <div style={{ position: 'relative', borderRadius: 12, overflow: 'hidden' }}>
      <MapContainer
        center={center}
        zoom={14}
        style={{ height, width: '100%', background: colors.bg }}
        zoomControl={false}
      >
        <TileLayer url={BASEMAP_URL} attribution={BASEMAP_ATTRIBUTION} maxZoom={19} className="basemap-dark"
          eventHandlers={{
            tileload: () => { tileLoaded.current = true; setBasemapUnavailable(false) },
            tileerror: () => { if (!tileLoaded.current) setBasemapUnavailable(true) },
          }} />
        <ZoomToFit points={points} />
        <AttributionHeight onHeight={setAttributionPx} />

        {/* Color-segmented route */}
        {segments.map((seg, i) => (
          <Polyline
            key={i}
            positions={seg.positions}
            pathOptions={{ color: seg.color, weight: 4, opacity: 0.9, lineJoin: 'round', lineCap: 'round' }}
          />
        ))}

        <SelectionOnRoute points={points} range={range} cursor={cursor} />

        {/* Start marker */}
        <CircleMarker
          center={[points[0].lat, points[0].lng]}
          radius={7}
          pathOptions={{ color: colors.ok, fillColor: colors.ok, fillOpacity: 1, weight: 2 }}
        >
          <Popup><span style={{ fontFamily: 'JetBrains Mono', fontSize: 12 }}>Start</span></Popup>
        </CircleMarker>

        {/* Finish marker */}
        {points.length >= 2 && (
          <CircleMarker
            center={[points[points.length - 1].lat, points[points.length - 1].lng]}
            radius={7}
            pathOptions={{ color: colors.red, fillColor: colors.red, fillOpacity: 1, weight: 2 }}
          >
            <Popup><span style={{ fontFamily: 'JetBrains Mono', fontSize: 12 }}>Finish</span></Popup>
          </CircleMarker>
        )}

        {/* Recording-gap markers: no cause named (#392) */}
        {gapPoints.map((p, i) => (
          <CircleMarker
            key={`gap-${i}`}
            center={[p.lat, p.lng]}
            radius={5}
            pathOptions={{ color: colors.warn, fillColor: colors.warn, fillOpacity: 0.9, weight: 1 }}
          >
            <Popup>
              <span style={{ fontFamily: 'JetBrains Mono', fontSize: 12 }}>
                No points recorded — {p.gapSec.toFixed(0)} s
              </span>
            </Popup>
          </CircleMarker>
        ))}

        {/* Bookmark markers (T2C) */}
        {bookmarks?.map((bm, i) => {
          if (bm.lat === 0 && bm.lng === 0) return null
          return (
            <CircleMarker
              key={`bm-${i}`}
              center={[bm.lat, bm.lng]}
              radius={6}
              pathOptions={{ color: '#E040FB', fillColor: '#E040FB', fillOpacity: 0.9, weight: 2 }}
            >
              <Popup>
                <div style={{ fontFamily: 'JetBrains Mono', fontSize: 11 }}>
                  <div style={{ fontWeight: 700, marginBottom: 2 }}>{noteHeading({ text: bm.label })}</div>
                  <div>{bm.speedKph == null ? '—' : fmt.speed(bm.speedKph)} · {bm.rpm ?? '—'} RPM{bm.boostPsi != null ? ` · ${fmt.boost(bm.boostPsi)}` : ''}</div>
                </div>
              </Popup>
            </CircleMarker>
          )
        })}

        {/* Peak markers */}
        {peakEvents.map((peak, i) => {
          if (peak.lat === 0 && peak.lng === 0) return null
          const style = peakMarkerStyle(peak.type)
          const prefix = peak.type === 'boost' ? boostLabel(peak.source) : style.prefix
          // Pressure peaks in the selected unit (#207); other peak types as before
          const label = peak.type === 'boost'
            ? `${prefix}: ${fmt.boost(peak.value)}`
            : `${prefix}: ${peak.value.toFixed(style.decimals)}${style.unit}`
          return (
            <CircleMarker
              key={`peak-${i}`}
              center={[peak.lat, peak.lng]}
              radius={8}
              pathOptions={{ color: style.color, fillColor: style.color, fillOpacity: 1, weight: 3 }}
            >
              <Popup>
                <span style={{ fontFamily: 'JetBrains Mono', fontSize: 12, fontWeight: 600 }}>
                  {label}
                </span>
              </Popup>
            </CircleMarker>
          )
        })}
      </MapContainer>
      {basemapUnavailable && (
        <p role="status" style={{ position: 'absolute', top: 10, left: 10, zIndex: 1000, margin: 0, padding: '4px 10px', borderRadius: 8,
          background: colors.surf, color: colors.frost, border: `1px solid ${colors.brd}`, fontFamily: 'JetBrains Mono, monospace', fontSize: 12 }}>
          Map background unavailable
        </p>
      )}

      {/* Color mode selector */}
      <div
        style={{
          position: 'absolute',
          top: 12,
          right: 12,
          maxWidth: 'calc(100% - 24px)',            // a narrow map wraps the buttons instead of running past its edge
          zIndex: 1000,
          display: 'flex',
          flexWrap: 'wrap',
          justifyContent: 'flex-end',
          gap: 2,
          background: `color-mix(in srgb, ${colors.bg} 80%, transparent)`,   // the palette's background, 80 %
          borderRadius: 8,
          padding: 3,
          backdropFilter: 'blur(8px)',
        }}
      >
        {colorModes.map((m) => (
          <button
            key={m.id}
            onClick={() => setColorMode(m.id)}
            style={{
              padding: '4px 10px',
              borderRadius: 6,
              border: 'none',
              cursor: 'pointer',
              fontFamily: 'JetBrains Mono, monospace',
              fontSize: 11,
              fontWeight: 600,
              letterSpacing: '0.05em',
              background: colorMode === m.id ? colors.accent : 'transparent',
              color: colorMode === m.id ? colors.bg : colors.mid,
              transition: 'all 150ms ease',
            }}
          >
            {m.label}
          </button>
        ))}
      </div>

      {/* Color legend — above the attribution's measured height, so the two never meet however narrow the map (#240).
          Wraps rather than leave the map. */}
      <div
        style={{
          position: 'absolute',
          bottom: attributionPx + 8,
          left: 12,
          maxWidth: 'calc(100% - 24px)',
          zIndex: 1000,
          display: 'flex',
          flexWrap: 'wrap',
          gap: 10,
          background: `color-mix(in srgb, ${colors.bg} 80%, transparent)`,   // the palette's background, 80 %
          borderRadius: 8,
          padding: '5px 10px',
          backdropFilter: 'blur(8px)',
        }}
      >
        {colorMode === 'boost' && (
          <span style={{ fontFamily: 'JetBrains Mono, monospace', fontSize: 10, color: colors.accent, letterSpacing: '0.03em' }}>
            {boostSourceName} {fmt.boostUnit}
          </span>
        )}
        {legend.map((entry) => (
          <div key={entry.label} style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <div style={{ width: 10, height: 10, borderRadius: '50%', background: entry.color }} />
            <span
              style={{
                fontFamily: 'JetBrains Mono, monospace',
                fontSize: 10,
                color: colors.frost,
                letterSpacing: '0.03em',
              }}
            >
              {entry.label}
            </span>
          </div>
        ))}
      </div>
    </div>
  )
}

/** The page's range as a highlighted stretch of the route and its cursor as a ring with a dot (#416 ticket 5). */
function SelectionOnRoute({ points, range, cursor }: { points: TripPoint[]; range: { from: number; to: number } | null; cursor: number | null }) {
  const t0 = points[0]?.ts ?? 0
  const stretch = useMemo(() => (range
    ? points.filter((p) => p.ts - t0 >= range.from && p.ts - t0 <= range.to && (p.lat !== 0 || p.lng !== 0)).map((p) => [p.lat, p.lng] as [number, number])
    : []), [points, range, t0])
  const at = useMemo(() => {
    if (cursor === null) return null
    let best: TripPoint | null = null
    for (const p of points) {
      if (p.lat === 0 && p.lng === 0) continue
      if (!best || Math.abs(p.ts - t0 - cursor) < Math.abs(best.ts - t0 - cursor)) best = p
    }
    return best
  }, [points, cursor, t0])
  // Leaflet draws SVG attributes, which take a colour value, not var(): the palette's ink and background, read once a
  // render (the page sets them on .look-a)
  const box = typeof document !== 'undefined' ? document.querySelector('.look-a') : null
  const ink = (box && getComputedStyle(box).getPropertyValue('--a-ink').trim()) || '#E8F4FF'
  const ground = (box && getComputedStyle(box).getPropertyValue('--a-bg').trim()) || '#05070A'
  return (
    <>
      {stretch.length > 1 && (
        <Polyline positions={stretch} pathOptions={{ color: ink, weight: 7, opacity: 0.45, lineCap: 'round', lineJoin: 'round' }} />
      )}
      {at && (
        <CircleMarker center={[at.lat, at.lng]} radius={8}
          pathOptions={{ color: ink, weight: 3, fillColor: ground, fillOpacity: 1 }} />
      )}
    </>
  )
}
