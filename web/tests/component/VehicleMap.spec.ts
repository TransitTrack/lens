import { describe, expect, it, beforeAll, afterAll, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { server } from '../../mocks/server'
import VehicleMap from '../../app/components/vehicles/VehicleMap.vue'
import { fixtures } from '../../mocks/handlers'
import { withFeedContext } from '../helpers/feedContext'

// @indoorequal/vue-maplibre-gl is aliased to tests/mocks/vue-maplibre-gl.ts:
// MglSymbolLayer renders a `.mgl-symbol-feature-stub` probe per GeoJSON feature
// and re-emits `click` with the clicked feature, the shape VehicleMap.vue's
// vehicle icon layer expects.

beforeAll(() => server.listen())
afterEach(() => server.resetHandlers())
afterAll(() => server.close())

/** The clickable pills; the heading arrows are a symbol layer of their own. */
const PILL = '[data-layer-id="vehicles-icons"] .mgl-symbol-feature-stub'

describe('VehicleMap', () => {
  it('renders one icon per vehicle', async () => {
    const wrapper = await mountSuspended(VehicleMap, { props: { vehicles: fixtures.vehicles }, ...withFeedContext() })
    expect(wrapper.findAll(PILL)).toHaveLength(fixtures.vehicles.length)
  })

  it('draws each vehicle as a pill with its route number, and its own number when zoomed in', async () => {
    const route = { routeShortName: '30b', routeColor: '#A2238E', routeTextColor: '#FFFFFF' }
    const [first, second] = fixtures.vehicles
    const vehicles = [{ ...first!, trip: { tripId: 'T', routeId: 'R', tripHeadsign: null, route } }, second!]
    const wrapper = await mountSuspended(VehicleMap, { props: { vehicles: vehicles as never }, ...withFeedContext() })
    const pills = wrapper.findAllComponents({ name: 'MglSymbolLayer' }).find((c) => c.props('layerId') === 'vehicles-icons')!
    expect(pills.props('layout')['icon-image']).toEqual(['get', 'pill'])
    expect(JSON.stringify(pills.props('layout')['text-field'])).toContain('"number"')
    const source = wrapper.findAllComponents({ name: 'MglGeoJsonSource' }).find((c) => c.props('sourceId') === 'vehicles')!
    const features: GeoJSON.Feature[] = source.props('data').features
    expect(features.map((f) => f.properties!.number)).toEqual(['101', '102'])
    expect(features.map((f) => f.properties!.pill.split('|')[1])).toEqual(['30b', '?'])
  })

  it('shows only the focused route\'s vehicles and offers a way back to all routes', async () => {
    const [first, second] = fixtures.vehicles
    const trip = (routeId: string, routeShortName: string) =>
      ({ tripId: routeId, routeId, tripHeadsign: null, route: { routeShortName, routeColor: '#A2238E', routeTextColor: null } })
    const vehicles = [{ ...first!, trip: trip('R1', '36') }, { ...second!, trip: trip('R2', '41') }]
    const wrapper = await mountSuspended(VehicleMap, { props: { vehicles: vehicles as never }, ...withFeedContext() })
    expect(wrapper.find('[data-testid="route-focus"]').exists()).toBe(false)

    await wrapper.setProps({ focusedRouteIds: ['R1'] })
    expect(wrapper.findAll(PILL)).toHaveLength(1)
    const chip = wrapper.get('[data-testid="route-focus"]')
    expect(chip.text()).toContain('36')
    await chip.get('button').trigger('click')
    expect(wrapper.emitted('clearFocus')).toHaveLength(1)
  })

  it('opens the in-place detail card for the clicked vehicle', async () => {
    const wrapper = await mountSuspended(VehicleMap, { props: { vehicles: fixtures.vehicles }, ...withFeedContext() })
    expect(wrapper.find('[data-testid="vehicle-card"]').exists()).toBe(false)
    await wrapper.get(PILL).trigger('click')
    expect(wrapper.get('[data-testid="vehicle-card"]').text()).toContain(fixtures.vehicles[0]!.label)
  })

  it('closes the card from its close button and collapses it to a bar', async () => {
    const wrapper = await mountSuspended(VehicleMap, { props: { vehicles: fixtures.vehicles }, ...withFeedContext() })
    await wrapper.get(PILL).trigger('click')
    const card = () => wrapper.get('[data-testid="vehicle-card"]')
    await card().get('button[aria-expanded="true"]').trigger('click')
    expect(card().get('button[aria-expanded="false"]').exists()).toBe(true)
    await card().findAll('button').at(1)!.trigger('click')
    expect(wrapper.find('[data-testid="vehicle-card"]').exists()).toBe(false)
  })

  it('shows the popup vehicle\'s detail, read by the page, in its card', async () => {
    const vehicle = fixtures.vehicles[0]!
    const detail = {
      vehicle: { ...vehicle, currentStop: { stopId: 'S1', stopName: 'Main Square', stopLat: null, stopLon: null }, trip: null, block: null, pattern: null },
      vehiclePredictions: [],
    }
    const wrapper = await mountSuspended(VehicleMap, {
      props: { vehicles: fixtures.vehicles, cardDetail: detail as never },
      ...withFeedContext(),
    })
    await wrapper.get(PILL).trigger('click')
    expect(wrapper.get('[data-testid="vehicle-card"]').text()).toContain('Main Square')
  })
})
