import type { StopPassage } from '~/api'

export type AdherenceClass = 'early' | 'onTime' | 'late'

export interface AdherenceThresholds {
  /** Seconds a vehicle may be ahead of schedule and still count as on time (>= 0). */
  earlySec: number
  /** Seconds a vehicle may be behind schedule and still count as on time (>= 0). */
  lateSec: number
}

export const DEFAULT_THRESHOLDS: AdherenceThresholds = { earlySec: 60, lateSec: 180 }

export function classifyAdherence(adherenceSec: number, th: AdherenceThresholds): AdherenceClass {
  if (adherenceSec > th.lateSec) return 'late'
  if (adherenceSec < -th.earlySec) return 'early'
  return 'onTime'
}

export interface StopPassageRef {
  tripId: string
  serviceDate: string
  scheduledSec: number | null
  adherenceSec: number
  vehicleId: string
}

export interface StopAdherenceRow {
  direction: number
  stopPathIndex: number
  stopId: string
  stopName: string
  early: StopPassageRef[]
  onTime: StopPassageRef[]
  late: StopPassageRef[]
}

export interface PassageScope {
  fromSec?: number
  toSec?: number
  /** Restrict to one block; `NO_BLOCK` selects passages that carry no block id. */
  blockId?: string | null
}

/** Sentinel group key for passages without a `blockId`. */
export const NO_BLOCK = '__none__'

export interface AdherenceSummaryRow {
  /** blockId (or NO_BLOCK) for block rows; `tripId|serviceDate` for trip rows. */
  key: string
  blockId: string | null
  tripId: string | null
  serviceDate: string | null
  tripCount: number
  sampleCount: number
  meanAdherenceSec: number
  onTimePct: number
  early: number
  late: number
}

export function filterPassages(passages: readonly StopPassage[], scope: PassageScope = {}): StopPassage[] {
  const from = scope.fromSec ?? 0
  const to = scope.toSec ?? Number.POSITIVE_INFINITY
  return passages.filter((p) => {
    if (p.adherenceSec == null) return false
    if (p.scheduledSec != null && (p.scheduledSec < from || p.scheduledSec > to)) return false
    if (scope.blockId != null && (p.blockId ?? NO_BLOCK) !== scope.blockId) return false
    return true
  })
}

/** Aggregates observed passages per block or per trip execution, for the drill-down tables. */
export function summarizePassages(
  passages: readonly StopPassage[],
  th: AdherenceThresholds,
  by: 'block' | 'trip',
  scope: PassageScope = {},
): AdherenceSummaryRow[] {
  const groups = new Map<string, { row: AdherenceSummaryRow; sum: number; trips: Set<string>; onTime: number }>()
  for (const p of filterPassages(passages, scope)) {
    const key = by === 'block' ? (p.blockId ?? NO_BLOCK) : `${p.tripId}|${p.serviceDate}`
    let g = groups.get(key)
    if (!g) {
      g = {
        row: {
          key,
          blockId: p.blockId ?? null,
          tripId: by === 'trip' ? p.tripId : null,
          serviceDate: by === 'trip' ? p.serviceDate : null,
          tripCount: 0,
          sampleCount: 0,
          meanAdherenceSec: 0,
          onTimePct: 0,
          early: 0,
          late: 0,
        },
        sum: 0,
        trips: new Set(),
        onTime: 0,
      }
      groups.set(key, g)
    }
    const cls = classifyAdherence(p.adherenceSec!, th)
    g.sum += p.adherenceSec!
    g.row.sampleCount++
    g.trips.add(`${p.tripId}|${p.serviceDate}`)
    if (cls === 'onTime') g.onTime++
    else if (cls === 'early') g.row.early++
    else g.row.late++
  }
  return [...groups.values()]
    .map(({ row, sum, trips, onTime }) => ({
      ...row,
      tripCount: trips.size,
      meanAdherenceSec: sum / row.sampleCount,
      onTimePct: (onTime / row.sampleCount) * 100,
    }))
    .sort((a, b) => a.key.localeCompare(b.key, undefined, { numeric: true }))
}

export interface OverallAdherence {
  sampleCount: number
  tripCount: number
  meanAdherenceSec: number
  onTimePct: number
  early: number
  onTime: number
  late: number
}

/** Totals over every observed passage in scope, for the report's headline figures. */
export function overallAdherence(
  passages: readonly StopPassage[],
  th: AdherenceThresholds,
  scope: PassageScope = {},
): OverallAdherence {
  const trips = new Set<string>()
  const out: OverallAdherence = { sampleCount: 0, tripCount: 0, meanAdherenceSec: 0, onTimePct: 0, early: 0, onTime: 0, late: 0 }
  let sum = 0
  for (const p of filterPassages(passages, scope)) {
    out.sampleCount++
    sum += p.adherenceSec!
    trips.add(`${p.tripId}|${p.serviceDate}`)
    out[classifyAdherence(p.adherenceSec!, th)]++
  }
  out.tripCount = trips.size
  if (out.sampleCount > 0) {
    out.meanAdherenceSec = sum / out.sampleCount
    out.onTimePct = (out.onTime / out.sampleCount) * 100
  }
  return out
}

export interface DirectionAdherence {
  direction: number
  stops: StopAdherenceRow[]
}

/**
 * Groups observed passages into per-direction, per-stop early / on-time / late buckets.
 * Passages that were never observed (`adherenceSec == null`) are skipped: they say nothing
 * about adherence. Passages outside `[fromSec, toSec]` of scheduled time are skipped too.
 */
export function buildRouteAdherence(
  passages: readonly StopPassage[],
  th: AdherenceThresholds,
  fromSec = 0,
  toSec = Number.POSITIVE_INFINITY,
): DirectionAdherence[] {
  const byKey = new Map<string, StopAdherenceRow>()
  for (const p of passages) {
    if (p.adherenceSec == null) continue
    if (p.scheduledSec != null && (p.scheduledSec < fromSec || p.scheduledSec > toSec)) continue
    const direction = p.direction ?? 0
    const key = `${direction}:${p.stopPathIndex}:${p.stopId}`
    let row = byKey.get(key)
    if (!row) {
      row = {
        direction,
        stopPathIndex: p.stopPathIndex,
        stopId: p.stopId,
        stopName: p.stopName ?? p.stopId,
        early: [],
        onTime: [],
        late: [],
      }
      byKey.set(key, row)
    }
    const ref: StopPassageRef = {
      tripId: p.tripId,
      serviceDate: p.serviceDate,
      scheduledSec: p.scheduledSec ?? null,
      adherenceSec: p.adherenceSec,
      vehicleId: p.vehicleId,
    }
    row[classifyAdherence(p.adherenceSec, th)].push(ref)
  }
  const byDirection = new Map<number, StopAdherenceRow[]>()
  for (const row of byKey.values()) {
    const list = byDirection.get(row.direction) ?? []
    list.push(row)
    byDirection.set(row.direction, list)
  }
  return [...byDirection.entries()]
    .sort(([a], [b]) => a - b)
    .map(([direction, stops]) => ({
      direction,
      stops: stops.sort((a, b) => a.stopPathIndex - b.stopPathIndex),
    }))
}

const BOM = String.fromCharCode(0xfeff)

function csvCell(value: string | number): string {
  const s = String(value)
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
}

/** One CSV line per stop; the BOM keeps Excel from mangling diacritics in stop names. */
export function adherenceToCsv(
  directions: readonly DirectionAdherence[],
  header: readonly string[],
): string {
  const lines = [header.map(csvCell).join(',')]
  for (const d of directions) {
    d.stops.forEach((s, i) => {
      lines.push(
        [d.direction, i + 1, s.stopId, s.stopName, s.early.length, s.onTime.length, s.late.length]
          .map(csvCell)
          .join(','),
      )
    })
  }
  return `${BOM}${lines.join('\r\n')}\r\n`
}
