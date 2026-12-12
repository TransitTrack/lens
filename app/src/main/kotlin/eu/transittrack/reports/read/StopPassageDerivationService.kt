package eu.transittrack.reports.read

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.AvlProperties
import eu.transittrack.avl.ingest.AvlOccupancyStatus
import eu.transittrack.avl.match.AvlMatchContextFactory
import eu.transittrack.avl.match.TemporalMatcher
import eu.transittrack.avl.match.inferServiceDate
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.AvlReportRowRepository
import eu.transittrack.avl.model.VehicleMatch
import eu.transittrack.avl.model.VehicleMatchRepository
import eu.transittrack.geo.Point
import eu.transittrack.gtfs.model.Stop
import eu.transittrack.gtfs.model.StopRepository
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.read.RevisionResolver
import eu.transittrack.reports.model.EstimatedArrival
import eu.transittrack.reports.model.PassageSource
import eu.transittrack.reports.model.StopPassage
import eu.transittrack.schedule.model.BlockRepository
import eu.transittrack.schedule.model.BlockTripRepository
import eu.transittrack.schedule.model.ScheduleTime
import eu.transittrack.schedule.model.ScheduleTimeRepository
import eu.transittrack.schedule.model.StopPath
import eu.transittrack.schedule.model.StopPathRepository

/**
 * How close (in metres) a match's `distanceAlongTripM` must be to a pattern's total shape length to
 * count as having reached the pattern's FINAL scheduled stop. `SpatialMatcher.stopPathIndexAt`
 * clamps its returned index to the last stop-path index, so the terminal stop can never be confirmed
 * by the strict `stopPathIndex > lastIndex` rule used for every other stop - this distance-based
 * check is the substitute for that one stop. Sized similarly to [eu.transittrack.avl.AvlProperties]'s
 * `Match.backtrackToleranceM`/`maxDeviationM` (tens of metres) to absorb ordinary GPS/shape-
 * projection noise without masking a vehicle that genuinely stopped short of the final stop.
 */
private const val TERMINAL_STOP_TOLERANCE_M = 20.0
private const val STOP_PROXIMITY_M = 50.0
private const val MAX_ESTIMATE_GAP_SEC = 300L

/** How far behind a match two later positions must be to show that match was on the wrong branch. */
private const val WRONG_BRANCH_BEHIND_M = 300.0

/** How long after a match later positions are looked at to judge whether it was on the wrong branch. */
private const val WRONG_BRANCH_WINDOW_SEC = 900L

/** Ids per `IN (...)` list, well under Postgres's 65,535 bind parameters. */
private const val BATCH = 10_000

/** One vehicle's share of one trip execution: `(tripRowId, serviceDate, vehicleId)`. */
private typealias VehicleRunKey = Triple<Long, LocalDate, String>

/**
 * Derives per-stop schedule adherence ("stop passages") from persisted AVL [VehicleMatch] history
 * - on demand, per query, with no new persisted table. For every scheduled stop of every trip
 * execution in the requested window, this reports whether the vehicle arrived on time, early,
 * late, or never reached that stop at all (`observedSec`/`adherenceSec` both `null`).
 *
 * Stop adherence is the selected observation's service time minus the stop's scheduled time.
 * The live match's interpolated adherence is used only to reject implausible matches.
 *
 * **One plausible vehicle per trip execution**: feeds without trip descriptors can briefly match a
 * stray vehicle to a trip, so a trip execution `(tripRowId, serviceDate)` may carry matches from
 * several vehicles. Only plausible matches are used ([isPlausible]: within the configured
 * `transittrack.avl.match.max-early-sec` / `max-late-sec` bounds, the same values the inference
 * matcher uses, applied here to every match regardless of how it was matched, so
 * descriptor-matched observations beyond them - typically layover pings far before departure -
 * are excluded from reports too), and, for a trip with a clock-time schedule, only
 * the primary vehicle's ([primaryOf]): most plausible matches, then most distinct `stopPathIndex`
 * values, then the smallest `vehicleId`. A trip execution with no plausible match produces no
 * passages at all. Frequency-based and unscheduled trips ([hasClockSchedule]) are exempt from both
 * rules: they run several times a day, so every vehicle group is kept.
 *
 * Known Phase 1 limitations (not bugs - deliberately out of scope for this task):
 * - **Cross-midnight trips**: a trip execution is grouped by its *inferred* `serviceDate`
 *   ([inferServiceDate]), and the final result is filtered to `[startDate, endDate]` by that same
 *   service date - with no stitching across the midnight boundary and no widening of the
 *   underlying match-fetch window by trip duration. A stop whose actual ping timestamp falls on
 *   the "other side" of midnight from its trip's inferred service date can therefore come back as
 *   unreached (`null`) instead of populated when queried right at a range boundary. That is a
 *   missing-data outcome, not a corrupted one, and deep overnight-trip handling is a non-goal of
 *   this phase. For the same reason the primary vehicle is chosen from the matches inside the
 *   query's fetch window, so for a run spanning midnight two queries with different date ranges can
 *   pick different primaries.
 * - **Frequency-based trips**: a single `trip_row_id` that runs multiple times in a day (GTFS
 *   `frequencies.txt`) is only partly handled: it keeps one group per vehicle (exempt from the
 *   one-vehicle rule above), which separates re-runs served by different vehicles, but two runs
 *   of the same frequency-based trip by the *same* vehicle on the same day still collapse into one
 *   group (each run is cleaned on its own, but the first run's observation wins at every stop),
 *   and a stray vehicle briefly matched to such a trip is not dropped. Their stored schedule is the
 *   template run starting at 0, so their passages carry no adherence. Not addressed in Phase 1.
 * - Historical matches use their own trip revision for filtering and schedule/stop-path lookups.
 */
@Service
@ConditionalOnRole(Role.API)
class StopPassageDerivationService(
    private val avlFeeds: AvlFeedRepository,
    private val vehicleMatches: VehicleMatchRepository,
    private val avlReports: AvlReportRowRepository,
    private val trips: TripRepository,
    private val scheduleTimes: ScheduleTimeRepository,
    private val stopPaths: StopPathRepository,
    private val stops: StopRepository,
    private val blocks: BlockRepository,
    private val blockTrips: BlockTripRepository,
    private val revisionResolver: RevisionResolver,
    private val matchContextFactory: AvlMatchContextFactory,
    private val props: AvlProperties,
) {
    fun derive(
        feedCode: String,
        startDate: LocalDate,
        endDate: LocalDate,
        routeId: String? = null,
        tripId: String? = null,
    ): List<StopPassage> {
        val feed = avlFeeds.findByCode(feedCode) ?: throw IllegalArgumentException("no avl feed '$feedCode'")
        val zone = matchContextFactory.open(feed)?.zone ?: ZoneId.systemDefault()
        val revisionId = revisionResolver.resolve(feed.gtfsFeedCode, null)

        val from: Instant = startDate.atStartOfDay(zone).toInstant()
        val until: Instant = endDate.plusDays(1).atStartOfDay(zone).toInstant()

        val matches: List<VehicleMatch> =
            when {
                tripId != null || routeId != null -> {
                    vehicleMatches.findForTripOrRouteInWindow(feedCode, tripId, routeId, from, until)
                }

                else -> {
                    vehicleMatches.findInWindow(feedCode, from, until)
                }
            }
        if (matches.isEmpty()) {
            if (tripId != null && trips.findByTripId(revisionId, tripId) == null) {
                throw IllegalArgumentException("no trip '$tripId' in revision $revisionId")
            }
            if (tripId == null && routeId != null && trips.findByRouteId(revisionId, routeId).isEmpty()) {
                throw IllegalArgumentException("no route '$routeId' in revision $revisionId")
            }
            return emptyList()
        }

        // A trip-scoped fetch omits assignments to other trips. Those assignments are needed to
        // detect a gap before a vehicle returns, rather than fabricating a passage at that return.
        val vehicleHistory =
            if (tripId == null && routeId == null) {
                matches
            } else {
                matches
                    .map { it.vehicleId }
                    .distinct()
                    .chunked(5_000)
                    .flatMap { vehicleMatches.findForVehiclesInWindow(feedCode, it, from, until) }
            }
        val timelineByVehicle = vehicleHistory.groupBy { it.vehicleId }.mapValues { (_, history) -> VehicleTimeline(history) }

        // Chunked to stay well under Postgres's ~65,535 bind-parameter limit: at realistic AVL
        // polling volume (and the 14-day retention window this feature relies on), an unscoped or
        // multi-day route-wide query can easily produce well over 65,535 distinct avlReportIds.
        val reportsById =
            matches
                .map { it.avlReportId }
                .distinct()
                .chunked(20_000)
                .flatMap { avlReports.findAllById(it) }
                .associateBy { it.id }

        val tripsById =
            matches
                .map { it.tripRowId }
                .distinct()
                .chunked(20_000)
                .flatMap { trips.findAllById(it) }
                .associateBy { it.id!! }

        val resolved =
            matches.mapNotNull { match ->
                val report = reportsById[match.avlReportId] ?: return@mapNotNull null
                val trip = tripsById[match.tripRowId] ?: return@mapNotNull null
                if (!isPlausible(match, trip)) return@mapNotNull null
                val serviceDate = inferServiceDate(report, trip.startTimeSec, zone)
                ResolvedMatch(match, trip, serviceDate)
            }

        val reference = loadReference(resolved.map { it.trip }.distinctBy { it.id!! })

        // The trip's GTFS block_id, else the block derivation put it in: feeds that omit block_id
        // still get inferred blocks, and block reports group by them.
        fun blockIdOf(trip: Trip): String? = trip.blockId ?: reference.inferredBlockIds[trip.id!!]

        return resolved
            .groupBy { Triple(it.trip.id!!, it.serviceDate, it.match.vehicleId) }
            .entries
            .groupBy { (key, _) -> key.first to key.second }
            .values
            .flatMap { groups ->
                // Every group of one trip execution shares its trip.
                val trip = groups
                    .first()
                    .value
                    .first()
                    .trip
                if (hasClockSchedule(trip)) listOf(primaryOf(groups)) else groups
            }.flatMap { (key, group) ->
                val (tripRowId, serviceDate, vehicleId) = key
                val trip = group.first().trip
                val tripPatternId = trip.tripPatternId ?: return@flatMap emptyList()

                // Use this group's own trip's revision for the schedule/stop-path lookups, not the
                // feed's globally-resolved *current* revision: a historical match within the AVL
                // retention window may belong to a trip from an older revision (if the active
                // revision has since changed), and looking it up under the current revision would
                // silently return zero rows instead of the real schedule/pattern shape it was
                // actually matched under.
                val schedule = reference.schedules[tripRowId].orEmpty()
                val paths = reference.stopPaths[tripPatternId].orEmpty()
                val stopIdByIndex = paths.associate { it.stopPathIndex to it.stopId }
                val stopById = reference.stops[trip.revisionId].orEmpty()

                val plausibleProgress = mutableListOf<VehicleMatch>()
                for (match in group.map { it.match }.sortedBy { it.ts }) {
                    val previous = plausibleProgress.lastOrNull()
                    if (previous != null) {
                        val elapsed = Duration.between(previous.ts, match.ts).toMillis() / 1000.0
                        val maxProgress = props.match.progressToleranceM + elapsed * props.match.maxProgressSpeedMps
                        if (elapsed >= 0 && match.distanceAlongTripM - previous.distanceAlongTripM > maxProgress) continue
                    }
                    plausibleProgress.add(match)
                }
                // A frequency-based or unscheduled trip can be run again by the same vehicle the
                // same day: the next run's start must not count as positions behind the last run.
                val runs = if (hasClockSchedule(trip)) listOf(plausibleProgress) else splitAtRestarts(plausibleProgress)
                val cleanedMatches = runs.flatMap(::withoutWrongBranch)
                var previousMatch: VehicleMatch? = null
                var uncertainSegment: Int? = null
                val timeline = timelineByVehicle[vehicleId]

                fun assignedElsewhere(
                    after: Instant,
                    before: Instant,
                ) = timeline?.assignedElsewhereBetween(tripRowId, after, before) == true
                val sortedMatches = cleanedMatches.filter { match ->
                    val previous = previousMatch
                    if (previous != null && assignedElsewhere(previous.ts, match.ts)) {
                        uncertainSegment = match.stopPathIndex
                    }
                    previousMatch = match
                    val uncertain = uncertainSegment
                    if (uncertain != null && match.stopPathIndex > uncertain) uncertainSegment = null
                    uncertainSegment == null
                }
                if (sortedMatches.isEmpty()) return@flatMap emptyList()
                // The fleet name can change mid-run (e.g. a renamed Traccar device): the newest one wins.
                val vehicleLabel =
                    group
                        .mapNotNull { reportsById[it.match.avlReportId] }
                        .filter { it.vehicleLabel != null }
                        .maxByOrNull { it.ts }
                        ?.vehicleLabel

                // A match in segment j confirms the vehicle has reached stop j-1. Only use
                // that immediately following segment: a jump over several segments cannot tell
                // when the skipped stops were reached. Stops before coverage remain unobserved.
                val minObservedStopPathIndex = sortedMatches.first().stopPathIndex

                // The terminal segment is clamped, so reaching the final stop also requires a
                // position close to the pattern's end.
                val lastStopPathIndex = paths.maxOfOrNull { it.stopPathIndex }
                val totalLengthM = paths.sumOf { it.lengthM }

                fun sourceOf(match: VehicleMatch): PassageSource? =
                    reportsById[match.avlReportId]?.let { report ->
                        PassageSource(
                            reportId = match.avlReportId.toString(), matchId = match.id.toString(), timestamp = match.ts.toString(),
                            localDate = match.ts
                                .atZone(zone)
                                .toLocalDate()
                                .toString(),
                            latitude = report.lat, longitude = report.lon,
                            snappedLatitude = match.snappedLat, snappedLongitude = match.snappedLon, stopPathIndex = match.stopPathIndex,
                            distanceAlongTripM = match.distanceAlongTripM, deviationM = match.deviationM,
                            revisionId = match.revisionId
                                .toString(),
                        )
                    }

                schedule.map { scheduleTime ->
                    val isTerminalStop = lastStopPathIndex != null && scheduleTime.stopPathIndex == lastStopPathIndex
                    val stopId = stopIdByIndex[scheduleTime.stopPathIndex] ?: ""
                    val stop = stopById[stopId]

                    fun nearStop(match: VehicleMatch): Boolean {
                        val lat = stop?.stopLat ?: return false
                        val lon = stop.stopLon ?: return false
                        val report = reportsById[match.avlReportId] ?: return false
                        return Point(report.lat, report.lon).distance(Point(lat, lon)) <= STOP_PROXIMITY_M
                    }
                    val observedMatch =
                        if (scheduleTime.stopPathIndex < minObservedStopPathIndex - 1) {
                            null
                        } else if (isTerminalStop) {
                            sortedMatches.firstOrNull {
                                it.stopPathIndex > scheduleTime.stopPathIndex ||
                                    (
                                        it.stopPathIndex == scheduleTime.stopPathIndex &&
                                            (
                                                totalLengthM - it.distanceAlongTripM <= TERMINAL_STOP_TOLERANCE_M ||
                                                    (totalLengthM - it.distanceAlongTripM <= STOP_PROXIMITY_M && nearStop(it))
                                            )
                                    )
                            }
                        } else {
                            sortedMatches.firstOrNull { it.stopPathIndex == scheduleTime.stopPathIndex + 1 }
                                ?: sortedMatches.firstOrNull { it.stopPathIndex == scheduleTime.stopPathIndex && nearStop(it) }
                        }
                    val observedSec = observedMatch?.let { TemporalMatcher.toServiceSeconds(it.ts, zone, serviceDate) }
                    val scheduledSec = scheduleTime.arrivalSec ?: scheduleTime.departureSec
                    // A frequency-based or unscheduled trip's schedule is its template run from 0,
                    // not clock time: there is nothing to measure adherence against.
                    val adherenceBaseSec = scheduledSec?.takeIf { hasClockSchedule(trip) }
                    val stopAlongM = paths.filter { it.stopPathIndex <= scheduleTime.stopPathIndex }.sumOf { it.lengthM }
                    val interval = if (observedMatch != null) {
                        null
                    } else {
                        sortedMatches.windowed(2).firstNotNullOfOrNull { (before, after) ->
                            val gap = Duration.between(before.ts, after.ts).seconds
                            val crossed = before.stopPathIndex <= scheduleTime.stopPathIndex &&
                                after.stopPathIndex > scheduleTime.stopPathIndex &&
                                before.distanceAlongTripM < stopAlongM &&
                                after.distanceAlongTripM >= stopAlongM
                            val otherTrip = assignedElsewhere(before.ts, after.ts)
                            if (!crossed || gap !in 1..MAX_ESTIMATE_GAP_SEC || otherTrip) return@firstNotNullOfOrNull null
                            val start = TemporalMatcher.toServiceSeconds(before.ts, zone, serviceDate)
                            val end = TemporalMatcher.toServiceSeconds(after.ts, zone, serviceDate)
                            val beforeSource = sourceOf(before) ?: return@firstNotNullOfOrNull null
                            val afterSource = sourceOf(after) ?: return@firstNotNullOfOrNull null
                            if (end <= start) {
                                null
                            } else {
                                EstimatedArrival(
                                    start, end, beforeSource, afterSource,
                                    adherenceBaseSec?.let { start - it }, adherenceBaseSec?.let { end - it },
                                )
                            }
                        }
                    }
                    StopPassage(
                        tripId = trip.tripId,
                        routeId = trip.routeId,
                        blockId = blockIdOf(trip),
                        serviceDate = serviceDate,
                        stopId = stopId,
                        stopName = stop?.stopName,
                        stopPathIndex = scheduleTime.stopPathIndex,
                        scheduledSec = scheduledSec,
                        observedSec = observedSec,
                        adherenceSec = if (observedSec != null && adherenceBaseSec != null) observedSec - adherenceBaseSec else null,
                        vehicleId = vehicleId,
                        vehicleLabel = vehicleLabel,
                        direction = trip.directionId,
                        occupancyStatus =
                            observedMatch?.let { reportsById[it.avlReportId]?.occupancyStatus }?.let {
                                runCatching { AvlOccupancyStatus.entries[it] }.getOrNull()
                            },
                        source = observedMatch?.let(::sourceOf),
                        estimatedArrival = interval,
                    )
                }
            }
            // Groups are keyed by *inferred* serviceDate, which for a cross-midnight trip can fall
            // just outside the requested range even though its matches were fetched inside the
            // ts-based AVL window above - filter the final result back down to the requested
            // calendar-date range so such a group never leaks into an adjacent day's query.
            .filter { it.serviceDate >= startDate && it.serviceDate <= endDate }
    }

    /**
     * [matches] (in time order) cut into one list per run: a new run starts when the vehicle is back
     * in the pattern's first segment, before its second stop, well behind where it was.
     */
    private fun splitAtRestarts(matches: List<VehicleMatch>): List<List<VehicleMatch>> {
        val runs = mutableListOf<MutableList<VehicleMatch>>()
        for (match in matches) {
            val previous = runs.lastOrNull()?.lastOrNull()
            val restart = previous != null &&
                match.stopPathIndex <= 1 &&
                match.distanceAlongTripM < previous.distanceAlongTripM - WRONG_BRANCH_BEHIND_M
            if (previous == null || restart) runs.add(mutableListOf())
            runs.last().add(match)
        }
        return runs
    }

    /**
     * [run] (in time order) without matches projected onto the wrong branch. Older persisted matches
     * may have snapped to a later branch after a long gap, so speed alone cannot disprove them. Two
     * consecutive later positions substantially behind a match corroborate a wrong projection.
     */
    private fun withoutWrongBranch(run: List<VehicleMatch>): List<VehicleMatch> =
        run.filterIndexed { index, candidate ->
            var consecutiveBehind = 0
            for (later in run.subList(index + 1, run.size)) {
                if (Duration.between(candidate.ts, later.ts).seconds > WRONG_BRANCH_WINDOW_SEC) break
                consecutiveBehind =
                    if (later.distanceAlongTripM < candidate.distanceAlongTripM - WRONG_BRANCH_BEHIND_M) consecutiveBehind + 1 else 0
                if (consecutiveBehind >= 2) break
            }
            consecutiveBehind < 2
        }

    /** One AVL match, with its trip and the service date of the trip execution it belongs to. */
    private data class ResolvedMatch(
        val match: VehicleMatch,
        val trip: Trip,
        val serviceDate: LocalDate,
    )

    /** Schedules, stop paths, stops and inferred block ids of [trips], keyed for [derive]'s lookups. */
    private class Reference(
        /** Trip row id to its schedule, in stop-path order. */
        val schedules: Map<Long, List<ScheduleTime>>,
        /** Trip pattern id to its stop paths, in path order. */
        val stopPaths: Map<Long, List<StopPath>>,
        /** Revision id to the stops on the loaded patterns, by stop id. */
        val stops: Map<Long, Map<String, Stop>>,
        /** Trip row id to the block the block derivation put it in, for trips without a GTFS block_id. */
        val inferredBlockIds: Map<Long, String>,
    )

    /**
     * Loads everything [derive] needs about [trips] in a few batched queries per revision (each trip's
     * own revision: a historical match may belong to an older one), instead of a handful per trip.
     */
    private fun loadReference(trips: List<Trip>): Reference {
        val schedules = HashMap<Long, MutableList<ScheduleTime>>()
        val paths = HashMap<Long, MutableList<StopPath>>()
        val stopsByRevision = HashMap<Long, Map<String, Stop>>()
        val inferredBlockIds = HashMap<Long, String>()
        for ((revisionId, revisionTrips) in trips.groupBy { it.revisionId }) {
            revisionTrips.map { it.id!! }.chunked(BATCH).forEach { ids ->
                scheduleTimes.findByTripsOrdered(revisionId, ids).groupByTo(schedules) { it.tripId }
            }
            val patternIds = revisionTrips.mapNotNull { it.tripPatternId }.distinct()
            val revisionPaths = patternIds.chunked(BATCH).flatMap { stopPaths.findByTripPatternsOrdered(revisionId, it) }
            revisionPaths.groupByTo(paths) { it.tripPatternId }
            stopsByRevision[revisionId] =
                revisionPaths
                    .map { it.stopId }
                    .distinct()
                    .chunked(BATCH)
                    .flatMap { stops.findByStopIds(revisionId, it) }
                    .associateBy { it.stopId }
            val blockRowByTrip =
                revisionTrips
                    .filter { it.blockId == null }
                    .map { it.id!! }
                    .chunked(BATCH)
                    .flatMap { blockTrips.findByTripIds(revisionId, it) }
                    .associate { it.tripId to it.blockId }
            val blockIdByRow =
                blockRowByTrip.values
                    .distinct()
                    .chunked(BATCH)
                    .flatMap { blocks.findAllById(it) }
                    .associate { it.id!! to it.blockId }
            blockRowByTrip.forEach { (tripRowId, blockRowId) -> blockIdByRow[blockRowId]?.let { inferredBlockIds[tripRowId] = it } }
        }
        return Reference(schedules, paths, stopsByRevision, inferredBlockIds)
    }

    /**
     * Whether [match] is plausibly a vehicle running [trip]: always for frequency-based and
     * unscheduled trips (they have no clock-time schedule to be off), otherwise only when its
     * adherence is known and within `[-match.maxEarlySec, match.maxLateSec]` - the same configured
     * values the inference matcher uses, applied to every match whatever matcher produced it.
     */
    private fun isPlausible(
        match: VehicleMatch,
        trip: Trip,
    ): Boolean {
        if (!hasClockSchedule(trip)) return true
        val adherence = match.scheduleAdherenceSec ?: return false
        return adherence >= -props.match.maxEarlySec && adherence <= props.match.maxLateSec
    }

    /**
     * Whether [trip] has a clock-time schedule: not frequency-based and not unscheduled. Only such a
     * trip runs once per service date, so only its trip execution is reduced to one vehicle; a
     * frequency-based or unscheduled trip legitimately runs several times a day, usually on
     * different vehicles, and every one of those vehicle groups is kept.
     */
    private fun hasClockSchedule(trip: Trip): Boolean = trip.frequencyBased != true && trip.noSchedule != true

    /**
     * The primary vehicle's group among one scheduled trip execution's per-vehicle [groups] (all
     * plausible matches): the most matches, then the most distinct `stopPathIndex` values, then the smallest
     * `vehicleId` (string order), so the choice never depends on row order.
     */
    private fun primaryOf(groups: List<Map.Entry<VehicleRunKey, List<ResolvedMatch>>>): Map.Entry<VehicleRunKey, List<ResolvedMatch>> =
        groups.minWith(
            compareByDescending<Map.Entry<VehicleRunKey, List<ResolvedMatch>>> { it.value.size }
                .thenByDescending { group ->
                    group.value
                        .map { it.match.stopPathIndex }
                        .distinct()
                        .size
                }.thenBy { it.key.third },
        )
}

/**
 * One vehicle's matches in time order, answering whether it was assigned to another trip
 * between two instants in `O(log n)`, so a feed-wide query doesn't rescan its whole history
 * for every pair of matches.
 */
internal class VehicleTimeline(
    history: List<VehicleMatch>,
) {
    private val sorted = history.sortedBy { it.ts }
    private val ts = Array(sorted.size) { sorted[it].ts }
    private val tripRowIds = LongArray(sorted.size) { sorted[it].tripRowId }

    /** For each index, the first index at or after it whose trip differs from that index's trip. */
    private val nextOtherTrip =
        IntArray(sorted.size).also { next ->
            for (i in sorted.indices.reversed()) {
                next[i] = if (i + 1 < sorted.size && tripRowIds[i + 1] == tripRowIds[i]) next[i + 1] else i + 1
            }
        }

    /** Whether a match on a trip other than [tripRowId] lies strictly between [after] and [before]. */
    fun assignedElsewhereBetween(
        tripRowId: Long,
        after: Instant,
        before: Instant,
    ): Boolean {
        val first = firstIndexWhere { it > after }
        val end = firstIndexWhere { it >= before }
        if (first >= end) return false
        if (tripRowIds[first] != tripRowId) return true
        return nextOtherTrip[first] < end
    }

    /** The first index whose timestamp satisfies [reached], a predicate monotone in time. */
    private inline fun firstIndexWhere(reached: (Instant) -> Boolean): Int {
        var lo = 0
        var hi = ts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (reached(ts[mid])) hi = mid else lo = mid + 1
        }
        return lo
    }
}
