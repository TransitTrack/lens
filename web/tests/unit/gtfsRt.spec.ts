import { describe, expect, it } from 'vitest'
import {
  epochSec,
  formatStartDate,
  rowMatches,
  stopTimeIssues,
  tripUpdateRows,
  vehiclePositionRows,
  type GtfsRtFeedMessage,
} from '../../app/utils/gtfsRt'

// The backend's ?format=json is the protobuf JSON mapping: camelCase fields, int64 as strings.
const NOW_MS = 1_765_270_000_000
const NOW = NOW_MS / 1000

const message: GtfsRtFeedMessage = {
  header: { gtfsRealtimeVersion: '2.0', incrementality: 'FULL_DATASET', timestamp: String(NOW) },
  entity: [
    {
      id: 'T1:20261209',
      tripUpdate: {
        trip: { tripId: 'T1', routeId: '172', directionId: 0, startDate: '20261209' },
        vehicle: { id: 'dev-193', label: 'PY3915P' },
        stopTimeUpdate: [
          { stopSequence: 3, stopId: 'S3', arrival: { time: String(NOW + 60) }, departure: { time: String(NOW + 90) } },
          { stopSequence: 4, stopId: 'S4', arrival: { time: String(NOW + 240) } },
        ],
        timestamp: String(NOW - 10),
      },
    },
    { id: 'T2:20261209', tripUpdate: { trip: { routeId: '9' } } },
    {
      id: 'v1',
      vehicle: {
        vehicle: { id: 'dev-200' },
        trip: { tripId: 'T1' },
        position: { latitude: 52.4, longitude: 16.9, speed: 10 },
        timestamp: String(NOW - 300),
      },
    },
    { id: 'v2', vehicle: { vehicle: { id: 'dev-201' }, timestamp: String(NOW - 5) } },
  ],
}

describe('gtfsRt', () => {
  it('reads int64 strings as epoch seconds', () => {
    expect(epochSec('1765270000')).toBe(1_765_270_000)
    expect(epochSec(undefined)).toBeUndefined()
    expect(epochSec('x')).toBeUndefined()
  })

  it('turns trip updates into rows with their next predicted stop', () => {
    const [ok, broken] = tripUpdateRows(message)
    expect(ok).toMatchObject({
      id: 'T1:20261209',
      tripId: 'T1',
      routeId: '172',
      startDate: '20261209',
      vehicleId: 'dev-193',
      vehicleLabel: 'PY3915P',
      nextStopId: 'S3',
      nextTime: NOW + 60,
      timestamp: NOW - 10,
      issues: [],
    })
    expect(ok!.stopTimeUpdates).toHaveLength(2)
    // no trip ID and no stop times are both flagged
    expect(broken!.issues.map((i) => i.kind)).toEqual(['noTrip', 'noStopTimes'])
  })

  it('flags stale and position-less vehicles', () => {
    const [old, noPosition] = vehiclePositionRows(message, NOW_MS)
    expect(old).toMatchObject({ vehicleId: 'dev-200', tripId: 'T1', lat: 52.4, lon: 16.9, speedMps: 10 })
    expect(old!.issues).toEqual([{ kind: 'stale', ageSec: 300 }])
    expect(noPosition!.issues).toEqual([{ kind: 'noPosition' }])
  })

  it('checks that stop times move forward along the trip', () => {
    expect(
      stopTimeIssues([
        { stopSequence: 1, arrival: { time: '100' }, departure: { time: '90' } },
        { stopSequence: 2, arrival: { time: '80' } },
        { stopSequence: 2, arrival: { time: '200' } },
      ]),
    ).toEqual([
      { kind: 'departureBeforeArrival', stopSequence: 1 },
      { kind: 'timesGoBack', stopSequence: 2 },
      { kind: 'sequenceNotIncreasing', stopSequence: 2 },
    ])
  })

  it('searches every ID of a row, ignoring case', () => {
    const [row] = tripUpdateRows(message)
    expect(rowMatches(row!, 'py39')).toBe(true)
    expect(rowMatches(row!, '172')).toBe(true)
    expect(rowMatches(row!, ' ')).toBe(true)
    expect(rowMatches(row!, 'nope')).toBe(false)
  })

  it('formats GTFS-RT start dates', () => {
    expect(formatStartDate('20261209')).toBe('2026-12-09')
    expect(formatStartDate(undefined)).toBeUndefined()
  })
})
