import type { PredictionAccuracySummary, PredictionAlgorithm, ReplayPrediction, ReplayStop, TripPredictionRun } from '~/api'

/** A stable colour per algorithm, shared by the cards, the chart and the table. */
export const ALGORITHM_COLORS: Record<PredictionAlgorithm, string> = {
  SCHEDULE_ADHERENCE: '#3b82f6',
  HISTORICAL_AVERAGE: '#10b981',
  KALMAN: '#f59e0b',
}

/** `HISTORICAL_AVERAGE` -> `Historical Average`: algorithm names are product names, not translated. */
export function algorithmLabel(algorithm: string): string {
  return algorithm
    .toLowerCase()
    .split('_')
    .map((word) => word[0]!.toUpperCase() + word.slice(1))
    .join(' ')
}

/**
 * The algorithm with the lowest mean absolute error among [candidates]; `null` when fewer than two
 * have one, as there is then nothing to compare.
 */
function lowestMae<T extends { algorithm: PredictionAlgorithm; mae: number | null | undefined }>(
  candidates: T[],
): PredictionAlgorithm | null {
  const scored = candidates.filter((c): c is T & { mae: number } => c.mae != null)
  if (scored.length < 2) return null
  return scored.reduce((best, c) => (c.mae < best.mae ? c : best)).algorithm
}

/** The most accurate algorithm overall (lowest paired mean absolute error). */
export function bestAlgorithm(summaries: PredictionAccuracySummary[]): PredictionAlgorithm | null {
  return lowestMae(summaries.map((s) => ({ algorithm: s.algorithm, mae: s.meanAbsErrorSec })))
}

export interface HorizonCell {
  meanAbsErrorSec: number | null
  meanErrorSec: number | null
  pairedSampleCount: number
}

export interface HorizonRow {
  horizonSec: number
  cells: Partial<Record<PredictionAlgorithm, HorizonCell>>
  best: PredictionAlgorithm | null
}

/** One row per lead-time horizon (shortest first), with every algorithm's error side by side. */
export function horizonRows(summaries: PredictionAccuracySummary[]): HorizonRow[] {
  const byHorizon = new Map<number, HorizonRow>()
  for (const summary of summaries) {
    for (const h of summary.byHorizon) {
      const row = byHorizon.get(h.horizonSec) ?? { horizonSec: h.horizonSec, cells: {}, best: null }
      row.cells[summary.algorithm] = {
        meanAbsErrorSec: h.meanAbsErrorSec ?? null,
        meanErrorSec: h.meanErrorSec ?? null,
        pairedSampleCount: h.pairedSampleCount,
      }
      byHorizon.set(h.horizonSec, row)
    }
  }
  return [...byHorizon.values()]
    .sort((a, b) => a.horizonSec - b.horizonSec)
    .map((row) => ({
      ...row,
      best: lowestMae(
        (Object.entries(row.cells) as [PredictionAlgorithm, HorizonCell][]).map(([algorithm, cell]) => ({
          algorithm,
          mae: cell.meanAbsErrorSec,
        })),
      ),
    }))
}

/** Seconds as `45 s` or `2 min 05 s`; `—` when unknown. Signed when [signed] (positive gets a `+`). */
export function formatErrorSec(sec: number | null | undefined, signed = false): string {
  if (sec == null || !Number.isFinite(sec)) return '—'
  const rounded = Math.round(sec)
  const sign = signed && rounded > 0 ? '+' : rounded < 0 ? '−' : ''
  const abs = Math.abs(rounded)
  if (abs < 60) return `${sign}${abs} s`
  return `${sign}${Math.floor(abs / 60)} min ${String(abs % 60).padStart(2, '0')} s`
}

/** The lead time a replay opens on: 5 minutes when scored, else the nearest scored horizon. */
export function defaultHorizon(horizonsSec: number[], preferredSec = 300): number | null {
  if (!horizonsSec.length) return null
  return horizonsSec.reduce((best, h) => (Math.abs(h - preferredSec) < Math.abs(best - preferredSec) ? h : best))
}

/** How bad an error is for a rider: within a minute is fine, within three is noticeable. */
export function errorTone(errorSec: number | null | undefined): 'success' | 'warning' | 'error' | 'neutral' {
  if (errorSec == null) return 'neutral'
  const abs = Math.abs(errorSec)
  return abs <= 60 ? 'success' : abs <= 180 ? 'warning' : 'error'
}

/** The prediction of [algorithm] in [horizonSec] at [stop], if one was scored. */
export function replayPrediction(stop: ReplayStop, algorithm: PredictionAlgorithm, horizonSec: number): ReplayPrediction | undefined {
  return stop.predictions.find((p) => p.algorithm === algorithm && p.horizonSec === horizonSec)
}

/** Mean absolute error of each algorithm over a run's stops at one lead time. */
export function runErrors(
  run: TripPredictionRun,
  algorithms: PredictionAlgorithm[],
  horizonSec: number,
): { algorithm: PredictionAlgorithm; mae: number | null; samples: number }[] {
  return algorithms.map((algorithm) => {
    const errors = run.stops
      .map((s) => replayPrediction(s, algorithm, horizonSec)?.errorSec)
      .filter((e): e is number => e != null)
    return {
      algorithm,
      mae: errors.length ? errors.reduce((acc, e) => acc + Math.abs(e), 0) / errors.length : null,
      samples: errors.length,
    }
  })
}

/** The algorithm closest to the actual arrival at [stop] for [horizonSec]; `null` on a tie or with fewer than two. */
export function bestAtStop(stop: ReplayStop, algorithms: PredictionAlgorithm[], horizonSec: number): PredictionAlgorithm | null {
  const scored = algorithms
    .map((algorithm) => ({ algorithm, abs: replayPrediction(stop, algorithm, horizonSec)?.errorSec }))
    .filter((c): c is { algorithm: PredictionAlgorithm; abs: number } => c.abs != null)
    .map((c) => ({ ...c, abs: Math.abs(c.abs) }))
  if (scored.length < 2) return null
  const min = Math.min(...scored.map((c) => c.abs))
  const winners = scored.filter((c) => c.abs === min)
  return winners.length === 1 ? winners[0]!.algorithm : null
}
