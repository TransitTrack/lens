import { mountSuspended } from '@nuxt/test-utils/runtime'
import { describe, expect, it } from 'vitest'
import PassageTiming from '~/components/reports/PassageTiming.vue'
import type { PassageSource, StopPassage } from '~/api'

const source: PassageSource = {
  reportId: '1', matchId: '2', timestamp: '2026-12-10T07:05:00Z', localDate: '2026-12-10',
  latitude: 0, longitude: 0, snappedLatitude: 0, snappedLongitude: 0,
  stopPathIndex: 1, distanceAlongTripM: 100, deviationM: 2, revisionId: '3',
}
const base: StopPassage = {
  tripId: 'T1', routeId: 'R', serviceDate: '2026-12-10', stopId: 'S', stopPathIndex: 1,
  vehicleId: 'V', scheduledSec: 8 * 3600 + 10 * 60, observedSec: null, adherenceSec: null,
}

describe('PassageTiming', () => {
  it('renders both estimated bounds and both corresponding deviations', async () => {
    const passage: StopPassage = {
      ...base,
      estimatedArrival: { startSec: 29100, endSec: 29280, adherenceStartSec: -300, adherenceEndSec: -120, before: source, after: source },
    }
    const arrival = await mountSuspended(PassageTiming, { props: { passage, kind: 'arrival' } })
    const deviation = await mountSuspended(PassageTiming, { props: { passage, kind: 'adherence' } })
    expect(arrival.text()).toContain('08:05:00 – 08:08:00')
    expect(arrival.text()).toContain('Estimated interval')
    expect(deviation.text()).toContain('-05:00 – -02:00')
  })

  it('distinguishes an unobserved stop from a GPS confirmation', async () => {
    const absent = await mountSuspended(PassageTiming, { props: { passage: base, kind: 'arrival' } })
    const present = await mountSuspended(PassageTiming, { props: { passage: { ...base, observedSec: 29101 }, kind: 'arrival' } })
    expect(absent.text()).toContain('Not observed')
    expect(present.text()).toContain('08:05:01')
    expect(present.text()).toContain('GPS fix')
  })

  it('does not invent a deviation when no schedule exists', async () => {
    const passage: StopPassage = {
      ...base, scheduledSec: null,
      estimatedArrival: { startSec: 90000, endSec: 90120, before: source, after: source },
    }
    const arrival = await mountSuspended(PassageTiming, { props: { passage, kind: 'arrival' } })
    const deviation = await mountSuspended(PassageTiming, { props: { passage, kind: 'adherence' } })
    expect(arrival.text()).toContain('25:00:00 – 25:02:00')
    expect(deviation.text()).toContain('No schedule')
  })
})
