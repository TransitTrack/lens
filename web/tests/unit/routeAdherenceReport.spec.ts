import { describe, expect, it } from 'vitest'
import type { StopPassage } from '~/api'
import {
  adherenceToCsv,
  buildRouteAdherence,
  classifyAdherence,
  mergeStopSequences,
  NO_BLOCK,
  overallAdherence,
  summarizePassages,
  vehicleName,
} from '~/utils/routeAdherenceReport'

const th = { earlySec: 60, lateSec: 180 }

function passage(over: Partial<StopPassage>): StopPassage {
  return {
    tripId: 't1',
    routeId: 'r1',
    serviceDate: '2026-10-21',
    stopId: 's1',
    stopName: 'Stop One',
    stopPathIndex: 0,
    scheduledSec: 8 * 3600,
    observedSec: 8 * 3600,
    adherenceSec: 0,
    vehicleId: 'v1',
    direction: 0,
    ...over,
  } as StopPassage
}

describe('classifyAdherence', () => {
  it('treats the thresholds themselves as on time', () => {
    expect(classifyAdherence(180, th)).toBe('onTime')
    expect(classifyAdherence(-60, th)).toBe('onTime')
  })
  it('classifies beyond the thresholds', () => {
    expect(classifyAdherence(181, th)).toBe('late')
    expect(classifyAdherence(-61, th)).toBe('early')
  })
})

describe('mergeStopSequences', () => {
  it("puts a short-turn pattern's stops in the full pattern's order", () => {
    expect(mergeStopSequences([['A', 'B', 'C', 'D', 'E'], ['C', 'D', 'E']])).toEqual(['A', 'B', 'C', 'D', 'E'])
  })
  it('inserts a branch-only stop after its predecessor', () => {
    expect(mergeStopSequences([['A', 'B', 'D', 'E'], ['A', 'B', 'C', 'D']])).toEqual(['A', 'B', 'C', 'D', 'E'])
  })
  it('keeps a stop visited twice as two rows', () => {
    expect(mergeStopSequences([['A#0', 'B#0', 'A#1']])).toEqual(['A#0', 'B#0', 'A#1'])
    expect(mergeStopSequences([['A#0', 'B#0', 'A#1'], ['B#0', 'A#1']])).toEqual(['A#0', 'B#0', 'A#1'])
  })
  it('keeps the base order for a short-turn run that revisits the origin terminal', () => {
    expect(mergeStopSequences([['A#0', 'B#0', 'C#0', 'A#1'], ['C#0', 'A#0']])).toEqual(['A#0', 'B#0', 'C#0', 'A#1'])
  })
  it('never duplicates a token for contradictory orders', () => {
    expect(mergeStopSequences([['A#0', 'B#0', 'C#0'], ['C#0', 'A#0']])).toEqual(['A#0', 'B#0', 'C#0'])
  })
  it('is independent of input order', () => {
    const expected = ['A', 'B', 'C', 'D', 'E']
    expect(mergeStopSequences([['C', 'D', 'E'], ['A', 'B', 'C', 'D', 'E']])).toEqual(expected)
    expect(mergeStopSequences([['A', 'B', 'C', 'D', 'E'], ['C', 'D', 'E']])).toEqual(expected)
  })
  it('breaks length ties independently of input order', () => {
    const a = ['A', 'B', 'D']
    const b = ['A', 'C', 'D']
    expect(mergeStopSequences([a, b])).toEqual(mergeStopSequences([b, a]))
  })
})

describe('buildRouteAdherence', () => {
  it('orders stops across patterns by route, not by stopPathIndex', () => {
    const full = ['P', 'Q', 'R', 'S'].map((stopId, i) =>
      passage({ tripId: 'full', stopId, stopName: stopId, stopPathIndex: i }),
    )
    const short = ['R', 'S'].map((stopId, i) =>
      passage({ tripId: 'short', stopId, stopName: stopId, stopPathIndex: i }),
    )
    const result = buildRouteAdherence([...short, ...full], th)
    const stops = result[0]!.stops
    expect(stops.map((s) => s.stopId)).toEqual(['P', 'Q', 'R', 'S'])
    expect(stops.map((s) => s.order)).toEqual([0, 1, 2, 3])
    expect(stops[2]!.onTime.map((p) => p.tripId).sort()).toEqual(['full', 'short'])
    expect(stops[3]!.onTime.map((p) => p.tripId).sort()).toEqual(['full', 'short'])
  })

  it('orders by unobserved stops too and keeps a looped stop as two rows', () => {
    const result = buildRouteAdherence(
      [
        passage({ tripId: 'a', stopId: 'A', stopPathIndex: 0 }),
        passage({ tripId: 'a', stopId: 'B', stopPathIndex: 1, adherenceSec: null }),
        passage({ tripId: 'a', stopId: 'A', stopPathIndex: 2 }),
      ],
      th,
    )
    expect(result[0]!.stops.map((s) => s.key)).toEqual(['0:A#0', '0:A#1'])
    expect(result[0]!.stops.map((s) => s.order)).toEqual([0, 2])
  })

  it('buckets per direction and stop, ordered by stop index, skipping unobserved passages', () => {
    const result = buildRouteAdherence(
      [
        passage({ tripId: 'a', stopId: 's2', stopPathIndex: 1, adherenceSec: 400 }),
        passage({ tripId: 'a', adherenceSec: -120 }),
        passage({ tripId: 'b', adherenceSec: 10 }),
        passage({ tripId: 'c', adherenceSec: null }),
        passage({ tripId: 'd', direction: 1, adherenceSec: 0 }),
      ],
      th,
    )
    expect(result.map((d) => d.direction)).toEqual([0, 1])
    const [first, second] = result[0]!.stops
    expect(first!.stopId).toBe('s1')
    expect(first!.key).toBe('0:s1#0')
    expect([first!.order, second!.order]).toEqual([0, 1])
    expect(second!.key).toBe('0:s2#0')
    expect(first!.early.map((p) => p.tripId)).toEqual(['a'])
    expect(first!.onTime.map((p) => p.tripId)).toEqual(['b'])
    expect(second!.late).toHaveLength(1)
  })

  it('filters by scheduled time of day', () => {
    const result = buildRouteAdherence(
      [passage({ scheduledSec: 6 * 3600 }), passage({ tripId: 'x', scheduledSec: 10 * 3600 })],
      th,
      8 * 3600,
      12 * 3600,
    )
    expect(result[0]!.stops[0]!.onTime.map((p) => p.tripId)).toEqual(['x'])
  })
})

describe('adherenceToCsv', () => {
  it('escapes cells and starts with a BOM', () => {
    const dirs = buildRouteAdherence([passage({ stopName: 'A, "B"', adherenceSec: 500 })], th)
    const csv = adherenceToCsv(dirs, ['d', 'n', 'id', 'name', 'e', 'o', 'l'])
    expect(csv.startsWith(String.fromCharCode(0xfeff))).toBe(true)
    expect(csv).toContain('0,1,s1,"A, ""B""",0,0,1')
  })
})

describe('summarizePassages', () => {
  const data = [
    passage({ tripId: 'a', blockId: 'B1', adherenceSec: 0 }),
    passage({ tripId: 'a', blockId: 'B1', stopId: 's2', stopPathIndex: 1, adherenceSec: 400 }),
    passage({ tripId: 'b', blockId: 'B1', adherenceSec: -300 }),
    passage({ tripId: 'c', blockId: null, adherenceSec: 30 }),
    passage({ tripId: 'd', blockId: 'B1', adherenceSec: null }),
  ]

  it('summarizes per block with trip counts and on-time share', () => {
    const rows = summarizePassages(data, th, 'block')
    const b1 = rows.find((r) => r.key === 'B1')!
    expect(b1.tripCount).toBe(2)
    expect(b1.sampleCount).toBe(3)
    expect(b1.onTimePct).toBeCloseTo(33.33, 1)
    expect(b1.early).toBe(1)
    expect(b1.late).toBe(1)
    expect(rows.some((r) => r.key === NO_BLOCK)).toBe(true)
  })

  it('summarizes per trip execution, optionally within one block', () => {
    const rows = summarizePassages(data, th, 'trip', { blockId: 'B1' })
    expect(rows.map((r) => r.tripId)).toEqual(['a', 'b'])
    expect(rows[0]!.meanAdherenceSec).toBe(200)
  })
})

describe('overallAdherence', () => {
  it('totals observed passages and ignores unobserved ones', () => {
    const o = overallAdherence(
      [
        passage({ tripId: 'a', adherenceSec: 0 }),
        passage({ tripId: 'a', stopId: 's2', stopPathIndex: 1, adherenceSec: 600 }),
        passage({ tripId: 'b', adherenceSec: -200 }),
        passage({ tripId: 'c', adherenceSec: null }),
      ],
      th,
    )
    expect(o).toMatchObject({ sampleCount: 3, tripCount: 2, early: 1, onTime: 1, late: 1 })
    expect(o.onTimePct).toBeCloseTo(33.33, 1)
    expect(o.meanAdherenceSec).toBeCloseTo(133.33, 1)
  })
  it('is all zeros for no data', () => {
    expect(overallAdherence([], th).sampleCount).toBe(0)
  })
})

describe('vehicleName', () => {
  it('prefers the label', () => {
    expect(vehicleName({ vehicleId: '192', vehicleLabel: 'PY4652R(pks194)' })).toBe('PY4652R(pks194)')
  })
  it('falls back to the id for null, undefined and empty labels', () => {
    expect(vehicleName({ vehicleId: '192', vehicleLabel: null })).toBe('192')
    expect(vehicleName({ vehicleId: '192', vehicleLabel: undefined })).toBe('192')
    expect(vehicleName({ vehicleId: '192', vehicleLabel: '' })).toBe('192')
  })
})

describe('buildRouteAdherence vehicle labels', () => {
  it('refs carry the vehicle label', () => {
    const result = buildRouteAdherence(
      [
        passage({ vehicleId: '192', vehicleLabel: 'PY4652R(pks194)' }),
        passage({ tripId: 't2', vehicleId: '7' }),
      ],
      th,
    )
    const refs = result[0]!.stops[0]!.onTime
    expect(refs.find((r) => r.vehicleId === '192')?.vehicleLabel).toBe('PY4652R(pks194)')
    expect(refs.find((r) => r.vehicleId === '7')?.vehicleLabel).toBeNull()
  })
})
