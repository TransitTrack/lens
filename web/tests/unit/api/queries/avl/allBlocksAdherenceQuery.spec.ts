import { afterEach, describe, expect, it, vi } from 'vitest'
import { allBlocksAdherenceQuery, allTripsAdherenceQuery } from '~/composables/api/queries/avl'
import { runQuery } from '../../../../helpers/colada'
import { page, stubFetch } from '../../../../helpers/stubFetch'

const params = { feedCode: 'a', routeId: 'r1', startDate: '2026-01-01', endDate: '2026-01-31' }

describe('allBlocksAdherenceQuery', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('requests /feeds/a/avl/reports/block-adherence and returns the result', async () => {
    const { calls } = stubFetch(() => page([{ blockId: 'B1' }]))
    const options = allBlocksAdherenceQuery(params)
    expect(await runQuery(options)).toEqual([{ blockId: 'B1' }])
    const url = new URL(calls[0]!.url)
    expect(url.pathname).toBe('/api/v1/feeds/a/avl/reports/block-adherence')
    expect(url.searchParams.get('startDate')).toBe('2026-01-01')
    expect(url.searchParams.get('endDate')).toBe('2026-01-31')
    expect(url.searchParams.get('routeId')).toBe('r1')
    expect(options.key).toEqual(['avl', 'a', 'all-blocks-adherence', { routeId: 'r1', startDate: '2026-01-01', endDate: '2026-01-31' }])
  })
})

describe('allTripsAdherenceQuery blockId', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('sends blockId to scope the trips to one block', async () => {
    const { calls } = stubFetch(() => page([]))
    await runQuery(allTripsAdherenceQuery({ feedCode: 'a', blockId: 'B1', startDate: '2026-01-01', endDate: '2026-01-02' }))
    expect(new URL(calls[0]!.url).searchParams.get('blockId')).toBe('B1')
  })
})
