package eu.transittrack.gtfsrt

import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter

import com.google.transit.realtime.GtfsRealtime

data class RtTrip(
    val tripRowId: Long,
    val tripId: String,
    val routeId: String,
    val directionId: Int?,
    val frequencyBased: Boolean,
)

data class RtStop(
    val stopPathIndex: Int,
    val stopId: String,
    val stopSequence: Int?,
)

data class RtVehicle(
    val vehicleId: String,
    val label: String?,
    val reportTs: Instant,
    val lat: Double,
    val lon: Double,
    val bearing: Double?,
    val speedMps: Double?,
    val occupancyStatus: Int?,
    val matched: Boolean,
    val stale: Boolean,
    val tripRowId: Long?,
    val stopPathIndex: Int?,
    val serviceDate: LocalDate?,
)

data class RtPrediction(
    val vehicleId: String,
    val tripRowId: Long,
    val stopPathIndex: Int,
    val serviceDate: LocalDate,
    val predictedArrival: Instant?,
    val predictedDeparture: Instant?,
    val confidenceSec: Int?,
    val sourceReportTs: Instant,
)

/** [trips] holds only trips of the guarded active revision; [stops] is tripRowId -> stopPathIndex -> stop. */
data class GtfsRtSnapshot(
    val trips: Map<Long, RtTrip>,
    val stops: Map<Long, Map<Int, RtStop>>,
    val vehicles: List<RtVehicle>,
    val predictions: List<RtPrediction>,
)

private val DATE_FORMAT = DateTimeFormatter.BASIC_ISO_DATE

internal fun LocalDate.gtfsDate(): String = format(DATE_FORMAT)

/**
 * (stopPathIndex, stopId) in index order + the trip's (stopSequence, stopId) in sequence order ->
 * stopPathIndex to stopSequence, matched by k-th occurrence of each stopId; unmatched indexes are absent.
 */
fun stopSequencesByStopPath(
    stopPaths: List<Pair<Int, String>>,
    stopTimes: List<Pair<Int, String>>,
): Map<Int, Int> {
    val sequencesByStop = stopTimes.groupBy({ it.second }, { it.first })
    val seen = HashMap<String, Int>()
    val result = LinkedHashMap<Int, Int>()
    for ((index, stopId) in stopPaths) {
        val k = seen.merge(stopId, 1, Int::plus)!! - 1
        sequencesByStop[stopId]?.getOrNull(k)?.let { result[index] = it }
    }
    return result
}

fun feedHeader(now: Instant): GtfsRealtime.FeedHeader =
    GtfsRealtime.FeedHeader
        .newBuilder()
        .setGtfsRealtimeVersion("2.0")
        .setIncrementality(GtfsRealtime.FeedHeader.Incrementality.FULL_DATASET)
        .setTimestamp(now.epochSecond)
        .build()

fun tripDescriptor(
    trip: RtTrip,
    serviceDate: LocalDate?,
): GtfsRealtime.TripDescriptor =
    GtfsRealtime.TripDescriptor
        .newBuilder()
        .setTripId(trip.tripId)
        .setRouteId(trip.routeId)
        .apply {
            trip.directionId?.let { setDirectionId(it) }
            serviceDate?.let { setStartDate(it.gtfsDate()) }
        }.setScheduleRelationship(GtfsRealtime.TripDescriptor.ScheduleRelationship.SCHEDULED)
        .build()
