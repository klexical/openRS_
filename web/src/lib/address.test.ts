import { describe, it, expect } from 'vitest'
import { hrefOf, parseAddress } from './address'

// #416 ticket 2: a drive's address carries its view and its time range. `#/drive/<id>` stays the first view on the whole
// drive; anything not written the way Sapphire writes it reads as the first view on the whole drive (the page then puts
// the address right, in place: the integrator's call, 2026-11-18).

describe('#416 ticket 2: the address holds the view and the range', () => {
  it('a view and a range: read back as written', () => {
    expect(parseAddress('#/drive/a/charts?range=12000-47500')).toEqual({ place: 'drive', id: 'a', view: 'charts', range: { from: 12_000, to: 47_500 } })
    expect(parseAddress('#/drive/a/diagnostics')).toEqual({ place: 'drive', id: 'a', view: 'diagnostics', range: null })
    expect(parseAddress('#/drive/a?range=0-1000')).toEqual({ place: 'drive', id: 'a', view: 'overview', range: { from: 0, to: 1000 } })
  })

  it('the short form is the first view on the whole drive, both ways', () => {
    expect(parseAddress('#/drive/a')).toEqual({ place: 'drive', id: 'a', view: 'overview', range: null })
    expect(hrefOf({ place: 'drive', id: 'a' })).toBe('#/drive/a')
    expect(hrefOf({ place: 'drive', id: 'a', view: 'overview', range: null })).toBe('#/drive/a')
  })

  it('written by Sapphire: the view only when it is not the first, the range only when it is not the whole drive', () => {
    expect(hrefOf({ place: 'drive', id: 'a', view: 'charts', range: null })).toBe('#/drive/a/charts')
    expect(hrefOf({ place: 'drive', id: 'a', view: 'overview', range: { from: 5000, to: 9000 } })).toBe('#/drive/a?range=5000-9000')
    expect(hrefOf({ place: 'drive', id: 'a/b c', view: 'charts', range: { from: 0, to: 1 } })).toBe('#/drive/a%2Fb%20c/charts?range=0-1')
    expect(parseAddress('#/drive/a%2Fb%20c/charts?range=0-1')).toEqual({ place: 'drive', id: 'a/b c', view: 'charts', range: { from: 0, to: 1 } })
  })

  it('an unknown view or a garbled range: the first view, the whole drive (the page rewrites the address)', () => {
    expect(parseAddress('#/drive/a/heat')).toEqual({ place: 'drive', id: 'a', view: 'overview', range: null })
    expect(parseAddress('#/drive/a/charts?range=soon')).toEqual({ place: 'drive', id: 'a', view: 'charts', range: null })
    expect(parseAddress('#/drive/a/charts?zoom=1')).toEqual({ place: 'drive', id: 'a', view: 'charts', range: null })
    expect(hrefOf(parseAddress('#/drive/a/heat?range=x'))).toBe('#/drive/a')
  })

  it('the list and Settings are as before', () => {
    expect(parseAddress('#/')).toEqual({ place: 'drives' })
    expect(parseAddress('#/settings')).toEqual({ place: 'settings' })
    expect(parseAddress('#/drive/')).toEqual({ place: 'drives' })
    expect(parseAddress('#/drive/%E0%A4%A')).toEqual({ place: 'drives' })
  })
})

describe('#416 ticket 6: the views after Overview arrives (owner, 2026-11-29: the rest stays in "More charts")', () => {
  it('a drive offers Overview, Engine (#416 ticket 7), Readings (#806), More charts and Diagnostics; Overview is the first', async () => {
    const { DRIVE_VIEWS } = await import('./address')
    expect([...DRIVE_VIEWS]).toEqual(['overview', 'engine', 'readings', 'charts', 'diagnostics'])
    expect(parseAddress('#/drive/a/engine?range=0-1000')).toEqual({ place: 'drive', id: 'a', view: 'engine', range: { from: 0, to: 1000 } })
  })

  it("an address saved with an old view still opens what took its place: Dashboard is Overview, Trip is More charts", () => {
    expect(parseAddress('#/drive/a/dashboard?range=1000-2000')).toEqual({ place: 'drive', id: 'a', view: 'overview', range: { from: 1000, to: 2000 } })
    expect(parseAddress('#/drive/a/trip')).toEqual({ place: 'drive', id: 'a', view: 'charts', range: null })
  })
})
