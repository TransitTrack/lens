import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { computed, h, ref } from 'vue'
import { UApp } from '#components'
import RouteAdherencePage from '../../app/pages/[feedCode]/reports/adherence-route.vue'
import { withFeedContext } from '../helpers/feedContext'
import { json, page, stubFetch } from '../helpers/stubFetch'

const DATE = '2026-12-09'
const BLOCK = 'inferred:S:3471'

async function settle() {
  for (let i = 0; i < 8; i++) await vi.advanceTimersByTimeAsync(0)
}

function passage(stopPathIndex: number, blockId: string | null) {
  return {
    tripId: 't1', routeId: '103', blockId, serviceDate: DATE, stopId: `s${stopPathIndex}`, stopName: `Stop ${stopPathIndex}`,
    stopPathIndex, scheduledSec: 36_000 + stopPathIndex * 300, observedSec: 36_060 + stopPathIndex * 300, adherenceSec: 60,
    vehicleId: 'v1', vehicleLabel: null, direction: 0,
  }
}

describe('route adherence page', () => {
  beforeEach(() => {
    useCookie('tt-demo-authenticated').value = 'true'
    vi.useFakeTimers({ shouldAdvanceTime: true })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  async function mountReport(blockId: string | null) {
    stubFetch(({ url }) => {
      const { pathname } = new URL(url)
      if (pathname.endsWith('/routes/103/adherence')) return page([passage(0, blockId), passage(1, blockId)])
      if (pathname.endsWith('/routes')) return page([{ routeId: '103', routeShortName: '103', routeLongName: 'Zbąszyń - Jabłonka Stara', routeType: 3 }])
      // Unknown coverage never blocks a report.
      if (pathname.endsWith('/coverage')) return json({}, 500)
      return page([])
    })
    const wrapper = await mountSuspended(
      { render: () => h(UApp, null, () => h(RouteAdherencePage)) },
      {
        route: `/a/reports/adherence-route?routeId=103&startDate=${DATE}&endDate=${DATE}`,
        ...withFeedContext({ selectedFeedCode: ref('a'), selectedAvlFeedCode: computed(() => 'avl-a') }),
      },
    )
    await settle()
    return wrapper
  }

  async function openTab(wrapper: Awaited<ReturnType<typeof mountReport>>, label: string) {
    const tab = wrapper.findAll('button').find((b) => b.text() === label)
    expect(tab, `tab "${label}"`).toBeDefined()
    // Reka's tab triggers activate on a primary-button mousedown, not on click.
    await tab!.trigger('mousedown', { button: 0 })
    await settle()
  }

  /** Path and query of a link, decoded, so the assertion doesn't depend on which characters the router escapes. */
  function target(href: string | undefined) {
    const url = new URL(href ?? '', 'http://x')
    return { path: url.pathname, query: Object.fromEntries(url.searchParams) }
  }
  const blockReport = { path: '/a/reports/adherence-block', query: { blockId: BLOCK, startDate: DATE, endDate: DATE } }

  it('links a block in the blocks tab to that block’s report for the same dates', async () => {
    const wrapper = await mountReport(BLOCK)
    await openTab(wrapper, 'Blocks')

    const link = wrapper.find('[data-testid="blocks-summary"] a')
    expect(link.exists()).toBe(true)
    expect(link.text()).toBe(BLOCK)
    expect(target(link.attributes('href'))).toEqual(blockReport)
    wrapper.unmount()
  })

  it('links the block column of the trips tab to that block’s report', async () => {
    const wrapper = await mountReport(BLOCK)
    await openTab(wrapper, 'Trips')

    const link = wrapper.findAll('[data-testid="trips-summary"] a').find((a) => a.text() === BLOCK)
    expect(link).toBeDefined()
    expect(target(link!.attributes('href'))).toEqual(blockReport)
    wrapper.unmount()
  })
})
