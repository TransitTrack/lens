import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { computed, h, ref } from 'vue'
import { UApp } from '#components'
import GtfsRtPage from '../../app/pages/[feedCode]/gtfs-rt.vue'
import { withFeedContext } from '../helpers/feedContext'
import { json, stubFetch } from '../helpers/stubFetch'

const NOW = Math.round(Date.now() / 1000)

const tripUpdates = {
  header: { gtfsRealtimeVersion: '2.0', incrementality: 'FULL_DATASET', timestamp: String(NOW) },
  entity: [
    {
      id: 'T1:20261209',
      tripUpdate: {
        trip: { tripId: 'T1', routeId: '172', startDate: '20261209' },
        vehicle: { id: 'dev-193', label: 'PY3915P' },
        stopTimeUpdate: [{ stopSequence: 3, stopId: 'S3', arrival: { time: String(NOW + 60) } }],
      },
    },
    { id: 'T2:20261209', tripUpdate: { trip: { tripId: 'T2', routeId: '9' } } },
  ],
}

async function settle() {
  for (let i = 0; i < 8; i++) await vi.advanceTimersByTimeAsync(0)
}

describe('GTFS-RT feeds page', () => {
  beforeEach(() => {
    useCookie('tt-demo-authenticated').value = 'true'
    vi.useFakeTimers({ shouldAdvanceTime: true })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  async function mountPage(handler: Parameters<typeof stubFetch>[0]) {
    const { calls } = stubFetch(handler)
    const wrapper = await mountSuspended(
      { render: () => h(UApp, null, () => h(GtfsRtPage)) },
      withFeedContext({ selectedFeedCode: ref('a'), selectedAvlFeedCode: computed(() => 'avl-a') }),
    )
    await settle()
    return { wrapper, calls }
  }

  it('reads the JSON rendering of the published feed and checks its entities', async () => {
    const { wrapper, calls } = await mountPage(() => json(tripUpdates))
    const url = new URL(calls[0]!.url)
    expect(url.pathname).toBe('/gtfs-rt/avl-a/trip-updates')
    expect(url.searchParams.get('format')).toBe('json')

    const header = wrapper.get('[data-testid="gtfs-rt-header"]').text()
    expect(header).toContain('2.0')
    expect(header).toContain('FULL_DATASET')
    const entities = wrapper.get('[data-testid="gtfs-rt-entities"]').text()
    expect(entities).toContain('T1')
    expect(entities).toContain('PY3915P')
    expect(entities).toContain('No stop times')
    expect(entities).toContain('2 of 2')
    wrapper.unmount()
  })

  it('shows why the backend withholds the feed', async () => {
    const { wrapper } = await mountPage(() =>
      json({ title: 'Service Unavailable', status: 503, detail: 'revision 7 is a draft, not the latest import' }, 503))
    const refused = wrapper.get('[data-testid="gtfs-rt-refused"]').text()
    expect(refused).toContain('withheld')
    expect(refused).toContain('revision 7 is a draft')
    expect(wrapper.find('[data-testid="gtfs-rt-entities"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
