package eu.transittrack.rider

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

import eu.transittrack.predict.generate.serviceSecToInstant
import eu.transittrack.predict.read.inferDisplayServiceDate
import eu.transittrack.predict.read.pickTripPredictor

/** One timetable call at a requested platform. Last stops and stops without boarding are not calls. */
data class TimetableCall(
    val stopId: String,
    val tripRowId: Long,
    val tripId: String,
    val patternId: Long,
    val stopPathIndex: Int,
    val serviceId: String,
    val tripStartSec: Int?,
    val arrivalSec: Int?,
    val departureSec: Int?,
    val routeId: String,
    val directionId: Int?,
    val headsign: String?,
    val frequencyBased: Boolean,
) {
    /** At a trip's first stop riders wait for the departure, anywhere else for the arrival. */
    val timeSec: Int? get() = pick(arrivalSec, departureSec)

    fun <T> pick(
        arrival: T?,
        departure: T?,
    ): T? = if (stopPathIndex == 0) departure ?: arrival else arrival ?: departure
}

data class LivePrediction(
    val vehicleId: String,
    val tripRowId: Long,
    val stopPathIndex: Int,
    val serviceDate: LocalDate?,
    val arrival: Instant?,
    val departure: Instant?,
    val reportedAt: Instant,
)

/** The trip a vehicle is running, and the stop path it is on: the one that ends at the stop of the same index. */
data class TripPosition(
    val tripRowId: Long,
    val stopPathIndex: Int?,
)

/** What is known live about one agency. */
data class LiveSnapshot(
    val predictions: List<LivePrediction>,
    /** By vehicle id. */
    val positions: Map<String, TripPosition>,
    /** Trip and stop path index of every stop passed in the last [PASSED_WITHIN]. */
    val passes: Set<Pair<Long, Int>>,
) {
    companion object {
        val EMPTY = LiveSnapshot(emptyList(), emptyMap(), emptySet())
    }
}

data class Departure(
    val call: TimetableCall,
    val expectedAt: Instant,
    val scheduledAt: Instant?,
    val live: Boolean,
    val reportedAt: Instant?,
    val marginSec: Int,
)

/** How far back passes are known, and so how early a vehicle can be recognised as gone. */
val PASSED_WITHIN: Duration = Duration.ofMinutes(60)

private val WINDOW: Duration = Duration.ofMinutes(90)
private val NEXT_WITHIN: Duration = Duration.ofHours(24)

/** A vehicle that went silent just before the stop isn't "arriving now" for as long as its report counts as fresh. */
private val OVERDUE: Duration = Duration.ofSeconds(90)

/**
 * The departures a rider at these platforms can still catch. Live predictions replace the timetable rows of their
 * trips; the other rows stay, unless their vehicle has already gone. A line with nothing in the next 90 minutes
 * gets its next departure within a day.
 */
fun mergeDepartures(
    calls: List<TimetableCall>,
    live: LiveSnapshot,
    activeServices: Map<LocalDate, Set<String>>,
    zone: ZoneId,
    now: Instant,
    margins: MarginTable,
): List<Departure> {
    // Stop path i ends at stop i, so a vehicle on it has passed stop i - 1.
    val passedByVehicle =
        live.positions.values
            .groupBy({ it.tripRowId }, { (it.stopPathIndex ?: 0) - 1 })
            .mapValues { (_, indexes) -> indexes.max() }
    val passedStops = live.passes.groupBy({ it.first }, { it.second }).mapValues { (_, indexes) -> indexes.max() }

    // Waiting at the terminus a little past the sign counts as having passed stop 0, so only the next stop proves it left.
    fun covers(
        passed: Int?,
        stopPathIndex: Int,
    ) = passed != null && passed >= maxOf(stopPathIndex, 1)

    fun gone(call: TimetableCall) =
        covers(passedByVehicle[call.tripRowId], call.stopPathIndex) || covers(passedStops[call.tripRowId], call.stopPathIndex)

    // A late vehicle with this trip next in its block keeps predicting it after another vehicle took the trip over.
    fun takenOver(prediction: LivePrediction) =
        live.positions[prediction.vehicleId]?.tripRowId != prediction.tripRowId &&
            covers(passedByVehicle[prediction.tripRowId], prediction.stopPathIndex)

    val predictions =
        live.predictions
            .filterNot(::takenOver)
            .groupBy { it.tripRowId to it.stopPathIndex }
            .mapValues { (key, candidates) ->
                pickTripPredictor(candidates, key.first, { it.vehicleId }, { it.reportedAt }) { live.positions[it]?.tripRowId }
            }

    val departures =
        calls.flatMap { call ->
            val prediction = predictions[call.tripRowId to call.stopPathIndex]
            val liveDate = prediction?.let { it.serviceDate ?: inferDisplayServiceDate(it.reportedAt, zone, call.tripStartSec) }
            val liveRow =
                prediction
                    ?.let { call.pick(it.arrival, it.departure) }
                    ?.takeIf { it >= now - OVERDUE }
                    ?.let { expectedAt ->
                        Departure(
                            call = call,
                            expectedAt = expectedAt,
                            scheduledAt = call.timeSec
                                ?.takeUnless {
                                    call.frequencyBased
                                }?.let { serviceSecToInstant(liveDate!!, it, zone) },
                            live = true,
                            reportedAt = prediction.reportedAt,
                            marginSec = margins.marginSec(Duration.between(now, expectedAt).seconds.coerceAtLeast(0)),
                        )
                    }
            val timetableRows =
                activeServices
                    .filter { (date, services) -> call.serviceId in services && date != liveDate && !call.frequencyBased }
                    .mapNotNull { (date, _) -> call.timeSec?.let { serviceSecToInstant(date, it, zone) } }
                    .filter { it in now..now + NEXT_WITHIN && !(it <= now + PASSED_WITHIN && gone(call)) }
                    .map { Departure(call, it, it, live = false, reportedAt = null, marginSec = TIMETABLE_MARGIN_SEC) }
            listOfNotNull(liveRow) + timetableRows
        }

    fun line(departure: Departure) = with(departure.call) { Triple(stopId, routeId, directionId) }

    val (soon, later) = departures.filter { it.expectedAt <= now + NEXT_WITHIN }.partition { it.expectedAt <= now + WINDOW }
    val shown = soon.map(::line).toSet()
    val next = later
        .groupBy(::line)
        .filterKeys { it !in shown }
        .values
        .map { rows -> rows.minBy { it.expectedAt } }
    return (soon + next).sortedWith(compareBy({ it.expectedAt }, { it.call.routeId }, { it.call.tripId }))
}
