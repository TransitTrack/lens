import { describe, expect, it } from 'vitest'
import type { ValidationFinding } from '../../app/api'
import { findingLinks } from '../../app/utils/findingLinks'

function finding(over: Partial<ValidationFinding>): ValidationFinding {
  return {
    ruleId: 'X_001',
    title: 'Title',
    severity: 'MEDIUM',
    ruleClass: 'QUALITY',
    entityType: 'Feed',
    message: 'message',
    ...over,
  } as ValidationFinding
}

describe('findingLinks', () => {
  it('links a route finding to its route', () => {
    expect(findingLinks(finding({ entityType: 'Route', entityId: 'R_AB_13' }))).toEqual([
      { kind: 'route', id: 'R_AB_13', role: 'entity' },
    ])
  })

  it('takes the route of a segment finding from details, not the composite id', () => {
    const links = findingLinks(
      finding({
        entityType: 'Route',
        entityId: 'R_AB_E4:0:409→410',
        details: { route_id: 'R_AB_E4', stop_a: '409', stop_b: '410', trips: 'E4.3_A,E4.3_B' },
      }),
    )
    expect(links).toEqual([
      { kind: 'route', id: 'R_AB_E4', role: 'entity' },
      { kind: 'stop', id: '409', role: 'related' },
      { kind: 'stop', id: '410', role: 'related' },
      { kind: 'trip', id: 'E4.3_A', role: 'example' },
    ])
  })

  it('falls back to the id before the first colon when details name no route', () => {
    expect(findingLinks(finding({ entityType: 'Route', entityId: 'R_1:0:1→2' }))[0]).toEqual({
      kind: 'route',
      id: 'R_1',
      role: 'entity',
    })
  })

  it('links a stop finding to the stop, its routes (capped) and the nearby stop', () => {
    const links = findingLinks(
      finding({
        entityType: 'Stop',
        entityId: '126',
        details: { routes: 'R1,R2,R3,R4,R5,R6,R7', nearby_stop_id: '210' },
      }),
    )
    expect(links[0]).toEqual({ kind: 'stop', id: '126', role: 'entity' })
    expect(links.filter((l) => l.kind === 'route').map((l) => l.id)).toEqual(['R1', 'R2', 'R3', 'R4', 'R5', 'R6'])
    expect(links.at(-1)).toEqual({ kind: 'stop', id: '210', role: 'related' })
  })

  it('links a trip finding to the trip without adding an example trip', () => {
    expect(
      findingLinks(finding({ entityType: 'Trip', entityId: 'T1', details: { example_0_trip_id: 'T2' } })),
    ).toEqual([{ kind: 'trip', id: 'T1', role: 'entity' }])
  })

  it('gives a service finding its route and an example trip', () => {
    expect(
      findingLinks(
        finding({
          entityType: 'Service',
          entityId: 'S_1',
          details: { route_0_route_id: 'R_AB_13', example_trip_id: '13.1_T' },
        }),
      ),
    ).toEqual([
      { kind: 'route', id: 'R_AB_13', role: 'related' },
      { kind: 'trip', id: '13.1_T', role: 'example' },
    ])
  })

  it('returns nothing for feed and file findings without details', () => {
    expect(findingLinks(finding({ entityType: 'Feed' }))).toEqual([])
    expect(findingLinks(finding({ entityType: 'File', entityId: 'routes.txt', details: 'not an object' }))).toEqual([])
  })
})
