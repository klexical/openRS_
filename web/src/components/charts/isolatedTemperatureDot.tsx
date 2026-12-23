import type { DotItemDotProps } from 'recharts'

/**
 * A line or area draws no segment for a single coordinate between gaps. Use the
 * visible SVG points so the same rule covers brushed windows and duplicate times.
 */
export function isolatedTemperatureDot({ index, cx, cy, points, stroke }: DotItemDotProps) {
  if (cx == null || cy == null || points[index - 1]?.y != null) return null
  // Only the first point of a run looks ahead. D3 discards coincident repeats.
  for (let i = index + 1; i < points.length && points[i].y != null; i++) {
    if (points[i].x !== cx || points[i].y !== cy) return null
  }
  return <circle className="isolated-temperature" cx={cx} cy={cy} r={2} fill={stroke} />
}
