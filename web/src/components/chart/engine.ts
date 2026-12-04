// The one place that loads the chart engine (#416 ticket 5; docs/adr/0002-sapphire-chart-engine-uplot.md). Views
// describe charts as data (lib/chartSpec.ts) and draw them through DriveChart and RangeStrip here; nothing else imports
// uPlot. The engine is loaded on a drive's page only, so it stays out of the first visit (the 300 kB budget, #389).
import type uPlotType from 'uplot'
import type { SeriesRole } from '../../lib/chartSpec'

export type UPlot = uPlotType
export type UPlotCtor = typeof uPlotType
export type AlignedData = uPlotType.AlignedData

let loading: Promise<UPlotCtor | null> | null = null

/** The engine, or null where nothing can be drawn (no canvas: a test's DOM). The text summary is shown either way. */
export function loadEngine(): Promise<UPlotCtor | null> {
  if (!loading) {
    const canDraw = typeof document !== 'undefined' && typeof window !== 'undefined' && typeof window.matchMedia === 'function'
      && (() => { try { return document.createElement('canvas').getContext('2d') !== null } catch { return false } })()
    loading = canDraw
      ? Promise.all([import('uplot'), import('uplot/dist/uPlot.min.css')]).then(([m]) => m.default, () => null)
      : Promise.resolve(null)
  }
  return loading
}

/** Data colours: fixed whatever the paint or palette (#384 ticket 08, styles/tokens.ts), one per measurement. */
export const ROLE_COLOR: Record<SeriesRole, string> = {
  speed: '#00FF88',
  rpm: '#0091EA',
  boostTip: '#FF4D00',
  boostCan: '#FFCC00',
  boostLegacy: '#E040FB',
  boostManifold: '#FFCC00',
  boostTarget: '#AA00FF',
  wgdc: '#00E5FF',
}

/** A saved limit's line on a chart (#806): warning and critical, the colours the app warns in. */
export const LIMIT_COLOR = { warn: '#FFCC00', crit: '#FF4D00' } as const

/** A palette colour from the page's CSS custom properties (the canvas needs a value, not a var()). */
export function cssColor(name: string, fallback: string): string {
  if (typeof document === 'undefined') return fallback
  const el = document.querySelector('.look-a') ?? document.documentElement
  const v = getComputedStyle(el).getPropertyValue(name).trim()
  return v || fallback
}
