package eu.transittrack.reports.model

import java.time.LocalDate

import eu.transittrack.avl.ingest.AvlOccupancyStatus

/**
 * One scheduled stop of one trip execution, as derived on-demand from AVL match history by
 * [eu.transittrack.reports.read.StopPassageDerivationService]. Not a table row - purely an
 * in-memory shape returned from derivation, never persisted.
 *
 * [observedSec]/[adherenceSec] are null when no GPS fix confirms this stop. A bounded crossing
 * may still be available in [estimatedArrival]; otherwise the stop is unobserved.
 *
 * [adherenceSec] is [observedSec] minus [scheduledSec], or null if either is unavailable. The
 * observed time is the timestamp of a confirming AVL position near or after the stop, not an exact arrival.
 *
 * [vehicleId] is the vehicle whose matches produced this passage's trip execution group (every
 * passage of that group shares it, including rows where [observedSec] is `null`), [direction] is the trip's own
 * `directionId` (constant across every passage of one trip execution), and [occupancyStatus] is
 * read off the specific AVL report row that produced the observed passage (`null` whenever
 * [observedSec] is `null`, or if that report carried no occupancy field). [stopName] is read off
 * the matched trip's own revision's `Stop` row for [stopId] (`null` if that GTFS feed never gave
 * the stop a name, same as [eu.transittrack.gtfs.model.Stop.stopName] itself).
 *
 * **One vehicle per scheduled trip execution**: for a trip with a clock-time schedule, derivation
 * emits at most one [StopPassage] per `(tripId, serviceDate, stopPathIndex)`. When several
 * vehicles were matched to the same trip execution, only the plausible matches (adherence within
 * the configured `match.maxEarlySec` / `match.maxLateSec` bounds, applied to every match however
 * it was matched) of the primary vehicle are used: the one with the most plausible matches, then
 * the most distinct `stopPathIndex` values, then the smallest `vehicleId`. A trip execution with no plausible match produces no passages. On
 * a vehicle swap mid-trip, the stops served by the other vehicle stay unobserved (`null`).
 * Frequency-based and unscheduled trips run several times a day, so they keep one set of passages
 * per vehicle, with every match counted whatever its adherence.
 */
data class StopPassage(
    val tripId: String,
    val routeId: String,
    val blockId: String?,
    val serviceDate: LocalDate,
    val stopId: String,
    val stopName: String?,
    val stopPathIndex: Int,
    val scheduledSec: Int?,
    val observedSec: Int?,
    val adherenceSec: Int?,
    val vehicleId: String,
    /**
     * Fleet name of [vehicleId] (e.g. the Traccar device name): the newest non-null `vehicleLabel`
     * among the AVL reports of this passage's run, or `null` if none carries one.
     */
    val vehicleLabel: String?,
    val direction: Int?,
    val occupancyStatus: AvlOccupancyStatus?,
    val source: PassageSource? = null,
    val estimatedArrival: EstimatedArrival? = null,
)

/** Time bounds for a stop crossing inferred between two AVL positions. */
data class EstimatedArrival(
    val startSec: Int,
    val endSec: Int,
    val before: PassageSource,
    val after: PassageSource,
    val adherenceStartSec: Int?,
    val adherenceEndSec: Int?,
)

/** The actual AVL fix selected for a passage and its persisted spatial match. */
data class PassageSource(
    val reportId: String,
    val matchId: String,
    val timestamp: String,
    val localDate: String,
    val latitude: Double,
    val longitude: Double,
    val snappedLatitude: Double,
    val snappedLongitude: Double,
    val stopPathIndex: Int,
    val distanceAlongTripM: Double,
    val deviationM: Double,
    val revisionId: String,
)

/**
 * Route-level schedule adherence aggregate over a date range, computed by
 * [eu.transittrack.reports.read.AdherenceReadService] from [StopPassage.adherenceSec] samples
 * (excluding the `null` ones - see [StopPassage]'s KDoc). [sampleCount] is the number of non-null
 * samples a route had; a route with zero samples produces no summary at all rather than a
 * divide-by-zero or NaN result.
 */
data class RouteAdherenceSummary(
    val routeId: String,
    val routeShortName: String?,
    val sampleCount: Int,
    val meanAdherenceSec: Double,
    val onTimePct: Double,
)

/**
 * Trip-execution-level schedule adherence aggregate (one [TripAdherenceSummary] per
 * `(tripId, serviceDate)`), computed the same way as [RouteAdherenceSummary] but grouped more
 * finely. See [RouteAdherenceSummary]'s KDoc for the sample-exclusion and zero-sample behavior.
 */
data class TripAdherenceSummary(
    val tripId: String,
    val routeId: String,
    val serviceDate: LocalDate,
    val sampleCount: Int,
    val meanAdherenceSec: Double,
    val onTimePct: Double,
    val blockId: String? = null,
)

/** Block-level schedule adherence aggregate over a date range, computed like [TripAdherenceSummary]. */
data class BlockAdherenceSummary(
    val blockId: String,
    val routeIds: List<String>,
    val tripCount: Int,
    val sampleCount: Int,
    val meanAdherenceSec: Double,
    val onTimePct: Double,
)
