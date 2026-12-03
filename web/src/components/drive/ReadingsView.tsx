// Readings, a drive's view of any readings it recorded, charted together over the drive (#806). The strip of the whole
// drive stays at the top without the route map, so the chart is on the first screen; chart and table follow the page's
// one range and cursor (lib/selection.ts).
import { useCurrentDrive } from '../../store'
import { ReadingsChart } from '../chart/ReadingsChart'
import { DriveTop } from './DriveTop'

export function ReadingsView() {
  const { id, state, session } = useCurrentDrive()
  if (state === 'being read' || state === 'read failed' || !session || !id) return <div aria-busy="true" />
  if (!session.trip || session.trip.points.length === 0) {
    return <p className="a-notice">This import has no drive recording, so there are no readings to chart.</p>
  }
  return <div className="a-engine"><DriveTop trip={session.trip} map={false} /><ReadingsChart key={id} driveId={id} trip={session.trip} /></div>
}
