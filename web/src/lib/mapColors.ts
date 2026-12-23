import type { TripPoint } from '../types/session'
import { colors } from '../styles/tokens'
import { boostFor, type BoostSource } from './boost'
import { convertBoost, convertTemp, tempUnit, type BoostUnit, type UnitSystem } from './units'

/**
 * Color modes for the GPS map polyline — mirrors Android DriveMap.kt ColorMode.
 */
export type ColorMode = 'speed' | 'mode' | 'boost' | 'throttle' | 'latG' | 'oilTemp'

export const colorModes: { id: ColorMode; label: string }[] = [
  { id: 'speed', label: 'SPD' },
  { id: 'mode', label: 'MODE' },
  { id: 'boost', label: 'BOOST' },
  { id: 'throttle', label: 'THRTL' },
  { id: 'latG', label: 'G-LAT' },
  { id: 'oilTemp', label: 'TEMP' },
]

/**
 * Returns a CSS color string for a trip point based on the active color mode. BOOST colours one measurement only
 * ([boostSource], the drive peak's — lib/boost.ts); another source's point or one without a reading is dimmed (#207).
 */
export function pointColor(point: TripPoint, mode: ColorMode, boostSource: BoostSource | null = null): string {
  switch (mode) {
    case 'speed':
      if (point.speedKph == null) return colors.dim // no speed reading (#515) — never drawn as standing
      if (point.speedKph < 60) return colors.ok
      if (point.speedKph < 100) return colors.cyan
      if (point.speedKph < 140) return colors.warn
      return colors.orange

    case 'mode': {
      const m = point.driveMode.toLowerCase()
      if (m === 'normal') return colors.cyan
      if (m === 'sport') return colors.warn
      if (m === 'track') return colors.ok
      if (m === 'drift') return colors.orange
      return colors.dim // "--": the app did not know the mode yet (#516) — never drawn as Normal
    }

    case 'boost': {
      const psi = boostFor(point, boostSource)
      if (psi == null) return colors.dim
      if (psi < 0) return colors.cyan
      if (psi < 8) return colors.ok
      if (psi < 16) return colors.warn
      return colors.orange
    }

    case 'throttle':
      if (point.throttlePct < 25) return colors.cyan
      if (point.throttlePct < 50) return colors.ok
      if (point.throttlePct < 75) return colors.warn
      return colors.orange

    case 'latG':
      if (point.latG == null) return colors.dim   // no current reading (#722)
      if (Math.abs(point.latG) < 0.3) return colors.cyan
      if (Math.abs(point.latG) < 0.6) return colors.ok
      if (Math.abs(point.latG) < 0.9) return colors.warn
      return colors.orange

    case 'oilTemp':
      if (!Number.isFinite(point.oilTempC) || point.oilTempC <= -90) return colors.dim
      if (point.oilTempC < 0) return colors.cyan
      if (point.oilTempC < 90) return colors.ok
      if (point.oilTempC < 110) return colors.warn
      return colors.orange
  }
}

/** Legend entries for the given color mode (label + color pairs). */
export function colorLegend(mode: ColorMode, boostUnit: BoostUnit = 'PSI', unitSystem: UnitSystem = 'metric'): { label: string; color: string }[] {
  switch (mode) {
    case 'speed':
      return [
        { label: '<60', color: colors.ok },
        { label: '60-100', color: colors.cyan },
        { label: '100-140', color: colors.warn },
        { label: '140+', color: colors.orange },
      ]
    case 'mode':
      return [
        { label: 'Normal', color: colors.cyan },
        { label: 'Sport', color: colors.warn },
        { label: 'Track', color: colors.ok },
        { label: 'Drift', color: colors.orange },
        { label: '-- not known yet', color: colors.dim },   // the app's "--": mode not reported yet (#516)
      ]
    case 'boost': {
      // Band edges are 8 / 16 psi — labelled in the selected unit (#207)
      const [a, b] = [8, 16].map((psi) => convertBoost(psi, boostUnit).toFixed(boostUnit === 'bar' ? 2 : 0))
      return [
        { label: 'Vac', color: colors.cyan },
        { label: `<${a}`, color: colors.ok },
        { label: `${a}-${b}`, color: colors.warn },
        { label: `${b}+`, color: colors.orange },
      ]
    }
    case 'throttle':
      return [
        { label: '<25%', color: colors.cyan },
        { label: '25-50', color: colors.ok },
        { label: '50-75', color: colors.warn },
        { label: '75+', color: colors.orange },
      ]
    case 'latG':
      return [
        { label: '<0.3g', color: colors.cyan },
        { label: '0.3-0.6', color: colors.ok },
        { label: '0.6-0.9', color: colors.warn },
        { label: '0.9+', color: colors.orange },
      ]
    case 'oilTemp': {
      const unit = tempUnit(unitSystem)
      const [low, warm, high] = [0, 90, 110].map((c) => convertTemp(c, unitSystem))
      return [
        { label: `<${low}${unit}`, color: colors.cyan },
        { label: `${low}–<${warm}${unit}`, color: colors.ok },
        { label: `${warm}–<${high}${unit}`, color: colors.warn },
        { label: `≥${high}${unit}`, color: colors.orange },
      ]
    }
  }
}

/** Peak marker colors and labels matching Android DriveMap. */
export function peakMarkerStyle(type: string): { color: string; prefix: string; unit: string; decimals: number } {
  switch (type) {
    case 'rpm':   return { color: colors.warn, prefix: 'RPM', unit: '', decimals: 0 }
    case 'boost': return { color: colors.cyan, prefix: 'Boost', unit: ' PSI', decimals: 1 }
    case 'latG':  return { color: colors.orange, prefix: 'Lat-G', unit: '', decimals: 2 }
    case 'speed': return { color: colors.frost, prefix: 'Speed', unit: ' kph', decimals: 0 }
    default:      return { color: colors.frost, prefix: type, unit: '', decimals: 1 }
  }
}
