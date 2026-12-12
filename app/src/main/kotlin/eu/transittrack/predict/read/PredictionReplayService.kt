package eu.transittrack.predict.read

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

import org.springframework.stereotype.Service

import eu.transittrack.avl.match.cache.CachedAgencyReader
import eu.transittrack.avl.match.serviceDayStart
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.gtfs.model.StopRepository
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.read.RevisionResolver
import eu.transittrack.predict.PredictionAlgorithm
import eu.transittrack.predict.generate.serviceSecToInstant
import eu.transittrack.predict.model.PredictionAccuracy
import eu.transittrack.predict.model.PredictionAccuracyRepository
import eu.transittrack.rest.generated.model.ReplayPrediction
import eu.transittrack.rest.generated.model.ReplayStop
import eu.transittrack.rest.generated.model.TripAlgorithmError
import eu.transittrack.rest.generated.model.TripPredictionAccuracy
import eu.transittrack.rest.generated.model.TripPredictionReplay
import eu.transittrack.rest.generated.model.TripPredictionRun
import eu.transittrack.schedule.model.ScheduleTimeRepository
import eu.transittrack.schedule.model.StopPathRepository
import eu.transittrack.rest.generated.model.PredictionAlgorithm as ApiPredictionAlgorithm

/**
 * Replays past predictions from the scored snapshots in `prediction_accuracy` (kept
 * `predict.retention.accuracy-days`): per trip of a route on a service date, how far off each
 * algorithm was; and per stop of one trip, what each algorithm predicted at each lead time next to
 * the actual arrival. Only shared snapshots are read, the same ones the accuracy report compares.
 */
@Service
class PredictionReplayService(
    private val avlFeeds: AvlFeedRepository,
    private val accuracy: PredictionAccuracyRepository,
    private val scheduleTimes: ScheduleTimeRepository,
    private val stopPaths: StopPathRepository,
    private val stops: StopRepository,
    private val revisionResolver: RevisionResolver,
    private val agencies: CachedAgencyReader,
) {
    private companion object {
        /** Arrivals are read this far past the service day's start: trips may run past midnight. */
        val SERVICE_DAY_SPAN: Duration = Duration.ofHours(30)

        /** A trip's arrivals are taken from its scheduled span widened by this much before... */
        val EARLY_SLACK: Duration = Duration.ofHours(1)

        /** ...and this much after, so a late run still belongs to its own service date. */
        val LATE_SLACK: Duration = Duration.ofHours(3)
    }

    /** The scored trips of [routeId] on [serviceDate], earliest first, with each algorithm's error. */
    fun tripAccuracy(
        feedCode: String,
        routeId: String,
        serviceDate: LocalDate,
    ): List<TripPredictionAccuracy> {
        val feed = feed(feedCode)
        val rows = scored(feed, routeId, null, serviceDate)
        val order = algorithmOrder(feed)
        return rows
            .groupBy { (_, trip) -> trip.tripId }
            .map { (tripId, tripRows) ->
                val trip = latest(tripRows)
                val scoredRows = tripRows.map { it.first }
                TripPredictionAccuracy(
                    tripId = tripId,
                    routeId = trip.routeId,
                    directionId = trip.directionId,
                    tripHeadsign = trip.tripHeadsign,
                    startSec = trip.startTimeSec,
                    vehicleIds = scoredRows.map { it.vehicleId }.distinct().sorted(),
                    stopCount = scoredRows.map { it.stopPathIndex }.distinct().size,
                    byAlgorithm =
                        scoredRows
                            .groupBy { it.algorithm }
                            .toSortedMap(compareBy(order))
                            .map { (algorithm, algorithmRows) -> errorOf(algorithm, algorithmRows) },
                )
            }.sortedWith(compareBy<TripPredictionAccuracy, Int?>(nullsLast()) { it.startSec }.thenBy { it.tripId })
    }

    /** Every algorithm's predictions for each stop of [tripId] on [serviceDate]; `null` when none were scored. */
    fun tripReplay(
        feedCode: String,
        tripId: String,
        serviceDate: LocalDate,
    ): TripPredictionReplay? {
        val feed = feed(feedCode)
        val rows = scored(feed, null, tripId, serviceDate)
        if (rows.isEmpty()) return null
        val trip = latest(rows)
        val zone = zoneOf(feed)
        val order = algorithmOrder(feed)
        val scoredRows = rows.map { it.first }

        val paths = trip.tripPatternId?.let { stopPaths.findByTripPatternOrdered(trip.revisionId, it) }.orEmpty()
        val names = stops.findByStopIds(trip.revisionId, paths.map { it.stopId }.distinct()).associate { it.stopId to it.stopName }
        val scheduledByIndex =
            if (hasClockSchedule(trip)) {
                scheduleTimes.findByTripOrdered(trip.revisionId, trip.id!!).associate { st ->
                    st.stopPathIndex to (st.arrivalSec ?: st.departureSec)?.let { serviceSecToInstant(serviceDate, it, zone) }
                }
            } else {
                emptyMap()
            }
        // Stops of the pattern, plus any scored index the pattern doesn't know (a revision change mid-day).
        val stopIdByIndex = paths.associate { it.stopPathIndex to it.stopId }
        val indices = (stopIdByIndex.keys + scoredRows.map { it.stopPathIndex }).toSortedSet()

        val runs =
            scoredRows
                .groupBy { it.vehicleId }
                .entries
                .sortedBy { (_, vehicleRows) -> vehicleRows.minOf { it.actualTs } }
                .map { (vehicleId, vehicleRows) ->
                    val byIndex = vehicleRows.groupBy { it.stopPathIndex }
                    TripPredictionRun(
                        vehicleId = vehicleId,
                        stops =
                            indices.map { index ->
                                val atStop = byIndex[index].orEmpty()
                                val stopId = stopIdByIndex[index] ?: ""
                                ReplayStop(
                                    stopPathIndex = index,
                                    stopId = stopId,
                                    stopName = names[stopId],
                                    scheduledArrival = scheduledByIndex[index]?.toString(),
                                    actualArrival = atStop.minOfOrNull { it.actualTs }?.toString(),
                                    predictions = predictionsAt(atStop, order),
                                )
                            },
                    )
                }
        return TripPredictionReplay(
            tripId = trip.tripId,
            routeId = trip.routeId,
            directionId = trip.directionId,
            tripHeadsign = trip.tripHeadsign,
            serviceDate = serviceDate.toString(),
            algorithms = scoredRows
                .map { it.algorithm }
                .distinct()
                .sortedWith(compareBy(order))
                .map(::api),
            horizonsSec = scoredRows.mapNotNull { it.horizonSec }.distinct().sorted(),
            runs = runs,
        )
    }

    /** The earliest scored prediction of each algorithm in each horizon at one stop. */
    private fun predictionsAt(
        rows: List<PredictionAccuracy>,
        order: (PredictionAlgorithm) -> Int,
    ): List<ReplayPrediction> =
        rows
            .groupBy { it.algorithm to it.horizonSec!! }
            .map { (_, cohort) -> cohort.minBy { it.producedAt ?: it.actualTs } }
            .sortedWith(compareBy<PredictionAccuracy> { order(it.algorithm) }.thenBy { it.horizonSec })
            .map { row ->
                ReplayPrediction(
                    algorithm = api(row.algorithm),
                    horizonSec = row.horizonSec!!,
                    predictedArrival = row.predictedTs?.toString(),
                    errorSec = row.errorSec,
                    producedAt = row.producedAt?.toString(),
                    leadSec = row.actualLeadSec,
                )
            }

    private fun errorOf(
        algorithm: PredictionAlgorithm,
        rows: List<PredictionAccuracy>,
    ): TripAlgorithmError {
        val errors = rows.mapNotNull { it.errorSec }
        return TripAlgorithmError(
            algorithm = api(algorithm),
            sampleCount = errors.size,
            meanAbsErrorSec = errors.takeIf { it.isNotEmpty() }?.map { abs(it) }?.average(),
            meanErrorSec = errors.takeIf { it.isNotEmpty() }?.average(),
        )
    }

    /**
     * Scored rows of [routeId]'s trips (or [tripId]'s) on [serviceDate]. A trip with a clock schedule
     * keeps only arrivals within its own scheduled span (widened by [EARLY_SLACK]/[LATE_SLACK]), so
     * yesterday's after-midnight run of the same trip is not mixed in.
     */
    private fun scored(
        feed: AvlFeed,
        routeId: String?,
        tripId: String?,
        serviceDate: LocalDate,
    ): List<Pair<PredictionAccuracy, Trip>> {
        val dayStart = serviceDayStart(serviceDate, zoneOf(feed))
        return accuracy
            .findScoredForTrips(feed.code, routeId, tripId, dayStart, dayStart.plus(SERVICE_DAY_SPAN))
            .filter { (row, trip) -> onServiceDay(trip, row.actualTs, dayStart) }
    }

    private fun onServiceDay(
        trip: Trip,
        actual: Instant,
        dayStart: Instant,
    ): Boolean {
        val start = trip.startTimeSec
        val end = trip.endTimeSec
        if (!hasClockSchedule(trip) || start == null || end == null) return true
        val from = dayStart.plusSeconds(start.toLong()).minus(EARLY_SLACK)
        val until = dayStart.plusSeconds(end.toLong()).plus(LATE_SLACK)
        return !actual.isBefore(from) && actual.isBefore(until)
    }

    private fun hasClockSchedule(trip: Trip) = trip.frequencyBased != true && trip.noSchedule != true

    /** The trip row of the newest revision among [rows]: its pattern and schedule describe the day best. */
    private fun latest(rows: List<Pair<PredictionAccuracy, Trip>>): Trip = rows.maxBy { (_, trip) -> trip.revisionId }.second

    /** The feed's configured algorithms first, in their configured order; any other after them. */
    private fun algorithmOrder(feed: AvlFeed): (PredictionAlgorithm) -> Int {
        val configured = feed.predictionAlgorithms
        return { a -> configured.indexOf(a).takeIf { it >= 0 } ?: (configured.size + a.ordinal) }
    }

    private fun feed(feedCode: String) = avlFeeds.findByCode(feedCode) ?: throw IllegalArgumentException("no avl feed '$feedCode'")

    private fun zoneOf(feed: AvlFeed): ZoneId =
        agencies.timezoneOf(revisionResolver.resolve(feed.gtfsFeedCode, null)) ?: ZoneId.systemDefault()

    private fun api(algorithm: PredictionAlgorithm) = ApiPredictionAlgorithm.valueOf(algorithm.name)
}
