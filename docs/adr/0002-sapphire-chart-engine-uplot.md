# ADR 0002: Sapphire draws a drive's charts with uPlot

**Status:** accepted. Decided for Sapphire slice 3 ([#416](https://github.com/klexical/openRS_/issues/416)) under the
spec in [#389](https://github.com/klexical/openRS_/issues/389). It unblocks ticket 5 (the chart seam and the fixed top).

## Context

Slice 3 rebuilds a drive's page around one time range and one cursor shared by a range strip, every chart and the
route. Dragging the range redraws all of them on every frame, on a phone as well as a desktop. Recharts, which draws
today's views, has no shared range or cursor and redraws through React, so the slice needs a chart engine.

Apache ECharts was the provisional choice and uPlot the fallback. The rule for choosing was agreed before anything was
measured:

- "Smooth" means at least 30 redraws a second while dragging the range on a drive of about an hour, with the cursor
  moving.
- It is measured in mobile emulation with the CPU slowed four times, and labelled as emulation.
- The test runs on the longest real drive if it lasts 40 minutes or more; otherwise two real drives are joined and the
  run is labelled JOINED.
- If both engines pass, ECharts is chosen. If one passes, that one is chosen. If neither passes, the data is thinned
  first.
- Both test pages carry the same parts: the range strip, a value readout, the shared cursor, and speed, RPM and boost
  charts.

## Measurement

The test used one real drive export of 53 minutes (3,191 points), so nothing was joined. The data was read only for the
run and never committed. Each page was opened in phone emulation with the CPU slowed four times. The range was dragged
for 8 seconds after a 2-second warm-up, and each page was measured three times.

| Page | Redraws a second | Frames slower than 50 ms |
|---|---|---|
| uPlot 1.6.32 | 32.7, 38.5, 37.4 | 0 to 5 of about 300 |
| ECharts 6.0.0, as first built | 18.1, 17.6, 18.1 | 63 to 70 of about 145 |
| ECharts 6.0.0, tuned (graphic window, axis-pointer cursor) | 19.2, 19.0, 20.2 | 35 to 52 of about 155 |

The tuned ECharts page also drew less than uPlot's: it sampled the whole series instead of the visible range and drew no
cursor line. That favours ECharts, and it still reached only about two thirds of the threshold.

## Decision

1. **uPlot draws a drive's charts.** Only uPlot passed the agreed rule.
2. **No view imports the engine.** Views describe a chart as data (series, units, gaps, markers, bands), and one
   adapter draws that description with uPlot (#416, ticket 5). Replacing the engine later means replacing the adapter.
3. **The engine loads only on a drive's page.** That keeps the first visit under the 300 kB budget. uPlot's minified
   build is about 52 kB; ECharts' full build is about 1,092 kB.

## Consequences

- uPlot is a smaller library with fewer built-in parts. Things ECharts would have given for free are drawn by the adapter
  through uPlot's hooks: the range window on the strip, bands, event markers and the text summary per chart.
- The touch check on a real phone (pinch, drag, cursor) stays an owner check after delivery B is live, recorded under
  #389. It confirms touch handling; it does not change this decision.
- The existing views keep Recharts until each is replaced, as #416 says; Recharts leaves once the last old view goes.
