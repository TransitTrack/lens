import type { CoverageDay } from '~/api'

const ISO = /^\d{4}-\d{2}-\d{2}$/

/** `YYYY-MM-DD` plus `n` days, computed in UTC so it never shifts with the browser's zone or DST. */
export function addDays(date: string, n: number): string {
  const d = new Date(`${date}T00:00:00Z`)
  d.setUTCDate(d.getUTCDate() + n)
  return d.toISOString().slice(0, 10)
}

/** Every calendar day from `start` to `end` inclusive; empty for a malformed or inverted range. */
export function eachDay(start: string, end: string): string[] {
  if (!ISO.test(start) || !ISO.test(end) || end < start) return []
  const out: string[] = []
  for (let d = start; d <= end; d = addDays(d, 1)) out.push(d)
  return out
}

export type CoverageStatus = 'unknown' | 'none' | 'partial' | 'full'

export interface RangeCoverage {
  status: CoverageStatus
  /** Days of the range that have data. */
  daysWithData: number
  /** Days in the range. */
  totalDays: number
}

/** How much of `[start, end]` has data. `unknown` while coverage has not loaded (never blocks a report). */
export function rangeCoverage(days: readonly CoverageDay[] | undefined, start: string, end: string): RangeCoverage {
  const all = eachDay(start, end)
  if (!days || !all.length) return { status: 'unknown', daysWithData: 0, totalDays: all.length }
  const have = new Set(days.map((d) => d.date))
  const n = all.filter((d) => have.has(d)).length
  return { status: n === 0 ? 'none' : n === all.length ? 'full' : 'partial', daysWithData: n, totalDays: all.length }
}

/** Bar height share (0..1) of a day's volume relative to the busiest day; any data shows at least a sliver. */
export function dayIntensity(matchCount: number, max: number): number {
  if (matchCount <= 0 || max <= 0) return 0
  return Math.max(0.12, Math.min(1, matchCount / max))
}

/** Newest day with data on or before `before` (inclusive), or `null`. */
export function latestDayWithData(days: readonly CoverageDay[] | undefined, before?: string): string | null {
  const dates = (days ?? []).map((d) => d.date).filter((d) => !before || d <= before)
  return dates.length ? dates.reduce((a, b) => (a > b ? a : b)) : null
}
