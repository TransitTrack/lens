import { describe, expect, it } from 'vitest'
import type { PredictionAccuracyHorizon, PredictionAccuracySummary, PredictionAlgorithm, ReplayPrediction, ReplayStop, TripPredictionRun } from '~/api'
import { algorithmLabel, bestAlgorithm, bestAtStop, defaultHorizon, errorTone, formatErrorSec, horizonRows, runErrors } from '~/utils/predictionAccuracy'

function horizon(horizonSec: number, mae: number | null): PredictionAccuracyHorizon {
  return {
    horizonSec, sampleCount: 10, eligibleCount: 10, predictionCoverage: 1, pairedSampleCount: 10,
    meanErrorSec: mae, meanAbsErrorSec: mae, confidenceSampleCount: 0,
  }
}

function summary(algorithm: PredictionAlgorithm, mae: number | null, byHorizon: PredictionAccuracyHorizon[]): PredictionAccuracySummary {
  return {
    algorithm, sampleCount: 10, eligibleCount: 10, predictionCoverage: 1, pairedSampleCount: 10,
    meanErrorSec: mae, meanAbsErrorSec: mae, confidenceSampleCount: 0, byHorizon,
  }
}

describe('algorithmLabel', () => {
  it('title-cases the enum name', () => {
    expect(algorithmLabel('HISTORICAL_AVERAGE')).toBe('Historical Average')
    expect(algorithmLabel('KALMAN')).toBe('Kalman')
  })
})

describe('bestAlgorithm', () => {
  it('picks the lowest mean absolute error', () => {
    expect(bestAlgorithm([summary('KALMAN', 135, []), summary('HISTORICAL_AVERAGE', 103, []), summary('SCHEDULE_ADHERENCE', 115, [])]))
      .toBe('HISTORICAL_AVERAGE')
  })

  it('names no winner with fewer than two scored algorithms', () => {
    expect(bestAlgorithm([summary('KALMAN', 99, [])])).toBeNull()
    expect(bestAlgorithm([summary('KALMAN', 99, []), summary('SCHEDULE_ADHERENCE', null, [])])).toBeNull()
  })
})

describe('horizonRows', () => {
  it('lines algorithms up per horizon, shortest first, with each horizon its own winner', () => {
    const rows = horizonRows([
      summary('KALMAN', 100, [horizon(600, 150), horizon(60, 20)]),
      summary('SCHEDULE_ADHERENCE', 110, [horizon(60, 30), horizon(600, 120)]),
    ])

    expect(rows.map((r) => r.horizonSec)).toEqual([60, 600])
    expect(rows[0]!.best).toBe('KALMAN')
    expect(rows[1]!.best).toBe('SCHEDULE_ADHERENCE')
    expect(rows[1]!.cells.KALMAN?.meanAbsErrorSec).toBe(150)
  })

  it('keeps a horizon only one algorithm reached, without a winner', () => {
    const rows = horizonRows([summary('KALMAN', 100, [horizon(1800, 200)]), summary('SCHEDULE_ADHERENCE', 110, [])])

    expect(rows).toHaveLength(1)
    expect(rows[0]!.cells.SCHEDULE_ADHERENCE).toBeUndefined()
    expect(rows[0]!.best).toBeNull()
  })
})

describe('formatErrorSec', () => {
  it('formats seconds and minutes, signed on request', () => {
    expect(formatErrorSec(42.4)).toBe('42 s')
    expect(formatErrorSec(125)).toBe('2 min 05 s')
    expect(formatErrorSec(30, true)).toBe('+30 s')
    expect(formatErrorSec(-30, true)).toBe('−30 s')
    expect(formatErrorSec(0, true)).toBe('0 s')
    expect(formatErrorSec(null)).toBe('—')
  })
})

describe('replay helpers', () => {
  const stop = (index: number, predictions: ReplayPrediction[]): ReplayStop => ({ stopPathIndex: index, stopId: `S${index}`, predictions })
  const p = (algorithm: PredictionAlgorithm, horizonSec: number, errorSec: number | null): ReplayPrediction => ({ algorithm, horizonSec, errorSec })
  const run: TripPredictionRun = {
    vehicleId: 'bus-1',
    stops: [
      stop(0, []),
      stop(1, [p('KALMAN', 300, 30), p('SCHEDULE_ADHERENCE', 300, -90), p('KALMAN', 600, 200)]),
      stop(2, [p('KALMAN', 300, -10), p('SCHEDULE_ADHERENCE', 300, 10), p('SCHEDULE_ADHERENCE', 600, null)]),
    ],
  }

  it('opens on 5 minutes, else the nearest scored lead time', () => {
    expect(defaultHorizon([60, 300, 600])).toBe(300)
    expect(defaultHorizon([60, 600])).toBe(60)
    expect(defaultHorizon([900, 1800])).toBe(900)
    expect(defaultHorizon([])).toBeNull()
  })

  it('grades errors by how far off they are', () => {
    expect(errorTone(-60)).toBe('success')
    expect(errorTone(150)).toBe('warning')
    expect(errorTone(-400)).toBe('error')
    expect(errorTone(null)).toBe('neutral')
  })

  it('averages each algorithm over the stops it predicted at one lead time', () => {
    expect(runErrors(run, ['KALMAN', 'SCHEDULE_ADHERENCE'], 300)).toEqual([
      { algorithm: 'KALMAN', mae: 20, samples: 2 },
      { algorithm: 'SCHEDULE_ADHERENCE', mae: 50, samples: 2 },
    ])
    expect(runErrors(run, ['SCHEDULE_ADHERENCE'], 600)).toEqual([{ algorithm: 'SCHEDULE_ADHERENCE', mae: null, samples: 0 }])
  })

  it('names the closest algorithm at a stop, but not on a tie', () => {
    expect(bestAtStop(run.stops[1]!, ['KALMAN', 'SCHEDULE_ADHERENCE'], 300)).toBe('KALMAN')
    expect(bestAtStop(run.stops[2]!, ['KALMAN', 'SCHEDULE_ADHERENCE'], 300)).toBeNull()
    expect(bestAtStop(run.stops[1]!, ['KALMAN', 'SCHEDULE_ADHERENCE'], 600)).toBeNull()
  })
})
