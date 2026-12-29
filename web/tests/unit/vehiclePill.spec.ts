import { describe, expect, it } from 'vitest'
import { headingDistance, pillWidth, vehiclePill } from '../../app/utils/vehiclePill'

const route = { routeShortName: '30b', routeTextColor: '#FFFFFF' }

describe('vehiclePill', () => {
  it('names the route in its own colour, with readable text', () => {
    expect(vehiclePill({ state: 'matched', route, color: '#a2238e', theme: 'light' }))
      .toMatchObject({ label: '30b', background: '#a2238e', text: '#FFFFFF', badge: null })
    expect(vehiclePill({ state: 'matched', route, color: '#eceef2', theme: 'dark' }).text).toBe('#18181b')
  })

  it('marks a stale and a standing vehicle with different badges, keeping the route colour', () => {
    const stale = vehiclePill({ state: 'stale', route, color: '#d849c1', theme: 'dark' })
    const stopped = vehiclePill({ state: 'stopped', route, color: '#d849c1', theme: 'dark' })
    expect(stale.background).toBe('#d849c1')
    expect(stale.badge).not.toBeNull()
    expect(stopped.badge).not.toBeNull()
    expect(stopped.badge).not.toBe(stale.badge)
  })

  it('greys out a vehicle without signal but keeps its route number', () => {
    const lost = vehiclePill({ state: 'noSignal', route, color: '#d849c1', theme: 'dark' })
    expect(lost.label).toBe('30b')
    expect(lost.background).not.toBe('#d849c1')
  })

  it('shows a question mark on grey when the route is unknown', () => {
    const unknown = vehiclePill({ state: 'unmatched', route: null, color: '#d849c1', theme: 'light' })
    expect(unknown.label).toBe('?')
    expect(unknown.background).not.toBe('#d849c1')
  })
})

describe('headingDistance', () => {
  it('is the same all around a round pill and grows sideways on a wide one', () => {
    const round = pillWidth(5)
    expect(headingDistance(round, 90)).toBeCloseTo(headingDistance(round, 0))
    expect(headingDistance(round, 45)).toBeCloseTo(headingDistance(round, 0))
    const wide = pillWidth(40)
    expect(headingDistance(wide, 0)).toBeCloseTo(headingDistance(round, 0))
    expect(headingDistance(wide, 90) - headingDistance(wide, 0)).toBeCloseTo((wide - round) / 2)
    expect(headingDistance(wide, 270)).toBeCloseTo(headingDistance(wide, 90))
  })
})
