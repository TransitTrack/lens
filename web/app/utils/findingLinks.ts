import type { ValidationFinding } from '~/api'

export type FindingLinkKind = 'route' | 'stop' | 'trip'

/** One explore page a validation finding points at. */
export interface FindingLink {
  kind: FindingLinkKind
  id: string
  /** `entity`: the finding's own subject; `related`: named in its details; `example`: one sample trip. */
  role: 'entity' | 'related' | 'example'
}

/** Routes named in one finding's details are capped, so a stop served by many lines stays one row. */
const MAX_RELATED_ROUTES = 6

function list(value: unknown): string[] {
  if (typeof value !== 'string') return []
  return value
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)
}

/**
 * The explore pages (route, stop, trip) a finding can be opened on: its own entity first, then the
 * routes and stops its details name, then one example trip. Entities without a page of their own
 * (feed, file, service, shape) contribute only what their details name.
 */
export function findingLinks(finding: ValidationFinding): FindingLink[] {
  const details: Record<string, unknown> =
    typeof finding.details === 'object' && finding.details !== null && !Array.isArray(finding.details)
      ? (finding.details as Record<string, unknown>)
      : {}
  const links: FindingLink[] = []
  const seen = new Set<string>()
  const add = (kind: FindingLinkKind, id: string | null | undefined, role: FindingLink['role']) => {
    if (!id || seen.has(`${kind}:${id}`)) return
    seen.add(`${kind}:${id}`)
    links.push({ kind, id, role })
  }

  const entityId = finding.entityId ?? null
  switch (finding.entityType) {
    case 'Route':
      // Segment-level route findings carry a composite id (`R_1:0:409→410`); the route is in details.
      add('route', list(details.route_id)[0] ?? entityId?.split(':')[0], 'entity')
      break
    case 'Stop':
      add('stop', entityId, 'entity')
      break
    case 'Trip':
      add('trip', entityId, 'entity')
      break
  }

  const routes = [
    ...list(details.route_id),
    ...list(details.route_0_route_id),
    ...list(details.routes),
  ]
  for (const id of routes.slice(0, MAX_RELATED_ROUTES)) add('route', id, 'related')
  for (const key of ['stop_a', 'stop_b', 'nearby_stop_id']) add('stop', list(details[key])[0], 'related')

  if (finding.entityType !== 'Trip') {
    const example = [
      details.example_trip_id,
      details.route_0_example_trip_id,
      details.example_0_trip_id,
      details.trips,
    ]
      .flatMap(list)
      .at(0)
    add('trip', example, 'example')
  }
  return links
}
