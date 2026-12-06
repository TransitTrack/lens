import { afterEach, describe, expect, it, vi } from 'vitest'
import { avlReportCoverageQuery } from '~/composables/api/queries/avl'
import { runQuery } from '../../../../helpers/colada'
import { stubFetch } from '../../../../helpers/stubFetch'

const body = { timeZone: 'Europe/Bucharest', days: [], routes: [], trips: [] }

describe('avlReportCoverageQuery', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('requests the coverage endpoint with the range and optional route', async () => {
    const { calls } = stubFetch(() => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } }))
    const options = avlReportCoverageQuery({ feedCode: 'a', startDate: '2026-12-01', endDate: '2026-12-06', routeId: 'r1' })
    expect(await runQuery(options)).toEqual(body)
    const url = new URL(calls[0]!.url)
    expect(url.pathname).toBe('/api/v1/feeds/a/avl/reports/coverage')
    expect(url.searchParams.get('startDate')).toBe('2026-12-01')
    expect(url.searchParams.get('endDate')).toBe('2026-12-06')
    expect(url.searchParams.get('routeId')).toBe('r1')
  })

  it('omits routeId when not given', async () => {
    const { calls } = stubFetch(() => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } }))
    await runQuery(avlReportCoverageQuery({ feedCode: 'a', startDate: '2026-12-01', endDate: '2026-12-06' }))
    expect(new URL(calls[0]!.url).searchParams.has('routeId')).toBe(false)
  })
})
