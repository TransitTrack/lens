import { describe, expect, it } from 'vitest'
import { addDays, dayIntensity, eachDay, latestDayWithData, rangeCoverage } from '~/utils/reportCoverage'

const day = (date: string, matchCount = 1) => ({ date, matchCount, tripCount: 1 })

describe('addDays / eachDay', () => {
  it('crosses month and year boundaries', () => {
    expect(addDays('2026-12-31', 1)).toBe('2027-01-01')
    expect(addDays('2026-03-01', -1)).toBe('2026-02-28')
  })
  it('lists days inclusively', () => {
    expect(eachDay('2026-12-05', '2026-12-07')).toEqual(['2026-12-05', '2026-12-06', '2026-12-07'])
  })
  it('is empty for inverted or malformed ranges', () => {
    expect(eachDay('2026-12-07', '2026-12-05')).toEqual([])
    expect(eachDay('2026-12-5', '2026-12-07')).toEqual([])
  })
})

describe('rangeCoverage', () => {
  const days = [day('2026-12-05'), day('2026-12-06')]
  it('is unknown until coverage loads', () => {
    expect(rangeCoverage(undefined, '2026-12-05', '2026-12-06').status).toBe('unknown')
  })
  it('classifies none / partial / full', () => {
    expect(rangeCoverage(days, '2026-11-01', '2026-11-03')).toMatchObject({ status: 'none', daysWithData: 0, totalDays: 3 })
    expect(rangeCoverage(days, '2026-12-04', '2026-12-06')).toMatchObject({ status: 'partial', daysWithData: 2, totalDays: 3 })
    expect(rangeCoverage(days, '2026-12-05', '2026-12-06').status).toBe('full')
  })
  it('does not block an invalid range', () => {
    expect(rangeCoverage(days, '2026-12-06', '2026-12-01').status).toBe('unknown')
  })
})

describe('dayIntensity / latestDayWithData', () => {
  it('scales to the busiest day with a visible minimum', () => {
    expect(dayIntensity(0, 100)).toBe(0)
    expect(dayIntensity(100, 100)).toBe(1)
    expect(dayIntensity(1, 1000)).toBe(0.12)
  })
  it('finds the newest day, optionally bounded', () => {
    const days = [day('2026-12-01'), day('2026-12-06'), day('2026-12-03')]
    expect(latestDayWithData(days)).toBe('2026-12-06')
    expect(latestDayWithData(days, '2026-12-04')).toBe('2026-12-03')
    expect(latestDayWithData([])).toBeNull()
  })
})
