import { describe, expect, it } from 'vitest'
import { focusedRoutes } from '../../app/utils/routeFocus'

const onRoute = (routeId: string) => ({ trip: { routeId } })

describe('focusedRoutes', () => {
  it('follows the selected vehicle\'s route before a picked line or the route filter', () => {
    expect(focusedRoutes({ vehicle: onRoute('A'), pickedRouteId: 'B', filterRouteIds: ['C'] })).toEqual(['A'])
  })

  it('uses the picked line, then the route filter', () => {
    expect(focusedRoutes({ vehicle: null, pickedRouteId: 'B', filterRouteIds: ['C'] })).toEqual(['B'])
    expect(focusedRoutes({ vehicle: null, pickedRouteId: null, filterRouteIds: ['C', 'D'] })).toEqual(['C', 'D'])
  })

  it('focuses nothing for a vehicle without a route or with nothing chosen', () => {
    expect(focusedRoutes({ vehicle: { trip: null }, pickedRouteId: null, filterRouteIds: [] })).toEqual([])
    expect(focusedRoutes({ vehicle: null, pickedRouteId: null, filterRouteIds: [] })).toEqual([])
  })
})
