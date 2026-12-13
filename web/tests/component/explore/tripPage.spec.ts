import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { h, ref } from 'vue'
import { UApp } from '#components'
import TripPage from '../../../app/pages/[feedCode]/explore/trips/[tripId].vue'
import { withFeedContext } from '../../helpers/feedContext'
import { json, page, stubFetch } from '../../helpers/stubFetch'

const routeParams = vi.hoisted(() => ({ value: { tripId: 'T404' } as Record<string, string> }))
mockNuxtImport('useRoute', () => () => ({ params: routeParams.value, query: {} }))

async function settle() {
  for (let i = 0; i < 8; i++) await vi.advanceTimersByTimeAsync(0)
}

describe('explore trip page', () => {
  beforeEach(() => {
    useCookie('tt-demo-authenticated').value = 'true'
    vi.useFakeTimers({ shouldAdvanceTime: true })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('shows the not-found state for an unknown trip and never requests its dependents', async () => {
    const { calls } = stubFetch(({ url }) => {
      const { pathname } = new URL(url)
      if (pathname.endsWith('/trips/T404')) return json({ message: 'not found' }, 404)
      return page([])
    })

    const wrapper = await mountSuspended(
      { render: () => h(UApp, null, () => h(TripPage)) },
      withFeedContext({ selectedFeedCode: ref<string | null>('a') }),
    )
    await settle()

    expect(calls.some((c) => new URL(c.url).pathname.endsWith('/trips/T404'))).toBe(true)
    // No error alert, no endless skeleton: the page settles on the trip id with an empty body.
    expect(wrapper.text()).toContain('T404')
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(wrapper.find('.animate-pulse').exists()).toBe(false)
    const paths = calls.map((c) => new URL(c.url).pathname)
    expect(paths.some((p) => p.includes('/stop-times'))).toBe(false)
    expect(paths.some((p) => p.includes('/schedule-times'))).toBe(false)
    expect(paths.some((p) => /\/routes\//.test(p))).toBe(false)
    wrapper.unmount()
  })

  it('pairs each stop with its derived schedule time by position, even when stop_sequence starts at 0', async () => {
    routeParams.value = { tripId: 'T0' }
    stubFetch(({ url }) => {
      const { pathname } = new URL(url)
      if (pathname.endsWith('/trips/T0'))
        return json({ tripId: 'T0', routeId: 'R1', serviceId: 'S1', directionId: 0 })
      if (pathname.endsWith('/trips/T0/stop-times'))
        return page([
          { tripId: 'T0', stopSequence: 0, stopId: 'A', arrivalTime: '10:00:00', departureTime: '10:00:00' },
          { tripId: 'T0', stopSequence: 1, stopId: 'B', arrivalTime: '10:05:00', departureTime: '10:05:00' },
          { tripId: 'T0', stopSequence: 2, stopId: 'C', arrivalTime: '10:10:00', departureTime: '10:12:00' },
        ])
      if (pathname.endsWith('/schedule-times'))
        return page([
          { tripId: 'T0', stopPathIndex: 0, arrivalSec: 36060, departureSec: 36060, interpolated: false },
          { tripId: 'T0', stopPathIndex: 1, arrivalSec: 36360, departureSec: 36360, interpolated: false },
          { tripId: 'T0', stopPathIndex: 2, arrivalSec: 36600, departureSec: 36720, interpolated: false },
        ])
      if (pathname.endsWith('/stops'))
        return page([
          { stopId: 'A', stopCode: 'CA', stopName: 'Alpha', stopLat: 52.1, stopLon: 17.0 },
          { stopId: 'B', stopCode: 'CB', stopName: 'Beta', stopLat: 52.2, stopLon: 17.1 },
          { stopId: 'C', stopCode: null, stopName: 'Gamma', stopLat: 52.3, stopLon: 17.2 },
        ])
      return page([])
    })

    const wrapper = await mountSuspended(
      { render: () => h(UApp, null, () => h(TripPage)) },
      withFeedContext({ selectedFeedCode: ref<string | null>('a') }),
    )
    await settle()

    const rows = wrapper.findAll('[data-testid="trip-timetable"] li').map((r) => r.text().replace(/\s+/g, ' '))
    expect(rows).toHaveLength(3)
    // Row 1 is stop A: derived 10:01 next to its own GTFS 10:00, then its number and code.
    expect(rows[0]).toContain('1')
    expect(rows[0]).toContain('Alpha')
    expect(rows[0]).toContain('CA')
    expect(rows[0]).toContain('10:01')
    expect(rows[0]).toMatch(/gtfs 10:00/i)
    expect(rows[1]).toContain('Beta')
    expect(rows[1]).toContain('10:06')
    expect(rows[1]).toMatch(/gtfs 10:05/i)
    // Stop C: the vehicle waits, so the departure shows; GTFS agrees, so no GTFS line; no code -> stop_id.
    expect(rows[2]).toContain('Gamma')
    expect(rows[2]).toContain('C')
    expect(rows[2]).toContain('10:10')
    expect(rows[2]).toContain('dep 10:12')
    expect(rows[2]).not.toMatch(/gtfs/i)
    wrapper.unmount()
  })
})
