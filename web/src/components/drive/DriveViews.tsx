// A drive's views (Overview, Engine, Readings, More charts, Diagnostics), loaded when a drive is first opened: they carry the charts, the
// chart engine and the map (the 300 kB first-visit budget, #384). More charts and Diagnostics keep the older look until
// slice 4 replaces them (#416 ticket 6).
import type { DriveView } from '../../lib/address'
import { TripPanel } from '../panels/TripPanel'
import { DiagnosticsPanel } from '../panels/DiagnosticsPanel'
import { OverviewView } from './OverviewView'
import { EngineView } from './EngineView'
import { ReadingsView } from './ReadingsView'

export function DriveViews({ view }: { view: DriveView }) {
  if (view === 'engine') return <EngineView />
  if (view === 'readings') return <ReadingsView />
  if (view === 'charts') return <TripPanel />
  if (view === 'diagnostics') return <DiagnosticsPanel />
  return <OverviewView />
}
