import { mountSuspended } from '@nuxt/test-utils/runtime'
import { describe, expect, it } from 'vitest'
import AccuracyByHorizonChart from '~/components/charts/AccuracyByHorizonChart.vue'
import type { HorizonRow } from '~/utils/predictionAccuracy'

const rows: HorizonRow[] = [
  { horizonSec: 60, best: 'KALMAN', cells: { KALMAN: { meanAbsErrorSec: 20, meanErrorSec: 5, pairedSampleCount: 9 }, SCHEDULE_ADHERENCE: { meanAbsErrorSec: 30, meanErrorSec: 5, pairedSampleCount: 9 } } },
  { horizonSec: 300, best: null, cells: { KALMAN: { meanAbsErrorSec: 90, meanErrorSec: 5, pairedSampleCount: 9 } } },
]

describe('AccuracyByHorizonChart', () => {
  it('draws one line per algorithm through the horizons it has errors for', async () => {
    const wrapper = await mountSuspended(AccuracyByHorizonChart, {
      props: { rows, algorithms: ['KALMAN', 'SCHEDULE_ADHERENCE'], leadLabel: (s: number) => `≤ ${s / 60} min` },
    })

    expect(wrapper.findAll('path')).toHaveLength(2)
    expect(wrapper.findAll('circle')).toHaveLength(3)
    expect(wrapper.text()).toContain('≤ 5 min')
    expect(wrapper.text()).toContain('Schedule Adherence')
    expect(wrapper.find('circle title').text()).toBe('Kalman · ≤ 1 min: 20 s')
  })

  it('keeps labels at their CSS size with short axis labels that are not clipped', async () => {
    const wrapper = await mountSuspended(AccuracyByHorizonChart, {
      props: { rows, algorithms: ['KALMAN', 'SCHEDULE_ADHERENCE'], leadLabel: (s: number) => `≤ ${s / 60} min` },
    })

    const svg = wrapper.find('svg')
    // Drawn 1:1 in pixels, not stretched by the viewBox.
    expect(svg.attributes('width')).toBe(svg.attributes('viewBox')!.split(' ')[2])
    const labels = wrapper.findAll('text').map((t) => t.text())
    expect(labels).toContain('1 min')
    expect(labels).toContain('30 s')
    expect(labels.some((l) => l.includes('00 s'))).toBe(false)
    const lead = wrapper.findAll('text').filter((t) => t.text().startsWith('≤'))
    expect(lead.map((t) => t.attributes('text-anchor'))).toEqual(['start', 'end'])
  })
})
