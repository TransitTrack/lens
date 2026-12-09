/**
 * The GTFS-RT feeds the backend publishes (`/gtfs-rt/{feedCode}/{kind}`), read through `?format=json`: the
 * canonical protobuf JSON mapping of the same `FeedMessage` consumers poll. Field names are lowerCamelCase,
 * 64-bit integers (timestamps, times) arrive as strings, enums as their names, and unset or empty fields are
 * left out. Only the fields this app shows are typed.
 */

export type GtfsRtKind = 'trip-updates' | 'vehicle-positions'

export interface GtfsRtTripDescriptor {
  tripId?: string
  routeId?: string
  directionId?: number
  startTime?: string
  startDate?: string
  scheduleRelationship?: string
}

export interface GtfsRtVehicleDescriptor {
  id?: string
  label?: string
  licensePlate?: string
}

export interface GtfsRtStopTimeEvent {
  delay?: number
  time?: string
  uncertainty?: number
}

export interface GtfsRtStopTimeUpdate {
  stopSequence?: number
  stopId?: string
  arrival?: GtfsRtStopTimeEvent
  departure?: GtfsRtStopTimeEvent
  scheduleRelationship?: string
}

export interface GtfsRtTripUpdate {
  trip?: GtfsRtTripDescriptor
  vehicle?: GtfsRtVehicleDescriptor
  stopTimeUpdate?: GtfsRtStopTimeUpdate[]
  timestamp?: string
  delay?: number
}

export interface GtfsRtVehiclePosition {
  trip?: GtfsRtTripDescriptor
  vehicle?: GtfsRtVehicleDescriptor
  position?: { latitude?: number, longitude?: number, bearing?: number, speed?: number }
  currentStopSequence?: number
  stopId?: string
  currentStatus?: string
  timestamp?: string
  occupancyStatus?: string
}

export interface GtfsRtEntity {
  id: string
  tripUpdate?: GtfsRtTripUpdate
  vehicle?: GtfsRtVehiclePosition
}

export interface GtfsRtFeedMessage {
  header?: { gtfsRealtimeVersion?: string, incrementality?: string, timestamp?: string }
  entity?: GtfsRtEntity[]
}

/** A protobuf JSON 64-bit epoch-seconds string as a number; undefined when absent or not a number. */
export function epochSec(value: string | number | undefined): number | undefined {
  if (value === undefined || value === '') return undefined
  const n = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(n) ? n : undefined
}

/** Seconds from `epochSeconds` to `nowMs` (positive = in the past); undefined without a time. */
export function ageSec(epochSeconds: number | undefined, nowMs: number): number | undefined {
  return epochSeconds === undefined ? undefined : Math.round(nowMs / 1000 - epochSeconds)
}

/** A vehicle position older than this is flagged: consumers typically drop it as no longer live. */
export const STALE_POSITION_SEC = 120

/** Something worth a second look in an entity, keyed for i18n (`gtfsRt.issue.*`). */
export type GtfsRtIssue =
  | { kind: 'stale', ageSec: number }
  | { kind: 'noTrip' }
  | { kind: 'noStopTimes' }
  | { kind: 'timesGoBack', stopSequence: number | undefined }
  | { kind: 'departureBeforeArrival', stopSequence: number | undefined }
  | { kind: 'sequenceNotIncreasing', stopSequence: number | undefined }
  | { kind: 'noPosition' }

export interface TripUpdateRow {
  id: string
  tripId?: string
  routeId?: string
  directionId?: number
  startDate?: string
  vehicleId?: string
  vehicleLabel?: string
  stopTimeUpdates: GtfsRtStopTimeUpdate[]
  /** The first upcoming stop's predicted time (arrival, else departure), epoch seconds. */
  nextTime?: number
  nextStopId?: string
  timestamp?: number
  issues: GtfsRtIssue[]
}

export interface VehiclePositionRow {
  id: string
  vehicleId?: string
  vehicleLabel?: string
  tripId?: string
  routeId?: string
  startDate?: string
  lat?: number
  lon?: number
  bearing?: number
  speedMps?: number
  currentStopSequence?: number
  stopId?: string
  currentStatus?: string
  occupancyStatus?: string
  timestamp?: number
  issues: GtfsRtIssue[]
}

const eventTime = (e: GtfsRtStopTimeEvent | undefined) => epochSec(e?.time)

/**
 * Consistency checks consumers (and the MobilityData validator) care about: stop sequences increase, and
 * predicted times never go backwards along the trip (a departure not before its own arrival, the next
 * stop's times not before this one's).
 */
export function stopTimeIssues(updates: GtfsRtStopTimeUpdate[]): GtfsRtIssue[] {
  const issues: GtfsRtIssue[] = []
  let lastTime: number | undefined
  let lastSequence: number | undefined
  for (const u of updates) {
    const arrival = eventTime(u.arrival)
    const departure = eventTime(u.departure)
    if (lastSequence !== undefined && u.stopSequence !== undefined && u.stopSequence <= lastSequence) {
      issues.push({ kind: 'sequenceNotIncreasing', stopSequence: u.stopSequence })
    }
    if (arrival !== undefined && departure !== undefined && departure < arrival) {
      issues.push({ kind: 'departureBeforeArrival', stopSequence: u.stopSequence })
    }
    const first = arrival ?? departure
    if (lastTime !== undefined && first !== undefined && first < lastTime) {
      issues.push({ kind: 'timesGoBack', stopSequence: u.stopSequence })
    }
    lastTime = departure ?? arrival ?? lastTime
    if (u.stopSequence !== undefined) lastSequence = u.stopSequence
  }
  return issues
}

export function tripUpdateRows(message: GtfsRtFeedMessage | undefined): TripUpdateRow[] {
  return (message?.entity ?? []).flatMap((e) => {
    const tu = e.tripUpdate
    if (!tu) return []
    const updates = tu.stopTimeUpdate ?? []
    const first = updates[0]
    const issues: GtfsRtIssue[] = []
    if (!tu.trip?.tripId) issues.push({ kind: 'noTrip' })
    if (!updates.length) issues.push({ kind: 'noStopTimes' })
    issues.push(...stopTimeIssues(updates))
    return [
      {
        id: e.id,
        tripId: tu.trip?.tripId,
        routeId: tu.trip?.routeId,
        directionId: tu.trip?.directionId,
        startDate: tu.trip?.startDate,
        vehicleId: tu.vehicle?.id,
        vehicleLabel: tu.vehicle?.label,
        stopTimeUpdates: updates,
        nextTime: eventTime(first?.arrival) ?? eventTime(first?.departure),
        nextStopId: first?.stopId,
        timestamp: epochSec(tu.timestamp),
        issues,
      },
    ]
  })
}

export function vehiclePositionRows(message: GtfsRtFeedMessage | undefined, nowMs: number): VehiclePositionRow[] {
  return (message?.entity ?? []).flatMap((e) => {
    const vp = e.vehicle
    if (!vp) return []
    const timestamp = epochSec(vp.timestamp)
    const age = ageSec(timestamp, nowMs)
    const issues: GtfsRtIssue[] = []
    if (age !== undefined && age > STALE_POSITION_SEC) issues.push({ kind: 'stale', ageSec: age })
    if (vp.position?.latitude === undefined || vp.position?.longitude === undefined) issues.push({ kind: 'noPosition' })
    return [
      {
        id: e.id,
        vehicleId: vp.vehicle?.id,
        vehicleLabel: vp.vehicle?.label,
        tripId: vp.trip?.tripId,
        routeId: vp.trip?.routeId,
        startDate: vp.trip?.startDate,
        lat: vp.position?.latitude,
        lon: vp.position?.longitude,
        bearing: vp.position?.bearing,
        speedMps: vp.position?.speed,
        currentStopSequence: vp.currentStopSequence,
        stopId: vp.stopId,
        currentStatus: vp.currentStatus,
        occupancyStatus: vp.occupancyStatus,
        timestamp,
        issues,
      },
    ]
  })
}

/** Whether a row mentions `term` in any of its IDs (case-insensitive); an empty term matches everything. */
export function rowMatches(row: { id: string, tripId?: string, routeId?: string, vehicleId?: string, vehicleLabel?: string }, term: string): boolean {
  const t = term.trim().toLowerCase()
  if (!t) return true
  return [row.id, row.tripId, row.routeId, row.vehicleId, row.vehicleLabel].some((v) => v?.toLowerCase().includes(t))
}

/** `yyyyMMdd` (GTFS-RT start_date) as `yyyy-MM-dd`; other values unchanged. */
export function formatStartDate(value: string | undefined): string | undefined {
  return value && /^\d{8}$/.test(value) ? `${value.slice(0, 4)}-${value.slice(4, 6)}-${value.slice(6)}` : value
}
