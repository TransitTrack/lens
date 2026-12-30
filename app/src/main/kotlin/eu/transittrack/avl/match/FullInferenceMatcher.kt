package eu.transittrack.avl.match

import java.time.Duration
import java.time.LocalDate
import kotlin.math.abs

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

import eu.transittrack.avl.AvlProperties
import eu.transittrack.geo.Point
import eu.transittrack.gtfs.model.Trip

/**
 * Matcher for feeds without trusted descriptors: every derived trip active on the inferred service
 * date whose window and pattern extent bracket the report is projected, scored by [MatchScorer], and
 * the best-scoring candidate wins — with a hysteresis margin protecting the incumbent trip.
 *
 * A report that names its route (`descRouteId`) only competes among that route's trips, unless
 * `match.releaseDescriptorRouteAfterFailures` is set and the vehicle has failed that many times in
 * a row. Without that, a vehicle briefly off its own route's shape (a terminal loop, a depot) would
 * be put on whichever other route runs nearby, and continuity would then keep it there.
 *
 * A scheduled trip another vehicle holds (see [TripClaims]) is offered only to a vehicle clearly
 * closer to its schedule (`match.takeoverMarginSec`), so vehicles don't pile up on one trip. So is a
 * trip another vehicle has already served to its end: a vehicle passing along its route later, on
 * the way to the depot or to another trip, isn't running it a second time.
 *
 * Moving a vehicle off a trip it can still be running (`match.switchConfirmations`) or onto a trip
 * another vehicle holds (`match.takeoverConfirmations`) takes that many consecutive observations;
 * both are counted on the same reports, and while either is pending the vehicle stays on its
 * incumbent trip when that is still eligible. Handing over to the next trip of the block, or off a
 * trip the vehicle has finished, is not a switch to confirm.
 */
@Component
class FullInferenceMatcher(
    private val spatial: SpatialMatcher,
    private val scorer: MatchScorer,
    props: AvlProperties,
    private val confirmations: MatchConfirmations = MatchConfirmations(),
) : VehicleMatcher {
    private companion object {
        /** GPS noise can project a vehicle standing at the first stop a few metres past it. */
        const val AT_FIRST_STOP_RADIUS_M = 30.0

        /** Continuity of the vehicle's previous trip itself. */
        const val SAME_TRIP_CONTINUITY = 1.0

        /** Continuity of the trip that follows the previous one in its block. */
        const val NEXT_BLOCK_TRIP_CONTINUITY = 0.5

        /** Continuity of another trip on the previous trip's route, in the same direction. */
        const val SAME_ROUTE_CONTINUITY = 0.3
    }

    private val cfg = props.match
    private val log = LoggerFactory.getLogger(javaClass)
    override val mode = AvlAssignmentMode.FULL_INFERENCE

    override fun match(
        report: AvlReportView,
        prev: VehicleStateView?,
        ctx: MatchContext,
        claims: TripClaims,
    ): MatchOutcome {
        val point = Point(report.lat, report.lon)

        fun rejected(
            trip: Trip,
            reason: String,
        ) {
            log.debug(
                "avl decision feed={} vehicle={} report={} trip={} rejected={}",
                report.feedCode, report.vehicleId, report.id, trip.tripId, reason,
            )
        }

        // 1. service date: descriptor startDate wins; else report ts local date (no trip yet).
        val serviceDate = report.descStartDate ?: report.ts.atZone(ctx.zone).toLocalDate()
        val serviceIds = ctx.activeServiceIds(serviceDate)
        if (serviceIds.isEmpty()) {
            log.debug("avl decision feed={} vehicle={} report={} rejected=no_active_service", report.feedCode, report.vehicleId, report.id)
            confirmations.clear(report, "takeover")
            confirmations.clear(report, "switch")
            return MatchOutcome.Failed
        }
        val actualServiceSec = TemporalMatcher.toServiceSeconds(report.ts, ctx.zone, serviceDate)

        // 2. candidate trips: derived, active service (on the descriptor's route, when it names one),
        //    ts within [start-lead, end+slack], extent near the point.
        val routeId = descriptorRoute(report, prev)
        val descTrip = report.descTripId?.let { ctx.tripByGtfsId(it) }?.takeIf { routeId == null || it.routeId == routeId }
        val pool = if (routeId != null) ctx.candidateTripsForRoute(routeId, serviceIds) else ctx.candidateTrips(serviceIds)
        val candidates =
            (pool + listOfNotNull(descTrip))
                .distinctBy { it.id }
                .filter { t ->
                    val pid = t.tripPatternId ?: return@filter false
                    val start = t.startTimeSec ?: return@filter false
                    val end = t.endTimeSec ?: return@filter false
                    actualServiceSec in (start - cfg.candidateLeadSec)..(end + cfg.candidateTimeSlackSec) &&
                        ctx.patternExtentWithin(pid, point, cfg.maxDeviationM)
                }
        if (candidates.isEmpty()) {
            log.debug("avl decision feed={} vehicle={} report={} rejected=no_candidates", report.feedCode, report.vehicleId, report.id)
            confirmations.clear(report, "takeover")
            confirmations.clear(report, "switch")
            return MatchOutcome.Failed
        }

        // 3. spatial + temporal + score each candidate
        data class Scored(
            val trip: Trip,
            val geom: PatternGeometry,
            val sm: SpatialMatch,
            val adherence: Int?,
            val score: Double,
            val holder: TripClaim?,
        )

        val nextBlockTripId = nextBlockTripOf(prev, ctx)
        val continuityOf = continuityFrom(prev, ctx, nextBlockTripId)
        var prevFinished = false
        val scored =
            candidates.mapNotNull { t ->
                val geom = ctx.patternGeometry(t.tripPatternId!!) ?: return@mapNotNull null
                val minAlong = prev?.takeIf { it.tripRowId == t.id }?.distanceAlongTripM

                // spatial matching
                val sm = spatial.match(geom, point, minAlong, maxReachableAlong(prev, t.id, report.ts, cfg))
                    ?: return@mapNotNull null.also { rejected(t, "spatial") }

                val schedule = ctx.scheduleOf(t.id!!)
                if (missedDeparture(t, geom, sm, schedule, actualServiceSec)) {
                    rejected(t, "missed_departure")
                    return@mapNotNull null
                }
                if (finishedTrip(t, geom, sm, prev, actualServiceSec)) {
                    if (t.id == prev?.tripRowId) prevFinished = true
                    rejected(t, "finished_trip")
                    return@mapNotNull null
                }

                // temporal matching
                val raw =
                    TemporalMatcher.rawAdherenceSec(
                        schedule,
                        geom.stopPathCumM,
                        sm.distanceAlongTripM,
                        actualServiceSec,
                        t.noSchedule == true,
                        geom.line.lengthM,
                    )
                if (implausible(t, raw)) return@mapNotNull null.also { rejected(t, "schedule_bounds") }
                val adherence = raw?.takeIf { abs(it) <= TemporalMatcher.MAX_ABS_ADHERENCE_SEC }
                if (alreadyServed(t, adherence, report, prev, schedule, serviceDate, ctx, claims)) {
                    rejected(t, "already_served")
                    return@mapNotNull null
                }
                val holder = if (t.noSchedule == true || t.frequencyBased == true) {
                    null
                } else {
                    claims.holderOf(t.id!!, report.vehicleId, report.ts)
                }
                if (holder != null && !takesOver(adherence, holder.scheduleAdherenceSec)) {
                    log.debug(
                        "avl claim feed={} vehicle={} report={} at={} trip={} holder={} candidate_adherence={} holder_adherence={} margin={}",
                        report.feedCode, report.vehicleId, report.id, report.ts, t.tripId, holder.vehicleId,
                        adherence, holder.scheduleAdherenceSec, cfg.takeoverMarginSec,
                    )
                    return@mapNotNull null
                }
                val continuity = continuityOf(t)
                val score = scorer.score(sm.deviationM, report.bearing, sm.heading, adherence, continuity)
                log.debug(
                    "avl candidate feed={} vehicle={} report={} trip={} score={} deviation={} adherence={} continuity={} holder={}",
                    report.feedCode, report.vehicleId, report.id, t.tripId, score, sm.deviationM, adherence, continuity, holder?.vehicleId,
                )
                Scored(t, geom, sm, adherence, score, holder)
            }

        if (scored.isEmpty()) {
            log.debug(
                "avl decision feed={} vehicle={} report={} at={} rejected=no_eligible_candidates",
                report.feedCode, report.vehicleId, report.id, report.ts,
            )
            confirmations.clear(report, "takeover")
            confirmations.clear(report, "switch")
            return MatchOutcome.Failed
        }

        // 4. pick best; re-assignment hysteresis
        val incumbent = prev?.tripRowId?.let { id -> scored.firstOrNull { it.trip.id == id } }
        val best = scored.maxBy { it.score }
        val proposed =
            if (incumbent != null && best !== incumbent && best.score < incumbent.score + cfg.reassignHysteresis) incumbent else best
        var chosen = proposed

        fun confirmed(
            kind: String,
            candidate: Scored,
            holder: String?,
            required: Int,
        ): Boolean {
            val count = confirmations.observe(
                report, kind, candidate.trip.id!!, holder, candidate.sm.distanceAlongTripM,
                required.coerceAtLeast(1), cfg.confirmationMaxGapSec, cfg.progressToleranceM, cfg.maxProgressSpeedMps,
            )
            log.debug(
                "avl decision feed={} vehicle={} report={} trip={} transition={} holder={} confirmations={}/{}",
                report.feedCode, report.vehicleId, report.id, candidate.trip.tripId, kind, holder, count, required,
            )
            return count >= required.coerceAtLeast(1)
        }

        // 5. confirmations. A switch away from a trip the vehicle can no longer be running (finished,
        //    or handed over to the next trip of its block) is an ordinary handoff, not a switch.
        val isSwitch = prev?.tripRowId != null &&
            proposed.trip.id != prev.tripRowId &&
            Duration.between(prev.reportTs, report.ts).seconds in 0..cfg.claimMaxAgeSec.toLong()
        val handoff = isSwitch && incumbent == null && (prevFinished || proposed.trip.id == nextBlockTripId)
        val switchPending = if (isSwitch && !handoff) {
            !confirmed("switch", proposed, prev!!.tripRowId.toString(), cfg.switchConfirmations)
        } else {
            confirmations.clear(report, "switch")
            false
        }
        // Counted on the proposed trip, alongside a pending switch, so the two don't run one after the other.
        val takeoverPending = if (proposed.holder != null) {
            !confirmed("takeover", proposed, proposed.holder.vehicleId, cfg.takeoverConfirmations)
        } else {
            confirmations.clear(report, "takeover")
            false
        }

        if (switchPending || takeoverPending) {
            val reason = if (takeoverPending) "takeover_pending" else "switch_pending"
            if (incumbent == null || incumbent === proposed || incumbent.holder != null) {
                log.info(
                    "avl decision feed={} vehicle={} report={} at={} trip={} holder={} rejected={}",
                    report.feedCode, report.vehicleId, report.id, report.ts, proposed.trip.tripId, proposed.holder?.vehicleId, reason,
                )
                return MatchOutcome.Failed
            }
            log.info(
                "avl decision feed={} vehicle={} report={} at={} proposed={} holder={} kept={} reason={}",
                report.feedCode, report.vehicleId, report.id, report.ts, proposed.trip.tripId, proposed.holder?.vehicleId,
                incumbent.trip.tripId, reason,
            )
            chosen = incumbent
        }

        if (chosen.trip.id != prev?.tripRowId || chosen.holder != null) {
            val reason = if (chosen.holder != null) {
                "confirmed_takeover"
            } else if (handoff) {
                "handoff"
            } else if (isSwitch) {
                "confirmed_switch"
            } else {
                "assignment"
            }
            log.info(
                "avl decision feed={} vehicle={} report={} at={} previous={} trip={} trip_row={} holder={} score={} reason={}",
                report.feedCode, report.vehicleId, report.id, report.ts, prev?.tripRowId, chosen.trip.tripId, chosen.trip.id,
                chosen.holder?.vehicleId, chosen.score, reason,
            )
        }
        log.debug(
            "avl decision feed={} vehicle={} report={} at={} chosen={} score={}",
            report.feedCode, report.vehicleId, report.id, report.ts, chosen.trip.tripId, chosen.score,
        )

        return toMatched(chosen.trip, chosen.geom, chosen.sm, chosen.adherence, chosen.score, ctx)
    }

    /**
     * Whether the vehicle is still at [t]'s first stop well past its scheduled departure (see
     * `match.maxFirstStopLatenessSec`). Without this, a parked vehicle stays on a trip it never
     * started: continuity and hysteresis keep the incumbent ahead of the next departure, with its
     * delay growing until the trip leaves the candidate window. Frequency-based and unscheduled
     * trips have no clock-time departure to compare against.
     */
    private fun missedDeparture(
        t: Trip,
        geom: PatternGeometry,
        sm: SpatialMatch,
        schedule: List<SchedulePoint>,
        actualServiceSec: Int,
    ): Boolean {
        if (t.noSchedule == true || t.frequencyBased == true) return false
        val first = schedule.firstOrNull() ?: return false
        val departureSec = first.departureSec ?: first.arrivalSec ?: return false
        val firstStopM = geom.stopPathCumM.getOrElse(1) { 0.0 }
        val atFirstStop = sm.stopPathIndex == 0 || sm.distanceAlongTripM <= firstStopM + AT_FIRST_STOP_RADIUS_M
        return atFirstStop && actualServiceSec - departureSec > cfg.maxFirstStopLatenessSec
    }

    /**
     * Whether a vehicle with raw schedule adherence [raw] (seconds, negative = early) is too far
     * off [t]'s schedule to be running it: earlier than `match.maxEarlySec` or later than
     * `match.maxLateSec`. Frequency-based and unscheduled trips have no clock-time schedule to be
     * off.
     */
    private fun implausible(
        t: Trip,
        raw: Int?,
    ): Boolean {
        if (t.noSchedule == true || t.frequencyBased == true || raw == null) return false
        return raw < -cfg.maxEarlySec || raw > cfg.maxLateSec
    }

    /**
     * Whether a challenger at adherence [challenger] takes a trip from a holder at [holder]: only
     * when it is closer to schedule by at least `match.takeoverMarginSec`. A holder without
     * adherence can't defend; a challenger without adherence can't attack.
     */
    private fun takesOver(
        challenger: Int?,
        holder: Int?,
    ): Boolean =
        when {
            holder == null -> challenger != null
            challenger == null -> false
            else -> abs(challenger) + cfg.takeoverMarginSec <= abs(holder)
        }

    /**
     * Whether another vehicle has already served [t] to its end, and closely enough to schedule that
     * this one, at [adherence], isn't the vehicle that really runs it (the [takesOver] rule, so a
     * vehicle that only strayed over the last leg far too early doesn't block the real one). A
     * vehicle already on [t] keeps it. Frequency-based and unscheduled trips are run repeatedly.
     */
    private fun alreadyServed(
        t: Trip,
        adherence: Int?,
        report: AvlReportView,
        prev: VehicleStateView?,
        schedule: List<SchedulePoint>,
        serviceDate: LocalDate,
        ctx: MatchContext,
        claims: TripClaims,
    ): Boolean {
        if (t.noSchedule == true || t.frequencyBased == true || prev?.tripRowId == t.id) return false

        fun adherenceAt(end: TripEnd): Int? {
            val stop = schedule.getOrNull(end.stopPathIndex) ?: return null
            val scheduledSec = stop.arrivalSec ?: stop.departureSec ?: return null
            return TemporalMatcher.toServiceSeconds(end.at, ctx.zone, serviceDate) - scheduledSec
        }
        val (end, endAdherence) = claims
            .endsOf(t.id!!, report.ts)
            .mapNotNull { end -> adherenceAt(end)?.let { end to it } }
            .minByOrNull { (_, endAdherence) -> abs(endAdherence) } ?: return false
        return end.vehicleId != report.vehicleId && !takesOver(adherence, endAdherence)
    }

    /**
     * Whether the vehicle is standing at [t]'s terminus after the trip is over (past its scheduled
     * end + `match.tripEndAdvanceGraceSec`) without having just arrived there on it. The arrival
     * itself still matches, however late; but a vehicle already at the terminus on this trip, or
     * one found there from elsewhere, isn't running it. Without this, a parked vehicle stays on a
     * finished trip with its delay growing until the trip leaves the candidate window
     * (`match.candidateTimeSlackSec`).
     */
    private fun finishedTrip(
        t: Trip,
        geom: PatternGeometry,
        sm: SpatialMatch,
        prev: VehicleStateView?,
        actualServiceSec: Int,
    ): Boolean {
        if (t.noSchedule == true || t.frequencyBased == true) return false
        val endSec = t.endTimeSec ?: return false
        val terminusM = geom.line.lengthM - cfg.backtrackToleranceM
        if (sm.distanceAlongTripM < terminusM || actualServiceSec <= endSec + cfg.tripEndAdvanceGraceSec) return false
        val arrivingNow = prev?.tripRowId == t.id!! && (prev.distanceAlongTripM ?: 0.0) < terminusM
        return !arrivingNow
    }

    /**
     * The route the report's descriptor names, which candidates are restricted to; `null` when it
     * names none, or when `match.releaseDescriptorRouteAfterFailures` is set and the vehicle has
     * failed at least that many consecutive times.
     */
    private fun descriptorRoute(
        report: AvlReportView,
        prev: VehicleStateView?,
    ): String? {
        val routeId = report.descRouteId?.takeIf { it.isNotBlank() } ?: return null
        val releaseAfter = cfg.releaseDescriptorRouteAfterFailures ?: return routeId
        return if ((prev?.consecutiveFailures ?: 0) >= releaseAfter) null else routeId
    }

    /**
     * How strongly each candidate continues the vehicle's previous trip: the trip itself, then the
     * next trip of its block, then another trip on its route in the same direction, else nothing.
     * The previous trip is looked up once per report rather than once per candidate.
     */
    private fun continuityFrom(
        prev: VehicleStateView?,
        ctx: MatchContext,
        nextBlockTripId: Long?,
    ): (Trip) -> Double {
        val prevTripId = prev?.tripRowId ?: return { 0.0 }
        val prevTrip = ctx.trip(prevTripId)
        return { t ->
            when {
                t.id == prevTripId -> {
                    SAME_TRIP_CONTINUITY
                }

                t.id == nextBlockTripId -> {
                    NEXT_BLOCK_TRIP_CONTINUITY
                }

                prevTrip != null && t.routeId == prevTrip.routeId && t.directionId == prevTrip.directionId -> {
                    SAME_ROUTE_CONTINUITY
                }

                else -> {
                    0.0
                }
            }
        }
    }

    /** The row id of the trip that follows the vehicle's previous trip in its block, if any. */
    private fun nextBlockTripOf(
        prev: VehicleStateView?,
        ctx: MatchContext,
    ): Long? {
        val prevTripId = prev?.tripRowId ?: return null
        return ctx.blockTripOf(prevTripId)?.let { bt -> ctx.nextBlockTrip(bt.blockId, bt.listIndex)?.tripId }
    }

    private fun toMatched(
        trip: Trip,
        geom: PatternGeometry,
        sm: SpatialMatch,
        adherence: Int?,
        score: Double,
        ctx: MatchContext,
    ) = MatchOutcome.Matched(
        tripRowId = trip.id!!,
        blockPk = ctx.blockTripOf(trip.id!!)?.blockId,
        tripPatternId = trip.tripPatternId!!,
        stopPathIndex = sm.stopPathIndex,
        distanceAlongTripM = sm.distanceAlongTripM,
        deviationM = sm.deviationM,
        scheduleAdherenceSec = adherence,
        snapped = sm.snapped,
        heading = sm.heading,
        score = score,
        revisionId = ctx.revisionId,
    )
}
