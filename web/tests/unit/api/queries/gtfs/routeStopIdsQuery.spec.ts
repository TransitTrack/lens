import { afterEach, describe, expect, it, vi } from 'vitest'
import { routeStopIdsQuery } from '~/composables/api/queries/gtfs'
import { runQuery } from '../../../../helpers/colada'
import { page, stubFetch } from '../../../../helpers/stubFetch'

describe('routeStopIdsQuery', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('reads the stops of each route once and merges their ids', async () => {
    const { calls } = stubFetch(({ url }) =>
      page(new URL(url).pathname.includes('/routes/a/') ? [{ stopId: '1' }, { stopId: '2' }] : [{ stopId: '2' }, { stopId: '3' }]))
    const ids = await runQuery(routeStopIdsQuery({ feedCode: 'f', routeIds: ['b', 'a', 'b'] }))
    expect([...ids].sort()).toEqual(['1', '2', '3'])
    expect(calls.map(({ url }) => new URL(url).pathname)).toEqual(['/api/v1/feeds/f/routes/a/stops', '/api/v1/feeds/f/routes/b/stops'])
  })

  it('resolves [] without a request for no routes', async () => {
    const { calls } = stubFetch(() => page([]))
    expect(await runQuery(routeStopIdsQuery({ feedCode: 'f', routeIds: [] }))).toEqual([])
    expect(calls).toHaveLength(0)
  })
})
