/**
 * The routes the fleet map narrows down to; empty = all of them. A selected vehicle brings up its own
 * route (following it onto its next trip), then comes the line picked on the map, then the route filter.
 */
export function focusedRoutes(choice: {
  vehicle: { trip: { routeId: string } | null } | null | undefined
  pickedRouteId: string | null
  filterRouteIds: string[]
}): string[] {
  const routeId = choice.vehicle?.trip?.routeId ?? choice.pickedRouteId
  return routeId ? [routeId] : choice.filterRouteIds
}
