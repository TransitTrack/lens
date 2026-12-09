import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import VehicleTrackMap from '../../app/components/map/VehicleTrackMap.vue'
import type { VehicleTrackPoint } from '../../app/api'

// @indoorequal/vue-maplibre-gl is aliased to tests/mocks/vue-maplibre-gl.ts: MglCircleLayer renders a
// `.mgl-circle-feature-stub` per feature and re-emits mousemove / click with it.

const points: VehicleTrackPoint[] = [
  { ts: '2026-12-09T08:00:00Z', lat: 52.4, lon: 16.9, speedMps: 10, matchStatus: 'MATCHED' },
  { ts: '2026-12-09T08:00:30Z', lat: 52.41, lon: 16.91, speedMps: null, matchStatus: 'UNMATCHED' },
  { ts: '2026-12-09T08:01:00Z', lat: 52.42, lon: 16.92, speedMps: 5, matchStatus: 'PENDING' },
]

const fixCards = (wrapper: Awaited<ReturnType<typeof mountSuspended>>) =>
  wrapper.find('[data-testid="vehicle-track-fix"]')
/** The base fix layer: one probe per point, in order. */
const fixes = (wrapper: Awaited<ReturnType<typeof mountSuspended>>) =>
  wrapper.findAll('[data-layer-id="vehicle-track-points"] .mgl-circle-feature-stub')

describe('VehicleTrackMap', () => {
  it('draws one fix per point with a legend, and no fix card until one is shown', async () => {
    const wrapper = await mountSuspended(VehicleTrackMap, { props: { points, timeZone: 'UTC' } })
    expect(fixes(wrapper)).toHaveLength(3)
    expect(wrapper.text()).toContain('First report')
    expect(wrapper.text()).toContain('Matched to a trip')
    expect(fixCards(wrapper).exists()).toBe(false)
  })

  it('describes the focused fix: time in the agency zone, match status and speed', async () => {
    const wrapper = await mountSuspended(VehicleTrackMap, {
      props: { points, timeZone: 'Europe/Warsaw', focusIndex: 0 },
    })
    const card = fixCards(wrapper).text()
    expect(card).toContain('09:00:00')
    expect(card).toContain('Matched to a trip')
    expect(card).toContain('36')
  })

  it('describes the hovered fix and reports a clicked one', async () => {
    const wrapper = await mountSuspended(VehicleTrackMap, { props: { points, timeZone: 'UTC' } })
    await fixes(wrapper)[1]!.trigger('mousemove')
    expect(fixCards(wrapper).text()).toContain('Not matched')

    await fixes(wrapper)[1]!.trigger('mouseleave')
    expect(fixCards(wrapper).exists()).toBe(false)

    await fixes(wrapper)[2]!.trigger('click')
    expect(wrapper.emitted('select')).toEqual([[2]])
  })
})
