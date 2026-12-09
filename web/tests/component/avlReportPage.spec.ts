import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { computed, h, ref } from 'vue'
import { UApp } from '#components'
import AvlReportPage from '../../app/pages/[feedCode]/reports/avl.vue'
import { withFeedContext } from '../helpers/feedContext'
import { json, stubFetch } from '../helpers/stubFetch'

async function settle() {
  for (let i = 0; i < 8; i++) await vi.advanceTimersByTimeAsync(0)
}

describe('vehicle history report', () => {
  beforeEach(() => {
    useCookie('tt-demo-authenticated').value = 'true'
    vi.useFakeTimers({ shouldAdvanceTime: true })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  async function mountAt(route: string) {
    const { calls } = stubFetch(({ url }) => {
      const { pathname } = new URL(url)
      if (pathname.endsWith('/report-catalog')) return json({ timeZone: 'Europe/Warsaw', vehicleIds: ['110', '111'] })
      if (pathname.endsWith('/report-page')) return json({ items: [], totalCount: 0, page: 1, pageSize: 100 })
      if (pathname.endsWith('/track')) return json({ points: [], truncated: false })
      return json([])
    })
    const wrapper = await mountSuspended(
      { render: () => h(UApp, null, () => h(AvlReportPage)) },
      { route, ...withFeedContext({ selectedFeedCode: ref('pks'), selectedAvlFeedCode: computed(() => 'pks') }) },
    )
    await settle()
    const reportCalls = () => calls.map((c) => new URL(c.url)).filter((u) => u.pathname.endsWith('/report-page'))
    return { wrapper, reportCalls }
  }

  it('runs the report for a linked vehicle and window, and keeps it in the URL', async () => {
    const { wrapper, reportCalls } = await mountAt('/pks/reports/avl?vehicle=110&date=2026-12-08&from=06:00&to=09:30')
    const [request] = reportCalls()
    expect(request?.pathname).toBe('/api/v1/feeds/pks/avl/vehicles/110/report-page')
    expect(request?.searchParams.get('date')).toBe('2026-12-08')
    expect(request?.searchParams.get('startTime')).toBe('06:00')
    expect(request?.searchParams.get('endTime')).toBe('09:30')
    expect(useRoute().query).toMatchObject({ vehicle: '110', date: '2026-12-08', from: '06:00', to: '09:30' })
    wrapper.unmount()
  })

  it("defaults a linked vehicle to today's full day in the feed's time zone", async () => {
    const { wrapper, reportCalls } = await mountAt('/pks/reports/avl?vehicle=111')
    const [request] = reportCalls()
    expect(request?.pathname).toContain('/vehicles/111/report-page')
    expect(request?.searchParams.get('date')).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    expect(request?.searchParams.get('startTime')).toBe('00:00')
    expect(request?.searchParams.get('endTime')).toBe('23:59')
    wrapper.unmount()
  })

  it('waits for a vehicle to be picked without a link', async () => {
    const { wrapper, reportCalls } = await mountAt('/pks/reports/avl')
    expect(reportCalls()).toHaveLength(0)
    wrapper.unmount()
  })
})
