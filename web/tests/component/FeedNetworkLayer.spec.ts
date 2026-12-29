import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import FeedNetworkLayer from '../../app/components/map/FeedNetworkLayer.vue'

const lines: GeoJSON.FeatureCollection = {
  type: 'FeatureCollection',
  features: [
    { type: 'Feature', properties: { shortName: '1' }, geometry: { type: 'LineString', coordinates: [[27.5, 47.1], [27.6, 47.2]] } },
  ],
}
const stops: GeoJSON.FeatureCollection = {
  type: 'FeatureCollection',
  features: [
    { type: 'Feature', properties: { name: 'A' }, geometry: { type: 'Point', coordinates: [27.5, 47.1] } },
    { type: 'Feature', properties: { name: 'B' }, geometry: { type: 'Point', coordinates: [27.6, 47.2] } },
  ],
}

type Wrapper = Awaited<ReturnType<typeof mountSuspended>>
const lineLayer = (wrapper: Wrapper, id: string) =>
  wrapper.findAllComponents({ name: 'MglLineLayer' }).find((c) => c.props('layerId') === id)!

describe('FeedNetworkLayer', () => {
  it('draws the published route colours over a wider casing by default', async () => {
    const wrapper = await mountSuspended(FeedNetworkLayer, { props: { lines, stops } })
    const line = lineLayer(wrapper, 'feed-network-routes-line').props('paint')
    const casing = lineLayer(wrapper, 'feed-network-routes-casing').props('paint')
    expect(line['line-color'][1]).toMatch(/^color(Light|Dark)$/)
    expect(casing['line-width']).toBeGreaterThan(line['line-width'])
  })

  it('colours the lines by vehicle type when asked', async () => {
    const wrapper = await mountSuspended(FeedNetworkLayer, { props: { lines, stops, routeColorMode: 'type' } })
    expect(lineLayer(wrapper, 'feed-network-routes-line').props('paint')['line-color'][1]).toMatch(/^typeColor(Light|Dark)$/)
  })

  it('keeps only the focused route, thicker, and dims the stops it does not serve', async () => {
    const wrapper = await mountSuspended(FeedNetworkLayer, { props: { lines, stops } })
    const before = lineLayer(wrapper, 'feed-network-routes-line')
    const width = before.props('paint')['line-width']
    expect(before.props('filter')).toBeUndefined()

    await wrapper.setProps({ focusedRouteIds: ['R1'], focusedStopIds: ['A'] })
    const line = lineLayer(wrapper, 'feed-network-routes-line')
    expect(line.props('paint')['line-width']).toBeGreaterThan(width)
    expect(line.props('filter')).toEqual(['in', ['get', 'routeId'], ['literal', ['R1']]])
    const paint = wrapper.findComponent({ name: 'MglCircleLayer' }).props('paint')
    expect(JSON.stringify(paint['circle-opacity'])).toContain('["literal",["A"]]')
  })

  it('draws every stop as its own dot, without clusters', async () => {
    const wrapper = await mountSuspended(FeedNetworkLayer, { props: { lines, stops } })
    const layers = wrapper.findAllComponents({ name: 'MglCircleLayer' })
    expect(layers.map((c) => c.props('layerId'))).toEqual(['feed-network-stops-circles'])
    expect(wrapper.get('[data-source-id="feed-network-stops"]').attributes('cluster')).toBeUndefined()
  })
})
