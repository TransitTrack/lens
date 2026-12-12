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
})
