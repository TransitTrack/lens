import { describe, expect, it } from 'vitest'
import type { StopPassage } from '~/api'
import {
  adherenceToCsv,
  buildRouteAdherence,
  classifyAdherence,
  NO_BLOCK,
  overallAdherence,
  summarizePassages,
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

describe('buildRouteAdherence', () => {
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
